package dev.ide.android.build

import android.content.Context
import dev.ide.android.terminal.NativePty
import dev.ide.core.adb.AdbDeviceOps.InteractiveShellHandle
import dev.ide.core.build.EmbeddedLinuxDiagnostics
import dev.ide.core.build.EmbeddedLinuxInstaller
import dev.ide.core.build.EmbeddedLinuxSpec
import dev.ide.ui.backend.EmbeddedBuildHintUi
import dev.ide.ui.backend.EmbeddedLinuxUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages Androm Studio's inbuilt **Ubuntu ARM64 (PRoot)** runtime inside `context.filesDir/linux/`.
 *
 * Downloads the official Ubuntu Base 24.04.5 ARM64 rootfs with HTTP Range resume + SHA-256 verification,
 * extracts POSIX symlinks/modes safely, configures DNS + mobile Gradle properties, installs OpenJDK 21 /
 * Gradle / optional NDK via `apt-get`, and runs real `./gradlew` directly over bind-mounted `/workspace`.
 */
class AndroidEmbeddedLinuxManager(
    private val context: Context?,
    private val updateState: ((EmbeddedLinuxUiState) -> EmbeddedLinuxUiState) -> Unit,
) {
    private val cancelInstallFlag = AtomicBoolean(false)
    @Volatile private var activeProcess: Process? = null
    @Volatile private var lastHeapMb: Int = EmbeddedLinuxSpec.DEFAULT_JVM_MAX_HEAP_MB
    private val currentOutputBuffer = ArrayList<String>(200)

    private fun linuxBaseDir(ctx: Context): File = File(ctx.filesDir, "linux")
    private fun rootfsDir(ctx: Context): File = File(linuxBaseDir(ctx), "ubuntu-arm64")
    private fun tmpDir(ctx: Context): File = File(linuxBaseDir(ctx), "tmp")
    private fun archiveFile(ctx: Context): File = File(linuxBaseDir(ctx), EmbeddedLinuxInstaller.DEFAULT_ARCHIVE_NAME)
    private fun partFile(ctx: Context): File = File(linuxBaseDir(ctx), "${EmbeddedLinuxInstaller.DEFAULT_ARCHIVE_NAME}.part")

    suspend fun refresh(projectRoot: String = "") = withContext(Dispatchers.IO) {
        val ctx = context ?: run {
            updateState {
                it.copy(
                    prootReady = false,
                    prootSummary = "Android context unavailable.",
                    rootfsInstalled = false,
                    rootfsSummary = "Cannot inspect embedded rootfs.",
                )
            }
            return@withContext
        }
        val nativeLibDir = ctx.applicationInfo.nativeLibraryDir.orEmpty()
        val bins = EmbeddedLinuxSpec.checkBinaries(nativeLibDir) { path ->
            val f = File(path)
            f.isFile && f.canExecute()
        }
        val bundledAapt2 = bundledAapt2HostPath(nativeLibDir).isNotEmpty()
        val rootfs = rootfsDir(ctx)
        val status = EmbeddedLinuxInstaller.inspectRootfs(rootfs)
        val partBytes = partFile(ctx).takeIf { it.isFile }?.length() ?: 0L
        val usage = if (status.installed) EmbeddedLinuxInstaller.diskUsage(rootfs) else EmbeddedLinuxDiagnostics.DiskUsage(0L, 0L, 0L)
        val readiness = projectRoot.trim().takeIf { it.isNotEmpty() }?.let { EmbeddedLinuxDiagnostics.inspectProject(File(it)) }
        updateState { cur ->
            val suggestedApi = readiness?.compileSdk?.takeIf { it in 33..37 } ?: cur.selectedSdkApi
            cur.copy(
                prootReady = bins.ready,
                prootSummary = bins.summary(),
                rootfsInstalled = status.installed,
                rootfsSummary = status.summary(),
                releaseName = status.releaseName,
                hasJava = status.hasJava,
                javaHome = status.javaHome,
                hasGradle = status.hasGradle,
                hasNdk = status.hasNdk,
                hasAndroidSdk = status.hasAndroidSdk,
                installedPlatforms = status.installedPlatforms,
                hasBundledAapt2 = bundledAapt2,
                partialDownloadBytes = partBytes,
                jvmHeapMb = lastHeapMb,
                selectedSdkApi = suggestedApi,
                rootfsSizeBytes = usage.rootfsBytes,
                gradleCacheBytes = usage.gradleCacheBytes,
                sdkSizeBytes = usage.sdkBytes,
                projectReady = readiness?.ready == true,
                projectCompileSdk = readiness?.compileSdk,
                projectSummary = readiness?.summary().orEmpty(),
            )
        }
    }

    private fun bundledAapt2HostPath(nativeLibDir: String): String {
        val base = nativeLibDir.trimEnd('/', '\\')
        if (base.isEmpty()) return ""
        val f = File(base, "libaapt2.so")
        return if (f.isFile && f.canExecute()) f.absolutePath else ""
    }

    private fun ensureAapt2Mountpoint(rootfs: File) {
        val stub = File(rootfs, "opt/androm-bin/libaapt2.so")
        if (!stub.exists()) {
            stub.parentFile?.mkdirs()
            runCatching { stub.createNewFile() }
        }
    }

    suspend fun installUbuntu(
        jvmMaxHeapMb: Int = EmbeddedLinuxSpec.DEFAULT_JVM_MAX_HEAP_MB,
        aapt2Override: String = "",
    ) = withContext(Dispatchers.IO) {
        val ctx = context ?: run {
            updateState { it.copy(errorMessage = "Android context unavailable.") }
            return@withContext
        }
        refresh()
        val base = linuxBaseDir(ctx).apply { mkdirs() }
        val rootfs = rootfsDir(ctx)
        val tmp = tmpDir(ctx).apply { mkdirs() }
        val archive = archiveFile(ctx)
        val part = partFile(ctx)

        cancelInstallFlag.set(false)
        updateState {
            it.copy(
                installing = true,
                installPhase = "Connecting to Ubuntu mirror…",
                downloadedBytes = part.takeIf { f -> f.isFile }?.length() ?: 0L,
                totalBytes = -1L,
                statusMessage = null,
                errorMessage = null,
            )
        }
        appendLog("[ubuntu] Starting ${EmbeddedLinuxSpec.ROOTFS_RELEASE_NAME} setup in ${base.absolutePath}")

        val dlRes = EmbeddedLinuxInstaller.downloadWithResume(
            url = EmbeddedLinuxSpec.ROOTFS_URL,
            expectedSha256 = EmbeddedLinuxSpec.ROOTFS_SHA256,
            destFile = archive,
            partFile = part,
            isCancelled = { cancelInstallFlag.get() },
            onProgress = { p ->
                val phaseLabel = when (p.phase) {
                    EmbeddedLinuxInstaller.DownloadPhase.CONNECTING -> "Connecting to Ubuntu mirror…"
                    EmbeddedLinuxInstaller.DownloadPhase.DOWNLOADING -> {
                        val resumeNote = if (p.resumedFromBytes > 0L) " (resumed)" else ""
                        "Downloading Ubuntu 24.04$resumeNote…"
                    }
                    EmbeddedLinuxInstaller.DownloadPhase.VERIFYING -> "Verifying SHA-256 checksum…"
                    EmbeddedLinuxInstaller.DownloadPhase.DONE -> "Download verified."
                }
                updateState { cur ->
                    cur.copy(
                        installPhase = phaseLabel,
                        downloadedBytes = p.bytesDownloaded,
                        totalBytes = p.totalBytes,
                    )
                }
            },
        )
        if (dlRes.isFailure) {
            val err = dlRes.exceptionOrNull()
            val cancelled = err is EmbeddedLinuxInstaller.CancelledException
            appendLog(if (cancelled) "[ubuntu] Download cancelled (partial file kept for resume)." else "[error] ${err?.message}")
            refresh()
            updateState {
                it.copy(
                    installing = false,
                    installPhase = "",
                    statusMessage = if (cancelled) "Cancelled — tap Download again to resume." else null,
                    errorMessage = if (cancelled) null else (err?.message ?: "Ubuntu download failed."),
                )
            }
            return@withContext
        }

        appendLog("[ubuntu] SHA-256 verified (${EmbeddedLinuxSpec.ROOTFS_SHA256.take(12)}…). Extracting rootfs…")
        updateState { it.copy(installPhase = "Extracting Ubuntu rootfs…", totalBytes = -1L) }

        val extractRes = EmbeddedLinuxInstaller.extractTarGz(
            archive = archive,
            destDir = rootfs,
            releaseName = EmbeddedLinuxSpec.ROOTFS_RELEASE_NAME,
            expectedSha256 = EmbeddedLinuxSpec.ROOTFS_SHA256,
            isCancelled = { cancelInstallFlag.get() },
            onProgress = { ep ->
                updateState { cur ->
                    cur.copy(installPhase = "Extracting (${ep.entriesExtracted} entries): ${ep.currentEntry.takeLast(32)}")
                }
            },
        )
        if (extractRes.isFailure) {
            val err = extractRes.exceptionOrNull()
            val cancelled = err is EmbeddedLinuxInstaller.CancelledException
            appendLog(if (cancelled) "[ubuntu] Extraction cancelled." else "[error] Extraction failed: ${err?.message}")
            refresh()
            updateState {
                it.copy(
                    installing = false,
                    installPhase = "",
                    statusMessage = if (cancelled) "Extraction cancelled." else null,
                    errorMessage = if (cancelled) null else (err?.message ?: "Rootfs extraction failed."),
                )
            }
            return@withContext
        }

        val info = extractRes.getOrThrow()
        appendLog("[ubuntu] Extracted ${info.filesExtracted} files, ${info.symlinksCreated} symlinks, ${info.hardlinksCreated} hardlinks.")
        val defaultAapt2 = aapt2Override.trim().ifBlank {
            if (bundledAapt2HostPath(ctx.applicationInfo.nativeLibraryDir.orEmpty()).isNotEmpty()) {
                EmbeddedLinuxSpec.CONTAINER_BUNDLED_AAPT2
            } else ""
        }
        EmbeddedLinuxInstaller.applyFirstBootConfig(
            rootfsDir = rootfs,
            jvmMaxHeapMb = jvmMaxHeapMb,
            aapt2Path = defaultAapt2,
        ).onFailure { err ->
            appendLog("[warn] First-boot config warning: ${err.message}")
        }
        ensureAapt2Mountpoint(rootfs)
        tmp.setReadable(true, false)
        tmp.setWritable(true, false)
        tmp.setExecutable(true, false)
        // Free disk space once the verified tarball is cleanly extracted.
        runCatching { archive.delete() }
        refresh()
        updateState {
            it.copy(
                installing = false,
                installPhase = "",
                statusMessage = "Ubuntu Base 24.04 ready! Tap 'Install JDK 21 + Gradle' next.",
                errorMessage = null,
            )
        }
    }

    suspend fun installToolchain(includeNdk: Boolean) = withContext(Dispatchers.IO) {
        val label = if (includeNdk) "JDK 21 + Gradle + NDK (C/C++)" else "JDK 21 + Gradle"
        appendLog("[ubuntu] Installing $label via apt-get…")
        val script = EmbeddedLinuxSpec.buildToolchainInstallScript(includeNdk = includeNdk)
        runRawScript(
            label = "Install $label",
            script = script,
            projectRoot = "",
            sdkDir = "",
            includeSdcard = false,
            workDir = "/root",
        )
        refresh()
    }

    suspend fun installAndroidSdk(
        platformPackage: String = EmbeddedLinuxSpec.DEFAULT_ANDROID_PLATFORM,
        buildToolsPackage: String = EmbeddedLinuxSpec.DEFAULT_BUILD_TOOLS,
    ) = withContext(Dispatchers.IO) {
        val ctx = context ?: run {
            updateState { it.copy(errorMessage = "Android context unavailable.") }
            return@withContext
        }
        val rootfs = rootfsDir(ctx)
        val tmp = tmpDir(ctx).apply { mkdirs() }
        val sdkMgrFile = File(rootfs, "opt/android-sdk/cmdline-tools/latest/bin/sdkmanager")
        val cmdlineZip = File(tmp, "cmdline-tools.zip")
        val cmdlinePart = File(tmp, "cmdline-tools.zip.part")

        // Pre-download Google's command-line tools on the Android host JVM (uses Android's trust store —
        // immune to PRoot curl exit 77 — with HTTP Range resume and live progress).
        if (!sdkMgrFile.isFile) {
            cancelInstallFlag.set(false)
            updateState {
                it.copy(
                    installing = true,
                    installPhase = "Connecting to Google SDK mirror…",
                    downloadedBytes = cmdlinePart.takeIf { f -> f.isFile }?.length() ?: 0L,
                    totalBytes = -1L,
                    buildHints = emptyList(),
                    statusMessage = null,
                    errorMessage = null,
                )
            }
            appendLog("[sdk] Downloading Android command-line tools via Android host (resumable HTTPS)…")
            val dlRes = EmbeddedLinuxInstaller.downloadWithResume(
                url = EmbeddedLinuxSpec.CMDLINE_TOOLS_URL,
                expectedSha256 = "",
                destFile = cmdlineZip,
                partFile = cmdlinePart,
                isCancelled = { cancelInstallFlag.get() },
                onProgress = { p ->
                    val phaseLabel = when (p.phase) {
                        EmbeddedLinuxInstaller.DownloadPhase.CONNECTING -> "Connecting to Google SDK mirror…"
                        EmbeddedLinuxInstaller.DownloadPhase.DOWNLOADING -> {
                            val resumeNote = if (p.resumedFromBytes > 0L) " (resumed)" else ""
                            "Downloading Android SDK tools$resumeNote…"
                        }
                        EmbeddedLinuxInstaller.DownloadPhase.VERIFYING -> "Finalizing SDK tools archive…"
                        EmbeddedLinuxInstaller.DownloadPhase.DONE -> "SDK tools download ready."
                    }
                    updateState { cur ->
                        cur.copy(
                            installPhase = phaseLabel,
                            downloadedBytes = p.bytesDownloaded,
                            totalBytes = p.totalBytes,
                        )
                    }
                },
            )
            updateState { it.copy(installing = false, installPhase = "") }
            if (dlRes.isFailure) {
                val err = dlRes.exceptionOrNull()
                val cancelled = err is EmbeddedLinuxInstaller.CancelledException
                appendLog(if (cancelled) "[sdk] Download cancelled (partial file kept for resume)." else "[error] ${err?.message}")
                updateState {
                    it.copy(
                        statusMessage = if (cancelled) "Cancelled — tap Install Android SDK again to resume." else null,
                        errorMessage = if (cancelled) null else (err?.message ?: "SDK tools download failed."),
                    )
                }
                return@withContext
            }
            appendLog("[sdk] Downloaded cmdline-tools.zip (${cmdlineZip.length() / (1024 * 1024)} MB).")
        }

        val aapt2Inside = if (bundledAapt2HostPath(ctx.applicationInfo.nativeLibraryDir.orEmpty()).isNotEmpty()) {
            EmbeddedLinuxSpec.CONTAINER_BUNDLED_AAPT2
        } else ""
        appendLog("[ubuntu] Installing Android SDK ($platformPackage, $buildToolsPackage) into /opt/android-sdk…")
        val script = EmbeddedLinuxSpec.buildSdkInstallScript(
            platformPackage = platformPackage,
            buildToolsPackage = buildToolsPackage,
            includePlatformTools = true,
            aapt2Path = aapt2Inside,
        )
        val exitCode = runRawScript(
            label = "Install Android SDK ($platformPackage)",
            script = script,
            projectRoot = "",
            sdkDir = "",
            includeSdcard = false,
            workDir = "/root",
        )
        if (exitCode == 0) {
            runCatching { cmdlineZip.delete() }
        }
        refresh()
    }

    suspend fun repairCaCerts() = withContext(Dispatchers.IO) {
        appendLog("[ubuntu] Repairing SSL CA certificates inside Ubuntu…")
        runRawScript(
            label = "Repair SSL CA certificates",
            script = EmbeddedLinuxSpec.buildCaCertRepairScript(),
            projectRoot = "",
            sdkDir = "",
            includeSdcard = false,
            workDir = "/root",
        )
        refresh()
    }

    suspend fun repairDpkg() = withContext(Dispatchers.IO) {
        appendLog("[ubuntu] Repairing half-configured dpkg packages inside Ubuntu…")
        runRawScript(
            label = "Repair Ubuntu dpkg state",
            script = EmbeddedLinuxSpec.buildDpkgRepairScript(),
            projectRoot = "",
            sdkDir = "",
            includeSdcard = false,
            workDir = "/root",
        )
        refresh()
    }

    suspend fun runCommand(
        rawCommand: String,
        projectRoot: String,
        sdkDir: String,
        aapt2Override: String,
        useNoDaemon: Boolean,
        includeSdcard: Boolean,
    ) = withContext(Dispatchers.IO) {
        val cmd = rawCommand.trim()
        if (cmd.isEmpty()) return@withContext
        val ctx = context
        val hasBundledAapt2 = ctx != null && bundledAapt2HostPath(ctx.applicationInfo.nativeLibraryDir.orEmpty()).isNotEmpty()
        val effectiveAapt2 = aapt2Override.trim().ifBlank {
            if (hasBundledAapt2) EmbeddedLinuxSpec.CONTAINER_BUNDLED_AAPT2 else ""
        }
        val hasHostSdk = sdkDir.trim().let { it.isNotEmpty() && File(it).isDirectory }
        val hasContainerSdk = ctx != null && EmbeddedLinuxInstaller.inspectRootfs(rootfsDir(ctx)).hasAndroidSdk
        val containerSdkExport = if (hasHostSdk || hasContainerSdk) EmbeddedLinuxSpec.CONTAINER_ANDROID_SDK else ""
        val script = EmbeddedLinuxSpec.buildGradleCommandScript(
            rawCommand = cmd,
            useNoDaemon = useNoDaemon,
            sdkDir = containerSdkExport,
            aapt2Path = effectiveAapt2,
        )
        val exitCode = runRawScript(
            label = "$ $cmd",
            script = script,
            projectRoot = projectRoot,
            sdkDir = sdkDir,
            includeSdcard = includeSdcard,
            workDir = if (projectRoot.isNotBlank()) EmbeddedLinuxSpec.CONTAINER_WORKSPACE else "/root",
        )
        if (exitCode == 0 && projectRoot.isNotBlank()) {
            val found = EmbeddedLinuxInstaller.findBuiltArtifacts(File(projectRoot))
            if (found.isNotEmpty()) {
                updateState { it.copy(builtArtifacts = found, buildHints = emptyList(), statusMessage = "Build succeeded! ${found.size} artifact(s) ready.") }
            }
        }
        refresh(projectRoot)
    }

    suspend fun setJvmHeap(heapMb: Int) = withContext(Dispatchers.IO) {
        val clamped = heapMb.coerceIn(512, 4096)
        lastHeapMb = clamped
        val ctx = context
        if (ctx != null) {
            val rootfs = rootfsDir(ctx)
            if (EmbeddedLinuxInstaller.inspectRootfs(rootfs).installed) {
                val aapt2Inside = if (bundledAapt2HostPath(ctx.applicationInfo.nativeLibraryDir.orEmpty()).isNotEmpty()) {
                    EmbeddedLinuxSpec.CONTAINER_BUNDLED_AAPT2
                } else ""
                EmbeddedLinuxInstaller.applyFirstBootConfig(rootfs, jvmMaxHeapMb = clamped, aapt2Path = aapt2Inside)
            }
        }
        updateState { it.copy(jvmHeapMb = clamped, statusMessage = "Updated Gradle JVM heap to -Xmx${clamped}m.") }
    }

    suspend fun cleanGradleCache() = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext
        val rootfs = rootfsDir(ctx)
        val freed = EmbeddedLinuxInstaller.cleanGradleCache(rootfs)
        val freedMb = ((freed * 10L) / (1024L * 1024L)) / 10.0
        appendLog("[ubuntu] Cleaned Gradle cache (freed $freedMb MB).")
        refresh()
        updateState { it.copy(statusMessage = "Cleaned Gradle cache (freed $freedMb MB).") }
    }

    suspend fun repairDns() = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext
        val rootfs = rootfsDir(ctx)
        val aapt2Inside = if (bundledAapt2HostPath(ctx.applicationInfo.nativeLibraryDir.orEmpty()).isNotEmpty()) {
            EmbeddedLinuxSpec.CONTAINER_BUNDLED_AAPT2
        } else ""
        val res = EmbeddedLinuxInstaller.applyFirstBootConfig(rootfs, jvmMaxHeapMb = lastHeapMb, aapt2Path = aapt2Inside)
        if (res.isSuccess) {
            appendLog("[ubuntu] Repaired /etc/resolv.conf, /etc/hosts & gradle.properties.")
            updateState { it.copy(statusMessage = "Repaired Ubuntu DNS (8.8.8.8 / 1.1.1.1) & Gradle properties.", errorMessage = null) }
        } else {
            updateState { it.copy(errorMessage = "DNS repair failed: ${res.exceptionOrNull()?.message}") }
        }
    }

    fun openInteractiveShell(
        projectRoot: String,
        sdkDir: String,
        onOutput: (String) -> Unit,
    ): InteractiveShellHandle? {
        val ctx = context ?: return null
        val nativeLibDir = ctx.applicationInfo.nativeLibraryDir.orEmpty()
        val bins = EmbeddedLinuxSpec.checkBinaries(nativeLibDir) { path ->
            val f = File(path)
            f.isFile && f.canExecute()
        }
        if (!bins.ready) {
            onOutput("[ubuntu] ${bins.summary()}\r\n")
            return null
        }
        val rootfs = rootfsDir(ctx)
        val status = EmbeddedLinuxInstaller.inspectRootfs(rootfs)
        if (!status.installed) {
            onOutput("[ubuntu] Install Ubuntu 24.04 from Gradle / Cloud → Inbuilt Ubuntu first.\r\n")
            return null
        }
        val tmp = tmpDir(ctx).apply { mkdirs() }
        val shell = EmbeddedLinuxInstaller.preferredGuestShell(rootfs)
        val validProject = projectRoot.trim().takeIf { it.isNotEmpty() && File(it).isDirectory }.orEmpty()
        val validSdk = sdkDir.trim().takeIf { it.isNotEmpty() && File(it).isDirectory }.orEmpty()
        val aapt2Host = bundledAapt2HostPath(nativeLibDir)
        if (aapt2Host.isNotEmpty()) ensureAapt2Mountpoint(rootfs)
        val androidHomeEnv = if (validSdk.isNotEmpty() || status.hasAndroidSdk) EmbeddedLinuxSpec.CONTAINER_ANDROID_SDK else ""

        val argv = EmbeddedLinuxSpec.buildProotArgs(
            nativeLibDir = nativeLibDir,
            rootfsDir = rootfs.absolutePath,
            tmpDir = tmp.absolutePath,
            command = listOf(shell, "-l"),
            projectRoot = validProject,
            sdkDir = validSdk,
            bundledAapt2HostPath = aapt2Host,
            includeSdcard = true,
            workDir = if (validProject.isNotEmpty()) EmbeddedLinuxSpec.CONTAINER_WORKSPACE else "/root",
        )
        val env = EmbeddedLinuxSpec.buildProotEnv(
            nativeLibDir = nativeLibDir,
            tmpDir = tmp.absolutePath,
            javaHome = status.javaHome,
            androidHome = androidHomeEnv,
        )
        val envArray = env.entries.map { (k, v) -> "$k=$v" }.toTypedArray()
        return NativePty.openCommandPty(
            command = argv.first(),
            args = argv.toTypedArray(),
            env = envArray,
            workDir = tmp,
            onOutput = onOutput,
        )
    }

    private fun runRawScript(
        label: String,
        script: String,
        projectRoot: String,
        sdkDir: String,
        includeSdcard: Boolean,
        workDir: String,
    ): Int? {
        val ctx = context ?: run {
            updateState { it.copy(errorMessage = "Android context unavailable.") }
            return null
        }
        val nativeLibDir = ctx.applicationInfo.nativeLibraryDir.orEmpty()
        val bins = EmbeddedLinuxSpec.checkBinaries(nativeLibDir) { path ->
            val f = File(path)
            f.isFile && f.canExecute()
        }
        if (!bins.ready) {
            updateState { it.copy(errorMessage = bins.summary()) }
            return null
        }
        val rootfs = rootfsDir(ctx)
        val status = EmbeddedLinuxInstaller.inspectRootfs(rootfs)
        if (!status.installed) {
            updateState { it.copy(errorMessage = "Install Ubuntu Base 24.04 first before running commands.") }
            return null
        }
        val tmp = tmpDir(ctx).apply { mkdirs() }
        val shell = EmbeddedLinuxInstaller.preferredGuestShell(rootfs)
        val validProject = projectRoot.trim().takeIf { it.isNotEmpty() && File(it).isDirectory }.orEmpty()
        val validSdk = sdkDir.trim().takeIf { it.isNotEmpty() && File(it).isDirectory }.orEmpty()
        val aapt2Host = bundledAapt2HostPath(nativeLibDir)
        if (aapt2Host.isNotEmpty()) ensureAapt2Mountpoint(rootfs)

        val argv = EmbeddedLinuxSpec.buildProotArgs(
            nativeLibDir = nativeLibDir,
            rootfsDir = rootfs.absolutePath,
            tmpDir = tmp.absolutePath,
            command = listOf(shell, "-lc", script),
            projectRoot = validProject,
            sdkDir = validSdk,
            bundledAapt2HostPath = aapt2Host,
            includeSdcard = includeSdcard,
            workDir = if (validProject.isNotEmpty()) workDir else "/root",
        )
        val env = EmbeddedLinuxSpec.buildProotEnv(
            nativeLibDir = nativeLibDir,
            tmpDir = tmp.absolutePath,
            javaHome = status.javaHome,
            androidHome = if (validSdk.isNotEmpty() || status.hasAndroidSdk) EmbeddedLinuxSpec.CONTAINER_ANDROID_SDK else "",
        )

        updateState {
            it.copy(
                running = true,
                lastExitCode = null,
                statusMessage = "Running inside inbuilt Ubuntu…",
                errorMessage = null,
            )
        }
        appendLog(label)

        val result = runCatching {
            val pb = ProcessBuilder(argv)
                .directory(tmp)
                .redirectErrorStream(true)
            pb.environment().putAll(env)
            val proc = pb.start()
            activeProcess = proc
            BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    appendLog(line)
                }
            }
            proc.waitFor()
        }
        activeProcess = null
        val exitCode = result.getOrNull()
        val errMsg = result.exceptionOrNull()?.message
        appendLog(if (errMsg != null) "[error] $errMsg" else "[exit $exitCode]")
        val hints = if (errMsg != null || (exitCode != null && exitCode != 0)) {
            synchronized(currentOutputBuffer) { EmbeddedLinuxDiagnostics.diagnose(currentOutputBuffer) }
                .map { EmbeddedBuildHintUi(it.id, it.title, it.detail, it.action.name, it.apiLevel) }
        } else {
            emptyList()
        }
        updateState {
            it.copy(
                running = false,
                lastExitCode = exitCode,
                buildHints = hints,
                statusMessage = if (errMsg == null && exitCode == 0) "Finished successfully (exit 0)." else null,
                errorMessage = when {
                    errMsg != null -> errMsg
                    exitCode != null && exitCode != 0 -> "Command exited with code $exitCode."
                    else -> null
                },
            )
        }
        return exitCode
    }

    fun cancelInstall() {
        cancelInstallFlag.set(true)
    }

    fun stopProcess() {
        runCatching { activeProcess?.destroyForcibly() }
        activeProcess = null
        updateState { it.copy(running = false) }
    }

    suspend fun uninstall() = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext
        cancelInstallFlag.set(true)
        stopProcess()
        val base = linuxBaseDir(ctx)
        if (base.exists()) {
            makeWritableRecursively(base)
            base.deleteRecursively()
        }
        refresh()
        updateState {
            it.copy(
                output = emptyList(),
                lastExitCode = null,
                downloadedBytes = 0L,
                totalBytes = -1L,
                statusMessage = "Inbuilt Ubuntu environment removed.",
                errorMessage = null,
            )
        }
    }

    fun clearOutput() {
        synchronized(currentOutputBuffer) { currentOutputBuffer.clear() }
        updateState { it.copy(output = emptyList(), buildHints = emptyList(), lastExitCode = null) }
    }

    private fun appendLog(line: String) {
        synchronized(currentOutputBuffer) {
            currentOutputBuffer.add(line)
            if (currentOutputBuffer.size > 500) {
                currentOutputBuffer.subList(0, currentOutputBuffer.size - 500).clear()
            }
        }
        updateState { cur -> cur.copy(output = (cur.output + line).takeLast(500)) }
    }

    private fun makeWritableRecursively(dir: File) {
        runCatching { dir.setWritable(true) }
        val children = dir.listFiles() ?: return
        for (c in children) {
            if (java.nio.file.Files.isSymbolicLink(c.toPath())) {
                runCatching { java.nio.file.Files.deleteIfExists(c.toPath()) }
            } else if (c.isDirectory) {
                makeWritableRecursively(c)
            } else {
                runCatching { c.setWritable(true) }
            }
        }
    }
}
