package dev.ide.core.build

import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EmbeddedLinuxInstallerTest {

    @Test
    fun extractsMergedUsrSymlinksLongNamesPaxHardlinksAndRejectsTraversal() {
        val temp = createTempDirectory("androm-tar-test").toFile()
        try {
            val archive = File(temp, "rootfs.tar.gz")
            val longFileName = "usr/share/doc/" + "very-long-directory-name-".repeat(5) + "readme.txt"
            val paxFileName = "usr/share/pax/" + "nested-entry-".repeat(9) + "info.txt"
            archive.writeBytes(
                buildTarGz {
                    addDir("usr/", 0b111_101_101)
                    addDir("usr/bin/", 0b111_101_101)
                    addDir("usr/lib/jvm/java-21-openjdk-arm64/bin/", 0b111_101_101)
                    // Absolute guest symlink mimicking Ubuntu 24.04 merged-/usr layout.
                    addSymlink("bin", "/usr/bin")
                    // Child extracted through the absolute guest symlink must land inside destDir/usr/bin.
                    addFile("bin/bash", "#!/bin/sh\necho ok\n".toByteArray(), 0b111_101_101)
                    addFile("usr/bin/apt-get", "#!/bin/sh\n".toByteArray(), 0b111_101_101)
                    addFile("usr/bin/gradle", "#!/bin/sh\n".toByteArray(), 0b111_101_101)
                    addFile("usr/bin/clang", "#!/bin/sh\n".toByteArray(), 0b111_101_101)
                    addFile("usr/bin/cmake", "#!/bin/sh\n".toByteArray(), 0b111_101_101)
                    addFile("usr/lib/jvm/java-21-openjdk-arm64/bin/java", "ELF".toByteArray(), 0b111_101_101)
                    // Restrictive read-only dir containing a file (dir perms applied deepest-first after extraction).
                    addDir("usr/share/ro/", 0b101_101_101)
                    addFile("usr/share/ro/data.txt", "readonly".toByteArray(), 0b100_100_100)
                    // Relative symlink
                    addSymlink("usr/bin/sh", "bash")
                    // GNU LongName ('L')
                    addGnuLongFile(longFileName, "long-body".toByteArray(), 0b110_100_100)
                    // PAX extended header ('x')
                    addPaxFile(paxFileName, "pax-body".toByteArray(), 0b110_100_100)
                    // Hardlink ('1')
                    addHardlink("usr/bin/gradle-link", "usr/bin/gradle")
                },
            )

            val rootfs = File(temp, "ubuntu")
            val result = EmbeddedLinuxInstaller.extractTarGz(
                archive = archive,
                destDir = rootfs,
                releaseName = "Test Ubuntu 24.04",
                expectedSha256 = "abc123",
            ).getOrThrow()

            assertTrue(result.filesExtracted >= 8)
            assertTrue(result.symlinksCreated >= 2)
            assertEquals(1, result.hardlinksCreated)

            // Absolute symlink target kept verbatim for PRoot.
            assertTrue(Files.isSymbolicLink(File(rootfs, "bin").toPath()))
            assertEquals("/usr/bin", Files.readSymbolicLink(File(rootfs, "bin").toPath()).toString())
            // File under /bin landed inside rootfs/usr/bin/bash safely.
            assertEquals("#!/bin/sh\necho ok\n", File(rootfs, "usr/bin/bash").readText())
            assertEquals("readonly", File(rootfs, "usr/share/ro/data.txt").readText())
            assertEquals("long-body", File(rootfs, longFileName).readText())
            assertEquals("pax-body", File(rootfs, paxFileName).readText())
            assertEquals("#!/bin/sh\n", File(rootfs, "usr/bin/gradle-link").readText())
            assertTrue(File(rootfs, EmbeddedLinuxInstaller.READY_MARKER_FILE).isFile)

            // Apply first-boot config and inspect rootfs without PRoot.
            File(rootfs, "opt/android-sdk/platforms/android-36").mkdirs()
            val sdkMgr = File(rootfs, "opt/android-sdk/cmdline-tools/latest/bin/sdkmanager")
            sdkMgr.parentFile?.mkdirs()
            sdkMgr.writeText("#!/bin/sh\n")

            EmbeddedLinuxInstaller.applyFirstBootConfig(rootfs, jvmMaxHeapMb = 1024, aapt2Path = "/opt/aapt2").getOrThrow()
            assertTrue(File(rootfs, "etc/resolv.conf").readText().contains("8.8.8.8"))
            assertTrue(File(rootfs, "etc/hosts").readText().contains("127.0.0.1 localhost"))
            val props = File(rootfs, "root/.gradle/gradle.properties").readText()
            assertTrue(props.contains("org.gradle.jvmargs=-Xmx1024m"))
            assertTrue(props.contains("android.aapt2FromMavenOverride=/opt/aapt2"))

            val status = EmbeddedLinuxInstaller.inspectRootfs(rootfs)
            assertTrue(status.installed)
            assertTrue(status.toolchainReady)
            assertTrue(status.hasApt)
            assertTrue(status.hasNdk)
            assertTrue(status.hasAndroidSdk)
            assertEquals(listOf("android-36"), status.installedPlatforms)
            assertEquals("/usr/lib/jvm/java-21-openjdk-arm64", status.javaHome)
            assertEquals("/bin/bash", EmbeddedLinuxInstaller.preferredGuestShell(rootfs))
            assertTrue(status.summary().contains("android-36"))

            // Built artifact discovery skips .gradle and intermediates, returning newest first.
            val proj = File(temp, "sample-app")
            val oldApk = File(proj, "app/build/outputs/apk/debug/old.apk").apply { parentFile?.mkdirs(); writeText("a"); setLastModified(1000L) }
            val newAab = File(proj, "app/build/outputs/bundle/release/app.aab").apply { parentFile?.mkdirs(); writeText("b"); setLastModified(5000L) }
            File(proj, "app/build/intermediates/ignored.apk").apply { parentFile?.mkdirs(); writeText("c") }
            val artifacts = EmbeddedLinuxInstaller.findBuiltArtifacts(proj)
            assertEquals(listOf(newAab.absolutePath, oldApk.absolutePath), artifacts)

            // Traversal archive must fail with SecurityException.
            val bad = File(temp, "evil.tar.gz")
            bad.writeBytes(
                buildTarGz {
                    addFile("../../escape.txt", "nope".toByteArray(), 0b110_100_100)
                },
            )
            val badRes = EmbeddedLinuxInstaller.extractTarGz(bad, File(temp, "evil-out"))
            assertTrue(badRes.isFailure)
            assertTrue(badRes.exceptionOrNull() is SecurityException)

            // Make read-only dir writable again so cleanup succeeds on POSIX runners.
            File(rootfs, "usr/share/ro").setWritable(true)
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun downloadsWithResumeHandlesFallbackChecksumMismatchAndCancel() {
        val temp = createTempDirectory("androm-dl-test").toFile()
        val payload = ByteArray(192 * 1024) { i -> (i * 31 + 7).toByte() }
        val expectedSha = sha256(payload)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val allowRange = AtomicBoolean(true)
        server.createContext("/rootfs.tar.gz") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            if (allowRange.get() && range != null && range.startsWith("bytes=")) {
                val start = range.removePrefix("bytes=").substringBefore('-').toIntOrNull() ?: 0
                if (start >= payload.size) {
                    ex.sendResponseHeaders(416, -1)
                    ex.close()
                    return@createContext
                }
                val slice = payload.copyOfRange(start, payload.size)
                ex.responseHeaders.set("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            } else {
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/rootfs.tar.gz"
        try {
            // 1) Resume from pre-populated partial file using HTTP 206.
            val dest1 = File(temp, "ok1.tar.gz")
            val part1 = File(temp, "ok1.tar.gz.part")
            val half = payload.size / 2
            part1.writeBytes(payload.copyOfRange(0, half))
            val progresses = ArrayList<EmbeddedLinuxInstaller.DownloadProgress>()
            val ok1 = EmbeddedLinuxInstaller.downloadWithResume(
                url = url,
                expectedSha256 = expectedSha,
                destFile = dest1,
                partFile = part1,
                onProgress = { progresses += it },
            ).getOrThrow()
            assertEquals(payload.size.toLong(), ok1.length())
            assertFalse(part1.exists())
            assertTrue(progresses.any { it.resumedFromBytes == half.toLong() })

            // 2) Already-verified destination skips network completely.
            server.stop(0)
            val cached = EmbeddedLinuxInstaller.downloadWithResume(url, expectedSha, dest1).getOrThrow()
            assertEquals(dest1, cached)

            // Restart for fallback, mismatch, and cancel cases.
            val server2 = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server2.createContext("/rootfs.tar.gz") { ex ->
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            server2.start()
            val url2 = "http://127.0.0.1:${server2.address.port}/rootfs.tar.gz"
            try {
                // 3) Server ignores Range (returns 200 OK) -> cleanly overwrites partial and finishes.
                val dest2 = File(temp, "fallback.tar.gz")
                val part2 = File(temp, "fallback.tar.gz.part")
                part2.writeBytes(ByteArray(1234) { 0x55 })
                val ok2 = EmbeddedLinuxInstaller.downloadWithResume(url2, expectedSha, dest2, part2).getOrThrow()
                assertTrue(payload.contentEquals(ok2.readBytes()))

                // 4) Checksum mismatch deletes .part and fails.
                val dest3 = File(temp, "bad.tar.gz")
                val part3 = File(temp, "bad.tar.gz.part")
                val badRes = EmbeddedLinuxInstaller.downloadWithResume(url2, "0".repeat(64), dest3, part3)
                assertTrue(badRes.isFailure)
                assertFalse(part3.exists())
                assertFalse(dest3.exists())

                // 5) Cancel stops early and preserves .part file.
                val dest4 = File(temp, "cancel.tar.gz")
                val part4 = File(temp, "cancel.tar.gz.part")
                val cancelRes = EmbeddedLinuxInstaller.downloadWithResume(
                    url = url2,
                    expectedSha256 = expectedSha,
                    destFile = dest4,
                    partFile = part4,
                    isCancelled = { part4.length() > 0L },
                )
                assertTrue(cancelRes.isFailure)
                assertTrue(cancelRes.exceptionOrNull() is EmbeddedLinuxInstaller.CancelledException)
                assertTrue(part4.isFile && part4.length() > 0L)
            } finally {
                server2.stop(0)
            }
        } finally {
            runCatching { server.stop(0) }
            temp.deleteRecursively()
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun buildTarGz(block: TarBuilder.() -> Unit): ByteArray {
        val raw = TarBuilder().apply(block).finish()
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(raw) }
        return out.toByteArray()
    }

    private class TarBuilder {
        private val out = ByteArrayOutputStream()

        fun addDir(name: String, mode: Int) {
            writeHeader(name, size = 0L, mode = mode, type = '5', linkName = "")
        }

        fun addFile(name: String, content: ByteArray, mode: Int) {
            writeHeader(name, size = content.size.toLong(), mode = mode, type = '0', linkName = "")
            writeData(content)
        }

        fun addSymlink(name: String, target: String) {
            writeHeader(name, size = 0L, mode = 0b111_111_111, type = '2', linkName = target)
        }

        fun addHardlink(name: String, target: String) {
            writeHeader(name, size = 0L, mode = 0b111_101_101, type = '1', linkName = target)
        }

        fun addGnuLongFile(name: String, content: ByteArray, mode: Int) {
            val nameBytes = (name + "\u0000").toByteArray(StandardCharsets.UTF_8)
            writeHeader("././@LongLink", size = nameBytes.size.toLong(), mode = 0, type = 'L', linkName = "")
            writeData(nameBytes)
            writeHeader("truncated", size = content.size.toLong(), mode = mode, type = '0', linkName = "")
            writeData(content)
        }

        fun addPaxFile(name: String, content: ByteArray, mode: Int) {
            val body = "path=$name\n"
            val approx = body.toByteArray(StandardCharsets.UTF_8).size
            var total = approx + 2
            while ("$total $body".toByteArray(StandardCharsets.UTF_8).size != total) {
                total = "$total $body".toByteArray(StandardCharsets.UTF_8).size
            }
            val pax = "$total $body".toByteArray(StandardCharsets.UTF_8)
            writeHeader("PaxHeaders.0/file", size = pax.size.toLong(), mode = 0, type = 'x', linkName = "")
            writeData(pax)
            writeHeader("pax-placeholder", size = content.size.toLong(), mode = mode, type = '0', linkName = "")
            writeData(content)
        }

        fun finish(): ByteArray {
            out.write(ByteArray(1024))
            return out.toByteArray()
        }

        private fun writeHeader(name: String, size: Long, mode: Int, type: Char, linkName: String) {
            val h = ByteArray(512)
            putString(h, 0, 100, name.take(99))
            putOctal(h, 100, 8, mode.toLong())
            putOctal(h, 108, 8, 0L)
            putOctal(h, 116, 8, 0L)
            putOctal(h, 124, 12, size)
            putOctal(h, 136, 12, 0L)
            for (i in 148 until 156) h[i] = ' '.code.toByte()
            h[156] = type.code.toByte()
            putString(h, 157, 100, linkName.take(99))
            putString(h, 257, 6, "ustar")
            h[263] = '0'.code.toByte()
            h[264] = '0'.code.toByte()
            var sum = 0
            for (b in h) sum += (b.toInt() and 0xFF)
            val chk = sum.toString(8).padStart(6, '0')
            putString(h, 148, 6, chk)
            h[154] = 0
            h[155] = ' '.code.toByte()
            out.write(h)
        }

        private fun writeData(bytes: ByteArray) {
            out.write(bytes)
            val pad = (512 - (bytes.size % 512)) % 512
            if (pad > 0) out.write(ByteArray(pad))
        }

        private fun putString(buf: ByteArray, off: Int, len: Int, value: String) {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            val n = minOf(bytes.size, len)
            System.arraycopy(bytes, 0, buf, off, n)
        }

        private fun putOctal(buf: ByteArray, off: Int, len: Int, value: Long) {
            val s = value.toString(8).padStart(len - 1, '0')
            putString(buf, off, len - 1, s)
            buf[off + len - 1] = 0
        }
    }
}
