package dev.ide.core.applog

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Classification of a crash or runtime error caught from a debug app without ADB. */
enum class AppCrashKind {
    LAUNCH_CRASH,
    CRASH,
    ANR,
    NATIVE,
    OOM,
    NON_FATAL;

    companion object {
        fun of(raw: String?): AppCrashKind = when (raw?.uppercase()) {
            "LAUNCH_CRASH" -> LAUNCH_CRASH
            "CRASH" -> CRASH
            "ANR" -> ANR
            "NATIVE" -> NATIVE
            "OOM" -> OOM
            "NON_FATAL" -> NON_FATAL
            else -> CRASH
        }
    }
}

/** One structured crash, ANR, exit-info event, or grouped non-fatal runtime error from a debug app. */
data class AppCrashRecord(
    val id: String,
    val kind: AppCrashKind,
    val timestampMs: Long,
    val packageName: String,
    val pid: Int = 0,
    val thread: String = "",
    val isLaunchCrash: Boolean = false,
    val activity: String = "",
    val exceptionClass: String = "",
    val message: String = "",
    val stackTrace: String = "",
    val breadcrumbs: List<String> = emptyList(),
    val sdkInt: Int = 0,
    val device: String = "",
    val fromExitInfo: Boolean = false,
)

/** One parsed stack-trace frame (`at pkg.Class.method(File.kt:42)`). */
data class CrashStackFrame(
    val raw: String,
    val className: String?,
    val methodName: String?,
    val fileName: String?,
    val lineNumber: Int,
    val isProjectHint: Boolean,
)

/**
 * Pure-JVM JSON codec and stack-trace parser for Zero-ADB crash & runtime error records produced by
 * `:applog-runtime`'s `IdeLogBridge`. Kept strictly API-26 safe (no `Path.of`, `List.of`, etc.).
 */
object CrashStackParser {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val FRAME_REGEX = Regex("""^\s*at\s+([A-Za-z0-9_$.<>]+)\.([A-Za-z0-9_$<>]+)\(([^:()]+)(?::(\d+))?\)\s*$""")
    private val FRAMEWORK_PREFIXES = listOf(
        "android.",
        "androidx.",
        "java.",
        "javax.",
        "kotlin.",
        "kotlinx.",
        "dalvik.",
        "com.android.",
        "sun.",
        "com.sun.",
        "libcore.",
        "org.json.",
        "org.jetbrains.",
        "dev.ide.applog.",
    )

    fun parseCrashJson(raw: String): AppCrashRecord? {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        val id = obj.str("id").ifBlank { return null }
        val pkg = obj.str("packageName")
        val kind = AppCrashKind.of(obj.str("kind"))
        val crumbs = runCatching {
            obj["breadcrumbs"]?.jsonArray?.mapNotNull { el ->
                (el as? JsonPrimitive)?.content
            }.orEmpty()
        }.getOrDefault(emptyList())
        return AppCrashRecord(
            id = id,
            kind = kind,
            timestampMs = obj.long("timestampMs"),
            packageName = pkg,
            pid = obj.int("pid"),
            thread = obj.str("thread"),
            isLaunchCrash = obj.bool("isLaunchCrash") || kind == AppCrashKind.LAUNCH_CRASH,
            activity = obj.str("activity"),
            exceptionClass = obj.str("exceptionClass"),
            message = obj.str("message"),
            stackTrace = obj.str("stackTrace"),
            breadcrumbs = crumbs,
            sdkInt = obj.int("sdkInt"),
            device = obj.str("device"),
            fromExitInfo = obj.bool("fromExitInfo"),
        )
    }

    fun toCrashJson(record: AppCrashRecord): String = toJsonObject(record).toString()

    internal fun toJsonObject(record: AppCrashRecord): JsonObject = buildJsonObject {
        put("id", record.id)
        put("kind", record.kind.name)
        put("timestampMs", record.timestampMs)
        put("packageName", record.packageName)
        put("pid", record.pid)
        put("thread", record.thread)
        put("isLaunchCrash", record.isLaunchCrash)
        put("activity", record.activity)
        put("exceptionClass", record.exceptionClass)
        put("message", record.message)
        put("stackTrace", record.stackTrace)
        put("breadcrumbs", buildJsonArray { record.breadcrumbs.forEach { add(JsonPrimitive(it)) } })
        put("sdkInt", record.sdkInt)
        put("device", record.device)
        put("fromExitInfo", record.fromExitInfo)
    }

    fun parseFrames(stackTrace: String, packageName: String): List<CrashStackFrame> {
        if (stackTrace.isBlank()) return emptyList()
        val out = ArrayList<CrashStackFrame>()
        for (line in stackTrace.lineSequence()) {
            val m = FRAME_REGEX.matchEntire(line) ?: continue
            val cls = m.groupValues[1]
            val method = m.groupValues[2]
            val file = m.groupValues[3].takeIf {
                it != "Unknown Source" && it != "Native Method"
            }
            val lineNum = m.groupValues[4].toIntOrNull() ?: 0
            out.add(
                CrashStackFrame(
                    raw = line.trim(),
                    className = cls,
                    methodName = method,
                    fileName = file,
                    lineNumber = lineNum,
                    isProjectHint = isLikelyProjectFrame(cls, packageName),
                ),
            )
        }
        return out
    }

    fun topProjectFrame(stackTrace: String, packageName: String): CrashStackFrame? {
        val frames = parseFrames(stackTrace, packageName)
        return frames.firstOrNull { it.isProjectHint && it.fileName != null }
            ?: frames.firstOrNull { it.fileName != null }
            ?: frames.firstOrNull()
    }

    fun isLikelyProjectFrame(className: String, packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg.isNotEmpty()) {
            if (className.startsWith("$pkg.") || className == pkg) return true
            // Handle common applicationIdSuffix variants (e.g. com.example.app.debug -> com.example.app).
            val stripped = pkg.substringBeforeLast(".debug").substringBeforeLast(".dev")
            if (stripped != pkg && stripped.contains('.') && className.startsWith("$stripped.")) return true
        }
        return FRAMEWORK_PREFIXES.none { className.startsWith(it) }
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content.orEmpty()

    private fun JsonObject.int(key: String): Int =
        this[key]?.jsonPrimitive?.intOrNull ?: 0

    private fun JsonObject.long(key: String): Long =
        this[key]?.jsonPrimitive?.longOrNull ?: 0L

    private fun JsonObject.bool(key: String): Boolean =
        this[key]?.jsonPrimitive?.booleanOrNull ?: false
}
