package dev.ide.ui.screens.r8

/**
 * Pure-KMP ProGuard/R8 `mapping.txt` parser, crash stacktrace retracer (supporting line ranges
 * and inlined frames), and keep-rule template/health assistant.
 */
data class MappedFrame(
    val obfLineStart: Int?,
    val obfLineEnd: Int?,
    val originalClass: String,
    val originalMethod: String,
    val originalLineStart: Int?,
    val originalLineEnd: Int?,
)

data class ClassMappingEntry(
    val originalName: String,
    val obfuscatedName: String,
    val methodsByObfName: Map<String, List<MappedFrame>>,
    val fieldsByObfName: Map<String, String>,
)

data class RetraceMapping(
    val byObfuscatedClass: Map<String, ClassMappingEntry>,
) {
    val classCount: Int get() = byObfuscatedClass.size
}

data class RetraceResult(
    val retracedText: String,
    val matchedFrames: Int,
    val totalFrames: Int,
)

data class ProguardPreset(
    val id: String,
    val title: String,
    val description: String,
    val rules: String,
)

data class ProguardRuleHint(
    val isWarning: Boolean,
    val title: String,
    val detail: String,
)

object R8RetraceModel {

    private val CLASS_LINE_REGEX = Regex("""^([^\s:]+)\s*->\s*([^\s:]+):$""")
    private val METHOD_LINE_REGEX = Regex(
        """^\s*(?:(\d+):(\d+):)?[\w.$<>\[\]]+\s+([^\s(]+)\([^)]*\)(?::(\d+)(?::(\d+))?)?\s*->\s*(\S+)$""",
    )
    private val FIELD_LINE_REGEX = Regex("""^\s*[\w.$<>\[\]]+\s+(\S+)\s*->\s*(\S+)$""")
    private val FRAME_REGEX = Regex("""^(\s*at\s+)([\w.$]+)\.([\w$<>]+)\(([^:()]+)(?::(\d+))?\)(.*)$""")
    private val EXC_REGEX = Regex("""^((?:\s*Caused by:\s*)?)([a-zA-Z_][\w.$]*)(:.*)?$""")

    fun isProguardRulesPath(path: String): Boolean {
        val file = path.replace('\\', '/').substringAfterLast('/').lowercase()
        return file.endsWith(".pro") || file == "proguard-rules.txt" || file == "consumer-rules.pro"
    }

    fun isMappingPath(path: String): Boolean {
        val file = path.replace('\\', '/').substringAfterLast('/').lowercase()
        return file == "mapping.txt"
    }

    fun parseMapping(text: String): RetraceMapping {
        val entries = LinkedHashMap<String, ClassMappingEntry>()
        var currentOrig = ""
        var currentObf = ""
        var methods = LinkedHashMap<String, MutableList<MappedFrame>>()
        var fields = LinkedHashMap<String, String>()

        fun flush() {
            if (currentObf.isNotEmpty() && currentOrig.isNotEmpty()) {
                entries[currentObf] = ClassMappingEntry(
                    originalName = currentOrig,
                    obfuscatedName = currentObf,
                    methodsByObfName = methods.mapValues { it.value.toList() },
                    fieldsByObfName = fields.toMap(),
                )
            }
            currentOrig = ""
            currentObf = ""
            methods = LinkedHashMap()
            fields = LinkedHashMap()
        }

        for (rawLine in text.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (!rawLine[0].isWhitespace()) {
                val cm = CLASS_LINE_REGEX.matchEntire(trimmed) ?: continue
                flush()
                currentOrig = cm.groupValues[1]
                currentObf = cm.groupValues[2]
            } else if (currentObf.isNotEmpty()) {
                val mm = METHOD_LINE_REGEX.matchEntire(rawLine)
                if (mm != null) {
                    val obfStart = mm.groupValues[1].toIntOrNull()
                    val obfEnd = mm.groupValues[2].toIntOrNull()
                    val qualifiedOrSimple = mm.groupValues[3]
                    val origStart = mm.groupValues[4].toIntOrNull()
                    val origEnd = mm.groupValues[5].toIntOrNull() ?: origStart
                    val obfName = mm.groupValues[6]

                    val dotIdx = qualifiedOrSimple.lastIndexOf('.')
                    val origClass = if (dotIdx > 0) qualifiedOrSimple.substring(0, dotIdx) else currentOrig
                    val origMethod = if (dotIdx > 0) qualifiedOrSimple.substring(dotIdx + 1) else qualifiedOrSimple

                    methods.getOrPut(obfName) { ArrayList() }.add(
                        MappedFrame(
                            obfLineStart = obfStart,
                            obfLineEnd = obfEnd,
                            originalClass = origClass,
                            originalMethod = origMethod,
                            originalLineStart = origStart,
                            originalLineEnd = origEnd,
                        ),
                    )
                    continue
                }
                val fm = FIELD_LINE_REGEX.matchEntire(rawLine)
                if (fm != null) {
                    fields[fm.groupValues[2]] = fm.groupValues[1]
                }
            }
        }
        flush()
        return RetraceMapping(entries)
    }

