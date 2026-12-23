package dev.ide.android.inspector

import android.os.IBinder
import android.os.Parcel
import dev.ide.android.AppLogSinkRegistry
import dev.ide.android.adb.AndroidAdbBridge
import dev.ide.core.adb.AdbDeviceOps
import dev.ide.core.inspector.InspectorWire
import dev.ide.ui.backend.AppInspectorBridge
import dev.ide.ui.backend.AppInspectorState
import dev.ide.ui.backend.DatabaseFileUi
import dev.ide.ui.backend.DbTableUi
import dev.ide.ui.backend.InspectorOverviewUi
import dev.ide.ui.backend.LayoutNodeUi
import dev.ide.ui.backend.LayoutSnapshotUi
import dev.ide.ui.backend.NetworkRequestUi
import dev.ide.ui.backend.SharedPrefEntryUi
import dev.ide.ui.backend.SharedPrefFileUi
import dev.ide.ui.backend.SqlQueryResultUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Android host [AppInspectorBridge]: communicates with `:applog-runtime`'s [IdeInspectorAgent] registered over
 * Binder (`TXN_REGISTER_AGENT`) to inspect live SQLite databases, SharedPreferences, View hierarchies, HTTP
 * requests, and threads/heap — with optional Wireless ADB socket summary when ADB is connected.
 */
