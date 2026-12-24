package dev.ide.core.build

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TermuxGradleBridgeTest {

    @Test
    fun shellQuotesSpacesAndSingleQuotesSafely() {
        assertEquals("'/sdcard/My App'", TermuxGradleBridge.shellQuote("/sdcard/My App"))
        assertEquals("'it'\"'\"'s-ok'", TermuxGradleBridge.shellQuote("it's-ok"))
    }

    @Test
    fun buildsTermuxAndProotCommandsWithoutDuplicatingFlags() {
        val termuxCmd = TermuxGradleBridge.buildCommand(
            rawCommand = "./gradlew assembleDebug",
            projectDir = "/sdcard/My App",
            mode = TermuxGradleBridge.Mode.TERMUX,
            sdkDir = "/data/data/com.termux/files/home/android-sdk",
            aapt2Override = "/data/data/com.termux/files/usr/bin/aapt2",
            useNoDaemon = true,
            logFile = "/sdcard/My App/.codeassist_gradle/run.log",
            exitFile = "/sdcard/My App/.codeassist_gradle/run.exit",
        )
        assertTrue(termuxCmd.contains("cd '/sdcard/My App'"))
        assertTrue(termuxCmd.contains("ANDROID_HOME='/data/data/com.termux/files/home/android-sdk'"))
        assertTrue(termuxCmd.contains("--no-daemon"))
        assertTrue(termuxCmd.contains("-Pandroid.aapt2FromMavenOverride='/data/data/com.termux/files/usr/bin/aapt2'"))
        assertTrue(termuxCmd.contains("tee -a '/sdcard/My App/.codeassist_gradle/run.log'"))
        assertTrue(termuxCmd.contains("PIPESTATUS[0]"))

        val prootCmd = TermuxGradleBridge.buildCommand(
            rawCommand = "./gradlew bundleDebug --no-daemon -Pandroid.aapt2FromMavenOverride=/x/aapt2",
            projectDir = "/sdcard/Demo",
            mode = TermuxGradleBridge.Mode.PROOT,
            distro = "ubuntu",
            aapt2Override = "/y/aapt2",
            useNoDaemon = true,
        )
        assertTrue(prootCmd.startsWith("proot-distro login 'ubuntu' --shared-tmp -- bash -lc "))
        // Must not duplicate --no-daemon or aapt2 override
        assertEquals(1, "--no-daemon".toRegex().findAll(prootCmd).count())
        assertEquals(1, "android.aapt2FromMavenOverride".toRegex().findAll(prootCmd).count())
    }

    @Test
    fun detectsSharedStorageAndSetupScriptsAndEnvSummary() {
        assertTrue(TermuxGradleBridge.isSharedStoragePath("/sdcard/Projects/App"))
        assertTrue(TermuxGradleBridge.isSharedStoragePath("/storage/emulated/0/Demo"))
        assertTrue(TermuxGradleBridge.isSharedStoragePath("/data/data/com.termux/files/home/app"))
        assertFalse(TermuxGradleBridge.isSharedStoragePath("/data/user/0/com.rebyb.codeassist/files/projects/app"))

        val termuxSetup = TermuxGradleBridge.buildSetupScript(TermuxGradleBridge.Mode.TERMUX)
        assertTrue(termuxSetup.contains("allow-external-apps = true"))
        assertTrue(termuxSetup.contains("openjdk-21"))
        assertTrue(termuxSetup.contains("gradle"))

        val prootSetup = TermuxGradleBridge.buildSetupScript(TermuxGradleBridge.Mode.PROOT, distro = "debian")
        assertTrue(prootSetup.contains("proot-distro install 'debian'"))

        val env = TermuxGradleBridge.detectEnvironmentHints(
            env = mapOf("ANDROID_HOME" to "/opt/sdk"),
            hasExecutable = { it == "java" || it == "gradle" },
        )
        assertTrue(env.hasJava)
        assertTrue(env.hasGradle)
        assertFalse(env.hasProotDistro)
        assertTrue(env.summary().contains("java=ok"))
        assertTrue(env.summary().contains("ANDROID_HOME=set"))
    }

    @Test
    fun buildsNdkSetupScriptsAndLeavesCmakeCommandsUntouched() {
        val termuxNdk = TermuxGradleBridge.buildNdkSetupScript(TermuxGradleBridge.Mode.TERMUX)
        assertTrue(termuxNdk.contains("pkg install -y clang cmake ninja make"))

        val prootNdk = TermuxGradleBridge.buildNdkSetupScript(TermuxGradleBridge.Mode.PROOT, distro = "ubuntu")
        assertTrue(prootNdk.contains("proot-distro install 'ubuntu'"))
        assertTrue(prootNdk.contains("clang cmake ninja-build build-essential"))

        val cmakeCmd = TermuxGradleBridge.buildCommand(
            rawCommand = "cmake -S . -B build -G Ninja",
            projectDir = "/sdcard/NativeApp",
            mode = TermuxGradleBridge.Mode.TERMUX,
            useNoDaemon = true,
            aapt2Override = "/x/aapt2",
        )
        assertTrue(cmakeCmd.contains("cmake -S . -B build -G Ninja"))
        assertFalse(cmakeCmd.contains("--no-daemon"))
        assertFalse(cmakeCmd.contains("aapt2FromMavenOverride"))
    }
}
