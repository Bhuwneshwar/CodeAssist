package dev.ide.ui.screens.manifest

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.LtrContent
import dev.ide.ui.backend.AuditSeverityUi
import dev.ide.ui.backend.LocalManifestAnalyzerBridge
import dev.ide.ui.backend.ManifestAnalysisUi
import dev.ide.ui.backend.ManifestAuditFindingUi
import dev.ide.ui.backend.ManifestComponentUi
import dev.ide.ui.backend.ManifestPermissionUi
import dev.ide.ui.backend.ManifestSourceUi
import dev.ide.ui.backend.PermissionProtectionUi
import dev.ide.ui.components.ExpressiveScaffold
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.ext.EditorPreviewContext
import dev.ide.ui.ext.EditorPreviewContribution
import dev.ide.ui.ext.UiContributionScope
import dev.ide.ui.ext.UiPlugin
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ide
import kotlinx.coroutines.launch

/**
 * Contributes the Android Studio-style **Merged Manifest & Permissions Analyzer** both as an
 * [EditorPreviewContribution] on `AndroidManifest.xml` (Code / Design / Split views) and as a
 * full standalone studio screen reachable from Tools / Command Palette.
 */
object MergedManifestUiPlugin : UiPlugin {
    override val id: String = "ide-merged-manifest"

    override fun contributeUi(scope: UiContributionScope) {
        scope.editorPreview(
            EditorPreviewContribution(
                id = "merged-manifest-analyzer",
                title = "Merged Manifest",
                appliesTo = ::isAndroidManifestPath,
                fullScreen = true,
                content = { ctx -> MergedManifestPreviewPane(ctx) },
            ),
        )
    }
}

fun isAndroidManifestPath(path: String): Boolean {
    val file = path.replace('\\', '/').substringAfterLast('/')
    return file.equals("AndroidManifest.xml", ignoreCase = true)
}

private enum class ManifestStudioTab(val label: String) {
    Permissions("Permissions & Audit"),
    Components("Components"),
    Sources("Merge Sources"),
    MergedXml("Merged XML"),
}

@Composable
fun MergedManifestPreviewPane(ctx: EditorPreviewContext) {
    val bridge = LocalManifestAnalyzerBridge.current
    val state by bridge.state.collectAsState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(ctx.path, ctx.text) {
        bridge.analyzeModule(moduleName = null, primaryOverrideXml = ctx.text)
    }

    MergedManifestBody(
        state = state,
        showModulePicker = false,
        onRefresh = { scope.launch { bridge.analyzeModule(null, ctx.text) } },
        onSelectModule = { mod -> scope.launch { bridge.analyzeModule(mod, null) } },
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
fun MergedManifestScreen(onBack: () -> Unit) {
    val bridge = LocalManifestAnalyzerBridge.current
    val state by bridge.state.collectAsState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        bridge.analyzeModule(moduleName = null, primaryOverrideXml = null)
    }

    ExpressiveScaffold(
        title = "Merged Manifest & Permissions",
        onBack = onBack,
        actions = {
            IconButtonCa(
                icon = CaIcons.refresh,
                contentDescription = "Re-analyze merged manifest",
                onClick = { scope.launch { bridge.analyzeModule(state.moduleName.ifBlank { null }, null) } },
            )
        },
    ) { pad ->
        MergedManifestBody(
            state = state,
            showModulePicker = true,
            onRefresh = { scope.launch { bridge.analyzeModule(state.moduleName.ifBlank { null }, null) } },
            onSelectModule = { mod -> scope.launch { bridge.analyzeModule(mod, null) } },
            modifier = Modifier.fillMaxSize().padding(pad),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MergedManifestBody(
    state: ManifestAnalysisUi,
    showModulePicker: Boolean,
    onRefresh: () -> Unit,
    onSelectModule: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var activeTab by remember { mutableStateOf(ManifestStudioTab.Permissions) }
    var moduleMenuOpen by remember { mutableStateOf(false) }

    Column(modifier = modifier.background(MaterialTheme.colorScheme.background)) {
        // Header banner with package, SDK, variant, and module switcher.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.packageName.ifBlank { state.moduleName.ifBlank { "AndroidManifest.xml" } },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = buildList {
                    if (state.moduleName.isNotBlank()) add(":${state.moduleName}")
                    if (state.variantName.isNotBlank()) add(state.variantName)
                    state.minSdk?.let { add("minSdk $it") }
                    state.targetSdk?.let { add("targetSdk $it") }
                    state.versionName?.let { add("v$it") }
                }.joinToString(" • ")
                if (meta.isNotEmpty()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (showModulePicker && state.availableModules.size > 1) {
                Box {
                    StudioPillButton(
                        text = ":${state.moduleName.ifBlank { "app" }}",
                        selected = false,
                        onClick = { moduleMenuOpen = true },
                    )
                    DropdownMenu(expanded = moduleMenuOpen, onDismissRequest = { moduleMenuOpen = false }) {
                        for (mod in state.availableModules) {
                            DropdownMenuItem(
                                text = { Text(":$mod") },
                                onClick = {
                                    moduleMenuOpen = false
                                    onSelectModule(mod)
                                },
                            )
                        }
                    }
                }
            }
            IconButtonCa(icon = CaIcons.refresh, contentDescription = "Refresh", onClick = onRefresh)
        }

        // Tabs row
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ManifestStudioTab.entries.forEach { tab ->
                val countSuffix = when (tab) {
                    ManifestStudioTab.Permissions -> " (${state.permissions.size})"
                    ManifestStudioTab.Components -> " (${state.components.size})"
                    ManifestStudioTab.Sources -> " (${state.sources.size})"
                    ManifestStudioTab.MergedXml -> ""
                }
                StudioPillButton(
                    text = tab.label + countSuffix,
                    selected = activeTab == tab,
                    onClick = { activeTab = tab },
                )
            }
        }

        when {
            state.busy -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp))
                }
            }
            state.error != null && state.mergedXml.isBlank() -> {
                Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = state.error ?: "",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            else -> when (activeTab) {
                ManifestStudioTab.Permissions -> PermissionsAndAuditPane(state)
                ManifestStudioTab.Components -> ComponentsPane(state.components)
                ManifestStudioTab.Sources -> SourcesAndDiagnosticsPane(state)
                ManifestStudioTab.MergedXml -> MergedXmlPane(state.mergedXml)
            }
        }
    }
}

