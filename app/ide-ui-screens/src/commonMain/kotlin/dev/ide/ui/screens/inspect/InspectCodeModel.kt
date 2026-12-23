package dev.ide.ui.screens.inspect

import dev.ide.ui.backend.UiDiagnostic
import dev.ide.ui.backend.UiSeverity

enum class InspectionSeverity {
    ERROR,
    WARNING,
    INFO,
}

enum class InspectionCategory(val label: String) {
    COMPILER_ERROR("Errors"),
    WARNING("Warnings"),
    UNUSED("Unused"),
    HARDCODED_STRING("Hardcoded UI Text"),
    DEPRECATED_API("Deprecated / Risky API"),
    SECURITY("Security"),
    TODO_FIXME("TODO / FIXME"),
    CODE_HYGIENE("Hygiene"),
}

data class InspectionIssue(
    val filePath: String,
    val fileName: String,
    val line: Int,
    val col: Int,
    val startOffset: Int,
    val endOffset: Int,
    val severity: InspectionSeverity,
    val category: InspectionCategory,
    val message: String,
    val source: String = "Lint",
)

data class InspectionSummary(
    val totalIssues: Int,
    val errors: Int,
    val warnings: Int,
    val info: Int,
    val affectedFiles: Int,
    val byCategory: Map<InspectionCategory, Int>,
)

object InspectCodeModel {

