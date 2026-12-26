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
        assertFalse(TermuxGradleBridge.isSharedStoragePath("/data/user/0/com.androm.studio/files/projects/app"))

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

    @Test
    fun parsesEnvProbeReportAndBuildsCopyAndBuildScript() {
        assertEquals("face-unlock", TermuxGradleBridge.sanitizeProjectName("face unlock"))
        assertEquals("My_App-1.0", TermuxGradleBridge.sanitizeProjectName("My_App-1.0"))
        assertEquals("project", TermuxGradleBridge.sanitizeProjectName("..."))

        val json = """
            {
              "java_home": "/data/data/com.termux/files/usr/lib/jvm/java-21-openjdk",
              "android_home": "/data/data/com.termux/files/home/android-sdk",
              "aapt2_path": "/data/data/com.termux/files/home/android-sdk/build-tools/36.0.0/aapt2",
              "java_version": "21.0.13.1",
              "gradle_version": "9.9.4",
              "aapt2_version": "aapt 2.20",
              "sdk_platforms": ["android-35", "android-36"],
              "build_tools": ["35.0.0", "36.0.0"],
              "ndk_versions": ["30.0.0-termux"],
              "has_java": true,
              "has_gradle": true,
              "has_aapt2": true,
              "has_proot_distro": true,
              "allow_external_apps": true,
              "updated_at_ms": 1798256000000
            }
        """.trimIndent()
        val parsed = TermuxGradleBridge.parseEnvReportJson(json)
        assertTrue(parsed != null)
        assertTrue(parsed.readyBuild)
        assertEquals("21.0.13.1", parsed.javaVersion)
        assertEquals("9.9.4", parsed.gradleVersion)
        assertEquals("/data/data/com.termux/files/home/android-sdk", parsed.androidHome)
        assertTrue(parsed.summary().contains("SDK=35,36"))
        assertTrue(parsed.summary().contains("NDK=30.0.0-termux"))

        val probe = TermuxGradleBridge.buildEnvProbeScript()
        assertTrue(probe.contains(TermuxGradleBridge.TERMUX_MCP_ENV_FILE))
        assertTrue(probe.contains("allow-external-apps"))
        assertTrue(probe.contains("build-tools"))

        val copyScript = TermuxGradleBridge.buildCopyAndBuildScript(
            sourceDir = "/sdcard/termux-mcp/workspace/face-unlock",
            projectName = "face unlock",
            rawCommand = "./gradlew assembleDebug",
            mode = TermuxGradleBridge.Mode.TERMUX,
            useNoDaemon = true,
        )
        assertTrue(copyScript.contains("androm-builds/face-unlock"))
        assertTrue(copyScript.contains("tar -C"))
        assertTrue(copyScript.contains("local.properties"))
        assertTrue(copyScript.contains("--no-daemon"))
        assertTrue(copyScript.contains(TermuxGradleBridge.TERMUX_MCP_GRADLE_LOG))
        assertTrue(copyScript.contains(TermuxGradleBridge.TERMUX_MCP_ARTIFACTS_FILE))
        assertTrue(copyScript.contains("BUILD_EC"))
        assertTrue(copyScript.contains("PIPESTATUS[0]"))
    }
}
