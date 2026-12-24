package dev.ide.ui.screens.release

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.LocalManifestAnalyzerBridge
import dev.ide.ui.backend.RunStatus
import dev.ide.ui.backend.RunTaskOption
import dev.ide.ui.backend.TreeNode
import dev.ide.ui.backend.TreeViewMode
import dev.ide.ui.backend.UiSigningAssignments
import dev.ide.ui.components.ExpressiveScaffold
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/**
 * Android Studio-style **Release Build & Play Store `.aab` Preflight Wizard**:
 * verifies package ID, versionCode/versionName, targetSdk, merged manifest security audit,
 * release upload keystore assignment, and R8/ProGuard keep rules before launching signed
 * `bundleRelease` (`.aab`) or `assembleRelease` (`.apk`).
 */
@Composable
fun ReleaseWizardScreen(
    backend: IdeBackend,
    onBack: () -> Unit,
    onOpenMergedManifest: () -> Unit = {},
    onOpenKeystores: () -> Unit = {},
    onOpenR8Studio: () -> Unit = {},
    onOpenModuleConfig: (String?) -> Unit = {},
    onOpenApkAnalyzer: () -> Unit = {},
    onOpenCloudBuild: () -> Unit = {},
    onBuildStarted: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val manifestBridge = LocalManifestAnalyzerBridge.current
    val manifestState by manifestBridge.state.collectAsState()
    val buildState by backend.build.buildState.collectAsState()

    var modules by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedModule by remember { mutableStateOf<String?>(null) }
    var moduleMenuOpen by remember { mutableStateOf(false) }
    var signing by remember { mutableStateOf<UiSigningAssignments?>(null) }
    var proguardText by remember { mutableStateOf<String?>(null) }
    var tasks by remember { mutableStateOf<List<RunTaskOption>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var useCloudBuild by remember { mutableStateOf(false) }

    suspend fun loadChecks(moduleName: String?) {
        loading = true
        val signable = runCatching { backend.signing.signableModules() }.getOrDefault(emptyList())
        modules = signable
        val target = moduleName?.takeIf { it in signable } ?: signable.firstOrNull() ?: "app"
        selectedModule = target

        manifestBridge.analyzeModule(moduleName = target, primaryOverrideXml = null)
        signing = runCatching { backend.signing.signingAssignments(target) }.getOrNull()
        tasks = runCatching { backend.build.runTasks() }.getOrDefault(emptyList())
        proguardText = withContext(Dispatchers.Default) {
            var found: String? = null
            fun walk(node: TreeNode) {
                if (found != null) return
                val p = node.filePath
                if (p != null && p.replace('\\', '/').substringAfterLast('/').equals("proguard-rules.pro", ignoreCase = true)) {
                    found = runCatching { backend.files.readFile(p) }.getOrNull()
                    return
                }
                for (c in node.children) walk(c)
            }
            walk(backend.files.fileTree(TreeViewMode.Project))
            if (found == null) walk(backend.files.fileTree(TreeViewMode.AllFiles))
            found
        }
        loading = false
    }

    LaunchedEffect(Unit) { loadChecks(null) }

    val activeModule = selectedModule ?: "app"
    val nowMs = remember(manifestState, signing) { Clock.System.now().toEpochMilliseconds() }
    val report = remember(activeModule, manifestState, signing, proguardText, nowMs) {
        ReleasePreflightModel.evaluate(
            moduleName = activeModule,
            manifest = manifestState,
            signing = signing,
            proguardRulesText = proguardText,
            nowEpochMs = nowMs,
        )
    }
    val (bundleTask, apkTask) = remember(tasks, activeModule) {
        ReleasePreflightModel.findReleaseTasks(tasks, activeModule)
    }

    ExpressiveScaffold(
        title = "Release & .aab Wizard",
        onBack = onBack,
        actions = {
            if (modules.size > 1) {
                Box {
                    WizardPill(":$activeModule") { moduleMenuOpen = true }
                    DropdownMenu(expanded = moduleMenuOpen, onDismissRequest = { moduleMenuOpen = false }) {
                        for (m in modules) {
                            DropdownMenuItem(
                                text = { Text(":$m") },
                                onClick = {
                                    moduleMenuOpen = false
                                    scope.launch { loadChecks(m) }
                                },
                            )
                        }
                    }
                }
            }
            IconButtonCa(CaIcons.refresh, "Re-run preflight checks", onClick = { scope.launch { loadChecks(selectedModule) } })
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (buildState.status == RunStatus.Running) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(
                        "Building :${buildState.moduleName.ifBlank { activeModule }}…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Build Mode:",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ModeTogglePill("Local Build (Offline)", selected = !useCloudBuild) { useCloudBuild = false }
                    ModeTogglePill("Cloud Build (GitHub)", selected = useCloudBuild) { useCloudBuild = true }
                }
                if (useCloudBuild) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onOpenCloudBuild,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Build on GitHub Actions")
                        }
                        OutlinedButton(onClick = onOpenApkAnalyzer) {
                            Text("Analyze")
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                val t = bundleTask ?: return@Button
                                backend.build.runTask(t.id)
                                onBuildStarted()
                            },
                            enabled = bundleTask != null && buildState.status != RunStatus.Running,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (bundleTask != null) "Build .aab" else "No .aab task")
                        }
                        OutlinedButton(
                            onClick = {
                                val t = apkTask ?: return@OutlinedButton
                                backend.build.runTask(t.id)
                                onBuildStarted()
                            },
                            enabled = apkTask != null && buildState.status != RunStatus.Running,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Build .apk")
                        }
                        OutlinedButton(onClick = onOpenApkAnalyzer) {
                            Text("Analyze")
                        }
                    }
                }
            }
        },
    ) { pad ->
        if (loading) {
            Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(28.dp))
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(pad).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item {
                    ReadinessBanner(activeModule, report)
                }

                items(report.checks, key = { it.id }) { check ->
                    PreflightCheckCard(check) { target ->
                        when (target) {
                            ReleasePreflightModel.ACTION_MANIFEST -> onOpenMergedManifest()
                            ReleasePreflightModel.ACTION_KEYSTORE -> onOpenKeystores()
                            ReleasePreflightModel.ACTION_R8 -> onOpenR8Studio()
                            ReleasePreflightModel.ACTION_MODULE_CONFIG -> onOpenModuleConfig(activeModule)
                        }
                    }
                }

                item { Spacer(Modifier.height(12.dp)) }
            }
        }
    }
}