    private val XML_HARDCODED_TEXT = Regex("""\bandroid:(text|hint|contentDescription)\s*=\s*"([^"]+)"""")
    private val COMPOSE_HARDCODED_TEXT = Regex("""\bText\s*\(\s*(?:text\s*=\s*)?"([^"$\\]+)"""")
    private val TODO_REGEX = Regex("""//\s*(TODO|FIXME|HACK)\b[:\s-]*(.*)$""", RegexOption.MULTILINE)
    private val EMPTY_CATCH_REGEX = Regex("""catch\s*\([^)]*\)\s*\{\s*\}""")
    private val RISKY_API_PATTERNS = listOf(
        Triple(Regex("""\bAsyncTask\b"""), InspectionCategory.DEPRECATED_API, "AsyncTask is deprecated in API 30; prefer Kotlin Coroutines or Executor."),
        Triple(Regex("""\bProgressDialog\b"""), InspectionCategory.DEPRECATED_API, "ProgressDialog is deprecated in API 26; use an inline ProgressBar or dialog."),
        Triple(Regex("""\bstartActivityForResult\s*\("""), InspectionCategory.DEPRECATED_API, "startActivityForResult is deprecated; use Activity Result APIs."),
        Triple(Regex("""\bMODE_WORLD_READABLE\b|\bMODE_WORLD_WRITEABLE\b"""), InspectionCategory.SECURITY, "World-readable/writable storage modes are insecure and throw SecurityException on API 24+."),
        Triple(Regex("""\bsetJavaScriptEnabled\s*\(\s*true\s*\)"""), InspectionCategory.SECURITY, "WebView JavaScript enabled — ensure untrusted URLs cannot expose JS interfaces."),
        Triple(Regex("""\bALLOW_ALL_HOSTNAME_VERIFIER\b"""), InspectionCategory.SECURITY, "Disabling TLS hostname verification permits man-in-the-middle attacks."),
        Triple(Regex("""\bSystem\.out\.println\s*\(|\bprintStackTrace\s*\("""), InspectionCategory.CODE_HYGIENE, "Prefer structured logging (android.util.Log / logger) over stdout or printStackTrace."),
    )

    fun isInspectablePath(path: String): Boolean {
        val norm = path.replace('\\', '/')
        if (norm.contains("/build/") || norm.contains("/.gradle/")) return false
        val lower = norm.lowercase()
        return lower.endsWith(".kt") || lower.endsWith(".java") ||
            (lower.endsWith(".xml") && lower.contains("/res/layout"))
    }

    fun isTestPath(path: String): Boolean {
        val norm = path.replace('\\', '/').lowercase()
        return "/test/" in norm || "/androidtest/" in norm || "/desktoptest/" in norm || "/jvmtest/" in norm || "/commontest/" in norm
    }

    fun fromBackendDiagnostic(path: String, diag: UiDiagnostic): InspectionIssue {
        val severity = when (diag.severity) {
            UiSeverity.Error -> InspectionSeverity.ERROR
            UiSeverity.Warning -> InspectionSeverity.WARNING
            UiSeverity.Info, UiSeverity.Hint -> InspectionSeverity.INFO
        }
        val category = when {
            diag.unused -> InspectionCategory.UNUSED
            severity == InspectionSeverity.ERROR -> InspectionCategory.COMPILER_ERROR
            else -> InspectionCategory.WARNING
        }
        return InspectionIssue(
            filePath = path,
            fileName = path.replace('\\', '/').substringAfterLast('/'),
            line = diag.line.coerceAtLeast(1),
            col = diag.col.coerceAtLeast(1),
            startOffset = diag.startOffset.coerceAtLeast(0),
            endOffset = diag.endOffset.coerceAtLeast(diag.startOffset),
            severity = severity,
            category = category,
            message = diag.message,
            source = "Compiler",
        )
    }

    fun scanExtraRules(path: String, text: String): List<InspectionIssue> {
        val fileName = path.replace('\\', '/').substringAfterLast('/')
        val normLower = path.replace('\\', '/').lowercase()
        val isXmlLayout = normLower.endsWith(".xml") && "/res/layout" in normLower
        val isSource = normLower.endsWith(".kt") || normLower.endsWith(".java")
        val isTest = isTestPath(path)

        val out = ArrayList<InspectionIssue>()
        val lineStarts = computeLineStarts(text)

        fun lineAndCol(offset: Int): Pair<Int, Int> {
            var lo = 0
            var hi = lineStarts.lastIndex
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (lineStarts[mid] <= offset) lo = mid + 1 else hi = mid - 1
            }
            val lineIdx = hi.coerceAtLeast(0)
            return (lineIdx + 1) to (offset - lineStarts[lineIdx] + 1)
        }

        if (isXmlLayout) {
            for (m in XML_HARDCODED_TEXT.findAll(text)) {
                val attr = m.groupValues[1]
                val value = m.groupValues[2].trim()
                if (value.isEmpty() || value.startsWith("@") || value.startsWith("?")) continue
                val (line, col) = lineAndCol(m.range.first)
                out += InspectionIssue(
                    filePath = path,
                    fileName = fileName,
                    line = line,
                    col = col,
                    startOffset = m.range.first,
                    endOffset = m.range.last + 1,
                    severity = InspectionSeverity.INFO,
                    category = InspectionCategory.HARDCODED_STRING,
                    message = "Hardcoded android:$attr=\"$value\" — extract to res/values/strings.xml.",
                )
            }
        }

        if (isSource) {
            if (!isTest) {
                for (m in EMPTY_CATCH_REGEX.findAll(text)) {
                    val (line, col) = lineAndCol(m.range.first)
                    out += InspectionIssue(
                        filePath = path,
                        fileName = fileName,
                        line = line,
                        col = col,
                        startOffset = m.range.first,
                        endOffset = m.range.last + 1,
                        severity = InspectionSeverity.WARNING,
                        category = InspectionCategory.CODE_HYGIENE,
                        message = "Empty catch block silently swallows exceptions.",
                    )
                }

                for ((regex, category, message) in RISKY_API_PATTERNS) {
                    for (m in regex.findAll(text)) {
                        val (line, col) = lineAndCol(m.range.first)
                        out += InspectionIssue(
                            filePath = path,
                            fileName = fileName,
                            line = line,
                            col = col,
                            startOffset = m.range.first,
                            endOffset = m.range.last + 1,
                            severity = if (category == InspectionCategory.SECURITY) InspectionSeverity.WARNING else InspectionSeverity.INFO,
                            category = category,
                            message = message,
                        )
                    }
                }

                if (normLower.endsWith(".kt")) {
                    for (m in COMPOSE_HARDCODED_TEXT.findAll(text)) {
                        val value = m.groupValues[1].trim()
                        if (value.length < 2) continue
                        val (line, col) = lineAndCol(m.range.first)
                        out += InspectionIssue(
                            filePath = path,
                            fileName = fileName,
                            line = line,
                            col = col,
                            startOffset = m.range.first,
                            endOffset = m.range.last + 1,
                            severity = InspectionSeverity.INFO,
                            category = InspectionCategory.HARDCODED_STRING,
                            message = "Hardcoded Compose Text(\"$value\") — consider stringResource(R.string.*).",
                        )
                    }
                }
            }

            for (m in TODO_REGEX.findAll(text)) {
                val tag = m.groupValues[1]
                val detail = m.groupValues[2].trim().ifEmpty { "(no note)" }
                val (line, col) = lineAndCol(m.range.first)
                out += InspectionIssue(
                    filePath = path,
                    fileName = fileName,
                    line = line,
                    col = col,
                    startOffset = m.range.first,
                    endOffset = m.range.last + 1,
                    severity = InspectionSeverity.INFO,
                    category = InspectionCategory.TODO_FIXME,
                    message = "$tag: $detail",
                )
            }
        }

        return out
    }

    fun summarize(issues: List<InspectionIssue>): InspectionSummary {
        val counts = LinkedHashMap<InspectionCategory, Int>()
        var errors = 0
        var warnings = 0
        var info = 0
        val files = HashSet<String>()
        for (i in issues) {
            files += i.filePath
            counts[i.category] = (counts[i.category] ?: 0) + 1
            when (i.severity) {
                InspectionSeverity.ERROR -> errors++
                InspectionSeverity.WARNING -> warnings++
                InspectionSeverity.INFO -> info++
            }
        }
        return InspectionSummary(
            totalIssues = issues.size,
            errors = errors,
            warnings = warnings,
            info = info,
            affectedFiles = files.size,
            byCategory = counts,
        )
    }

    fun filter(
        issues: List<InspectionIssue>,
        query: String,
        severity: InspectionSeverity? = null,
        category: InspectionCategory? = null,
    ): List<InspectionIssue> {
        val q = query.trim()
        return issues.filter { item ->
            val okSev = severity == null || item.severity == severity
            val okCat = category == null || item.category == category
            val okQuery = q.isEmpty() ||
                item.message.contains(q, ignoreCase = true) ||
                item.fileName.contains(q, ignoreCase = true) ||
                item.category.label.contains(q, ignoreCase = true)
            okSev && okCat && okQuery
        }
    }

    private fun computeLineStarts(text: String): IntArray {
        val starts = ArrayList<Int>()
        starts += 0
        for (i in text.indices) {
            if (text[i] == '\n' && i + 1 <= text.length) starts += i + 1
        }
        return starts.toIntArray()
    }
}
