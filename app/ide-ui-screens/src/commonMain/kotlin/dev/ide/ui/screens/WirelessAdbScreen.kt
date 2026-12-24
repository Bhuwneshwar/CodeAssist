package dev.ide.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.LtrContent
import dev.ide.ui.backend.AdbConnectionStatus
import dev.ide.ui.backend.AdbQuickAction
import dev.ide.ui.backend.AdbStreamSession
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.LocalDeviceAdbBridge
import dev.ide.ui.components.Chip
import dev.ide.ui.components.ExpressiveScaffold
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Ide
import kotlinx.coroutines.launch

private enum class WirelessAdbTab(val label: String) {
    Connect("Pair & Connect"),
    Tools("Quick Tools"),
    Terminal("Terminal"),
    Logcat("Logcat"),
}

/**
 * Android Studio-style Wireless ADB & Device Manager:
 * - Android 11+ Wi-Fi Pairing (6-digit code + NSD discovery) and TLS/TCP connect
 * - Silent APK install & `androidTest` toggle
 * - Package Quick-Tools (Launch, Force Stop, Clear Data, Grant Permissions, Deep Link)
 * - Built-in interactive ADB/Local Terminal and full System Logcat viewer
 */
@Composable
fun WirelessAdbScreen(
    backend: IdeBackend?,
    onBack: () -> Unit,
) {
    val bridge = LocalDeviceAdbBridge.current
    val state by bridge.state.collectAsState()
    val scanning by bridge.discoveryActive.collectAsState()
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(WirelessAdbTab.Connect) }

    // Discover _adb-tls-pairing._tcp and _adb-tls-connect._tcp while this screen is active.
    DisposableEffect(bridge) {
        if (bridge.supported) bridge.setDiscovery(true)
        onDispose { bridge.setDiscovery(false) }
    }

    // Resolve default Android package id from the currently open project (if any).
    var projectPackage by remember(backend?.project?.rootPath) { mutableStateOf("") }
    LaunchedEffect(backend) {
        if (backend != null) {
            val found = runCatching {
                backend.modules.configurableModules().firstNotNullOfOrNull { ref ->
                    backend.modules.appIdentity(ref.name)?.applicationId?.takeIf { it.isNotBlank() }
                }
            }.getOrNull()
            if (!found.isNullOrBlank()) projectPackage = found
        }
    }

    ExpressiveScaffold(
        title = "Wireless ADB & Shell",
        onBack = onBack,
        actions = {
            if (bridge.supported) {
                AdbActionPill(
                    label = if (scanning) "Scanning" else "Scan Wi-Fi",
                    accent = scanning,
                    onClick = { bridge.setDiscovery(!scanning) },
                )
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Connection status & tab strip
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusBadgeChip(state.status)
                WirelessAdbTab.entries.forEach { entry ->
                    val selected = entry == tab
                    Box(
                        Modifier.clip(RoundedCornerShape(Ca.radius.pill))
                            .background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh)
                            .border(1.dp, if (selected) Color.Transparent else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.pill))
                            .clickable { tab = entry }
                            .padding(horizontal = 13.dp, vertical = 7.dp),
                    ) {
                        Text(
                            entry.label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }

            val err = state.lastError
            if (err != null && tab == WirelessAdbTab.Connect) {
                NoticeSurface(err, error = true)
            } else {
                val msg = state.lastStatusMessage
                if (msg != null && tab == WirelessAdbTab.Connect) {
                    NoticeSurface(msg, error = false)
                }
            }

            Box(Modifier.fillMaxWidth().weight(1f)) {
                when (tab) {
                    WirelessAdbTab.Connect -> ConnectAndPairTab(bridge.supported, state, scanning, onPair = { h, p, c ->
                        scope.launch { bridge.pair(h, p, c) }
                    }, onConnect = { h, p, tls, label ->
                        scope.launch { bridge.connect(h, p, tls, label) }
                    }, onDisconnect = {
                        scope.launch { bridge.disconnect() }
                    }, onForget = { id ->
                        scope.launch { bridge.forgetDevice(id) }
                    }, onToggleSilentInstall = bridge::setSilentInstallEnabled, onRefreshShizuku = bridge::refreshShizuku, onRequestShizukuPermission = bridge::requestShizukuPermission)

                    WirelessAdbTab.Tools -> QuickToolsTab(
                        defaultPackage = projectPackage,
                        connected = state.status == AdbConnectionStatus.CONNECTED || state.shizuku.permissionGranted,
                        onRunAction = { action, pkg, extra -> bridge.quickAction(action, pkg, extra) },
                    )

                    WirelessAdbTab.Terminal -> TerminalPane(
                        backend = backend,
                        onOpenWirelessAdb = { tab = WirelessAdbTab.Connect },
                        modifier = Modifier.fillMaxSize(),
                    )

                    WirelessAdbTab.Logcat -> SystemLogcatTab(
                        connected = state.status == AdbConnectionStatus.CONNECTED,
                        defaultPackage = projectPackage,
                        onStartStream = { pkg, level, onLine -> bridge.streamLogcat(pkg, level, onLine) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConnectAndPairTab(
    supported: Boolean,
    state: dev.ide.ui.backend.AdbBridgeState,
    scanning: Boolean,
    onPair: (host: String, port: Int, code: String) -> Unit,
    onConnect: (host: String, port: Int, tls: Boolean, label: String?) -> Unit,
    onDisconnect: () -> Unit,
    onForget: (String) -> Unit,
    onToggleSilentInstall: (Boolean) -> Unit,
    onRefreshShizuku: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
) {
    var pairHost by remember { mutableStateOf("127.0.0.1") }
    var pairPort by remember { mutableStateOf("") }
    var pairCode by remember { mutableStateOf("") }
    var connectHost by remember { mutableStateOf("127.0.0.1") }
    var connectPort by remember { mutableStateOf("") }
    var connectTls by remember { mutableStateOf(true) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!supported) {
            NoticeSurface("Wireless ADB discovery and transport are available on the Android build.", error = false)
        }

        // Active link & Silent Install card
        AdbSectionCard("Active Device & Run Behavior") {
            if (state.status == AdbConnectionStatus.CONNECTED && state.connectedHostPort != null) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text(state.connectedLabel ?: "Connected Device", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(state.connectedHostPort ?: "", style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    AdbActionPill("Disconnect", accent = false, onClick = onDisconnect)
                }
            } else {
                Text(
                    "Enable Settings → Developer options → Wireless debugging on your phone, then pair once using split-screen or the auto-detected services below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f)) {
                    Text("Silent Install on Run", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text(
                        "Skip the Android package-installer confirmation popup when Wireless ADB or Shizuku is active, and unlock on-device androidTest.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = state.silentInstallEnabled, onCheckedChange = onToggleSilentInstall)
            }
        }

        // Optional Shizuku ADB-less fallback card
        AdbSectionCard("Shizuku Bridge (Optional · No Wi-Fi Pairing)") {
            Text(
                state.shizuku.statusSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip(
                    text = if (state.shizuku.installed) "Installed" else "Not installed",
                    fill = (if (state.shizuku.installed) Ide.colors.success else Ide.colors.warning).copy(alpha = 0.16f),
                    textColor = if (state.shizuku.installed) Ide.colors.success else Ide.colors.warning,
                )
                Chip(
                    text = if (state.shizuku.running) "Running" else "Stopped",
                    fill = (if (state.shizuku.running) Ide.colors.success else MaterialTheme.colorScheme.outline).copy(alpha = 0.16f),
                    textColor = if (state.shizuku.running) Ide.colors.success else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.shizuku.running && !state.shizuku.permissionGranted) {
                    AdbActionPill("Grant Permission", accent = true, onClick = onRequestShizukuPermission)
                }
                AdbActionPill("Refresh", accent = false, onClick = onRefreshShizuku)
            }
        }

        // mDNS auto-discovered services
        AdbSectionCard("Auto-Discovered Wi-Fi Services (${state.discoveredServices.size})") {
            if (state.discoveredServices.isEmpty()) {
                Text(
                    if (scanning) "Listening for _adb-tls-pairing._tcp and _adb-tls-connect._tcp…" else "Turn on Scan Wi-Fi to discover local Wireless Debugging ports.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.discoveredServices.forEach { svc ->
                        val kind = if (svc.isPairing) "Pair" else "Connect"
                        Chip(
                            text = "$kind · ${svc.host}:${svc.port}",
                            fill = if (svc.isPairing) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.primaryContainer,
                            textColor = if (svc.isPairing) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clip(RoundedCornerShape(999.dp)).clickable {
                                if (svc.isPairing) {
                                    pairHost = svc.host
                                    pairPort = svc.port.toString()
                                } else {
                                    connectHost = svc.host
                                    connectPort = svc.port.toString()
                                    connectTls = true
                                    onConnect(svc.host, svc.port, true, svc.name)
                                }
                            },
                        )
                    }
                }
            }
        }

        // 6-digit pairing card
        AdbSectionCard("Pair New Device (Android 11+)") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactInputField("Host", pairHost, { pairHost = it }, Modifier.weight(1.4f), placeholder = "127.0.0.1")
                CompactInputField("Port", pairPort, { pairPort = it }, Modifier.weight(1f), placeholder = "37123", numeric = true)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactInputField("6-digit Code", pairCode, { pairCode = it }, Modifier.weight(1f), placeholder = "482913", numeric = true)
                if (state.pairingBusy) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                } else {
                    AdbActionPill("Pair", accent = true) {
                        val p = pairPort.trim().toIntOrNull() ?: 0
                        onPair(pairHost, p, pairCode)
                    }
                }
            }
        }

        // Direct connect card
        AdbSectionCard("Connect directly") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactInputField("Host", connectHost, { connectHost = it }, Modifier.weight(1.4f), placeholder = "127.0.0.1")
                CompactInputField("Port", connectPort, { connectPort = it }, Modifier.weight(1f), placeholder = "5555", numeric = true)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Chip(
                    text = if (connectTls) "TLS 1.3 (Wireless Debugging)" else "Legacy TCP (port 5555)",
                    fill = MaterialTheme.colorScheme.surfaceContainerHigh,
                    textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clip(RoundedCornerShape(999.dp)).clickable { connectTls = !connectTls },
                )
                AdbActionPill("Connect", accent = true) {
                    val p = connectPort.trim().toIntOrNull() ?: 5555
                    onConnect(connectHost, p, connectTls, null)
                }
            }
        }

        // Saved devices
        if (state.savedDevices.isNotEmpty()) {
            AdbSectionCard("Saved Devices") {
                state.savedDevices.forEach { dev ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(Ca.radius.sm))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(dev.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${dev.host}:${dev.lastConnectPort}", style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        AdbActionPill("Connect", accent = false) {
                            onConnect(dev.host, dev.lastConnectPort, dev.tlsEnabled, dev.label)
                        }
                        IconButtonCa(CaIcons.trash, "Forget device", onClick = { onForget(dev.id) })
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickToolsTab(
    defaultPackage: String,
    connected: Boolean,
    onRunAction: suspend (AdbQuickAction, String, String) -> Result<String>,
) {
    var packageName by remember(defaultPackage) { mutableStateOf(defaultPackage) }
    var deepLink by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val scope = rememberCoroutineScope()

    fun trigger(action: AdbQuickAction, extra: String = "") {
        if (busy) return
        busy = true
        scope.launch {
            val res = onRunAction(action, packageName, extra)
            busy = false
            feedback = res.fold(
                onSuccess = { true to it },
                onFailure = { false to (it.message ?: "Action failed.") },
            )
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!connected) {
            NoticeSurface("Connect Wireless ADB in Pair & Connect first (or it will attempt auto-reconnect).", error = false)
        }
        feedback?.let { (ok, text) ->
            NoticeSurface(text, error = !ok)
        }

        AdbSectionCard("Target Application") {
            CompactInputField("Application ID / Package", packageName, { packageName = it }, Modifier.fillMaxWidth(), placeholder = "com.example.app")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AdbActionPill("Launch App", accent = true) { trigger(AdbQuickAction.LAUNCH_APP) }
                AdbActionPill("Force Stop", accent = false) { trigger(AdbQuickAction.FORCE_STOP) }
                AdbActionPill("Clear Data (pm clear)", accent = false) { trigger(AdbQuickAction.CLEAR_DATA) }
                AdbActionPill("Grant Permissions", accent = false) { trigger(AdbQuickAction.GRANT_ALL_PERMS) }
            }
        }

        AdbSectionCard("Deep Link / Intent Tester") {
            CompactInputField("URI", deepLink, { deepLink = it }, Modifier.fillMaxWidth(), placeholder = "https://example.com/item/1")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                AdbActionPill("Open Deep Link", accent = true) { trigger(AdbQuickAction.OPEN_DEEP_LINK, deepLink) }
            }
        }
    }
}

@Composable
private fun SystemLogcatTab(
    connected: Boolean,
    defaultPackage: String,
    onStartStream: suspend (packageFilter: String?, minLevel: Char, onLine: (String) -> Unit) -> AdbStreamSession?,
) {
    var filterText by remember { mutableStateOf("") }
    var onlyApp by remember { mutableStateOf(false) }
    var minLevel by remember { mutableStateOf('D') }
    var streaming by remember { mutableStateOf(false) }
    var session by remember { mutableStateOf<AdbStreamSession?>(null) }
    val lines = remember { mutableStateListOf<String>() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current

    fun stopLogcat() {
        session?.close()
        session = null
        streaming = false
    }

    fun startLogcat() {
        stopLogcat()
        scope.launch {
            val pkg = if (onlyApp && defaultPackage.isNotBlank()) defaultPackage else null
            val opened = onStartStream(pkg, minLevel) { line ->
                scope.launch {
                    lines.add(line)
                    if (lines.size > 1500) lines.removeAt(0)
                }
            }
            if (opened != null) {
                session = opened
                streaming = true
            } else {
                lines.add("[Unable to open ADB logcat stream — connect Wireless ADB first]")
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { stopLogcat() }
    }

    val q = filterText.trim()
    val shown = remember(lines.size, q) {
        if (q.isEmpty()) lines.toList() else lines.filter { it.contains(q, ignoreCase = true) }
    }

    LaunchedEffect(shown.size) {
        if (shown.isNotEmpty()) listState.animateScrollToItem(shown.lastIndex)
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AdbActionPill(if (streaming) "Stop" else "Stream", accent = !streaming) {
                if (streaming) stopLogcat() else startLogcat()
            }
            if (defaultPackage.isNotBlank()) {
                Chip(
                    text = if (onlyApp) "App: $defaultPackage" else "All Processes",
                    fill = if (onlyApp) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    textColor = if (onlyApp) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clip(RoundedCornerShape(999.dp)).clickable {
                        onlyApp = !onlyApp
                        if (streaming) startLogcat()
                    },
                )
            }
            listOf('V', 'D', 'I', 'W', 'E').forEach { lvl ->
                val sel = minLevel == lvl
                Chip(
                    text = lvl.toString(),
                    fill = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                    textColor = if (sel) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clip(RoundedCornerShape(999.dp)).clickable {
                        minLevel = lvl
                        if (streaming) startLogcat()
                    },
                )
            }
            IconButtonCa(CaIcons.trash, "Clear logcat", onClick = { lines.clear() })
            IconButtonCa(CaIcons.copy, "Copy logcat", onClick = {
                clipboard.setText(AnnotatedString(shown.joinToString("\n")))
            })
        }

        Row(
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(CaIcons.search, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.primary)
            Box(Modifier.weight(1f)) {
                if (filterText.isEmpty()) Text("Filter system logcat…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                BasicTextField(
                    value = filterText,
                    onValueChange = { filterText = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        LtrContent {
            Box(
                Modifier.fillMaxWidth().weight(1f)
                    .clip(RoundedCornerShape(Ca.radius.md))
                    .background(Ide.colors.consoleBg)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                if (shown.isEmpty()) {
                    Text(
                        if (!connected) "Connect Wireless ADB first, then tap Stream." else "Tap Stream to capture full `logcat -v threadtime`.",
                        style = Ide.type.codeSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    SelectionContainer {
                        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                            items(shown) { line ->
                                val tint = when {
                                    " E " in line || " F " in line -> MaterialTheme.colorScheme.error
                                    " W " in line -> Color(0xFFF59E0B)
                                    " I " in line -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurface
                                }
                                Text(line, style = Ide.type.codeSmall, color = tint)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AdbSectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(Ca.radius.md))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
        content()
    }
}

@Composable
private fun CompactInputField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    numeric: Boolean = false,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
                .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            if (value.isEmpty()) Text(placeholder, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.outline)
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = Ide.type.codeSmall.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun NoticeSurface(text: String, error: Boolean) {
    Surface(
        Modifier.fillMaxWidth(),
        color = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(Ca.radius.md),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = if (error) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun StatusBadgeChip(status: AdbConnectionStatus) {
    val (label, fill, textColor) = when (status) {
        AdbConnectionStatus.CONNECTED -> Triple("Connected", Color(0xFF10B981).copy(alpha = 0.16f), Color(0xFF10B981))
        AdbConnectionStatus.CONNECTING -> Triple("Connecting…", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.primary)
        AdbConnectionStatus.AUTHORIZING -> Triple("Tap Allow on Prompt", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
        AdbConnectionStatus.ERROR -> Triple("Error", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.error)
        AdbConnectionStatus.DISCONNECTED -> Triple("Disconnected", MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Chip(label, fill = fill, textColor = textColor)
}

@Composable
private fun AdbActionPill(
    label: String,
    accent: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier.clip(RoundedCornerShape(Ca.radius.pill))
            .background(if (accent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(1.dp, if (accent) Color.Transparent else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.pill))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (accent) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        )
    }
}
