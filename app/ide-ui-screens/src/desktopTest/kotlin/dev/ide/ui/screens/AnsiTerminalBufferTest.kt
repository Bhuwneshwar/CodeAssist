package dev.ide.ui.screens

import dev.ide.ui.backend.AnsiStyle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnsiTerminalBufferTest {

    @Test
    fun preservesAnsiColorsAndAttributesAcrossChunks() {
        val buf = AnsiTerminalBuffer(maxLines = 10)
        buf.feed("\u001b[1;32mPASS\u001b[0m plain\r\n")
        val lines = buf.snapshotLines()
        assertEquals(1, lines.size)
        assertEquals("PASS plain", lines[0].plainText())
        val first = lines[0].spans[0]
        assertEquals("PASS", first.text)
        assertEquals(2, first.style.fg)
        assertTrue(first.style.has(AnsiStyle.BOLD))
        assertEquals(AnsiStyle.PLAIN, lines[0].spans[1].style)
    }

    @Test
    fun handlesEraseLineCarriageReturnAndClearDisplay() {
        val buf = AnsiTerminalBuffer()
        buf.feed("loading 10%")
        buf.feed("\rloading 100%\u001b[K\n")
        assertEquals("loading 100%", buf.snapshotLines().single().plainText())

        buf.feed("temp line\u001b[2J")
        assertTrue(buf.snapshotLines().isEmpty())
    }

    @Test
    fun mapsStandardCubeGrayAndRgbAnsiColors() {
        assertNull(ansiColorToArgb(AnsiStyle.DEFAULT))
        assertNotNull(ansiColorToArgb(1))
        assertNotNull(ansiColorToArgb(196)) // 6x6x6 cube
        assertNotNull(ansiColorToArgb(244)) // grayscale ramp
        assertEquals(0xFF12_3456L, ansiColorToArgb(AnsiStyle.RGB or 0x123456))
    }

    @Test
    fun redrawsInteractivePromptLinesInPlaceWithCursorUpAndDown() {
        val buf = AnsiTerminalBuffer(maxLines = 20)
        buf.feed("? Auth? (Y/n)\r\n  Yes\r\n  No\r\n")
        buf.feed("\u001b[0G\u001b[2K\u001b[1A\u001b[0G\u001b[2K\u001b[1A\u001b[0G\u001b[2K\u001b[1A\u001b[0G\u001b[2K? Auth? Yes\u001b[0J\r\n")
        val lines = buf.snapshotLines()
        assertEquals(1, lines.size)
        assertEquals("? Auth? Yes", lines[0].plainText())

        buf.feed("row1\r\nrow2\u001b[1A\rROW1\u001b[1B\rROW2")
        val edited = buf.snapshotLines().map { it.plainText() }
        assertEquals(listOf("? Auth? Yes", "ROW1", "ROW2"), edited)
    }
}
