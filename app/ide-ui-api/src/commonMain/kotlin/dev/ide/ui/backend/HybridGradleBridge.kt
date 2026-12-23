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
    fun stopLocalCommand() {}
    fun clearLocalOutput() {}

    object Unsupported : HybridGradleBridge {
        override val state: StateFlow<HybridGradleUiState> = MutableStateFlow(HybridGradleUiState())
    }
}

val LocalHybridGradleBridge = staticCompositionLocalOf<HybridGradleBridge> { HybridGradleBridge.Unsupported }
