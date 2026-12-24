package dev.ide.core.inspector

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Pure-JVM wire constants and JSON parsers for the `:applog-runtime` bidirectional App Inspector Binder agent.
 * Keep transaction/command codes strictly in sync with `dev.ide.applog.IdeLogBridge` & `IdeInspectorAgent`.
 */
object InspectorWire {
    const val AGENT_BINDER_DESCRIPTOR = "dev.ide.applog.IAppInspector"
    const val TXN_REGISTER_AGENT = 2

    const val CMD_GET_OVERVIEW = 1
    const val CMD_LIST_DATABASES = 2
    const val CMD_QUERY_DATABASE = 3
    const val CMD_LIST_SHARED_PREFS = 4
    const val CMD_EDIT_SHARED_PREF = 5
    const val CMD_DUMP_LAYOUT = 6
    const val CMD_GET_NETWORK_LOG = 7
    const val CMD_CLEAR_NETWORK_LOG = 8
    const val CMD_GET_PROFILER_SAMPLE = 9
    const val CMD_FORCE_GC = 10
    const val CMD_SOFT_DEBUG_SET_BREAKPOINTS = 11
    const val CMD_SOFT_DEBUG_GET_STATE = 12
    const val CMD_SOFT_DEBUG_RESUME = 13

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    data class OverviewData(
        val packageName: String = "",
        val pid: Int = 0,
        val activityName: String = "",
        val heapUsedMb: Int = 0,
        val heapMaxMb: Int = 0,
        val threads: List<String> = emptyList(),
    )

    data class DbTableData(val name: String, val rowCount: Int, val createSql: String)
    data class DatabaseData(val name: String, val sizeBytes: Long, val tables: List<DbTableData>)

    data class SqlQueryData(
        val columns: List<String> = emptyList(),
        val rows: List<List<String>> = emptyList(),
        val rowCount: Int = 0,
        val durationMs: Long = 0,
        val message: String? = null,
        val error: String? = null,
    )

    data class SharedPrefEntryData(val key: String, val type: String, val value: String)
    data class SharedPrefFileData(val name: String, val entries: List<SharedPrefEntryData>)

    data class LayoutNodeData(
        val id: String,
        val className: String,
        val viewId: String?,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val visibility: String,
        val text: String?,
        val contentDesc: String?,
        val clickable: Boolean,
        val enabled: Boolean,
        val alpha: Float,
        val padding: List<Int>,
        val children: List<LayoutNodeData>,
        val isCompose: Boolean = false,
        val semantics: String? = null,
    )

    data class LayoutSnapshotData(
        val activityName: String = "",
        val screenWidth: Int = 1080,
        val screenHeight: Int = 2400,
        val root: LayoutNodeData? = null,
    )

    data class NetworkEntryData(
        val id: Long,
        val timestampMs: Long,
        val method: String,
        val url: String,
        val statusCode: Int,
        val durationMs: Long,
        val requestHeaders: String,
        val responseHeaders: String,
        val requestPreview: String,
        val responsePreview: String,
        val source: String,
    )

    fun parseError(raw: String): String? = parseObj(raw)?.strOrNull("error")

    fun parseOverview(raw: String): OverviewData {
        val obj = parseObj(raw) ?: return OverviewData()
        return OverviewData(
            packageName = obj.str("packageName"),
            pid = obj.int("pid"),
            activityName = obj.str("activityName"),
            heapUsedMb = obj.int("heapUsedMb"),
            heapMaxMb = obj.int("heapMaxMb"),
            threads = obj.arr("threads").mapNotNull { it.jsonPrimitive.content },
        )
    }

    fun parseDatabases(raw: String): List<DatabaseData> {
        val obj = parseObj(raw) ?: return emptyList()
        return obj.arr("databases").mapNotNull { el ->
            val db = el as? JsonObject ?: return@mapNotNull null
            DatabaseData(
                name = db.str("name"),
                sizeBytes = db.long("sizeBytes"),
                tables = db.arr("tables").mapNotNull { t ->
                    val tobj = t as? JsonObject ?: return@mapNotNull null
                    DbTableData(
                        name = tobj.str("name"),
                        rowCount = tobj.int("rowCount"),
                        createSql = tobj.str("sql"),
                    )
                },
            )
        }
    }

    fun parseSqlResult(raw: String): SqlQueryData {
        val obj = parseObj(raw) ?: return SqlQueryData(error = "Invalid inspector payload")
        val err = obj.strOrNull("error")
        if (err != null) return SqlQueryData(error = err, durationMs = obj.long("durationMs"))
        val cols = obj.arr("columns").map { it.jsonPrimitive.content }
        val rows = obj.arr("rows").map { rowEl ->
            (rowEl as? JsonArray)?.map { cell -> cell.jsonPrimitive.content }.orEmpty()
        }
        return SqlQueryData(
            columns = cols,
            rows = rows,
            rowCount = obj.int("rowCount"),
            durationMs = obj.long("durationMs"),
            message = obj.strOrNull("message"),
        )
    }

