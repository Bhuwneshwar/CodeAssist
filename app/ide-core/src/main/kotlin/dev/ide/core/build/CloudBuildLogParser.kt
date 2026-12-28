package dev.ide.core.build

import java.nio.file.Files
import java.nio.file.Path

/**
 * Pure-JVM parser for GitHub Actions / Gradle / Kotlin / Java / AAPT2 / R8 build logs.
 * Turns raw CI failure text into structured [CloudBuildError] items with human-readable reasons
 * and safely remapped local project file paths for 1-tap Jump-to-Line inside Androm Studio.
 */
object CloudBuildLogParser {

    enum class CloudErrorTool(val label: String) {
        KOTLIN("Kotlin"),
        JAVA("Java"),
        AAPT2("AAPT2 / XML"),
        GRADLE("Gradle"),
        MANIFEST("Manifest"),
        R8("R8 / ProGuard"),
        SIGNING("Signing"),
        GENERAL("Build"),
    }

    data class CloudBuildError(
        val id: String,
        val tool: CloudErrorTool,
        val filePath: String?,
        val displayPath: String?,
        val line: Int,
        val column: Int,
        val rawMessage: String,
        val humanReason: String,
    )

    private val kotlinErrorRe = Regex("""(?:^|\s)e:\s+(?:file://)?([^\s:]+):(\d+):(\d+)\s+(.+)$""")
    private val kotlinAltRe = Regex("""(?:^|\s)e:\s+(?:file://)?([^\s:]+):(\d+):\s+(.+)$""")
    private val javacErrorRe = Regex("""([^\s:]+\.java):(\d+):\s+error:\s+(.+)$""")
    private val aaptErrorRe = Regex("""([^\s:]+\.xml):(\d+)(?::(\d+))?:\s*(?:AAPT:\s*)?error:\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val gradleBuildFileRe = Regex("""Build file '([^']+)' line:\s*(\d+)""")
    private val manifestErrorRe = Regex("""(?:Manifest merger failed|AndroidManifest\.xml[^\n]*error)[^\n]*""", RegexOption.IGNORE_CASE)
    private val r8ErrorRe = Regex("""ERROR:\s*(?:R8|D8|Missing classes detected)[^\n]*""", RegexOption.IGNORE_CASE)
    private val runnerPrefixRe = Regex("""^/home/runner/work/[^/]+/[^/]+/""")
    private val ghTimestampRe = Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d+Z\s+""")

    /**
     * Parse raw GitHub Actions job logs into deduplicated [CloudBuildError] items with human reasons
     * and local file paths mapped against [projectRoot] (never escaping [projectRoot]).
     */
    fun parseLogs(
        logText: String,
        repoName: String = "",
        projectRoot: Path? = null,
        maxErrors: Int = 25,
    ): List<CloudBuildError> {
        if (logText.isBlank()) return emptyList()
        val lines = logText.lineSequence()
            .map { stripTimestamp(it).trimEnd() }
            .toList()
        val seen = LinkedHashMap<String, CloudBuildError>()

        fun addError(
            tool: CloudErrorTool,
            rawPath: String?,
            line: Int,
            column: Int,
            rawMsg: String,
        ) {
            if (seen.size >= maxErrors) return
            val cleanMsg = rawMsg.trim().take(360)
            if (cleanMsg.isEmpty()) return
            val mapped = rawPath?.let { mapRunnerPathToLocal(it, repoName, projectRoot) }
            val key = "${tool.name}:${mapped?.displayPath ?: rawPath.orEmpty()}:$line:$column:${cleanMsg.take(80)}"
            if (key in seen) return
            seen[key] = CloudBuildError(
                id = "ce-${seen.size + 1}",
                tool = tool,
                filePath = mapped?.localPath,
                displayPath = mapped?.displayPath ?: rawPath?.let { cleanDisplayPath(it, repoName) },
                line = line.coerceAtLeast(1),
                column = column.coerceAtLeast(1),
                rawMessage = cleanMsg,
                humanReason = explainReason(tool, cleanMsg),
            )
        }

        var lastGradleFile: String? = null
        var lastGradleLine = 1

        for (i in lines.indices) {
            val raw = lines[i]
            if (raw.isBlank()) continue

            kotlinErrorRe.find(raw)?.let { m ->
                addError(
                    CloudErrorTool.KOTLIN,
                    m.groupValues[1],
                    m.groupValues[2].toIntOrNull() ?: 1,
                    m.groupValues[3].toIntOrNull() ?: 1,
                    m.groupValues[4],
                )
                continue
            }
            kotlinAltRe.find(raw)?.let { m ->
                addError(
                    CloudErrorTool.KOTLIN,
                    m.groupValues[1],
                    m.groupValues[2].toIntOrNull() ?: 1,
                    1,
                    m.groupValues[3],
                )
                continue
            }
            javacErrorRe.find(raw)?.let { m ->
                addError(
                    CloudErrorTool.JAVA,
                    m.groupValues[1],
                    m.groupValues[2].toIntOrNull() ?: 1,
                    1,
                    m.groupValues[3],
                )
                continue
            }
            aaptErrorRe.find(raw)?.let { m ->
                addError(
                    CloudErrorTool.AAPT2,
                    m.groupValues[1],
                    m.groupValues[2].toIntOrNull() ?: 1,
                    m.groupValues[3].toIntOrNull() ?: 1,
                    m.groupValues[4],
                )
                continue
            }
            gradleBuildFileRe.find(raw)?.let { m ->
                lastGradleFile = m.groupValues[1]
                lastGradleLine = m.groupValues[2].toIntOrNull() ?: 1
                continue
            }
            if (raw.trim() == "* What went wrong:" && i + 1 < lines.size) {
                val detailLines = ArrayList<String>()
                var j = i + 1
                while (j < lines.size && detailLines.size < 4) {
                    val next = lines[j].trim()
                    if (next.isEmpty() || next.startsWith("* Try:") || next.startsWith("BUILD FAILED")) break
                    detailLines += next
                    j++
                }
                if (detailLines.isNotEmpty()) {
                    val joined = detailLines.joinToString(" ")
                    val tool = when {
                        joined.contains("keystore", ignoreCase = true) || joined.contains("signing", ignoreCase = true) -> CloudErrorTool.SIGNING
                        joined.contains("manifest", ignoreCase = true) -> CloudErrorTool.MANIFEST
                        joined.contains("r8", ignoreCase = true) || joined.contains("minify", ignoreCase = true) -> CloudErrorTool.R8
                        else -> CloudErrorTool.GRADLE
                    }
                    addError(tool, lastGradleFile, lastGradleLine, 1, joined)
                    lastGradleFile = null
                    lastGradleLine = 1
                }
                continue
            }
            manifestErrorRe.find(raw)?.let { m ->
                addError(CloudErrorTool.MANIFEST, null, 1, 1, m.value)
                continue
            }
            r8ErrorRe.find(raw)?.let { m ->
                addError(CloudErrorTool.R8, null, 1, 1, m.value)
                continue
            }
        }

        // Reuse EmbeddedLinuxDiagnostics for broad SDK/JDK/DNS/OOM hints when specific errors are absent or helpful.
        val diagHints = EmbeddedLinuxDiagnostics.diagnose(lines)
        for (h in diagHints) {
            if (seen.size >= maxErrors) break
            val tool = when (h.action) {
                EmbeddedLinuxDiagnostics.HintAction.USE_BUNDLED_AAPT2 -> CloudErrorTool.AAPT2
                EmbeddedLinuxDiagnostics.HintAction.INSTALL_JDK_GRADLE -> CloudErrorTool.JAVA
                else -> CloudErrorTool.GRADLE
            }
            addError(tool, null, 1, 1, "${h.title}: ${h.detail}")
        }

        // Fallback so a failed run never shows an empty error panel.
        if (seen.isEmpty()) {
            val fallback = lines.firstOrNull { l ->
                val t = l.lowercase()
                t.contains("failure:") || t.contains("error:") || t.contains("exception:") || t.contains("##[error]")
            }
            if (fallback != null) {
                addError(CloudErrorTool.GENERAL, null, 1, 1, fallback.replace("##[error]", "").trim())
            }
        }

        return seen.values.toList()
    }

    /** Convert GitHub Check-Run annotation entries into [CloudBuildError] items with mapped paths. */
    fun fromAnnotations(
        annotations: List<HybridGradleRunner.CloudAnnotation>,
        repoName: String = "",
        projectRoot: Path? = null,
    ): List<CloudBuildError> = annotations.mapIndexedNotNull { idx, a ->
        if (a.message.isBlank()) return@mapIndexedNotNull null
        val mapped = a.path.takeIf { it.isNotBlank() }?.let { mapRunnerPathToLocal(it, repoName, projectRoot) }
        val tool = when {
            a.path.endsWith(".kt", true) -> CloudErrorTool.KOTLIN
            a.path.endsWith(".java", true) -> CloudErrorTool.JAVA
            a.path.endsWith(".xml", true) -> CloudErrorTool.AAPT2
            a.path.contains("gradle", true) -> CloudErrorTool.GRADLE
            else -> CloudErrorTool.GENERAL
        }
        CloudBuildError(
            id = "ann-${idx + 1}",
            tool = tool,
            filePath = mapped?.localPath,
            displayPath = mapped?.displayPath ?: a.path.takeIf { it.isNotBlank() },
            line = a.startLine.coerceAtLeast(1),
            column = a.startColumn.coerceAtLeast(1),
            rawMessage = a.message.trim().take(360),
            humanReason = explainReason(tool, a.message),
        )
    }

    private data class MappedPath(val localPath: String?, val displayPath: String)

    private fun stripTimestamp(line: String): String =
        ghTimestampRe.replace(line, "")

    private fun cleanDisplayPath(rawPath: String, repoName: String): String {
        val p = rawPath.replace('\\', '/').removePrefix("file://")
        val afterRunner = runnerPrefixRe.replace(p, "")
        if (afterRunner != p) return afterRunner.trimStart('/')
        if (p.startsWith("/github/workspace/")) return p.removePrefix("/github/workspace/").trimStart('/')
        if (repoName.isNotBlank()) {
            val dupMarker = "/$repoName/$repoName/"
            val dupIdx = p.indexOf(dupMarker)
            if (dupIdx >= 0) return p.substring(dupIdx + dupMarker.length).trimStart('/')
        }
        return p.trimStart('/')
    }

    private fun mapRunnerPathToLocal(rawPath: String, repoName: String, projectRoot: Path?): MappedPath {
        val rel = cleanDisplayPath(rawPath, repoName)
        if (rel.isEmpty() || rel.split('/').any { it == ".." }) {
            return MappedPath(localPath = null, displayPath = rel.ifEmpty { rawPath })
        }
        if (projectRoot == null) return MappedPath(localPath = null, displayPath = rel)
        val rootNorm = projectRoot.toAbsolutePath().normalize()
        val candidate = rootNorm.resolve(rel).normalize()
        if (!candidate.startsWith(rootNorm)) {
            return MappedPath(localPath = null, displayPath = rel)
        }
        return if (Files.isRegularFile(candidate)) {
            MappedPath(localPath = candidate.toString(), displayPath = rel)
        } else {
            MappedPath(localPath = null, displayPath = rel)
        }
    }

    internal fun explainReason(tool: CloudErrorTool, msg: String): String {
        val l = msg.lowercase()
        return when {
            l.contains("unresolved reference") ->
                "Missing import, typo, or dependency not declared for this symbol."
            l.contains("cannot find symbol") ->
                "Java symbol not found — check imports, spelling, or module dependencies."
            l.contains("type mismatch") ->
                "Type mismatch — expected type differs from the value/expression provided."
            l.contains("resource") && (l.contains("not found") || l.contains("linking failed")) ->
                "Android resource missing or malformed XML reference (check res/ values, drawables, or layouts)."
            l.contains("duplicate class") ->
                "Two dependencies provide the same class — exclude the duplicate transitive artifact."
            l.contains("unsupported class file major version") || l.contains("requires java") ->
                "JDK version mismatch — update java-version in .github/workflows/androm-cloud-build.yml (JDK 21 for AGP 8+/9+)."
            l.contains("sdk location") || l.contains("failed to find platform sdk") ->
                "Required Android SDK platform/build-tools missing on the CI runner."
            l.contains("keystore") || l.contains("signing") ->
                "Release signing config failed or secrets are missing; output may need local signing."
            l.contains("manifest merger failed") ->
                "AndroidManifest conflict between app and a dependency (check attributes/minSdk)."
            l.contains("permission denied") && l.contains("gradlew") ->
                "./gradlew lacks execute bit — workflow needs `chmod +x ./gradlew`."
            tool == CloudErrorTool.R8 ->
                "R8 shrinking/obfuscation error — check ProGuard keep rules in proguard-rules.pro."
            tool == CloudErrorTool.AAPT2 ->
                "XML/resource compilation failed — inspect the referenced resource file and line."
            tool == CloudErrorTool.KOTLIN ->
                "Kotlin compilation error — tap the file below to jump straight to the failing line."
            tool == CloudErrorTool.JAVA ->
                "Java compilation error — tap the file below to jump straight to the failing line."
            else -> "Cloud build error — review the compiler message below."
        }
    }
}
