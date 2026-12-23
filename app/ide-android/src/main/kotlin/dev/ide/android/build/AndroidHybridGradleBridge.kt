package dev.ide.android.build

import dev.ide.android.adb.AndroidAdbBridge
import dev.ide.core.IdeServicesBackend
import dev.ide.core.build.HybridGradleRunner
import dev.ide.ui.backend.CloudArtifactUi
import dev.ide.ui.backend.CloudRunUi
import dev.ide.ui.backend.CloudStepUi
import dev.ide.ui.backend.CloudWorkflowUi
import dev.ide.ui.backend.HybridGradleBridge
import dev.ide.ui.backend.HybridGradleUiState
import dev.ide.ui.backend.IdeBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Paths

/**
 * Android host [HybridGradleBridge]: connects GitHub Actions cloud builds (reusing the IDE's signed-in
 * GitHub VCS account or optional PAT) and local/ADB `./gradlew` execution directly to the IDE.
 */
class AndroidHybridGradleBridge(
    private val backend: IdeBackend?,
    private val adbBridge: AndroidAdbBridge,
) : HybridGradleBridge {

    override val supported: Boolean = true

    private val _state = MutableStateFlow(HybridGradleUiState())
    override val state: StateFlow<HybridGradleUiState> = _state.asStateFlow()

    @Volatile private var activeProcess: Process? = null

    private fun projectRootPath(): String =
        runCatching { backend?.project?.rootPath }.getOrNull().orEmpty()

    private fun resolveToken(override: String): String =
        override.trim().ifEmpty { (backend as? IdeServicesBackend)?.activeGitHubAuth()?.second.orEmpty() }

    override suspend fun refreshProjectContext() = withContext(Dispatchers.IO) {
        val rootStr = projectRootPath()
        val root = rootStr.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        val repoInfo = HybridGradleRunner.detectGitHubRepo(root)
        val localWfs = HybridGradleRunner.discoverLocalWorkflows(root)
        val auth = runCatching { (backend as? IdeServicesBackend)?.activeGitHubAuth() }.getOrNull()
        _state.update { cur ->
            cur.copy(
                projectRoot = rootStr,
                repoOwner = repoInfo?.owner ?: cur.repoOwner,
                repoName = repoInfo?.repo ?: cur.repoName,
                branch = repoInfo?.branch ?: cur.branch,
                remoteUrl = repoInfo?.remoteUrl ?: cur.remoteUrl,
                hasSignedInToken = auth != null,
                tokenOwnerLogin = auth?.first.orEmpty(),
                workflows = if (localWfs.isNotEmpty()) localWfs.map { CloudWorkflowUi(it.id, it.name, it.path, it.fileName, it.supportsDispatch) } else cur.workflows,
                errorMessage = null,
            )
        }
    }

    override suspend fun createStarterWorkflow() = withContext(Dispatchers.IO) {
        val rootStr = projectRootPath()
        if (rootStr.isBlank()) {
            _state.update { it.copy(errorMessage = "Open a project first before creating a workflow file.") }
            return@withContext
        }
        runCatching {
            val file = HybridGradleRunner.createStarterWorkflow(Paths.get(rootStr))
            val localWfs = HybridGradleRunner.discoverLocalWorkflows(Paths.get(rootStr))
            _state.update { cur ->
                cur.copy(
                    workflows = localWfs.map { CloudWorkflowUi(it.id, it.name, it.path, it.fileName, it.supportsDispatch) },
                    statusMessage = "Created ${file.fileName} — commit & push it to GitHub to run Cloud Builds.",
                    errorMessage = null,
                )
            }
        }.onFailure { err ->
            _state.update { it.copy(errorMessage = err.message ?: "Failed to create starter workflow") }
        }
    }

    override suspend fun loadCloudState(owner: String, repo: String, tokenOverride: String) = withContext(Dispatchers.IO) {
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        if (cleanOwner.isEmpty() || cleanRepo.isEmpty()) {
            _state.update { it.copy(errorMessage = "Enter GitHub Owner and Repo name.") }
            return@withContext
        }
        val token = resolveToken(tokenOverride)
        _state.update { it.copy(busy = true, errorMessage = null, statusMessage = "Fetching workflows & runs for $cleanOwner/$cleanRepo…") }
        val wfRes = HybridGradleRunner.fetchRemoteWorkflows(cleanOwner, cleanRepo, token)
        val runsRes = HybridGradleRunner.fetchRuns(cleanOwner, cleanRepo, token)
        _state.update { cur ->
            val wfs = wfRes.getOrNull()?.map { CloudWorkflowUi(it.id, it.name, it.path, it.fileName, it.supportsDispatch) } ?: cur.workflows
            val runs = runsRes.getOrNull()?.map { r ->
                CloudRunUi(
                    id = r.id,
                    name = r.name,
                    status = r.status,
                    conclusion = r.conclusion,
                    branch = r.branch,
                    url = r.url,
                    createdAt = r.createdAt,
                    steps = r.steps.map { CloudStepUi(it.name, it.status, it.conclusion) },
                    artifacts = r.artifacts.map { CloudArtifactUi(it.id, it.name, it.sizeBytes, it.url) },
                )
            } ?: cur.runs
            val err = wfRes.exceptionOrNull()?.message ?: runsRes.exceptionOrNull()?.message
            cur.copy(
                repoOwner = cleanOwner,
                repoName = cleanRepo,
                workflows = wfs,
                runs = runs,
                busy = false,
                statusMessage = if (err == null) "Loaded ${runs.size} recent runs from GitHub." else null,
                errorMessage = err,
            )
        }
    }

    override suspend fun dispatchCloudBuild(
        owner: String,
        repo: String,
        workflowFileOrId: String,
        branch: String,
        gradleTask: String,
        tokenOverride: String,
    ) = withContext(Dispatchers.IO) {
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        val cleanRef = branch.trim().ifEmpty { "main" }
        val token = resolveToken(tokenOverride)
        if (cleanOwner.isEmpty() || cleanRepo.isEmpty()) {
            _state.update { it.copy(errorMessage = "Enter GitHub Owner and Repo.") }
            return@withContext
        }
        if (token.isBlank()) {
            _state.update { it.copy(errorMessage = "GitHub Token required (sign in under VCS/Git or paste a PAT with Actions/Repo access).") }
            return@withContext
        }
        _state.update { it.copy(busy = true, errorMessage = null, statusMessage = "Dispatching $workflowFileOrId on $cleanRef…") }
        val inputs = if (gradleTask.isNotBlank() && workflowFileOrId.contains("rebyb-cloud-build")) {
            mapOf("gradleTask" to gradleTask.trim())
        } else {
            emptyMap()
        }
        val res = HybridGradleRunner.dispatchWorkflow(cleanOwner, cleanRepo, workflowFileOrId.trim(), cleanRef, token, inputs)
        if (res.isFailure) {
            _state.update { it.copy(busy = false, errorMessage = res.exceptionOrNull()?.message ?: "Workflow dispatch failed") }
            return@withContext
        }
        kotlinx.coroutines.delay(1500L)
        loadCloudState(cleanOwner, cleanRepo, tokenOverride)
    }

    override suspend fun runLocalGradle(command: String, useAdb: Boolean, adbRemoteDir: String) = withContext(Dispatchers.IO) {
        val cmd = command.trim()
        if (cmd.isEmpty()) return@withContext
        _state.update { cur ->
            cur.copy(
                localRunning = true,
                localExitCode = null,
                localOutput = (cur.localOutput + "$ $cmd").takeLast(400),
                errorMessage = null,
            )
        }
        val exitResult: Result<Int> = if (useAdb) {
            val prefix = adbRemoteDir.trim().takeIf { it.isNotEmpty() }?.let { "cd $it && " } ?: ""
            adbBridge.runShellCommand("$prefix$cmd") { line ->
                _state.update { st -> st.copy(localOutput = (st.localOutput + line).takeLast(400)) }
            }
        } else {
            val rootDir = projectRootPath().takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
            if (rootDir == null) {
                Result.failure(IllegalStateException("Open a project workspace before running local shell Gradle commands."))
            } else {
                HybridGradleRunner.runLocalCommand(
                    workDir = rootDir,
                    command = cmd,
                    onProcess = { proc -> activeProcess = proc },
                ) { line ->
                    _state.update { st -> st.copy(localOutput = (st.localOutput + line).takeLast(400)) }
                }
            }
        }
        activeProcess = null
        val exit = exitResult.getOrNull()
        val err = exitResult.exceptionOrNull()?.message
        _state.update { st ->
            st.copy(
                localRunning = false,
                localExitCode = exit,
                localOutput = (st.localOutput + (if (err != null) "[error] $err" else "[exit $exit]")).takeLast(400),
                errorMessage = err,
            )
        }
    }

    override fun stopLocalCommand() {
        runCatching { activeProcess?.destroyForcibly() }
        activeProcess = null
        _state.update { it.copy(localRunning = false) }
    }

    override fun clearLocalOutput() {
        _state.update { it.copy(localOutput = emptyList(), localExitCode = null) }
    }
}
