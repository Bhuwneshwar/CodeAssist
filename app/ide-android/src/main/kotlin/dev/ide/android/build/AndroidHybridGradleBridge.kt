package dev.ide.android.build

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import dev.ide.android.adb.AndroidAdbBridge
import dev.ide.core.IdeServicesBackend
import dev.ide.core.build.HybridGradleRunner
import dev.ide.core.build.TermuxGradleBridge
import dev.ide.ui.backend.CloudArtifactUi
import dev.ide.ui.backend.CloudRunUi
import dev.ide.ui.backend.CloudStepUi
import dev.ide.ui.backend.CloudWorkflowUi
import dev.ide.ui.backend.GradleRunnerMode
import dev.ide.ui.backend.HybridGradleBridge
import dev.ide.ui.backend.HybridGradleUiState
import dev.ide.ui.backend.IdeBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Paths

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
        refreshLocalEnv()
    }

    override suspend fun refreshLocalEnv() = withContext(Dispatchers.IO) {
        val ctx = context
        val installed = ctx != null && runCatching {
            ctx.packageManager.getPackageInfo(TermuxGradleBridge.TERMUX_PACKAGE, 0)
        }.isSuccess
        val permGranted = installed && ctx != null &&
            ctx.checkSelfPermission(TermuxGradleBridge.TERMUX_RUN_COMMAND_PERMISSION) == PackageManager.PERMISSION_GRANTED
        val env = TermuxGradleBridge.detectEnvironmentHints()
        val rootStr = projectRootPath()
        val workdirNote = when {
            rootStr.isBlank() -> "Open a project first, or enter a Termux/shared-storage project directory."
            TermuxGradleBridge.isSharedStoragePath(rootStr) -> "Shared storage path detected — visible to Termux (with storage permission)."
            else -> "Project is in app-private storage. Copy/open it in /sdcard/… or enter the Termux project path below so Termux/Proot can access ./gradlew."
        }
        _state.update { cur ->
            cur.copy(
                termuxInstalled = installed,
                termuxPermissionGranted = permGranted,
                termuxWorkdirNote = workdirNote,
                localEnvSummary = env.summary(),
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
    ) = withContext(Dispatchers.IO) {
        val cmd = command.trim()
        if (cmd.isEmpty()) return@withContext
        val bridgeMode = when (mode) {
            GradleRunnerMode.Termux -> TermuxGradleBridge.Mode.TERMUX
            GradleRunnerMode.Proot -> TermuxGradleBridge.Mode.PROOT
            GradleRunnerMode.Local -> TermuxGradleBridge.Mode.LOCAL
            GradleRunnerMode.Adb -> TermuxGradleBridge.Mode.ADB
        }
        val effectiveDir = projectDirOverride.trim().ifBlank { projectRootPath() }

        when (mode) {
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
                it.copy(errorMessage = "Grant 'Run commands in Termux environment' permission in App Info → Permissions, and enable allow-external-apps = true in ~/.termux/termux.properties.")
            }
            return
        }

        val logDir = if (effectiveDir.isNotBlank() && TermuxGradleBridge.isSharedStoragePath(effectiveDir)) {
            File(effectiveDir, ".codeassist_gradle")
        } else null
        val canTail = runInBackground && logDir != null && runCatching {
            (logDir.exists() || logDir.mkdirs()) && logDir.canWrite()
        }.getOrDefault(false)
        val logFile = if (canTail && logDir != null) File(logDir, "run.log") else null
        val exitFile = if (canTail && logDir != null) File(logDir, "run.exit") else null
        if (canTail && logFile != null && exitFile != null) {
            runCatching { exitFile.delete(); logFile.writeText("") }
        }

        val finalScript = TermuxGradleBridge.buildCommand(
            rawCommand = rawCommand,
            projectDir = effectiveDir,
            mode = mode,
            distro = distro,
            sdkDir = sdkDir,
            aapt2Override = aapt2Override,
            useNoDaemon = useNoDaemon,
            logFile = logFile?.absolutePath,
            exitFile = exitFile?.absolutePath,
        )

        val launched = dispatchTermuxIntent(
            ctx = ctx,
            script = finalScript,
            workDir = effectiveDir.takeIf { it.isNotBlank() && TermuxGradleBridge.isSharedStoragePath(it) },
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
                        if (runInBackground) "Note: live log tail needs a writable shared-storage project dir; opened foreground Termux instead."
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
                localOutput = (cur.localOutput + "[Termux/${mode.id}] $ $rawCommand").takeLast(400),
                statusMessage = "Running in Termux (tailing ${logFile.name})…",
                errorMessage = null,
            )
        }
        tailTermuxLog(logFile, exitFile)
    }

    private suspend fun tailTermuxLog(logFile: File, exitFile: File) {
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
                _state.update { st ->
                    st.copy(
                        localRunning = false,
                        localExitCode = code,
                        localOutput = (st.localOutput + "[exit ${code ?: "?"}]").takeLast(400),
                        statusMessage = if (code == 0) "Gradle finished successfully (exit 0)." else "Gradle exited with code ${code ?: "?"}.",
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
}
