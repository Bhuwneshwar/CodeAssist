package dev.ide.android.build

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.ide.android.AndroidIde
import dev.ide.android.adb.AndroidAdbBridge
import dev.ide.android.shizuku.ShizukuBridge
import dev.ide.android.support.AndroidFacet
import dev.ide.android.support.tools.ApksigSigner
import dev.ide.android.support.tools.DebugKeystore
import dev.ide.android.support.tools.KeystoreCreateSpec
import dev.ide.android.support.tools.KeystoreCrypto
import dev.ide.android.support.tools.SigningConfig
import dev.ide.core.IdeServicesBackend
import dev.ide.core.build.CloudBuildLogParser
import dev.ide.core.build.HybridGradleRunner
import dev.ide.core.build.TermuxGradleBridge
import dev.ide.ui.backend.CloudArtifactUi
import dev.ide.ui.backend.CloudBuildErrorUi
import dev.ide.ui.backend.CloudDownloadedArtifactUi
import dev.ide.ui.backend.CloudRunUi
import dev.ide.ui.backend.CloudStepUi
import dev.ide.ui.backend.CloudWatcherUiState
import dev.ide.ui.backend.CloudWorkflowUi
import dev.ide.ui.backend.GradleRunnerMode
import dev.ide.ui.backend.HybridGradleBridge
import dev.ide.ui.backend.HybridGradleUiState
import dev.ide.ui.backend.IdeBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android host [HybridGradleBridge]: connects GitHub Actions cloud builds (reusing the IDE's signed-in
 * GitHub VCS account or optional PAT) plus real on-device `./gradlew` via Termux (`RUN_COMMAND`),
 * `proot-distro`, Local Shell, or Wireless ADB Shell.
 */
