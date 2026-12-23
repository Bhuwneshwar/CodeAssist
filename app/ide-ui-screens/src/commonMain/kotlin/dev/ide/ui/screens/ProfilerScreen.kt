package dev.ide.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.LocalProfilerOpener
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.LocalProfilerBridge
import dev.ide.ui.backend.ProfilerSampleUi
import dev.ide.ui.backend.ProfilerSourceMode
import dev.ide.ui.components.Chip
import dev.ide.ui.components.ExpressiveScaffold
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.ext.ToolWindowAnchor
import dev.ide.ui.ext.ToolWindowContribution
import dev.ide.ui.ext.UiContributionScope
import dev.ide.ui.ext.UiPlugin
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Ide
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Contributes the bottom **Profiler** tool window inside [dev.ide.ui.components.BuildConsole] so developers
 * can watch CPU %, Java/Native/PSS memory, and FPS / jank sparklines right beside Logcat and Debugger.
 */
object ProfilerUiPlugin : UiPlugin {
    override val id: String = "ide-profiler"

    override fun contributeUi(scope: UiContributionScope) {
        scope.toolWindow(
            ToolWindowContribution(
                id = "app.profiler",
                title = "Profiler",
                iconId = "analysis",
                anchor = ToolWindowAnchor.BOTTOM,
                order = 550,
                content = { ctx ->
                    val openFull = LocalProfilerOpener.current
                    ProfilerContent(
                        backend = ctx.backend,
                        compact = true,
                        onExpand = openFull,
                        modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                },
            ),
        )
    }
}

@Composable
fun ProfilerScreen(
    backend: IdeBackend?,
    onBack: () -> Unit,
) {
    ExpressiveScaffold(
        title = "Performance Profiler",
        onBack = onBack,
    ) { padding ->
        ProfilerContent(
            backend = backend,
            compact = false,
            onExpand = null,
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

@Composable
fun ProfilerContent(
    backend: IdeBackend?,
    compact: Boolean,
    onExpand: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val bridge = LocalProfilerBridge.current
    val state by bridge.state.collectAsState()
    val scope = rememberCoroutineScope()
    var pkgInput by remember(state.packageName) { mutableStateOf(state.packageName) }

    // Seed package name from project configuration when not explicitly overridden.
    LaunchedEffect(backend?.project?.rootPath) {
        if (backend != null && state.packageName.isBlank()) {
            val found = runCatching {
                backend.modules.configurableModules().firstNotNullOfOrNull { ref ->
                    backend.modules.appIdentity(ref.name)?.applicationId?.takeIf { it.isNotBlank() }
                }
            }.getOrNull()
            if (!found.isNullOrBlank()) {
                pkgInput = found
                bridge.setTargetPackage(found)
            }
        }
    }

    // 1-second continuous sampler while recording is active.
    LaunchedEffect(bridge, state.recording) {
        while (state.recording) {
            bridge.sampleOnce()
            delay(1_000L)
        }
    }

    val latest = state.samples.lastOrNull()

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Controls toolbar
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ProfilerPill(
                label = if (state.recording) "Recording" else "Record",
                icon = if (state.recording) CaIcons.pause else CaIcons.play,
                active = state.recording,
                activeColor = MaterialTheme.colorScheme.error,
                onClick = { bridge.setRecording(!state.recording) },
            )
            ProfilerPill(
                label = "Sample",
                icon = CaIcons.refresh,
                active = false,
                onClick = {
                    bridge.setTargetPackage(pkgInput)
                    scope.launch { bridge.sampleOnce() }
                },
            )
            ProfilerPill(
                label = "Force GC",
                icon = CaIcons.trash,
                active = false,
                onClick = { scope.launch { bridge.forceGc() } },
            )
            if (onExpand != null) {
                IconButtonCa(
                    icon = CaIcons.expand,
                    contentDescription = "Open full Performance Profiler",
                    onClick = onExpand,
                    boxSize = 28,
                    iconSize = 15,
                )
            }
            IconButtonCa(
                icon = CaIcons.close,
                contentDescription = "Clear samples",
                onClick = { bridge.clearHistory() },
                boxSize = 28,
                iconSize = 15,
            )
            Chip(
                text = if (state.binderConnected) "Binder Live" else "ADB / Idle",
                fill = if (state.binderConnected) Ide.colors.success.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                textColor = if (state.binderConnected) Ide.colors.success else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // Source mode + package target row
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ProfilerSourceMode.entries.forEach { mode ->
                    val selected = state.sourceMode == mode
                    Chip(
                        text = mode.label,
                        modifier = Modifier.clickable { bridge.setSourceMode(mode) },
                        fill = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                        textColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (!compact) {
                Box(
                    Modifier.weight(1f)
                        .clip(RoundedCornerShape(Ca.radius.sm))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    if (pkgInput.isEmpty()) {
                        Text("com.example.app", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    }
                    BasicTextField(
                        value = pkgInput,
                        onValueChange = { pkgInput = it; bridge.setTargetPackage(it) },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = {
                            bridge.setTargetPackage(pkgInput)
                            scope.launch { bridge.sampleOnce() }
                        }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        state.errorMessage?.let { err ->
            Text(err, color = Ide.colors.warning, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }

        if (!bridge.supported) {
            Box(Modifier.fillMaxWidth().padding(vertical = 18.dp), contentAlignment = Alignment.Center) {
                Text(
                    "Performance Profiler requires Android host (Binder agent inside debug builds or Wireless ADB).",
                    color = MaterialTheme.colorScheme.outline,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            return@Column
        }

        // Scrollable charts & threads
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Live KPI strip
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                KpiPill("FPS", if (latest != null && latest.fps > 0f) fmt1(latest.fps) else "—", MaterialTheme.colorScheme.primary)
                KpiPill(
                    "Jank",
                    if (latest != null) "${latest.jankyFrames}/${latest.totalFrames}" else "—",
                    if ((latest?.jankyFrames ?: 0) > 5) Ide.colors.warning else Ide.colors.success,
                )
                KpiPill("CPU", if (latest != null) "${fmt1(latest.cpuPercent)}%" else "—", MaterialTheme.colorScheme.tertiary)
                KpiPill("Java", if (latest != null) "${fmt1(latest.javaHeapUsedMb)} MB" else "—", MaterialTheme.colorScheme.secondary)
                KpiPill("PSS", if (latest != null) "${fmt1(latest.pssTotalMb)} MB" else "—", MaterialTheme.colorScheme.onSurface)
                KpiPill("Threads", latest?.threadCount?.toString() ?: "—", MaterialTheme.colorScheme.onSurfaceVariant)
            }

            // 1. CPU & Threads chart
            ProfilerChartCard(
                title = "CPU Usage",
                subtitle = if (latest != null) "${fmt1(latest.cpuPercent)}% · ${latest.threadCount} threads (${latest.source})" else "Press Record or Sample to capture telemetry",
                values = state.samples.map { it.cpuPercent },
                maxY = 100f,
                referenceY = null,
                lineColor = MaterialTheme.colorScheme.tertiary,
                unit = "%",
                chartHeight = if (compact) 72.dp else 110.dp,
            )

            // 2. Memory (Java Heap + PSS) chart
            val maxMem = max(64f, state.samples.maxOfOrNull { max(it.pssTotalMb, it.javaHeapUsedMb) * 1.2f } ?: 128f)
            ProfilerChartCard(
                title = "Memory (PSS & Java Heap)",
                subtitle = if (latest != null) "PSS ${fmt1(latest.pssTotalMb)} MB · Java ${fmt1(latest.javaHeapUsedMb)}/${fmt1(latest.javaHeapMaxMb)} MB · Native ${fmt1(latest.nativeHeapMb)} MB" else "Heap + Native + Total PSS",
                values = state.samples.map { if (it.pssTotalMb > 0f) it.pssTotalMb else it.javaHeapUsedMb },
                secondaryValues = state.samples.map { it.javaHeapUsedMb },
                maxY = maxMem,
                referenceY = null,
                lineColor = MaterialTheme.colorScheme.secondary,
                secondaryColor = MaterialTheme.colorScheme.primary,
                unit = " MB",
                chartHeight = if (compact) 72.dp else 110.dp,
            )

            // 3. FPS & Frame Jank chart
            ProfilerChartCard(
                title = "Rendering (FPS & P95 Frame Time)",
                subtitle = if (latest != null) "${fmt1(latest.fps)} fps · P95 ${fmt1(latest.p95FrameMs)} ms · ${latest.jankyFrames} jank" else "60 fps target line",
                values = state.samples.map { it.fps },
                maxY = 120f,
                referenceY = 60f,
                lineColor = Ide.colors.success,
                unit = " fps",
                chartHeight = if (compact) 72.dp else 110.dp,
            )

            if (!compact && state.threads.isNotEmpty()) {
                Column(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(Ca.radius.md))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "Active Process Threads (${state.threads.size} sampled)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    state.threads.forEach { t ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(t.name, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Chip(
                                text = t.state,
                                fill = if (t.state == "RUNNABLE") Ide.colors.success.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                                textColor = if (t.state == "RUNNABLE") Ide.colors.success else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfilerChartCard(
    title: String,
    subtitle: String,
    values: List<Float>,
    secondaryValues: List<Float> = emptyList(),
    maxY: Float,
    referenceY: Float?,
    lineColor: Color,
    secondaryColor: Color = lineColor,
    unit: String,
    chartHeight: androidx.compose.ui.unit.Dp,
) {
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(Ca.radius.md))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            val peak = values.maxOrNull() ?: 0f
            Text("Peak ${fmt1(peak)}$unit", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
        }
        Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Canvas(Modifier.fillMaxWidth().height(chartHeight)) {
            val w = size.width
            val h = size.height
            // Horizontal grid thirds
            for (i in 1..2) {
                val y = h * (i / 3f)
                drawLine(gridColor, Offset(0f, y), Offset(w, y), strokeWidth = 1f)
            }
            if (referenceY != null && maxY > 0f) {
                val refY = h * (1f - (referenceY / maxY).coerceIn(0f, 1f))
                drawLine(
                    color = lineColor.copy(alpha = 0.45f),
                    start = Offset(0f, refY),
                    end = Offset(w, refY),
                    strokeWidth = 1.5f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f)),
                )
            }
            drawSeries(values, maxY, lineColor, fillArea = true, w = w, h = h)
            if (secondaryValues.isNotEmpty()) {
                drawSeries(secondaryValues, maxY, secondaryColor, fillArea = false, w = w, h = h)
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSeries(
    values: List<Float>,
    maxY: Float,
    color: Color,
    fillArea: Boolean,
    w: Float,
    h: Float,
) {
    if (values.isEmpty() || maxY <= 0f) return
    val window = values.takeLast(60)
    val count = window.size
    val linePath = Path()
    val areaPath = Path()
    for (i in window.indices) {
        val x = if (count == 1) w else (i.toFloat() / (count - 1).toFloat()) * w
        val norm = (window[i] / maxY).coerceIn(0f, 1f)
        val y = h - (norm * (h - 4f)) - 2f
        if (i == 0) {
            linePath.moveTo(x, y)
            if (fillArea) {
                areaPath.moveTo(x, h)
                areaPath.lineTo(x, y)
            }
        } else {
            linePath.lineTo(x, y)
            if (fillArea) areaPath.lineTo(x, y)
        }
        if (count == 1) {
            drawCircle(color, radius = 4f, center = Offset(x, y))
        }
    }
    if (fillArea && count > 1) {
        areaPath.lineTo(w, h)
        areaPath.close()
        drawPath(areaPath, color = color.copy(alpha = 0.14f))
    }
    if (count > 1) {
        drawPath(
            linePath,
            color = color,
            style = Stroke(width = 2.4f, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

@Composable
private fun KpiPill(label: String, value: String, tint: Color) {
    Column(
        Modifier.clip(RoundedCornerShape(Ca.radius.sm))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
        Text(value, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = tint)
    }
}

@Composable
private fun ProfilerPill(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    active: Boolean,
    activeColor: Color = MaterialTheme.colorScheme.primary,
    onClick: () -> Unit,
) {
    Row(
        Modifier.clip(RoundedCornerShape(Ca.radius.pill))
            .background(if (active) activeColor.copy(alpha = 0.18f) else MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, null, Modifier.size(14.dp), tint = if (active) activeColor else MaterialTheme.colorScheme.onSurface)
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (active) activeColor else MaterialTheme.colorScheme.onSurface,
        )
    }
}

private fun fmt1(v: Float): String {
    val tenths = (v * 10f).roundToInt()
    val whole = tenths / 10
    val frac = kotlin.math.abs(tenths % 10)
    return "$whole.$frac"
}