    fun parseSharedPrefs(raw: String): List<SharedPrefFileData> {
        val obj = parseObj(raw) ?: return emptyList()
        return obj.arr("files").mapNotNull { el ->
            val f = el as? JsonObject ?: return@mapNotNull null
            SharedPrefFileData(
                name = f.str("name"),
                entries = f.arr("entries").mapNotNull { e ->
                    val eo = e as? JsonObject ?: return@mapNotNull null
                    SharedPrefEntryData(
                        key = eo.str("key"),
                        type = eo.str("type"),
                        value = eo.str("value"),
                    )
                },
            )
        }
    }

    fun parseLayoutSnapshot(raw: String): LayoutSnapshotData {
        val obj = parseObj(raw) ?: return LayoutSnapshotData()
        val rootObj = obj["root"] as? JsonObject
        return LayoutSnapshotData(
            activityName = obj.str("activityName"),
            screenWidth = obj.int("screenWidth").takeIf { it > 0 } ?: 1080,
            screenHeight = obj.int("screenHeight").takeIf { it > 0 } ?: 2400,
            root = rootObj?.let { parseNode(it) },
        )
    }

    private fun parseNode(obj: JsonObject): LayoutNodeData = LayoutNodeData(
        id = obj.str("id"),
        className = obj.str("cls"),
        viewId = obj.strOrNull("viewId")?.takeIf { it.isNotEmpty() },
        left = obj.int("l"),
        top = obj.int("t"),
        right = obj.int("r"),
        bottom = obj.int("b"),
        visibility = obj.str("vis").ifEmpty { "VISIBLE" },
        text = obj.strOrNull("text")?.takeIf { it.isNotEmpty() },
        contentDesc = obj.strOrNull("desc")?.takeIf { it.isNotEmpty() },
        clickable = obj.bool("clickable"),
        enabled = obj.bool("enabled", default = true),
        alpha = obj["alpha"]?.jsonPrimitive?.floatOrNull ?: 1f,
        padding = obj.arr("pad").mapNotNull { it.jsonPrimitive.intOrNull },
        children = obj.arr("ch").mapNotNull { (it as? JsonObject)?.let(::parseNode) },
        isCompose = obj.bool("isCompose"),
        semantics = obj.strOrNull("semantics")?.takeIf { it.isNotEmpty() },
    )

    fun parseNetworkLogs(raw: String): List<NetworkEntryData> {
        val obj = parseObj(raw) ?: return emptyList()
        return obj.arr("requests").mapNotNull { el ->
            val ro = el as? JsonObject ?: return@mapNotNull null
            NetworkEntryData(
                id = ro.long("id"),
                timestampMs = ro.long("ts"),
                method = ro.str("method"),
                url = ro.str("url"),
                statusCode = ro.int("status"),
                durationMs = ro.long("durationMs"),
                requestHeaders = ro.str("reqHeaders"),
                responseHeaders = ro.str("resHeaders"),
                requestPreview = ro.str("reqBody"),
                responsePreview = ro.str("resBody"),
                source = ro.str("source"),
            )
        }
    }

    data class SoftDebugStateData(
        val enabled: Boolean = false,
        val paused: Boolean = false,
        val file: String = "",
        val line: Int = -1,
        val thread: String = "",
        val breakpointCount: Int = 0,
        val locals: Map<String, String> = emptyMap(),
        val frames: List<String> = emptyList(),
    )

    fun parseSoftDebugState(raw: String): SoftDebugStateData {
        val obj = parseObj(raw) ?: return SoftDebugStateData()
        val localsObj = obj["locals"] as? JsonObject
        val localsMap = LinkedHashMap<String, String>()
        localsObj?.entries?.forEach { (k, v) ->
            localsMap[k] = runCatching { v.jsonPrimitive.content }.getOrDefault(v.toString())
        }
        return SoftDebugStateData(
            enabled = obj.bool("enabled"),
            paused = obj.bool("paused"),
            file = obj.str("file"),
            line = obj.int("line").let { if (obj["line"] == null) -1 else it },
            thread = obj.str("thread"),
            breakpointCount = obj.int("breakpointCount"),
            locals = localsMap,
            frames = obj.arr("frames").mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() },
        )
    }

    private fun parseObj(raw: String): JsonObject? = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
    private fun JsonObject.str(k: String): String = this[k]?.jsonPrimitive?.content.orEmpty()
    private fun JsonObject.strOrNull(k: String): String? = this[k]?.jsonPrimitive?.content
    private fun JsonObject.int(k: String): Int = this[k]?.jsonPrimitive?.intOrNull ?: 0
    private fun JsonObject.long(k: String): Long = this[k]?.jsonPrimitive?.longOrNull ?: 0L
    private fun JsonObject.bool(k: String, default: Boolean = false): Boolean = this[k]?.jsonPrimitive?.booleanOrNull ?: default
    private fun JsonObject.arr(k: String): JsonArray = (this[k] as? JsonArray) ?: JsonArray(emptyList())
}
