package dev.ide.ui.screens.inspect

import dev.ide.ui.backend.UiDiagnostic
import dev.ide.ui.backend.UiSeverity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InspectCodeModelTest {

    @Test
    fun flagsHardcodedXmlTextButIgnoresStringRefs() {
        val layout = """
            <LinearLayout>
                <TextView android:text="Hello World" />
                <TextView android:text="@string/app_name" />
                <EditText android:hint="Enter email" />
            </LinearLayout>
        """.trimIndent()
        val issues = InspectCodeModel.scanExtraRules("/app/src/main/res/layout/activity_main.xml", layout)
        assertEquals(2, issues.size)
        assertTrue(issues.all { it.category == InspectionCategory.HARDCODED_STRING })
        assertTrue(issues.any { "Hello World" in it.message && it.line == 2 })
        assertTrue(issues.any { "Enter email" in it.message && it.line == 4 })
    }

    @Test
    fun scansKotlinAndJavaSecurityDeprecatedEmptyCatchAndTodo() {
        val src = """
            class Legacy {
                // TODO: migrate to coroutines
                fun run() {
                    val t = AsyncTask<Void, Void, Void>()
                    try {
                        getSharedPreferences("p", MODE_WORLD_READABLE)
                        System.out.println("debug")
                    } catch (e: Exception) { }
                }
            }
        """.trimIndent()
        val issues = InspectCodeModel.scanExtraRules("/app/src/main/java/Legacy.kt", src)
        assertTrue(issues.any { it.category == InspectionCategory.TODO_FIXME })
        assertTrue(issues.any { it.category == InspectionCategory.DEPRECATED_API })
        assertTrue(issues.any { it.category == InspectionCategory.SECURITY && it.severity == InspectionSeverity.WARNING })
        assertTrue(issues.any { it.category == InspectionCategory.CODE_HYGIENE && "Empty catch" in it.message })
        assertTrue(issues.any { it.category == InspectionCategory.CODE_HYGIENE && "stdout" in it.message })

        val testIssues = InspectCodeModel.scanExtraRules("/app/src/test/java/LegacyTest.kt", src)
        assertFalse(testIssues.any { it.category == InspectionCategory.CODE_HYGIENE }, "hygiene skipped in tests")
        assertTrue(testIssues.any { it.category == InspectionCategory.TODO_FIXME })
    }

    @Test
    fun mapsBackendDiagnosticsAndComputesSummary() {
        val diagErr = UiDiagnostic(UiSeverity.Error, line = 10, col = 3, message = "Unresolved reference foo", startOffset = 100, endOffset = 103)
        val diagUnused = UiDiagnostic(UiSeverity.Warning, line = 2, col = 1, message = "Unused import", startOffset = 12, endOffset = 25, unused = true)
        val list = listOf(
            InspectCodeModel.fromBackendDiagnostic("/a/Foo.kt", diagErr),
            InspectCodeModel.fromBackendDiagnostic("/a/Foo.kt", diagUnused),
        )
        val summary = InspectCodeModel.summarize(list)
        assertEquals(2, summary.totalIssues)
        assertEquals(1, summary.errors)
        assertEquals(1, summary.warnings)
        assertEquals(1, summary.affectedFiles)
        assertEquals(1, summary.byCategory[InspectionCategory.UNUSED])
    }
}
