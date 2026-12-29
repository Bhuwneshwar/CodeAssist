package dev.ide.core.build

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EmbeddedLinuxSpecTest {

    @Test
    fun checksProotBinaryAvailabilityInNativeLibDir() {
        val missing = EmbeddedLinuxSpec.checkBinaries("/data/app/x/lib/arm64") { false }
        assertFalse(missing.ready)
        assertTrue(missing.summary().contains("arm64-v8a"))

        val partial = EmbeddedLinuxSpec.checkBinaries("/data/app/x/lib/arm64/") { it.endsWith("libproot.so") }
        assertFalse(partial.ready)
        assertTrue(partial.summary().contains(EmbeddedLinuxSpec.PROOT_LOADER_LIB_NAME))

        val ready = EmbeddedLinuxSpec.checkBinaries("/data/app/x/lib/arm64") { true }
        assertTrue(ready.ready)
        assertEquals("/data/app/x/lib/arm64/libproot.so", ready.prootPath)
        assertEquals("/data/app/x/lib/arm64/libproot_loader.so", ready.loaderPath)
    }

    @Test
    fun buildsProotEnvAndArgsWithDirectWorkspaceBind() {
        val env = EmbeddedLinuxSpec.buildProotEnv(
            nativeLibDir = "/data/app/pkg/lib/arm64",
            tmpDir = "/data/user/0/com.androm.studio/files/linux/tmp",
            javaHome = "/usr/lib/jvm/java-21-openjdk-arm64",
        )
        assertEquals("1", env["PROOT_NO_SECCOMP"])
        assertEquals("/data/app/pkg/lib/arm64/libproot_loader.so", env["PROOT_LOADER"])
        assertEquals("/opt/android-sdk", env["ANDROID_HOME"])
        assertTrue(env["PATH"]!!.startsWith("/usr/lib/jvm/java-21-openjdk-arm64/bin:"))

        val argv = EmbeddedLinuxSpec.buildProotArgs(
            nativeLibDir = "/data/app/pkg/lib/arm64",
            rootfsDir = "/data/user/0/com.androm.studio/files/linux/ubuntu-arm64",
            tmpDir = "/data/user/0/com.androm.studio/files/linux/tmp",
            command = listOf("/bin/bash", "-lc", "./gradlew assembleDebug"),
            projectRoot = "/data/user/0/com.androm.studio/files/projects/demo",
            sdkDir = "/data/user/0/com.androm.studio/files/sdk",
            bundledAapt2HostPath = "/data/app/pkg/lib/arm64/libaapt2.so",
            includeSdcard = true,
        )
        assertEquals("/data/app/pkg/lib/arm64/libproot.so", argv.first())
        assertTrue(argv.contains("--link2symlink"))
        assertTrue(argv.contains("/data/user/0/com.androm.studio/files/projects/demo:/workspace"))
        assertTrue(argv.contains("/data/user/0/com.androm.studio/files/sdk:/opt/android-sdk"))
        assertTrue(argv.contains("/data/app/pkg/lib/arm64/libaapt2.so:/opt/androm-bin/libaapt2.so"))
        assertTrue(argv.contains("/sdcard:/sdcard"))
        assertTrue(argv.contains("-w"))
        val wIdx = argv.indexOf("-w")
        assertEquals("/workspace", argv[wIdx + 1])
    }

    @Test
    fun buildsRootfsFirstBootToolchainAndGradleScripts() {
        assertTrue(EmbeddedLinuxSpec.ROOTFS_URL.endsWith("ubuntu-base-24.04.5-base-arm64.tar.gz"))
        assertEquals(64, EmbeddedLinuxSpec.ROOTFS_SHA256.length)

        val boot = EmbeddedLinuxSpec.buildFirstBootScript(jvmMaxHeapMb = 1024, aapt2Path = "/opt/aapt2")
        assertTrue(boot.contains("nameserver 8.8.8.8"))
        assertTrue(boot.contains("org.gradle.daemon=false"))
        assertTrue(boot.contains("org.gradle.jvmargs=-Xmx1024m"))
        assertTrue(boot.contains("android.aapt2FromMavenOverride=/opt/aapt2"))

        val jdk = EmbeddedLinuxSpec.buildToolchainInstallScript(includeNdk = false)
        assertTrue(jdk.contains("openjdk-21-jdk"))
        assertTrue(jdk.contains("ca-certificates-java"))
        assertTrue(jdk.contains("update-ca-certificates --fresh"))
        assertTrue(jdk.contains("gradle"))
        assertFalse(jdk.contains("cmake"))

        val ca = EmbeddedLinuxSpec.buildCaCertRepairScript()
        assertTrue(ca.contains("--reinstall ca-certificates ca-certificates-java"))
        assertTrue(ca.contains("update-ca-certificates --fresh"))

        val dpkg = EmbeddedLinuxSpec.buildDpkgRepairScript()
        assertTrue(dpkg.contains("dpkg --configure -a"))
        assertTrue(dpkg.contains("update-ca-certificates --fresh"))

        val ndk = EmbeddedLinuxSpec.buildToolchainInstallScript(includeNdk = true)
        assertTrue(ndk.contains("clang cmake ninja-build"))

        val gradle = EmbeddedLinuxSpec.buildGradleCommandScript(
            rawCommand = "./gradlew assembleDebug",
            useNoDaemon = true,
            aapt2Path = "/opt/aapt2",
        )
        assertTrue(gradle.contains("local.properties"))
        assertTrue(gradle.contains("--no-daemon"))
        assertTrue(gradle.contains("-Pandroid.aapt2FromMavenOverride='/opt/aapt2'"))
        assertTrue(gradle.contains("using Ubuntu gradle"))

        val sdk = EmbeddedLinuxSpec.buildSdkInstallScript()
        assertTrue(sdk.contains("commandlinetools-linux_latest.zip"))
        assertTrue(sdk.contains("[ ! -s /tmp/cmdline-tools.zip ]"))
        assertTrue(sdk.contains("continuing with existing tools"))
        assertTrue(sdk.contains("dpkg --configure -a"))
        assertTrue(sdk.contains("SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt"))
        assertTrue(sdk.contains("sdkmanager"))
        assertTrue(sdk.contains("'platforms;android-36'"))
        assertTrue(sdk.contains("'build-tools;36.0.0'"))
        assertTrue(sdk.contains("android.aapt2FromMavenOverride="))
        assertTrue(sdk.contains("/opt/androm-bin/libaapt2.so"))
    }
}
