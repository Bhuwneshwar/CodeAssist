package dev.ide.core.build

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.GZIPInputStream

/**
 * Pure-JVM resumable downloader, POSIX/GNU/PAX `tar.gz` extractor (preserving symlinks, modes, and
 * merged-`/usr` layouts safely inside the rootfs), first-boot configurator, and status inspector for
 * Androm Studio's inbuilt **Ubuntu ARM64 (PRoot)** environment.
 *
 * Uses only standard JDK APIs (zero extra runtime dependencies).
 */
object EmbeddedLinuxInstaller {

    const val READY_MARKER_FILE = ".androm-ubuntu-ready"
    const val DEFAULT_ARCHIVE_NAME = "ubuntu-base-24.04.5-base-arm64.tar.gz"
    private const val TAR_BLOCK = 512
    private const val IO_BUFFER_BYTES = 64 * 1024
    private const val PROGRESS_INTERVAL_MS = 150L
    private const val MAX_SYMLINK_DEPTH = 16

    enum class DownloadPhase {
        CONNECTING,
        DOWNLOADING,
        VERIFYING,
        DONE,
    }

    data class DownloadProgress(
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val resumedFromBytes: Long,
        val bytesPerSecond: Long,
        val phase: DownloadPhase,
    )

    data class ExtractProgress(
        val entriesExtracted: Int,
        val bytesWritten: Long,
        val currentEntry: String,
    )

    data class ExtractResult(
        val rootfsDir: File,
        val filesExtracted: Int,
        val directoriesCreated: Int,
        val symlinksCreated: Int,
        val hardlinksCreated: Int,
        val skippedSpecialEntries: Int,
        val bytesWritten: Long,
    )

    data class RootfsStatus(
        val installed: Boolean,
        val releaseName: String = "",
        val sha256: String = "",
        val hasShell: Boolean = false,
        val hasApt: Boolean = false,
        val javaHome: String = "",
        val hasJava: Boolean = false,
        val hasGradle: Boolean = false,
        val hasNdk: Boolean = false,
        val hasAndroidSdk: Boolean = false,
        val installedPlatforms: List<String> = emptyList(),
    ) {
        val toolchainReady: Boolean get() = installed && hasJava && hasGradle

        fun summary(): String = when {
            !installed -> "Ubuntu rootfs not installed."
            toolchainReady && hasAndroidSdk -> {
                val plats = if (installedPlatforms.isNotEmpty()) " (${installedPlatforms.joinToString(",")})" else ""
                val ndk = if (hasNdk) " + NDK" else ""
                "Ubuntu ready • JDK + Gradle + SDK$plats$ndk."
            }
            toolchainReady && hasNdk -> "Ubuntu ready • JDK + Gradle + NDK installed."
            toolchainReady -> "Ubuntu ready • JDK + Gradle installed (tap 'Install SDK 36' for offline SDK)."
            hasJava -> "Ubuntu ready • JDK installed, Gradle missing."
            else -> "Ubuntu rootfs ready • tap 'Install JDK 21 + Gradle'."
        }
    }

    class CancelledException(message: String = "Operation cancelled.") : RuntimeException(message)

