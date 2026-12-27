package dev.ide.ui.screens.browser

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ide.ui.backend.InAppBrowserController

const val BROWSER_START_URL = "about:androm-start"

data class BrowserBookmark(
    val title: String,
    val url: String,
    val group: String,
)

data class BrowserConsoleEntry(
    val id: Long,
    val level: String,
    val message: String,
    val source: String,
    val line: Int,
)

class BrowserTabState(
    val id: String,
    initialUrl: String = BROWSER_START_URL,
) {
    var url by mutableStateOf(initialUrl)
    var title by mutableStateOf(if (initialUrl == BROWSER_START_URL) "Start" else "New Tab")
    var progress by mutableStateOf(100)
    var canGoBack by mutableStateOf(false)
    var canGoForward by mutableStateOf(false)
    var desktopMode by mutableStateOf(false)
    var errorMessage by mutableStateOf<String?>(null)
    var controller by mutableStateOf<InAppBrowserController?>(null)
    val consoleEntries = mutableStateListOf<BrowserConsoleEntry>()
}

/**
 * Pure-KMP state & URL helpers for Androm Studio's separate inbuilt Developer Browser (`Screen.Browser`).
 */
object BrowserModel {

    val defaultBookmarks: List<BrowserBookmark> = listOf(
        BrowserBookmark("localhost:3000", "http://localhost:3000", "Local Servers"),
        BrowserBookmark("localhost:5173", "http://localhost:5173", "Local Servers"),
        BrowserBookmark("localhost:8080", "http://localhost:8080", "Local Servers"),
        BrowserBookmark("localhost:8000", "http://localhost:8000", "Local Servers"),
        BrowserBookmark("Android Developers", "https://developer.android.com", "Docs"),
        BrowserBookmark("Kotlin Docs", "https://kotlinlang.org/docs/home.html", "Docs"),
        BrowserBookmark("GitHub", "https://github.com", "Tools"),
        BrowserBookmark("Maven Central", "https://central.sonatype.com", "Tools"),
        BrowserBookmark("Stack Overflow", "https://stackoverflow.com", "Docs"),
    )

    private val localHostPrefixRegex = Regex("""^(localhost|127\.0\.0\.1|10\.0\.2\.2|\[::1])(:\d+)?(/.*)?$""", RegexOption.IGNORE_CASE)
    private val domainRegex = Regex("""^[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+(:\d+)?(/.*)?$""")

    /**
     * Normalize user address-bar input:
     * - blank -> [BROWSER_START_URL]
     * - explicit `http://` / `https://` / `about:` -> verbatim
     * - `localhost` / loopback -> `http://...`
     * - bare domain -> `https://...`
     * - free text -> Google search URL
     */
    fun normalizeAddressInput(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return BROWSER_START_URL
        if (trimmed.equals(BROWSER_START_URL, ignoreCase = true) || trimmed.equals("about:blank", ignoreCase = true)) {
            return trimmed.lowercase()
        }
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        if (localHostPrefixRegex.matches(trimmed)) return "http://$trimmed"
        if (!trimmed.contains(' ') && domainRegex.matches(trimmed)) return "https://$trimmed"
        return "https://www.google.com/search?q=${percentEncodeQuery(trimmed)}"
    }

    /** True if a navigation target stays safely inside the inbuilt WebView. */
    fun isAllowedWebScheme(url: String): Boolean {
        val scheme = url.substringBefore(':', "").lowercase()
        return scheme.isEmpty() || scheme in setOf("http", "https", "about", "data", "blob")
    }

    /** Cap console entries without losing newest diagnostics. */
    fun trimConsole(entries: MutableList<BrowserConsoleEntry>, max: Int = 200) {
        if (entries.size > max) {
            entries.subList(0, entries.size - max).clear()
        }
    }

    private fun percentEncodeQuery(value: String): String = buildString(value.length * 2) {
        for (b in value.encodeToByteArray()) {
            val c = b.toInt() and 0xFF
            when {
                c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c in '0'.code..'9'.code ||
                    c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code -> append(c.toChar())
                c == ' '.code -> append('+')
                else -> {
                    val hex = "0123456789ABCDEF"
                    append('%')
                    append(hex[c ushr 4])
                    append(hex[c and 0x0F])
                }
            }
        }
    }
}

class BrowserSessionManager {
    val tabs = mutableStateListOf<BrowserTabState>()
    val customBookmarks = mutableStateListOf<BrowserBookmark>()
    var activeTabId by mutableStateOf<String?>(null)
    private var seq = 0
    private var consoleSeq = 0L

    val activeTab: BrowserTabState?
        get() = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull()

    fun createTab(initialUrl: String = BROWSER_START_URL): BrowserTabState {
        val tab = BrowserTabState(id = "tab-${++seq}", initialUrl = initialUrl)
        tabs.add(tab)
        activeTabId = tab.id
        return tab
    }

    fun selectTab(id: String) {
        if (tabs.any { it.id == id }) activeTabId = id
    }

    fun closeTab(id: String) {
        val idx = tabs.indexOfFirst { it.id == id }
        if (idx < 0) return
        val removed = tabs.removeAt(idx)
        removed.controller = null
        if (activeTabId == id) {
            activeTabId = when {
                tabs.isEmpty() -> null
                idx < tabs.size -> tabs[idx].id
                else -> tabs.last().id
            }
        }
    }

    fun openUrl(url: String) {
        val normalized = BrowserModel.normalizeAddressInput(url)
        val cur = activeTab
        if (cur == null) {
            createTab(normalized)
        } else if (cur.url == BROWSER_START_URL) {
            cur.url = normalized
            cur.errorMessage = null
        } else {
            createTab(normalized)
        }
    }

    fun toggleBookmark(title: String, url: String) {
        if (url == BROWSER_START_URL || url.isBlank()) return
        val existingIdx = customBookmarks.indexOfFirst { it.url == url }
        if (existingIdx >= 0) {
            customBookmarks.removeAt(existingIdx)
        } else {
            customBookmarks.add(0, BrowserBookmark(title.ifBlank { url }, url, "Saved"))
        }
    }

    fun isBookmarked(url: String): Boolean =
        customBookmarks.any { it.url == url } || BrowserModel.defaultBookmarks.any { it.url == url }

    fun appendConsole(tab: BrowserTabState, level: String, message: String, source: String, line: Int) {
        tab.consoleEntries.add(BrowserConsoleEntry(++consoleSeq, level, message, source, line))
        BrowserModel.trimConsole(tab.consoleEntries)
    }
}