@Composable
private fun PermissionsAndAuditPane(state: ManifestAnalysisUi) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.findings.isNotEmpty()) {
            item {
                Text(
                    "Security & API Compatibility Audit (${state.findings.size})",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            items(state.findings) { finding ->
                AuditFindingCard(finding)
            }
        }

        item {
            Spacer(Modifier.height(4.dp))
            Text(
                "Merged Permissions (${state.permissions.size})",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (state.permissions.isEmpty()) {
            item {
                Text(
                    "No <uses-permission> declarations in merged manifest.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(state.permissions) { perm ->
                PermissionCard(perm)
            }
        }

        if (state.features.isNotEmpty()) {
            item {
                Spacer(Modifier.height(4.dp))
                Text(
                    "Hardware / Software Features (${state.features.size})",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            items(state.features) { f ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(10.dp),
                ) {
                    Text(f, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun AuditFindingCard(finding: ManifestAuditFindingUi) {
    val tint = when (finding.severity) {
        AuditSeverityUi.ERROR -> MaterialTheme.colorScheme.error
        AuditSeverityUi.WARNING -> Ide.colors.warning
        AuditSeverityUi.INFO -> MaterialTheme.colorScheme.primary
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, tint.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
            .background(tint.copy(alpha = 0.08f))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(
                imageVector = if (finding.severity == AuditSeverityUi.INFO) CaIcons.info else CaIcons.warning,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(16.dp),
            )
            Text(finding.title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = tint)
        }
        Text(finding.detail, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun PermissionCard(perm: ManifestPermissionUi) {
    val badgeColor = when (perm.protection) {
        PermissionProtectionUi.DANGEROUS -> Ide.colors.warning
        PermissionProtectionUi.SPECIAL -> MaterialTheme.colorScheme.error
        PermissionProtectionUi.SIGNATURE -> Color(0xFF9C27B0)
        PermissionProtectionUi.NORMAL -> Ide.colors.success
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = perm.simpleName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Box(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(badgeColor.copy(alpha = 0.16f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(perm.protection.name, style = MaterialTheme.typography.labelSmall, color = badgeColor, fontWeight = FontWeight.Medium)
            }
        }
        Text(perm.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            text = "From: ${perm.introducedBy}" + (perm.maxSdkVersion?.let { " • maxSdkVersion=$it" } ?: ""),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
        )
        if (perm.note.isNotBlank()) {
            Text(perm.note, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ComponentsPane(components: List<ManifestComponentUi>) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (components.isEmpty()) {
            item {
                Text(
                    "No components (<activity>, <service>, <receiver>, <provider>) declared.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(components) { comp ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                "<${comp.kind}>",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                        Text(
                            comp.name,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    val attrs = buildList {
                        add("exported=${comp.exported ?: "(unspecified)"}")
                        comp.permission?.let { add("permission=$it") }
                    }.joinToString(" • ")
                    Text(attrs, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (comp.intentActions.isNotEmpty()) {
                        Text(
                            "Actions: ${comp.intentActions.joinToString(", ")}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SourcesAndDiagnosticsPane(state: ManifestAnalysisUi) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Text(
                "Manifest Merge Contributors (${state.sources.size})",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        items(state.sources) { src ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(src.kind, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
                Text(src.label, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                Text(
                    "${src.permissionCount} perms • ${src.componentCount} comps",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (state.diagnostics.isNotEmpty()) {
            item {
                Spacer(Modifier.height(4.dp))
                Text(
                    "Merger Log (${state.diagnostics.size})",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            items(state.diagnostics) { diag ->
                Text(
                    "[${diag.severity.name}] ${diag.message}",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(8.dp),
                )
            }
        }
    }
}

@Composable
private fun MergedXmlPane(xml: String) {
    val clipboard = LocalClipboardManager.current
    Column(modifier = Modifier.fillMaxSize().padding(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StudioPillButton(
                text = "Copy Merged XML",
                selected = false,
                onClick = { clipboard.setText(AnnotatedString(xml)) },
            )
        }
        LtrContent {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Ide.colors.consoleBg)
                    .padding(10.dp)
                    .verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState()),
            ) {
                SelectionContainer {
                    Text(
                        text = xml,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
private fun StudioPillButton(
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
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
