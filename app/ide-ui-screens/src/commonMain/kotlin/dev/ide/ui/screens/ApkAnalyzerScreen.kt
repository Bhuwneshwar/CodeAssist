package dev.ide.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import dev.ide.ui.distinctKeys
import dev.ide.ui.itemsKeyed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.LtrContent
import dev.ide.ui.backend.ApkAbiSummary
import dev.ide.ui.backend.ApkAnalysisUi
import dev.ide.ui.backend.ApkCategorySummary
import dev.ide.ui.backend.ApkDexSummary
import dev.ide.ui.backend.ApkEntryCategory
import dev.ide.ui.backend.ApkEntryUi
import dev.ide.ui.backend.FileActions
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.components.Chip
import dev.ide.ui.components.ExpressiveScaffold
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Ide
import kotlinx.coroutines.launch

private enum class ApkAnalyzerTab(val label: String) {
    Overview("Overview"),
    Files("Files"),
    Manifest("Manifest"),
    Diff("Diff"),
}

private enum class ApkDiffFilter(val label: String) {
    Changes("Changes"),
    Added("Added"),
    Removed("Removed"),
    Grown("Grown"),
    Shrunk("Shrunk"),
}

/**
 * Android Studio-style APK Analyzer: inspect package metadata, DEX 64K method budgets, native ABIs,
 * category size breakdown, searchable archive entries, and decoded binary AndroidManifest.xml.
 */
