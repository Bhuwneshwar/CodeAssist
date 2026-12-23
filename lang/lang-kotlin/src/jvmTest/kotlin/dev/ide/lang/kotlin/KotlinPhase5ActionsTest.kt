package dev.ide.lang.kotlin

import dev.ide.analysis.ActionProvider
import dev.ide.analysis.AnalysisTarget
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.index.IndexService
import dev.ide.lang.SourceAnalyzer
import dev.ide.lang.dom.ParsedFile
import dev.ide.lang.dom.TextRange
import dev.ide.lang.kotlin.analysis.KotlinExtractConstantActionProvider
import dev.ide.lang.kotlin.analysis.KotlinSafeDeleteActionProvider
import dev.ide.model.Module
import dev.ide.vfs.VirtualFile
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KotlinPhase5ActionsTest {

    @Test
    fun extractConstantCreatesCompanionMemberInClass() {
        val src = """
            package demo

            class ApiClient {
                fun endpoint(): String {
                    return "https://example.com/api|"
                }
            }
        """.trimIndent() + "\n"
        val out = apply(src, KotlinExtractConstantActionProvider())
        assertTrue("companion object {" in out, out)
        assertTrue("private const val EXAMPLE_COM_API = \"https://example.com/api\"" in out, out)
        assertTrue("return EXAMPLE_COM_API" in out, out)
    }

    @Test
    fun extractConstantReusesExistingCompanionAndTopLevel() {
        val topSrc = "package demo\n\nfun timeout(): Int = 5000|\n"
        val topOut = apply(topSrc, KotlinExtractConstantActionProvider())
        assertEquals("package demo\n\nprivate const val CONST_5000 = 5000\nfun timeout(): Int = CONST_5000\n", topOut)

        val compSrc = """
            package demo

            class Config {
                companion object {
                    const val EXISTING = 1
                }
                fun port(): Int = 8080|
            }
        """.trimIndent() + "\n"
        val compOut = apply(compSrc, KotlinExtractConstantActionProvider())
        assertTrue("private const val CONST_8080 = 8080" in compOut, compOut)
        assertTrue(compOut.indexOf("companion object {") == compOut.lastIndexOf("companion object {"), compOut)
    }

    @Test
    fun extractConstantSkippedInsideConstValInitializer() {
        val src = "package demo\nprivate const val TIMEOUT = 3000|\n"
        assertTrue(titles(src, KotlinExtractConstantActionProvider()).isEmpty())
    }

    @Test
    fun safeDeleteRemovesUnusedPrivateFunctionAndLocal() {
        val fnSrc = """
            package demo

            class Helper {
                fun use() = 1
                private fun unused|Helper(): Int = 42
            }
        """.trimIndent() + "\n"
        val fnOut = apply(fnSrc, KotlinSafeDeleteActionProvider())
        assertTrue("unusedHelper" !in fnOut, fnOut)
        assertTrue("fun use() = 1" in fnOut, fnOut)

        val localSrc = """
            package demo

            fun work() {
                val dead|Var = 99
                println("ok")
            }
        """.trimIndent() + "\n"
        val localOut = apply(localSrc, KotlinSafeDeleteActionProvider())
        assertTrue("deadVar" !in localOut, localOut)
        assertTrue("println(\"ok\")" in localOut, localOut)
    }

    @Test
    fun safeDeleteRefusesUsedDeclarations() {
        val usedFn = """
            package demo

            class Helper {
                fun run() = helper|Fn()
                private fun helperFn(): Int = 1
            }
        """.trimIndent() + "\n"
        val usedFnOnDecl = """
            package demo

            class Helper {
                fun run() = helperFn()
                private fun helper|Fn(): Int = 1
            }
        """.trimIndent() + "\n"
        assertTrue(titles(usedFnOnDecl, KotlinSafeDeleteActionProvider()).isEmpty())
        assertTrue(titles(usedFn, KotlinSafeDeleteActionProvider()).isEmpty())

        val usedLocal = """
            package demo

            fun work() {
                val used|Var = 10
                println(usedVar)
            }
        """.trimIndent() + "\n"
        assertTrue(titles(usedLocal, KotlinSafeDeleteActionProvider()).isEmpty())
    }

    private fun titles(codeWithCaret: String, provider: ActionProvider): List<String> =
        withTarget(codeWithCaret) { ctx -> provider.actions(ctx).map { it.title } }

    private fun apply(codeWithCaret: String, provider: ActionProvider): String =
        withTarget(codeWithCaret) { ctx ->
            val fixes = provider.actions(ctx)
            val fix = fixes.singleOrNull()
                ?: error("expected 1 action, got ${fixes.map { it.title }}")
            val text = ctx.target.parsed.text().toString()
            val edits = runBlocking { fix.computeEdits(Ctx(ctx.target)) }.edits.values.flatten()
            val sb = StringBuilder(text)
            for (e in edits.sortedByDescending { it.offset }) {
                sb.replace(e.offset, e.offset + e.oldLength, e.newText.toString())
            }
            sb.toString()
        }

    private fun <T> withTarget(codeWithCaret: String, block: (EditorActionContext) -> T): T {
        val at = codeWithCaret.indexOf('|')
        require(at >= 0) { "the fixture must mark the caret with |" }
        val clean = codeWithCaret.removeRange(at, at + 1)
        val doc = SnippetDoc(clean, DiskFile(srcDir.resolve("Use.kt")))
        val ctx = runBlocking {
            val parsed = analyzer.incrementalParser.parseFull(doc)
            analyzer.analyze(doc.file)
            EditorActionContext.of(
                Target(parsed, doc.file, analyzer),
                TextRange(at, at),
                KotlinLanguageBackend.LANGUAGE_ID,
            )
        }
        return block(ctx)
    }

    private class Target(
        override val parsed: ParsedFile,
        override val file: VirtualFile,
        override val resolver: SourceAnalyzer,
    ) : AnalysisTarget {
        override val documentVersion = 1L
        override val index: IndexService get() = error("no index needed")
        override val module: Module get() = error("no module needed")
        override fun checkCanceled() {}
    }

    private class Ctx(override val target: AnalysisTarget) : FixContext {
        override fun checkCanceled() {}
    }

    companion object {
        private val srcDir: Path = tempProject(mapOf("Local.kt" to "package demo\n"))
        private val analyzer = KotlinSourceAnalyzer(fakeContext(srcDir))
    }
}
