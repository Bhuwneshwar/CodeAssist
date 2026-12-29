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
    const val CONTAINER_ANDROM_BIN = "/opt/androm-bin"
    const val CONTAINER_BUNDLED_AAPT2 = "$CONTAINER_ANDROM_BIN/libaapt2.so"
    const val CMDLINE_TOOLS_URL =
        "https://dl.google.com/android/repository/commandlinetools-linux_latest.zip"
    const val DEFAULT_ANDROID_PLATFORM = "platforms;android-36"
    const val DEFAULT_BUILD_TOOLS = "build-tools;36.0.0"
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
        bundledAapt2HostPath: String = "",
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
        if (bundledAapt2HostPath.isNotBlank()) {
            args += "-b"
            args += "$bundledAapt2HostPath:$CONTAINER_BUNDLED_AAPT2"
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
        append("apt-get install -y --no-install-recommends ca-certificates ca-certificates-java curl unzip git openjdk-21-jdk gradle")
        if (includeNdk) {
            append(" clang cmake ninja-build build-essential")
        }
        append("\n")
        append("if command -v update-ca-certificates >/dev/null 2>&1; then update-ca-certificates --fresh >/dev/null 2>&1 || true; fi\n")
        append("apt-get clean\n")
        append("java -version\n")
        append("gradle --version\n")
        append("echo 'Toolchain ready inside inbuilt Ubuntu.'\n")
    }

    /** Repair missing or unreadable CA bundles (`curl` exit 77 / Java PKIX errors) inside Ubuntu PRoot. */
    fun buildCaCertRepairScript(): String = buildString {
        append("set -e\n")
        append("export DEBIAN_FRONTEND=noninteractive\n")
        append("apt-get update -y\n")
        append("apt-get install -y --no-install-recommends --reinstall ca-certificates ca-certificates-java\n")
        append("update-ca-certificates --fresh\n")
        append("ls -l /etc/ssl/certs/ca-certificates.crt\n")
        append("echo 'SSL CA certificates repaired.'\n")
    }

    /** Repair half-configured `dpkg` / `apt-get` state (exit 100) inside Ubuntu PRoot. */
    fun buildDpkgRepairScript(): String = buildString {
        append("set -o pipefail\n")
        append("export DEBIAN_FRONTEND=noninteractive\n")
        append("dpkg --configure -a || apt-get -f install -y || true\n")
        append("if command -v update-ca-certificates >/dev/null 2>&1; then update-ca-certificates --fresh >/dev/null 2>&1 || true; fi\n")
        append("echo 'dpkg repair finished.'\n")
    }

    /**
     * Install Google's Java-based Android SDK `cmdline-tools` plus platform/build-tools directly into
     * `/opt/android-sdk` inside the Ubuntu rootfs, configuring Gradle to use [aapt2Path] (typically
     * Androm Studio's statically-linked ARM64 `libaapt2.so`) so builds never hit x86_64 `Exec format error`.
     *
     * Reuses `/tmp/cmdline-tools.zip` when already downloaded by the Android host JVM (avoiding PRoot
     * `curl` SSL exit 77), and skips `apt-get` when `unzip`/CA certs are already present so a dirty
     * `dpkg` state (exit 100) does not block SDK installation.
     */
    fun buildSdkInstallScript(
        platformPackage: String = DEFAULT_ANDROID_PLATFORM,
        buildToolsPackage: String = DEFAULT_BUILD_TOOLS,
        includePlatformTools: Boolean = true,
        aapt2Path: String = CONTAINER_BUNDLED_AAPT2,
    ): String = buildString {
        val qPlatform = TermuxGradleBridge.shellQuote(platformPackage.trim())
        val qBuildTools = TermuxGradleBridge.shellQuote(buildToolsPackage.trim())
        val qSdk = TermuxGradleBridge.shellQuote(CONTAINER_ANDROID_SDK)
        append("set -e\n")
        append("export DEBIAN_FRONTEND=noninteractive\n")
        append("export ANDROID_HOME=").append(qSdk).append(" ANDROID_SDK_ROOT=").append(qSdk).append("\n")
        append("SDKMANAGER=").append(CONTAINER_ANDROID_SDK).append("/cmdline-tools/latest/bin/sdkmanager\n")
        append("NEED_PKGS=\"\"\n")
        append("if [ ! -x \"\$SDKMANAGER\" ]; then\n")
        append("  command -v unzip >/dev/null 2>&1 || NEED_PKGS=\"\$NEED_PKGS unzip\"\n")
        append("  if [ ! -s /tmp/cmdline-tools.zip ] && ! command -v curl >/dev/null 2>&1; then NEED_PKGS=\"\$NEED_PKGS curl\"; fi\n")
        append("fi\n")
        append("if [ ! -s /etc/ssl/certs/ca-certificates.crt ] || [ ! -s /etc/ssl/certs/java/cacerts ]; then\n")
        append("  NEED_PKGS=\"\$NEED_PKGS ca-certificates ca-certificates-java\"\n")
        append("fi\n")
        append("if [ -n \"\$NEED_PKGS\" ]; then\n")
        append("  echo \"[sdk] Checking missing packages:\$NEED_PKGS\"\n")
        append("  dpkg --configure -a >/dev/null 2>&1 || true\n")
        append("  (apt-get update -y && apt-get install -y --no-install-recommends \$NEED_PKGS) || echo '[warn] apt-get/dpkg returned an error — continuing with existing tools'\n")
        append("  if command -v update-ca-certificates >/dev/null 2>&1 && [ ! -s /etc/ssl/certs/java/cacerts ]; then update-ca-certificates --fresh >/dev/null 2>&1 || true; fi\n")
        append("fi\n")
        append("if [ -s /etc/ssl/certs/ca-certificates.crt ]; then\n")
        append("  export SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt CURL_CA_BUNDLE=/etc/ssl/certs/ca-certificates.crt\n")
        append("fi\n")
        append("mkdir -p ").append(CONTAINER_ANDROID_SDK).append("/cmdline-tools /tmp\n")
        append("if [ ! -x \"\$SDKMANAGER\" ]; then\n")
        append("  if [ ! -s /tmp/cmdline-tools.zip ]; then\n")
        append("    if ! command -v curl >/dev/null 2>&1; then\n")
        append("      echo '[error] Neither /tmp/cmdline-tools.zip nor curl is available. Tap Fix dpkg or retry SDK install.'\n")
        append("      exit 1\n")
        append("    fi\n")
        append("    echo '[sdk] Downloading Android command-line tools…'\n")
        append("    curl -fSL -o /tmp/cmdline-tools.zip ").append(TermuxGradleBridge.shellQuote(CMDLINE_TOOLS_URL)).append("\n")
        append("  else\n")
        append("    echo '[sdk] Using pre-downloaded /tmp/cmdline-tools.zip'\n")
        append("  fi\n")
        append("  if ! command -v unzip >/dev/null 2>&1; then\n")
        append("    echo '[error] unzip is missing and apt-get/dpkg failed. Tap Fix dpkg first.'\n")
        append("    exit 1\n")
        append("  fi\n")
        append("  rm -rf ").append(CONTAINER_ANDROID_SDK).append("/cmdline-tools/latest /tmp/cmdline-extract\n")
        append("  mkdir -p /tmp/cmdline-extract\n")
        append("  unzip -q -o /tmp/cmdline-tools.zip -d /tmp/cmdline-extract\n")
        append("  mv /tmp/cmdline-extract/cmdline-tools ").append(CONTAINER_ANDROID_SDK).append("/cmdline-tools/latest\n")
        append("  rm -rf /tmp/cmdline-tools.zip /tmp/cmdline-extract\n")
        append("fi\n")
        append("echo '[sdk] Accepting Android SDK licenses…'\n")
        append("yes | \"\$SDKMANAGER\" --sdk_root=").append(qSdk).append(" --licenses >/dev/null || true\n")
        append("echo '[sdk] Installing ").append(platformPackage.trim()).append(" & ").append(buildToolsPackage.trim()).append("…'\n")
        append("\"\$SDKMANAGER\" --sdk_root=").append(qSdk)
        if (includePlatformTools) append(" 'platform-tools'")
        append(" ").append(qPlatform).append(" ").append(qBuildTools).append("\n")
        val cleanAapt2 = aapt2Path.trim()
        if (cleanAapt2.isNotEmpty()) {
            append("mkdir -p /root/.gradle\n")
            append("touch /root/.gradle/gradle.properties\n")
            append("grep -v '^android\\.aapt2FromMavenOverride=' /root/.gradle/gradle.properties > /tmp/gp.tmp || true\n")
            append("printf 'android.aapt2FromMavenOverride=%s\\n' ").append(TermuxGradleBridge.shellQuote(cleanAapt2)).append(" >> /tmp/gp.tmp\n")
            append("mv /tmp/gp.tmp /root/.gradle/gradle.properties\n")
        }
        append("echo 'Android SDK ready inside /opt/android-sdk.'\n")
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
