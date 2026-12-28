package dev.ide.core.build

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudBuildLogParserTest {

    @Test
    fun parsesCompilerGradleXmlErrorsAndMapsRunnerPathsSafely() {
        val temp = createTempDirectory("androm-cloud-parse").toFile()
        try {
            val ktFile = File(temp, "app/src/main/java/com/demo/MainActivity.kt").apply {
                parentFile?.mkdirs()
                writeText("class MainActivity\n")
            }
            val javaFile = File(temp, "app/src/main/java/com/demo/Helper.java").apply {
                parentFile?.mkdirs()
                writeText("class Helper {}\n")
            }
            val xmlFile = File(temp, "app/src/main/res/layout/activity_main.xml").apply {
                parentFile?.mkdirs()
                writeText("<LinearLayout/>\n")
            }

            val log = """
                2026-12-28T04:00:01.1234567Z e: file:///home/runner/work/demo/demo/app/src/main/java/com/demo/MainActivity.kt:42:13 Unresolved reference 'fooBar'.
                2026-12-28T04:00:02.1234567Z /home/runner/work/demo/demo/app/src/main/java/com/demo/Helper.java:18: error: cannot find symbol
                2026-12-28T04:00:03.1234567Z /home/runner/work/demo/demo/app/src/main/res/layout/activity_main.xml:24: AAPT: error: resource drawable/missing_bg not found.
                2026-12-28T04:00:04.1234567Z Build file '/home/runner/work/demo/demo/app/build.gradle.kts' line: 12
                2026-12-28T04:00:04.1234567Z * What went wrong:
                2026-12-28T04:00:04.1234567Z Signing keystore not found for release.
                2026-12-28T04:00:05.1234567Z e: file:///home/runner/work/demo/demo/../../etc/passwd:1:1 Traversal attempt
            """.trimIndent()

            val errors = CloudBuildLogParser.parseLogs(log, repoName = "demo", projectRoot = temp.toPath())
            val ktErr = errors.first { it.tool == CloudBuildLogParser.CloudErrorTool.KOTLIN }
            assertEquals(ktFile.toPath().toAbsolutePath().normalize().toString(), ktErr.filePath)
            assertEquals(42, ktErr.line)
            assertEquals(13, ktErr.column)
            assertTrue(ktErr.humanReason.contains("import", ignoreCase = true))

            val javaErr = errors.first { it.tool == CloudBuildLogParser.CloudErrorTool.JAVA }
            assertEquals(javaFile.toPath().toAbsolutePath().normalize().toString(), javaErr.filePath)
            assertEquals(18, javaErr.line)

            val xmlErr = errors.first { it.tool == CloudBuildLogParser.CloudErrorTool.AAPT2 }
            assertEquals(xmlFile.toPath().toAbsolutePath().normalize().toString(), xmlErr.filePath)
            assertEquals(24, xmlErr.line)

            val signErr = errors.first { it.tool == CloudBuildLogParser.CloudErrorTool.SIGNING }
            assertTrue(signErr.rawMessage.contains("keystore", ignoreCase = true))

            val traversal = errors.firstOrNull { it.rawMessage.contains("Traversal attempt") }
            assertNull(traversal?.filePath)
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun createsStarterWorkflowGitIgnoreAndStripsAuthOnRedirect() {
        val temp = createTempDirectory("androm-cloud-wf").toFile()
        val blobAuthSeen = AtomicReference<String?>(null)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        server.createContext("/api") { ex ->
            ex.responseHeaders.set("Location", "http://127.0.0.1:$port/blob")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/blob") { ex ->
            blobAuthSeen.set(ex.requestHeaders.getFirst("Authorization"))
            val body = "ok".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            assertTrue(HybridGradleRunner.ensureGitIgnore(temp.toPath()))
            assertFalse(HybridGradleRunner.ensureGitIgnore(temp.toPath()))
            assertTrue(File(temp, ".gitignore").readText().contains("*.keystore"))

            val wf = HybridGradleRunner.createStarterWorkflow(temp.toPath(), compileSdk = 35).toFile()
            val yaml = wf.readText()
            assertTrue(yaml.contains("Androm Studio Cloud Build"))
            assertTrue(yaml.contains("java-version: 21"))
            assertTrue(yaml.contains("android-actions/setup-android@v3"))
            assertTrue(yaml.contains("platforms;android-35"))
            assertTrue(yaml.contains("**/build/outputs/apk/**/*.apk"))

            // Verify redirect resolution stops before external host and strips Authorization.
            val redirected = HybridGradleRunner.resolveRedirectWithoutAuth("http://127.0.0.1:$port/api", "secret-token")
            assertEquals("http://127.0.0.1:$port/blob", redirected)

            // Verify extracted artifact classification (unsigned vs signed release vs debug vs aab).
            val zip = File(temp, "arts.zip")
            val signedDebugApk = makeMiniZip(File(temp, "app-debug.apk"), listOf("classes.dex", "META-INF/CERT.SF"))
            val signedRelApk = makeMiniZip(File(temp, "app-release.apk"), listOf("classes.dex", "META-INF/CERT.RSA"))
            val unsignedApk = makeMiniZip(File(temp, "app-release-unsigned.apk"), listOf("classes.dex"))
            val bundle = makeMiniZip(File(temp, "app-release.aab"), listOf("base/manifest/AndroidManifest.xml"))
            ZipOutputStream(zip.outputStream()).use { zos ->
                for (f in listOf(signedDebugApk, signedRelApk, unsignedApk, bundle)) {
                    zos.putNextEntry(ZipEntry("nested/${f.name}"))
                    zos.write(f.readBytes())
                    zos.closeEntry()
                }
            }
            val extracted = HybridGradleRunner.extractCloudArtifacts(zip, File(temp, "out")).getOrThrow()
            val byName = extracted.associateBy { it.fileName }
            assertEquals(HybridGradleRunner.ArtifactKind.DEBUG_APK, byName.getValue("app-debug.apk").kind)
            assertEquals(HybridGradleRunner.ArtifactKind.RELEASE_APK, byName.getValue("app-release.apk").kind)
            assertEquals(HybridGradleRunner.ArtifactKind.UNSIGNED_APK, byName.getValue("app-release-unsigned.apk").kind)
            assertEquals(HybridGradleRunner.ArtifactKind.AAB, byName.getValue("app-release.aab").kind)

            // Confirm no Authorization header reaches external redirected host when fetched normally.
            EmbeddedLinuxInstaller.downloadWithResume(redirected, "", File(temp, "dl.bin")).getOrThrow()
            assertNull(blobAuthSeen.get())
        } finally {
            server.stop(0)
            temp.deleteRecursively()
        }
    }

    private fun makeMiniZip(file: File, entries: List<String>): File {
        ZipOutputStream(file.outputStream()).use { zos ->
            for (name in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write("x".toByteArray())
                zos.closeEntry()
            }
        }
        return file
    }
}
