package dev.ide.ui.backend

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class CloudWorkflowUi(
    val id: Long = 0L,
    val name: String,
    val path: String,
    val fileName: String,
    val supportsDispatch: Boolean = true,
)

data class CloudStepUi(
    val name: String,
    val status: String,
    val conclusion: String,
)

data class CloudArtifactUi(
    val id: Long,
    val name: String,
    val sizeBytes: Long,
    val url: String,
)

data class CloudRunUi(
    val id: Long,
    val name: String,
    val status: String,
    val conclusion: String,
    val branch: String,
    val url: String,
    val createdAt: String,
    val steps: List<CloudStepUi> = emptyList(),
    val artifacts: List<CloudArtifactUi> = emptyList(),
)

/** Execution backend for running real `./gradlew` / shell commands. */
enum class GradleRunnerMode(val id: String, val label: String) {
    Termux("termux", "Termux"),
    Proot("proot", "Proot"),
    Local("local", "Local Shell"),
    Adb("adb", "ADB Shell"),
    EmbeddedUbuntu("embedded_ubuntu", "Inbuilt Ubuntu"),
}

/** Actionable fix hint parsed from failed inbuilt Ubuntu Gradle/PRoot output. */
data class EmbeddedBuildHintUi(
    val id: String,
    val title: String,
    val detail: String,
    val action: String,
    val apiLevel: Int = 36,
)

/** UI state for the inbuilt Ubuntu ARM64 (PRoot) environment — requires no external Termux app. */
data class EmbeddedLinuxUiState(
    val prootReady: Boolean = false,
    val prootSummary: String = "",
    val rootfsInstalled: Boolean = false,
    val rootfsSummary: String = "",
    val releaseName: String = "",
    val hasJava: Boolean = false,
    val javaHome: String = "",
    val hasGradle: Boolean = false,
    val hasNdk: Boolean = false,
    val hasAndroidSdk: Boolean = false,
    val installedPlatforms: List<String> = emptyList(),
    val hasBundledAapt2: Boolean = false,
    val builtArtifacts: List<String> = emptyList(),
    val jvmHeapMb: Int = 1280,
    val selectedSdkApi: Int = 36,
    val rootfsSizeBytes: Long = 0L,
    val gradleCacheBytes: Long = 0L,
    val sdkSizeBytes: Long = 0L,
    val projectReady: Boolean = false,
    val projectCompileSdk: Int? = null,
    val projectSummary: String = "",
    val buildHints: List<EmbeddedBuildHintUi> = emptyList(),
    val partialDownloadBytes: Long = 0L,
    val installing: Boolean = false,
    val installPhase: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val running: Boolean = false,
    val lastExitCode: Int? = null,
    val output: List<String> = emptyList(),
    val statusMessage: String? = null,
    val errorMessage: String? = null,
) {
    val toolchainReady: Boolean get() = rootfsInstalled && hasJava && hasGradle
    val downloadProgress: Float?
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
}

data class HybridGradleUiState(
    val projectRoot: String = "",
    val repoOwner: String = "",
    val repoName: String = "",
    val branch: String = "main",
    val remoteUrl: String = "",
    val hasSignedInToken: Boolean = false,
    val tokenOwnerLogin: String = "",
    val workflows: List<CloudWorkflowUi> = emptyList(),
    val runs: List<CloudRunUi> = emptyList(),
    val busy: Boolean = false,
    val localRunning: Boolean = false,
    val localExitCode: Int? = null,
    val localOutput: List<String> = emptyList(),
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val termuxInstalled: Boolean = false,
    val termuxPermissionGranted: Boolean = false,
    val termuxWorkdirNote: String = "",
    val localEnvSummary: String = "",
    val detectedJavaHome: String = "",
    val detectedSdkDir: String = "",
    val detectedAapt2: String = "",
    val termuxEnvReady: Boolean = false,
    val termuxEnvSummary: String = "",
    val builtArtifacts: List<String> = emptyList(),
    val copyingToTermux: Boolean = false,
    val embeddedLinux: EmbeddedLinuxUiState = EmbeddedLinuxUiState(),
)

/**
 * Multiplatform Hybrid Cloud (GitHub Actions) & Local/ADB Shell Gradle Runner bridge (Phase 4).
 */
interface HybridGradleBridge {
    val supported: Boolean get() = false
    val state: StateFlow<HybridGradleUiState>

    suspend fun refreshProjectContext() {}
    suspend fun createStarterWorkflow() {}
    suspend fun loadCloudState(owner: String, repo: String, tokenOverride: String = "") {}
    suspend fun dispatchCloudBuild(
        owner: String,
        repo: String,
        workflowFileOrId: String,
        branch: String,
        gradleTask: String,
        tokenOverride: String = "",
    ) {}

    suspend fun runLocalGradle(command: String, useAdb: Boolean = false, adbRemoteDir: String = "") {}
    suspend fun runWithMode(
        mode: GradleRunnerMode,
        command: String,
        projectDirOverride: String = "",
        distro: String = "ubuntu",
        sdkDir: String = "",
        aapt2Override: String = "",
        useNoDaemon: Boolean = true,
        runInBackground: Boolean = false,
        adbRemoteDir: String = "",
        copyToTermux: Boolean = true,
    ) {
        runLocalGradle(command, useAdb = mode == GradleRunnerMode.Adb, adbRemoteDir = adbRemoteDir)
    }

    suspend fun refreshLocalEnv() {}
    suspend fun fetchTermuxEnv() {}
    fun openAppInfoSettings() {}
    fun buildTermuxSetupScript(mode: GradleRunnerMode, distro: String = "ubuntu", sdkDir: String = ""): String = ""
    fun buildNdkSetupScript(mode: GradleRunnerMode, distro: String = "ubuntu"): String = ""
    fun launchTermuxSetup(mode: GradleRunnerMode, distro: String = "ubuntu", sdkDir: String = "") {}
    fun openTermuxApp() {}
    fun stopLocalCommand() {}
    fun clearLocalOutput() {}

    suspend fun refreshEmbeddedLinux() {}
    suspend fun installEmbeddedUbuntu(jvmMaxHeapMb: Int = 1280, aapt2Override: String = "") {}
    suspend fun installEmbeddedToolchain(includeNdk: Boolean = false) {}
    suspend fun installEmbeddedAndroidSdk(platformPackage: String = "platforms;android-36", buildToolsPackage: String = "build-tools;36.0.0") {}
    suspend fun openEmbeddedUbuntuShell(workDir: String? = null, onOutput: (String) -> Unit): AdbStreamSession? = null
    suspend fun setEmbeddedJvmHeap(heapMb: Int) {}
    suspend fun cleanEmbeddedGradleCache() {}
    suspend fun repairEmbeddedDns() {}
    suspend fun repairEmbeddedCaCerts() {}
    fun cancelEmbeddedInstall() {}
    suspend fun uninstallEmbeddedUbuntu() {}
    suspend fun runEmbeddedUbuntu(
        command: String,
        sdkDir: String = "",
        aapt2Override: String = "",
        useNoDaemon: Boolean = true,
        includeSdcard: Boolean = true,
    ) {}
    fun stopEmbeddedUbuntu() {}
    fun clearEmbeddedOutput() {}

    object Unsupported : HybridGradleBridge {
        override val state: StateFlow<HybridGradleUiState> = MutableStateFlow(HybridGradleUiState())
    }
}

val LocalHybridGradleBridge = staticCompositionLocalOf<HybridGradleBridge> { HybridGradleBridge.Unsupported }
