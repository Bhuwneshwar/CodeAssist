package dev.ide.ui.screens.translations

/**
 * Pure Kotlin Multiplatform model & XML codec for the Resource Translations Editor
 * (`res/values-<lang>/strings.xml`).
 */
data class StringEntry(
    val key: String,
    val value: String,
    val translatable: Boolean = true,
)

data class TranslationFileInput(
    val path: String,
    val moduleName: String,
    val locale: String,
    val content: String,
)

data class TranslationCell(
    val filePath: String,
    val locale: String,
    val value: String?,
)

data class TranslationRow(
    val key: String,
    val defaultValue: String?,
    val translatable: Boolean,
    val cells: Map<String, TranslationCell>,
    val missingLocales: List<String>,
)

data class LocaleCoverage(
    val locale: String,
    val filePath: String,
    val translatedCount: Int,
    val translatableTotal: Int,
) {
    val percent: Int
        get() = if (translatableTotal <= 0) 100 else (translatedCount * 100) / translatableTotal
}

data class TranslationMatrix(
    val locales: List<String>,
    val localePaths: Map<String, String>,
    val rows: List<TranslationRow>,
    val coverages: List<LocaleCoverage>,
)

object TranslationsCodec {

    private val COMMENT_REGEX = Regex("<!--[\\s\\S]*?-->")
    private val STRING_TAG_REGEX = Regex("<string\\b([^>]*)>([\\s\\S]*?)</string>")
    private val ATTR_NAME_REGEX = Regex("\\bname\\s*=\\s*[\"']([^\"']+)[\"']")
    private val ATTR_TRANSLATABLE_REGEX = Regex("\\btranslatable\\s*=\\s*[\"']false[\"']", RegexOption.IGNORE_CASE)

    fun isStringsXmlPath(path: String): Boolean {
        val norm = path.replace('\\', '/')
        val fileName = norm.substringAfterLast('/')
        if (!fileName.equals("strings.xml", ignoreCase = true)) return false
        val parent = norm.substringBeforeLast('/', "").substringAfterLast('/')
        return parent == "values" || parent.startsWith("values-")
    }

    fun localeLabel(path: String): String {
        val norm = path.replace('\\', '/')
        val parent = norm.substringBeforeLast('/', "").substringAfterLast('/')
        return if (parent.startsWith("values-")) parent.removePrefix("values-") else "Default"
    }

    fun resDirOf(path: String): String? {
        val norm = path.replace('\\', '/')
        val parentDir = norm.substringBeforeLast('/', "")
        if (parentDir.isBlank()) return null
        val parentName = parentDir.substringAfterLast('/')
        if (parentName != "values" && !parentName.startsWith("values-")) return null
        return parentDir.substringBeforeLast('/', "").ifBlank { null }
    }

    fun parseStringsXml(xml: String): List<StringEntry> {
        val stripped = COMMENT_REGEX.replace(xml, "")
        val seen = LinkedHashMap<String, StringEntry>()
        for (match in STRING_TAG_REGEX.findAll(stripped)) {
            val attrs = match.groupValues[1]
            val key = ATTR_NAME_REGEX.find(attrs)?.groupValues?.get(1)?.trim().orEmpty()
            if (key.isEmpty()) continue
            val translatable = !ATTR_TRANSLATABLE_REGEX.containsMatchIn(attrs)
            val value = unescapeAndroidString(match.groupValues[2])
            seen[key] = StringEntry(key = key, value = value, translatable = translatable)
        }
        return seen.values.toList()
    }

