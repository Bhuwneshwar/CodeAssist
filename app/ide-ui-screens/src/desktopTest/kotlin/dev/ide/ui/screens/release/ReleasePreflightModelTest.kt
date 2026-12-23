package dev.ide.ui.screens.release

import dev.ide.ui.backend.AuditSeverityUi
import dev.ide.ui.backend.ManifestAnalysisUi
import dev.ide.ui.backend.ManifestAuditFindingUi
import dev.ide.ui.backend.RunTaskOption
import dev.ide.ui.backend.UiKeystore
import dev.ide.ui.backend.UiSigningAssignment
import dev.ide.ui.backend.UiSigningAssignments
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReleasePreflightModelTest {

    @Test
    fun reportsBlockersWhenKeystoreAndExportedAreMissing() {
        val manifest = ManifestAnalysisUi(
            packageName = "com.example.demo",
            versionCode = null,
            versionName = null,
            targetSdk = 32,
            findings = listOf(ManifestAuditFindingUi(AuditSeverityUi.ERROR, "Missing android:exported", "Fix it")),
        )
        val report = ReleasePreflightModel.evaluate("app", manifest, signing = null, proguardRulesText = null, nowEpochMs = 1000L)
        assertFalse(report.readyForPlayStore)
        assertTrue(report.blockers >= 3)
        assertTrue(report.checks.any { it.id == "signing" && it.status == PreflightStatus.FAIL })
        assertTrue(report.checks.any { it.id == "targetSdk" && it.status == PreflightStatus.FAIL })
    }

    @Test
    fun passesReadyAppAndFindsBundleReleaseTask() {
        val now = 1_000_000L
        val manifest = ManifestAnalysisUi(
            packageName = "ai.rebyb.studio",
            versionCode = "12",
            versionName = "1.2.0",
            targetSdk = 35,
            usesCleartextTraffic = false,
        )
        val signing = UiSigningAssignments(
            moduleName = "app",
            keystores = listOf(UiKeystore("k1", "upload", "upload.jks", "key0", null, null, now + 365L * 86_400_000L)),
            assignments = listOf(UiSigningAssignment("release", "k1", "upload")),
        )
        val report = ReleasePreflightModel.evaluate(
            moduleName = "app",
            manifest = manifest,
            signing = signing,
            proguardRulesText = "-keepattributes SourceFile,LineNumberTable",
            nowEpochMs = now,
        )
        assertTrue(report.readyForPlayStore)
        assertEquals(0, report.blockers)
        assertEquals(100, report.score)

        val (bundle, assemble) = ReleasePreflightModel.findReleaseTasks(
            listOf(
                RunTaskOption("bundle:app:debug", "bundleDebug", "android"),
                RunTaskOption("bundle:app:release", "bundleRelease", "android"),
                RunTaskOption("assemble:app:release", "assembleRelease", "android"),
            ),
            moduleName = "app",
        )
        assertEquals("bundle:app:release", bundle?.id)
        assertEquals("assemble:app:release", assemble?.id)
    }
}
