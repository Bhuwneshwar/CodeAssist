package dev.ide.android.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import dev.ide.core.adb.AdbClient
import dev.ide.core.adb.AdbDeviceOps
import dev.ide.core.adb.AdbKeyManager
import dev.ide.core.adb.AdbPairingClient
import dev.ide.core.adb.AdbPersistedState
import dev.ide.core.adb.AdbStore
import dev.ide.core.adb.PersistedAdbDevice
import dev.ide.ui.backend.AdbBridgeState
import dev.ide.ui.backend.AdbConnectionStatus
import dev.ide.ui.backend.AdbQuickAction
import dev.ide.ui.backend.AdbStreamSession
import dev.ide.ui.backend.DeviceAdbBridge
import dev.ide.ui.backend.DiscoveredAdbService
import dev.ide.ui.backend.SavedAdbDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Android host [DeviceAdbBridge]: combines NSD mDNS service discovery (`_adb-tls-pairing._tcp.` and
 * `_adb-tls-connect._tcp.`) with our pure-JVM Wireless ADB client, interactive PTY/local shell, live
 * system Logcat streaming, and package quick-tools.
 */
class AndroidAdbBridge(context: Context) : DeviceAdbBridge {
    private val appContext = context.applicationContext
    private val adbDir = File(appContext.filesDir, "adb").toPath()
    private val keys = AdbKeyManager(adbDir)
    private val store = AdbStore(adbDir)
    private val nsd: NsdManager? = runCatching {
        appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }.getOrNull()
    private val wifiManager: WifiManager? = runCatching {
        appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    }.getOrNull()

    private val discoveredMap = ConcurrentHashMap<String, DiscoveredAdbService>()
    private val resolveQueue = ConcurrentLinkedQueue<Pair<NsdServiceInfo, Boolean>>()
    private val resolving = AtomicBoolean(false)
    private var multicastLock: WifiManager.MulticastLock? = null
    private var pairingListener: NsdManager.DiscoveryListener? = null
    private var connectListener: NsdManager.DiscoveryListener? = null

    @Volatile private var activeClient: AdbClient? = null

    private val _state = MutableStateFlow(buildUiState(store.load()))
    override val state: StateFlow<AdbBridgeState> = _state.asStateFlow()

    init {
        dev.ide.android.shizuku.ShizukuBridge.init(appContext)
        dev.ide.android.shizuku.ShizukuBridge.addListener { shz ->
            _state.update { it.copy(shizuku = shz) }
        }
    }

    private val _discoveryActive = MutableStateFlow(false)
    override val discoveryActive: StateFlow<Boolean> = _discoveryActive.asStateFlow()

    override val supported: Boolean = true
    override val localShellSupported: Boolean = true

    override fun setDiscovery(active: Boolean) {
        if (active == _discoveryActive.value) return
        if (active) startDiscovery() else stopDiscovery()
    }

    override fun setSilentInstallEnabled(enabled: Boolean) {
        val persisted = store.update { it.copy(silentInstallEnabled = enabled) }
        _state.update { buildUiState(persisted, it.status, it.pairingBusy, it.lastError, it.lastStatusMessage) }
    }

    override fun refreshShizuku() {
        val shz = dev.ide.android.shizuku.ShizukuBridge.refresh(appContext)
        _state.update { it.copy(shizuku = shz) }
    }

    override fun requestShizukuPermission() {
        val requested = dev.ide.android.shizuku.ShizukuBridge.requestPermission()
        if (!requested) {
            _state.update {
                it.copy(
                    lastStatusMessage = "Start the Shizuku service first, then tap Grant Permission.",
                    shizuku = dev.ide.android.shizuku.ShizukuBridge.refresh(appContext),
                )
            }
        }
    }

