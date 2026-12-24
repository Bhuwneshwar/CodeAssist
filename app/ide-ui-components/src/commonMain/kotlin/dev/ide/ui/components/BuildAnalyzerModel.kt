package dev.ide.ui.components

import dev.ide.ui.backend.BuildStepUi
import dev.ide.ui.backend.StepStatus

/** Coarse phase category inferred from a build task name for Build Analyzer grouping and colors. */
enum class BuildTaskCategory(val label: String) {
    COMPILE("Compile"),
    DEX_R8("DEX / R8"),
    RESOURCES("Resources"),
    PACKAGING("Packaging"),
    TEST("Tests"),
    OTHER("Other"),
}

enum class BuildWarningSeverity { INFO, WARNING }

data class BuildTaskCategoryStat(
    val category: BuildTaskCategory,
    val taskCount: Int,
    val executedCount: Int,
    val cachedCount: Int,
    val totalDurationMs: Long,
    val sharePercent: Int,
)

data class BuildAnalyzerWarning(
    val severity: BuildWarningSeverity,
    val title: String,
    val detail: String,
)

data class BuildWaterfallEntry(
    val step: BuildStepUi,
    val category: BuildTaskCategory,
    val sharePercent: Int,
    val barFraction: Float,
)

data class BuildAnalyzerReport(
    val executed: Int,
    val cached: Int,
    val skipped: Int,
    val failed: Int,
    val pending: Int,
    val running: Int,
    val sumDurationMs: Long,
    val wallClockMs: Long,
    val maxDurationMs: Long,
    val cacheHitPercent: Int,
    val parallelismFactor: Float,
    val categories: List<BuildTaskCategoryStat>,
    val warnings: List<BuildAnalyzerWarning>,
    val waterfall: List<BuildWaterfallEntry>,
)

internal fun classifyBuildTask(taskName: String): BuildTaskCategory {
    val name = taskName.substringAfterLast(':').lowercase()
    return when {
        "test" in name || "lint" in name || "check" in name -> BuildTaskCategory.TEST
        "dex" in name || "r8" in name || "minify" in name || "desugar" in name || "shrink" in name -> BuildTaskCategory.DEX_R8
        "compile" in name || "javac" in name || "kotlin" in name || "ksp" in name || "kapt" in name -> BuildTaskCategory.COMPILE
        "aapt" in name || "res" in name || "manifest" in name || "asset" in name || "merge" in name && "jni" !in name -> BuildTaskCategory.RESOURCES
        "pack" in name || "sign" in name || "zipalign" in name || "apk" in name || "bundle" in name || "aab" in name || "jni" in name -> BuildTaskCategory.PACKAGING
        else -> BuildTaskCategory.OTHER
    }
}

