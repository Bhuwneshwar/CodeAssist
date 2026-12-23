package dev.ide.ui.screens.navgraph

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.UiTextEdit
import dev.ide.ui.components.Chip
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.ext.EditorPreviewContext
import dev.ide.ui.ext.EditorPreviewContribution
import dev.ide.ui.ext.UiContributionScope
import dev.ide.ui.ext.UiPlugin
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Ide
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Contributes the Android Studio-style **Visual Navigation Graph Editor** (`res/navigation/<name>.xml`) as an
 * [EditorPreviewContribution] so opening any Navigation XML file seamlessly unlocks Code / Design / Split views
 * backed directly by the live editor text buffer.
 */
object NavGraphUiPlugin : UiPlugin {
    override val id: String = "ide-nav-graph"

    override fun contributeUi(scope: UiContributionScope) {
        scope.editorPreview(
            EditorPreviewContribution(
                id = "nav-graph-editor",
                title = "Nav Graph",
                appliesTo = NavGraphCodec::isNavigationXmlFile,
                fullScreen = true,
                content = { ctx -> NavGraphDesigner(ctx) },
            ),
        )
    }
}

private const val CARD_W_DP = 210f
private const val CARD_H_DP = 118f

@Composable
fun NavGraphDesigner(ctx: EditorPreviewContext) {
    var doc by remember(ctx.path, ctx.text) { mutableStateOf(NavGraphCodec.parse(ctx.text)) }
    var selectedDestId by remember(ctx.path) { mutableStateOf<String?>(null) }
    var selectedActionId by remember(ctx.path) { mutableStateOf<String?>(null) }
    var connectSourceId by remember(ctx.path) { mutableStateOf<String?>(null) }
    var panX by remember(ctx.path) { mutableFloatStateOf(0f) }
    var panY by remember(ctx.path) { mutableFloatStateOf(0f) }
    var zoom by remember(ctx.path) { mutableFloatStateOf(1f) }
    var showInspector by remember(ctx.path) { mutableStateOf(true) }

    LaunchedEffect(doc.parseErrors) {
        ctx.reportProblems(doc.parseErrors)
    }

    fun commitDoc(updated: NavGraphDocument) {
        doc = updated
        if (ctx.canEdit) {
            val xml = NavGraphCodec.serialize(updated)
            if (xml != ctx.text) {
                ctx.applyEdits(listOf(UiTextEdit(0, ctx.text.length, xml)))
            }
        }
    }

    val selectedDest = doc.destinations.firstOrNull { it.id == selectedDestId }
    val allActions = remember(doc) { doc.destinations.flatMap { it.actions } + doc.globalActions }
    val selectedAction = allActions.firstOrNull { it.id == selectedActionId }

    val density = LocalDensity.current
    val cardWPx = with(density) { CARD_W_DP.dp.toPx() }
    val cardHPx = with(density) { CARD_H_DP.dp.toPx() }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // Toolbar
        Row(
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (ctx.canEdit) {
                NavToolbarChip("+ Fragment", CaIcons.plus, active = false) {
                    val updated = NavGraphCodec.addDestination(doc, NavDestinationKind.FRAGMENT, "screen_${doc.destinations.size + 1}")
                    selectedDestId = updated.destinations.lastOrNull()?.id
                    selectedActionId = null
                    commitDoc(updated)
                }
                NavToolbarChip("+ Activity", CaIcons.plus, active = false) {
                    val updated = NavGraphCodec.addDestination(doc, NavDestinationKind.ACTIVITY, "activity_${doc.destinations.size + 1}")
                    selectedDestId = updated.destinations.lastOrNull()?.id
                    selectedActionId = null
                    commitDoc(updated)
                }
                NavToolbarChip("+ Dialog", CaIcons.plus, active = false) {
                    val updated = NavGraphCodec.addDestination(doc, NavDestinationKind.DIALOG, "dialog_${doc.destinations.size + 1}")
                    selectedDestId = updated.destinations.lastOrNull()?.id
                    selectedActionId = null
                    commitDoc(updated)
                }
                NavToolbarChip(
                    label = if (connectSourceId != null) "Tap target (${connectSourceId})" else "+ Action",
                    icon = CaIcons.arrowRight,
                    active = connectSourceId != null,
                ) {
                    connectSourceId = if (connectSourceId != null) null else selectedDestId ?: doc.destinations.firstOrNull()?.id
                }
                if (selectedDest != null && doc.startDestination != selectedDest.id) {
                    NavToolbarChip("Set Start", CaIcons.starFilled, active = false) {
                        commitDoc(doc.copy(startDestination = selectedDest.id))
                    }
                }
                NavToolbarChip("Auto Layout", CaIcons.layers, active = false) {
                    commitDoc(NavGraphCodec.autoLayout(doc))
                }
            }
            IconButtonCa(CaIcons.minus, "Zoom out", { zoom = (zoom - 0.15f).coerceIn(0.45f, 1.8f) }, boxSize = 26, iconSize = 14)
            Text("${(zoom * 100).roundToInt()}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
            IconButtonCa(CaIcons.plus, "Zoom in", { zoom = (zoom + 0.15f).coerceIn(0.45f, 1.8f) }, boxSize = 26, iconSize = 14)
            IconButtonCa(CaIcons.refresh, "Reset pan/zoom", { panX = 0f; panY = 0f; zoom = 1f }, boxSize = 26, iconSize = 14)
            Chip(
                text = if (showInspector) "Hide Inspector" else "Inspector",
                modifier = Modifier.clickable { showInspector = !showInspector },
                fill = if (showInspector) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                textColor = if (showInspector) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            )
        }

        // Graph Canvas
        Box(
            Modifier.weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .background(if (ctx.dark) Color(0xFF0F131A) else Color(0xFFF4F6FA))
                .pointerInput(Unit) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        panX += drag.x
                        panY += drag.y
                    }
                },
        ) {
            val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)
            val edgeDefaultColor = MaterialTheme.colorScheme.primary
            val edgeSelectedColor = Ide.colors.warning
            val destMap = doc.destinations.associateBy { it.id }

            // Background dot/grid & action Bezier arrows
            Canvas(Modifier.fillMaxSize()) {
                val step = 36f * zoom
                if (step >= 12f) {
                    val startX = ((panX % step) + step) % step
                    val startY = ((panY % step) + step) % step
                    var gx = startX
                    while (gx < size.width) {
                        drawLine(gridColor, Offset(gx, 0f), Offset(gx, size.height), strokeWidth = 1f)
                        gx += step
                    }
                    var gy = startY
                    while (gy < size.height) {
                        drawLine(gridColor, Offset(0f, gy), Offset(size.width, gy), strokeWidth = 1f)
                        gy += step
                    }
                }

                // Draw directional Bezier edges for <action>
                for (dest in doc.destinations) {
                    for ((idx, act) in dest.actions.withIndex()) {
                        val target = destMap[act.destinationId] ?: continue
                        val sx = panX + (with(density) { dest.x.dp.toPx() } + cardWPx) * zoom
                        val sy = panY + (with(density) { dest.y.dp.toPx() } + cardHPx * 0.5f + idx * 14f) * zoom
                        val tx = panX + (with(density) { target.x.dp.toPx() }) * zoom
                        val ty = panY + (with(density) { target.y.dp.toPx() } + cardHPx * 0.5f) * zoom

                        val isSelected = act.id == selectedActionId
                        val color = if (isSelected) edgeSelectedColor else edgeDefaultColor
                        val dx = maxOf(60f * zoom, kotlin.math.abs(tx - sx) * 0.45f)
                        val p = Path().apply {
                            moveTo(sx, sy)
                            cubicTo(sx + dx, sy, tx - dx, ty, tx, ty)
                        }
                        drawPath(
                            p,
                            color = color,
                            style = Stroke(width = if (isSelected) 4f else 2.6f, cap = StrokeCap.Round),
                        )

                        // Arrowhead pointing into target edge
                        val angle = atan2((ty - sy).toDouble(), maxOf(10.0, (tx - (tx - dx)).toDouble())).toFloat()
                        val arrowLen = 13f
                        val a1 = Offset(tx - arrowLen * cos(angle - 0.45f), ty - arrowLen * sin(angle - 0.45f))
                        val a2 = Offset(tx - arrowLen * cos(angle + 0.45f), ty - arrowLen * sin(angle + 0.45f))
                        drawLine(color, Offset(tx, ty), a1, strokeWidth = 3f, cap = StrokeCap.Round)
                        drawLine(color, Offset(tx, ty), a2, strokeWidth = 3f, cap = StrokeCap.Round)
                    }
                }
            }

            // Destination Cards positioned by pan + zoom
            for (dest in doc.destinations) {
                val isStart = dest.id == doc.startDestination
                val isSelected = dest.id == selectedDestId
                val isConnectSource = dest.id == connectSourceId

                Box(
                    Modifier
                        .offset {
                            val px = panX + with(density) { dest.x.dp.toPx() } * zoom
                            val py = panY + with(density) { dest.y.dp.toPx() } * zoom
                            IntOffset(px.roundToInt(), py.roundToInt())
                        }
                        .graphicsLayer {
                            scaleX = zoom
                            scaleY = zoom
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
                        }
                        .width(CARD_W_DP.dp)
                        .height(CARD_H_DP.dp)
                        .clip(RoundedCornerShape(Ca.radius.md))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(
                            width = if (isSelected || isConnectSource) 2.dp else 1.dp,
                            color = when {
                                isConnectSource -> Ide.colors.warning
                                isSelected -> MaterialTheme.colorScheme.primary
                                isStart -> Ide.colors.success
                                else -> MaterialTheme.colorScheme.outlineVariant
                            },
                            shape = RoundedCornerShape(Ca.radius.md),
                        )
                        .pointerInput(dest.id, zoom) {
                            detectDragGestures { change, drag ->
                                change.consume()
                                if (!ctx.canEdit) return@detectDragGestures
                                val dxdp = drag.x / (density.density * zoom)
                                val dydp = drag.y / (density.density * zoom)
                                val updated = doc.copy(
                                    destinations = doc.destinations.map { item ->
                                        if (item.id == dest.id) item.copy(x = (item.x + dxdp).coerceAtLeast(0f), y = (item.y + dydp).coerceAtLeast(0f)) else item
                                    },
                                )
                                commitDoc(updated)
                            }
                        }
                        .clickable {
                            val pendingSrc = connectSourceId
                            if (pendingSrc != null && pendingSrc != dest.id && ctx.canEdit) {
                                val updated = NavGraphCodec.addAction(doc, pendingSrc, dest.id)
                                connectSourceId = null
                                selectedActionId = updated.destinations.firstOrNull { it.id == pendingSrc }?.actions?.lastOrNull()?.id
                                selectedDestId = dest.id
                                commitDoc(updated)
                            } else {
                                selectedDestId = dest.id
                                selectedActionId = null
                            }
                        }
                        .padding(10.dp),
                ) {
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Chip(
                                text = dest.kind.badge,
                                fill = MaterialTheme.colorScheme.primaryContainer,
                                textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            if (isStart) {
                                Chip(
                                    text = "START",
                                    fill = Ide.colors.success.copy(alpha = 0.2f),
                                    textColor = Ide.colors.success,
                                )
                            }
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "@id/${dest.id}",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                dest.nameAttr.substringAfterLast('.').ifBlank { dest.layout.ifBlank { dest.kind.tagName } },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                "${dest.actions.size} actions",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            if (dest.arguments.isNotEmpty() || dest.deepLinks.isNotEmpty()) {
                                Text(
                                    "${dest.arguments.size} args · ${dest.deepLinks.size} links",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                            }
                        }
                    }
                }
            }

            if (doc.destinations.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "No destinations yet — tap + Fragment / + Activity to design navigation graph.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }
        }

        // Bottom Attributes Inspector (for selected Destination or Action)
        if (showInspector && (selectedDest != null || selectedAction != null || doc.destinations.isNotEmpty())) {
            Column(
                Modifier.fillMaxWidth()
                    .height(if (ctx.isSplit) 150.dp else 190.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    .verticalScroll(rememberScrollState())
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (selectedAction != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Action: ${selectedAction.id} (${selectedAction.sourceId} → ${selectedAction.destinationId})", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        if (ctx.canEdit) {
                            Chip(
                                text = "Delete Action",
                                modifier = Modifier.clickable {
                                    commitDoc(NavGraphCodec.removeAction(doc, selectedAction.id))
                                    selectedActionId = null
                                },
                                fill = MaterialTheme.colorScheme.error.copy(alpha = 0.16f),
                                textColor = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("popUpToInclusive:", style = MaterialTheme.typography.labelSmall)
                        Switch(
                            checked = selectedAction.popUpToInclusive,
                            enabled = ctx.canEdit,
                            onCheckedChange = { checked ->
                                commitDoc(
                                    doc.copy(
                                        destinations = doc.destinations.map { d ->
                                            d.copy(actions = d.actions.map { a -> if (a.id == selectedAction.id) a.copy(popUpToInclusive = checked, popUpTo = a.popUpTo.ifBlank { a.destinationId }) else a })
                                        },
                                    ),
                                )
                            },
                        )
                    }
                } else if (selectedDest != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${selectedDest.kind.badge}: @id/${selectedDest.id}",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (ctx.canEdit) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Chip(
                                    text = "+ Arg",
                                    modifier = Modifier.clickable {
                                        val arg = NavArgumentModel(name = "itemId_${selectedDest.arguments.size + 1}", argType = "string")
                                        commitDoc(doc.copy(destinations = doc.destinations.map { d -> if (d.id == selectedDest.id) d.copy(arguments = d.arguments + arg) else d }))
                                    },
                                )
                                Chip(
                                    text = "+ DeepLink",
                                    modifier = Modifier.clickable {
                                        val dl = NavDeepLinkModel(uri = "myapp://screen/${selectedDest.id}")
                                        commitDoc(doc.copy(destinations = doc.destinations.map { d -> if (d.id == selectedDest.id) d.copy(deepLinks = d.deepLinks + dl) else d }))
                                    },
                                )
                                Chip(
                                    text = "Delete",
                                    modifier = Modifier.clickable {
                                        commitDoc(NavGraphCodec.removeDestination(doc, selectedDest.id))
                                        selectedDestId = null
                                    },
                                    fill = MaterialTheme.colorScheme.error.copy(alpha = 0.16f),
                                    textColor = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NavField(
                            label = "android:name (Class)",
                            value = selectedDest.nameAttr,
                            editable = ctx.canEdit,
                            modifier = Modifier.weight(1f),
                        ) { v ->
                            commitDoc(doc.copy(destinations = doc.destinations.map { d -> if (d.id == selectedDest.id) d.copy(nameAttr = v) else d }))
                        }
                        NavField(
                            label = "tools:layout",
                            value = selectedDest.layout,
                            editable = ctx.canEdit,
                            modifier = Modifier.weight(1f),
                        ) { v ->
                            commitDoc(doc.copy(destinations = doc.destinations.map { d -> if (d.id == selectedDest.id) d.copy(layout = v) else d }))
                        }
                    }

                    if (selectedDest.actions.isNotEmpty()) {
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            selectedDest.actions.forEach { act ->
                                Chip(
                                    text = "→ ${act.destinationId}",
                                    modifier = Modifier.clickable { selectedActionId = act.id },
                                    fill = MaterialTheme.colorScheme.primaryContainer,
                                    textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                    }
                    if (selectedDest.deepLinks.isNotEmpty()) {
                        selectedDest.deepLinks.forEach { dl ->
                            Text("deepLink: ${dl.uri}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                } else {
                    Text(
                        "Graph @id/${doc.graphId} · Start: @id/${doc.startDestination} · ${doc.destinations.size} destinations. Tap any node to inspect or drag to arrange.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun NavToolbarChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    active: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier.clip(RoundedCornerShape(Ca.radius.pill))
            .background(if (active) Ide.colors.warning.copy(alpha = 0.20f) else MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, null, Modifier.size(13.dp), tint = if (active) Ide.colors.warning else MaterialTheme.colorScheme.primary)
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (active) Ide.colors.warning else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun NavField(
    label: String,
    value: String,
    editable: Boolean,
    modifier: Modifier = Modifier,
    onCommit: (String) -> Unit,
) {
    var draft by remember(value) { mutableStateOf(value) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
        Box(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(Ca.radius.sm))
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                .padding(horizontal = 8.dp, vertical = 5.dp),
        ) {
            BasicTextField(
                value = draft,
                onValueChange = { draft = it; if (editable) onCommit(it) },
                enabled = editable,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