    override suspend fun pair(host: String, port: Int, pairingCode: String): Result<String> = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
        val cleanCode = pairingCode.trim()
        _state.update { it.copy(pairingBusy = true, lastError = null, lastStatusMessage = "Pairing with $cleanHost:$port…") }
        val res = AdbPairingClient.pair(cleanHost, port, cleanCode, keys)
        if (res.success) {
            // If mDNS already saw a matching connect endpoint on the same host, remember/auto-connect to it!
            val connectSvc = discoveredMap.values.firstOrNull { !it.isPairing && it.host == cleanHost }
            val persisted = store.load()
            _state.update {
                buildUiState(
                    persisted,
                    status = it.status,
                    pairingBusy = false,
                    lastError = null,
                    lastStatusMessage = if (connectSvc != null) {
                        "Paired! Found connect port ${connectSvc.port} — connecting…"
                    } else {
                        res.message
                    },
                )
            }
            if (connectSvc != null) {
                connect(connectSvc.host, connectSvc.port, tls = true, label = connectSvc.name)
            }
            Result.success(res.message)
        } else {
            _state.update {
                it.copy(
                    pairingBusy = false,
                    lastError = res.message,
                    lastStatusMessage = null,
                )
            }
            Result.failure(IllegalStateException(res.message))
        }
    }

    override suspend fun connect(host: String, port: Int, tls: Boolean, label: String?): Result<String> =
        withContext(Dispatchers.IO) {
            val cleanHost = host.trim()
            if (cleanHost.isEmpty() || port !in 1..65535) {
                val msg = "Enter a valid host IP and port (1–65535)."
                _state.update { it.copy(status = AdbConnectionStatus.ERROR, lastError = msg) }
                return@withContext Result.failure(IllegalArgumentException(msg))
            }
            disconnectInternal(clearPersistedEndpoint = false)
            _state.update {
                it.copy(
                    status = AdbConnectionStatus.CONNECTING,
                    lastError = null,
                    lastStatusMessage = "Connecting to $cleanHost:$port…",
                )
            }
            runCatching {
                val client = AdbClient.connect(
                    host = cleanHost,
                    port = port,
                    keys = keys,
                    useTlsHint = tls,
                    onAuthorizingPrompt = {
                        _state.update {
                            it.copy(
                                status = AdbConnectionStatus.AUTHORIZING,
                                lastStatusMessage = "Tap 'Allow' on the USB/Wireless debugging prompt…",
                            )
                        }
                    },
                )
                activeClient = client
                val displayLabel = label?.takeIf { it.isNotBlank() } ?: parseDeviceLabel(client.banner, cleanHost)
                val deviceId = "$cleanHost:$port"
                val entry = PersistedAdbDevice(
                    id = deviceId,
                    label = displayLabel,
                    host = cleanHost,
                    lastConnectPort = port,
                    tlsEnabled = tls,
                )
                val persisted = store.update { cur ->
                    val others = cur.devices.filterNot { it.host == cleanHost && it.lastConnectPort == port }
                    cur.copy(
                        activeHost = cleanHost,
                        activePort = port,
                        activeTls = tls,
                        activeLabel = displayLabel,
                        devices = listOf(entry) + others.take(7),
                    )
                }
                _state.update {
                    buildUiState(
                        persisted,
                        status = AdbConnectionStatus.CONNECTED,
                        lastError = null,
                        lastStatusMessage = "Connected to $displayLabel ($cleanHost:$port)",
                    )
                }
                "Connected to $displayLabel"
            }.onFailure { err ->
                val msg = err.message ?: "Failed to connect to $cleanHost:$port"
                _state.update {
                    it.copy(
                        status = AdbConnectionStatus.ERROR,
                        lastError = msg,
                        lastStatusMessage = null,
                    )
                }
            }
        }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        disconnectInternal(clearPersistedEndpoint = true)
    }

    override suspend fun forgetDevice(id: String) = withContext(Dispatchers.IO) {
        val cur = store.load()
        val removed = cur.devices.firstOrNull { it.id == id }
        val activeMatch = removed != null && cur.activeHost == removed.host && cur.activePort == removed.lastConnectPort
        if (activeMatch) runCatching { activeClient?.close() }.also { activeClient = null }
        val persisted = store.update { st ->
            st.copy(
                activeHost = if (activeMatch) null else st.activeHost,
                activePort = if (activeMatch) 0 else st.activePort,
                activeLabel = if (activeMatch) null else st.activeLabel,
                devices = st.devices.filterNot { it.id == id },
            )
        }
        _state.update {
            buildUiState(
                persisted,
                status = if (activeMatch) AdbConnectionStatus.DISCONNECTED else it.status,
            )
        }
    }

    override suspend fun runShellCommand(command: String, onOutput: (String) -> Unit): Result<Int> =
        withContext(Dispatchers.IO) {
            runCatching {
                val client = ensureClient()
                    ?: throw IllegalStateException("No Wireless ADB device connected. Pair/connect first.")
                client.execShell(command, onOutput)
                0
            }
        }

    override suspend fun openInteractiveShell(
        useAdb: Boolean,
        workDir: String?,
        onOutput: (String) -> Unit,
    ): AdbStreamSession? = withContext(Dispatchers.IO) {
        val handle = if (useAdb) {
            val client = ensureClient() ?: return@withContext null
            AdbDeviceOps.openAdbShellSession(client, onOutput)
        } else {
            val dir = workDir?.let { File(it) }?.takeIf { it.isDirectory } ?: appContext.filesDir
            dev.ide.android.terminal.NativePty.openLocalShell(dir, onOutput)
                ?: AdbDeviceOps.openLocalShellSession(dir, onOutput)
        }
        object : AdbStreamSession {
            override fun sendInput(text: String) = handle.send(text)
            override fun sendCtrlC() = handle.sendCtrlC()
            override fun resize(rows: Int, cols: Int) = handle.resize(rows, cols)
            override fun close() = handle.close()
        }
    }

    override suspend fun streamLogcat(
        packageFilter: String?,
        minLevel: Char,
        onLine: (String) -> Unit,
    ): AdbStreamSession? = withContext(Dispatchers.IO) {
        val client = ensureClient() ?: return@withContext null
        val pkg = packageFilter?.trim()?.takeIf { it.isNotEmpty() }
        val pidClause = if (pkg != null) {
            val pid = runCatching { client.execShell("pidof -s ${AdbDeviceOps.shellQuote(pkg)}").trim() }
                .getOrDefault("")
                .takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
            if (pid != null) " --pid=$pid" else ""
        } else {
            ""
        }
        val levelChar = minLevel.uppercaseChar().takeIf { it in "VDIWEF" } ?: 'V'
        val stream = client.openStream("shell:logcat -v threadtime$pidClause *:$levelChar")
        val reader = thread(isDaemon = true, name = "adb-logcat") {
            val lineBuf = StringBuilder()
            try {
                while (true) {
                    val chunk = stream.readChunk() ?: break
                    if (chunk.isEmpty()) continue
                    val text = String(chunk, Charsets.UTF_8)
                    for (ch in text) {
                        if (ch == '\n') {
                            val line = lineBuf.toString().trimEnd('\r')
                            lineBuf.setLength(0)
                            if (line.isNotEmpty() && (pkg == null || pidClause.isNotEmpty() || pkg in line)) {
                                onLine(line)
                            }
                        } else {
                            lineBuf.append(ch)
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                if (lineBuf.isNotEmpty()) onLine(lineBuf.toString().trimEnd('\r'))
            }
        }
        object : AdbStreamSession {
            override fun sendInput(text: String) = Unit
            override fun sendCtrlC() = close()
            override fun close() {
                runCatching { stream.close() }
                runCatching { reader.interrupt() }
            }
        }
    }

    override suspend fun quickAction(
        action: AdbQuickAction,
        packageName: String,
        extra: String,
    ): Result<String> = withContext(Dispatchers.IO) {
        val pkg = packageName.trim()
        if (pkg.isEmpty() && action != AdbQuickAction.OPEN_DEEP_LINK) {
            return@withContext Result.failure(IllegalArgumentException("Enter an applicationId / package name."))
        }
        runCatching {
            val client = ensureClient()
            if (client == null) {
                if (dev.ide.android.shizuku.ShizukuBridge.isReady(appContext)) {
                    return@withContext dev.ide.android.shizuku.ShizukuBridge.runQuickAction(appContext, action, pkg, extra)
                }
                throw IllegalStateException("Wireless ADB is not connected (and Shizuku is not ready).")
            }
            when (action) {
                AdbQuickAction.LAUNCH_APP -> {
                    val msgs = mutableListOf<String>()
                    AdbDeviceOps.launchApp(client, pkg) { msgs += it }
                    msgs.lastOrNull() ?: "Launched $pkg."
                }
                AdbQuickAction.FORCE_STOP -> AdbDeviceOps.forceStop(client, pkg)
                AdbQuickAction.CLEAR_DATA -> AdbDeviceOps.clearData(client, pkg)
                AdbQuickAction.GRANT_ALL_PERMS -> AdbDeviceOps.grantDeclaredPermissions(client, pkg)
                AdbQuickAction.OPEN_DEEP_LINK -> {
                    val uri = extra.trim()
                    require(uri.isNotEmpty()) { "Enter a URI (e.g. https://example.com or myapp://open)." }
                    AdbDeviceOps.openDeepLink(client, uri, pkg.ifEmpty { null })
                }
            }
        }
    }

    @Synchronized
    internal fun ensureAdbClient(): AdbClient? = ensureClient()

    @Synchronized
    private fun ensureClient(): AdbClient? {
        val cur = activeClient
        if (cur != null && cur.isConnected()) return cur
        val persisted = store.load()
        val host = persisted.activeHost ?: return null
        val port = persisted.activePort
        if (port !in 1..65535) return null
        val reconnected = runCatching { AdbClient.connect(host, port, keys, persisted.activeTls, timeoutMs = 4_000) }
            .getOrNull() ?: return null
        activeClient = reconnected
        _state.update { it.copy(status = AdbConnectionStatus.CONNECTED, lastError = null) }
        return reconnected
    }

    private fun disconnectInternal(clearPersistedEndpoint: Boolean) {
        runCatching { activeClient?.close() }
        activeClient = null
        val persisted = if (clearPersistedEndpoint) {
            store.update { it.copy(activeHost = null, activePort = 0, activeLabel = null) }
        } else {
            store.load()
        }
        _state.update {
            buildUiState(
                persisted,
                status = AdbConnectionStatus.DISCONNECTED,
                lastStatusMessage = if (clearPersistedEndpoint) "Disconnected." else it.lastStatusMessage,
            )
        }
    }

    @Synchronized
    private fun startDiscovery() {
        val manager = nsd ?: return
        discoveredMap.clear()
        refreshDiscoveredUi()
        runCatching {
            val lock = wifiManager?.createMulticastLock("rebyb-adb-mdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }
        pairingListener = makeDiscoveryListener(SERVICE_PAIRING, isPairing = true).also {
            runCatching { manager.discoverServices(SERVICE_PAIRING, NsdManager.PROTOCOL_DNS_SD, it) }
        }
        connectListener = makeDiscoveryListener(SERVICE_CONNECT, isPairing = false).also {
            runCatching { manager.discoverServices(SERVICE_CONNECT, NsdManager.PROTOCOL_DNS_SD, it) }
        }
        _discoveryActive.value = true
    }

    @Synchronized
    private fun stopDiscovery() {
        val manager = nsd
        pairingListener?.let { l -> runCatching { manager?.stopServiceDiscovery(l) } }
        connectListener?.let { l -> runCatching { manager?.stopServiceDiscovery(l) } }
        pairingListener = null
        connectListener = null
        resolveQueue.clear()
        runCatching { multicastLock?.takeIf { it.isHeld }?.release() }
        multicastLock = null
        _discoveryActive.value = false
    }

    private fun makeDiscoveryListener(serviceType: String, isPairing: Boolean) = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(regType: String?) = Unit
        override fun onDiscoveryStopped(serviceType: String?) = Unit
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            resolveQueue.offer(serviceInfo to isPairing)
            drainResolveQueue()
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            discoveredMap.remove(keyOf(serviceInfo.serviceName, isPairing))
            refreshDiscoveredUi()
        }
    }

    @Suppress("DEPRECATION")
    private fun drainResolveQueue() {
        val manager = nsd ?: return
        if (!resolving.compareAndSet(false, true)) return
        val next = resolveQueue.poll()
        if (next == null) {
            resolving.set(false)
            return
        }
        val (info, isPairing) = next
        try {
            manager.resolveService(
                info,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                        resolving.set(false)
                        drainResolveQueue()
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val host = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            resolved.hostAddresses.firstOrNull()?.hostAddress ?: resolved.host?.hostAddress
                        } else {
                            resolved.host?.hostAddress
                        }
                        val port = resolved.port
                        if (!host.isNullOrBlank() && port in 1..65535) {
                            val name = resolved.serviceName ?: if (isPairing) "Pairing service" else "Wireless ADB"
                            discoveredMap[keyOf(name, isPairing)] = DiscoveredAdbService(name, host, port, isPairing)
                            refreshDiscoveredUi()
                        }
                        resolving.set(false)
                        drainResolveQueue()
                    }
                },
            )
        } catch (_: Exception) {
            resolving.set(false)
            drainResolveQueue()
        }
    }

    private fun refreshDiscoveredUi() {
        val list = discoveredMap.values.sortedWith(compareBy<DiscoveredAdbService> { !it.isPairing }.thenBy { it.host }.thenBy { it.port })
        _state.update { it.copy(discoveredServices = list) }
    }

    private fun buildUiState(
        persisted: AdbPersistedState,
        status: AdbConnectionStatus = if (activeClient?.isConnected() == true) AdbConnectionStatus.CONNECTED else AdbConnectionStatus.DISCONNECTED,
        pairingBusy: Boolean = false,
        lastError: String? = null,
        lastStatusMessage: String? = null,
    ): AdbBridgeState {
        val hostPort = persisted.activeHost?.takeIf { persisted.activePort > 0 }?.let { "$it:${persisted.activePort}" }
        return AdbBridgeState(
            status = status,
            connectedLabel = persisted.activeLabel,
            connectedHostPort = hostPort,
            silentInstallEnabled = persisted.silentInstallEnabled,
            discoveredServices = discoveredMap.values.sortedBy { !it.isPairing },
            savedDevices = persisted.devices.map {
                SavedAdbDevice(it.id, it.label, it.host, it.lastConnectPort, it.tlsEnabled)
            },
            pairingBusy = pairingBusy,
            lastError = lastError,
            lastStatusMessage = lastStatusMessage,
            shizuku = dev.ide.android.shizuku.ShizukuBridge.currentState(),
        )
    }

    private fun keyOf(name: String, isPairing: Boolean) = "${if (isPairing) "P" else "C"}:$name"

    private fun parseDeviceLabel(banner: String, fallbackHost: String): String {
        val props = banner.substringAfter("::", "")
        val model = props.split(';').firstNotNullOfOrNull { part ->
            part.substringAfter("ro.product.model=", "").takeIf { it.isNotEmpty() && '=' !in it }
        }
        return model ?: fallbackHost
    }

    companion object {
        private const val SERVICE_PAIRING = "_adb-tls-pairing._tcp."
        private const val SERVICE_CONNECT = "_adb-tls-connect._tcp."
    }
}
