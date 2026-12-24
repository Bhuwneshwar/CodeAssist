package dev.ide.core.build

/**
 * Pure-JVM command builder, environment detector, and setup-script generator for running real `./gradlew`
 * on an Android device without Cloud via the documented Termux `RUN_COMMAND` intent API or `proot-distro`
 * (Ubuntu/Debian), plus Local Shell and ADB Shell.
 *
 * Uses only sanctioned OS/Termux interfaces (never bypasses Android permissions or SELinux).
 */
object TermuxGradleBridge {

    const val TERMUX_PACKAGE = "com.termux"
    const val TERMUX_BASH_PATH = "/data/data/com.termux/files/usr/bin/bash"
    const val TERMUX_RUN_COMMAND_ACTION = "com.termux.RUN_COMMAND"
    const val TERMUX_RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
    const val TERMUX_RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"

    // Official Termux RunCommandService extras.
    const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"

    enum class Mode(val id: String) {
        TERMUX("termux"),
        PROOT("proot"),
        LOCAL("local"),
        ADB("adb"),
    }

    data class EnvInfo(
        val javaHome: String = "",
        val androidHome: String = "",
        val hasJava: Boolean = false,
        val hasGradle: Boolean = false,
        val hasProotDistro: Boolean = false,
        val hasAapt2: Boolean = false,
    ) {
        fun summary(): String {
            val parts = ArrayList<String>()
            parts.add("java=" + if (hasJava) "ok" else "missing")
            parts.add("gradle=" + if (hasGradle) "ok" else "missing")
            parts.add("proot-distro=" + if (hasProotDistro) "ok" else "missing")
            parts.add("aapt2=" + if (hasAapt2) "ok" else "missing")
            if (androidHome.isNotBlank()) parts.add("ANDROID_HOME=set")
            return parts.joinToString(" • ")
        }
    }

    /** Shell-safe single-quoting for POSIX `sh`/`bash`. */
    fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    /** Returns true if [path] resides in Android shared storage visible to Termux (with Storage permission). */
    fun isSharedStoragePath(path: String): Boolean {
        val p = path.trim()
        return p.startsWith("/sdcard/") || p == "/sdcard" ||
            p.startsWith("/storage/emulated/") ||
            p.startsWith("/data/data/com.termux/")
    }

    /**
     * Build the shell command string that executes [rawCommand] inside [projectDir] under [mode].
     * Automatically exports `ANDROID_HOME`/`ANDROID_SDK_ROOT` when [sdkDir] is supplied, appends `--no-daemon`
     * (recommended on mobile RAM), and injects `-Pandroid.aapt2FromMavenOverride=...` when [aapt2Override] is set.
     * When both [logFile] and [exitFile] are provided, stdout+stderr are teed to [logFile] and the exact exit
     * code is written to [exitFile].
     */
    fun buildCommand(
        rawCommand: String,
        projectDir: String = "",
        mode: Mode = Mode.TERMUX,
        distro: String = "ubuntu",
        sdkDir: String = "",
        aapt2Override: String = "",
        useNoDaemon: Boolean = true,
        logFile: String? = null,
        exitFile: String? = null,
    ): String {
        val base = rawCommand.trim().ifBlank { "./gradlew assembleDebug" }
        val isGradleCmd = base.startsWith("./gradlew") || base.startsWith("gradlew") || base.startsWith("gradle ") || base == "gradle"

        val adjustedCmd = buildString {
            append(base)
            if (isGradleCmd) {
                if (useNoDaemon && !base.contains("--no-daemon")) {
                    append(" --no-daemon")
                }
                val cleanAapt2 = aapt2Override.trim()
                if (cleanAapt2.isNotEmpty() && !base.contains("android.aapt2FromMavenOverride")) {
                    append(" -Pandroid.aapt2FromMavenOverride=")
                    append(shellQuote(cleanAapt2))
                }
            }
        }

        val inner = buildString {
            val cleanDir = projectDir.trim()
            if (cleanDir.isNotEmpty()) {
                append("cd ").append(shellQuote(cleanDir)).append(" && ")
            }
            val cleanSdk = sdkDir.trim()
            if (cleanSdk.isNotEmpty()) {
                val q = shellQuote(cleanSdk)
                append("export ANDROID_HOME=").append(q)
                    .append(" ANDROID_SDK_ROOT=").append(q)
                    .append(" && ")
            }
            if (isGradleCmd && (base.startsWith("./gradlew") || base.startsWith("gradlew"))) {
                append("if [ -f ./gradlew ]; then chmod +x ./gradlew 2>/dev/null || true; fi && ")
            }
            append(adjustedCmd)
        }

        val wrappedByMode = if (mode == Mode.PROOT) {
            val safeDistro = distro.trim().ifBlank { "ubuntu" }
            "proot-distro login " + shellQuote(safeDistro) + " --shared-tmp -- bash -lc " + shellQuote(inner)
        } else {
            inner
        }

        if (!logFile.isNullOrBlank() && !exitFile.isNullOrBlank()) {
            val qLog = shellQuote(logFile)
            val qExit = shellQuote(exitFile)
            return buildString {
                append("rm -f ").append(qExit).append(" && ")
                append("mkdir -p \"\$(dirname ").append(qLog).append(")\" && ")
                append(": > ").append(qLog).append(" && ")
                append("( ").append(wrappedByMode).append(" ) 2>&1 | tee -a ").append(qLog).append("; ")
                append("ec=\${PIPESTATUS[0]:-\$?}; ")
                append("echo \"\$ec\" > ").append(qExit).append("; ")
                append("exit \"\$ec\"")
            }
        }
        return wrappedByMode
    }

