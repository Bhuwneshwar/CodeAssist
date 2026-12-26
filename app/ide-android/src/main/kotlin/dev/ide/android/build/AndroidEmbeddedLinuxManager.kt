package dev.ide.android.build

import android.content.Context
import dev.ide.core.build.EmbeddedLinuxInstaller
import dev.ide.core.build.EmbeddedLinuxSpec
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

    private fun linuxBaseDir(ctx: Context): File = File(ctx.filesDir, "linux")
    private fun rootfsDir(ctx: Context): File = File(linuxBaseDir(ctx), "ubuntu-arm64")
    private fun tmpDir(ctx: Context): File = File(linuxBaseDir(ctx), "tmp")
    private fun archiveFile(ctx: Context): File = File(linuxBaseDir(ctx), EmbeddedLinuxInstaller.DEFAULT_ARCHIVE_NAME)
    private fun partFile(ctx: Context): File = File(linuxBaseDir(ctx), "${EmbeddedLinuxInstaller.DEFAULT_ARCHIVE_NAME}.part")

    suspend fun refresh() = withContext(Dispatchers.IO) {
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
        val bins = EmbeddedLinuxSpec.checkBinaries(ctx.applicationInfo.nativeLibraryDir.orEmpty()) { path ->
            val f = File(path)
            f.isFile && f.canExecute()
        }
        val rootfs = EmbeddedLinuxInstaller.inspectRootfs(rootfsDir(ctx))
        val partBytes = partFile(ctx).takeIf { it.isFile }?.length() ?: 0L
        updateState { cur ->
            cur.copy(
                prootReady = bins.ready,
                prootSummary = bins.summary(),
                rootfsInstalled = rootfs.installed,
                rootfsSummary = rootfs.summary(),
                releaseName = rootfs.releaseName,
                hasJava = rootfs.hasJava,
                javaHome = rootfs.javaHome,
                hasGradle = rootfs.hasGradle,
                hasNdk = rootfs.hasNdk,
                partialDownloadBytes = partBytes,
            )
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
        EmbeddedLinuxInstaller.applyFirstBootConfig(
            rootfsDir = rootfs,
            jvmMaxHeapMb = jvmMaxHeapMb,
            aapt2Path = aapt2Override,
        ).onFailure { err ->
            appendLog("[warn] First-boot config warning: ${err.message}")
        }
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
        val hasHostSdk = sdkDir.trim().let { it.isNotEmpty() && File(it).isDirectory }
        val script = EmbeddedLinuxSpec.buildGradleCommandScript(
            rawCommand = cmd,
            useNoDaemon = useNoDaemon,
            sdkDir = if (hasHostSdk) EmbeddedLinuxSpec.CONTAINER_ANDROID_SDK else "",
            aapt2Path = aapt2Override,
        )
        runRawScript(
            label = "$ $cmd",
            script = script,
            projectRoot = projectRoot,
            sdkDir = sdkDir,
            includeSdcard = includeSdcard,
            workDir = if (projectRoot.isNotBlank()) EmbeddedLinuxSpec.CONTAINER_WORKSPACE else "/root",
        )
    }

    private fun runRawScript(
        label: String,
        script: String,
        projectRoot: String,
        sdkDir: String,
        includeSdcard: Boolean,
        workDir: String,
    ) {
        val ctx = context ?: run {
            updateState { it.copy(errorMessage = "Android context unavailable.") }
            return
        }
        val nativeLibDir = ctx.applicationInfo.nativeLibraryDir.orEmpty()
        val bins = EmbeddedLinuxSpec.checkBinaries(nativeLibDir) { path ->
            val f = File(path)
            f.isFile && f.canExecute()
        }
        if (!bins.ready) {
            updateState { it.copy(errorMessage = bins.summary()) }
            return
        }
        val rootfs = rootfsDir(ctx)
        val status = EmbeddedLinuxInstaller.inspectRootfs(rootfs)
        if (!status.installed) {
            updateState { it.copy(errorMessage = "Install Ubuntu Base 24.04 first before running commands.") }
            return
        }
        val tmp = tmpDir(ctx).apply { mkdirs() }
        val shell = EmbeddedLinuxInstaller.preferredGuestShell(rootfs)
        val validProject = projectRoot.trim().takeIf { it.isNotEmpty() && File(it).isDirectory }.orEmpty()
        val validSdk = sdkDir.trim().takeIf { it.isNotEmpty() && File(it).isDirectory }.orEmpty()

        val argv = EmbeddedLinuxSpec.buildProotArgs(
            nativeLibDir = nativeLibDir,
            rootfsDir = rootfs.absolutePath,
            tmpDir = tmp.absolutePath,
            command = listOf(shell, "-lc", script),
            projectRoot = validProject,
            sdkDir = validSdk,
            includeSdcard = includeSdcard,
            workDir = if (validProject.isNotEmpty()) workDir else "/root",
        )
        val env = EmbeddedLinuxSpec.buildProotEnv(
            nativeLibDir = nativeLibDir,
            tmpDir = tmp.absolutePath,
            javaHome = status.javaHome,
            androidHome = if (validSdk.isNotEmpty()) EmbeddedLinuxSpec.CONTAINER_ANDROID_SDK else "",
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
        updateState {
            it.copy(
                running = false,
                lastExitCode = exitCode,
                statusMessage = when {
                    errMsg != null -> null
                    exitCode == 0 -> "Finished successfully (exit 0)."
                    else -> "Command exited with code $exitCode."
                },
                errorMessage = errMsg,
            )
        }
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
        updateState { it.copy(output = emptyList(), lastExitCode = null) }
    }

    private fun appendLog(line: String) {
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