    fun retrace(stackTrace: String, mapping: RetraceMapping): RetraceResult {
        var totalFrames = 0
        var matchedFrames = 0
        val outLines = ArrayList<String>()

        for (line in stackTrace.lineSequence()) {
            val fm = FRAME_REGEX.matchEntire(line)
            if (fm != null) {
                totalFrames++
                val prefix = fm.groupValues[1]
                val obfClass = fm.groupValues[2]
                val obfMethod = fm.groupValues[3]
                val srcLabel = fm.groupValues[4]
                val obfLine = fm.groupValues[5].toIntOrNull()
                val suffix = fm.groupValues[6]

                val entry = mapping.byObfuscatedClass[obfClass]
                if (entry == null) {
                    outLines += line
                    continue
                }

                val candidates = entry.methodsByObfName[obfMethod].orEmpty()
                val matching = if (obfLine != null) {
                    candidates.filter { f ->
                        f.obfLineStart != null && f.obfLineEnd != null && obfLine in f.obfLineStart..f.obfLineEnd
                    }.ifEmpty { candidates.take(1) }
                } else {
                    candidates.take(1)
                }

                matchedFrames++
                if (matching.isEmpty()) {
                    val fileGuess = inferSourceFile(entry.originalName, srcLabel)
                    val lineSuffix = if (obfLine != null) ":$obfLine" else ""
                    outLines += "$prefix${entry.originalName}.$obfMethod($fileGuess$lineSuffix)$suffix"
                } else {
                    // Emit inlined frames cleanly (innermost frame first, matching R8 retrace ordering).
                    for (frame in matching) {
                        val origLine = mapLine(obfLine, frame)
                        val fileGuess = inferSourceFile(frame.originalClass, srcLabel)
                        val lineSuffix = if (origLine != null) ":$origLine" else ""
                        outLines += "$prefix${frame.originalClass}.${frame.originalMethod}($fileGuess$lineSuffix)$suffix"
                    }
                }
                continue
            }

            val em = EXC_REGEX.matchEntire(line)
            if (em != null) {
                val lead = em.groupValues[1]
                val cls = em.groupValues[2]
                val rest = em.groupValues[3]
                val mapped = mapping.byObfuscatedClass[cls]?.originalName
                if (mapped != null) {
                    outLines += "$lead$mapped$rest"
                    continue
                }
            }
            outLines += line
        }

        return RetraceResult(
            retracedText = outLines.joinToString("\n"),
            matchedFrames = matchedFrames,
            totalFrames = totalFrames,
        )
    }

    private fun mapLine(obfLine: Int?, frame: MappedFrame): Int? {
        if (obfLine == null) return frame.originalLineStart
        if (frame.obfLineStart != null && frame.originalLineStart != null) {
            val delta = (obfLine - frame.obfLineStart).coerceAtLeast(0)
            val mapped = frame.originalLineStart + delta
            return if (frame.originalLineEnd != null) mapped.coerceAtMost(frame.originalLineEnd) else mapped
        }
        return frame.originalLineStart ?: obfLine
    }

    private fun inferSourceFile(fqn: String, fallback: String): String {
        val simple = fqn.substringAfterLast('.').substringBefore('$')
        return if (fallback.equals("Unknown Source", ignoreCase = true) || fallback == "SourceFile" || fallback.startsWith("r8-map-id-")) {
            "$simple.kt"
        } else {
            fallback
        }
    }

