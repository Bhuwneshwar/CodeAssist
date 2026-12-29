package dev.ide.core.build

import java.io.File
import java.nio.file.Files

/**
 * Pure-JVM Gradle failure diagnostics, project readiness scanner, and symlink-safe storage estimator for
 * Androm Studio's inbuilt **Ubuntu ARM64 (PRoot)** environment.
 */
object EmbeddedLinuxDiagnostics {

    enum class HintAction {
        NONE,
        INSTALL_SDK_API,
        INSTALL_JDK_GRADLE,
        LOWER_HEAP,
        USE_BUNDLED_AAPT2,
        FIX_DNS,
        FIX_CA_CERTS,
        REPAIR_DPKG,
        CHMOD_GRADLEW,
    }

    data class BuildHint(
        val id: String,
        val title: String,
        val detail: String,
        val action: HintAction = HintAction.NONE,
        val apiLevel: Int = 36,
    )

    data class ProjectReadiness(
        val hasGradlew: Boolean,
        val hasSettingsGradle: Boolean,
        val hasBuildGradle: Boolean,
        val hasLocalProperties: Boolean,
        val compileSdk: Int?,
    ) {
        val ready: Boolean get() = hasSettingsGradle || hasBuildGradle

        fun summary(): String = when {
            !ready -> "No Gradle build files found in current project."
            compileSdk != null && hasGradlew -> "Gradle project ready • ./gradlew found • compileSdk $compileSdk"
            compileSdk != null -> "Gradle project ready • will use Ubuntu gradle • compileSdk $compileSdk"
            hasGradlew -> "Gradle project ready • ./gradlew found"
            else -> "Gradle project ready • will use Ubuntu gradle"
        }
    }

    data class DiskUsage(
        val rootfsBytes: Long,
        val gradleCacheBytes: Long,
        val sdkBytes: Long,
    )

    private val missingPlatformRegex = Regex("""platforms;android-(\d{2})""")
    private val compileSdkRegex = Regex("""\bcompileSdk(?:Version)?\s*(?:=\s*|\s+)(?:release\()?(\d{2})""")

    /** Inspect Gradle/PRoot output lines and return deduplicated, actionable fix hints. */
    fun diagnose(lines: List<String>): List<BuildHint> {
        if (lines.isEmpty()) return emptyList()
        val text = lines.joinToString("\n")
        val lower = text.lowercase()
        val hints = LinkedHashMap<String, BuildHint>()

        if (lower.contains("exec format error") && lower.contains("aapt2")) {
            hints["aapt2"] = BuildHint(
                id = "aapt2",
                title = "ARM64 aapt2 override needed",
                detail = "Google's x86_64 aapt2 cannot run on ARM64. Leave AAPT2 Override blank to auto-bind Androm Studio's bundled ARM64 libaapt2.so.",
                action = HintAction.USE_BUNDLED_AAPT2,
            )
        }

        val missingSdkMatch = missingPlatformRegex.find(text)
        if (missingSdkMatch != null && (lower.contains("failed to find") || lower.contains("not found") || lower.contains("could not find"))) {
            val api = missingSdkMatch.groupValues[1].toIntOrNull() ?: 36
            hints["missing-platform-$api"] = BuildHint(
                id = "missing-platform-$api",
                title = "Missing Android SDK Platform $api",
                detail = "Install platforms;android-$api into /opt/android-sdk to match this project's compileSdk.",
                action = HintAction.INSTALL_SDK_API,
                apiLevel = api,
            )
        } else if (lower.contains("sdk location not found")) {
            hints["sdk-missing"] = BuildHint(
                id = "sdk-missing",
                title = "Android SDK not configured",
                detail = "Tap 'Install Android SDK' (or bind your host SDK folder) so ANDROID_HOME=/opt/android-sdk is available.",
                action = HintAction.INSTALL_SDK_API,
                apiLevel = 36,
            )
        }

        if (lower.contains("license for package") && lower.contains("not accepted")) {
            hints["sdk-license"] = BuildHint(
                id = "sdk-license",
                title = "Android SDK license not accepted",
                detail = "Re-run the Android SDK installer to automatically accept licenses.",
                action = HintAction.INSTALL_SDK_API,
                apiLevel = 36,
            )
        }

        if (
            lower.contains("unsupported class file major version") ||
            lower.contains("requires java") ||
            lower.contains("java_home is not set") ||
            lower.contains("java: not found") ||
            lower.contains("gradle: not found")
        ) {
            hints["jdk-gradle"] = BuildHint(
                id = "jdk-gradle",
                title = "JDK / Gradle mismatch or missing",
                detail = "Install OpenJDK 21 + Gradle inside inbuilt Ubuntu to satisfy AGP/Gradle requirements.",
                action = HintAction.INSTALL_JDK_GRADLE,
            )
        }

        if (
            lower.contains("outofmemoryerror") ||
            lower.contains("gradle build daemon disappeared") ||
            lower.contains("gc overhead limit exceeded")
        ) {
            hints["oom"] = BuildHint(
                id = "oom",
                title = "Memory pressure during Gradle build",
                detail = "Lower Gradle JVM heap (e.g. 1024m or 768m) and keep --no-daemon enabled on mobile.",
                action = HintAction.LOWER_HEAP,
            )
        }

        if (lower.contains("permission denied") && lower.contains("gradlew")) {
            hints["gradlew-perm"] = BuildHint(
                id = "gradlew-perm",
                title = "./gradlew is not executable",
                detail = "Run `chmod +x ./gradlew` (or invoke `bash ./gradlew assembleDebug`).",
                action = HintAction.CHMOD_GRADLEW,
            )
        }

        if (
            lower.contains("unknownhostexception") ||
            lower.contains("temporary failure in name resolution") ||
            lower.contains("could not resolve all dependencies") && lower.contains("host")
        ) {
            hints["dns"] = BuildHint(
                id = "dns",
                title = "Network / DNS lookup failed inside Ubuntu",
                detail = "Repair /etc/resolv.conf with public DNS servers (8.8.8.8 / 1.1.1.1) and verify internet access.",
                action = HintAction.FIX_DNS,
            )
        }

        if (
            lower.contains("exited with code 77") ||
            lower.contains("error setting certificate") ||
            lower.contains("ca-certificates.crt") ||
            lower.contains("pkix path building failed")
        ) {
            hints["ca-certs"] = BuildHint(
                id = "ca-certs",
                title = "SSL CA certificates missing or unreadable",
                detail = "Reinstall ca-certificates & ca-certificates-java and run update-ca-certificates --fresh inside Ubuntu.",
                action = HintAction.FIX_CA_CERTS,
            )
        }

        if (
            lower.contains("sub-process /usr/bin/dpkg returned an error code") ||
            lower.contains("exited with code 100") ||
            lower.contains("dpkg --configure -a") ||
            lower.contains("half-configured")
        ) {
            hints["dpkg-broken"] = BuildHint(
                id = "dpkg-broken",
                title = "Ubuntu package installer (dpkg) needs repair",
                detail = "A previous package install (e.g. openjdk-21-jdk or ant-optional) was left half-configured. Tap Fix dpkg or retry SDK install.",
                action = HintAction.REPAIR_DPKG,
            )
        }

        return hints.values.toList()
    }