    /** Generate the `bash -lc` arguments array for Termux `RunCommandService`. */
    fun buildTermuxBashArgs(script: String): Array<String> = arrayOf("-lc", script)

    /**
     * Generate a user-controlled bootstrap script to install JDK + Gradle (and optionally `proot-distro`) inside
     * Termux so real `./gradlew` works offline on Android ARM64.
     */
    fun buildSetupScript(
        mode: Mode,
        distro: String = "ubuntu",
        sdkDir: String = "",
    ): String {
        val cleanDistro = distro.trim().ifBlank { "ubuntu" }
        return buildString {
            append("#!/data/data/com.termux/files/usr/bin/bash\n")
            append("set -e\n")
            append("echo '=== RebyB Code Assist: Termux/Proot Gradle Setup ==='\n")
            append("echo 'Tip: enable allow-external-apps = true in ~/.termux/termux.properties'\n")
            append("termux-setup-storage || true\n")
            append("pkg update -y\n")
            if (mode == Mode.PROOT) {
                append("pkg install -y proot-distro\n")
                append("proot-distro install ").append(shellQuote(cleanDistro)).append(" || true\n")
                append("proot-distro login ").append(shellQuote(cleanDistro)).append(" -- bash -lc ")
                    .append(shellQuote("apt-get update && apt-get install -y openjdk-21-jdk gradle unzip curl aapt2 || apt-get install -y openjdk-17-jdk gradle unzip curl"))
                    .append("\n")
            } else {
                append("pkg install -y openjdk-21 gradle aapt2 unzip curl || pkg install -y openjdk-17 gradle unzip curl\n")
            }
            if (sdkDir.isNotBlank()) {
                append("echo 'Using ANDROID_HOME=").append(sdkDir.replace("'", "")).append("'\n")
            } else {
                append("echo 'Set ANDROID_HOME / local.properties sdk.dir to your Android SDK path.'\n")
            }
            append("java -version || true\n")
            append("gradle --version || true\n")
            append("echo 'Setup complete. Return to RebyB Code Assist and tap Run.'\n")
        }
    }

    /**
     * Generate a user-controlled bootstrap script to install `clang`, `cmake`, and `ninja` inside Termux or
     * `proot-distro` for optional on-device NDK / native C++ builds.
     */
    fun buildNdkSetupScript(
        mode: Mode,
        distro: String = "ubuntu",
    ): String {
        val cleanDistro = distro.trim().ifBlank { "ubuntu" }
        return buildString {
            append("#!/data/data/com.termux/files/usr/bin/bash\n")
            append("set -e\n")
            append("echo '=== RebyB Code Assist: Termux/Proot NDK (clang + cmake) Setup ==='\n")
            append("termux-setup-storage || true\n")
            append("pkg update -y\n")
            if (mode == Mode.PROOT) {
                append("pkg install -y proot-distro\n")
                append("proot-distro install ").append(shellQuote(cleanDistro)).append(" || true\n")
                append("proot-distro login ").append(shellQuote(cleanDistro)).append(" -- bash -lc ")
                    .append(shellQuote("apt-get update && apt-get install -y clang cmake ninja-build build-essential"))
                    .append("\n")
            } else {
                append("pkg install -y clang cmake ninja make\n")
            }
            append("clang --version || true\n")
            append("cmake --version || true\n")
            append("echo 'NDK toolchain setup complete.'\n")
        }
    }

    /** Inspect environment variables + PATH executables without spawning heavy processes. */
    fun detectEnvironmentHints(
        env: Map<String, String> = System.getenv(),
        hasExecutable: (String) -> Boolean = { name -> defaultHasExecutable(name, env["PATH"].orEmpty()) },
    ): EnvInfo {
        val javaHome = env["JAVA_HOME"].orEmpty()
        val androidHome = env["ANDROID_HOME"].orEmpty().ifBlank { env["ANDROID_SDK_ROOT"].orEmpty() }
        return EnvInfo(
            javaHome = javaHome,
            androidHome = androidHome,
            hasJava = hasExecutable("java") || (javaHome.isNotBlank() && java.io.File(javaHome, "bin/java").canExecute()),
            hasGradle = hasExecutable("gradle"),
            hasProotDistro = hasExecutable("proot-distro"),
            hasAapt2 = hasExecutable("aapt2"),
        )
    }

    private fun defaultHasExecutable(name: String, pathEnv: String): Boolean {
        val dirs = pathEnv.split(java.io.File.pathSeparatorChar).filter { it.isNotBlank() }
        return dirs.any { dir ->
            val f = java.io.File(dir, name)
            f.isFile && f.canExecute()
        }
    }
}
