package dev.ide.core.profiler

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.math.roundToInt

/**
 * Pure-JVM profiler telemetry wire & `dumpsys` output parser.
 * Supports both in-process `:applog-runtime` Binder JSON snapshots and fallback Wireless ADB `dumpsys meminfo`,
 * `dumpsys gfxinfo`, and `ps` snapshots so any app on the device can be profiled cleanly.
 */
object ProfilerWire {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    data class ThreadInfo(val name: String, val state: String)

    data class ProfilerSample(
        val timestampMs: Long = System.currentTimeMillis(),
        val source: String = "binder",
        val fps: Float = 0f,
        val totalFrames: Int = 0,
        val jankyFrames: Int = 0,
        val p95FrameMs: Float = 0f,
        val javaHeapUsedMb: Float = 0f,
        val javaHeapMaxMb: Float = 0f,
        val nativeHeapMb: Float = 0f,
        val pssTotalMb: Float = 0f,
        val cpuPercent: Float = 0f,
        val threadCount: Int = 0,
        val threads: List<ThreadInfo> = emptyList(),
    )

    data class MeminfoSnapshot(
        val javaHeapMb: Float = 0f,
        val nativeHeapMb: Float = 0f,
        val pssTotalMb: Float = 0f,
    )

    data class GfxSnapshot(
        val totalFrames: Int = 0,
        val jankyFrames: Int = 0,
        val p95FrameMs: Float = 0f,
        val fps: Float = 0f,
    )

    fun parseBinderSample(rawJson: String): ProfilerSample? {
        val obj = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        if (obj["error"] != null) return null
        val threads = (obj["threads"] as? JsonArray)?.mapNotNull { el ->
            val to = el as? JsonObject ?: return@mapNotNull null
            ThreadInfo(
                name = to["name"]?.jsonPrimitive?.content.orEmpty(),
                state = to["state"]?.jsonPrimitive?.content.orEmpty(),
            )
        }.orEmpty()
        return ProfilerSample(
            timestampMs = obj["ts"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis(),
            source = "binder",
            fps = obj["fps"]?.jsonPrimitive?.floatOrNull ?: 0f,
            totalFrames = obj["totalFrames"]?.jsonPrimitive?.intOrNull ?: 0,
            jankyFrames = obj["jankyFrames"]?.jsonPrimitive?.intOrNull ?: 0,
            p95FrameMs = obj["p95FrameMs"]?.jsonPrimitive?.floatOrNull ?: 0f,
            javaHeapUsedMb = obj["javaUsedMb"]?.jsonPrimitive?.floatOrNull ?: 0f,
            javaHeapMaxMb = obj["javaMaxMb"]?.jsonPrimitive?.floatOrNull ?: 0f,
            nativeHeapMb = obj["nativeUsedMb"]?.jsonPrimitive?.floatOrNull ?: 0f,
            pssTotalMb = obj["pssTotalMb"]?.jsonPrimitive?.floatOrNull ?: 0f,
            cpuPercent = obj["cpuPct"]?.jsonPrimitive?.floatOrNull ?: 0f,
            threadCount = obj["threadCount"]?.jsonPrimitive?.intOrNull ?: threads.size,
            threads = threads,
        )
    }

    /** Parse `dumpsys meminfo <pkg>` App Summary & TOTAL PSS lines into MB floats. */
    fun parseDumpsysMeminfo(raw: String): MeminfoSnapshot {
        var javaKb = 0f
        var nativeKb = 0f
        var totalKb = 0f
        val javaRe = Regex("""Java Heap:\s+(\d+)""", RegexOption.IGNORE_CASE)
        val nativeRe = Regex("""Native Heap:\s+(\d+)""", RegexOption.IGNORE_CASE)
        val totalPssRe = Regex("""TOTAL\s+PSS:\s+(\d+)|^\s*TOTAL\s+(\d+)""", RegexOption.IGNORE_CASE)
        for (line in raw.lineSequence()) {
            javaRe.find(line)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.let { javaKb = it }
            nativeRe.find(line)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.let { nativeKb = it }
            totalPssRe.find(line)?.let { m ->
                val v = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }?.toFloatOrNull()
                if (v != null && v > 0f) totalKb = v
            }
        }
        return MeminfoSnapshot(
            javaHeapMb = round1(javaKb / 1024f),
            nativeHeapMb = round1(nativeKb / 1024f),
            pssTotalMb = round1(totalKb / 1024f),
        )
    }

    /** Parse `dumpsys gfxinfo <pkg>` summary section. */
    fun parseDumpsysGfxinfo(raw: String): GfxSnapshot {
        var total = 0
        var janky = 0
        var p95 = 0f
        val totalRe = Regex("""Total frames rendered:\s*(\d+)""", RegexOption.IGNORE_CASE)
        val jankyRe = Regex("""Janky frames:\s*(\d+)""", RegexOption.IGNORE_CASE)
        val p95Re = Regex("""95th percentile:\s*(\d+(?:\.\d+)?)ms""", RegexOption.IGNORE_CASE)
        for (line in raw.lineSequence()) {
            totalRe.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { total = it }
            jankyRe.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { janky = it }
            p95Re.find(line)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.let { p95 = it }
        }
        val estimatedFps = when {
            total == 0 -> 0f
            p95 > 0f -> (1000f / p95.coerceAtLeast(8.3f)).coerceIn(0f, 120f)
            else -> (60f * (1f - (janky.toFloat() / total.coerceAtLeast(1)))).coerceIn(0f, 60f)
        }
        return GfxSnapshot(
            totalFrames = total,
            jankyFrames = janky,
            p95FrameMs = round1(p95),
            fps = round1(estimatedFps),
        )
    }

    /** Parse CPU % for [packageName] from `ps -A -o PID,%CPU,ARGS` output. */
    fun parsePsCpu(packageName: String, raw: String): Float {
        if (packageName.isBlank()) return 0f
        for (line in raw.lineSequence()) {
            if (!line.contains(packageName)) continue
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 2) {
                parts[1].toFloatOrNull()?.let { return round1(it) }
            }
        }
        return 0f
    }

    private fun round1(v: Float): Float = (v * 10f).roundToInt() / 10f
}
