package dev.ide.ui.components

import dev.ide.ui.backend.AppCrashKindUi
import dev.ide.ui.backend.AppCrashUi
import dev.ide.ui.backend.CrashFilter
import dev.ide.ui.backend.CrashStackFrameUi
import dev.ide.ui.backend.filterCrashes
import dev.ide.ui.backend.formatCrashAiPrompt
import dev.ide.ui.backend.formatCrashReport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CrashBridgeModelTest {

    private val launchCrash = AppCrashUi(
        id = "c1",
        kind = AppCrashKindUi.LAUNCH_CRASH,
        timestampMs = 1_000L,
        timeLabel = "10:00:01",
        packageName = "com.example.demo",
        pid = 42,
        thread = "main",
        isLaunchCrash = true,
        activity = "com.example.demo.MainActivity",
        exceptionClass = "java.lang.NullPointerException",
        message = "tvTitle was null",
        stackTrace = "at com.example.demo.MainActivity.onCreate(MainActivity.kt:24)",
        topProjectFrame = CrashStackFrameUi(
            raw = "at com.example.demo.MainActivity.onCreate(MainActivity.kt:24)",
            className = "com.example.demo.MainActivity",
            methodName = "onCreate",
            fileName = "MainActivity.kt",
            lineNumber = 24,
            isProjectHint = true,
        ),
        breadcrumbs = listOf("I/App: started"),
        sdkInt = 35,
        device = "Pixel 9",
    )

    private val anr = AppCrashUi(
        id = "c2",
        kind = AppCrashKindUi.ANR,
        timestampMs = 2_000L,
        packageName = "com.example.demo",
        exceptionClass = "Application Not Responding (ANR)",
        fromExitInfo = true,
    )

    private val nonFatal = AppCrashUi(
        id = "c3",
        kind = AppCrashKindUi.NON_FATAL,
        timestampMs = 3_000L,
        packageName = "com.example.demo",
        exceptionClass = "java.io.IOException",
        message = "timeout",
    )

    @Test
    fun filtersCrashesByKindCorrectly() {
        val all = listOf(launchCrash, anr, nonFatal)
        assertEquals(listOf("c1", "c2", "c3"), filterCrashes(all, CrashFilter.All).map { it.id })
        assertEquals(listOf("c1"), filterCrashes(all, CrashFilter.Launch).map { it.id })
        assertEquals(listOf("c1"), filterCrashes(all, CrashFilter.Crash).map { it.id })
        assertEquals(listOf("c2"), filterCrashes(all, CrashFilter.AnrNative).map { it.id })
        assertEquals(listOf("c3"), filterCrashes(all, CrashFilter.NonFatal).map { it.id })
    }

    @Test
    fun formatsCrashReportAndAiPrompt() {
        val report = formatCrashReport(launchCrash)
        assertTrue(report.contains("[LAUNCH CRASH]"))
        assertTrue(report.contains("java.lang.NullPointerException: tvTitle was null"))
        assertTrue(report.contains("I/App: started"))
        assertTrue(report.contains("API 35"))

        val prompt = formatCrashAiPrompt(launchCrash)
        assertTrue(prompt.contains("launch crash"))
        assertTrue(prompt.contains("MainActivity.kt:24"))
    }
}
