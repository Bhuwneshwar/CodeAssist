package dev.ide.core.applog

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CrashStackParserTest {

    @Test
    fun roundTripsCrashJsonWithSpecialChars() {
        val original = AppCrashRecord(
            id = "1700_101_1",
            kind = AppCrashKind.LAUNCH_CRASH,
            timestampMs = 1_700_000_000_123L,
            packageName = "com.rebyb.demo",
            pid = 101,
            thread = "main",
            isLaunchCrash = true,
            activity = "com.rebyb.demo.MainActivity",
            exceptionClass = "java.lang.IllegalStateException",
            message = "bad \"state\"\twith\nnewline",
            stackTrace = "FATAL EXCEPTION: main\n\tat com.rebyb.demo.MainActivity.onCreate(MainActivity.kt:42)",
            breadcrumbs = listOf("D/Init: step 1", "W/Net: timeout"),
            sdkInt = 35,
            device = "Samsung SM-S928B",
            fromExitInfo = false,
        )
        val encoded = CrashStackParser.toCrashJson(original)
        val decoded = CrashStackParser.parseCrashJson(encoded)
        assertNotNull(decoded)
        assertEquals(original, decoded)
    }

    @Test
    fun parsesFramesAndSelectsTopProjectFrame() {
        val trace = """
            FATAL EXCEPTION: main
            java.lang.NullPointerException: Attempt to invoke virtual method
                at android.os.Handler.dispatchMessage(Handler.java:106)
                at kotlinx.coroutines.DispatchedTask.run(DispatchedTask.kt:108)
                at com.rebyb.demo.ui.HomeScreenKt.HomeScreen(HomeScreen.kt:88)
                at com.rebyb.demo.MainActivity.onCreate(MainActivity.kt:27)
                at java.lang.reflect.Method.invoke(Native Method)
        """.trimIndent()

        val frames = CrashStackParser.parseFrames(trace, "com.rebyb.demo.debug")
        assertEquals(5, frames.size)
        assertFalse(frames[0].isProjectHint)
        assertFalse(frames[1].isProjectHint)
        assertTrue(frames[2].isProjectHint)
        assertTrue(frames[3].isProjectHint)
        assertFalse(frames[4].isProjectHint)
        assertEquals(null, frames[4].fileName)

        val top = CrashStackParser.topProjectFrame(trace, "com.rebyb.demo.debug")
        assertNotNull(top)
        assertEquals("HomeScreen.kt", top.fileName)
        assertEquals(88, top.lineNumber)
    }

    @Test
    fun crashHistoryStorePersistsDedupesCapsAndClearsByPackage() {
        val dir = Files.createTempDirectory("crash-store-test").toFile()
        try {
            val file = dir.resolve("crashes.json")
            val store = CrashHistoryStore(file, maxEntries = 3)
            val r1 = AppCrashRecord("id1", AppCrashKind.LAUNCH_CRASH, 100L, "com.app.a", exceptionClass = "E1")
            val r2 = AppCrashRecord("id2", AppCrashKind.ANR, 200L, "com.app.a", exceptionClass = "E2", fromExitInfo = true)
            val r3 = AppCrashRecord("id3", AppCrashKind.CRASH, 300L, "com.app.b", exceptionClass = "E3")
            val r4 = AppCrashRecord("id4", AppCrashKind.NON_FATAL, 400L, "com.app.a", exceptionClass = "E4")

            assertTrue(store.record(r1))
            assertFalse(store.record(r1)) // duplicate ignored
            assertTrue(store.record(r2))
            assertTrue(store.record(r3))
            assertTrue(store.record(r4)) // caps to 3 newest: r4, r3, r2

            val reloaded = CrashHistoryStore(file, maxEntries = 3)
            val aCrashes = reloaded.listFor(setOf("com.app.a"))
            assertEquals(listOf("id4", "id2"), aCrashes.map { it.id })
            assertEquals(listOf("id3"), reloaded.listFor(setOf("com.app.b")).map { it.id })

            reloaded.clear(setOf("com.app.a"))
            assertTrue(reloaded.listFor(setOf("com.app.a")).isEmpty())
            assertEquals(listOf("id3"), reloaded.listFor(setOf("com.app.b")).map { it.id })
        } finally {
            dir.deleteRecursively()
        }
    }
}
