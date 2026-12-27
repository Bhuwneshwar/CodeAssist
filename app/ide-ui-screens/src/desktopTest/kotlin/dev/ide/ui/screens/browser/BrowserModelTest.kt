package dev.ide.ui.screens.browser

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowserModelTest {

    @Test
    fun normalizesLocalhostDomainsUrlsAndSearches() {
        assertEquals(BROWSER_START_URL, BrowserModel.normalizeAddressInput(""))
        assertEquals("http://localhost:5173/app", BrowserModel.normalizeAddressInput("localhost:5173/app"))
        assertEquals("http://127.0.0.1:8080", BrowserModel.normalizeAddressInput("127.0.0.1:8080"))
        assertEquals("https://developer.android.com", BrowserModel.normalizeAddressInput("developer.android.com"))
        assertEquals("https://example.com/a", BrowserModel.normalizeAddressInput("https://example.com/a"))
        assertEquals(
            "https://www.google.com/search?q=kotlin+coroutines+flow",
            BrowserModel.normalizeAddressInput("kotlin coroutines flow"),
        )
    }

    @Test
    fun enforcesSafeWebSchemesAndCapsConsoleEntries() {
        assertTrue(BrowserModel.isAllowedWebScheme("https://github.com"))
        assertTrue(BrowserModel.isAllowedWebScheme("http://localhost:3000"))
        assertTrue(BrowserModel.isAllowedWebScheme(BROWSER_START_URL))
        assertFalse(BrowserModel.isAllowedWebScheme("intent://scan/#Intent;end"))
        assertFalse(BrowserModel.isAllowedWebScheme("tel:+123456"))

        val mgr = BrowserSessionManager()
        val tab = mgr.createTab()
        repeat(250) { i ->
            mgr.appendConsole(tab, "ERROR", "msg-$i", "app.js", i)
        }
        assertEquals(200, tab.consoleEntries.size)
        assertEquals("msg-249", tab.consoleEntries.last().message)
    }
}
