package dev.ide.ui.screens

import dev.ide.ui.backend.AnsiParser
import dev.ide.ui.backend.AnsiStyle

/** One styled text run inside a terminal line. */
data class TerminalSpan(val text: String, val style: AnsiStyle)

/** One terminal line composed of coalesced [TerminalSpan] runs. */
data class TerminalLine(val spans: List<TerminalSpan>) {
    fun plainText(): String = buildString {
        for (s in spans) append(s.text)
    }
}

/**
 * Pure Kotlin VT100/ANSI screen/scrollback buffer backed by [AnsiParser].
 * Preserves SGR foreground/background colors, bold/dim/italic/underline/inverse attributes, and handles
 * common CSI editing commands (`K` erase line, `J` erase display, `G` column, `C` forward, `D` back)
 * plus `\r`, `\n`, `\b`, and `\t`.
 */
class AnsiTerminalBuffer(
    private val maxLines: Int = 600,
) {
    private val parser = AnsiParser()
    private val history = ArrayList<TerminalLine>()
    private val tailBelow = ArrayList<TerminalLine>()
    private val currentChars = StringBuilder()
    private val currentStyles = ArrayList<AnsiStyle>()
    private var cursorCol = 0

    var revision: Int = 0
        private set

    fun feed(rawChunk: String) {
        if (rawChunk.isEmpty()) return
        parser.feed(
            rawChunk,
            csi = ::handleCsi,
            emit = { text, style -> emitStyled(text, style) },
        )
        revision++
    }

    private fun emitStyled(text: String, style: AnsiStyle) {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when (ch) {
                '\r' -> {
                    if (i + 1 < text.length && text[i + 1] == '\n') {
                        commitLine()
                        i++
                    } else {
                        cursorCol = 0
                    }
                }
                '\n' -> commitLine()
                '\b' -> if (cursorCol > 0) cursorCol--
                '\t' -> {
                    val spaces = 4 - (cursorCol % 4)
                    repeat(spaces) { writeChar(' ', style) }
                }
                else -> if (ch >= ' ') writeChar(ch, style)
            }
            i++
        }
    }

    private fun writeChar(ch: Char, style: AnsiStyle) {
        while (currentChars.length < cursorCol) {
            currentChars.append(' ')
            currentStyles.add(AnsiStyle.PLAIN)
        }
        if (cursorCol < currentChars.length) {
            currentChars.setCharAt(cursorCol, ch)
            currentStyles[cursorCol] = style
        } else {
            currentChars.append(ch)
            currentStyles.add(style)
        }
        cursorCol++
    }

    private fun handleCsi(final: Char, params: String) {
        val n = params.substringBefore(';').toIntOrNull()?.coerceAtLeast(0)
        when (final) {
            'A' -> moveCursorUp((n ?: 1).coerceAtLeast(1))
            'B' -> moveCursorDown((n ?: 1).coerceAtLeast(1))
            'K' -> when (n ?: 0) {
                0 -> {
                    if (cursorCol < currentChars.length) {
                        currentChars.setLength(cursorCol)
                        while (currentStyles.size > cursorCol) currentStyles.removeAt(currentStyles.lastIndex)
                    }
                }
                1 -> {
                    val limit = cursorCol.coerceAtMost(currentChars.length)
                    for (i in 0 until limit) {
                        currentChars.setCharAt(i, ' ')
                        currentStyles[i] = AnsiStyle.PLAIN
                    }
                }
                2 -> {
                    currentChars.setLength(0)
                    currentStyles.clear()
                    cursorCol = 0
                }
            }
            'J' -> when (n ?: 0) {
                2, 3 -> clear()
                0 -> {
                    if (cursorCol < currentChars.length) {
                        currentChars.setLength(cursorCol)
                        while (currentStyles.size > cursorCol) currentStyles.removeAt(currentStyles.lastIndex)
                    }
                    tailBelow.clear()
                }
            }
            'G' -> cursorCol = ((n ?: 1) - 1).coerceAtLeast(0)
            'C' -> cursorCol += (n ?: 1).coerceAtLeast(1)
            'D' -> cursorCol = (cursorCol - (n ?: 1).coerceAtLeast(1)).coerceAtLeast(0)
        }
    }

    private fun loadLine(line: TerminalLine) {
        currentChars.setLength(0)
        currentStyles.clear()
        for (span in line.spans) {
            currentChars.append(span.text)
            repeat(span.text.length) { currentStyles.add(span.style) }
        }
        cursorCol = cursorCol.coerceAtMost(currentChars.length)
    }

    private fun moveCursorUp(count: Int) {
        repeat(count) {
            if (history.isEmpty()) return
            tailBelow.add(0, snapshotCurrentLine())
            loadLine(history.removeAt(history.lastIndex))
        }
    }

    private fun moveCursorDown(count: Int) {
        repeat(count) {
            history.add(snapshotCurrentLine())
            if (history.size > maxLines) history.removeAt(0)
            if (tailBelow.isNotEmpty()) {
                loadLine(tailBelow.removeAt(0))
            } else {
                currentChars.setLength(0)
                currentStyles.clear()
                cursorCol = 0
            }
        }
    }

    private fun commitLine() {
        history.add(snapshotCurrentLine())
        if (history.size > maxLines) {
            history.removeAt(0)
        }
        if (tailBelow.isNotEmpty()) {
            loadLine(tailBelow.removeAt(0))
        } else {
            currentChars.setLength(0)
            currentStyles.clear()
        }
        cursorCol = 0
    }

    private fun snapshotCurrentLine(): TerminalLine {
        val len = currentChars.length
        if (len == 0) return TerminalLine(emptyList())
        val spans = ArrayList<TerminalSpan>()
        var runStart = 0
        var runStyle = currentStyles[0]
        for (i in 1 until len) {
            if (currentStyles[i] != runStyle) {
                spans.add(TerminalSpan(currentChars.substring(runStart, i), runStyle))
                runStart = i
                runStyle = currentStyles[i]
            }
        }
        spans.add(TerminalSpan(currentChars.substring(runStart, len), runStyle))
        return TerminalLine(spans)
    }

    fun appendSystemLine(text: String) {
        while (tailBelow.isNotEmpty()) {
            commitLine()
        }
        if (currentChars.isNotEmpty()) commitLine()
        val line = TerminalLine(listOf(TerminalSpan(text, AnsiStyle(fg = 8, flags = AnsiStyle.DIM))))
        history.add(line)
        if (history.size > maxLines) history.removeAt(0)
        revision++
    }

    fun snapshotLines(): List<TerminalLine> {
        if (currentChars.isEmpty() && tailBelow.isEmpty()) return history.toList()
        return ArrayList<TerminalLine>(history.size + 1 + tailBelow.size).apply {
            addAll(history)
            add(snapshotCurrentLine())
            addAll(tailBelow)
        }
    }

    fun plainText(): String = buildString {
        for (l in history) appendLine(l.plainText())
        if (currentChars.isNotEmpty() || tailBelow.isNotEmpty()) append(currentChars)
        for (l in tailBelow) {
            appendLine()
            append(l.plainText())
        }
    }

    fun clear() {
        history.clear()
        tailBelow.clear()
        currentChars.setLength(0)
        currentStyles.clear()
        cursorCol = 0
        revision++
    }
}