    /**
     * Download [url] into [destFile] using [partFile] for HTTP `Range` resume, verifying SHA-256 against
     * [expectedSha256] (if non-blank). Preserves [partFile] on cancellation or transient I/O errors so the
     * next call resumes; deletes [partFile] on checksum mismatch.
     */
    fun downloadWithResume(
        url: String,
        expectedSha256: String,
        destFile: File,
        partFile: File = File(destFile.parentFile ?: File("."), "${destFile.name}.part"),
        isCancelled: () -> Boolean = { false },
        onProgress: (DownloadProgress) -> Unit = {},
        connectTimeoutMs: Int = 20_000,
        readTimeoutMs: Int = 30_000,
        maxRedirects: Int = 5,
    ): Result<File> = runCatching {
        val expected = expectedSha256.trim().lowercase()
        destFile.parentFile?.mkdirs()
        partFile.parentFile?.mkdirs()

        if (destFile.isFile && (expected.isEmpty() || sha256Hex(destFile) == expected)) {
            val size = destFile.length()
            onProgress(DownloadProgress(size, size, size, 0L, DownloadPhase.DONE))
            return@runCatching destFile
        }

        if (isCancelled()) throw CancelledException()
        onProgress(DownloadProgress(partFile.takeIf { it.isFile }?.length() ?: 0L, -1L, 0L, 0L, DownloadPhase.CONNECTING))

        var retriedFromZero = false
        while (true) {
            val existing = if (partFile.isFile) partFile.length() else 0L
            val conn = openWithRedirects(
                startUrl = url,
                rangeStart = existing,
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = readTimeoutMs,
                maxRedirects = maxRedirects,
            )
            try {
                val code = conn.responseCode
                if (code == 416 && existing > 0L) {
                    // Already complete or stale partial file longer than remote content.
                    conn.disconnect()
                    if (expected.isEmpty() || sha256Hex(partFile) == expected) {
                        moveAtomically(partFile, destFile)
                        val size = destFile.length()
                        onProgress(DownloadProgress(size, size, existing, 0L, DownloadPhase.DONE))
                        return@runCatching destFile
                    }
                    if (!retriedFromZero) {
                        partFile.delete()
                        retriedFromZero = true
                        continue
                    }
                    throw IOException("HTTP 416 Range Not Satisfiable and existing partial file failed SHA-256.")
                }

                val resuming = code == HttpURLConnection.HTTP_PARTIAL && existing > 0L
                if (code != HttpURLConnection.HTTP_OK && !resuming) {
                    if (code == HttpURLConnection.HTTP_PARTIAL && existing == 0L) {
                        // Treat unexpected 206 from offset 0 as fresh write.
                    } else {
                        throw IOException("HTTP $code while downloading Ubuntu rootfs from $url")
                    }
                }

                val resumedFrom = if (resuming) existing else 0L
                val contentLength = conn.contentLengthLong
                val totalBytes = parseContentRangeTotal(conn.getHeaderField("Content-Range"))
                    ?: if (contentLength >= 0L) resumedFrom + contentLength else -1L

                val startedAtNs = System.nanoTime()
                var downloaded = resumedFrom
                var lastReportMs = 0L
                val buffer = ByteArray(IO_BUFFER_BYTES)

                conn.inputStream.use { input ->
                    FileOutputStream(partFile, resuming).use { output ->
                        while (true) {
                            if (isCancelled()) throw CancelledException()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            downloaded += n
                            val nowMs = (System.nanoTime() - startedAtNs) / 1_000_000L
                            if (nowMs - lastReportMs >= PROGRESS_INTERVAL_MS) {
                                val delta = (downloaded - resumedFrom).coerceAtLeast(0L)
                                val bps = if (nowMs > 0L) (delta * 1000L) / nowMs else 0L
                                onProgress(DownloadProgress(downloaded, totalBytes, resumedFrom, bps, DownloadPhase.DOWNLOADING))
                                lastReportMs = nowMs
                            }
                        }
                        output.fd.sync()
                    }
                }

                if (isCancelled()) throw CancelledException()
                onProgress(DownloadProgress(downloaded, totalBytes.takeIf { it > 0L } ?: downloaded, resumedFrom, 0L, DownloadPhase.VERIFYING))

                if (expected.isNotEmpty()) {
                    val actual = sha256Hex(partFile)
                    if (actual != expected) {
                        partFile.delete()
                        throw IOException("SHA-256 mismatch: expected $expected, got $actual")
                    }
                }

                moveAtomically(partFile, destFile)
                val finalSize = destFile.length()
                onProgress(DownloadProgress(finalSize, finalSize, resumedFrom, 0L, DownloadPhase.DONE))
                return@runCatching destFile
            } finally {
                conn.disconnect()
            }
        }
        @Suppress("UNREACHABLE_CODE")
        throw IOException("Download loop terminated unexpectedly.")
    }

