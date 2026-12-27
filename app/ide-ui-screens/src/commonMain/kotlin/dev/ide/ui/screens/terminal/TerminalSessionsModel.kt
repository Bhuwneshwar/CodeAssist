package dev.ide.ui.screens.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ide.ui.backend.AdbStreamSession
import dev.ide.ui.screens.AnsiTerminalBuffer

enum class TerminalBackendMode(val label: String, val prompt: String) {
    Ubuntu("Ubuntu", "ubuntu$"),
    Local("Local", "$"),
    Adb("ADB", "adb$"),
}

class TerminalTabState(
    val id: String,
    val title: String,
    val mode: TerminalBackendMode,
    workDir: String?,
    maxLines: Int = 800,
) {
    val buffer = AnsiTerminalBuffer(maxLines)
    val history = mutableStateListOf<String>()
    var workDir by mutableStateOf(workDir)
    var bufferRev by mutableStateOf(0)
    var starting by mutableStateOf(false)
    var session by mutableStateOf<AdbStreamSession?>(null)
    var detectedUrls by mutableStateOf<List<String>>(emptyList())
}

/**
 * Multi-tab session holder keeping terminal shells alive while the user switches between
 * `Screen.Terminal`, `Screen.Editor`, and `Screen.Browser`.
 */
class TerminalSessionManager {
    val tabs = mutableStateListOf<TerminalTabState>()
    var activeTabId by mutableStateOf<String?>(null)
    var fontScale by mutableStateOf(1.0f)

    private var seq = 0
    private val counters = mutableMapOf<TerminalBackendMode, Int>()

    val activeTab: TerminalTabState?
        get() = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull()

    fun createTab(
        mode: TerminalBackendMode,
        workDir: String? = null,
    ): TerminalTabState {
        val nextId = "term-${++seq}"
        val num = (counters[mode] ?: 0) + 1
        counters[mode] = num
        val tab = TerminalTabState(
            id = nextId,
            title = "${mode.label} #$num",
            mode = mode,
            workDir = workDir,
        )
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
        runCatching { removed.session?.close() }
        removed.session = null
        if (activeTabId == id) {
            activeTabId = when {
                tabs.isEmpty() -> null
                idx < tabs.size -> tabs[idx].id
                else -> tabs.last().id
            }
        }
    }

    fun adjustFontScale(delta: Float) {
        fontScale = (fontScale + delta).coerceIn(0.75f, 1.8f)
    }

    fun disposeAll() {
        tabs.forEach { tab ->
            runCatching { tab.session?.close() }
            tab.session = null
        }
        tabs.clear()
        activeTabId = null
    }

    companion object {
        private val urlRegex = Regex("""https?://[^\s"'<>)\]]+""")

        /** Extract unique HTTP/HTTPS URLs from terminal output (stripping trailing punctuation). */
        fun extractUrls(text: String, max: Int = 6): List<String> {
            val found = LinkedHashSet<String>()
            for (m in urlRegex.findAll(text)) {
                val cleaned = m.value.trimEnd('.', ',', ';', ':', '!', '?')
                if (cleaned.length > 8) found.add(cleaned)
                if (found.size >= max) break
            }
            return found.toList()
        }
    }
}