/** Map an [AnsiStyle] color code (0–15 palette, 16–231 cube, 232–255 gray ramp, or 24-bit RGB) to ARGB `0xFFRRGGBB`. */
internal fun ansiColorToArgb(code: Int): Long? {
    if (code == AnsiStyle.DEFAULT || code < 0) return null
    if (AnsiStyle.isRgb(code)) return 0xFF00_0000L or (code.toLong() and 0xFF_FFFFL)
    if (code in 0..15) return ANSI_16_PALETTE[code]
    if (code in 16..231) {
        val idx = code - 16
        val r = CUBE_LEVELS[(idx / 36) % 6]
        val g = CUBE_LEVELS[(idx / 6) % 6]
        val b = CUBE_LEVELS[idx % 6]
        return 0xFF00_0000L or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
    }
    if (code in 232..255) {
        val v = (8 + (code - 232) * 10).toLong()
        return 0xFF00_0000L or (v shl 16) or (v shl 8) or v
    }
    return null
}

private val CUBE_LEVELS = intArrayOf(0, 95, 135, 175, 215, 255)

private val ANSI_16_PALETTE = longArrayOf(
    0xFF1E_1E1EL, // 0 black
    0xFFCD_3131L, // 1 red
    0xFF0D_BC79L, // 2 green
    0xFFE5_E510L, // 3 yellow
    0xFF24_72C8L, // 4 blue
    0xFFBC_3FBCL, // 5 magenta
    0xFF11_A8CDL, // 6 cyan
    0xFFE5_E5E5L, // 7 white
    0xFF66_6666L, // 8 bright black (gray)
    0xFFF1_4C4CL, // 9 bright red
    0xFF23_D18BL, // 10 bright green
    0xFFF5_F543L, // 11 bright yellow
    0xFF3B_8EEAL, // 12 bright blue
    0xFFD6_70D6L, // 13 bright magenta
    0xFF29_B8DBL, // 14 bright cyan
    0xFFFF_FFFFL, // 15 bright white
)
