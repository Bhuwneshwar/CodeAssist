package dev.ide.core.build

/**
 * Pure-JVM specification, argument builder, environment generator, and bootstrap scripts for Androm Studio's
 * inbuilt **Ubuntu ARM64 (PRoot)** Linux environment — runs real `./gradlew` inside the app without requiring
 * the external Termux app, root, or Shizuku.
 *
 * Uses Android's sanctioned `nativeLibraryDir` execution model (`libproot.so` + `libproot_loader.so`,
 * extracted via `useLegacyPackaging = true`, 16 KB page-aligned on arm64-v8a).
 */
object EmbeddedLinuxSpec {

    const val PROOT_LIB_NAME = "libproot.so"
    const val PROOT_LOADER_LIB_NAME = "libproot_loader.so"

    const val ROOTFS_RELEASE_NAME = "Ubuntu Base 24.04.5 LTS (arm64)"
    const val ROOTFS_URL =
        "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz"
    const val ROOTFS_SHA256 =
        "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"

    const val CONTAINER_WORKSPACE = "/workspace"
    const val CONTAINER_ANDROID_SDK = "/opt/android-sdk"
    const val DEFAULT_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    const val DEFAULT_JVM_MAX_HEAP_MB = 1280

    data class ProotBinaryStatus(
        val prootPath: String,
        val loaderPath: String,
        val hasProot: Boolean,
        val hasLoader: Boolean,
    ) {
        val ready: Boolean get() = hasProot && hasLoader

        fun summary(): String = when {
            ready -> "PRoot runtime ready (arm64-v8a)"
            !hasProot && !hasLoader -> "PRoot binaries missing in this build (arm64-v8a only)."
            !hasProot -> "$PROOT_LIB_NAME missing in nativeLibraryDir."
            else -> "$PROOT_LOADER_LIB_NAME missing in nativeLibraryDir."
        }
    }

    /** Check whether the required PRoot executables were packaged & extracted into [nativeLibDir]. */
    fun checkBinaries(
        nativeLibDir: String,
        isExecutableFile: (String) -> Boolean,
    ): ProotBinaryStatus {
        val base = nativeLibDir.trimEnd('/', '\\')
        val prootPath = "$base/$PROOT_LIB_NAME"
        val loaderPath = "$base/$PROOT_LOADER_LIB_NAME"
        return ProotBinaryStatus(
            prootPath = prootPath,
            loaderPath = loaderPath,
            hasProot = base.isNotEmpty() && isExecutableFile(prootPath),
            hasLoader = base.isNotEmpty() && isExecutableFile(loaderPath),
        )
    }

    /**
     * Environment variables required for stable PRoot execution on Android 10–16 (`PROOT_NO_SECCOMP=1`
     * avoids seccomp/ptrace crashes; `PROOT_LOADER` points directly into `nativeLibraryDir`).
     */
    fun buildProotEnv(
        nativeLibDir: String,
        tmpDir: String,
        javaHome: String = "",
        androidHome: String = CONTAINER_ANDROID_SDK,
        extraEnv: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        val base = nativeLibDir.trimEnd('/', '\\')
        val env = LinkedHashMap<String, String>()
        env["PROOT_NO_SECCOMP"] = "1"
        env["PROOT_LOADER"] = "$base/$PROOT_LOADER_LIB_NAME"
        env["PROOT_TMP_DIR"] = tmpDir
        env["HOME"] = "/root"
        env["USER"] = "root"
        env["LANG"] = "C.UTF-8"
        env["TERM"] = "xterm-256color"
        env["PATH"] = if (javaHome.isNotBlank()) "$javaHome/bin:$DEFAULT_PATH" else DEFAULT_PATH
        if (javaHome.isNotBlank()) env["JAVA_HOME"] = javaHome
        if (androidHome.isNotBlank()) {
            env["ANDROID_HOME"] = androidHome
            env["ANDROID_SDK_ROOT"] = androidHome
        }
        env.putAll(extraEnv)
        return env
    }

    /**
     * Build the exact `argv` vector passed to `ProcessBuilder` / `NativePty` to launch [command] inside the
     * Ubuntu rootfs at [rootfsDir]. Projects are bind-mounted directly at `/workspace` — zero copying needed.
     */
    fun buildProotArgs(
        nativeLibDir: String,
        rootfsDir: String,
        tmpDir: String,
        command: List<String>,
        projectRoot: String = "",
        sdkDir: String = "",
        includeSdcard: Boolean = false,
        workDir: String = "",
        useLink2Symlink: Boolean = true,
    ): List<String> {
        require(rootfsDir.isNotBlank()) { "rootfsDir must not be blank" }
        require(tmpDir.isNotBlank()) { "tmpDir must not be blank" }
        require(command.isNotEmpty()) { "command must not be empty" }
        val base = nativeLibDir.trimEnd('/', '\\')
        val args = ArrayList<String>(24 + command.size)
        args += "$base/$PROOT_LIB_NAME"
        args += "-0"
        if (useLink2Symlink) args += "--link2symlink"
        args += "-r"
        args += rootfsDir
        args += "-b"
        args += "/dev"
        args += "-b"
        args += "/proc"
        args += "-b"
        args += "/sys"
        args += "-b"
        args += "$tmpDir:/tmp"
        if (includeSdcard) {
            args += "-b"
            args += "/sdcard:/sdcard"
        }
        if (sdkDir.isNotBlank()) {
            args += "-b"
            args += "$sdkDir:$CONTAINER_ANDROID_SDK"
        }
        if (projectRoot.isNotBlank()) {
            args += "-b"
            args += "$projectRoot:$CONTAINER_WORKSPACE"
        }
        val effectiveWorkDir = workDir.trim().ifBlank {
            if (projectRoot.isNotBlank()) CONTAINER_WORKSPACE else "/root"
        }
        args += "-w"
        args += effectiveWorkDir
        args.addAll(command)
        return args
    }

