package dev.ide.android.build

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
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