    /** Inspect [projectRoot] for Gradle files and target `compileSdk` without modifying anything. */
    fun inspectProject(projectRoot: File): ProjectReadiness {
        if (!projectRoot.isDirectory) {
            return ProjectReadiness(false, false, false, false, null)
        }
        val hasGradlew = File(projectRoot, "gradlew").isFile
        val hasSettings = File(projectRoot, "settings.gradle.kts").isFile || File(projectRoot, "settings.gradle").isFile
        val rootBuild = listOf("build.gradle.kts", "build.gradle").map { File(projectRoot, it) }.firstOrNull { it.isFile }
        val appBuild = listOf("app/build.gradle.kts", "app/build.gradle").map { File(projectRoot, it) }.firstOrNull { it.isFile }
        val hasLocalProps = File(projectRoot, "local.properties").isFile

        val candidates = listOfNotNull(appBuild, rootBuild) +
            (projectRoot.listFiles().orEmpty()
                .filter { it.isDirectory && it.name != "app" && !it.name.startsWith(".") }
                .take(8)
                .flatMap { mod ->
                    listOf("build.gradle.kts", "build.gradle").map { File(mod, it) }.filter { it.isFile }
                })

        var detectedSdk: Int? = null
        for (file in candidates) {
            val content = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            val m = compileSdkRegex.find(content)
            if (m != null) {
                detectedSdk = m.groupValues[1].toIntOrNull()
                if (detectedSdk != null) break
            }
        }
        return ProjectReadiness(
            hasGradlew = hasGradlew,
            hasSettingsGradle = hasSettings,
            hasBuildGradle = rootBuild != null || appBuild != null,
            hasLocalProperties = hasLocalProps,
            compileSdk = detectedSdk,
        )
    }

    /** Compute directory size recursively WITHOUT following symbolic links (safe for Linux rootfs). */
    fun computeDirSizeBytes(dir: File): Long {
        if (!dir.exists() || Files.isSymbolicLink(dir.toPath())) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (c in children) {
                if (Files.isSymbolicLink(c.toPath())) continue
                if (c.isDirectory) stack.addLast(c)
                else if (c.isFile) total += c.length()
            }
        }
        return total
    }
}