@Composable
private fun ReadinessBanner(moduleName: String, report: PreflightReport) {
    val tint = when {
        report.blockers > 0 -> MaterialTheme.colorScheme.error
        report.warnings > 0 -> Ide.colors.warning
        else -> Ide.colors.success
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(tint.copy(alpha = 0.10f))
            .border(1.dp, tint.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Column {
                Text(
                    if (report.readyForPlayStore) "Ready for Play Store" else "Fix Blockers Before Release",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = tint,
                )
                Text(
                    "Module :$moduleName • ${report.passed} passed • ${report.warnings} warning(s) • ${report.blockers} blocker(s)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "${report.score}%",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = tint,
            )
        }
        LinearProgressIndicator(
            progress = { report.score / 100f },
            color = tint,
            trackColor = tint.copy(alpha = 0.2f),
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(999.dp)),
        )
    }
}

@Composable
private fun PreflightCheckCard(
    check: PreflightCheck,
    onAction: (String) -> Unit,
) {
    val tint = when (check.status) {
        PreflightStatus.PASS -> Ide.colors.success
        PreflightStatus.WARN -> Ide.colors.warning
        PreflightStatus.FAIL -> MaterialTheme.colorScheme.error
    }
    val icon = when (check.status) {
        PreflightStatus.PASS -> CaIcons.check
        PreflightStatus.WARN, PreflightStatus.FAIL -> CaIcons.warning
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(1.dp, tint.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(check.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(check.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val label = check.actionLabel
        val target = check.actionTarget
        if (label != null && target != null) {
            Spacer(Modifier.width(4.dp))
            WizardPill(label) { onAction(target) }
        }
    }
}

@Composable
private fun WizardPill(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(MaterialTheme.colorScheme.primaryContainer)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(text, color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}

@Composable
private fun ModeTogglePill(text: String, selected: Boolean, onClick: () -> Unit) {
    val fill = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(fill)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 4.dp),
    ) {
        Text(text, color = fg, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}