    /**
     * Extract a `.tar.gz` rootfs into [destDir], handling POSIX ustar headers, GNU LongName/LongLink (`L`/`K`),
     * PAX extended headers (`x`), symlinks (`2`), hardlinks (`1`), permissions, and merged-`/usr` layouts.
     * Writes [READY_MARKER_FILE] only after the entire archive extracts cleanly.
     */
    fun extractTarGz(
        archive: File,
        destDir: File,
        releaseName: String = EmbeddedLinuxSpec.ROOTFS_RELEASE_NAME,
        expectedSha256: String = "",
        isCancelled: () -> Boolean = { false },
        onProgress: (ExtractProgress) -> Unit = {},
    ): Result<ExtractResult> = runCatching {
        if (!archive.isFile) throw IOException("Archive not found: ${archive.absolutePath}")
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw IOException("Cannot create rootfs directory: ${destDir.absolutePath}")
        }
        val rootPath = destDir.toPath().toAbsolutePath().normalize()
        val header = ByteArray(TAR_BLOCK)
        val buffer = ByteArray(IO_BUFFER_BYTES)

        var pendingLongName: String? = null
        var pendingLongLink: String? = null
        var paxOverrides: Map<String, String> = emptyMap()

        var entries = 0
        var filesCount = 0
        var dirsCount = 0
        var symlinksCount = 0
        var hardlinksCount = 0
        var skippedSpecial = 0
        var bytesWritten = 0L
        var lastReportMs = 0L

        val deferredDirModes = ArrayList<Pair<Path, Int>>()
        val deferredHardlinks = ArrayList<Triple<String, String, Int>>()

