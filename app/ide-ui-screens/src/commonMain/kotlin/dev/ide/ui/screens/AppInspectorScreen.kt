package dev.ide.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import dev.ide.ui.itemsKeyed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.LocalAppInspectorOpener
import dev.ide.ui.LtrContent
import dev.ide.ui.backend.AppInspectorState
import dev.ide.ui.backend.LayoutNodeUi
import dev.ide.ui.backend.LocalAppInspectorBridge
import dev.ide.ui.backend.NetworkRequestUi
import dev.ide.ui.backend.SharedPrefEntryUi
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
import kotlinx.coroutines.launch

/**
 * Contributes the bottom **Inspect** tab inside [dev.ide.ui.components.BuildConsole] so users can inspect
 * live SQLite databases, SharedPreferences, View hierarchy bounds, Network traffic, and Threads/Heap directly.
 */
object InspectorUiPlugin : UiPlugin {
    override val id: String = "ide-inspector"

    override fun contributeUi(scope: UiContributionScope) {
        scope.toolWindow(
            ToolWindowContribution(
                id = "app.inspector",
                title = "Inspect",
                iconId = "eye",
                anchor = ToolWindowAnchor.BOTTOM,
                order = 540,
                content = { _ ->
                    val openFull = LocalAppInspectorOpener.current
                    AppInspectorContent(
                        compact = true,
                        onExpand = openFull,
                        modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                },
            ),
        )
    }
}

private enum class InspectorTab(val label: String) {
    Database("Database"),
    SharedPrefs("SharedPrefs"),
    Layout("Layout"),
    Network("Network"),
    Runtime("Runtime"),
}

@Composable
fun AppInspectorScreen(
    onBack: () -> Unit,
) {
    ExpressiveScaffold(
        title = "App Inspector",
        onBack = onBack,
    ) { padding ->
        AppInspectorContent(
            compact = false,
            onExpand = null,
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

@Composable
fun AppInspectorContent(
    compact: Boolean,
    onExpand: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val bridge = LocalAppInspectorBridge.current
    val state by bridge.state.collectAsState()
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(InspectorTab.Database) }

    LaunchedEffect(state.connected) {
        if (state.connected) {
            bridge.refreshAll()
        }
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Status + Actions bar
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val badgeText = if (state.connected) {
                "${state.packageName.substringAfterLast('.')} (pid ${state.pid})"
            } else {
                "Waiting for debug app"
            }
            val badgeColor = if (state.connected) Ide.colors.success else MaterialTheme.colorScheme.outline
            Chip(badgeText, fill = badgeColor.copy(alpha = 0.16f), textColor = badgeColor)

            InspectorPill(if (state.loading) "Refreshing…" else "Refresh") {
                scope.launch {
                    when (tab) {
                        InspectorTab.Database -> bridge.refreshDatabases()
                        InspectorTab.SharedPrefs -> bridge.refreshSharedPrefs()
                        InspectorTab.Layout -> bridge.captureLayout()
                        InspectorTab.Network -> bridge.refreshNetwork()
                        InspectorTab.Runtime -> bridge.refreshOverview()
                    }
                }
            }
            if (compact && onExpand != null) {
                InspectorPill("Full Screen", selected = true) { onExpand() }
            }
        }

        // Sub-tabs strip
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            InspectorTab.entries.forEach { t ->
                val count = when (t) {
                    InspectorTab.Database -> state.databases.size
                    InspectorTab.SharedPrefs -> state.sharedPrefs.size
                    InspectorTab.Network -> state.networkRequests.size
                    else -> 0
                }
                val label = if (count > 0) "${t.label} ($count)" else t.label
                InspectorPill(label, selected = tab == t) {
                    tab = t
                    if (state.connected) {
                        scope.launch {
                            when (t) {
                                InspectorTab.Database -> if (state.databases.isEmpty()) bridge.refreshDatabases()
                                InspectorTab.SharedPrefs -> if (state.sharedPrefs.isEmpty()) bridge.refreshSharedPrefs()
                                InspectorTab.Layout -> bridge.captureLayout()
                                InspectorTab.Network -> bridge.refreshNetwork()
                                InspectorTab.Runtime -> bridge.refreshOverview()
                            }
                        }
                    }
                }
            }
        }

        state.errorMessage?.let { err ->
            Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        LtrContent {
            Box(
                Modifier.fillMaxWidth().weight(1f)
                    .clip(RoundedCornerShape(Ca.radius.md))
                    .background(Ide.colors.consoleBg)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                    .padding(10.dp),
            ) {
                if (!bridge.supported) {
                    Text(
                        "App Inspector runs on Android against debug builds built by Androm Studio.",
                        style = Ide.type.codeSmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                } else {
                    when (tab) {
                        InspectorTab.Database -> DatabaseInspectorBody(state) { db, sql ->
                            scope.launch { bridge.executeSql(db, sql) }
                        }
                        InspectorTab.SharedPrefs -> SharedPrefsInspectorBody(
                            state = state,
                            onSave = { file, key, type, valStr, remove ->
                                scope.launch { bridge.updateSharedPref(file, key, type, valStr, remove) }
                            },
                        )
                        InspectorTab.Layout -> LayoutInspectorBody(state) {
                            scope.launch { bridge.captureLayout() }
                        }
                        InspectorTab.Network -> NetworkInspectorBody(
                            state = state,
                            onRefresh = { scope.launch { bridge.refreshNetwork() } },
                            onClear = { scope.launch { bridge.clearNetwork() } },
                        )
                        InspectorTab.Runtime -> RuntimeOverviewBody(state)
                    }
                }
            }
        }
    }
}

@Composable
private fun DatabaseInspectorBody(
    state: AppInspectorState,
    onRunSql: (dbName: String, sql: String) -> Unit,
) {
    if (!state.connected) {
        EmptyInspectorHint("Launch your debug APK to browse SQLite/Room databases and run SQL queries.")
        return
    }
    if (state.databases.isEmpty()) {
        EmptyInspectorHint("No SQLite databases found yet in this app's databases/ directory.")
        return
    }

    var selectedDb by remember(state.databases) { mutableStateOf(state.databases.first().name) }
    val dbObj = state.databases.firstOrNull { it.name == selectedDb } ?: state.databases.first()
    var sqlText by remember(selectedDb) {
        val firstTbl = dbObj.tables.firstOrNull()?.name
        mutableStateOf(if (firstTbl != null) "SELECT * FROM \"$firstTbl\" LIMIT 50;" else "SELECT name FROM sqlite_master;")
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            state.databases.forEach { db ->
                InspectorPill("${db.name} (${db.sizeBytes / 1024} KB)", selected = db.name == dbObj.name) {
                    selectedDb = db.name
                }
            }
        }
        if (dbObj.tables.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                dbObj.tables.forEach { tbl ->
                    val cnt = if (tbl.rowCount >= 0) " (${tbl.rowCount})" else ""
                    InspectorPill("${tbl.name}$cnt") {
                        val q = "SELECT * FROM \"${tbl.name}\" LIMIT 50;"
                        sqlText = q
                        onRunSql(dbObj.name, q)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(
                Modifier.weight(1f)
                    .clip(RoundedCornerShape(Ca.radius.sm))
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                BasicTextField(
                    value = sqlText,
                    onValueChange = { sqlText = it },
                    singleLine = true,
                    textStyle = Ide.type.codeSmall.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onRunSql(dbObj.name, sqlText) }),
                )
            }
            InspectorPill("Run SQL", selected = true) { onRunSql(dbObj.name, sqlText) }
        }

        val res = state.sqlResult
        if (res != null) {
            if (res.error != null) {
                Text("SQL Error: ${res.error}", style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.error)
            } else {
                Text(
                    buildString {
                        append("${res.rowCount} rows (${res.durationMs} ms)")
                        if (!res.message.isNullOrBlank()) append(" • ${res.message}")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                )
                if (res.columns.isNotEmpty()) {
                    val hScroll = rememberScrollState()
                    LazyColumn(
                        Modifier.fillMaxSize().horizontalScroll(hScroll),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        item {
                            Row(
                                Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(vertical = 4.dp, horizontal = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                res.columns.forEach { col ->
                                    Text(
                                        col,
                                        style = Ide.type.codeSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.width(120.dp),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        items(res.rows) { row ->
                            Row(
                                Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                                    .padding(vertical = 4.dp, horizontal = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                row.forEach { cell ->
                                    Text(
                                        cell,
                                        style = Ide.type.codeSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.width(120.dp),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SharedPrefsInspectorBody(
    state: AppInspectorState,
    onSave: (file: String, key: String, type: String, value: String, remove: Boolean) -> Unit,
) {
    if (!state.connected) {
        EmptyInspectorHint("Launch your debug APK to inspect and live-edit SharedPreferences.")
        return
    }
    if (state.sharedPrefs.isEmpty()) {
        EmptyInspectorHint("No SharedPreferences XML files found in this app yet.")
        return
    }

    var selectedFile by remember(state.sharedPrefs) { mutableStateOf(state.sharedPrefs.first().name) }
    val fileObj = state.sharedPrefs.firstOrNull { it.name == selectedFile } ?: state.sharedPrefs.first()
    var filter by remember { mutableStateOf("") }
    var editingEntry by remember { mutableStateOf<Pair<String, SharedPrefEntryUi?>?>(null) }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            state.sharedPrefs.forEach { f ->
                InspectorPill("${f.name} (${f.entries.size})", selected = f.name == fileObj.name) { selectedFile = f.name }
            }
            InspectorPill("+ Add Key") { editingEntry = fileObj.name to null }
        }
        Box(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(Ca.radius.sm))
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                .padding(horizontal = 8.dp, vertical = 5.dp),
        ) {
            BasicTextField(
                value = filter,
                onValueChange = { filter = it },
                singleLine = true,
                textStyle = Ide.type.codeSmall.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                decorationBox = { inner ->
                    if (filter.isEmpty()) Text("Filter keys…", style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.outline)
                    inner()
                },
            )
        }
        val filtered = fileObj.entries.filter {
            filter.isBlank() || it.key.contains(filter, ignoreCase = true) || it.value.contains(filter, ignoreCase = true)
        }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            itemsKeyed(filtered, key = { it.key }) { entry ->
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(Ca.radius.sm))
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.65f))
                        .clickable { editingEntry = fileObj.name to entry }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(entry.key, style = Ide.type.codeSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(0.45f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Chip(entry.type, fill = MaterialTheme.colorScheme.surfaceVariant, textColor = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(entry.value, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(0.55f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }

    editingEntry?.let { (file, entry) ->
        var keyText by remember(entry) { mutableStateOf(entry?.key.orEmpty()) }
        var typeText by remember(entry) { mutableStateOf(entry?.type ?: "STRING") }
        var valText by remember(entry) { mutableStateOf(entry?.value.orEmpty()) }
        AlertDialog(
            onDismissRequest = { editingEntry = null },
            title = { Text(if (entry == null) "Add SharedPref ($file)" else "Edit ${entry.key}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (entry == null) {
                        InspectorDialogInput("Key", keyText) { keyText = it }
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("STRING", "INT", "BOOLEAN", "LONG", "FLOAT").forEach { t ->
                                InspectorPill(t, selected = typeText == t) { typeText = t }
                            }
                        }
                    }
                    InspectorDialogInput("Value ($typeText)", valText) { valText = it }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (keyText.isNotBlank()) onSave(file, keyText.trim(), typeText, valText, false)
                    editingEntry = null
                }) { Text("Save") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (entry != null) {
                        TextButton(onClick = {
                            onSave(file, entry.key, entry.type, "", true)
                            editingEntry = null
                        }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                    }
                    TextButton(onClick = { editingEntry = null }) { Text("Cancel") }
                }
            },
        )
    }
}

@Composable
private fun InspectorDialogInput(hint: String, value: String, onValueChange: (String) -> Unit) {
    Box(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(Ca.radius.sm))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            textStyle = Ide.type.codeSmall.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            decorationBox = { inner ->
                if (value.isEmpty()) Text(hint, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.outline)
                inner()
            },
        )
    }
}

@Composable
private fun LayoutInspectorBody(
    state: AppInspectorState,
    onCapture: () -> Unit,
) {
    if (!state.connected) {
        EmptyInspectorHint("Bring your debug app to the foreground, then tap 'Capture Snapshot' to inspect live View bounds.")
        return
    }
    val snapshot = state.layoutSnapshot
    val rootNode = snapshot?.root
    if (snapshot == null || rootNode == null) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            InspectorPill("Capture View Hierarchy", selected = true) { onCapture() }
            Text(snapshot?.error ?: "Tap above while an Activity of your app is visible.", style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.outline)
        }
        return
    }

    val flatNodes = remember(rootNode) { flattenLayoutTree(rootNode) }
    val composeCount = remember(flatNodes) { flatNodes.count { it.second.isCompose } }
    val viewCount = flatNodes.size - composeCount
    var filterMode by remember { mutableStateOf(0) } // 0=All, 1=Views, 2=Compose
    val visibleNodes = remember(flatNodes, filterMode) {
        when (filterMode) {
            1 -> flatNodes.filter { !it.second.isCompose }
            2 -> flatNodes.filter { it.second.isCompose }
            else -> flatNodes
        }
    }
    var selectedNodeId by remember(rootNode) { mutableStateOf(rootNode.id) }
    val selected = flatNodes.firstOrNull { it.second.id == selectedNodeId }?.second ?: rootNode

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            InspectorPill("Capture Snapshot", selected = true) { onCapture() }
            if (composeCount > 0) {
                InspectorPill("All (${flatNodes.size})", selected = filterMode == 0) { filterMode = 0 }
                InspectorPill("Views ($viewCount)", selected = filterMode == 1) { filterMode = 1 }
                InspectorPill("Compose ($composeCount)", selected = filterMode == 2) { filterMode = 2 }
            }
            Text(
                buildString {
                    append("${snapshot.activityName} • ${snapshot.screenWidth}×${snapshot.screenHeight}")
                    append(" ($viewCount views")
                    if (composeCount > 0) append(" · $composeCount compose")
                    append(')')
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
        Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            // 2D proportional interactive phone screen wireframe
            BoxWithConstraints(
                Modifier.weight(0.45f).fillMaxHeight(),
                contentAlignment = Alignment.Center,
            ) {
                val ratio = (snapshot.screenWidth.toFloat() / snapshot.screenHeight.coerceAtLeast(1).toFloat()).coerceIn(0.35f, 1.2f)
                val fitHeightFirst = maxHeight.value * ratio <= maxWidth.value
                val outlineCol = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                val composeCol = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.72f)
                val selectedCol = MaterialTheme.colorScheme.primary
                Canvas(
                    Modifier
                        .aspectRatio(ratio, matchHeightConstraintsFirst = fitHeightFirst)
                        .clip(RoundedCornerShape(Ca.radius.sm))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                        .pointerInput(visibleNodes, snapshot.screenWidth, snapshot.screenHeight) {
                            detectTapGestures { offset ->
                                val sx = size.width / snapshot.screenWidth.coerceAtLeast(1).toFloat()
                                val sy = size.height / snapshot.screenHeight.coerceAtLeast(1).toFloat()
                                val hit = visibleNodes.asReversed().firstOrNull { (_, n) ->
                                    n.visibility == "VISIBLE" &&
                                        offset.x in (n.left * sx)..(n.right * sx) &&
                                        offset.y in (n.top * sy)..(n.bottom * sy)
                                }
                                if (hit != null) selectedNodeId = hit.second.id
                            }
                        },
                ) {
                    val sx = size.width / snapshot.screenWidth.coerceAtLeast(1).toFloat()
                    val sy = size.height / snapshot.screenHeight.coerceAtLeast(1).toFloat()
                    for ((_, n) in visibleNodes) {
                        if (n.visibility != "VISIBLE") continue
                        val l = n.left * sx
                        val t = n.top * sy
                        val w = ((n.right - n.left) * sx).coerceAtLeast(1f)
                        val h = ((n.bottom - n.top) * sy).coerceAtLeast(1f)
                        val isSel = n.id == selected.id
                        if (isSel) {
                            drawRect(selectedCol.copy(alpha = 0.22f), topLeft = Offset(l, t), size = Size(w, h))
                            drawRect(selectedCol, topLeft = Offset(l, t), size = Size(w, h), style = Stroke(width = 2.dp.toPx()))
                        } else {
                            drawRect(if (n.isCompose) composeCol else outlineCol, topLeft = Offset(l, t), size = Size(w, h), style = Stroke(width = if (n.isCompose) 1.dp.toPx() else 0.8.dp.toPx()))
                        }
                    }
                }
            }

            // Tree + Properties column
            Column(Modifier.weight(0.55f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LazyColumn(Modifier.weight(0.58f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    itemsKeyed(visibleNodes, key = { it.second.id }) { (depth, node) ->
                        val isSel = node.id == selected.id
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(Ca.radius.sm))
                                .background(if (isSel) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f) else Color.Transparent)
                                .clickable { selectedNodeId = node.id }
                                .padding(start = (depth * 8).dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                buildString {
                                    append(node.className)
                                    node.viewId?.let { append(" #$it") }
                                    node.text?.let { append(" \"$it\"") }
                                },
                                style = Ide.type.codeSmall,
                                color = when {
                                    isSel -> MaterialTheme.colorScheme.primary
                                    node.isCompose -> MaterialTheme.colorScheme.tertiary
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Box(
                    Modifier.weight(0.42f).fillMaxWidth()
                        .clip(RoundedCornerShape(Ca.radius.sm))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(8.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    SelectionContainer {
                        Text(
                            buildString {
                                appendLine("class: ${selected.className}${if (selected.isCompose) " [Compose]" else ""}${selected.viewId?.let { " (id/tag: $it)" } ?: ""}")
                                appendLine("bounds: [${selected.left}, ${selected.top}, ${selected.right}, ${selected.bottom}] (${selected.right - selected.left}×${selected.bottom - selected.top}px)")
                                appendLine("vis=${selected.visibility} clickable=${selected.clickable} enabled=${selected.enabled} alpha=${selected.alpha}")
                                if (selected.padding.size == 4 && !selected.isCompose) appendLine("padding: ${selected.padding}")
                                selected.text?.let { appendLine("text: \"$it\"") }
                                selected.contentDesc?.let { appendLine("contentDesc: \"$it\"") }
                                selected.semantics?.let { appendLine("semantics: $it") }
                            }.trimEnd(),
                            style = Ide.type.codeSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

private fun flattenLayoutTree(node: LayoutNodeUi, depth: Int = 0): List<Pair<Int, LayoutNodeUi>> {
    val out = ArrayList<Pair<Int, LayoutNodeUi>>()
    fun walk(n: LayoutNodeUi, d: Int) {
        out += d to n
        n.children.forEach { walk(it, d + 1) }
    }
    walk(node, depth)
    return out
}

@Composable
private fun NetworkInspectorBody(
    state: AppInspectorState,
    onRefresh: () -> Unit,
    onClear: () -> Unit,
) {
    var selected by remember(state.networkRequests) { mutableStateOf<NetworkRequestUi?>(state.networkRequests.firstOrNull()) }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            InspectorPill("Refresh") { onRefresh() }
            InspectorPill("Clear") { onClear() }
            Text(
                "Captures HttpURLConnection / OkHttp logs / custom IdeLogBridge.recordNetwork",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (state.activeSocketsNote.isNotBlank()) {
            Text(state.activeSocketsNote, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 2)
        }
        if (state.networkRequests.isEmpty()) {
            EmptyInspectorHint("No HTTP traffic captured yet. Execute an HttpURLConnection or OkHttp logged request in your debug app.")
            return
        }
        LazyColumn(Modifier.weight(if (selected != null) 0.55f else 1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            itemsKeyed(state.networkRequests, key = { it.id }) { req ->
                val isSel = selected?.id == req.id
                val statusColor = when {
                    req.statusCode in 200..299 -> Ide.colors.success
                    req.statusCode in 300..399 -> Ide.colors.warning
                    req.statusCode >= 400 -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.outline
                }
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(Ca.radius.sm))
                        .background(if (isSel) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surface.copy(alpha = 0.6f))
                        .clickable { selected = req }
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Chip(req.method, fill = MaterialTheme.colorScheme.surfaceVariant, textColor = MaterialTheme.colorScheme.primary)
                    if (req.statusCode > 0) Chip("${req.statusCode}", fill = statusColor.copy(alpha = 0.16f), textColor = statusColor)
                    Text(req.url, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${req.durationMs}ms", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                }
            }
        }
        selected?.let { req ->
            Box(
                Modifier.weight(0.45f).fillMaxWidth()
                    .clip(RoundedCornerShape(Ca.radius.sm))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(8.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                SelectionContainer {
                    Text(
                        buildString {
                            appendLine("${req.method} ${req.url} [${req.statusCode}] (${req.durationMs}ms via ${req.source})")
                            if (req.requestHeaders.isNotBlank()) appendLine("\n-- Request Headers --\n${req.requestHeaders}")
                            if (req.requestPreview.isNotBlank()) appendLine("\n-- Request Body --\n${req.requestPreview}")
                            if (req.responseHeaders.isNotBlank()) appendLine("\n-- Response Headers --\n${req.responseHeaders}")
                            if (req.responsePreview.isNotBlank()) appendLine("\n-- Response Body --\n${req.responsePreview}")
                        }.trimEnd(),
                        style = Ide.type.codeSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
private fun RuntimeOverviewBody(state: AppInspectorState) {
    if (!state.connected) {
        EmptyInspectorHint("Launch your debug APK to inspect JVM heap usage, active Activity, and live thread stack frames.")
        return
    }
    val ov = state.overview
    val heapFraction = if (ov.heapMaxMb > 0) (ov.heapUsedMb.toFloat() / ov.heapMaxMb.toFloat()).coerceIn(0f, 1f) else 0f
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Package: ${ov.packageName.ifEmpty { state.packageName }} • PID: ${ov.pid} • Activity: ${ov.activityName.ifEmpty { "-" }}",
            style = Ide.type.codeSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Heap: ${ov.heapUsedMb} / ${ov.heapMaxMb} MB", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            LinearProgressIndicator(progress = { heapFraction }, modifier = Modifier.weight(1f).height(5.dp))
        }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            items(ov.threads) { t ->
                Text(t, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

@Composable
private fun EmptyInspectorHint(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.outline)
    }
}

@Composable
private fun InspectorPill(label: String, selected: Boolean = false, onClick: () -> Unit) {
    Chip(
        label,
        fill = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        textColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.clip(RoundedCornerShape(999.dp)).clickable(onClick = onClick),
    )
}