class AndroidAppInspectorBridge(
    private val adbBridge: AndroidAdbBridge,
) : AppInspectorBridge {

    override val supported: Boolean = true
    private val _state = MutableStateFlow(AppInspectorState())
    override val state: StateFlow<AppInspectorState> = _state.asStateFlow()

    @Volatile private var activeBinder: IBinder? = null

    init {
        AppLogSinkRegistry.onInspectorAgentConnected = { pkg, pid, binder ->
            if (binder == null || pkg.isEmpty()) {
                activeBinder = null
                _state.update { it.copy(connected = false) }
            } else {
                activeBinder = binder
                runCatching {
                    binder.linkToDeath({
                        if (activeBinder === binder) {
                            activeBinder = null
                            _state.update { it.copy(connected = false) }
                        }
                    }, 0)
                }
                _state.update {
                    it.copy(
                        connected = true,
                        packageName = pkg,
                        pid = pid,
                        errorMessage = null,
                    )
                }
            }
        }
    }

    private fun callAgent(cmd: Int, argJson: String = "{}"): String? {
        val binder = activeBinder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(InspectorWire.AGENT_BINDER_DESCRIPTOR)
            data.writeString(argJson)
            if (!binder.transact(cmd, data, reply, 0)) return null
            reply.readException()
            reply.readString()
        } catch (_: Exception) {
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    override suspend fun refreshAll() = withContext(Dispatchers.IO) {
        if (activeBinder == null) return@withContext
        _state.update { it.copy(loading = true, errorMessage = null) }
        refreshOverviewInternal()
        refreshDatabasesInternal()
        refreshSharedPrefsInternal()
        refreshNetworkInternal()
        _state.update { it.copy(loading = false) }
    }

    override suspend fun refreshOverview() = withContext(Dispatchers.IO) {
        _state.update { it.copy(loading = true, errorMessage = null) }
        refreshOverviewInternal()
        _state.update { it.copy(loading = false) }
    }

    private fun refreshOverviewInternal() {
        val raw = callAgent(InspectorWire.CMD_GET_OVERVIEW) ?: return
        val ov = InspectorWire.parseOverview(raw)
        _state.update {
            it.copy(
                overview = InspectorOverviewUi(
                    packageName = ov.packageName,
                    pid = ov.pid,
                    activityName = ov.activityName,
                    heapUsedMb = ov.heapUsedMb,
                    heapMaxMb = ov.heapMaxMb,
                    threads = ov.threads,
                ),
            )
        }
    }

    override suspend fun refreshDatabases() = withContext(Dispatchers.IO) {
        _state.update { it.copy(loading = true, errorMessage = null) }
        refreshDatabasesInternal()
        _state.update { it.copy(loading = false) }
    }

    private fun refreshDatabasesInternal() {
        val raw = callAgent(InspectorWire.CMD_LIST_DATABASES) ?: return
        val dbs = InspectorWire.parseDatabases(raw).map { db ->
            DatabaseFileUi(
                name = db.name,
                sizeBytes = db.sizeBytes,
                tables = db.tables.map { DbTableUi(it.name, it.rowCount, it.createSql) },
            )
        }
        _state.update { it.copy(databases = dbs) }
    }

    override suspend fun executeSql(dbName: String, sql: String) = withContext(Dispatchers.IO) {
        val arg = buildJsonObject {
            put("dbName", dbName)
            put("sql", sql)
        }.toString()
        val raw = callAgent(InspectorWire.CMD_QUERY_DATABASE, arg)
            ?: """{"error":"Debug app is not connected"}"""
        val res = InspectorWire.parseSqlResult(raw)
        _state.update {
            it.copy(
                sqlResult = SqlQueryResultUi(
                    columns = res.columns,
                    rows = res.rows,
                    rowCount = res.rowCount,
                    durationMs = res.durationMs,
                    message = res.message,
                    error = res.error,
                ),
            )
        }
        if (res.error == null && !sql.trim().uppercase().startsWith("SELECT")) {
            refreshDatabasesInternal()
        }
    }

    override suspend fun refreshSharedPrefs() = withContext(Dispatchers.IO) {
        _state.update { it.copy(loading = true, errorMessage = null) }
        refreshSharedPrefsInternal()
        _state.update { it.copy(loading = false) }
    }

    private fun refreshSharedPrefsInternal() {
        val raw = callAgent(InspectorWire.CMD_LIST_SHARED_PREFS) ?: return
        val files = InspectorWire.parseSharedPrefs(raw).map { f ->
            SharedPrefFileUi(
                name = f.name,
                entries = f.entries.map { SharedPrefEntryUi(it.key, it.type, it.value) },
            )
        }
        _state.update { it.copy(sharedPrefs = files) }
    }

    override suspend fun updateSharedPref(
        file: String,
        key: String,
        type: String,
        value: String,
        remove: Boolean,
    ): String? = withContext(Dispatchers.IO) {
        val arg = buildJsonObject {
            put("file", file)
            put("key", key)
            put("type", type)
            put("value", value)
            put("remove", remove.toString())
        }.toString()
        val raw = callAgent(InspectorWire.CMD_EDIT_SHARED_PREF, arg) ?: return@withContext "App not connected"
        refreshSharedPrefsInternal()
        val res = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        val err = (res?.get("error") as? JsonPrimitive)?.content
        if (err != null) _state.update { it.copy(errorMessage = err) }
        err
    }

    override suspend fun captureLayout() = withContext(Dispatchers.IO) {
        _state.update { it.copy(loading = true, errorMessage = null) }
        val raw = callAgent(InspectorWire.CMD_DUMP_LAYOUT)
        if (raw == null) {
            _state.update {
                it.copy(
                    loading = false,
                    layoutSnapshot = LayoutSnapshotUi(error = "No debug app connected over Binder"),
                )
            }
            return@withContext
        }
        val errObj = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        val err = (errObj?.get("error") as? JsonPrimitive)?.content
        if (err != null) {
            _state.update {
                it.copy(loading = false, layoutSnapshot = LayoutSnapshotUi(error = err))
            }
            return@withContext
        }
        val parsed = InspectorWire.parseLayoutSnapshot(raw)
        _state.update {
            it.copy(
                loading = false,
                layoutSnapshot = LayoutSnapshotUi(
                    activityName = parsed.activityName,
                    screenWidth = parsed.screenWidth,
                    screenHeight = parsed.screenHeight,
                    root = parsed.root?.let(::toUiNode),
                ),
            )
        }
    }

    private fun toUiNode(n: InspectorWire.LayoutNodeData): LayoutNodeUi = LayoutNodeUi(
        id = n.id,
        className = n.className,
        viewId = n.viewId,
        left = n.left,
        top = n.top,
        right = n.right,
        bottom = n.bottom,
        visibility = n.visibility,
        text = n.text,
        contentDesc = n.contentDesc,
        clickable = n.clickable,
        enabled = n.enabled,
        alpha = n.alpha,
        padding = n.padding,
        children = n.children.map(::toUiNode),
    )

    override suspend fun refreshNetwork() = withContext(Dispatchers.IO) {
        _state.update { it.copy(loading = true) }
        refreshNetworkInternal()
        _state.update { it.copy(loading = false) }
    }

    private fun refreshNetworkInternal() {
        val raw = callAgent(InspectorWire.CMD_GET_NETWORK_LOG)
        val reqs = if (raw != null) {
            InspectorWire.parseNetworkLogs(raw).map { e ->
                NetworkRequestUi(
                    id = e.id,
                    timestampMs = e.timestampMs,
                    method = e.method,
                    url = e.url,
                    statusCode = e.statusCode,
                    durationMs = e.durationMs,
                    requestHeaders = e.requestHeaders,
                    responseHeaders = e.responseHeaders,
                    requestPreview = e.requestPreview,
                    responsePreview = e.responsePreview,
                    source = e.source,
                )
            }
        } else {
            emptyList()
        }
        val socketNote = queryActiveSocketsHint()
        _state.update { it.copy(networkRequests = reqs, activeSocketsNote = socketNote) }
    }

    private fun queryActiveSocketsHint(): String {
        val pkg = _state.value.packageName.ifBlank { return "" }
        val client = adbBridge.ensureAdbClient() ?: return ""
        return runCatching {
            val uid = client.execShell("dumpsys package ${AdbDeviceOps.shellQuote(pkg)} | grep -m1 userId=").trim()
                .substringAfter("userId=", "").takeWhile(Char::isDigit)
            if (uid.isEmpty()) return ""
            val tcpCnt = client.execShell("grep -c \" $uid \" /proc/net/tcp /proc/net/tcp6 2>/dev/null").trim()
                .lines().mapNotNull { it.substringAfterLast(':').trim().toIntOrNull() }.sum()
            "ADB live socket telemetry: uid=$uid, $tcpCnt active TCP/TCP6 sockets"
        }.getOrDefault("")
    }

    override suspend fun clearNetwork() = withContext(Dispatchers.IO) {
        callAgent(InspectorWire.CMD_CLEAR_NETWORK_LOG)
        _state.update { it.copy(networkRequests = emptyList()) }
    }
}
