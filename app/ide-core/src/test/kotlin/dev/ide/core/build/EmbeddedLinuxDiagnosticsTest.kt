package dev.ide.core.build

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EmbeddedLinuxDiagnosticsTest {

    @Test
    fun diagnosesCommonMobileGradleFailures() {
        val log = listOf(
            "FAILURE: Build failed with an exception.",
            "Could not run aapt2: Exec format error",
            "Failed to find Platform SDK with path: platforms;android-35",
            "java.lang.OutOfMemoryError: Java heap space",
            "Unsupported class file major version 69",
            "bash: ./gradlew: Permission denied",
            "java.net.UnknownHostException: dl.google.com",
            "License for package Android SDK Platform 35 not accepted.",
            "Command exited with code 77.",
            "curl: (77) error setting certificate verify locations",
            "E: Sub-process /usr/bin/dpkg returned an error code (1)",
        )
        val hints = EmbeddedLinuxDiagnostics.diagnose(log)
        val actions = hints.map { it.action }.toSet()
        assertTrue(EmbeddedLinuxDiagnostics.HintAction.USE_BUNDLED_AAPT2 in actions)
        assertTrue(EmbeddedLinuxDiagnostics.HintAction.INSTALL_SDK_API in actions)
        assertTrue(EmbeddedLinuxDiagnostics.HintAction.LOWER_HEAP in actions)
        assertTrue(EmbeddedLinuxDiagnostics.HintAction.INSTALL_JDK_GRADLE in actions)
        assertTrue(EmbeddedLinuxDiagnostics.HintAction.CHMOD_GRADLEW in actions)
        assertTrue(EmbeddedLinuxDiagnostics.HintAction.FIX_DNS in actions)
        assertTrue(EmbeddedLinuxDiagnostics.HintAction.FIX_CA_CERTS in actions)
        assertTrue(EmbeddedLinuxDiagnostics.HintAction.REPAIR_DPKG in actions)

        val sdkHint = hints.first { it.id == "missing-platform-35" }
        assertEquals(35, sdkHint.apiLevel)
    }

    @Test
    fun inspectsGradleProjectReadinessAndComputesDiskUsageWithoutFollowingSymlinks() {
        val temp = createTempDirectory("androm-diag-test").toFile()
        try {
            val emptyProj = File(temp, "empty").apply { mkdirs() }
            assertFalse(EmbeddedLinuxDiagnostics.inspectProject(emptyProj).ready)

            val proj = File(temp, "demo").apply { mkdirs() }
            File(proj, "gradlew").writeText("#!/bin/sh\n")
            File(proj, "settings.gradle.kts").writeText("rootProject.name = \"demo\"\n")
            File(proj, "app/build.gradle.kts").apply {
                parentFile?.mkdirs()
                writeText("android {\n    compileSdk = 35\n}\n")
            }
            val readiness = EmbeddedLinuxDiagnostics.inspectProject(proj)
            assertTrue(readiness.ready)
            assertTrue(readiness.hasGradlew)
            assertEquals(35, readiness.compileSdk)
            assertTrue(readiness.summary().contains("compileSdk 35"))

            // Symlink-safe disk usage ignores symlink loops and external targets.
            val dir = File(temp, "rootfs").apply { mkdirs() }
            File(dir, "a.bin").writeBytes(ByteArray(1024))
            val sub = File(dir, "sub").apply { mkdirs() }
            File(sub, "b.bin").writeBytes(ByteArray(2048))
            Files.createSymbolicLink(File(sub, "loop").toPath(), Paths.get(".."))
            val outside = File(temp, "outside.bin").apply { writeBytes(ByteArray(100_000)) }
            Files.createSymbolicLink(File(dir, "ext").toPath(), outside.toPath())

            assertEquals(3072L, EmbeddedLinuxDiagnostics.computeDirSizeBytes(dir))
        } finally {
            temp.deleteRecursively()
        }
    }
}
