package dev.ide.ui.screens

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
import dev.ide.ui.distinctKeys
import dev.ide.ui.itemsKeyed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.LocalWirelessAdbOpener
import dev.ide.ui.LtrContent
import dev.ide.ui.backend.AdbConnectionStatus
import dev.ide.ui.backend.BreakpointSpec
import dev.ide.ui.backend.DebugBridge
import dev.ide.ui.backend.DebugSessionStatus
import dev.ide.ui.backend.DebugStackFrame
import dev.ide.ui.backend.DebugVariableNode
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.LocalAppInspectorBridge
import dev.ide.ui.backend.LocalDebugBridge
import dev.ide.ui.backend.LocalDeviceAdbBridge
import dev.ide.ui.components.Chip
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.ext.ToolWindowAnchor
import dev.ide.ui.ext.ToolWindowContribution
import dev.ide.ui.ext.UiContributionScope
import dev.ide.ui.ext.UiPlugin
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Ide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Contributes the bottom **Debug** tab inside [dev.ide.ui.components.BuildConsole] for live JDWP step
 * debugging over Wireless ADB (breakpoints, call stack frames, variables & watch expressions).
 */
object DebugUiPlugin : UiPlugin {
    override val id: String = "ide-debugger"

    override fun contributeUi(scope: UiContributionScope) {
        scope.toolWindow(
            ToolWindowContribution(
                id = "adb.debug",
                title = "Debug",
                iconId = "play",
                anchor = ToolWindowAnchor.BOTTOM,
                order = 520,
                content = { ctx ->
                    val openAdb = LocalWirelessAdbOpener.current
                    DebugPane(
                        backend = ctx.backend,
                        onOpenLine = { path, lineOneBased ->
                            val offset = resolveLineOffset(ctx.backend, path, lineOneBased)
                            ctx.openFile(path, offset)
                        },
                        onOpenWirelessAdb = openAdb,
                        modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                },
            ),
        )
    }
}

private enum class DebugSubTab(val label: String) {
    Variables("Variables"),
    Frames("Frames"),
    Breakpoints("Breakpoints"),
    Console("Console"),
}

@Composable
fun DebugPane(
    backend: IdeBackend?,
    onOpenLine: (filePath: String, lineOneBased: Int) -> Unit,
    onOpenWirelessAdb: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val debugBridge = LocalDebugBridge.current
    val adbBridge = LocalDeviceAdbBridge.current
    val inspectorBridge = LocalAppInspectorBridge.current
    val debugState by debugBridge.state.collectAsState()
    val adbState by adbBridge.state.collectAsState()
    val inspectorState by inspectorBridge.state.collectAsState()
    val scope = rememberCoroutineScope()

    var subTab by remember { mutableStateOf(DebugSubTab.Variables) }
    var targetPkg by remember(inspectorState.packageName) {
        mutableStateOf(
            inspectorState.packageName.ifBlank { debugState.targetPackage },
        )
    }
    var watchExpr by remember { mutableStateOf("") }
    val expandedNodes = remember { mutableStateMapOf<String, List<DebugVariableNode>>() }

    LaunchedEffect(backend?.project?.rootPath, targetPkg) {
        debugBridge.setProjectContext(backend?.project?.rootPath, targetPkg.ifBlank { null })
    }

    val adbConnected = adbState.status == AdbConnectionStatus.CONNECTED
    val isPaused = debugState.status == DebugSessionStatus.PAUSED
    val isActive = debugState.status != DebugSessionStatus.DISCONNECTED

    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // Transport + Stepping Control Row
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DebugStatusPill(debugState.status, debugState.pid, debugState.suspendedThreadName)
            if (!adbConnected) {
                DebugActionPill("Pair ADB", highlight = true) { onOpenWirelessAdb() }
            }
            if (!isActive) {
                DebugActionPill("Debug Launch", highlight = true) {
                    scope.launch { debugBridge.launchAndDebugApp(targetPkg.trim().ifEmpty { null }) }
                }
                DebugActionPill("Attach PID") {
                    scope.launch { debugBridge.attachToRunningApp(targetPkg.trim().ifEmpty { null }) }
                }
            } else {
                if (isPaused) {
                    IconButtonCa(CaIcons.play, "Resume VM", onClick = { scope.launch { debugBridge.resume() } })
                    DebugActionPill("Step Over", highlight = true) { scope.launch { debugBridge.stepOver() } }
                    DebugActionPill("Step Into") { scope.launch { debugBridge.stepInto() } }
                    DebugActionPill("Step Out") { scope.launch { debugBridge.stepOut() } }
                } else {
                    IconButtonCa(CaIcons.pause, "Pause VM", onClick = { scope.launch { debugBridge.pause() } })
                }
                IconButtonCa(CaIcons.stop, "Detach Debugger", onClick = { debugBridge.detach() })
            }
        }

