package dev.ide.lang.java

import dev.ide.analysis.ActionProvider
import dev.ide.analysis.AnalysisTarget
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.index.IndexService
import dev.ide.lang.SourceAnalyzer
import dev.ide.lang.dom.ParsedFile
import dev.ide.lang.dom.TextRange
import dev.ide.lang.java.analysis.JavaExtractMethodActionProvider
import dev.ide.lang.java.analysis.JavaExtractVariableActionProvider
import dev.ide.lang.java.analysis.JavaInlineVariableActionProvider
import dev.ide.lang.java.env.JavaEnvironment
import dev.ide.model.Module
import dev.ide.vfs.VirtualFile
import dev.ide.vfs.local.LocalFileSystem
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

class JavaWave1ActionsTest {

    @Test
    fun extractVariableFromSelectedExpressionUsesJava8Type() {
        val src = """
            package app;
            class Sample {
                int calc(int a, int b) {
                    return [a + b * 2];
                }
            }
        """.trimIndent() + "\n"
        val out = apply(src, JavaExtractVariableActionProvider())
        assertTrue("int value = a + b * 2;" in out, out)
        assertTrue("return value;" in out, out)
    }

    @Test
    fun extractMethodFromStatementsPassesCapturedParameters() {
        val src = """
            package app;
            class Sample {
                void greet(String name) {
                    [String msg = "Hi " + name;
                    System.out.println(msg);]
                }
            }
        """.trimIndent() + "\n"
        val out = apply(src, JavaExtractMethodActionProvider())
        assertTrue("extracted(name);" in out, out)
        assertTrue("private void extracted(String name)" in out, out)
        assertTrue("String msg = \"Hi \" + name;" in out, out)
    }

    @Test
    fun extractMethodFromExpressionPreservesStaticModifier() {
        val src = """
            package app;
            class Sample {
                static int compute(int x) {
                    return [x * 3];
                }
            }
        """.trimIndent() + "\n"
        val out = apply(src, JavaExtractMethodActionProvider())
        assertTrue("return extracted(x);" in out, out)
        assertTrue("private static int extracted(int x)" in out, out)
        assertTrue("return x * 3;" in out, out)
    }

    @Test
    fun inlineVariableReplacesUsagesWithParensWhenNeeded() {
        val src = """
            package app;
            class Sample {
                int run(int x) {
                    int s|um = x + 1;
                    return sum * 2;
                }
            }
        """.trimIndent() + "\n"
        val out = apply(src, JavaInlineVariableActionProvider())
        assertTrue("int sum" !in out, out)
        assertTrue("return (x + 1) * 2;" in out, out)
    }

    @Test
    fun inlineVariableDeclinesMutatedLocal() {
        val src = """
            package app;
            class Sample {
                int run(int x) {
                    int c|ount = x;
                    count++;
                    return count;
                }
            }
        """.trimIndent() + "\n"
        assertTrue(titles(src, JavaInlineVariableActionProvider()).isEmpty())
    }

    private fun titles(fixture: String, provider: ActionProvider): List<String> =
        withTarget(fixture) { ctx -> provider.actions(ctx).map { it.title } }

    private fun apply(fixture: String, provider: ActionProvider): String =
        withTarget(fixture) { ctx ->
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

    private fun <T> withTarget(fixture: String, block: (EditorActionContext) -> T): T {
        val selStart = fixture.indexOf('[')
        val (src, range) = if (selStart >= 0) {
            val noOpen = fixture.removeRange(selStart, selStart + 1)
            val selEnd = noOpen.indexOf(']')
            require(selEnd >= selStart) { "missing closing ]" }
            noOpen.removeRange(selEnd, selEnd + 1) to TextRange(selStart, selEnd)
        } else {
            val at = fixture.indexOf('|')
            require(at >= 0) { "fixture must mark caret with | or selection with [...]" }
            fixture.removeRange(at, at + 1) to TextRange(at, at)
        }
        val dir = Files.createTempDirectory("java-wave1").toFile()
        val source = File(dir, "app/Sample.java").also { it.parentFile.mkdirs(); it.writeText(src) }
        val env = JavaEnvironment.create(emptyList(), listOf(dir), File(System.getProperty("java.home")))
        return try {
            val analyzer = JavaSourceAnalyzer(env)
            val file = LocalFileSystem(dir.toPath()).fileFor(source.path) as VirtualFile
            val parsed = runBlocking { analyzer.parsedFile(file) }
            block(EditorActionContext.of(Target(file, parsed, analyzer), range))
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
