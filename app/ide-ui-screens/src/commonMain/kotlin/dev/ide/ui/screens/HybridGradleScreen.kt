package dev.ide.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.LocalHostFileActions
import dev.ide.ui.LocalHybridGradleOpener
import dev.ide.ui.LtrContent
import dev.ide.ui.backend.FileActions
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.LocalHybridGradleBridge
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
 * Contributes the bottom **Gradle / Cloud** tool window inside [dev.ide.ui.components.BuildConsole] for running
 * real GitHub Actions cloud builds or local/ADB shell `./gradlew` commands on unsupported Gradle projects.
 */
object HybridGradleUiPlugin : UiPlugin {
    override val id: String = "ide-hybrid-gradle"

    override fun contributeUi(scope: UiContributionScope) {
        scope.toolWindow(
            ToolWindowContribution(
                id = "gradle.hybrid",
                title = "Gradle / Cloud",
                iconId = "upload",
                anchor = ToolWindowAnchor.BOTTOM,
                order = 560,
                content = { ctx ->
                    val openFull = LocalHybridGradleOpener.current
                    HybridGradleContent(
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

private enum class HybridGradleTab(val label: String) {
    InbuiltUbuntu("Inbuilt Ubuntu"),
    Cloud("Cloud Build (GitHub Actions)"),
    LocalShell("Termux / Local Gradle"),
}

@Composable
fun HybridGradleScreen(
    backend: IdeBackend?,
    onBack: () -> Unit,
    onOpenApkAnalyzer: ((String) -> Unit)? = null,
    onOpenErrorLocation: ((path: String, line: Int, col: Int) -> Unit)? = null,
) {
    ExpressiveScaffold(
        title = "Cloud Build & Gradle Runner",
        onBack = onBack,
    ) { padding ->
        HybridGradleContent(
            backend = backend,
            compact = false,
            onExpand = null,
            onOpenApkAnalyzer = onOpenApkAnalyzer,
            onOpenErrorLocation = onOpenErrorLocation,
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

@Composable
fun HybridGradleContent(
    backend: IdeBackend?,
    compact: Boolean,
    onExpand: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onOpenApkAnalyzer: ((String) -> Unit)? = null,
    onOpenErrorLocation: ((path: String, line: Int, col: Int) -> Unit)? = null,
) {
    val bridge = LocalHybridGradleBridge.current
    val state by bridge.state.collectAsState()
    val fileActions = LocalHostFileActions.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(HybridGradleTab.Cloud) }

    var owner by remember(state.repoOwner) { mutableStateOf(state.repoOwner) }
    var repo by remember(state.repoName) { mutableStateOf(state.repoName) }
    var branch by remember(state.branch) { mutableStateOf(state.branch.ifBlank { "main" }) }
    var tokenOverride by remember { mutableStateOf("") }
    var showToken by remember { mutableStateOf(false) }
    var selectedWf by remember(state.workflows) { mutableStateOf(state.workflows.firstOrNull()?.fileName.orEmpty()) }
    var cloudTask by remember { mutableStateOf("assembleDebug") }
    var localCmd by remember { mutableStateOf("./gradlew assembleDebug") }
    var runnerMode by remember { mutableStateOf(dev.ide.ui.backend.GradleRunnerMode.Termux) }
    var projectDirOverride by remember { mutableStateOf("") }
    var prootDistro by remember { mutableStateOf("ubuntu") }
    var sdkDirOverride by remember { mutableStateOf("") }
    var aapt2Override by remember { mutableStateOf("") }
    var useNoDaemon by remember { mutableStateOf(true) }
    var runInBackground by remember { mutableStateOf(true) }
    var copyToTermux by remember { mutableStateOf(true) }
    var includeSdcard by remember { mutableStateOf(true) }
    var ubuntuCmd by remember { mutableStateOf("./gradlew assembleDebug") }
    var selectedSdkApi by remember(state.embeddedLinux.selectedSdkApi) { mutableStateOf(state.embeddedLinux.selectedSdkApi) }
    var autoFetchedEnv by remember { mutableStateOf(false) }
    var showRawCloudLog by remember { mutableStateOf(false) }

    LaunchedEffect(bridge, backend?.project?.rootPath) {
        if (bridge.supported) bridge.refreshProjectContext()
    }
    LaunchedEffect(state.detectedSdkDir) {
        if (sdkDirOverride.isBlank() && state.detectedSdkDir.isNotBlank()) sdkDirOverride = state.detectedSdkDir
    }
    LaunchedEffect(state.detectedAapt2) {
        if (aapt2Override.isBlank() && state.detectedAapt2.isNotBlank()) aapt2Override = state.detectedAapt2
    }
    LaunchedEffect(tab, runnerMode, state.termuxInstalled, state.termuxPermissionGranted) {
        if (
            !autoFetchedEnv &&
            tab == HybridGradleTab.LocalShell &&
            (runnerMode == dev.ide.ui.backend.GradleRunnerMode.Termux || runnerMode == dev.ide.ui.backend.GradleRunnerMode.Proot) &&
            state.termuxInstalled &&
            state.termuxPermissionGranted &&
            state.detectedSdkDir.isBlank()
        ) {
            autoFetchedEnv = true
            bridge.fetchTermuxEnv()
        }
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!compact) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(CaIcons.cloudUpload, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Text(
                    "For small apps & offline mode, switch to Local Build (Offline) from the Run menu. Use Cloud Build (GitHub Actions) below for big apps & full Gradle builds.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        // Tab switcher + expand
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HybridGradleTab.entries.forEach { t ->
                val sel = t == tab
                Chip(
                    text = t.label,
                    modifier = Modifier.clickable { tab = t },
                    fill = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    textColor = if (sel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (onExpand != null) {
                IconButtonCa(CaIcons.expand, "Expand Hybrid Gradle Runner", onExpand, boxSize = 28, iconSize = 15)
            }
            Chip(
                text = if (state.hasSignedInToken) "GitHub: ${state.tokenOwnerLogin}" else "No VCS Token",
                fill = if (state.hasSignedInToken) Ide.colors.success.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                textColor = if (state.hasSignedInToken) Ide.colors.success else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        state.statusMessage?.let { msg ->
            Text(msg, style = MaterialTheme.typography.labelSmall, color = Ide.colors.success, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        state.errorMessage?.let { err ->
            Text(err, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }

        if (!bridge.supported) {
            Box(Modifier.fillMaxWidth().padding(vertical = 18.dp), contentAlignment = Alignment.Center) {
                Text(
                    "Hybrid Gradle Runner requires an Android/JVM backend host.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
            return@Column
        }

        when (tab) {
            HybridGradleTab.InbuiltUbuntu -> {
                val linux = state.embeddedLinux
                LaunchedEffect(Unit) {
                    if (bridge.supported) bridge.refreshEmbeddedLinux()
                }
                Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    // Status badges + actions card
                    Column(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(Ca.radius.sm))
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Chip(
                                text = if (linux.prootReady) "PRoot: Ready" else "PRoot: Missing",
                                fill = (if (linux.prootReady) Ide.colors.success else MaterialTheme.colorScheme.error).copy(alpha = 0.16f),
                                textColor = if (linux.prootReady) Ide.colors.success else MaterialTheme.colorScheme.error,
                            )
                            Chip(
                                text = if (linux.rootfsInstalled) "Ubuntu 24.04: Ready" else "Ubuntu: Not Installed",
                                fill = (if (linux.rootfsInstalled) Ide.colors.success else Ide.colors.warning).copy(alpha = 0.16f),
                                textColor = if (linux.rootfsInstalled) Ide.colors.success else Ide.colors.warning,
                            )
                            Chip(
                                text = if (linux.hasJava) "JDK: Ready" else "JDK: Missing",
                                fill = (if (linux.hasJava) Ide.colors.success else MaterialTheme.colorScheme.surfaceContainerHigh).copy(alpha = if (linux.hasJava) 0.16f else 1f),
                                textColor = if (linux.hasJava) Ide.colors.success else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Chip(
                                text = if (linux.hasGradle) "Gradle: Ready" else "Gradle: Missing",
                                fill = (if (linux.hasGradle) Ide.colors.success else MaterialTheme.colorScheme.surfaceContainerHigh).copy(alpha = if (linux.hasGradle) 0.16f else 1f),
                                textColor = if (linux.hasGradle) Ide.colors.success else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Chip(
                                text = if (linux.hasAndroidSdk) {
                                    "SDK: ${linux.installedPlatforms.firstOrNull() ?: "Ready"}"
                                } else "SDK: Missing",
                                fill = (if (linux.hasAndroidSdk) Ide.colors.success else MaterialTheme.colorScheme.surfaceContainerHigh).copy(alpha = if (linux.hasAndroidSdk) 0.16f else 1f),
                                textColor = if (linux.hasAndroidSdk) Ide.colors.success else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (linux.hasBundledAapt2) {
                                Chip(
                                    text = "aapt2: ARM64 Auto",
                                    fill = Ide.colors.success.copy(alpha = 0.16f),
                                    textColor = Ide.colors.success,
                                )
                            }
                            if (linux.hasNdk) {
                                Chip(
                                    text = "NDK: Ready",
                                    fill = Ide.colors.success.copy(alpha = 0.16f),
                                    textColor = Ide.colors.success,
                                )
                            }
                            IconButtonCa(
                                CaIcons.refresh,
                                "Refresh inbuilt Ubuntu status",
                                { scope.launch { bridge.refreshEmbeddedLinux() } },
                                boxSize = 26,
                                iconSize = 14,
                            )
                        }

                        if (linux.prootSummary.isNotBlank() || linux.rootfsSummary.isNotBlank()) {
                            Text(
                                "${linux.prootSummary} • ${linux.rootfsSummary}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (linux.toolchainReady) Ide.colors.success else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (linux.projectSummary.isNotBlank()) {
                            Text(
                                linux.projectSummary,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (linux.projectReady) Ide.colors.success else MaterialTheme.colorScheme.outline,
                            )
                        }
                        if (linux.rootfsInstalled && linux.rootfsSizeBytes > 0L) {
                            val rootMb = ((linux.rootfsSizeBytes * 10L) / (1024L * 1024L)) / 10.0
                            val sdkMb = ((linux.sdkSizeBytes * 10L) / (1024L * 1024L)) / 10.0
                            val cacheMb = ((linux.gradleCacheBytes * 10L) / (1024L * 1024L)) / 10.0
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "Storage: Rootfs ${rootMb} MB • SDK ${sdkMb} MB • Cache ${cacheMb} MB",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Chip(
                                    text = "Clean Cache",
                                    modifier = Modifier.clickable(enabled = !linux.running) {
                                        scope.launch { bridge.cleanEmbeddedGradleCache() }
                                    },
                                )
                                Chip(
                                    text = "Fix DNS",
                                    modifier = Modifier.clickable(enabled = !linux.running) {
                                        scope.launch { bridge.repairEmbeddedDns() }
                                    },
                                )
                                Chip(
                                    text = "Fix SSL",
                                    modifier = Modifier.clickable(enabled = !linux.running) {
                                        scope.launch { bridge.repairEmbeddedCaCerts() }
                                    },
                                )
                                Chip(
                                    text = "Fix dpkg",
                                    modifier = Modifier.clickable(enabled = !linux.running) {
                                        scope.launch { bridge.repairEmbeddedDpkg() }
                                    },
                                )
                            }
                        }
                        linux.statusMessage?.let { msg ->
                            Text(msg, style = MaterialTheme.typography.labelSmall, color = Ide.colors.success, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        linux.errorMessage?.let { err ->
                            Text(err, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }

                        if (linux.installing) {
                            val pct = linux.downloadProgress
                            val dlMb = ((linux.downloadedBytes * 10L) / (1024L * 1024L)) / 10.0
                            val totLabel = if (linux.totalBytes > 0L) {
                                val totMb = ((linux.totalBytes * 10L) / (1024L * 1024L)) / 10.0
                                " (${dlMb} / ${totMb} MB)"
                            } else if (linux.downloadedBytes > 0L) " (${dlMb} MB)" else ""
                            Text(
                                "${linux.installPhase}$totLabel",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Box(
                                Modifier.fillMaxWidth().height(6.dp)
                                    .clip(RoundedCornerShape(Ca.radius.pill))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                            ) {
                                Box(
                                    Modifier.fillMaxWidth(pct ?: 0.35f).height(6.dp)
                                        .clip(RoundedCornerShape(Ca.radius.pill))
                                        .background(MaterialTheme.colorScheme.primary),
                                )
                            }
                        }

                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (linux.installing) {
                                HybridActionPill("Cancel Setup", CaIcons.stop, accent = true) {
                                    bridge.cancelEmbeddedInstall()
                                }
                            } else if (!linux.rootfsInstalled) {
                                val resumeLabel = if (linux.partialDownloadBytes > 0L) {
                                    val savedMb = ((linux.partialDownloadBytes * 10L) / (1024L * 1024L)) / 10.0
                                    "Resume Ubuntu Setup (${savedMb} MB saved)"
                                } else "Download & Setup Ubuntu 24.04"
                                HybridActionPill(resumeLabel, CaIcons.cloudUpload, accent = true, busy = !linux.prootReady) {
                                    scope.launch { bridge.installEmbeddedUbuntu(aapt2Override = aapt2Override) }
                                }
                            } else {
                                if (!linux.toolchainReady) {
                                    HybridActionPill("Install JDK 21 + Gradle", CaIcons.play, accent = true, busy = linux.running) {
                                        scope.launch { bridge.installEmbeddedToolchain(includeNdk = false) }
                                    }
                                }
                                if (linux.toolchainReady && !linux.hasAndroidSdk) {
                                    HybridActionPill("Install Android SDK $selectedSdkApi", CaIcons.play, accent = true, busy = linux.running) {
                                        scope.launch {
                                            bridge.installEmbeddedAndroidSdk(
                                                platformPackage = "platforms;android-$selectedSdkApi",
                                                buildToolsPackage = "build-tools;$selectedSdkApi.0.0",
                                            )
                                        }
                                    }
                                } else {
                                    Chip(
                                        text = if (linux.hasAndroidSdk) "+ SDK API $selectedSdkApi" else "+ Android SDK $selectedSdkApi",
                                        modifier = Modifier.clickable(enabled = !linux.running) {
                                            scope.launch {
                                                bridge.installEmbeddedAndroidSdk(
                                                    platformPackage = "platforms;android-$selectedSdkApi",
                                                    buildToolsPackage = "build-tools;$selectedSdkApi.0.0",
                                                )
                                            }
                                        },
                                        fill = MaterialTheme.colorScheme.secondaryContainer,
                                        textColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                                if (!linux.hasNdk) {
                                    Chip(
                                        text = "+ Install NDK (C/C++)",
                                        modifier = Modifier.clickable(enabled = !linux.running) {
                                            scope.launch { bridge.installEmbeddedToolchain(includeNdk = true) }
                                        },
                                        fill = MaterialTheme.colorScheme.tertiaryContainer,
                                        textColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                    )
                                }
                                Chip(
                                    text = "Uninstall Ubuntu",
                                    modifier = Modifier.clickable(enabled = !linux.running) {
                                        scope.launch { bridge.uninstallEmbeddedUbuntu() }
                                    },
                                    fill = MaterialTheme.colorScheme.errorContainer,
                                    textColor = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.weight(1f)) {
                                CompactField("ANDROID_HOME Host Dir (→ /opt/android-sdk)", sdkDirOverride, { sdkDirOverride = it })
                            }
                            Box(Modifier.weight(1f)) {
                                CompactField(
                                    if (linux.hasBundledAapt2) "AAPT2 Override (auto: bundled ARM64)" else "AAPT2 Override (optional)",
                                    aapt2Override,
                                    { aapt2Override = it },
                                )
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("--no-daemon", style = MaterialTheme.typography.labelSmall)
                                Switch(checked = useNoDaemon, onCheckedChange = { useNoDaemon = it })
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Bind /sdcard", style = MaterialTheme.typography.labelSmall)
                                Switch(checked = includeSdcard, onCheckedChange = { includeSdcard = it })
                            }
                            Text("SDK:", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                            listOf(34, 35, 36).forEach { api ->
                                val sel = selectedSdkApi == api
                                Chip(
                                    text = "API $api",
                                    modifier = Modifier.clickable { selectedSdkApi = api },
                                    fill = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                    textColor = if (sel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text("Heap:", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                            listOf(768, 1024, 1280, 1536, 2048).forEach { mb ->
                                val sel = linux.jvmHeapMb == mb
                                Chip(
                                    text = "${mb}m",
                                    modifier = Modifier.clickable(enabled = !linux.running) {
                                        scope.launch { bridge.setEmbeddedJvmHeap(mb) }
                                    },
                                    fill = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                    textColor = if (sel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    if (linux.buildHints.isNotEmpty()) {
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(Ca.radius.sm))
                                .background(Ide.colors.warning.copy(alpha = 0.12f))
                                .border(1.dp, Ide.colors.warning.copy(alpha = 0.4f), RoundedCornerShape(Ca.radius.sm))
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            linux.buildHints.take(3).forEach { hint ->
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text("Hint: ${hint.title}", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = Ide.colors.warning)
                                        Text(hint.detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    when (hint.action) {
                                        "INSTALL_SDK_API" -> Chip(
                                            text = "Install API ${hint.apiLevel}",
                                            modifier = Modifier.clickable(enabled = !linux.running) {
                                                selectedSdkApi = hint.apiLevel
                                                scope.launch {
                                                    bridge.installEmbeddedAndroidSdk(
                                                        platformPackage = "platforms;android-${hint.apiLevel}",
                                                        buildToolsPackage = "build-tools;${hint.apiLevel}.0.0",
                                                    )
                                                }
                                            },
                                            fill = MaterialTheme.colorScheme.primaryContainer,
                                            textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                        "INSTALL_JDK_GRADLE" -> Chip(
                                            text = "Install JDK+Gradle",
                                            modifier = Modifier.clickable(enabled = !linux.running) {
                                                scope.launch { bridge.installEmbeddedToolchain(includeNdk = false) }
                                            },
                                            fill = MaterialTheme.colorScheme.primaryContainer,
                                            textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                        "LOWER_HEAP" -> Chip(
                                            text = "Set 1024m",
                                            modifier = Modifier.clickable(enabled = !linux.running) {
                                                scope.launch { bridge.setEmbeddedJvmHeap(1024) }
                                            },
                                            fill = MaterialTheme.colorScheme.primaryContainer,
                                            textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                        "FIX_DNS" -> Chip(
                                            text = "Fix DNS",
                                            modifier = Modifier.clickable(enabled = !linux.running) {
                                                scope.launch { bridge.repairEmbeddedDns() }
                                            },
                                            fill = MaterialTheme.colorScheme.primaryContainer,
                                            textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                        "FIX_CA_CERTS" -> Chip(
                                            text = "Fix SSL Certs",
                                            modifier = Modifier.clickable(enabled = !linux.running) {
                                                scope.launch { bridge.repairEmbeddedCaCerts() }
                                            },
                                            fill = MaterialTheme.colorScheme.primaryContainer,
                                            textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                        "REPAIR_DPKG" -> Chip(
                                            text = "Fix dpkg",
                                            modifier = Modifier.clickable(enabled = !linux.running) {
                                                scope.launch { bridge.repairEmbeddedDpkg() }
                                            },
                                            fill = MaterialTheme.colorScheme.primaryContainer,
                                            textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        listOf(
                            "./gradlew assembleDebug",
                            "./gradlew assembleRelease",
                            "./gradlew bundleDebug",
                            "./gradlew --version",
                            "java -version",
                            "gradle --version",
                            "apt-get update",
                        ).forEach { preset ->
                            Chip(text = preset.removePrefix("./gradlew "), modifier = Modifier.clickable { ubuntuCmd = preset })
                        }
                    }

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.weight(1f)) {
                            CompactField("Command inside /workspace (direct bind, no copy)", ubuntuCmd, { ubuntuCmd = it })
                        }
                        if (linux.running) {
                            HybridActionPill("Stop", CaIcons.stop, accent = true) { bridge.stopEmbeddedUbuntu() }
                        } else {
                            HybridActionPill("Run", CaIcons.play, accent = true, busy = linux.installing) {
                                scope.launch {
                                    bridge.runEmbeddedUbuntu(
                                        command = ubuntuCmd,
                                        sdkDir = sdkDirOverride,
                                        aapt2Override = aapt2Override,
                                        useNoDaemon = useNoDaemon,
                                        includeSdcard = includeSdcard,
                                    )
                                }
                            }
                        }
                        IconButtonCa(CaIcons.copy, "Copy Ubuntu output", {
                            clipboard.setText(AnnotatedString(linux.output.joinToString("\n")))
                        }, boxSize = 28, iconSize = 15)
                        IconButtonCa(CaIcons.trash, "Clear Ubuntu output", { bridge.clearEmbeddedOutput() }, boxSize = 28, iconSize = 15)
                    }

                    if (linux.builtArtifacts.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Built:", style = MaterialTheme.typography.labelSmall, color = Ide.colors.success)
                            linux.builtArtifacts.forEach { path ->
                                val name = path.substringAfterLast('/')
                                val canInstall = fileActions.canInstallApk && FileActions.isBuiltApk(path)
                                Chip(
                                    text = if (canInstall) "Install $name" else name,
                                    modifier = Modifier.clickable {
                                        if (canInstall) fileActions.installApk(path)
                                        else clipboard.setText(AnnotatedString(path))
                                    },
                                    fill = Ide.colors.success.copy(alpha = 0.16f),
                                    textColor = Ide.colors.success,
                                )
                                if (onOpenApkAnalyzer != null) {
                                    Chip(
                                        text = "Analyze",
                                        modifier = Modifier.clickable { onOpenApkAnalyzer(path) },
                                        fill = MaterialTheme.colorScheme.secondaryContainer,
                                        textColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                                if (fileActions.canExport) {
                                    Chip(
                                        text = "Save As",
                                        modifier = Modifier.clickable { fileActions.exportFile(path) },
                                    )
                                }
                            }
                        }
                    }

                    val ubuntuListState = rememberLazyListState()
                    LaunchedEffect(linux.output.size) {
                        if (linux.output.isNotEmpty()) ubuntuListState.scrollToItem(linux.output.lastIndex)
                    }
                    LtrContent {
                        SelectionContainer {
                            LazyColumn(
                                state = ubuntuListState,
                                modifier = Modifier.weight(1f)
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(Ca.radius.md))
                                    .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                                    .padding(8.dp),
                            ) {
                                items(linux.output) { line ->
                                    Text(
                                        line,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            HybridGradleTab.Cloud -> {
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CompactField("Owner", owner, { owner = it }, Modifier.weight(1f))
                        CompactField("Repo", repo, { repo = it }, Modifier.weight(1f))
                        CompactField("Branch", branch, { branch = it }, Modifier.weight(0.8f))
                    }
                    if (!state.hasSignedInToken || showToken || !compact) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.weight(1f)) {
                                CompactField(
                                    label = "GitHub Token Override (optional if signed in via Git)",
                                    value = tokenOverride,
                                    onChange = { tokenOverride = it },
                                    masked = !showToken,
                                )
                            }
                            IconButtonCa(CaIcons.eye, "Toggle token visibility", { showToken = !showToken }, boxSize = 30, iconSize = 16)
                        }
                    }

                    // Row 1: Quick actions (horizontal scroll prevents clipping on narrow phones)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        HybridActionPill("Auto Cloud Build (Private)", CaIcons.cloudUpload, accent = true, busy = state.busy) {
                            scope.launch {
                                bridge.autoCloudBuild(
                                    repoName = repo,
                                    gradleTask = cloudTask,
                                    privateRepo = true,
                                    tokenOverride = tokenOverride,
                                )
                            }
                        }
                        HybridActionPill("Fetch Runs", CaIcons.refresh, busy = state.busy) {
                            scope.launch { bridge.loadCloudState(owner, repo, tokenOverride) }
                        }
                        HybridActionPill("+ Starter CI YAML", CaIcons.plus, busy = state.busy) {
                            scope.launch { bridge.createStarterWorkflow() }
                        }
                    }

                    // Row 2: Task presets + Task input + manual Run Cloud Build (clean 2-row layout, no clipping)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Task:", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                        listOf("assembleDebug", "assembleRelease", "bundleRelease").forEach { preset ->
                            val sel = cloudTask.trim() == preset
                            Chip(
                                text = preset,
                                modifier = Modifier.clickable { cloudTask = preset },
                                fill = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                textColor = if (sel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        CompactField("Gradle Task", cloudTask, { cloudTask = it }, Modifier.weight(1f))
                        HybridActionPill("Run Cloud Build", CaIcons.play, accent = false, busy = state.busy) {
                            val wfTarget = selectedWf.ifBlank { state.workflows.firstOrNull()?.fileName ?: "androm-cloud-build.yml" }
                            scope.launch {
                                bridge.dispatchCloudBuild(owner, repo, wfTarget, branch, cloudTask, tokenOverride)
                            }
                        }
                    }

                    if (state.autoBuildPhase.isNotBlank()) {
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(Ca.radius.sm))
                                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f))
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(CaIcons.cloudUpload, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                            Text(state.autoBuildPhase, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface)
                        }
                    }

                    // Live Watcher status card
                    val watcher = state.watcher
                    if (watcher.runId > 0L) {
                        val wAccent = when {
                            watcher.active -> Ide.colors.warning
                            watcher.conclusion == "success" -> Ide.colors.success
                            watcher.conclusion == "failure" || watcher.conclusion == "timed_out" -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.primary
                        }
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(Ca.radius.sm))
                                .background(wAccent.copy(alpha = 0.14f))
                                .border(1.dp, wAccent.copy(alpha = 0.4f), RoundedCornerShape(Ca.radius.sm))
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    when {
                                        watcher.active -> "Watching #${watcher.runId} · ${watcher.status.ifBlank { "running" }}"
                                        watcher.conclusion == "success" -> "Run #${watcher.runId} succeeded"
                                        watcher.conclusion.isNotBlank() -> "Run #${watcher.runId} ${watcher.conclusion}"
                                        else -> "Run #${watcher.runId}"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = wAccent,
                                )
                                val sub = buildString {
                                    if (watcher.activeStep.isNotBlank()) append(watcher.activeStep)
                                    if (watcher.rateLimited) {
                                        if (isNotEmpty()) append(" · ")
                                        append("rate-limit backoff 15s")
                                    }
                                    if (watcher.errorCount > 0) {
                                        if (isNotEmpty()) append(" · ")
                                        append("${watcher.errorCount} error(s)")
                                    }
                                }
                                if (sub.isNotBlank()) {
                                    Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (watcher.active) {
                                Chip(
                                    text = "Stop Watch",
                                    modifier = Modifier.clickable { bridge.stopWatchingCloudRun() },
                                    fill = MaterialTheme.colorScheme.errorContainer,
                                    textColor = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            } else if (watcher.conclusion == "failure" || watcher.conclusion == "timed_out") {
                                Chip(
                                    text = "Fetch Errors",
                                    modifier = Modifier.clickable(enabled = !state.busy) {
                                        scope.launch { bridge.fetchCloudRunLogs(watcher.owner, watcher.repo, watcher.runId, tokenOverride) }
                                    },
                                    fill = MaterialTheme.colorScheme.errorContainer,
                                    textColor = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                    }

                    // Active Artifact Download progress bar
                    if (state.downloadingArtifactId > 0L) {
                        val dlMb = ((state.downloadBytesDone * 10L) / (1024L * 1024L)) / 10.0
                        val totLabel = if (state.downloadBytesTotal > 0L) {
                            val totMb = ((state.downloadBytesTotal * 10L) / (1024L * 1024L)) / 10.0
                            " ($dlMb / $totMb MB)"
                        } else if (state.downloadBytesDone > 0L) " ($dlMb MB)" else ""
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(Ca.radius.sm))
                                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    "${state.downloadPhase}$totLabel",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Chip(
                                    text = "Cancel",
                                    modifier = Modifier.clickable { bridge.cancelCloudDownload() },
                                    fill = MaterialTheme.colorScheme.errorContainer,
                                    textColor = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                            Box(
                                Modifier.fillMaxWidth().height(6.dp)
                                    .clip(RoundedCornerShape(Ca.radius.pill))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                            ) {
                                Box(
                                    Modifier.fillMaxWidth(state.downloadProgress ?: 0.35f).height(6.dp)
                                        .clip(RoundedCornerShape(Ca.radius.pill))
                                        .background(MaterialTheme.colorScheme.primary),
                                )
                            }
                        }
                    }

                    // Extracted / Downloaded APKs & AABs ready to Install / Sign & Install / Analyze
                    if (state.downloadedArtifacts.isNotEmpty()) {
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(Ca.radius.md))
                                .background(Ide.colors.success.copy(alpha = 0.08f))
                                .border(1.dp, Ide.colors.success.copy(alpha = 0.35f), RoundedCornerShape(Ca.radius.md))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "Downloaded Builds (${state.downloadedArtifacts.size})",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Ide.colors.success,
                                )
                                Chip(
                                    text = "Clean Downloaded",
                                    modifier = Modifier.clickable { scope.launch { bridge.cleanDownloadedCloudApks() } },
                                    fill = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            state.downloadedArtifacts.forEach { dl ->
                                val sizeMb = ((dl.sizeBytes * 10L) / (1024L * 1024L)) / 10.0
                                val isUnsigned = dl.kind == "UNSIGNED_APK"
                                val isAab = dl.kind == "AAB"
                                val badgeLabel = when (dl.kind) {
                                    "DEBUG_APK" -> "DEBUG"
                                    "RELEASE_APK" -> "RELEASE"
                                    "UNSIGNED_APK" -> "UNSIGNED"
                                    "AAB" -> "AAB"
                                    else -> dl.kind
                                }
                                val badgeColor = when (dl.kind) {
                                    "UNSIGNED_APK" -> Ide.colors.warning
                                    "AAB" -> MaterialTheme.colorScheme.primary
                                    else -> Ide.colors.success
                                }
                                Column(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(Ca.radius.sm))
                                        .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                                        .padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Chip(text = badgeLabel, fill = badgeColor.copy(alpha = 0.16f), textColor = badgeColor)
                                        Text(
                                            "${dl.fileName} ($sizeMb MB)",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (dl.signedWith.isNotBlank()) {
                                        Text("Signed with ${dl.signedWith}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (isUnsigned) {
                                            HybridActionPill(
                                                if (state.signingBusy) "Signing…" else "Sign & Install",
                                                CaIcons.key,
                                                accent = true,
                                                busy = state.signingBusy,
                                            ) {
                                                scope.launch { bridge.signAndInstallCloudApk(dl.path) }
                                            }
                                        } else if (!isAab) {
                                            HybridActionPill("Install", CaIcons.download, accent = true) {
                                                scope.launch { bridge.installCloudApk(dl.path) }
                                            }
                                        }
                                        if (onOpenApkAnalyzer != null) {
                                            Chip(
                                                text = "Analyze",
                                                modifier = Modifier.clickable { onOpenApkAnalyzer(dl.path) },
                                                fill = MaterialTheme.colorScheme.secondaryContainer,
                                                textColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                            )
                                        }
                                        if (fileActions.canExport) {
                                            Chip(
                                                text = "Save As",
                                                modifier = Modifier.clickable { fileActions.exportFile(dl.path) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Parsed Cloud Errors with human reasons + clickable jump-to-line
                    if (state.cloudErrors.isNotEmpty() || state.cloudRawLog.isNotBlank()) {
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(Ca.radius.md))
                                .background(MaterialTheme.colorScheme.error.copy(alpha = 0.08f))
                                .border(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f), RoundedCornerShape(Ca.radius.md))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "Cloud Errors (${state.cloudErrors.size})",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                if (state.cloudRawLog.isNotBlank()) {
                                    Chip(
                                        text = if (showRawCloudLog) "Hide Raw Log" else "Raw Log",
                                        modifier = Modifier.clickable { showRawCloudLog = !showRawCloudLog },
                                    )
                                }
                            }
                            state.cloudErrors.forEach { err ->
                                val canJump = !err.filePath.isNullOrBlank() && onOpenErrorLocation != null
                                Column(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(Ca.radius.sm))
                                        .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                                        .clickable(enabled = canJump) {
                                            if (canJump) onOpenErrorLocation!!.invoke(err.filePath!!, err.line, err.column)
                                        }
                                        .padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Chip(
                                            text = err.tool,
                                            fill = MaterialTheme.colorScheme.errorContainer,
                                            textColor = MaterialTheme.colorScheme.onErrorContainer,
                                        )
                                        Chip(
                                            text = "Copy Error",
                                            modifier = Modifier.clickable {
                                                clipboard.setText(AnnotatedString("${err.displayPath ?: ""}:${err.line} ${err.rawMessage}\n${err.humanReason}"))
                                            },
                                        )
                                    }
                                    Text(
                                        err.humanReason,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        err.rawMessage,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (!err.displayPath.isNullOrBlank()) {
                                        Text(
                                            text = if (canJump) "Open ${err.displayPath}:${err.line}:${err.column}" else "${err.displayPath}:${err.line}:${err.column}",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = if (canJump) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (canJump) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            if (showRawCloudLog && state.cloudRawLog.isNotBlank()) {
                                LtrContent {
                                    SelectionContainer {
                                        Box(
                                            Modifier.fillMaxWidth()
                                                .clip(RoundedCornerShape(Ca.radius.sm))
                                                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                                                .padding(8.dp),
                                        ) {
                                            Text(
                                                state.cloudRawLog,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (state.workflows.isNotEmpty()) {
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            state.workflows.forEach { wf ->
                                val key = wf.fileName
                                val sel = selectedWf == key
                                Chip(
                                    text = wf.name,
                                    modifier = Modifier.clickable { selectedWf = key },
                                    fill = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                                    textColor = if (sel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    state.runs.forEach { run ->
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(Ca.radius.md))
                                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("#${run.id} · ${run.name} (${run.branch})", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val stLabel = run.conclusion.ifBlank { run.status }
                                val stColor = when (stLabel) {
                                    "success" -> Ide.colors.success
                                    "failure", "cancelled" -> MaterialTheme.colorScheme.error
                                    else -> Ide.colors.warning
                                }
                                Chip(text = stLabel, fill = stColor.copy(alpha = 0.16f), textColor = stColor)
                            }
                            if (run.steps.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    run.steps.take(10).forEach { st ->
                                        val c = st.conclusion.ifBlank { st.status }
                                        val prefix = when (c) {
                                            "success" -> "✓"
                                            "failure" -> "✕"
                                            else -> "•"
                                        }
                                        Text("$prefix ${st.name} [$c]", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (run.status != "completed") {
                                    Chip(
                                        text = if (state.watcher.active && state.watcher.runId == run.id) "Watching…" else "Watch",
                                        modifier = Modifier.clickable {
                                            scope.launch { bridge.watchCloudRun(owner, repo, run.id, tokenOverride) }
                                        },
                                        fill = Ide.colors.warning.copy(alpha = 0.18f),
                                        textColor = Ide.colors.warning,
                                    )
                                }
                                if (run.conclusion == "failure" || run.conclusion == "timed_out") {
                                    Chip(
                                        text = "Inspect Logs",
                                        modifier = Modifier.clickable(enabled = !state.busy) {
                                            scope.launch { bridge.fetchCloudRunLogs(owner, repo, run.id, tokenOverride) }
                                        },
                                        fill = MaterialTheme.colorScheme.errorContainer,
                                        textColor = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                }
                                if (fileActions.canOpenUrl && run.url.isNotBlank()) {
                                    Chip(
                                        text = "Open on GitHub",
                                        modifier = Modifier.clickable { fileActions.openUrl(run.url) },
                                        fill = MaterialTheme.colorScheme.secondaryContainer,
                                        textColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                                run.artifacts.forEach { art ->
                                    val sizeMb = ((art.sizeBytes * 10L) / (1024L * 1024L)) / 10.0
                                    val isDl = state.downloadingArtifactId == art.id
                                    HybridActionPill(
                                        label = if (isDl) "Downloading…" else "Download ${art.name} (${sizeMb} MB)",
                                        icon = CaIcons.download,
                                        accent = true,
                                        busy = state.downloadingArtifactId > 0L,
                                    ) {
                                        scope.launch {
                                            bridge.downloadCloudArtifact(owner, repo, art.id, art.name, run.id, tokenOverride)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            HybridGradleTab.LocalShell -> {
                Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    // Runner mode selector: Termux | Proot | Local Shell | ADB Shell
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        dev.ide.ui.backend.GradleRunnerMode.entries
                            .filter { it != dev.ide.ui.backend.GradleRunnerMode.EmbeddedUbuntu }
                            .forEach { m ->
                            val sel = runnerMode == m
                            Chip(
                                text = m.label,
                                modifier = Modifier.clickable { runnerMode = m },
                                fill = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                textColor = if (sel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButtonCa(
                            CaIcons.refresh,
                            "Refresh & auto-fetch Termux environment",
                            {
                                scope.launch {
                                    bridge.refreshLocalEnv()
                                    if (state.termuxInstalled && state.termuxPermissionGranted &&
                                        (runnerMode == dev.ide.ui.backend.GradleRunnerMode.Termux || runnerMode == dev.ide.ui.backend.GradleRunnerMode.Proot)
                                    ) {
                                        bridge.fetchTermuxEnv()
                                    }
                                }
                            },
                            boxSize = 26,
                            iconSize = 14,
                        )
                    }

                    // Environment status + setup card for Termux / Proot
                    if (runnerMode == dev.ide.ui.backend.GradleRunnerMode.Termux || runnerMode == dev.ide.ui.backend.GradleRunnerMode.Proot) {
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(Ca.radius.sm))
                                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Chip(
                                    text = if (state.termuxInstalled) "Termux: Installed" else "Termux: Not installed",
                                    fill = (if (state.termuxInstalled) Ide.colors.success else Ide.colors.warning).copy(alpha = 0.16f),
                                    textColor = if (state.termuxInstalled) Ide.colors.success else Ide.colors.warning,
                                )
                                Chip(
                                    text = if (state.termuxPermissionGranted) "RUN_COMMAND: Granted" else "RUN_COMMAND: Grant in App Info",
                                    modifier = if (!state.termuxPermissionGranted) Modifier.clickable { bridge.openAppInfoSettings() } else Modifier,
                                    fill = (if (state.termuxPermissionGranted) Ide.colors.success else Ide.colors.warning).copy(alpha = 0.16f),
                                    textColor = if (state.termuxPermissionGranted) Ide.colors.success else Ide.colors.warning,
                                )
                                if (state.termuxInstalled && state.termuxPermissionGranted) {
                                    Chip(
                                        text = if (state.busy) "Fetching Env…" else "Fetch Termux Env",
                                        modifier = Modifier.clickable(enabled = !state.busy) {
                                            scope.launch { bridge.fetchTermuxEnv() }
                                        },
                                        fill = MaterialTheme.colorScheme.primaryContainer,
                                        textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                }
                                Chip(
                                    text = "Copy Setup Script",
                                    modifier = Modifier.clickable {
                                        val script = bridge.buildTermuxSetupScript(runnerMode, prootDistro, sdkDirOverride)
                                        if (script.isNotBlank()) clipboard.setText(AnnotatedString(script))
                                    },
                                    fill = MaterialTheme.colorScheme.secondaryContainer,
                                    textColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                                Chip(
                                    text = "Copy NDK Setup",
                                    modifier = Modifier.clickable {
                                        val script = bridge.buildNdkSetupScript(runnerMode, prootDistro)
                                        if (script.isNotBlank()) clipboard.setText(AnnotatedString(script))
                                    },
                                    fill = MaterialTheme.colorScheme.tertiaryContainer,
                                    textColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                                if (state.termuxInstalled && state.termuxPermissionGranted) {
                                    Chip(
                                        text = "Run Setup in Termux",
                                        modifier = Modifier.clickable {
                                            bridge.launchTermuxSetup(runnerMode, prootDistro, sdkDirOverride)
                                        },
                                        fill = MaterialTheme.colorScheme.primaryContainer,
                                        textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                }
                                if (state.termuxInstalled) {
                                    Chip(
                                        text = "Open Termux",
                                        modifier = Modifier.clickable { bridge.openTermuxApp() },
                                    )
                                }
                            }
                            if (state.termuxWorkdirNote.isNotBlank()) {
                                Text(
                                    state.termuxWorkdirNote,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            val envLine = state.termuxEnvSummary.ifBlank { state.localEnvSummary }
                            if (envLine.isNotBlank()) {
                                Text(
                                    if (state.termuxEnvReady) "Termux ready: $envLine" else "Termux: $envLine",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (state.termuxEnvReady) Ide.colors.success else MaterialTheme.colorScheme.outline,
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.weight(1f)) {
                                    CompactField("Project Dir Override (e.g. /sdcard/Projects/App)", projectDirOverride, { projectDirOverride = it })
                                }
                                if (runnerMode == dev.ide.ui.backend.GradleRunnerMode.Proot) {
                                    Box(Modifier.width(96.dp)) {
                                        CompactField("Distro", prootDistro, { prootDistro = it })
                                    }
                                }
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(Modifier.weight(1f)) {
                                    CompactField("ANDROID_HOME (optional)", sdkDirOverride, { sdkDirOverride = it })
                                }
                                Box(Modifier.weight(1f)) {
                                    CompactField("AAPT2 Override (ARM64)", aapt2Override, { aapt2Override = it })
                                }
                            }
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Copy to Termux", style = MaterialTheme.typography.labelSmall)
                                    Switch(checked = copyToTermux, onCheckedChange = { copyToTermux = it })
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("--no-daemon", style = MaterialTheme.typography.labelSmall)
                                    Switch(checked = useNoDaemon, onCheckedChange = { useNoDaemon = it })
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Bg Log Tail", style = MaterialTheme.typography.labelSmall)
                                    Switch(checked = runInBackground, onCheckedChange = { runInBackground = it })
                                }
                            }
                        }
                    }

                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        listOf(
                            "./gradlew assembleDebug",
                            "./gradlew assembleRelease",
                            "./gradlew bundleDebug",
                            "./gradlew testDebugUnitTest",
                            "./gradlew --version",
                            "./gradlew tasks",
                            "cmake -S . -B build -G Ninja",
                            "cmake --build build",
                            "clang --version",
                            "cmake --version",
                        ).forEach { preset ->
                            Chip(text = preset.removePrefix("./gradlew "), modifier = Modifier.clickable { localCmd = preset })
                        }
                    }

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.weight(1f)) {
                            CompactField("Gradle / Shell Command", localCmd, { localCmd = it })
                        }
                        if (state.localRunning) {
                            HybridActionPill("Stop", CaIcons.stop, accent = true) { bridge.stopLocalCommand() }
                        } else {
                            HybridActionPill("Run", CaIcons.play, accent = true) {
                                scope.launch {
                                    bridge.runWithMode(
                                        mode = runnerMode,
                                        command = localCmd,
                                        projectDirOverride = projectDirOverride,
                                        distro = prootDistro,
                                        sdkDir = sdkDirOverride,
                                        aapt2Override = aapt2Override,
                                        useNoDaemon = useNoDaemon,
                                        runInBackground = runInBackground,
                                        copyToTermux = copyToTermux,
                                    )
                                }
                            }
                        }
                        IconButtonCa(CaIcons.copy, "Copy output", {
                            clipboard.setText(AnnotatedString(state.localOutput.joinToString("\n")))
                        }, boxSize = 28, iconSize = 15)
                        IconButtonCa(CaIcons.trash, "Clear output", { bridge.clearLocalOutput() }, boxSize = 28, iconSize = 15)
                    }

                    if (state.builtArtifacts.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Built:", style = MaterialTheme.typography.labelSmall, color = Ide.colors.success)
                            state.builtArtifacts.forEach { path ->
                                val name = path.substringAfterLast('/')
                                Chip(
                                    text = name,
                                    modifier = Modifier.clickable { clipboard.setText(AnnotatedString(path)) },
                                    fill = Ide.colors.success.copy(alpha = 0.16f),
                                    textColor = Ide.colors.success,
                                )
                            }
                        }
                    }

                    val listState = rememberLazyListState()
                    LaunchedEffect(state.localOutput.size) {
                        if (state.localOutput.isNotEmpty()) listState.scrollToItem(state.localOutput.lastIndex)
                    }
                    LtrContent {
                        SelectionContainer {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.weight(1f)
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(Ca.radius.md))
                                    .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                                    .padding(8.dp),
                            ) {
                                items(state.localOutput) { line ->
                                    Text(
                                        line,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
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
private fun CompactField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    masked: Boolean = false,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Box(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(Ca.radius.sm))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                .padding(horizontal = 8.dp, vertical = 6.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                visualTransformation = if (masked) PasswordVisualTransformation() else VisualTransformation.None,
                textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun HybridActionPill(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    accent: Boolean = false,
    busy: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier.clip(RoundedCornerShape(Ca.radius.pill))
            .background(if (accent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(enabled = !busy, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, null, Modifier.size(14.dp), tint = if (accent) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (accent) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * Slim live status banner shown above/below the editor (alongside [dev.ide.ui.components.CrashAlertBanner])
 * while a GitHub Actions Cloud Build is running, or right after it succeeds or fails.
 */
@Composable
fun CloudBuildWatcherBanner(
    watcher: dev.ide.ui.backend.CloudWatcherUiState,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isFailure = !watcher.active && (watcher.conclusion == "failure" || watcher.conclusion == "timed_out")
    val isSuccess = !watcher.active && watcher.conclusion == "success"
    val accent = when {
        isFailure -> MaterialTheme.colorScheme.error
        isSuccess -> Ide.colors.success
        else -> Ide.colors.warning
    }
    val badge = when {
        isFailure -> "Cloud Failed"
        isSuccess -> "Cloud Built"
        else -> "Cloud Build"
    }
    val title = when {
        isFailure -> "Run #${watcher.runId} failed" + if (watcher.errorCount > 0) " · ${watcher.errorCount} error(s)" else ""
        isSuccess -> "Run #${watcher.runId} succeeded"
        else -> "Watching #${watcher.runId}"
    }
    val actionText = when {
        isFailure -> "View Errors"
        isSuccess -> "Download"
        else -> "Open"
    }
    val icon = when {
        isFailure -> CaIcons.error
        isSuccess -> CaIcons.check
        else -> CaIcons.cloudUpload
    }
    Row(
        modifier
            .fillMaxWidth()
            .background(accent.copy(alpha = 0.14f), RoundedCornerShape(Ca.radius.md))
            .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(Ca.radius.md))
            .clickable(onClick = onOpen)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp), tint = accent)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Chip(text = badge, fill = accent.copy(alpha = 0.22f), textColor = accent)
                Text(
                    text = title,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val sub = buildString {
                if (watcher.repo.isNotBlank()) append(watcher.repo)
                if (watcher.activeStep.isNotBlank()) {
                    if (isNotEmpty()) append(" • ")
                    append(watcher.activeStep)
                }
            }
            if (sub.isNotBlank()) {
                Text(
                    text = sub,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Chip(
            text = actionText,
            modifier = Modifier.clickable(onClick = onOpen),
            fill = accent.copy(alpha = 0.22f),
            textColor = accent,
        )
        IconButtonCa(CaIcons.close, "Dismiss Cloud Build banner", onDismiss, boxSize = 24, iconSize = 14)
    }
}