        // Package override / Sub-tabs strip
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DebugSubTab.entries.forEach { tab ->
                val count = when (tab) {
                    DebugSubTab.Variables -> debugState.variables.size + debugState.watches.size
                    DebugSubTab.Frames -> debugState.frames.size
                    DebugSubTab.Breakpoints -> debugState.breakpoints.size
                    DebugSubTab.Console -> debugState.consoleLines.size
                }
                val title = if (count > 0) "${tab.label} ($count)" else tab.label
                DebugActionPill(title, highlight = subTab == tab) { subTab = tab }
            }
            if (!isActive) {
                Spacer(Modifier.width(4.dp))
                Box(
                    Modifier
                        .width(190.dp)
                        .clip(RoundedCornerShape(Ca.radius.sm))
                        .background(Ide.colors.consoleBg)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    BasicTextField(
                        value = targetPkg,
                        onValueChange = { targetPkg = it },
                        singleLine = true,
                        textStyle = Ide.type.codeSmall.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        decorationBox = { inner ->
                            if (targetPkg.isEmpty()) {
                                Text("Target package (auto)", style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.outline)
                            }
                            inner()
                        },
                    )
                }
            }
        }

        debugState.errorMessage?.let { err ->
            Text(
                err,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (isPaused && debugState.pauseReason.isNotEmpty()) {
            val loc = debugState.activeFilePath?.substringAfterLast('/')?.let { "$it:${debugState.activeLineOneBased}" }.orEmpty()
            Text(
                "Paused (${debugState.pauseReason})${if (loc.isNotEmpty()) " at $loc" else ""}",
                color = Ide.colors.warning,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // Body content
        LtrContent {
            Box(
                Modifier.fillMaxWidth().weight(1f)
                    .clip(RoundedCornerShape(Ca.radius.md))
                    .background(Ide.colors.consoleBg)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                    .padding(8.dp),
            ) {
                when (subTab) {
                    DebugSubTab.Variables -> VariablesAndWatchesBody(
                        variables = debugState.variables,
                        watches = debugState.watches,
                        expandedChildren = expandedNodes,
                        watchExpr = watchExpr,
                        onWatchExprChange = { watchExpr = it },
                        onAddWatch = {
                            val expr = watchExpr
                            watchExpr = ""
                            scope.launch { debugBridge.addWatch(expr) }
                        },
                        onRemoveWatch = debugBridge::removeWatch,
                        onExpandNode = { node ->
                            if (expandedNodes.containsKey(node.id)) {
                                expandedNodes.remove(node.id)
                            } else {
                                scope.launch {
                                    expandedNodes[node.id] = debugBridge.loadObjectChildren(node)
                                }
                            }
                        },
                    )

                    DebugSubTab.Frames -> FramesListBody(
                        frames = debugState.frames,
                        selectedFrameId = debugState.selectedFrameId,
                        onSelectFrame = { frame ->
                            scope.launch {
                                debugBridge.selectStackFrame(frame)
                                val targetPath = frame.filePath
                                if (!targetPath.isNullOrBlank() && frame.lineOneBased > 0) {
                                    onOpenLine(targetPath, frame.lineOneBased)
                                }
                            }
                        },
                    )

                    DebugSubTab.Breakpoints -> BreakpointsListBody(
                        breakpoints = debugState.breakpoints,
                        onOpen = { bp -> onOpenLine(bp.filePath, bp.lineOneBased) },
                        onToggle = { bp -> debugBridge.setBreakpointEnabled(bp.filePath, bp.lineOneBased, !bp.enabled) },
                        onRemove = { bp -> debugBridge.removeBreakpoint(bp.filePath, bp.lineOneBased) },
                        onClearAll = debugBridge::clearAllBreakpoints,
                    )

                    DebugSubTab.Console -> LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        if (debugState.consoleLines.isEmpty()) {
                            item {
                                Text(
                                    "Tap any editor line-number gutter to set a red breakpoint dot, then tap 'Debug Launch' or 'Attach PID'.",
                                    style = Ide.type.codeSmall,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                            }
                        } else {
                            items(debugState.consoleLines) { line ->
                                Text(line, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurface)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VariablesAndWatchesBody(
    variables: List<DebugVariableNode>,
    watches: List<dev.ide.ui.backend.DebugWatchEntry>,
    expandedChildren: Map<String, List<DebugVariableNode>>,
    watchExpr: String,
    onWatchExprChange: (String) -> Unit,
    onAddWatch: () -> Unit,
    onRemoveWatch: (String) -> Unit,
    onExpandNode: (DebugVariableNode) -> Unit,
) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // Watch expression input
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier.weight(1f)
                    .clip(RoundedCornerShape(Ca.radius.sm))
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                    .padding(horizontal = 8.dp, vertical = 5.dp),
            ) {
                BasicTextField(
                    value = watchExpr,
                    onValueChange = onWatchExprChange,
                    singleLine = true,
                    textStyle = Ide.type.codeSmall.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onAddWatch() }),
                    decorationBox = { inner ->
                        if (watchExpr.isEmpty()) {
                            Text("Evaluate / watch (e.g. count, this.title)", style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.outline)
                        }
                        inner()
                    },
                )
            }
            DebugActionPill("Watch", highlight = watchExpr.isNotBlank()) { onAddWatch() }
        }

        if (watches.isEmpty() && variables.isEmpty()) {
            Text(
                "Pause at a breakpoint or step to inspect local variables and object fields.",
                style = Ide.type.codeSmall,
                color = MaterialTheme.colorScheme.outline,
            )
            return
        }

        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            distinctKeys {
            if (watches.isNotEmpty()) {
                item {
                    Text("Watches", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                itemsKeyed(watches, key = { "w:${it.expression}" }) { w ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "${w.expression} = ${w.value}",
                            style = Ide.type.codeSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (w.typeName.isNotEmpty()) {
                            Text(w.typeName, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                            Spacer(Modifier.width(6.dp))
                        }
                        IconButtonCa(CaIcons.close, "Remove watch", onClick = { onRemoveWatch(w.expression) })
                    }
                }
            }
            if (variables.isNotEmpty()) {
                item {
                    Text("Locals & this", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                variables.forEach { node ->
                    item(key = node.id) {
                        VariableRow(node = node, depth = 0, expanded = expandedChildren.containsKey(node.id)) {
                            onExpandNode(node)
                        }
                    }
                    val children = expandedChildren[node.id].orEmpty()
                    itemsKeyed(children, key = { "${node.id}/${it.id}" }) { child ->
                        VariableRow(node = child, depth = 1, expanded = expandedChildren.containsKey(child.id)) {
                            onExpandNode(child)
                        }
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun VariableRow(
    node: DebugVariableNode,
    depth: Int,
    expanded: Boolean,
    onClick: () -> Unit,
) {
    val indent = (depth * 14).dp
    Row(
        Modifier.fillMaxWidth()
            .then(if (node.expandable) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(start = indent, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val prefix = when {
            !node.expandable -> "  "
            expanded -> "▾"
            else -> "▸"
        }
        Text(prefix, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.outline)
        Text(node.name, style = Ide.type.codeSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
        Text("=", style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.outline)
        Text(
            node.value,
            style = Ide.type.codeSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(node.typeName, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
    }
}

@Composable
private fun FramesListBody(
    frames: List<DebugStackFrame>,
    selectedFrameId: Long?,
    onSelectFrame: (DebugStackFrame) -> Unit,
) {
    if (frames.isEmpty()) {
        Text("No active call stack frames (attach and pause VM).", style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.outline)
        return
    }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        itemsKeyed(frames, key = { it.frameId }) { frame ->
            val selected = frame.frameId == selectedFrameId
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(Ca.radius.sm))
                    .background(if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f) else Color.Transparent)
                    .clickable { onSelectFrame(frame) }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "${frame.className.substringAfterLast('.')}.${frame.methodName}()",
                    style = Ide.type.codeSmall,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val locLabel = buildString {
                    append(frame.sourceFile.ifEmpty { "?" })
                    if (frame.lineOneBased > 0) append(":${frame.lineOneBased}")
                }
                Text(locLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun BreakpointsListBody(
    breakpoints: List<BreakpointSpec>,
    onOpen: (BreakpointSpec) -> Unit,
    onToggle: (BreakpointSpec) -> Unit,
    onRemove: (BreakpointSpec) -> Unit,
    onClearAll: () -> Unit,
) {
    if (breakpoints.isEmpty()) {
        Text(
            "No breakpoints yet. Tap any line number in the code gutter (or press Ctrl+F8) to add one.",
            style = Ide.type.codeSmall,
            color = MaterialTheme.colorScheme.outline,
        )
        return
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            DebugActionPill("Clear All") { onClearAll() }
        }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            itemsKeyed(breakpoints, key = { "${it.filePath}:${it.lineOneBased}" }) { bp ->
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(Ca.radius.sm))
                        .clickable { onOpen(bp) }
                        .padding(horizontal = 4.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        Modifier.size(10.dp)
                            .clip(CircleShape)
                            .background(if (bp.enabled) Color(0xFFE53935) else MaterialTheme.colorScheme.outlineVariant)
                            .clickable { onToggle(bp) },
                    )
                    Text(
                        "${bp.filePath.substringAfterLast('/').substringAfterLast('\\')}:${bp.lineOneBased}",
                        style = Ide.type.codeSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    DebugActionPill(if (bp.enabled) "Enabled" else "Muted") { onToggle(bp) }
                    IconButtonCa(CaIcons.close, "Remove breakpoint", onClick = { onRemove(bp) })
                }
            }
        }
    }
}

@Composable
private fun DebugStatusPill(status: DebugSessionStatus, pid: Int?, threadName: String) {
    val (label, color) = when (status) {
        DebugSessionStatus.DISCONNECTED -> "Disconnected" to MaterialTheme.colorScheme.outline
        DebugSessionStatus.WAITING_FOR_DEBUGGER -> "Waiting…" to MaterialTheme.colorScheme.primary
        DebugSessionStatus.RUNNING -> "Running${pid?.let { " ($it)" } ?: ""}" to Ide.colors.success
        DebugSessionStatus.PAUSED -> "Paused${if (threadName.isNotEmpty()) " [$threadName]" else ""}" to Ide.colors.warning
    }
    Chip(label, fill = color.copy(alpha = 0.16f), textColor = color)
}

@Composable
private fun DebugActionPill(label: String, highlight: Boolean = false, onClick: () -> Unit) {
    Chip(
        label,
        fill = if (highlight) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        textColor = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.clip(RoundedCornerShape(999.dp)).clickable(onClick = onClick),
    )
}

private fun resolveLineOffset(backend: IdeBackend, path: String, lineOneBased: Int): Int {
    if (lineOneBased <= 1) return 0
    val content = runCatching { backend.files.readFile(path) }.getOrNull() ?: return 0
    var curLine = 1
    var idx = 0
    while (idx < content.length && curLine < lineOneBased) {
        if (content[idx] == '\n') curLine++
        idx++
    }
    return idx
}