    /** Bootstrap configuration run inside Ubuntu right after rootfs extraction. */
    fun buildFirstBootScript(
        jvmMaxHeapMb: Int = DEFAULT_JVM_MAX_HEAP_MB,
        aapt2Path: String = "",
    ): String {
        val heap = jvmMaxHeapMb.coerceIn(512, 4096)
        return buildString {
            append("set -e\n")
            append("mkdir -p /etc /tmp /root/.gradle ").append(CONTAINER_ANDROID_SDK).append("\n")
            append("chmod 1777 /tmp || true\n")
            append("printf 'nameserver 8.8.8.8\\nnameserver 1.1.1.1\\n' > /etc/resolv.conf\n")
            append("grep -q 'localhost' /etc/hosts 2>/dev/null || printf '127.0.0.1 localhost\\n' >> /etc/hosts\n")
            append("cat <<'EOF' > /root/.gradle/gradle.properties\n")
            append("org.gradle.daemon=false\n")
            append("org.gradle.jvmargs=-Xmx").append(heap).append("m -Dfile.encoding=UTF-8\n")
            append("org.gradle.parallel=false\n")
            append("android.useAndroidX=true\n")
            if (aapt2Path.isNotBlank()) {
                append("android.aapt2FromMavenOverride=").append(aapt2Path.trim()).append("\n")
            }
            append("EOF\n")
            append("echo 'First-boot Ubuntu config complete.'\n")
        }
    }

    /** One-tap `apt-get` script installing OpenJDK 21 + Gradle (and optional NDK C/C++ tools) inside Ubuntu. */
    fun buildToolchainInstallScript(includeNdk: Boolean = false): String = buildString {
        append("set -e\n")
        append("export DEBIAN_FRONTEND=noninteractive\n")
        append("apt-get update -y\n")
        append("apt-get install -y --no-install-recommends ca-certificates curl unzip git openjdk-21-jdk gradle")
        if (includeNdk) {
            append(" clang cmake ninja-build build-essential")
        }
        append("\n")
        append("apt-get clean\n")
        append("java -version\n")
        append("gradle --version\n")
        append("echo 'Toolchain ready inside inbuilt Ubuntu.'\n")
    }

    /** Build the shell command executed inside `/workspace` for a real Gradle build inside inbuilt Ubuntu. */
    fun buildGradleCommandScript(
        rawCommand: String,
        useNoDaemon: Boolean = true,
        sdkDir: String = CONTAINER_ANDROID_SDK,
        aapt2Path: String = "",
    ): String {
        val base = rawCommand.trim().ifBlank { "./gradlew assembleDebug" }
        val isGradleCmd = base.startsWith("./gradlew") || base.startsWith("gradlew") || base.startsWith("gradle ") || base == "gradle"
        return buildString {
            append("set -o pipefail\n")
            if (sdkDir.isNotBlank()) {
                val qSdk = TermuxGradleBridge.shellQuote(sdkDir.trim())
                append("export ANDROID_HOME=").append(qSdk).append(" ANDROID_SDK_ROOT=").append(qSdk).append("\n")
                append("if [ ! -f local.properties ]; then printf 'sdk.dir=%s\\n' ").append(qSdk).append(" > local.properties; fi\n")
            }
            if (isGradleCmd) {
                val full = buildString {
                    append(base)
                    if (useNoDaemon && !base.contains("--no-daemon")) append(" --no-daemon")
                    val cleanAapt2 = aapt2Path.trim()
                    if (cleanAapt2.isNotEmpty() && !base.contains("android.aapt2FromMavenOverride")) {
                        append(" -Pandroid.aapt2FromMavenOverride=").append(TermuxGradleBridge.shellQuote(cleanAapt2))
                    }
                }
                append("if [ -f ./gradlew ]; then\n")
                append("  chmod +x ./gradlew 2>/dev/null || true\n")
                append("  exec ").append(full).append("\n")
                append("else\n")
                append("  echo '[info] ./gradlew not found; using Ubuntu gradle'\n")
                val fallback = full.replace(Regex("""^\.?/?gradlew\b"""), "gradle")
                append("  exec ").append(fallback).append("\n")
                append("fi\n")
            } else {
                append(base).append("\n")
            }
        }
    }
}
