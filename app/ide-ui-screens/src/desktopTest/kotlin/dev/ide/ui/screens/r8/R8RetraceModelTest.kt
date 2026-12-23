package dev.ide.ui.screens.r8

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class R8RetraceModelTest {

    @Test
    fun retracesObfuscatedClassesLineRangesAndInlinedFrames() {
        val mappingText = """
            # compiler: R8
            com.example.app.MainActivity -> a.b.a:
                int clickCount -> a
                10:25:void onCreate(android.os.Bundle):100:115 -> a
                26:30:void helper():45:49 -> a
                26:30:void onCreate(android.os.Bundle):116:116 -> a
            com.example.app.CustomException -> a.b.c:
        """.trimIndent()

        val mapping = R8RetraceModel.parseMapping(mappingText)
        assertEquals(2, mapping.classCount)

        val trace = """
            a.b.c: boom
                at a.b.a.a(SourceFile:15)
                at a.b.a.a(SourceFile:27)
        """.trimIndent()

        val result = R8RetraceModel.retrace(trace, mapping)
        assertEquals(2, result.totalFrames)
        assertEquals(2, result.matchedFrames)
        assertTrue("com.example.app.CustomException: boom" in result.retracedText, result.retracedText)
        assertTrue("at com.example.app.MainActivity.onCreate(MainActivity.kt:105)" in result.retracedText, result.retracedText)
        assertTrue("at com.example.app.MainActivity.helper(MainActivity.kt:46)" in result.retracedText, result.retracedText)
        assertTrue("at com.example.app.MainActivity.onCreate(MainActivity.kt:116)" in result.retracedText, result.retracedText)
    }

    @Test
    fun analyzesBroadKeepRulesAndMissingLineAttributes() {
        val badRules = """
            -dontobfuscate
            -keep class ** { *; }
        """.trimIndent()
        val hints = R8RetraceModel.analyzeRules(badRules)
        assertTrue(hints.any { it.isWarning && "Obfuscation" in it.title })
        assertTrue(hints.any { it.isWarning && "Overly broad" in it.title })
        assertTrue(hints.any { "LineNumberTable" in it.title })

        val cleanRules = "-keepattributes SourceFile,LineNumberTable\n"
        val cleanHints = R8RetraceModel.analyzeRules(cleanRules)
        assertTrue(cleanHints.none { it.isWarning })
    }
}
