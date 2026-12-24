package dev.ide.ui.components

import dev.ide.ui.backend.BuildStepUi
import dev.ide.ui.backend.StepStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BuildAnalyzerModelTest {

    @Test
    fun classifiesCategoriesAndComputesParallelismAndCacheHit() {
        val steps = listOf(
            BuildStepUi(":app:compileKotlin", StepStatus.Done, 4_000L),
            BuildStepUi(":app:dexBuilderDebug", StepStatus.Done, 6_000L),
            BuildStepUi(":app:mergeDebugResources", StepStatus.UpToDate, 100L),
            BuildStepUi(":app:processDebugManifest", StepStatus.UpToDate, 50L),
            BuildStepUi(":app:packageDebug", StepStatus.Done, 1_000L),
            BuildStepUi(":app:lintDebug", StepStatus.Skipped, 0L),
        )
        val report = analyzeBuildSteps(steps, wallClockMs = 7_500L)
        assertEquals(3, report.executed)
        assertEquals(2, report.cached)
        assertEquals(1, report.skipped)
        assertEquals(0, report.failed)
        assertEquals(40, report.cacheHitPercent)
        assertEquals(11_150L, report.sumDurationMs)
        assertEquals(7_500L, report.wallClockMs)
        assertTrue(report.parallelismFactor > 1.4f, "expected >1.4x, got ${report.parallelismFactor}")
        assertEquals(BuildTaskCategory.DEX_R8, report.waterfall.first().category)
        assertEquals(":app:dexBuilderDebug", report.waterfall.first().step.name)
        assertTrue(report.warnings.any { "Bottleneck: dexBuilderDebug" in it.title })
        assertTrue(report.warnings.any { "Heavy DEX / R8" in it.title })
    }

    @Test
    fun flagsLowCacheReuseAndFailures() {
        val steps = listOf(
            BuildStepUi(":app:compileJava", StepStatus.Done, 1_200L),
            BuildStepUi(":app:compileKotlin", StepStatus.Done, 2_000L),
            BuildStepUi(":app:mergeResources", StepStatus.Done, 500L),
            BuildStepUi(":app:dexDebug", StepStatus.Failed, 800L),
            BuildStepUi(":app:packageDebug", StepStatus.UpToDate, 20L),
        )
        val report = analyzeBuildSteps(steps, wallClockMs = 4_500L)
        assertEquals(1, report.failed)
        assertEquals(25, report.cacheHitPercent)
        assertTrue(report.warnings.any { "1 task(s) failed" in it.title })
        assertTrue(report.warnings.any { "Low build cache reuse" in it.title })
        assertEquals(BuildTaskCategory.COMPILE, classifyBuildTask(":core:compileReleaseKotlin"))
        assertEquals(BuildTaskCategory.RESOURCES, classifyBuildTask(":app:mergeDebugResources"))
        assertEquals(BuildTaskCategory.PACKAGING, classifyBuildTask(":app:signReleaseApk"))
        assertEquals(BuildTaskCategory.TEST, classifyBuildTask(":app:testDebugUnitTest"))
    }
}