    fun buildMatrix(files: List<TranslationFileInput>): TranslationMatrix {
        if (files.isEmpty()) return TranslationMatrix(emptyList(), emptyMap(), emptyList(), emptyList())

        val sortedFiles = files.sortedWith(
            compareBy<TranslationFileInput> { if (it.locale == "Default") 0 else 1 }.thenBy { it.locale },
        )
        val parsedByLocale = LinkedHashMap<String, Pair<TranslationFileInput, Map<String, StringEntry>>>()
        val orderedKeys = LinkedHashSet<String>()

        for (f in sortedFiles) {
            val entries = parseStringsXml(f.content).associateBy { it.key }
            parsedByLocale[f.locale] = f to entries
        }

        // Preserve default-locale key order first, then any extra keys from localized files.
        parsedByLocale["Default"]?.second?.keys?.let { orderedKeys.addAll(it) }
        val extraKeys = sortedFiles
            .filter { it.locale != "Default" }
            .flatMap { parsedByLocale[it.locale]?.second?.keys.orEmpty() }
            .filter { it !in orderedKeys }
            .sorted()
        orderedKeys.addAll(extraKeys)

        val locales = sortedFiles.map { it.locale }.distinct()
        val nonDefaultLocales = locales.filter { it != "Default" }
        val localePaths = sortedFiles.associate { it.locale to it.path }

        val rows = orderedKeys.map { key ->
            val defaultEntry = parsedByLocale["Default"]?.second?.get(key)
            val translatable = defaultEntry?.translatable ?: true
            val cells = LinkedHashMap<String, TranslationCell>()
            val missing = ArrayList<String>()
            for (loc in locales) {
                val (fileInput, entries) = parsedByLocale.getValue(loc)
                val v = entries[key]?.value
                cells[loc] = TranslationCell(filePath = fileInput.path, locale = loc, value = v)
                if (translatable && loc != "Default" && v.isNullOrBlank()) {
                    missing += loc
                }
            }
            if (nonDefaultLocales.isNotEmpty() && translatable && defaultEntry == null) {
                missing.add(0, "Default")
            }
            TranslationRow(
                key = key,
                defaultValue = defaultEntry?.value,
                translatable = translatable,
                cells = cells,
                missingLocales = missing,
            )
        }

        val translatableTotal = rows.count { it.translatable }
        val coverages = sortedFiles.map { f ->
            val entries = parsedByLocale[f.locale]?.second.orEmpty()
            val translated = rows.count { row ->
                row.translatable && !entries[row.key]?.value.isNullOrBlank()
            }
            LocaleCoverage(
                locale = f.locale,
                filePath = f.path,
                translatedCount = translated,
                translatableTotal = translatableTotal,
            )
        }

        return TranslationMatrix(
            locales = locales,
            localePaths = localePaths,
            rows = rows,
            coverages = coverages,
        )
    }

    fun upsertString(xml: String, key: String, newValue: String): String {
        val escaped = escapeAndroidString(newValue)
        if (xml.isBlank() || "</resources>" !in xml) {
            return """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="${escapeXmlAttr(key)}">$escaped</string>
</resources>
"""
        }

        // Ignore comments while locating matching tag range.
        val commentRanges = COMMENT_REGEX.findAll(xml).map { it.range }.toList()
        for (match in STRING_TAG_REGEX.findAll(xml)) {
            if (commentRanges.any { match.range.first in it }) continue
            val attrs = match.groupValues[1]
            val name = ATTR_NAME_REGEX.find(attrs)?.groupValues?.get(1)?.trim()
            if (name == key) {
                val bodyStart = match.groups[2]!!.range.first
                val bodyEnd = match.groups[2]!!.range.last + 1
                return xml.substring(0, bodyStart) + escaped + xml.substring(bodyEnd)
            }
        }

        val closeIdx = xml.lastIndexOf("</resources>")
        val before = xml.substring(0, closeIdx)
        val needsNewline = before.isNotEmpty() && !before.endsWith('\n')
        val prefix = if (needsNewline) "\n" else ""
        return before + prefix + "    <string name=\"${escapeXmlAttr(key)}\">$escaped</string>\n" + xml.substring(closeIdx)
    }

    fun newLocaleStringsXml(entries: List<Pair<String, String>> = emptyList()): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        append("<resources>\n")
        for ((k, v) in entries) {
            append("    <string name=\"").append(escapeXmlAttr(k)).append("\">")
            append(escapeAndroidString(v))
            append("</string>\n")
        }
        append("</resources>\n")
    }

    fun escapeAndroidString(raw: String): String = buildString {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '\'' -> append("\\'")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    fun unescapeAndroidString(raw: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                when (raw[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2; continue }
                    't' -> { sb.append('\t'); i += 2; continue }
                    '\'' -> { sb.append('\''); i += 2; continue }
                    '"' -> { sb.append('"'); i += 2; continue }
                    '\\' -> { sb.append('\\'); i += 2; continue }
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&gt;", ">")
            .replace("&lt;", "<")
            .replace("&amp;", "&")
    }

    private fun escapeXmlAttr(raw: String): String =
        raw.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
}