@Composable
fun ApkAnalyzerScreen(
    backend: IdeBackend,
    initialPath: String? = null,
    fileActions: FileActions = FileActions.None,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var availableApks by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedPath by remember(initialPath) { mutableStateOf(initialPath) }
    var analysis by remember { mutableStateOf<ApkAnalysisUi?>(null) }
    var loading by remember { mutableStateOf(false) }
    var tab by remember { mutableStateOf(ApkAnalyzerTab.Overview) }
    var pickerOpen by remember { mutableStateOf(false) }

    fun loadApk(path: String) {
        selectedPath = path
        loading = true
        scope.launch {
            analysis = runCatching { backend.build.analyzeApk(path) }.getOrNull()
            loading = false
        }
    }

    LaunchedEffect(initialPath) {
        val found = runCatching { backend.build.listProjectApks() }.getOrDefault(emptyList())
        availableApks = if (initialPath != null && initialPath !in found) listOf(initialPath) + found else found
        val target = initialPath ?: found.firstOrNull()
        if (target != null) loadApk(target)
    }

    val currentPath = selectedPath
    val canInstall = currentPath != null && fileActions.canInstallApk && FileActions.isBuiltApk(currentPath)

    ExpressiveScaffold(
        title = "APK Analyzer",
        onBack = onBack,
        actions = {
            if (fileActions.canPickFile) {
                IconButtonCa(CaIcons.folderOpen, "Pick APK file", onClick = {
                    fileActions.pickFile(listOf("apk")) { picked ->
                        if (picked != null) {
                            if (picked !in availableApks) availableApks = listOf(picked) + availableApks
                            loadApk(picked)
                        }
                    }
                })
            }
            if (canInstall && currentPath != null) {
                ApkPillButton("Install", CaIcons.play, accent = true) { fileActions.installApk(currentPath) }
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (availableApks.isNotEmpty() || currentPath != null) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.weight(1f)) {
                        val displayName = currentPath?.substringAfterLast('/')?.substringAfterLast('\\') ?: "Select APK"
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(Ca.radius.control))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
                                .clickable(enabled = availableApks.size > 1) { pickerOpen = true }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(CaIcons.box, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                            Text(
                                displayName,
                                color = MaterialTheme.colorScheme.onSurface,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (availableApks.size > 1) {
                                Icon(CaIcons.caretDown, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.outline)
                            }
                        }
                        DropdownMenu(expanded = pickerOpen, onDismissRequest = { pickerOpen = false }) {
                            availableApks.forEach { apk ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            apk.substringAfterLast('/').substringAfterLast('\\'),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    onClick = { pickerOpen = false; loadApk(apk) },
                                )
                            }
                        }
                    }
                    analysis?.let {
                        Chip(
                            formatBytes(it.fileSizeBytes),
                            fill = MaterialTheme.colorScheme.primaryContainer,
                            textColor = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            if (loading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(28.dp))
                        Text("Inspecting APK archive…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                return@ExpressiveScaffold
            }

            val data = analysis
            if (data == null) {
                EmptyApkState(
                    hasPicker = fileActions.canPickFile,
                    onPick = {
                        fileActions.pickFile(listOf("apk")) { picked ->
                            if (picked != null) {
                                availableApks = listOf(picked) + availableApks
                                loadApk(picked)
                            }
                        }
                    },
                )
                return@ExpressiveScaffold
            }

            val err = data.error
            if (err != null) {
                Surface(
                    Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(Ca.radius.md),
                ) {
                    Text(
                        err,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(14.dp),
                    )
                }
                return@ExpressiveScaffold
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ApkAnalyzerTab.entries.forEach { t ->
                    val selected = t == tab
                    Box(
                        Modifier.clip(RoundedCornerShape(Ca.radius.pill))
                            .background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh)
                            .border(
                                1.dp,
                                if (selected) Color.Transparent else MaterialTheme.colorScheme.outlineVariant,
                                RoundedCornerShape(Ca.radius.pill),
                            )
                            .clickable { tab = t }
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                    ) {
                        Text(
                            t.label,
                            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }

            when (tab) {
                ApkAnalyzerTab.Overview -> ApkOverviewTab(data)
                ApkAnalyzerTab.Files -> ApkFilesTab(data)
                ApkAnalyzerTab.Manifest -> ApkManifestTab(data)
                ApkAnalyzerTab.Diff -> ApkDiffTab(
                    target = data,
                    availableApks = availableApks,
                    backend = backend,
                    fileActions = fileActions,
                    onApkDiscovered = { picked ->
                        if (picked !in availableApks) availableApks = listOf(picked) + availableApks
                    },
                )
            }
        }
    }
}

@Composable
private fun EmptyApkState(hasPicker: Boolean, onPick: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(24.dp),
        ) {
            Icon(CaIcons.box, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.outline)
            Text("No APK built yet", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(
                "Build your app or long-press any .apk in the file tree to inspect DEX counts, native ABIs, entry sizes, and decoded manifest.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (hasPicker) ApkPillButton("Pick an APK file", CaIcons.folderOpen, accent = true, onClick = onPick)
        }
    }
}

@Composable
private fun ApkOverviewTab(data: ApkAnalysisUi) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionCard("App Identity & Signing") {
            KeyValueRow("Package", data.packageName ?: "Unknown")
            KeyValueRow(
                "Version",
                listOfNotNull(data.versionName, data.versionCode?.let { "($it)" }).joinToString(" ").ifEmpty { "Unknown" },
            )
            KeyValueRow(
                "SDK",
                "min ${data.minSdk ?: "?"} · target ${data.targetSdk ?: "?"}",
            )
            KeyValueRow("Archive size", "${formatBytes(data.fileSizeBytes)} (${formatBytes(data.totalUncompressedBytes)} unpacked)")
            KeyValueRow("Signature", data.signingSummary)
        }

        SectionCard("Size Breakdown") {
            val total = data.totalUncompressedBytes.coerceAtLeast(1L)
            data.categories.forEach { cat ->
                CategoryBarRow(cat, total)
            }
        }

        if (data.dexFiles.isNotEmpty()) {
            SectionCard("DEX Files (${data.dexFiles.size})") {
                data.dexFiles.forEach { dex ->
                    DexRow(dex)
                }
            }
        }

        if (data.abis.isNotEmpty()) {
            SectionCard("Native Libraries (${data.abis.size} ABIs)") {
                data.abis.forEach { abi ->
                    AbiRow(abi)
                }
            }
        }
    }
}

@Composable
private fun ApkFilesTab(data: ApkAnalysisUi) {
    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf<ApkEntryCategory?>(null) }
    val q = query.trim()
    val filtered = remember(data.entries, q, category) {
        data.entries.filter { e ->
            (category == null || e.category == category) && (q.isEmpty() || e.path.contains(q, ignoreCase = true))
        }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(CaIcons.search, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.primary)
            Box(Modifier.weight(1f)) {
                if (query.isEmpty()) Text("Filter ${data.entries.size} entries…", color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyMedium)
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Icon(CaIcons.close, "Clear", Modifier.size(15.dp).clickable { query = "" }, tint = MaterialTheme.colorScheme.outline)
            }
        }

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChipPill("All (${data.entries.size})", category == null) { category = null }
            data.categories.forEach { c ->
                FilterChipPill("${categoryLabel(c.category)} (${c.fileCount})", category == c.category) {
                    category = if (category == c.category) null else c.category
                }
            }
        }

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            itemsKeyed(filtered, key = { it.path }) { entry ->
                EntryRow(entry, data.totalUncompressedBytes.coerceAtLeast(1L))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApkManifestTab(data: ApkAnalysisUi) {
    val clipboard = LocalClipboardManager.current
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (data.permissions.isNotEmpty()) {
            SectionCard("Permissions (${data.permissions.size})") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    data.permissions.forEach { perm ->
                        Chip(
                            perm.substringAfterLast('.'),
                            fill = MaterialTheme.colorScheme.surfaceContainerHighest,
                            textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        val componentTotal = data.activities.size + data.services.size + data.receivers.size + data.providers.size
        if (componentTotal > 0) {
            SectionCard("Components ($componentTotal)") {
                ComponentGroup("Activities", data.activities)
                ComponentGroup("Services", data.services)
                ComponentGroup("Receivers", data.receivers)
                ComponentGroup("Providers", data.providers)
            }
        }

        val xml = data.decodedManifestXml
        if (xml != null) {
            SectionCard(
                title = "Decoded AndroidManifest.xml",
                trailing = {
                    IconButtonCa(CaIcons.copy, "Copy Manifest XML", onClick = {
                        clipboard.setText(AnnotatedString(xml))
                    })
                },
            ) {
                LtrContent {
                    SelectionContainer {
                        Text(
                            xml,
                            style = Ide.type.codeSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ApkDiffTab(
    target: ApkAnalysisUi,
    availableApks: List<String>,
    backend: IdeBackend,
    fileActions: FileActions,
    onApkDiscovered: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val candidates = remember(availableApks, target.filePath) {
        availableApks.filter { it != target.filePath }
    }
    var basePath by remember(target.filePath, candidates) {
        mutableStateOf(candidates.firstOrNull())
    }
    var baseAnalysis by remember { mutableStateOf<ApkAnalysisUi?>(null) }
    var loadingBase by remember { mutableStateOf(false) }
    var pickerOpen by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf(ApkDiffFilter.Changes) }
    var query by remember { mutableStateOf("") }

    fun loadBase(path: String) {
        basePath = path
        loadingBase = true
        scope.launch {
            baseAnalysis = runCatching { backend.build.analyzeApk(path) }.getOrNull()
            loadingBase = false
        }
    }

    LaunchedEffect(basePath) {
        val p = basePath
        if (p != null && baseAnalysis?.filePath != p) {
            loadBase(p)
        }
    }

    val diff = remember(baseAnalysis, target) {
        val b = baseAnalysis
        if (b != null && b.error == null) diffApks(b, target) else null
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.weight(1f)) {
                val baseLabel = basePath?.substringAfterLast('/')?.substringAfterLast('\\')
                    ?: "Pick baseline APK…"
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(Ca.radius.control))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
                        .clickable(enabled = candidates.isNotEmpty()) { pickerOpen = true }
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Old:", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                    Text(
                        baseLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (candidates.isNotEmpty()) {
                        Icon(CaIcons.caretDown, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.outline)
                    }
                }
                DropdownMenu(expanded = pickerOpen, onDismissRequest = { pickerOpen = false }) {
                    candidates.forEach { apk ->
                        DropdownMenuItem(
                            text = { Text(apk.substringAfterLast('/').substringAfterLast('\\'), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            onClick = { pickerOpen = false; loadBase(apk) },
                        )
                    }
                }
            }
            if (fileActions.canPickFile) {
                ApkPillButton("Pick Old", CaIcons.folderOpen, accent = false) {
                    fileActions.pickFile(listOf("apk")) { picked ->
                        if (picked != null) {
                            onApkDiscovered(picked)
                            loadBase(picked)
                        }
                    }
                }
            }
        }

        if (loadingBase) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(26.dp))
            }
            return
        }

        val err = baseAnalysis?.error
        if (err != null) {
            Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(Ca.radius.md)) {
                Text(err, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp))
            }
            return
        }

        if (diff == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "Pick another APK to compare archive size, DEX method counts, and every changed entry.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(20.dp),
                )
            }
            return
        }

        val q = query.trim()
        val filteredEntries = remember(diff.entries, filter, q) {
            diff.entries.filter { e ->
                val matchesFilter = when (filter) {
                    ApkDiffFilter.Changes -> e.kind != ApkDiffKind.UNCHANGED
                    ApkDiffFilter.Added -> e.kind == ApkDiffKind.ADDED
                    ApkDiffFilter.Removed -> e.kind == ApkDiffKind.REMOVED
                    ApkDiffFilter.Grown -> e.deltaBytes > 0L
                    ApkDiffFilter.Shrunk -> e.deltaBytes < 0L
                }
                matchesFilter && (q.isEmpty() || e.path.contains(q, ignoreCase = true))
            }
        }

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            distinctKeys {
            item(key = "summary") {
                SectionCard("Delta Summary") {
                    val deltaColor = sizeDeltaColor(diff.fileDeltaBytes)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "${formatBytes(diff.baseFileBytes)} → ${formatBytes(diff.targetFileBytes)}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                "Unpacked: ${formatSignedBytes(diff.unpackedDeltaBytes)} (${formatPercentDelta(diff.baseUnpackedBytes, diff.targetUnpackedBytes)})",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Chip(
                            "${formatSignedBytes(diff.fileDeltaBytes)} (${formatPercentDelta(diff.baseFileBytes, diff.targetFileBytes)})",
                            fill = deltaColor.copy(alpha = 0.16f),
                            textColor = deltaColor,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Chip("+${diff.addedCount} added", fill = Ide.colors.run.copy(alpha = 0.14f), textColor = Ide.colors.run)
                        Chip("-${diff.removedCount} removed", fill = MaterialTheme.colorScheme.error.copy(alpha = 0.14f), textColor = MaterialTheme.colorScheme.error)
                        Chip("~${diff.modifiedCount} modified", fill = Ide.colors.warning.copy(alpha = 0.14f), textColor = Ide.colors.warning)
                    }
                }
            }

            if (diff.categoryDeltas.isNotEmpty()) {
                item(key = "cat-deltas") {
                    SectionCard("By Category") {
                        diff.categoryDeltas.forEach { cd ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(categoryLabel(cd.category), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                                Text(
                                    "${formatSignedBytes(cd.deltaBytes)} (${formatPercentDelta(cd.baseBytes, cd.targetBytes)})",
                                    style = Ide.type.codeSmall,
                                    color = sizeDeltaColor(cd.deltaBytes),
                                )
                            }
                        }
                    }
                }
            }

            if (diff.dexDeltas.isNotEmpty()) {
                item(key = "dex-deltas") {
                    SectionCard("DEX Method Impact") {
                        diff.dexDeltas.forEach { dd ->
                            val mSign = if (dd.deltaMethods > 0) "+" else ""
                            val cSign = if (dd.deltaClasses > 0) "+" else ""
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(dd.name, style = Ide.type.codeSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                                Text(
                                    "${formatSignedBytes(dd.deltaBytes)} · $mSign${dd.deltaMethods} m · $cSign${dd.deltaClasses} c",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = sizeDeltaColor(dd.deltaBytes),
                                )
                            }
                        }
                    }
                }
            }

            item(key = "filters") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        Modifier.fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(CaIcons.search, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.primary)
                        Box(Modifier.weight(1f)) {
                            if (query.isEmpty()) Text("Filter changed entries…", color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyMedium)
                            BasicTextField(
                                value = query,
                                onValueChange = { query = it },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (query.isNotEmpty()) {
                            Icon(CaIcons.close, "Clear", Modifier.size(15.dp).clickable { query = "" }, tint = MaterialTheme.colorScheme.outline)
                        }
                    }
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ApkDiffFilter.entries.forEach { f ->
                            FilterChipPill(f.label, filter == f) { filter = f }
                        }
                    }
                }
            }

            if (filteredEntries.isEmpty()) {
                item(key = "empty") {
                    Text(
                        "No entries match this filter.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            } else {
                itemsKeyed(filteredEntries, key = { it.path }) { entry ->
                    val prefix = when (entry.kind) {
                        ApkDiffKind.ADDED -> "+"
                        ApkDiffKind.REMOVED -> "-"
                        ApkDiffKind.MODIFIED -> "~"
                        ApkDiffKind.UNCHANGED -> "="
                    }
                    val dc = sizeDeltaColor(entry.deltaBytes)
                    Row(
                        Modifier.fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(Ca.radius.sm))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(prefix, style = Ide.type.codeSmall, fontWeight = FontWeight.Bold, color = dc)
                        Text(
                            entry.path,
                            style = Ide.type.codeSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            formatSignedBytes(entry.deltaBytes),
                            style = Ide.type.codeSmall,
                            color = dc,
                        )
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun sizeDeltaColor(deltaBytes: Long): Color = when {
    deltaBytes > 0L -> MaterialTheme.colorScheme.error
    deltaBytes < 0L -> Ide.colors.run
    else -> MaterialTheme.colorScheme.outline
}

@Composable
private fun ComponentGroup(label: String, items: List<String>) {
    if (items.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            "$label (${items.size})",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
        )
        items.forEach { item ->
            Text(item, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Surface(
        Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(Ca.radius.md),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                trailing?.invoke()
            }
            content()
        }
    }
}

@Composable
private fun KeyValueRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
            modifier = Modifier.width(92.dp),
        )
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun CategoryBarRow(cat: ApkCategorySummary, totalBytes: Long) {
    val pct = ((cat.uncompressedBytes * 100.0) / totalBytes).coerceIn(0.0, 100.0)
    val fraction = (cat.uncompressedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0.02f, 1f)
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${categoryLabel(cat.category)} (${cat.fileCount})",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                "${formatBytes(cat.uncompressedBytes)} · ${pct.toInt()}%",
                style = Ide.type.codeSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Box(
            Modifier.fillMaxWidth().height(5.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(Ca.radius.pill))
        ) {
            Box(
                Modifier.fillMaxWidth(fraction).height(5.dp)
                    .background(categoryColor(cat.category), RoundedCornerShape(Ca.radius.pill))
            )
        }
    }
}

@Composable
private fun DexRow(dex: ApkDexSummary) {
    val methodLimit = 65_536f
    val ratio = (dex.methodCount / methodLimit).coerceIn(0.02f, 1f)
    val over = dex.methodCount > 65_536
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(dex.name, style = Ide.type.codeSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            Text(formatBytes(dex.sizeBytes), style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.primary)
        }
        Text(
            "${dex.methodCount} methods · ${dex.classCount} classes · ${dex.fieldCount} fields · ${dex.stringCount} strings",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(
            Modifier.fillMaxWidth().height(4.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(Ca.radius.pill))
        ) {
            Box(
                Modifier.fillMaxWidth(ratio).height(4.dp)
                    .background(if (over) MaterialTheme.colorScheme.error else Ide.colors.run, RoundedCornerShape(Ca.radius.pill))
            )
        }
    }
}

@Composable
private fun AbiRow(abi: ApkAbiSummary) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(abi.abi, style = Ide.type.codeSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        Text("${abi.libCount} .so · ${formatBytes(abi.totalBytes)}", style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun EntryRow(entry: ApkEntryUi, totalBytes: Long) {
    val pct = (entry.uncompressedBytes * 100.0) / totalBytes
    Row(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(Ca.radius.sm))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(8.dp).background(categoryColor(entry.category), RoundedCornerShape(2.dp)))
        Text(
            entry.path,
            style = Ide.type.codeSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            "${formatBytes(entry.uncompressedBytes)} (${pct.toInt()}%)",
            style = Ide.type.codeSmall,
            color = MaterialTheme.colorScheme.outline,
        )
    }
}

@Composable
private fun FilterChipPill(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(Ca.radius.pill))
            .background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(1.dp, if (selected) Color.Transparent else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.pill))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun categoryLabel(c: ApkEntryCategory): String = when (c) {
    ApkEntryCategory.DEX -> "DEX"
    ApkEntryCategory.NATIVE -> "Native (.so)"
    ApkEntryCategory.RESOURCES -> "Resources"
    ApkEntryCategory.ASSETS -> "Assets"
    ApkEntryCategory.MANIFEST -> "Manifest"
    ApkEntryCategory.SIGNING -> "Signing"
    ApkEntryCategory.OTHER -> "Other"
}

@Composable
private fun categoryColor(c: ApkEntryCategory): Color = when (c) {
    ApkEntryCategory.DEX -> MaterialTheme.colorScheme.primary
    ApkEntryCategory.NATIVE -> Ide.colors.warning
    ApkEntryCategory.RESOURCES -> Ide.colors.run
    ApkEntryCategory.ASSETS -> MaterialTheme.colorScheme.tertiary
    ApkEntryCategory.MANIFEST -> MaterialTheme.colorScheme.secondary
    ApkEntryCategory.SIGNING -> MaterialTheme.colorScheme.outline
    ApkEntryCategory.OTHER -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024L -> "${bytes} B"
    bytes < 1024L * 1024L -> "${bytes / 1024}.${((bytes % 1024) * 10) / 1024} KB"
    else -> "${bytes / (1024 * 1024)}.${((bytes % (1024 * 1024)) * 10) / (1024 * 1024)} MB"
}

@Composable
private fun ApkPillButton(label: String, icon: ImageVector, accent: Boolean, onClick: () -> Unit) {
    val bg = if (accent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest
    val fg = if (accent) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
    Row(
        Modifier.clip(RoundedCornerShape(Ca.radius.pill))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, Modifier.size(15.dp), tint = fg)
        Text(label, color = fg, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
    }
}