internal fun analyzeBuildSteps(
    steps: List<BuildStepUi>,
    wallClockMs: Long = 0L,
): BuildAnalyzerReport {
    var executed = 0
    var cached = 0
    var skipped = 0
    var failed = 0
    var pending = 0
    var running = 0
    var sumMs = 0L
    var maxMs = 0L

    val catBuckets = LinkedHashMap<BuildTaskCategory, IntArray>() // [count, exec, cached]
    val catDuration = LinkedHashMap<BuildTaskCategory, Long>()

    for (s in steps) {
        val cat = classifyBuildTask(s.name)
        val counts = catBuckets.getOrPut(cat) { IntArray(3) }
        counts[0]++
        when (s.status) {
            StepStatus.Done -> {
                executed++
                counts[1]++
            }
            StepStatus.UpToDate -> {
                cached++
                counts[2]++
            }
            StepStatus.NoSource, StepStatus.Skipped -> skipped++
            StepStatus.Failed -> failed++
            StepStatus.Pending -> pending++
            StepStatus.Running -> running++
        }
        val d = s.durationMs.coerceAtLeast(0L)
        if (d > 0L) {
            sumMs += d
            if (d > maxMs) maxMs = d
            catDuration[cat] = (catDuration[cat] ?: 0L) + d
        }
    }

    val actionable = executed + cached
    val cacheHitPercent = if (actionable == 0) 0 else (cached * 100) / actionable
    val effectiveWall = when {
        wallClockMs > 0L -> wallClockMs
        maxMs > 0L -> maxMs
        else -> 0L
    }
    val parallelism = if (effectiveWall > 0L && sumMs > 0L) {
        (sumMs.toFloat() / effectiveWall.toFloat()).coerceAtLeast(1f)
    } else 1f

    val categories = catBuckets.entries.map { (cat, c) ->
        val dur = catDuration[cat] ?: 0L
        val share = if (sumMs > 0L) ((dur * 100L) / sumMs).toInt() else 0
        BuildTaskCategoryStat(
            category = cat,
            taskCount = c[0],
            executedCount = c[1],
            cachedCount = c[2],
            totalDurationMs = dur,
            sharePercent = share,
        )
    }.sortedWith(compareByDescending<BuildTaskCategoryStat> { it.totalDurationMs }.thenByDescending { it.taskCount })

    val waterfall = steps
        .filter { it.durationMs > 0L || it.status == StepStatus.Failed || it.status == StepStatus.Running }
        .sortedByDescending { it.durationMs }
        .map { s ->
            val d = s.durationMs.coerceAtLeast(0L)
            val share = if (sumMs > 0L) ((d * 100L) / sumMs).toInt() else 0
            val frac = if (maxMs > 0L && d > 0L) (d.toFloat() / maxMs.toFloat()).coerceIn(0.03f, 1f) else 0f
            BuildWaterfallEntry(
                step = s,
                category = classifyBuildTask(s.name),
                sharePercent = share,
                barFraction = frac,
            )
        }

    val warnings = ArrayList<BuildAnalyzerWarning>()
    if (failed > 0) {
        val firstFail = steps.firstOrNull { it.status == StepStatus.Failed }?.name ?: "task"
        warnings += BuildAnalyzerWarning(
            severity = BuildWarningSeverity.WARNING,
            title = "$failed task(s) failed",
            detail = "Build stopped at $firstFail. Check the Problems or Log tab for details.",
        )
    }
    if (sumMs >= 3_000L && waterfall.isNotEmpty()) {
        val top = waterfall.first()
        if (top.sharePercent >= 35 || top.step.durationMs >= 5_000L) {
            warnings += BuildAnalyzerWarning(
                severity = BuildWarningSeverity.WARNING,
                title = "Bottleneck: ${top.step.name.substringAfterLast(':')}",
                detail = "Took ${formatAnalyzerDuration(top.step.durationMs)} (${top.sharePercent}% of total task time).",
            )
        }
    }
    if (actionable >= 4 && pending == 0 && running == 0 && cacheHitPercent < 40) {
        warnings += BuildAnalyzerWarning(
            severity = BuildWarningSeverity.INFO,
            title = "Low build cache reuse ($cacheHitPercent%)",
            detail = "$executed of $actionable tasks re-ran. Incremental builds reuse more cached outputs.",
        )
    }
    val dexMs = catDuration[BuildTaskCategory.DEX_R8] ?: 0L
    if (dexMs >= 5_000L) {
        warnings += BuildAnalyzerWarning(
            severity = BuildWarningSeverity.INFO,
            title = "Heavy DEX / R8 work (${formatAnalyzerDuration(dexMs)})",
            detail = "Keep debug builds unminified and check unused dependencies to speed up dexing.",
        )
    }

    return BuildAnalyzerReport(
        executed = executed,
        cached = cached,
        skipped = skipped,
        failed = failed,
        pending = pending,
        running = running,
        sumDurationMs = sumMs,
        wallClockMs = effectiveWall,
        maxDurationMs = maxMs,
        cacheHitPercent = cacheHitPercent,
        parallelismFactor = parallelism,
        categories = categories,
        warnings = warnings,
        waterfall = waterfall,
    )
}

internal fun formatAnalyzerDuration(ms: Long): String = when {
    ms < 1_000L -> "${ms}ms"
    ms < 60_000L -> "${ms / 1000}.${(ms % 1000) / 100}s"
    else -> "${ms / 60_000}m ${(ms % 60_000) / 1000}s"
}