    val PRESETS: List<ProguardPreset> = listOf(
        ProguardPreset(
            id = "retrace",
            title = "Keep Line Numbers (Retrace)",
            description = "Preserves source file & line numbers so Play Store crash traces de-obfuscate cleanly.",
            rules = """
                # Readable crash reports with R8 retrace
                -keepattributes SourceFile,LineNumberTable
                -renamesourcefileattribute SourceFile
            """.trimIndent(),
        ),
        ProguardPreset(
            id = "kotlinx-serialization",
            title = "Kotlinx Serialization",
            description = "Keeps Companion serializer() factories & @Serializable data classes.",
            rules = """
                # Kotlinx Serialization
                -keepattributes *Annotation*, InnerClasses
                -dontnote kotlinx.serialization.AnnotationsKt
                -keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
                -keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
                -keep,includedescriptorclasses class **${'$'}${'$'}serializer { *; }
            """.trimIndent(),
        ),
        ProguardPreset(
            id = "gson-retrofit",
            title = "Gson & Retrofit",
            description = "Preserves generic signatures, @SerializedName fields, and Retrofit interfaces.",
            rules = """
                # Gson & Retrofit
                -keepattributes Signature, RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations
                -keepclassmembers,allowobfuscation class * {
                    @com.google.gson.annotations.SerializedName <fields>;
                }
                -keepclassmembers,allowshrinking,allowobfuscation interface * {
                    @retrofit2.http.* <methods>;
                }
            """.trimIndent(),
        ),
        ProguardPreset(
            id = "room",
            title = "Room Database",
            description = "Keeps generated RoomDatabase implementations and entities.",
            rules = """
                # Room Database
                -keep class * extends androidx.room.RoomDatabase
                -dontwarn androidx.room.paging.**
            """.trimIndent(),
        ),
        ProguardPreset(
            id = "parcelable",
            title = "Android Parcelable",
            description = "Preserves CREATOR fields on Parcelable models.",
            rules = """
                # Parcelable CREATOR
                -keepclassmembers class * implements android.os.Parcelable {
                    public static final android.os.Parcelable${'$'}Creator *;
                }
            """.trimIndent(),
        ),
        ProguardPreset(
            id = "strip-logs",
            title = "Strip Debug Logs (Release)",
            description = "Removes Log.v / Log.d / Log.i calls in release builds.",
            rules = """
                # Strip verbose/debug/info logs from release builds
                -assumenosideeffects class android.util.Log {
                    public static int v(...);
                    public static int d(...);
                    public static int i(...);
                }
            """.trimIndent(),
        ),
    )

    fun analyzeRules(rulesText: String): List<ProguardRuleHint> {
        val hints = ArrayList<ProguardRuleHint>()
        val lower = rulesText.lowercase()
        if ("-dontobfuscate" in lower) {
            hints += ProguardRuleHint(
                isWarning = true,
                title = "Obfuscation is disabled (-dontobfuscate)",
                detail = "Reverse-engineering release APKs becomes easier. Remove unless required for debugging.",
            )
        }
        if ("-dontshrink" in lower) {
            hints += ProguardRuleHint(
                isWarning = true,
                title = "Shrinking is disabled (-dontshrink)",
                detail = "Unused classes and methods stay in your release APK/AAB, increasing download size.",
            )
        }
        if (Regex("""-keep\s+class\s+\*\*\s*\{\s*\*\s*;\s*\}""").containsMatchIn(rulesText)) {
            hints += ProguardRuleHint(
                isWarning = true,
                title = "Overly broad keep rule (-keep class ** { *; })",
                detail = "This disables shrinking/obfuscation across the entire app. Restrict rules to specific packages.",
            )
        }
        if ("linenumbertable" !in lower || "sourcefile" !in lower) {
            hints += ProguardRuleHint(
                isWarning = false,
                title = "Missing SourceFile / LineNumberTable attributes",
                detail = "Add '-keepattributes SourceFile,LineNumberTable' so crash stacktraces retrace with line numbers.",
            )
        }
        if (hints.isEmpty()) {
            hints += ProguardRuleHint(
                isWarning = false,
                title = "Keep rules look clean",
                detail = "No overly broad keep rules or disabled shrinker flags detected.",
            )
        }
        return hints
    }
}