        BufferedInputStream(archive.inputStream(), IO_BUFFER_BYTES).use { raw ->
            GZIPInputStream(raw, IO_BUFFER_BYTES).use { gz ->
                while (true) {
                    if (isCancelled()) throw CancelledException()
                    val got = readFullyOrEof(gz, header)
                    if (got == 0 || isAllZero(header)) break
                    if (got < TAR_BLOCK) throw EOFException("Truncated tar header ($got bytes).")

                    val typeFlag = header[156].toInt().toChar()
                    val rawSize = parseTarLong(header, 124, 12)
                    val mode = parseTarLong(header, 100, 8).toInt() and 0x1FF

                    if (typeFlag == 'L' || typeFlag == 'K') {
                        val text = readTarBytes(gz, rawSize).toString(StandardCharsets.UTF_8).trimEnd('\u0000', '\n')
                        skipTarPadding(gz, rawSize)
                        if (typeFlag == 'L') pendingLongName = text else pendingLongLink = text
                        continue
                    }
                    if (typeFlag == 'x' || typeFlag == 'g') {
                        val payload = readTarBytes(gz, rawSize)
                        skipTarPadding(gz, rawSize)
                        if (typeFlag == 'x') {
                            paxOverrides = parsePaxRecords(payload)
                        }
                        continue
                    }

                    val size = paxOverrides["size"]?.toLongOrNull() ?: rawSize
                    val rawName = paxOverrides["path"] ?: pendingLongName ?: parseUstarName(header)
                    val rawLink = paxOverrides["linkpath"] ?: pendingLongLink ?: parseAsciiZ(header, 157, 100)
                    pendingLongName = null
                    pendingLongLink = null
                    paxOverrides = emptyMap()

                    val relPath = normalizeGuestRelPath(rawName)
                    if (relPath.isEmpty()) {
                        skipBytesExact(gz, size)
                        skipTarPadding(gz, size)
                        continue
                    }

                    entries++
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastReportMs >= PROGRESS_INTERVAL_MS) {
                        onProgress(ExtractProgress(entries, bytesWritten, relPath))
                        lastReportMs = nowMs
                    }

                    val target = resolveGuestPath(rootPath, relPath, followFinalSymlink = false)

                    when (typeFlag) {
                        '5' -> {
                            ensureParentDirs(target)
                            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(target)) {
                                // Merged-/usr symlink already represents this directory; skip overwriting symlink.
                            } else {
                                Files.createDirectories(target)
                                dirsCount++
                                if (mode != 0) deferredDirModes += target to mode
                            }
                            skipBytesExact(gz, size)
                        }
                        '0', '\u0000' -> {
                            ensureParentDirs(target)
                            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                                Files.deleteIfExists(target)
                            }
                            Files.newOutputStream(target).use { out ->
                                var remaining = size
                                while (remaining > 0L) {
                                    if (isCancelled()) throw CancelledException()
                                    val want = minOf(remaining, buffer.size.toLong()).toInt()
                                    val read = gz.read(buffer, 0, want)
                                    if (read < 0) throw EOFException("Unexpected EOF inside tar entry $relPath")
                                    out.write(buffer, 0, read)
                                    remaining -= read
                                    bytesWritten += read
                                }
                            }
                            applyPosixMode(target, mode)
                            filesCount++
                        }
                        '2' -> {
                            ensureParentDirs(target)
                            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                                Files.deleteIfExists(target)
                            }
                            // Preserve symlink targets verbatim so PRoot resolves absolute guest links inside rootfs.
                            Files.createSymbolicLink(target, Paths.get(rawLink))
                            symlinksCount++
                            skipBytesExact(gz, size)
                        }
                        '1' -> {
                            skipBytesExact(gz, size)
                            val linkRel = normalizeGuestRelPath(rawLink)
                            if (linkRel.isNotEmpty()) {
                                val src = resolveGuestPath(rootPath, linkRel, followFinalSymlink = false)
                                if (Files.exists(src, LinkOption.NOFOLLOW_LINKS)) {
                                    if (createHardlinkOrCopy(src, target, mode)) hardlinksCount++
                                } else {
                                    deferredHardlinks += Triple(relPath, linkRel, mode)
                                }
                            }
                        }
                        '3', '4', '6' -> {
                            skippedSpecial++
                            skipBytesExact(gz, size)
                        }
                        else -> {
                            skippedSpecial++
                            skipBytesExact(gz, size)
                        }
                    }
                    skipTarPadding(gz, size)
                }
            }
        }

        // Resolve hardlinks whose target appeared later in the archive.
        for ((destRel, srcRel, mode) in deferredHardlinks) {
            val src = resolveGuestPath(rootPath, srcRel, followFinalSymlink = false)
            val dst = resolveGuestPath(rootPath, destRel, followFinalSymlink = false)
            if (Files.exists(src, LinkOption.NOFOLLOW_LINKS)) {
                if (createHardlinkOrCopy(src, dst, mode)) hardlinksCount++
            }
        }

        // Apply directory permissions deepest-first so restrictive dirs never block child extraction.
        val applied = HashSet<Path>()
        for ((dirPath, mode) in deferredDirModes.asReversed()) {
            if (applied.add(dirPath)) {
                applyPosixMode(dirPath, mode)
            }
        }

        // Ensure essential mountpoints exist inside the extracted rootfs.
        for (mp in listOf("dev", "proc", "sys", "tmp", "root", "etc", "workspace", "opt/android-sdk")) {
            Files.createDirectories(rootPath.resolve(mp))
        }

        val marker = Properties().apply {
            setProperty("release", releaseName)
            setProperty("sha256", expectedSha256)
            setProperty("files", filesCount.toString())
            setProperty("symlinks", symlinksCount.toString())
            setProperty("timestamp", System.currentTimeMillis().toString())
        }
        File(destDir, READY_MARKER_FILE).outputStream().use { marker.store(it, "Androm Studio embedded Ubuntu rootfs") }

        onProgress(ExtractProgress(entries, bytesWritten, "done"))
        ExtractResult(
            rootfsDir = destDir,
            filesExtracted = filesCount,
            directoriesCreated = dirsCount,
            symlinksCreated = symlinksCount,
            hardlinksCreated = hardlinksCount,
            skippedSpecialEntries = skippedSpecial,
            bytesWritten = bytesWritten,
        )
    }

    /**
     * Write DNS, localhost hosts entry, and mobile-tuned Gradle properties directly inside [rootfsDir] so
     * `apt-get` and `./gradlew` work immediately without needing a preliminary PRoot shell invocation.
     */
    fun applyFirstBootConfig(
        rootfsDir: File,
        jvmMaxHeapMb: Int = EmbeddedLinuxSpec.DEFAULT_JVM_MAX_HEAP_MB,
        aapt2Path: String = "",
    ): Result<Unit> = runCatching {
        val etcDir = File(rootfsDir, "etc").apply { mkdirs() }
        val resolv = File(etcDir, "resolv.conf")
        if (Files.isSymbolicLink(resolv.toPath())) Files.deleteIfExists(resolv.toPath())
        resolv.writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\n", StandardCharsets.UTF_8)

        val hosts = File(etcDir, "hosts")
        val existingHosts = if (hosts.isFile) hosts.readText(StandardCharsets.UTF_8) else ""
        if (!existingHosts.contains("localhost")) {
            hosts.writeText(
                buildString {
                    append(existingHosts)
                    if (existingHosts.isNotEmpty() && !existingHosts.endsWith('\n')) append('\n')
                    append("127.0.0.1 localhost\n")
                },
                StandardCharsets.UTF_8,
            )
        }

        val tmpDir = File(rootfsDir, "tmp").apply { mkdirs() }
        applyPosixMode(tmpDir.toPath(), 0b111_111_111)

        val gradleDir = File(rootfsDir, "root/.gradle").apply { mkdirs() }
        val heap = jvmMaxHeapMb.coerceIn(512, 4096)
        File(gradleDir, "gradle.properties").writeText(
            buildString {
                append("org.gradle.daemon=false\n")
                append("org.gradle.jvmargs=-Xmx").append(heap).append("m -Dfile.encoding=UTF-8\n")
                append("org.gradle.parallel=false\n")
                append("android.useAndroidX=true\n")
                if (aapt2Path.isNotBlank()) {
                    append("android.aapt2FromMavenOverride=").append(aapt2Path.trim()).append('\n')
                }
            },
            StandardCharsets.UTF_8,
        )
    }

    /** Compute symlink-safe disk usage across the embedded rootfs, Gradle cache, and container SDK. */
    fun diskUsage(rootfsDir: File): EmbeddedLinuxDiagnostics.DiskUsage = EmbeddedLinuxDiagnostics.DiskUsage(
        rootfsBytes = EmbeddedLinuxDiagnostics.computeDirSizeBytes(rootfsDir),
        gradleCacheBytes = EmbeddedLinuxDiagnostics.computeDirSizeBytes(File(rootfsDir, "root/.gradle/caches")) +
            EmbeddedLinuxDiagnostics.computeDirSizeBytes(File(rootfsDir, "root/.gradle/daemon")),
        sdkBytes = EmbeddedLinuxDiagnostics.computeDirSizeBytes(File(rootfsDir, "opt/android-sdk")),
    )

    /** Remove downloaded Gradle caches and daemon logs while keeping Ubuntu, JDK, and SDK intact. */
    fun cleanGradleCache(rootfsDir: File): Long {
        val targets = listOf(
            File(rootfsDir, "root/.gradle/caches"),
            File(rootfsDir, "root/.gradle/daemon"),
            File(rootfsDir, "root/.gradle/wrapper/dists"),
        )
        var freed = 0L
        for (t in targets) {
            if (t.exists()) {
                freed += EmbeddedLinuxDiagnostics.computeDirSizeBytes(t)
                t.deleteRecursively()
            }
        }
        return freed
    }

    /** Inspect an extracted rootfs directory without spawning PRoot. */
    fun inspectRootfs(rootfsDir: File): RootfsStatus {
        val markerFile = File(rootfsDir, READY_MARKER_FILE)
        if (!rootfsDir.isDirectory || !markerFile.isFile) {
            return RootfsStatus(installed = false)
        }
        val props = Properties()
        runCatching { markerFile.inputStream().use { props.load(it) } }
        val rootPath = rootfsDir.toPath().toAbsolutePath().normalize()

        fun existsGuest(rel: String): Boolean = runCatching {
            val p = resolveGuestPath(rootPath, rel, followFinalSymlink = true)
            Files.isRegularFile(p) || Files.isSymbolicLink(p)
        }.getOrDefault(false)

        val hasShell = existsGuest("usr/bin/bash") || existsGuest("bin/bash") ||
            existsGuest("usr/bin/sh") || existsGuest("bin/sh")
        val hasApt = existsGuest("usr/bin/apt-get")
        val hasGradle = existsGuest("usr/bin/gradle") || existsGuest("usr/local/bin/gradle")
        val hasNdk = existsGuest("usr/bin/clang") && existsGuest("usr/bin/cmake")

        val javaHome = detectGuestJavaHome(rootfsDir, rootPath)
        val hasJava = javaHome.isNotEmpty() || existsGuest("usr/bin/java")

        val platformsDir = runCatching {
            resolveGuestPath(rootPath, "opt/android-sdk/platforms", followFinalSymlink = true).toFile()
        }.getOrNull()
        val installedPlatforms = platformsDir?.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("android-") }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()
        val hasSdkManager = existsGuest("opt/android-sdk/cmdline-tools/latest/bin/sdkmanager")
        val hasAndroidSdk = installedPlatforms.isNotEmpty() || hasSdkManager

        return RootfsStatus(
            installed = hasShell,
            releaseName = props.getProperty("release").orEmpty(),
            sha256 = props.getProperty("sha256").orEmpty(),
            hasShell = hasShell,
            hasApt = hasApt,
            javaHome = javaHome,
            hasJava = hasJava,
            hasGradle = hasGradle,
            hasNdk = hasNdk,
            hasAndroidSdk = hasAndroidSdk,
            installedPlatforms = installedPlatforms,
        )
    }

    /**
     * Scan [projectRoot] for built `.apk` / `.aab` artifacts produced by Gradle inside `build/outputs/`,
     * newest-first, skipping `.git`, `.gradle`, and nested `intermediates` directories.
     */
    fun findBuiltArtifacts(projectRoot: File, maxResults: Int = 20): List<String> {
        if (!projectRoot.isDirectory) return emptyList()
        val skipDirs = setOf(".git", ".gradle", "intermediates", "tmp", "generated", "node_modules")
        val found = ArrayList<Pair<Long, String>>()
        fun walk(dir: File, depth: Int) {
            if (depth > 8) return
            val children = dir.listFiles() ?: return
            for (c in children) {
                if (c.isDirectory) {
                    if (c.name !in skipDirs) walk(c, depth + 1)
                } else if (c.isFile) {
                    val lower = c.name.lowercase()
                    val path = c.absolutePath.replace('\\', '/')
                    if ((lower.endsWith(".apk") || lower.endsWith(".aab")) && path.contains("/build/outputs/")) {
                        found += c.lastModified() to c.absolutePath
                    }
                }
            }
        }
        walk(projectRoot, 0)
        return found.sortedByDescending { it.first }.take(maxResults).map { it.second }
    }

    /** Resolve the preferred guest shell (`/bin/bash` if installed, else `/bin/sh`). */
    fun preferredGuestShell(rootfsDir: File): String {
        val rootPath = rootfsDir.toPath().toAbsolutePath().normalize()
        val hasBash = runCatching {
            Files.isRegularFile(resolveGuestPath(rootPath, "usr/bin/bash", followFinalSymlink = true)) ||
                Files.isRegularFile(resolveGuestPath(rootPath, "bin/bash", followFinalSymlink = true))
        }.getOrDefault(false)
        return if (hasBash) "/bin/bash" else "/bin/sh"
    }

    /** Locate container `JAVA_HOME` (preferring OpenJDK 21 arm64). */
    private fun detectGuestJavaHome(rootfsDir: File, rootPath: Path): String {
        val preferred = "usr/lib/jvm/java-21-openjdk-arm64"
        if (runCatching { Files.isRegularFile(resolveGuestPath(rootPath, "$preferred/bin/java", followFinalSymlink = true)) }.getOrDefault(false)) {
            return "/$preferred"
        }
        val jvmDir = runCatching { resolveGuestPath(rootPath, "usr/lib/jvm", followFinalSymlink = true).toFile() }.getOrNull()
        val children = jvmDir?.listFiles().orEmpty().sortedBy { it.name }
        for (child in children) {
            if (!child.isDirectory) continue
            if (File(child, "bin/java").isFile) {
                return "/usr/lib/jvm/${child.name}"
            }
        }
        return ""
    }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(IO_BUFFER_BYTES)
        file.inputStream().use { inp ->
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun openWithRedirects(
        startUrl: String,
        rangeStart: Long,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        maxRedirects: Int,
    ): HttpURLConnection {
        var current = startUrl
        repeat(maxRedirects + 1) {
            val uri = URI(current)
            val scheme = uri.scheme?.lowercase()
            require(scheme == "http" || scheme == "https") { "Unsupported URL scheme: $scheme" }
            val conn = (uri.toURL().openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", "AndromStudio-EmbeddedLinux/1.0")
                if (rangeStart > 0L) {
                    setRequestProperty("Range", "bytes=$rangeStart-")
                }
            }
            val code = conn.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("HTTP $code redirect missing Location header")
                current = uri.resolve(location).toString()
            } else {
                return conn
            }
        }
        throw IOException("Too many redirects while downloading $startUrl")
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= header.length) return null
        return header.substring(slash + 1).trim().toLongOrNull()
    }

    private fun moveAtomically(src: File, dst: File) {
        if (dst.exists()) dst.delete()
        if (!src.renameTo(dst)) {
            src.inputStream().use { inp -> dst.outputStream().use { out -> inp.copyTo(out) } }
            src.delete()
        }
    }

    private fun readFullyOrEof(inp: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = inp.read(buf, total, buf.size - total)
            if (n < 0) return total
            total += n
        }
        return total
    }

    private fun readTarBytes(inp: InputStream, size: Long): ByteArray {
        require(size in 0L..(16L * 1024L * 1024L)) { "Unexpected tar metadata size: $size" }
        val out = ByteArrayOutputStream(size.toInt())
        val buf = ByteArray(minOf(size.toInt().coerceAtLeast(1), IO_BUFFER_BYTES))
        var rem = size
        while (rem > 0L) {
            val n = inp.read(buf, 0, minOf(rem, buf.size.toLong()).toInt())
            if (n < 0) throw EOFException("Unexpected EOF reading tar metadata")
            out.write(buf, 0, n)
            rem -= n
        }
        return out.toByteArray()
    }

    private fun skipBytesExact(inp: InputStream, size: Long) {
        var rem = size
        val skipBuf = ByteArray(IO_BUFFER_BYTES)
        while (rem > 0L) {
            val n = inp.read(skipBuf, 0, minOf(rem, skipBuf.size.toLong()).toInt())
            if (n < 0) throw EOFException("Unexpected EOF skipping tar entry payload")
            rem -= n
        }
    }

    private fun skipTarPadding(inp: InputStream, size: Long) {
        val rem = ((TAR_BLOCK - (size % TAR_BLOCK)) % TAR_BLOCK)
        if (rem > 0L) skipBytesExact(inp, rem)
    }

    private fun isAllZero(block: ByteArray): Boolean {
        for (b in block) if (b.toInt() != 0) return false
        return true
    }

    private fun parseAsciiZ(buf: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = offset + length
        while (end < limit && buf[end].toInt() != 0) end++
        return String(buf, offset, end - offset, StandardCharsets.UTF_8)
    }

    private fun parseUstarName(header: ByteArray): String {
        val name = parseAsciiZ(header, 0, 100)
        val magic = parseAsciiZ(header, 257, 6)
        return if (magic.startsWith("ustar")) {
            val prefix = parseAsciiZ(header, 345, 155)
            if (prefix.isNotEmpty()) "$prefix/$name" else name
        } else name
    }

    private fun parseTarLong(buf: ByteArray, offset: Int, length: Int): Long {
        if (length <= 0) return 0L
        val first = buf[offset].toInt() and 0xFF
        if ((first and 0x80) != 0) {
            // GNU base-256 positive integer encoding.
            var value = (first and 0x7F).toLong()
            for (i in 1 until length) {
                value = (value shl 8) or (buf[offset + i].toInt() and 0xFF).toLong()
            }
            return value
        }
        val text = parseAsciiZ(buf, offset, length).trim()
        if (text.isEmpty()) return 0L
        return text.toLong(8)
    }

    /** Parse POSIX PAX extended header records (`<decimal-len> <key>=<value>\n`). */
    private fun parsePaxRecords(data: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var idx = 0
        while (idx < data.size) {
            var sp = idx
            while (sp < data.size && data[sp].toInt().toChar() != ' ') sp++
            if (sp >= data.size) break
            val recLen = String(data, idx, sp - idx, StandardCharsets.US_ASCII).toIntOrNull() ?: break
            val end = idx + recLen
            if (recLen <= 0 || end > data.size) break
            val bodyEnd = if (end > sp + 1 && data[end - 1].toInt().toChar() == '\n') end - 1 else end
            val body = String(data, sp + 1, bodyEnd - (sp + 1), StandardCharsets.UTF_8)
            val eq = body.indexOf('=')
            if (eq > 0) {
                out[body.substring(0, eq)] = body.substring(eq + 1)
            }
            idx = end
        }
        return out
    }

    /** Normalize an archive entry path relative to guest `/`, rejecting `..` traversal escapes. */
    internal fun normalizeGuestRelPath(raw: String): String {
        val cleaned = raw.replace('\\', '/').trimStart('/')
        if (cleaned.isEmpty() || cleaned == ".") return ""
        val parts = ArrayList<String>()
        for (seg in cleaned.split('/')) {
            when (seg) {
                "", "." -> continue
                ".." -> {
                    if (parts.isEmpty()) throw SecurityException("Tar entry escapes rootfs: $raw")
                    parts.removeAt(parts.lastIndex)
                }
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    /**
     * Resolve a guest-relative path safely inside [rootPath], redirecting intermediate guest symlinks
     * (including merged-`/usr` absolute links like `/bin -> /usr/bin`) strictly back inside [rootPath].
     */
    internal fun resolveGuestPath(
        rootPath: Path,
        relPath: String,
        followFinalSymlink: Boolean,
    ): Path {
        var currentSegments = normalizeGuestRelPath(relPath).split('/').filter { it.isNotEmpty() }.toMutableList()
        var current = rootPath
        var depth = 0
        var i = 0
        while (i < currentSegments.size) {
            val seg = currentSegments[i]
            val candidate = current.resolve(seg).normalize()
            if (!candidate.startsWith(rootPath)) {
                throw SecurityException("Resolved path escapes rootfs: $relPath")
            }
            val isLast = i == currentSegments.lastIndex
            if ((!isLast || followFinalSymlink) && Files.isSymbolicLink(candidate)) {
                if (++depth > MAX_SYMLINK_DEPTH) {
                    throw IOException("Symlink loop while resolving $relPath")
                }
                val linkTarget = Files.readSymbolicLink(candidate).toString()
                val rest = currentSegments.subList(i + 1, currentSegments.size).toList()
                val resolvedRel = if (linkTarget.startsWith("/")) {
                    normalizeGuestRelPath(linkTarget)
                } else {
                    val parentRel = rootPath.relativize(current).toString().replace('\\', '/')
                    normalizeGuestRelPath(if (parentRel.isEmpty()) linkTarget else "$parentRel/$linkTarget")
                }
                currentSegments = (resolvedRel.split('/').filter { it.isNotEmpty() } + rest).toMutableList()
                current = rootPath
                i = 0
                continue
            }
            current = candidate
            i++
        }
        if (!current.startsWith(rootPath)) {
            throw SecurityException("Resolved path escapes rootfs: $relPath")
        }
        return current
    }

    private fun ensureParentDirs(target: Path) {
        val parent = target.parent ?: return
        if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(parent)
        }
    }

    private fun createHardlinkOrCopy(src: Path, dst: Path, mode: Int): Boolean {
        ensureParentDirs(dst)
        if (Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(dst)
        return try {
            Files.createLink(dst, src)
            true
        } catch (_: Throwable) {
            runCatching {
                Files.copy(src, dst)
                applyPosixMode(dst, mode)
                true
            }.getOrDefault(false)
        }
    }

    private fun applyPosixMode(path: Path, mode: Int) {
        if (mode == 0 || Files.isSymbolicLink(path)) return
        val perms = HashSet<PosixFilePermission>()
        if ((mode and 0b100_000_000) != 0) perms += PosixFilePermission.OWNER_READ
        if ((mode and 0b010_000_000) != 0) perms += PosixFilePermission.OWNER_WRITE
        if ((mode and 0b001_000_000) != 0) perms += PosixFilePermission.OWNER_EXECUTE
        if ((mode and 0b000_100_000) != 0) perms += PosixFilePermission.GROUP_READ
        if ((mode and 0b000_010_000) != 0) perms += PosixFilePermission.GROUP_WRITE
        if ((mode and 0b000_001_000) != 0) perms += PosixFilePermission.GROUP_EXECUTE
        if ((mode and 0b000_000_100) != 0) perms += PosixFilePermission.OTHERS_READ
        if ((mode and 0b000_000_010) != 0) perms += PosixFilePermission.OTHERS_WRITE
        if ((mode and 0b000_000_001) != 0) perms += PosixFilePermission.OTHERS_EXECUTE
        runCatching { Files.setPosixFilePermissions(path, perms) }
    }
}
