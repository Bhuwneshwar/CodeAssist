package dev.ide.ui.screens.terminal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TerminalSessionsModelTest {

    @Test
    fun managesMultiTabLifecycleAndSelectsNeighborOnClose() {
        val mgr = TerminalSessionManager()
        val t1 = mgr.createTab(TerminalBackendMode.Ubuntu, "/workspace")
        val t2 = mgr.createTab(TerminalBackendMode.Local, "/sdcard")
        val t3 = mgr.createTab(TerminalBackendMode.Ubuntu, "/workspace")

        assertEquals("Ubuntu #1", t1.title)
        assertEquals("Local #1", t2.title)
        assertEquals("Ubuntu #2", t3.title)
        assertEquals(t3.id, mgr.activeTabId)

        mgr.closeTab(t3.id)
        assertEquals(t2.id, mgr.activeTabId)

        mgr.selectTab(t1.id)
        mgr.closeTab(t1.id)
        assertEquals(t2.id, mgr.activeTabId)

        mgr.closeTab(t2.id)
        assertNull(mgr.activeTab)
    }

    @Test
    fun extractsCleanHttpUrlsFromTerminalOutput() {
        val urls = TerminalSessionManager.extractUrls(
            "Server ready at http://localhost:5173/app, docs: (https://kotlinlang.org/docs/home.html).",
        )
        assertEquals(
            listOf("http://localhost:5173/app", "https://kotlinlang.org/docs/home.html"),
            urls,
        )
        assertTrue(TerminalSessionManager.extractUrls("no urls here").isEmpty())
    }
}
