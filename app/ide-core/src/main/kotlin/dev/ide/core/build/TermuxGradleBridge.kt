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

    // Shared TermuxMCP-compatible directory on shared storage for env discovery, staging, logs, and outputs.
    const val TERMUX_MCP_DIR = "/sdcard/termux-mcp"
    const val TERMUX_MCP_ENV_FILE = "$TERMUX_MCP_DIR/androm-env.json"
    const val TERMUX_MCP_GRADLE_LOG = "$TERMUX_MCP_DIR/gradle.log"
    const val TERMUX_MCP_EXIT_FILE = "$TERMUX_MCP_DIR/androm-gradle.exit"
    const val TERMUX_MCP_ARTIFACTS_FILE = "$TERMUX_MCP_DIR/androm-artifacts.txt"
    const val TERMUX_MCP_WORKSPACE_DIR = "$TERMUX_MCP_DIR/workspace"
    const val TERMUX_MCP_OUT_DIR = "$TERMUX_MCP_DIR/out"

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

    /** Environment snapshot probed from inside real Termux (compatible with TermuxMCP's layout). */
    data class TermuxEnvReport(
        val javaHome: String = "",
        val androidHome: String = "",
        val aapt2Path: String = "",
        val javaVersion: String = "",
        val gradleVersion: String = "",
        val aapt2Version: String = "",
        val sdkPlatforms: List<String> = emptyList(),
        val buildTools: List<String> = emptyList(),
        val ndkVersions: List<String> = emptyList(),
        val hasJava: Boolean = false,
        val hasGradle: Boolean = false,
        val hasAapt2: Boolean = false,
        val hasProotDistro: Boolean = false,
        val allowExternalApps: Boolean = false,
        val updatedAtMs: Long = 0L,
    ) {
        val readyBuild: Boolean get() = hasJava && (hasGradle || androidHome.isNotBlank()) && hasAapt2

        fun summary(): String {
            val parts = ArrayList<String>()
            parts += if (hasJava) "Java=${javaVersion.ifBlank { "ok" }}" else "Java=missing"
            parts += if (hasGradle) "Gradle=${gradleVersion.ifBlank { "ok" }}" else "Gradle=missing"
            if (sdkPlatforms.isNotEmpty()) parts += "SDK=${sdkPlatforms.joinToString(",") { it.removePrefix("android-") }}"
            else if (androidHome.isNotBlank()) parts += "SDK=set"
            parts += if (hasAapt2) "aapt2=ok" else "aapt2=missing"
            if (ndkVersions.isNotEmpty()) parts += "NDK=${ndkVersions.last()}"
            if (hasProotDistro) parts += "proot=ok"
            return parts.joinToString(" • ")
        }
    }

    /** Sanitize a project directory name for safe POSIX paths inside `$HOME/androm-builds/` and `/sdcard/termux-mcp/`. */
    fun sanitizeProjectName(raw: String): String {
        val cleaned = raw.trim()
            .replace(Regex("""[^A-Za-z0-9._-]+"""), "-")
            .trim('-', '.')
        return cleaned.ifBlank { "project" }.take(64)
    }

    /** Parse the JSON snapshot written by [buildEnvProbeScript] (tolerant flat/array reader, zero Android deps). */
    fun parseEnvReportJson(raw: String): TermuxEnvReport? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
        return runCatching {
            val root = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }
                .parseToJsonElement(trimmed)
            val obj = root as? kotlinx.serialization.json.JsonObject ?: return null
            fun str(k: String): String = (obj[k] as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { !it.isString || it.content != "null" }?.content?.trim().orEmpty()
            fun bool(k: String): Boolean = str(k).equals("true", ignoreCase = true)
            fun arr(k: String): List<String> = (obj[k] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()?.takeIf(String::isNotEmpty) }
                .orEmpty()
            val javaHome = str("java_home")
            val androidHome = str("android_home")
            val aapt2Path = str("aapt2_path")
            TermuxEnvReport(
                javaHome = javaHome,
                androidHome = androidHome,
                aapt2Path = aapt2Path,
                javaVersion = str("java_version"),
                gradleVersion = str("gradle_version"),
                aapt2Version = str("aapt2_version"),
                sdkPlatforms = arr("sdk_platforms"),
                buildTools = arr("build_tools"),
                ndkVersions = arr("ndk_versions"),
                hasJava = bool("has_java") || javaHome.isNotBlank(),
                hasGradle = bool("has_gradle") || str("gradle_version").isNotBlank(),
                hasAapt2 = bool("has_aapt2") || aapt2Path.isNotBlank(),
                hasProotDistro = bool("has_proot_distro"),
                allowExternalApps = bool("allow_external_apps"),
                updatedAtMs = str("updated_at_ms").toLongOrNull() ?: 0L,
            )
        }.getOrNull()
    }

    /**
     * Build a fast Termux probe script that inspects the real Termux environment (OpenJDK, Gradle, Android SDK,
     * highest `build-tools/<version>/aapt2`, NDK, `proot-distro`, `allow-external-apps`) and writes JSON to [outFile].
     */
    fun buildEnvProbeScript(outFile: String = TERMUX_MCP_ENV_FILE): String {
        val qOut = shellQuote(outFile)
        val qDir = shellQuote(outFile.substringBeforeLast('/', TERMUX_MCP_DIR))
        return buildString {
            append("mkdir -p ").append(qDir).append("\n")
            append("JH=\"\${JAVA_HOME:-}\"\n")
            append("if [ -z \"\$JH\" ]; then\n")
            append("  for cand in \"\$PREFIX/lib/jvm/java-21-openjdk\" \"\$PREFIX/lib/jvm/java-17-openjdk\" \"\$PREFIX\"/lib/jvm/java-*-openjdk; do\n")
            append("    if [ -x \"\$cand/bin/java\" ]; then JH=\"\$cand\"; break; fi\n")
            append("  done\n")
            append("fi\n")
            append("if [ -n \"\$JH\" ]; then export JAVA_HOME=\"\$JH\" PATH=\"\$JH/bin:\$PATH\"; fi\n")
            append("AH=\"\${ANDROID_HOME:-\${ANDROID_SDK_ROOT:-}}\"\n")
            append("if [ -z \"\$AH\" ] && [ -d \"\$HOME/android-sdk\" ]; then AH=\"\$HOME/android-sdk\"; fi\n")
            append("if [ -n \"\$AH\" ]; then export ANDROID_HOME=\"\$AH\" ANDROID_SDK_ROOT=\"\$AH\" PATH=\"\$AH/cmdline-tools/latest/bin:\$AH/platform-tools:\$PATH\"; fi\n")
            append("AAPT2=\"\"\n")
            append("if [ -n \"\$AH\" ] && [ -d \"\$AH/build-tools\" ]; then\n")
            append("  AAPT2=\"\$(ls -1 \"\$AH\"/build-tools/*/aapt2 2>/dev/null | sort -V | tail -n 1 || true)\"\n")
            append("fi\n")
            append("if [ -z \"\$AAPT2\" ]; then AAPT2=\"\$(command -v aapt2 2>/dev/null || true)\"; fi\n")
            append("JAVA_BIN=\"\$(command -v java 2>/dev/null || true)\"\n")
            append("GRADLE_BIN=\"\$(command -v gradle 2>/dev/null || true)\"\n")
            append("PROOT_BIN=\"\$(command -v proot-distro 2>/dev/null || true)\"\n")
            append("JAVA_VER=\"\"\n")
            append("if [ -n \"\$JAVA_BIN\" ]; then JAVA_VER=\"\$(java -version 2>&1 | head -n 1 | sed -n 's/.*\"\\([^\"]*\\)\".*/\\1/p')\"; fi\n")
            append("GRADLE_VER=\"\"\n")
            append("if [ -n \"\$GRADLE_BIN\" ]; then GRADLE_VER=\"\$(gradle -v 2>/dev/null | awk '/^Gradle /{print \$2; exit}')\"; fi\n")
            append("AAPT2_VER=\"\"\n")
            append("if [ -n \"\$AAPT2\" ] && [ -x \"\$AAPT2\" ]; then AAPT2_VER=\"\$(\"\$AAPT2\" version 2>&1 | head -n 1)\"; fi\n")
            append("EXT_OK=\"false\"\n")
            append("if grep -Eq '^[[:space:]]*allow-external-apps[[:space:]]*=[[:space:]]*true' \"\$HOME/.termux/termux.properties\" 2>/dev/null; then EXT_OK=\"true\"; fi\n")
            append("to_json_arr() { first=1; printf '['; for x in \"\$@\"; do [ -n \"\$x\" ] || continue; if [ \$first -eq 0 ]; then printf ','; fi; first=0; esc=\"\$(printf '%s' \"\$x\" | sed 's/\\\\/\\\\\\\\/g; s/\"/\\\\\"/g')\"; printf '\"%s\"' \"\$esc\"; done; printf ']'; }\n")
            append("PLATS=\"\"; [ -n \"\$AH\" ] && [ -d \"\$AH/platforms\" ] && PLATS=\"\$(ls -1 \"\$AH/platforms\" 2>/dev/null | grep '^android-' | sort -V || true)\"\n")
            append("BTS=\"\"; [ -n \"\$AH\" ] && [ -d \"\$AH/build-tools\" ] && BTS=\"\$(ls -1 \"\$AH/build-tools\" 2>/dev/null | sort -V || true)\"\n")
            append("NDKS=\"\"; [ -n \"\$AH\" ] && [ -d \"\$AH/ndk\" ] && NDKS=\"\$(ls -1 \"\$AH/ndk\" 2>/dev/null | sort -V || true)\"\n")
            append("esc() { printf '%s' \"\$1\" | sed 's/\\\\/\\\\\\\\/g; s/\"/\\\\\"/g'; }\n")
            append("NOW_MS=\"\$(date +%s000 2>/dev/null || echo 0)\"\n")
            append("TMP_OUT=").append(qOut).append(".tmp\n")
            append("{\n")
            append("  printf '{\\n'\n")
            append("  printf '  \"java_home\": \"%s\",\\n' \"\$(esc \"\$JH\")\"\n")
            append("  printf '  \"android_home\": \"%s\",\\n' \"\$(esc \"\$AH\")\"\n")
            append("  printf '  \"aapt2_path\": \"%s\",\\n' \"\$(esc \"\$AAPT2\")\"\n")
            append("  printf '  \"java_version\": \"%s\",\\n' \"\$(esc \"\$JAVA_VER\")\"\n")
            append("  printf '  \"gradle_version\": \"%s\",\\n' \"\$(esc \"\$GRADLE_VER\")\"\n")
            append("  printf '  \"aapt2_version\": \"%s\",\\n' \"\$(esc \"\$AAPT2_VER\")\"\n")
            append("  printf '  \"sdk_platforms\": '; to_json_arr \$PLATS; printf ',\\n'\n")
            append("  printf '  \"build_tools\": '; to_json_arr \$BTS; printf ',\\n'\n")
            append("  printf '  \"ndk_versions\": '; to_json_arr \$NDKS; printf ',\\n'\n")
            append("  printf '  \"has_java\": %s,\\n' \"\$([ -n \"\$JAVA_BIN\" ] && echo true || echo false)\"\n")
            append("  printf '  \"has_gradle\": %s,\\n' \"\$([ -n \"\$GRADLE_BIN\" ] && echo true || echo false)\"\n")
            append("  printf '  \"has_aapt2\": %s,\\n' \"\$([ -n \"\$AAPT2\" ] && echo true || echo false)\"\n")
            append("  printf '  \"has_proot_distro\": %s,\\n' \"\$([ -n \"\$PROOT_BIN\" ] && echo true || echo false)\"\n")
            append("  printf '  \"allow_external_apps\": %s,\\n' \"\$EXT_OK\"\n")
            append("  printf '  \"updated_at_ms\": %s\\n' \"\$NOW_MS\"\n")
            append("  printf '}\\n'\n")
            append("} > \"\$TMP_OUT\" && mv -f \"\$TMP_OUT\" ").append(qOut).append("\n")
        }
    }

    /**
     * Build a complete Termux/Proot script that:
     * 1. Auto-detects `JAVA_HOME`, `ANDROID_HOME`, and ARM64 `aapt2` inside Termux (respecting overrides).
     * 2. Copies the project from [sourceDir] into native Termux `$HOME/androm-builds/<projectName>` (fast, no `noexec`,
     *    while preserving `.gradle`/`build` incremental caches).
     * 3. Writes `local.properties` `sdk.dir` if absent, ensures `./gradlew` is executable (or falls back to `gradle`).
     * 4. Runs [rawCommand] streaming live logs to [logFile], records exit code to [exitFile], and copies built APKs/AABs
     *    to [outDir] + lists them in [artifactsFile].
     */
    fun buildCopyAndBuildScript(
        sourceDir: String,
        projectName: String,
        rawCommand: String,
        mode: Mode = Mode.TERMUX,
        distro: String = "ubuntu",
        sdkDirOverride: String = "",
        aapt2Override: String = "",
        useNoDaemon: Boolean = true,
        logFile: String = TERMUX_MCP_GRADLE_LOG,
        exitFile: String = TERMUX_MCP_EXIT_FILE,
        artifactsFile: String = TERMUX_MCP_ARTIFACTS_FILE,
        outDir: String = TERMUX_MCP_OUT_DIR,
    ): String {
        val safeName = sanitizeProjectName(projectName)
        val base = rawCommand.trim().ifBlank { "./gradlew assembleDebug" }
        val isGradleCmd = base.startsWith("./gradlew") || base.startsWith("gradlew") || base.startsWith("gradle ") || base == "gradle"
        val qSrc = shellQuote(sourceDir.trim())
        val qSdkOverride = shellQuote(sdkDirOverride.trim())
        val qAapt2Override = shellQuote(aapt2Override.trim())
        val qLog = shellQuote(logFile)
        val qExit = shellQuote(exitFile)
        val qArtifacts = shellQuote(artifactsFile)
        val qOutDir = shellQuote("$outDir/$safeName")

        val extraFlags = buildString {
            if (isGradleCmd && useNoDaemon && !base.contains("--no-daemon")) {
                append(" --no-daemon")
            }
        }
        val passAutoAapt2 = isGradleCmd && !base.contains("android.aapt2FromMavenOverride")

        val inner = buildString {
            append("set -o pipefail\n")
            // Resolve JAVA_HOME / ANDROID_HOME / AAPT2 automatically inside Termux
            append("JH=\"\${JAVA_HOME:-}\"\n")
            append("if [ -z \"\$JH\" ]; then\n")
            append("  for cand in \"\$PREFIX/lib/jvm/java-21-openjdk\" \"\$PREFIX/lib/jvm/java-17-openjdk\" \"\$PREFIX\"/lib/jvm/java-*-openjdk; do\n")
            append("    if [ -x \"\$cand/bin/java\" ]; then JH=\"\$cand\"; break; fi\n")
            append("  done\n")
            append("fi\n")
            append("if [ -n \"\$JH\" ]; then export JAVA_HOME=\"\$JH\" PATH=\"\$JH/bin:\$PATH\"; fi\n")
            append("AH=").append(qSdkOverride).append("\n")
            append("if [ -z \"\$AH\" ]; then AH=\"\${ANDROID_HOME:-\${ANDROID_SDK_ROOT:-}}\"; fi\n")
            append("if [ -z \"\$AH\" ] && [ -d \"\$HOME/android-sdk\" ]; then AH=\"\$HOME/android-sdk\"; fi\n")
            append("if [ -n \"\$AH\" ]; then export ANDROID_HOME=\"\$AH\" ANDROID_SDK_ROOT=\"\$AH\" PATH=\"\$AH/cmdline-tools/latest/bin:\$AH/platform-tools:\$PATH\"; fi\n")
            append("AAPT2=").append(qAapt2Override).append("\n")
            append("if [ -z \"\$AAPT2\" ] && [ -n \"\$AH\" ] && [ -d \"\$AH/build-tools\" ]; then\n")
            append("  AAPT2=\"\$(ls -1 \"\$AH\"/build-tools/*/aapt2 2>/dev/null | sort -V | tail -n 1 || true)\"\n")
            append("fi\n")
            append("if [ -z \"\$AAPT2\" ]; then AAPT2=\"\$(command -v aapt2 2>/dev/null || true)\"; fi\n")
            append("echo \"=== Androm Studio -> Termux Build (").append(safeName).append(") ===\"\n")
            append("echo \"JAVA_HOME=\${JAVA_HOME:-unset} | ANDROID_HOME=\${ANDROID_HOME:-unset} | AAPT2=\${AAPT2:-auto}\"\n")

            // Mirror project into fast native Termux $HOME/androm-builds/<safeName> (preserves .gradle/build caches)
            append("SRC=").append(qSrc).append("\n")
            append("DEST=\"\$HOME/androm-builds/").append(safeName).append("\"\n")
            append("if [ -z \"\$SRC\" ] || [ ! -d \"\$SRC\" ]; then echo \"[error] Source project dir not accessible from Termux: \$SRC\"; exit 2; fi\n")
            append("mkdir -p \"\$DEST\"\n")
            append("if [ \"\$(realpath \"\$SRC\" 2>/dev/null || echo \"\$SRC\")\" != \"\$(realpath \"\$DEST\" 2>/dev/null || echo \"\$DEST\")\" ]; then\n")
            append("  echo \"Syncing project to Termux native dir: \$DEST\"\n")
            append("  tar -C \"\$SRC\" --exclude=./build --exclude=./app/build --exclude=./.gradle --exclude=./.git --exclude=./.codeassist_gradle -cf - . | tar -C \"\$DEST\" -xf -\n")
            append("fi\n")
            append("cd \"\$DEST\"\n")
            append("if [ -n \"\$AH\" ] && [ ! -f local.properties ]; then printf 'sdk.dir=%s\\n' \"\$AH\" > local.properties; fi\n")

            // Choose ./gradlew when present, else fall back to system `gradle`
            append("BUILD_EC=0\n")
            if (isGradleCmd) {
                append("CMD=").append(shellQuote(base + extraFlags)).append("\n")
                if (passAutoAapt2) {
                    append("if [ -n \"\$AAPT2\" ]; then CMD=\"\$CMD -Pandroid.aapt2FromMavenOverride=\\\"\$AAPT2\\\"\"; fi\n")
                }
                append("if [ -f ./gradlew ]; then\n")
                append("  chmod +x ./gradlew 2>/dev/null || true\n")
                append("else\n")
                append("  echo \"[info] ./gradlew not found; using Termux gradle\"\n")
                append("  CMD=\"\$(printf '%s' \"\$CMD\" | sed -E 's|^\\./gradlew|gradle|; s|^gradlew|gradle|')\"\n")
                append("fi\n")
                append("echo \"$ \$CMD\"\n")
                append("eval \"\$CMD\" || BUILD_EC=\$?\n")
            } else {
                append("echo \"$ ").append(base.replace("\"", "\\\"")).append("\"\n")
                append(base).append(" || BUILD_EC=\$?\n")
            }

            // Collect built APKs/AABs back to shared storage only on success so stale artifacts are not surfaced.
            append("if [ \"\$BUILD_EC\" -eq 0 ]; then\n")
            append("  mkdir -p ").append(qOutDir).append(" && : > ").append(qArtifacts).append("\n")
            append("  find . \\( -path '*/build/outputs/apk/*.apk' -o -path '*/build/outputs/bundle/*/*.aab' \\) -type f 2>/dev/null | sort | while IFS= read -r art; do\n")
            append("    bn=\"\$(basename \"\$art\")\"\n")
            append("    cp -f \"\$art\" ").append(qOutDir).append("/\"\$bn\" 2>/dev/null && printf '%s\\n' ").append(qOutDir).append("/\"\$bn\" >> ").append(qArtifacts).append(" || true\n")
            append("  done\n")
            append("  if [ -s ").append(qArtifacts).append(" ]; then echo '=== Built Artifacts ==='; cat ").append(qArtifacts).append("; fi\n")
            append("fi\n")
            append("exit \"\$BUILD_EC\"\n")
        }

        val wrappedByMode = if (mode == Mode.PROOT) {
            val safeDistro = distro.trim().ifBlank { "ubuntu" }
            "proot-distro login " + shellQuote(safeDistro) + " --shared-tmp -- bash -lc " + shellQuote(inner)
        } else {
            inner
        }

        return buildString {
            append("rm -f ").append(qExit).append(" ").append(qArtifacts).append(" && ")
            append("mkdir -p \"\$(dirname ").append(qLog).append(")\" && ")
            append(": > ").append(qLog).append(" && ")
            append("( ").append(wrappedByMode).append(" ) 2>&1 | tee -a ").append(qLog).append("; ")
            append("ec=\${PIPESTATUS[0]:-\$?}; ")
            append("echo \"\$ec\" > ").append(qExit).append("; ")
            append("exit \"\$ec\"")
        }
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
            append("echo '=== Androm Studio: Termux/Proot Gradle Setup ==='\n")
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
            append("echo 'Setup complete. Return to Androm Studio and tap Run.'\n")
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
            append("echo '=== Androm Studio: Termux/Proot NDK (clang + cmake) Setup ==='\n")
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
