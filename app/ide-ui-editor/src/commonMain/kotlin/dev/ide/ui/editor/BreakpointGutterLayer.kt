package dev.ide.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.DebugSessionStatus
import dev.ide.ui.backend.LocalDebugBridge
import dev.ide.ui.editor.core.EditorSession

/**
 * Renders interactive JDWP breakpoint dots in the gutter and highlights the currently paused execution line
 * with an execution arrow while debugging.
 */
@Composable
internal fun BreakpointGutterLayer(
    path: String,
    session: EditorSession,
    metrics: EditorMetrics,
    vlayout: VLayout,
    vOffset: MutableFloatState,
    gutterWidthPx: Float,
    gutterShift: () -> Float = { 0f },
) {
    val debugState by LocalDebugBridge.current.state.collectAsState()
    val fileBreakpoints = debugState.breakpoints.filter { sameSourceFile(it.filePath, path) }
    val activeZeroBased = if (
        debugState.status == DebugSessionStatus.PAUSED &&
        debugState.activeLineOneBased > 0 &&
        sameSourceFile(debugState.activeFilePath, path)
    ) {
        debugState.activeLineOneBased - 1
    } else {
        -1
    }
    if (fileBreakpoints.isEmpty() && activeZeroBased < 0) return

    Canvas(Modifier.fillMaxSize()) {
        val doc = session.doc
        val shift = gutterShift()
        val lineH = metrics.lineHeight
        val radius = 4.2.dp.toPx()
        val cx = 8.dp.toPx() - shift

        if (activeZeroBased in 0 until doc.lineCount && !session.foldModel.isHidden(activeZeroBased)) {
            val top = metrics.padTop + vlayout.topRow(activeZeroBased) * lineH - vOffset.floatValue
            if (top + lineH >= 0f && top <= size.height) {
                drawRect(
                    color = Color(0x33FBC02D),
                    topLeft = Offset((gutterWidthPx - shift).coerceAtLeast(0f), top),
                    size = Size(size.width, lineH),
                )
            }
        }

        clipRect(right = (gutterWidthPx - shift).coerceAtLeast(0f)) {
            for (bp in fileBreakpoints) {
                val line = bp.lineOneBased - 1
                if (line !in 0 until doc.lineCount || session.foldModel.isHidden(line)) continue
                val cy = metrics.padTop + vlayout.topRow(line) * lineH - vOffset.floatValue + lineH / 2f
                if (cy + radius < 0f || cy - radius > size.height) continue
                val bpColor = Color(0xFFE53935)
                if (bp.enabled) {
                    drawCircle(color = bpColor, radius = radius, center = Offset(cx, cy))
                } else {
                    drawCircle(color = bpColor, radius = radius, center = Offset(cx, cy), style = Stroke(width = 1.5.dp.toPx()))
                }
            }

            if (activeZeroBased in 0 until doc.lineCount && !session.foldModel.isHidden(activeZeroBased)) {
                val cy = metrics.padTop + vlayout.topRow(activeZeroBased) * lineH - vOffset.floatValue + lineH / 2f
                if (cy + lineH >= 0f && cy - lineH <= size.height) {
                    val aw = 6.dp.toPx()
                    val ah = 5.dp.toPx()
                    val left = (gutterWidthPx - shift - aw - 4.dp.toPx()).coerceAtLeast(2.dp.toPx())
                    val arrow = Path().apply {
                        moveTo(left, cy - ah)
                        lineTo(left + aw, cy)
                        lineTo(left, cy + ah)
                        close()
                    }
                    drawPath(arrow, color = Color(0xFFFBC02D))
                }
            }
        }
    }
}

private fun sameSourceFile(a: String?, b: String?): Boolean {
    if (a.isNullOrBlank() || b.isNullOrBlank()) return false
    val na = a.replace('\\', '/')
    val nb = b.replace('\\', '/')
    return na == nb || na.endsWith("/$nb") || nb.endsWith("/$na")
}