class AndroidHybridGradleBridge(
    private val backend: IdeBackend?,
    private val adbBridge: AndroidAdbBridge,
    private val context: Context? = null,
) : HybridGradleBridge {

    override val supported: Boolean = true

    private val _state = MutableStateFlow(HybridGradleUiState())
    override val state: StateFlow<HybridGradleUiState> = _state.asStateFlow()

    @Volatile private var activeProcess: Process? = null
    @Volatile private var cancelTail: Boolean = false
    @Volatile private var watchJob: Job? = null
    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cancelDownloadFlag = AtomicBoolean(false)

    private val embeddedLinux = AndroidEmbeddedLinuxManager(context) { transform ->
        _state.update { cur -> cur.copy(embeddedLinux = transform(cur.embeddedLinux)) }
    }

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
        val cachedArtifacts = scanDownloadedCloudArtifacts()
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
                downloadedArtifacts = cachedArtifacts,
                errorMessage = null,
            )
        }
        refreshLocalEnv()
        embeddedLinux.refresh(projectRootPath())
    }

    override suspend fun refreshLocalEnv() = withContext(Dispatchers.IO) {
        val ctx = context
        val installed = ctx != null && runCatching {
            ctx.packageManager.getPackageInfo(TermuxGradleBridge.TERMUX_PACKAGE, 0)
        }.isSuccess
        val permGranted = installed && ctx != null &&
            ctx.checkSelfPermission(TermuxGradleBridge.TERMUX_RUN_COMMAND_PERMISSION) == PackageManager.PERMISSION_GRANTED
        val hostEnv = TermuxGradleBridge.detectEnvironmentHints()
        val envFile = File(TermuxGradleBridge.TERMUX_MCP_ENV_FILE)
        val report = runCatching {
            if (envFile.isFile) TermuxGradleBridge.parseEnvReportJson(envFile.readText(Charsets.UTF_8)) else null
        }.getOrNull()
        val artifacts = runCatching {
            val af = File(TermuxGradleBridge.TERMUX_MCP_ARTIFACTS_FILE)
            if (af.isFile) af.readLines(Charsets.UTF_8).map { it.trim() }.filter { it.isNotEmpty() } else emptyList()
        }.getOrDefault(emptyList())
        val rootStr = projectRootPath()
        val workdirNote = when {
            rootStr.isBlank() -> "Open a project first, or enter a Termux/shared-storage project directory."
            TermuxGradleBridge.isSharedStoragePath(rootStr) -> "Shared storage project — will sync cleanly to Termux \$HOME/androm-builds/ for fast ./gradlew."
            else -> "App-private project — 'Copy to Termux' auto-stages it to /sdcard/termux-mcp/workspace/ and builds inside Termux \$HOME."
        }
        val summary = when {
            report != null -> report.summary()
            permGranted -> "Tap 'Fetch Termux Env' to auto-detect Java, Gradle, SDK & ARM64 aapt2 from Termux."
            else -> "Grant RUN_COMMAND above so Androm Studio can auto-fetch Termux Java/Gradle/SDK."
        }
        _state.update { cur ->
            cur.copy(
                termuxInstalled = installed,
                termuxPermissionGranted = permGranted,
                termuxWorkdirNote = workdirNote,
                localEnvSummary = hostEnv.summary(),
                detectedJavaHome = report?.javaHome.orEmpty(),
                detectedSdkDir = report?.androidHome.orEmpty(),
                detectedAapt2 = report?.aapt2Path.orEmpty(),
                termuxEnvReady = report?.readyBuild == true,
                termuxEnvSummary = summary,
                builtArtifacts = if (artifacts.isNotEmpty()) artifacts else cur.builtArtifacts,
            )
        }
    }

    override suspend fun fetchTermuxEnv() = withContext(Dispatchers.IO) {
        val ctx = context
        if (ctx == null) {
            _state.update { it.copy(errorMessage = "Android context unavailable for Termux bridge.") }
            return@withContext
        }
        refreshLocalEnv()
        val snap = _state.value
        if (!snap.termuxInstalled) {
            _state.update { it.copy(errorMessage = "Termux (com.termux) is not installed.") }
            return@withContext
        }
        if (!snap.termuxPermissionGranted) {
            _state.update {
                it.copy(errorMessage = "Tap 'RUN_COMMAND: Grant in App Info' first so Androm Studio can fetch Termux env.")
            }
            return@withContext
        }
        val envFile = File(TermuxGradleBridge.TERMUX_MCP_ENV_FILE)
        val beforeStamp = runCatching { if (envFile.isFile) envFile.lastModified() else 0L }.getOrDefault(0L)
        _state.update { it.copy(busy = true, errorMessage = null, statusMessage = "Fetching Java / Gradle / SDK / aapt2 from Termux…") }
        val script = TermuxGradleBridge.buildEnvProbeScript(TermuxGradleBridge.TERMUX_MCP_ENV_FILE)
        val launched = dispatchTermuxIntent(ctx, script, workDir = null, background = true)
        if (launched.isFailure) {
            _state.update {
                it.copy(
                    busy = false,
                    errorMessage = "${launched.exceptionOrNull()?.message ?: "Failed to probe Termux"} — ensure allow-external-apps = true in ~/.termux/termux.properties.",
                )
            }
            return@withContext
        }
        val deadline = System.currentTimeMillis() + 15_000L
        var updated = false
        while (System.currentTimeMillis() < deadline) {
            val stamp = runCatching { if (envFile.isFile) envFile.lastModified() else 0L }.getOrDefault(0L)
            if (stamp > beforeStamp && runCatching { envFile.length() }.getOrDefault(0L) > 10L) {
                updated = true
                break
            }
            delay(400L)
        }
        refreshLocalEnv()
        _state.update { cur ->
            cur.copy(
                busy = false,
                statusMessage = if (updated) "Fetched Termux env: ${cur.termuxEnvSummary}"
                else if (cur.detectedSdkDir.isNotBlank()) "Loaded cached Termux env: ${cur.termuxEnvSummary}"
                else null,
                errorMessage = if (!updated && cur.detectedSdkDir.isBlank()) {
                    "Timed out waiting for Termux probe (${TermuxGradleBridge.TERMUX_MCP_ENV_FILE}). Check allow-external-apps = true & storage permission in Termux."
                } else null,
            )
        }
    }

    override fun openAppInfoSettings() {
        val ctx = context ?: return
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", ctx.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { ctx.startActivity(intent) }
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
        val inputs = if (gradleTask.isNotBlank() &&
            (workflowFileOrId.contains("androm-cloud-build") || workflowFileOrId.contains("rebyb-cloud-build"))
        ) {
            mapOf("gradleTask" to gradleTask.trim())
        } else {
            emptyMap()
        }
        val res = HybridGradleRunner.dispatchWorkflow(cleanOwner, cleanRepo, workflowFileOrId.trim(), cleanRef, token, inputs)
        if (res.isFailure) {
            _state.update { it.copy(busy = false, errorMessage = res.exceptionOrNull()?.message ?: "Workflow dispatch failed") }
            return@withContext
        }
        delay(2000L)
        loadCloudState(cleanOwner, cleanRepo, tokenOverride)
        val newestRun = _state.value.runs.firstOrNull { it.branch == cleanRef || it.branch.isBlank() }
            ?: _state.value.runs.firstOrNull()
        if (newestRun != null && newestRun.status != "completed") {
            watchCloudRun(cleanOwner, cleanRepo, newestRun.id, tokenOverride)
        }
    }

    override suspend fun autoCloudBuild(
        repoName: String,
        gradleTask: String,
        privateRepo: Boolean,
        tokenOverride: String,
    ) = withContext(Dispatchers.IO) {
        val rootStr = projectRootPath()
        if (rootStr.isBlank()) {
            _state.update { it.copy(errorMessage = "Open a project first before starting Auto Cloud Build.") }
            return@withContext
        }
        val token = resolveToken(tokenOverride)
        if (token.isBlank()) {
            _state.update {
                it.copy(errorMessage = "Sign in with GitHub under VCS/Git or paste a PAT (with repo + workflow scopes) first.")
            }
            return@withContext
        }
        val vcs = backend?.vcs
        if (vcs == null || !vcs.supported()) {
            _state.update { it.copy(errorMessage = "Git/VCS backend is unavailable in this session.") }
            return@withContext
        }
        val root = Paths.get(rootStr)
        val cleanTask = gradleTask.trim().ifEmpty { "assembleDebug" }
        val fallbackRepoName = root.fileName?.toString().orEmpty()
        val cleanRepoName = repoName.trim().ifEmpty { fallbackRepoName }
            .replace(Regex("[^A-Za-z0-9._-]"), "-")
            .trim('-')
            .ifEmpty { "androm-app" }

        _state.update {
            it.copy(
                busy = true,
                errorMessage = null,
                cloudErrors = emptyList(),
                cloudRawLog = "",
                autoBuildPhase = "Preparing .gitignore & starter workflow…",
                statusMessage = null,
            )
        }
        try {
            HybridGradleRunner.ensureGitIgnore(root)
            HybridGradleRunner.createStarterWorkflow(root)
            val localWfs = HybridGradleRunner.discoverLocalWorkflows(root)
            _state.update { cur ->
                cur.copy(workflows = localWfs.map { CloudWorkflowUi(it.id, it.name, it.path, it.fileName, it.supportsDispatch) })
            }

            if (!Files.isDirectory(root.resolve(".git"))) {
                _state.update { it.copy(autoBuildPhase = "Initializing Git repository…") }
                val initRes = vcs.initRepository()
                if (!initRes.ok) {
                    _state.update { it.copy(busy = false, autoBuildPhase = "", errorMessage = initRes.message.ifBlank { "Git init failed." }) }
                    return@withContext
                }
            }

            _state.update { it.copy(autoBuildPhase = "Staging & committing project files…") }
            val stageRes = vcs.stage(listOf("."))
            if (!stageRes.ok) {
                _state.update { it.copy(busy = false, autoBuildPhase = "", errorMessage = stageRes.message.ifBlank { "Git stage failed." }) }
                return@withContext
            }
            val commitRes = vcs.commit("Configure Androm Studio Cloud Build", amend = false)
            if (!commitRes.ok) {
                val msg = commitRes.message.lowercase()
                val nothingToCommit = msg.contains("nothing to commit") || msg.contains("no changes") || msg.contains("clean")
                if (!nothingToCommit) {
                    _state.update { it.copy(busy = false, autoBuildPhase = "", errorMessage = commitRes.message.ifBlank { "Git commit failed." }) }
                    return@withContext
                }
            }

            val existingRemote = HybridGradleRunner.detectGitHubRepo(root)
            val syncRes = if (existingRemote == null) {
                _state.update {
                    it.copy(autoBuildPhase = "Creating ${if (privateRepo) "private" else "public"} GitHub repo '$cleanRepoName'…")
                }
                vcs.publishToForge(cleanRepoName, "Android project built with Androm Studio Cloud Build", private = privateRepo)
            } else {
                _state.update { it.copy(autoBuildPhase = "Pushing workflow & code to ${existingRemote.owner}/${existingRemote.repo}…") }
                vcs.push(force = false)
            }
            if (!syncRes.ok) {
                val rawErr = syncRes.message.ifBlank { "GitHub push failed." }
                val friendlyErr = if (rawErr.contains("workflow", ignoreCase = true) ||
                    rawErr.contains("refusing to allow", ignoreCase = true) ||
                    rawErr.contains("403")
                ) {
                    "$rawErr — GitHub requires the 'workflow' token scope to push .github/workflows/${HybridGradleRunner.STARTER_WORKFLOW_FILE}."
                } else rawErr
                _state.update { it.copy(busy = false, autoBuildPhase = "", errorMessage = friendlyErr) }
                return@withContext
            }

            val repoInfo = HybridGradleRunner.detectGitHubRepo(root)
            if (repoInfo == null) {
                _state.update {
                    it.copy(
                        busy = false,
                        autoBuildPhase = "",
                        errorMessage = "Repository pushed, but GitHub remote slug could not be detected from .git/config.",
                    )
                }
                return@withContext
            }
            _state.update {
                it.copy(
                    repoOwner = repoInfo.owner,
                    repoName = repoInfo.repo,
                    branch = repoInfo.branch,
                    remoteUrl = repoInfo.remoteUrl,
                    autoBuildPhase = "Waiting for GitHub to index workflow…",
                )
            }
            delay(1500L)
            val inputs = mapOf("gradleTask" to cleanTask)
            var dispatchRes = HybridGradleRunner.dispatchWorkflow(
                repoInfo.owner,
                repoInfo.repo,
                HybridGradleRunner.STARTER_WORKFLOW_FILE,
                repoInfo.branch,
                token,
                inputs,
            )
            if (dispatchRes.isFailure && dispatchRes.exceptionOrNull()?.message?.contains("404") == true) {
                delay(2500L)
                dispatchRes = HybridGradleRunner.dispatchWorkflow(
                    repoInfo.owner,
                    repoInfo.repo,
                    HybridGradleRunner.STARTER_WORKFLOW_FILE,
                    repoInfo.branch,
                    token,
                    inputs,
                )
            }
            if (dispatchRes.isFailure) {
                _state.update {
                    it.copy(
                        busy = false,
                        autoBuildPhase = "",
                        errorMessage = dispatchRes.exceptionOrNull()?.message ?: "Workflow dispatch failed after push.",
                    )
                }
                return@withContext
            }

            _state.update { it.copy(autoBuildPhase = "Starting live watcher…") }
            delay(2000L)
            loadCloudState(repoInfo.owner, repoInfo.repo, tokenOverride)
            _state.update {
                it.copy(
                    busy = false,
                    autoBuildPhase = "",
                    statusMessage = "Auto Cloud Build started on ${repoInfo.owner}/${repoInfo.repo} (${repoInfo.branch}) · $cleanTask",
                )
            }
            val newestRun = _state.value.runs.firstOrNull { it.branch == repoInfo.branch || it.branch.isBlank() }
                ?: _state.value.runs.firstOrNull()
            if (newestRun != null) {
                watchCloudRun(repoInfo.owner, repoInfo.repo, newestRun.id, tokenOverride)
            }
        } catch (t: Throwable) {
            _state.update {
                it.copy(
                    busy = false,
                    autoBuildPhase = "",
                    errorMessage = t.message ?: "Auto Cloud Build failed unexpectedly.",
                )
            }
        }
    }

    override suspend fun watchCloudRun(owner: String, repo: String, runId: Long, tokenOverride: String) {
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        if (cleanOwner.isEmpty() || cleanRepo.isEmpty() || runId <= 0L) return
        val token = resolveToken(tokenOverride)
        watchJob?.cancel()
        _state.update { cur ->
            cur.copy(
                cloudBannerDismissedRunId = 0L,
                watcher = CloudWatcherUiState(
                    active = true,
                    runId = runId,
                    owner = cleanOwner,
                    repo = cleanRepo,
                    status = "queued",
                    conclusion = "",
                    activeStep = "Starting watcher…",
                    errorCount = 0,
                    rateLimited = false,
                ),
            )
        }
        watchJob = bridgeScope.launch {
            var consecutiveErrors = 0
            while (isActive) {
                val res = HybridGradleRunner.fetchRunDetail(cleanOwner, cleanRepo, runId, token)
                if (res.isFailure) {
                    consecutiveErrors++
                    if (consecutiveErrors >= 5) {
                        val msg = res.exceptionOrNull()?.message ?: "Lost connection while watching run #$runId."
                        _state.update { cur ->
                            cur.copy(
                                watcher = cur.watcher.copy(active = false, activeStep = "Watcher stopped"),
                                errorMessage = msg,
                            )
                        }
                        break
                    }
                    delay(12_000L)
                    continue
                }
                consecutiveErrors = 0
                val (detail, remaining) = res.getOrThrow()
                val runUi = CloudRunUi(
                    id = detail.id,
                    name = detail.name,
                    status = detail.status,
                    conclusion = detail.conclusion,
                    branch = detail.branch,
                    url = detail.url,
                    createdAt = detail.createdAt,
                    steps = detail.steps.map { CloudStepUi(it.name, it.status, it.conclusion) },
                    artifacts = detail.artifacts.map { CloudArtifactUi(it.id, it.name, it.sizeBytes, it.url) },
                )
                val activeStep = detail.steps.firstOrNull { it.status == "in_progress" }?.name
                    ?: detail.steps.lastOrNull { it.conclusion == "failure" }?.name
                    ?: detail.steps.lastOrNull { it.status == "completed" }?.name
                    ?: detail.status
                val completed = detail.status == "completed"
                val lowQuota = remaining != null && remaining < 10

                _state.update { cur ->
                    val updatedRuns = if (cur.runs.any { it.id == runUi.id }) {
                        cur.runs.map { if (it.id == runUi.id) runUi else it }
                    } else {
                        listOf(runUi) + cur.runs
                    }
                    cur.copy(
                        runs = updatedRuns,
                        watcher = cur.watcher.copy(
                            active = !completed,
                            status = detail.status,
                            conclusion = detail.conclusion,
                            activeStep = activeStep,
                            rateLimited = lowQuota,
                        ),
                    )
                }

                if (completed) {
                    if (detail.conclusion == "failure" || detail.conclusion == "timed_out") {
                        fetchCloudRunLogs(cleanOwner, cleanRepo, runId, tokenOverride)
                    } else if (detail.conclusion == "success") {
                        _state.update {
                            it.copy(
                                statusMessage = "Cloud build #$runId succeeded! ${detail.artifacts.size} artifact(s) ready to download.",
                                errorMessage = null,
                            )
                        }
                    }
                    break
                }
                delay(if (lowQuota) 15_000L else 7_000L)
            }
        }
    }

    override fun stopWatchingCloudRun() {
        watchJob?.cancel()
        watchJob = null
        _state.update { cur ->
            cur.copy(watcher = cur.watcher.copy(active = false, activeStep = "Watcher stopped"))
        }
    }

    override fun dismissCloudBanner() {
        _state.update { cur -> cur.copy(cloudBannerDismissedRunId = cur.watcher.runId) }
    }

    override suspend fun fetchCloudRunLogs(
        owner: String,
        repo: String,
        runId: Long,
        tokenOverride: String,
    ) = withContext(Dispatchers.IO) {
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        val token = resolveToken(tokenOverride)
        if (cleanOwner.isEmpty() || cleanRepo.isEmpty() || runId <= 0L) return@withContext
        _state.update { it.copy(busy = true, statusMessage = "Fetching failure logs & annotations for #$runId…") }
        val jobsRes = HybridGradleRunner.fetchRunJobs(cleanOwner, cleanRepo, runId, token)
        if (jobsRes.isFailure) {
            _state.update {
                it.copy(busy = false, errorMessage = jobsRes.exceptionOrNull()?.message ?: "Failed to load workflow jobs.")
            }
            return@withContext
        }
        val jobs = jobsRes.getOrThrow()
        val targets = jobs.filter { j ->
            j.conclusion == "failure" || j.conclusion == "timed_out" || j.steps.any { it.conclusion == "failure" }
        }.take(2).ifEmpty { jobs.takeLast(1) }

        val logChunks = ArrayList<String>()
        val rootPath = projectRootPath().takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        val parsedErrors = LinkedHashMap<String, CloudBuildErrorUi>()

        for (job in targets) {
            val logRes = HybridGradleRunner.fetchJobLogs(cleanOwner, cleanRepo, job.id, token)
            val logText = logRes.getOrNull().orEmpty()
            if (logText.isNotBlank()) {
                logChunks += "=== Job: ${job.name} ===\n$logText"
                CloudBuildLogParser.parseLogs(logText, cleanRepo, rootPath).forEach { e ->
                    val key = "${e.displayPath.orEmpty()}:${e.line}:${e.rawMessage.take(80)}"
                    parsedErrors.putIfAbsent(
                        key,
                        CloudBuildErrorUi(
                            id = e.id,
                            tool = e.tool.label,
                            filePath = e.filePath,
                            displayPath = e.displayPath,
                            line = e.line,
                            column = e.column,
                            rawMessage = e.rawMessage,
                            humanReason = e.humanReason,
                        ),
                    )
                }
            }
            val anns = HybridGradleRunner.fetchCheckRunAnnotations(cleanOwner, cleanRepo, job.id, token).getOrDefault(emptyList())
            CloudBuildLogParser.fromAnnotations(anns, cleanRepo, rootPath).forEach { e ->
                val key = "${e.displayPath.orEmpty()}:${e.line}:${e.rawMessage.take(80)}"
                parsedErrors.putIfAbsent(
                    key,
                    CloudBuildErrorUi(
                        id = e.id,
                        tool = e.tool.label,
                        filePath = e.filePath,
                        displayPath = e.displayPath,
                        line = e.line,
                        column = e.column,
                        rawMessage = e.rawMessage,
                        humanReason = e.humanReason,
                    ),
                )
            }
        }
        val finalErrors = parsedErrors.values.take(30)
        val rawTail = logChunks.joinToString("\n\n").lineSequence().toList().takeLast(400).joinToString("\n").takeLast(60_000)
        _state.update { cur ->
            cur.copy(
                busy = false,
                cloudErrors = finalErrors,
                cloudRawLog = rawTail,
                watcher = if (cur.watcher.runId == runId) cur.watcher.copy(errorCount = finalErrors.size) else cur.watcher,
                statusMessage = if (finalErrors.isNotEmpty()) "Found ${finalErrors.size} error(s) in run #$runId."
                else "No structured compiler errors found in run #$runId logs — check Raw Log below.",
                errorMessage = if (rawTail.isBlank() && finalErrors.isEmpty()) "GitHub returned empty logs (ensure token has repo/actions read access)." else null,
            )
        }
    }

    private fun cloudBuildsBaseDir(ctx: Context): File =
        File(ctx.cacheDir, "handoff/cloud-builds")

    private fun scanDownloadedCloudArtifacts(): List<CloudDownloadedArtifactUi> {
        val ctx = context ?: return emptyList()
        val base = cloudBuildsBaseDir(ctx)
        if (!base.isDirectory) return emptyList()
        return base.walkTopDown()
            .filter { f -> f.isFile && (f.name.endsWith(".apk", true) || f.name.endsWith(".aab", true)) }
            .sortedByDescending { it.lastModified() }
            .map { f ->
                CloudDownloadedArtifactUi(
                    path = f.absolutePath,
                    fileName = f.name,
                    sizeBytes = f.length(),
                    kind = HybridGradleRunner.classifyArtifact(f).name,
                    signedWith = if (f.name.contains("-androm-signed.")) "Androm Keystore" else "",
                )
            }
            .toList()
    }

    override suspend fun downloadCloudArtifact(
        owner: String,
        repo: String,
        artifactId: Long,
        artifactName: String,
        runId: Long,
        tokenOverride: String,
    ) = withContext(Dispatchers.IO) {
        val ctx = context
        if (ctx == null) {
            _state.update { it.copy(errorMessage = "Android context unavailable for downloading artifacts.") }
            return@withContext
        }
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        val token = resolveToken(tokenOverride)
        if (cleanOwner.isEmpty() || cleanRepo.isEmpty() || artifactId <= 0L) return@withContext
        if (token.isBlank()) {
            _state.update { it.copy(errorMessage = "GitHub Token required to download Actions artifacts.") }
            return@withContext
        }

        cancelDownloadFlag.set(false)
        val runDir = File(cloudBuildsBaseDir(ctx), "run-$runId").apply { mkdirs() }
        val destZip = File(runDir, "artifact-$artifactId.zip")
        val partZip = File(runDir, "artifact-$artifactId.zip.part")
        _state.update {
            it.copy(
                downloadingArtifactId = artifactId,
                downloadProgress = 0f,
                downloadBytesDone = 0L,
                downloadBytesTotal = -1L,
                downloadPhase = "Downloading $artifactName…",
                errorMessage = null,
            )
        }
        val dlRes = HybridGradleRunner.downloadArtifactZip(
            owner = cleanOwner,
            repo = cleanRepo,
            artifactId = artifactId,
            token = token,
            destZip = destZip,
            partZip = partZip,
            isCancelled = { cancelDownloadFlag.get() },
            onProgress = { p ->
                val frac = if (p.totalBytes > 0L) (p.bytesDownloaded.toFloat() / p.totalBytes.toFloat()).coerceIn(0f, 1f) else null
                _state.update {
                    it.copy(
                        downloadProgress = frac,
                        downloadBytesDone = p.bytesDownloaded,
                        downloadBytesTotal = p.totalBytes,
                        downloadPhase = "Downloading $artifactName…",
                    )
                }
            },
        )
        if (dlRes.isFailure) {
            val cancelled = cancelDownloadFlag.get()
            _state.update {
                it.copy(
                    downloadingArtifactId = 0L,
                    downloadProgress = null,
                    downloadPhase = "",
                    statusMessage = if (cancelled) "Artifact download cancelled (progress saved for resume)." else null,
                    errorMessage = if (cancelled) null else (dlRes.exceptionOrNull()?.message ?: "Artifact download failed."),
                )
            }
            return@withContext
        }

        _state.update { it.copy(downloadPhase = "Extracting APK/AAB…") }
        val extractRes = HybridGradleRunner.extractCloudArtifacts(destZip, runDir)
        if (extractRes.isFailure) {
            _state.update {
                it.copy(
                    downloadingArtifactId = 0L,
                    downloadProgress = null,
                    downloadPhase = "",
                    errorMessage = extractRes.exceptionOrNull()?.message ?: "Failed to extract artifact ZIP.",
                )
            }
            return@withContext
        }
        runCatching { destZip.delete() }
        runCatching { partZip.delete() }
        val extracted = extractRes.getOrThrow().map { a ->
            CloudDownloadedArtifactUi(
                path = a.path,
                fileName = a.fileName,
                sizeBytes = a.sizeBytes,
                kind = a.kind.name,
            )
        }
        val merged = (extracted + scanDownloadedCloudArtifacts()).distinctBy { it.path }
        _state.update {
            it.copy(
                downloadingArtifactId = 0L,
                downloadProgress = null,
                downloadPhase = "",
                downloadedArtifacts = merged,
                statusMessage = if (extracted.isNotEmpty()) "Ready: ${extracted.size} artifact(s) extracted from $artifactName."
                else "No .apk/.aab files found inside $artifactName.",
                errorMessage = null,
            )
        }
    }

    override fun cancelCloudDownload() {
        cancelDownloadFlag.set(true)
    }

    private fun validateCloudArtifactFile(ctx: Context, path: String, apkOnly: Boolean): Result<File> = runCatching {
        val base = cloudBuildsBaseDir(ctx).canonicalFile
        val target = File(path).canonicalFile
        require(target.isFile) { "Artifact file not found: ${target.name}" }
        require(target.path.startsWith(base.path + File.separator)) {
            "Refusing to access APK outside Cloud Builds handoff folder."
        }
        if (apkOnly) require(target.name.endsWith(".apk", ignoreCase = true)) { "Only .apk files can be installed." }
        target
    }

    override suspend fun installCloudApk(path: String) = withContext(Dispatchers.IO) {
        val ctx = context ?: run {
            _state.update { it.copy(errorMessage = "Android context unavailable for APK installation.") }
            return@withContext
        }
        val file = validateCloudArtifactFile(ctx, path, apkOnly = true).getOrElse { err ->
            _state.update { it.copy(errorMessage = err.message ?: "Invalid APK path.") }
            return@withContext
        }

        val shizukuInstalled = ShizukuBridge.installApk(ctx, file.toPath()) { msg ->
            _state.update { it.copy(statusMessage = msg) }
        }
        if (shizukuInstalled) {
            _state.update { it.copy(statusMessage = "Installed ${file.name} silently via Shizuku.", errorMessage = null) }
            return@withContext
        }

        val uri = runCatching {
            FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
        }.getOrElse { err ->
            _state.update { it.copy(errorMessage = "Failed to share ${file.name} with installer: ${err.message}") }
            return@withContext
        }
        val launched = runCatching {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        }
        _state.update {
            if (launched.isSuccess) {
                it.copy(
                    statusMessage = "Opened Android installer for ${file.name}. If update fails with conflict, uninstall the older differently-signed build first.",
                    errorMessage = null,
                )
            } else {
                it.copy(errorMessage = "Couldn't launch package installer for ${file.name}: ${launched.exceptionOrNull()?.message}")
            }
        }
    }

    private fun resolveLocalSigningConfig(ctx: Context): Pair<SigningConfig, String>? {
        val svcBackend = backend as? IdeServicesBackend
        val registry = svcBackend?.keystoreRegistry
        val configuredId = runCatching {
            svcBackend?.servicesOrNull?.store?.workspace?.projects
                ?.flatMap { it.modules }
                ?.mapNotNull { it.facets.get(AndroidFacet.KEY) }
                ?.firstNotNullOfOrNull { it.buildType("release")?.signingConfig }
        }.getOrNull()
        if (!configuredId.isNullOrBlank() && registry != null) {
            val cfg = registry.signingConfigFor(configuredId)
            val label = registry.get(configuredId)?.name?.takeIf { it.isNotBlank() } ?: configuredId
            if (cfg != null) return cfg to "Keystore: $label"
        }

        // Default: user's own Androm debug keystore (created atomically on first use, matching DeviceDebugSigning).
        val userKeystore = File(ctx.filesDir, "signing/debug.keystore").toPath()
        if (!Files.isRegularFile(userKeystore)) {
            runCatching {
                userKeystore.parent?.let { Files.createDirectories(it) }
                FileChannel.open(
                    userKeystore.resolveSibling("${userKeystore.fileName}.lock"),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                ).use { ch ->
                    ch.lock().use {
                        if (!Files.isRegularFile(userKeystore)) {
                            val tmp = userKeystore.resolveSibling("${userKeystore.fileName}.tmp")
                            val made = KeystoreCrypto.create(
                                tmp,
                                KeystoreCreateSpec(
                                    storePass = DebugKeystore.STORE_PASS,
                                    keyAlias = DebugKeystore.KEY_ALIAS,
                                    commonName = "Android Debug",
                                    organization = "Android",
                                    country = "US",
                                    validityYears = 30,
                                ),
                            )
                            if (made.success) Files.move(tmp, userKeystore, StandardCopyOption.ATOMIC_MOVE)
                        }
                    }
                }
            }
        }
        if (Files.isRegularFile(userKeystore)) {
            return SigningConfig(
                userKeystore,
                DebugKeystore.STORE_PASS,
                DebugKeystore.KEY_ALIAS,
                DebugKeystore.KEY_PASS,
            ) to "Androm Debug Key"
        }

        val fallback = File(AndroidIde.appHomeDir(ctx), "debug.keystore").toPath()
        if (Files.isRegularFile(fallback)) {
            return SigningConfig(
                fallback,
                DebugKeystore.STORE_PASS,
                DebugKeystore.KEY_ALIAS,
                DebugKeystore.KEY_PASS,
            ) to "Shared Debug Key"
        }
        return null
    }

    override suspend fun signAndInstallCloudApk(path: String) = withContext(Dispatchers.IO) {
        val ctx = context ?: run {
            _state.update { it.copy(errorMessage = "Android context unavailable for signing.") }
            return@withContext
        }
        val unsigned = validateCloudArtifactFile(ctx, path, apkOnly = true).getOrElse { err ->
            _state.update { it.copy(errorMessage = err.message ?: "Invalid APK path.") }
            return@withContext
        }
        _state.update { it.copy(signingBusy = true, errorMessage = null, statusMessage = "Signing ${unsigned.name} locally with Androm Keystore…") }
        val signingPair = resolveLocalSigningConfig(ctx)
        if (signingPair == null) {
            _state.update { it.copy(signingBusy = false, errorMessage = "No Androm Keystore available to sign ${unsigned.name}.") }
            return@withContext
        }
        val (signingCfg, signerLabel) = signingPair
        val baseName = unsigned.name
            .removeSuffix(".apk")
            .replace(Regex("-unsigned$", RegexOption.IGNORE_CASE), "")
        val signedFile = File(unsigned.parentFile, "$baseName-androm-signed.apk")
        val signRes = ApksigSigner().sign(unsigned.toPath(), signedFile.toPath(), signingCfg)
        if (!signRes.success) {
            _state.update {
                it.copy(
                    signingBusy = false,
                    errorMessage = signRes.log.joinToString(" ").ifBlank { "Local APK signing failed." },
                )
            }
            return@withContext
        }
        val newEntry = CloudDownloadedArtifactUi(
            path = signedFile.absolutePath,
            fileName = signedFile.name,
            sizeBytes = signedFile.length(),
            kind = HybridGradleRunner.classifyArtifact(signedFile).name,
            signedWith = signerLabel,
        )
        _state.update { cur ->
            val updated = listOf(newEntry) + cur.downloadedArtifacts.filterNot { it.path == signedFile.absolutePath }
            cur.copy(
                signingBusy = false,
                downloadedArtifacts = updated,
                statusMessage = "Signed ${signedFile.name} with $signerLabel.",
            )
        }
        installCloudApk(signedFile.absolutePath)
    }

    override suspend fun cleanDownloadedCloudApks() = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext
        runCatching { cloudBuildsBaseDir(ctx).deleteRecursively() }
        _state.update {
            it.copy(
                downloadedArtifacts = emptyList(),
                statusMessage = "Cleaned downloaded Cloud Build APKs & AABs.",
                errorMessage = null,
            )
        }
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

    override suspend fun runWithMode(
        mode: GradleRunnerMode,
        command: String,
        projectDirOverride: String,
        distro: String,
        sdkDir: String,
        aapt2Override: String,
        useNoDaemon: Boolean,
        runInBackground: Boolean,
        adbRemoteDir: String,
        copyToTermux: Boolean,
    ) = withContext(Dispatchers.IO) {
        val cmd = command.trim()
        if (cmd.isEmpty()) return@withContext
        val bridgeMode = when (mode) {
            GradleRunnerMode.Termux -> TermuxGradleBridge.Mode.TERMUX
            GradleRunnerMode.Proot -> TermuxGradleBridge.Mode.PROOT
            GradleRunnerMode.Local -> TermuxGradleBridge.Mode.LOCAL
            GradleRunnerMode.Adb -> TermuxGradleBridge.Mode.ADB
            GradleRunnerMode.EmbeddedUbuntu -> TermuxGradleBridge.Mode.PROOT
        }
        val effectiveDir = projectDirOverride.trim().ifBlank { projectRootPath() }

        when (mode) {
            GradleRunnerMode.EmbeddedUbuntu -> {
                embeddedLinux.runCommand(
                    rawCommand = cmd,
                    projectRoot = effectiveDir,
                    sdkDir = sdkDir,
                    aapt2Override = aapt2Override,
                    useNoDaemon = useNoDaemon,
                    includeSdcard = true,
                )
            }
            GradleRunnerMode.Termux, GradleRunnerMode.Proot -> {
                runViaTermux(
                    mode = bridgeMode,
                    rawCommand = cmd,
                    effectiveDir = effectiveDir,
                    distro = distro,
                    sdkDir = sdkDir,
                    aapt2Override = aapt2Override,
                    useNoDaemon = useNoDaemon,
                    runInBackground = runInBackground,
                    copyToTermux = copyToTermux,
                )
            }
            GradleRunnerMode.Adb -> {
                val formatted = TermuxGradleBridge.buildCommand(
                    rawCommand = cmd,
                    projectDir = adbRemoteDir.trim(),
                    mode = TermuxGradleBridge.Mode.ADB,
                    sdkDir = sdkDir,
                    aapt2Override = aapt2Override,
                    useNoDaemon = useNoDaemon,
                )
                runLocalGradle(formatted, useAdb = true, adbRemoteDir = "")
            }
            GradleRunnerMode.Local -> {
                val formatted = TermuxGradleBridge.buildCommand(
                    rawCommand = cmd,
                    projectDir = "",
                    mode = TermuxGradleBridge.Mode.LOCAL,
                    sdkDir = sdkDir,
                    aapt2Override = aapt2Override,
                    useNoDaemon = useNoDaemon,
                )
                runLocalGradle(formatted, useAdb = false, adbRemoteDir = "")
            }
        }
    }

    private suspend fun runViaTermux(
        mode: TermuxGradleBridge.Mode,
        rawCommand: String,
        effectiveDir: String,
        distro: String,
        sdkDir: String,
        aapt2Override: String,
        useNoDaemon: Boolean,
        runInBackground: Boolean,
        copyToTermux: Boolean,
    ) {
        val ctx = context
        if (ctx == null) {
            _state.update { it.copy(errorMessage = "Android context unavailable for Termux bridge.") }
            return
        }
        refreshLocalEnv()
        val snap = _state.value
        if (!snap.termuxInstalled) {
            _state.update {
                it.copy(errorMessage = "Termux (com.termux) is not installed. Install Termux (F-Droid/GitHub) to run real ./gradlew on-device without Cloud.")
            }
            return
        }
        if (!snap.termuxPermissionGranted) {
            _state.update {
                it.copy(errorMessage = "Tap 'RUN_COMMAND: Grant in App Info' → Permissions → allow 'Run commands in Termux environment'.")
            }
            return
        }

        val effectiveSdk = sdkDir.trim().ifBlank { snap.detectedSdkDir }
        val effectiveAapt2 = aapt2Override.trim().ifBlank { snap.detectedAapt2 }

        var termuxSourceDir = effectiveDir
        val projectName = TermuxGradleBridge.sanitizeProjectName(
            effectiveDir.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifBlank { "project" },
        )

        // Stage app-private projects to /sdcard/termux-mcp/workspace/<name>/ so Termux can read & copy them.
        if (copyToTermux && effectiveDir.isNotBlank() && !TermuxGradleBridge.isSharedStoragePath(effectiveDir)) {
            val srcFile = File(effectiveDir)
            if (!srcFile.isDirectory) {
                _state.update { it.copy(errorMessage = "Project folder not found: $effectiveDir") }
                return
            }
            val stageDir = File(TermuxGradleBridge.TERMUX_MCP_WORKSPACE_DIR, projectName)
            _state.update {
                it.copy(
                    copyingToTermux = true,
                    errorMessage = null,
                    statusMessage = "Staging project to ${stageDir.absolutePath}…",
                )
            }
            val stageResult = runCatching { stageProjectToSharedStorage(srcFile, stageDir) }
            _state.update { it.copy(copyingToTermux = false) }
            if (stageResult.isFailure) {
                _state.update {
                    it.copy(errorMessage = "Failed to stage project to shared storage: ${stageResult.exceptionOrNull()?.message}. Check All files access permission.")
                }
                return
            }
            termuxSourceDir = stageDir.absolutePath
        }

        val useSharedLog = runInBackground && (copyToTermux || (termuxSourceDir.isNotBlank() && TermuxGradleBridge.isSharedStoragePath(termuxSourceDir)))
        val logFile = if (useSharedLog) {
            if (copyToTermux) File(TermuxGradleBridge.TERMUX_MCP_GRADLE_LOG)
            else File(File(termuxSourceDir, ".codeassist_gradle"), "run.log")
        } else null
        val exitFile = if (useSharedLog) {
            if (copyToTermux) File(TermuxGradleBridge.TERMUX_MCP_EXIT_FILE)
            else File(File(termuxSourceDir, ".codeassist_gradle"), "run.exit")
        } else null
        val artifactsFile = if (copyToTermux) File(TermuxGradleBridge.TERMUX_MCP_ARTIFACTS_FILE) else null

        val canTail = logFile != null && exitFile != null && runCatching {
            val parent = logFile.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            exitFile.delete()
            artifactsFile?.delete()
            logFile.writeText("")
            true
        }.getOrDefault(false)

        val finalScript = if (copyToTermux && termuxSourceDir.isNotBlank()) {
            TermuxGradleBridge.buildCopyAndBuildScript(
                sourceDir = termuxSourceDir,
                projectName = projectName,
                rawCommand = rawCommand,
                mode = mode,
                distro = distro,
                sdkDirOverride = effectiveSdk,
                aapt2Override = effectiveAapt2,
                useNoDaemon = useNoDaemon,
                logFile = logFile?.absolutePath ?: TermuxGradleBridge.TERMUX_MCP_GRADLE_LOG,
                exitFile = exitFile?.absolutePath ?: TermuxGradleBridge.TERMUX_MCP_EXIT_FILE,
                artifactsFile = TermuxGradleBridge.TERMUX_MCP_ARTIFACTS_FILE,
                outDir = TermuxGradleBridge.TERMUX_MCP_OUT_DIR,
            )
        } else {
            TermuxGradleBridge.buildCommand(
                rawCommand = rawCommand,
                projectDir = termuxSourceDir,
                mode = mode,
                distro = distro,
                sdkDir = effectiveSdk,
                aapt2Override = effectiveAapt2,
                useNoDaemon = useNoDaemon,
                logFile = if (canTail) logFile?.absolutePath else null,
                exitFile = if (canTail) exitFile?.absolutePath else null,
            )
        }

        val launched = dispatchTermuxIntent(
            ctx = ctx,
            script = finalScript,
            workDir = termuxSourceDir.takeIf { it.isNotBlank() && TermuxGradleBridge.isSharedStoragePath(it) && !copyToTermux },
            background = canTail,
        )
        if (launched.isFailure) {
            val msg = launched.exceptionOrNull()?.message ?: "Failed to invoke Termux RunCommandService."
            _state.update {
                it.copy(
                    localRunning = false,
                    errorMessage = "$msg — verify allow-external-apps = true in ~/.termux/termux.properties.",
                )
            }
            return
        }

        if (!canTail || logFile == null || exitFile == null) {
            val modeLabel = if (mode == TermuxGradleBridge.Mode.PROOT) "Proot ($distro)" else "Termux"
            _state.update { cur ->
                cur.copy(
                    localRunning = false,
                    localOutput = (cur.localOutput + listOf(
                        "[$modeLabel] Dispatched to Termux terminal:",
                        "$ $rawCommand",
                        if (copyToTermux) "Mirroring $projectName -> \$HOME/androm-builds/$projectName and building…"
                        else "View live Gradle output directly inside the Termux window.",
                    )).takeLast(400),
                    statusMessage = "Sent to $modeLabel terminal.",
                    errorMessage = null,
                )
            }
            return
        }

        cancelTail = false
        _state.update { cur ->
            cur.copy(
                localRunning = true,
                localExitCode = null,
                builtArtifacts = if (copyToTermux) emptyList() else cur.builtArtifacts,
                localOutput = (cur.localOutput + listOf(
                    "[Termux/${mode.id}] ${if (copyToTermux) "Copy → \$HOME/androm-builds/$projectName && " else ""}$rawCommand",
                )).takeLast(400),
                statusMessage = "Running in Termux (tailing ${logFile.name})…",
                errorMessage = null,
            )
        }
        tailTermuxLog(logFile, exitFile, artifactsFile)
    }

    private fun stageProjectToSharedStorage(srcRoot: File, destRoot: File) {
        val skipNames = setOf("build", ".gradle", ".git", "caches", ".codeassist_gradle")
        if (!destRoot.exists() && !destRoot.mkdirs()) {
            error("Cannot create ${destRoot.absolutePath}")
        }
        fun copyRec(src: File, dst: File) {
            if (!dst.exists() && !dst.mkdirs()) return
            val children = src.listFiles() ?: return
            for (child in children) {
                if (child.name in skipNames) continue
                val target = File(dst, child.name)
                if (child.isDirectory) {
                    copyRec(child, target)
                } else if (child.isFile) {
                    if (!target.exists() || target.length() != child.length() || target.lastModified() < child.lastModified()) {
                        child.inputStream().use { inp ->
                            target.outputStream().use { out -> inp.copyTo(out) }
                        }
                        target.setLastModified(child.lastModified())
                    }
                }
            }
        }
        copyRec(srcRoot, destRoot)
    }

    private suspend fun tailTermuxLog(logFile: File, exitFile: File, artifactsFile: File? = null) {
        var lastCount = 0
        val deadlineMs = System.currentTimeMillis() + 20L * 60L * 1000L
        while (!cancelTail && System.currentTimeMillis() < deadlineMs) {
            val lines = runCatching {
                if (logFile.isFile) logFile.readLines(Charsets.UTF_8) else emptyList()
            }.getOrDefault(emptyList())
            if (lines.size > lastCount) {
                val added = lines.subList(lastCount, lines.size)
                lastCount = lines.size
                _state.update { st -> st.copy(localOutput = (st.localOutput + added).takeLast(400)) }
            }
            if (exitFile.isFile) {
                val code = runCatching { exitFile.readText(Charsets.UTF_8).trim().toIntOrNull() }.getOrNull()
                val arts = if (artifactsFile != null) runCatching {
                    if (artifactsFile.isFile) artifactsFile.readLines(Charsets.UTF_8).map { it.trim() }.filter { it.isNotEmpty() } else emptyList()
                }.getOrDefault(emptyList()) else emptyList()
                _state.update { st ->
                    st.copy(
                        localRunning = false,
                        localExitCode = code,
                        builtArtifacts = if (arts.isNotEmpty()) arts else st.builtArtifacts,
                        localOutput = (st.localOutput + "[exit ${code ?: "?"}]").takeLast(400),
                        statusMessage = if (code == 0) {
                            if (arts.isNotEmpty()) "Build succeeded! ${arts.size} artifact(s) ready."
                            else "Gradle finished successfully (exit 0)."
                        } else "Gradle exited with code ${code ?: "?"}.",
                    )
                }
                return
            }
            delay(800L)
        }
        _state.update { st ->
            st.copy(
                localRunning = false,
                statusMessage = if (cancelTail) "Stopped tailing Termux log (command may still run in Termux)." else "Timed out waiting for Termux exit file.",
            )
        }
    }

    private fun dispatchTermuxIntent(
        ctx: Context,
        script: String,
        workDir: String?,
        background: Boolean,
    ): Result<Unit> = runCatching {
        val intent = Intent(TermuxGradleBridge.TERMUX_RUN_COMMAND_ACTION).apply {
            component = ComponentName(TermuxGradleBridge.TERMUX_PACKAGE, TermuxGradleBridge.TERMUX_RUN_COMMAND_SERVICE)
            putExtra(TermuxGradleBridge.EXTRA_COMMAND_PATH, TermuxGradleBridge.TERMUX_BASH_PATH)
            putExtra(TermuxGradleBridge.EXTRA_ARGUMENTS, TermuxGradleBridge.buildTermuxBashArgs(script))
            if (!workDir.isNullOrBlank()) {
                putExtra(TermuxGradleBridge.EXTRA_WORKDIR, workDir)
            }
            putExtra(TermuxGradleBridge.EXTRA_BACKGROUND, background)
            putExtra(TermuxGradleBridge.EXTRA_SESSION_ACTION, "0")
        }
        ctx.startService(intent)
        Unit
    }

    override fun buildTermuxSetupScript(mode: GradleRunnerMode, distro: String, sdkDir: String): String {
        val m = if (mode == GradleRunnerMode.Proot) TermuxGradleBridge.Mode.PROOT else TermuxGradleBridge.Mode.TERMUX
        return TermuxGradleBridge.buildSetupScript(m, distro = distro, sdkDir = sdkDir)
    }

    override fun buildNdkSetupScript(mode: GradleRunnerMode, distro: String): String {
        val m = if (mode == GradleRunnerMode.Proot) TermuxGradleBridge.Mode.PROOT else TermuxGradleBridge.Mode.TERMUX
        return TermuxGradleBridge.buildNdkSetupScript(m, distro = distro)
    }

    override fun launchTermuxSetup(mode: GradleRunnerMode, distro: String, sdkDir: String) {
        val ctx = context ?: return
        val script = buildTermuxSetupScript(mode, distro, sdkDir)
        val res = dispatchTermuxIntent(ctx, script, workDir = null, background = false)
        _state.update {
            if (res.isSuccess) it.copy(statusMessage = "Opened Termux setup script.", errorMessage = null)
            else it.copy(errorMessage = "Could not launch Termux setup: ${res.exceptionOrNull()?.message}")
        }
    }

    override fun openTermuxApp() {
        val ctx = context ?: return
        val launch = ctx.packageManager.getLaunchIntentForPackage(TermuxGradleBridge.TERMUX_PACKAGE)
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { ctx.startActivity(launch) }
        } else {
            _state.update { it.copy(errorMessage = "Termux is not installed.") }
        }
    }

    override fun stopLocalCommand() {
        cancelTail = true
        runCatching { activeProcess?.destroyForcibly() }
        activeProcess = null
        _state.update { it.copy(localRunning = false) }
    }

    override fun clearLocalOutput() {
        _state.update { it.copy(localOutput = emptyList(), localExitCode = null) }
    }

    override suspend fun refreshEmbeddedLinux() = embeddedLinux.refresh(projectRootPath())

    override suspend fun installEmbeddedUbuntu(jvmMaxHeapMb: Int, aapt2Override: String) =
        embeddedLinux.installUbuntu(jvmMaxHeapMb = jvmMaxHeapMb, aapt2Override = aapt2Override)

    override suspend fun installEmbeddedToolchain(includeNdk: Boolean) =
        embeddedLinux.installToolchain(includeNdk = includeNdk)

    override suspend fun installEmbeddedAndroidSdk(platformPackage: String, buildToolsPackage: String) =
        embeddedLinux.installAndroidSdk(platformPackage = platformPackage, buildToolsPackage = buildToolsPackage)

    override suspend fun openEmbeddedUbuntuShell(
        workDir: String?,
        onOutput: (String) -> Unit,
    ): dev.ide.ui.backend.AdbStreamSession? = withContext(Dispatchers.IO) {
        val handle = embeddedLinux.openInteractiveShell(
            projectRoot = workDir?.takeIf { it.isNotBlank() } ?: projectRootPath(),
            sdkDir = "",
            onOutput = onOutput,
        ) ?: return@withContext null
        object : dev.ide.ui.backend.AdbStreamSession {
            override fun sendInput(text: String) = handle.send(text)
            override fun sendCtrlC() = handle.sendCtrlC()
            override fun resize(rows: Int, cols: Int) = handle.resize(rows, cols)
            override fun close() = handle.close()
        }
    }

    override fun cancelEmbeddedInstall() = embeddedLinux.cancelInstall()

    override suspend fun uninstallEmbeddedUbuntu() = embeddedLinux.uninstall()

    override suspend fun runEmbeddedUbuntu(
        command: String,
        sdkDir: String,
        aapt2Override: String,
        useNoDaemon: Boolean,
        includeSdcard: Boolean,
    ) = embeddedLinux.runCommand(
        rawCommand = command,
        projectRoot = projectRootPath(),
        sdkDir = sdkDir,
        aapt2Override = aapt2Override,
        useNoDaemon = useNoDaemon,
        includeSdcard = includeSdcard,
    )

    override fun stopEmbeddedUbuntu() = embeddedLinux.stopProcess()

    override fun clearEmbeddedOutput() = embeddedLinux.clearOutput()

    override suspend fun setEmbeddedJvmHeap(heapMb: Int) = embeddedLinux.setJvmHeap(heapMb)

    override suspend fun cleanEmbeddedGradleCache() = embeddedLinux.cleanGradleCache()

    override suspend fun repairEmbeddedDns() = embeddedLinux.repairDns()

    override suspend fun repairEmbeddedCaCerts() = embeddedLinux.repairCaCerts()
}
