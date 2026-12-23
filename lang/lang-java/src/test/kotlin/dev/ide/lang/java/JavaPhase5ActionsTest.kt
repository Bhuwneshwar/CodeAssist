package dev.ide.lang.java

import dev.ide.analysis.ActionProvider
import dev.ide.analysis.AnalysisTarget
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.index.IndexService
import dev.ide.lang.SourceAnalyzer
import dev.ide.lang.dom.ParsedFile
import dev.ide.lang.dom.TextRange
import dev.ide.lang.java.analysis.JavaExtractConstantActionProvider
import dev.ide.lang.java.analysis.JavaSafeDeleteActionProvider
import dev.ide.lang.java.env.JavaEnvironment
import dev.ide.model.Module
import dev.ide.vfs.VirtualFile
import dev.ide.vfs.local.LocalFileSystem
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

class JavaPhase5ActionsTest {

    @Test
    fun extractConstantCreatesPrivateStaticFinalField() {
        val src = """
            package app;
            class Sample {
                int timeout() {
                    return 5000|;
                }
            }
        """.trimIndent() + "\n"
        val out = apply(src, JavaExtractConstantActionProvider())
        assertTrue("private static final int CONST_5000 = 5000;" in out, out)
        assertTrue("return CONST_5000;" in out, out)
    }

    @Test
    fun extractStringConstantUsesCleanName() {
        val src = """
            package app;
            class Sample {
                String host() {
                    return "https://api.example.com"|;
                }
            }
        """.trimIndent() + "\n"
        val out = apply(src, JavaExtractConstantActionProvider())
        assertTrue("private static final String API_EXAMPLE_COM = \"https://api.example.com\";" in out, out)
        assertTrue("return API_EXAMPLE_COM;" in out, out)
    }

    @Test
    fun safeDeleteRemovesUnusedPrivateMethodAndLocalVar() {
        val fnSrc = """
            package app;
            class Sample {
                int active() { return 1; }
                private int dead|Helper() { return 2; }
            }
        """.trimIndent() + "\n"
        val fnOut = apply(fnSrc, JavaSafeDeleteActionProvider())
        assertTrue("deadHelper" !in fnOut, fnOut)
        assertTrue("int active()" in fnOut, fnOut)

        val localSrc = """
            package app;
            class Sample {
                void go() {
                    int unused|Count = 10;
                    System.out.println("hi");
                }
            }
        """.trimIndent() + "\n"
        val localOut = apply(localSrc, JavaSafeDeleteActionProvider())
        assertTrue("unusedCount" !in localOut, localOut)
        assertTrue("System.out.println(\"hi\")" in localOut, localOut)
    }

    @Test
    fun safeDeleteDeclinesUsedPrivateMember() {
        val src = """
            package app;
            class Sample {
                int run() { return helper|Fn(); }
                private int helperFn() { return 3; }
            }
        """.trimIndent() + "\n"
        val declCaret = """
            package app;
            class Sample {
                int run() { return helperFn(); }
                private int helper|Fn() { return 3; }
            }
        """.trimIndent() + "\n"
        assertTrue(titles(src, JavaSafeDeleteActionProvider()).isEmpty())
        assertTrue(titles(declCaret, JavaSafeDeleteActionProvider()).isEmpty())
    }

    private fun titles(codeWithCaret: String, provider: ActionProvider): List<String> =
        withTarget(codeWithCaret) { ctx -> provider.actions(ctx).map { it.title } }

    private fun apply(codeWithCaret: String, provider: ActionProvider): String =
        withTarget(codeWithCaret) { ctx ->
            val fixes = provider.actions(ctx)
            val fix = fixes.singleOrNull()
                ?: error("expected one action, got ${fixes.map { it.title }}")
            val text = ctx.target.parsed.text().toString()
            val edits = runBlocking { fix.computeEdits(Ctx(ctx.target)) }.edits.values.flatten()
            var out = text
            for (e in edits.sortedByDescending { it.offset }) {
                out = out.substring(0, e.offset) + e.newText + out.substring(e.offset + e.oldLength)
            }
            out
        }

    private fun <T> withTarget(codeWithCaret: String, block: (EditorActionContext) -> T): T {
        val at = codeWithCaret.indexOf('|')
        require(at >= 0) { "the fixture must mark the caret with |" }
        val src = codeWithCaret.removeRange(at, at + 1)
        val dir = Files.createTempDirectory("java-phase5").toFile()
        val source = File(dir, "app/Sample.java").also { it.parentFile.mkdirs(); it.writeText(src) }
        val env = JavaEnvironment.create(emptyList(), listOf(dir), File(System.getProperty("java.home")))
        return try {
            val analyzer = JavaSourceAnalyzer(env)
            val file = LocalFileSystem(dir.toPath()).fileFor(source.path) as VirtualFile
            val parsed = runBlocking { analyzer.parsedFile(file) }
            block(EditorActionContext.of(Target(file, parsed, analyzer), TextRange(at, at)))
        } finally {
            env.close()
            dir.deleteRecursively()
        }
    }

    private class Target(
        override val file: VirtualFile,
        override val parsed: ParsedFile,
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
}
