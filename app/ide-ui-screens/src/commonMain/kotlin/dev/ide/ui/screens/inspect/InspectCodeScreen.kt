package dev.ide.ui.screens.inspect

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
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.LocalOptimizeAllImportsRunner
import dev.ide.ui.LocalPluginFileOpener
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.TreeNode
import dev.ide.ui.backend.TreeViewMode
import dev.ide.ui.components.ExpressiveScaffold
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Project-wide **Inspect Code** studio: scans Kotlin, Java, and Android layout XML files using both the
 * IDE's live compiler diagnostics (`backend.editor.analyze`) and extra mobile-lint rules (hardcoded UI text,
 * deprecated/risky APIs, empty catch blocks, TODO/FIXME markers), with one-tap jump-to-line.
 */
@Composable
fun InspectCodeScreen(
    backend: IdeBackend,
    onBack: () -> Unit,
    onOpenIssueInEditor: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val openFile = LocalPluginFileOpener.current
    val optimizeImports = LocalOptimizeAllImportsRunner.current

    var scanning by remember { mutableStateOf(false) }
    var scannedCount by remember { mutableIntStateOf(0) }
    var totalCount by remember { mutableIntStateOf(0) }
    var issues by remember { mutableStateOf<List<InspectionIssue>>(emptyList()) }
    var search by remember { mutableStateOf("") }
    var severityFilter by remember { mutableStateOf<InspectionSeverity?>(null) }
    var categoryFilter by remember { mutableStateOf<InspectionCategory?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    fun startScan() {
        activeJob?.cancel()
        activeJob = scope.launch {
            scanning = true
            scannedCount = 0
            totalCount = 0
            val found = mutableListOf<InspectionIssue>()
            val candidates = withContext(Dispatchers.Default) {
                val paths = LinkedHashSet<String>()
                fun walk(node: TreeNode) {
                    val p = node.filePath
                    if (p != null && InspectCodeModel.isInspectablePath(p)) paths += p
                    for (c in node.children) walk(c)
                }
                walk(backend.files.fileTree(TreeViewMode.Project))
                walk(backend.files.fileTree(TreeViewMode.AllFiles))
                paths.toList().sorted()
            }
            totalCount = candidates.size
            for ((idx, path) in candidates.withIndex()) {
                val text = withContext(Dispatchers.Default) {
                    runCatching { backend.files.readFile(path) }.getOrNull()
                }
                if (text != null) {
                    val backendDiags = runCatching { backend.editor.analyze(path, text) }.getOrDefault(emptyList())
                    for (d in backendDiags) {
                        found += InspectCodeModel.fromBackendDiagnostic(path, d)
                    }
                    found += withContext(Dispatchers.Default) {
                        InspectCodeModel.scanExtraRules(path, text)
                    }
                }
                scannedCount = idx + 1
                if (idx % 5 == 0 || idx == candidates.lastIndex) {
                    issues = found.sortedWith(
                        compareBy({ it.severity.ordinal }, { it.fileName }, { it.line }),
                    )
                }
            }
            scanning = false
        }
    }

    LaunchedEffect(Unit) {
        startScan()
    }

    val summary = remember(issues) { InspectCodeModel.summarize(issues) }
    val filtered = remember(issues, search, severityFilter, categoryFilter) {
        InspectCodeModel.filter(issues, search, severityFilter, categoryFilter)
    }

    ExpressiveScaffold(
        title = "Inspect Code",
        onBack = onBack,
        actions = {
            if (scanning) {
                IconButtonCa(CaIcons.stop, "Stop scan", onClick = {
                    activeJob?.cancel()
                    scanning = false
                })
            } else {
                IconButtonCa(CaIcons.refresh, "Re-scan project", onClick = { startScan() })
            }
        },
    ) { pad ->
        Column(modifier = Modifier.fillMaxSize().padding(pad).background(MaterialTheme.colorScheme.background)) {
            if (scanning) {
                LinearProgressIndicator(
                    progress = { if (totalCount > 0) scannedCount.toFloat() / totalCount.toFloat() else 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "Scanning $scannedCount / $totalCount files…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }

            // Summary KPI Row
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                InspectMetricCard("Errors", summary.errors, MaterialTheme.colorScheme.error, severityFilter == InspectionSeverity.ERROR, Modifier.weight(1f)) {
                    severityFilter = if (severityFilter == InspectionSeverity.ERROR) null else InspectionSeverity.ERROR
                }
                InspectMetricCard("Warnings", summary.warnings, Ide.colors.warning, severityFilter == InspectionSeverity.WARNING, Modifier.weight(1f)) {
                    severityFilter = if (severityFilter == InspectionSeverity.WARNING) null else InspectionSeverity.WARNING
                }
                InspectMetricCard("Info / Lint", summary.info, MaterialTheme.colorScheme.primary, severityFilter == InspectionSeverity.INFO, Modifier.weight(1f)) {
                    severityFilter = if (severityFilter == InspectionSeverity.INFO) null else InspectionSeverity.INFO
                }
                InspectMetricCard("Files", summary.affectedFiles, Ide.colors.success, false, Modifier.weight(1f)) {
                    severityFilter = null
                    categoryFilter = null
                }
            }

            // Search + Optimize Imports action
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 7.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(CaIcons.search, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        BasicTextField(
                            value = search,
                            onValueChange = { search = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier.fillMaxWidth(),
                            decorationBox = { inner ->
                                if (search.isEmpty()) Text("Search issues or files…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                inner()
                            },
                        )
                    }
                }
                InspectPill("Optimize Imports", selected = false) {
                    optimizeImports()
                }
            }

            // Category Filter Chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                InspectPill("All (${issues.size})", selected = categoryFilter == null) { categoryFilter = null }
                for ((cat, count) in summary.byCategory.entries) {
                    InspectPill("${cat.label} ($count)", selected = categoryFilter == cat) {
                        categoryFilter = if (categoryFilter == cat) null else cat
                    }
                }
            }

            if (filtered.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(
                        if (scanning) "Analyzing project files…" else if (issues.isEmpty()) "No issues found across scanned files." else "No issues match the current filter.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(filtered) { item ->
                        InspectionIssueCard(item) {
                            openFile(item.filePath, item.startOffset)
                            onOpenIssueInEditor()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InspectMetricCard(
    label: String,
    count: Int,
    tint: androidx.compose.ui.graphics.Color,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) tint.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceContainerLow)
            .border(1.dp, if (selected) tint else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("$count", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = tint)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun InspectionIssueCard(
    issue: InspectionIssue,
    onClick: () -> Unit,
) {
    val tint = when (issue.severity) {
        InspectionSeverity.ERROR -> MaterialTheme.colorScheme.error
        InspectionSeverity.WARNING -> Ide.colors.warning
        InspectionSeverity.INFO -> MaterialTheme.colorScheme.primary
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(1.dp, tint.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(
                if (issue.severity == InspectionSeverity.INFO) CaIcons.info else CaIcons.warning,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(15.dp),
            )
            Text(
                "${issue.fileName}:${issue.line}",
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Box(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(tint.copy(alpha = 0.14f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(issue.category.label, style = MaterialTheme.typography.labelSmall, color = tint)
            }
        }
        Text(issue.message, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun InspectPill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val fill = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(fill)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(text, color = fg, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}
