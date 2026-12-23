package dev.ide.core.android

import dev.ide.ui.backend.AuditSeverityUi
import dev.ide.ui.backend.PermissionProtectionUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ManifestAnalyzerTest {

    @Test
    fun mergesLibraryPermissionsAndSubstitutesPlaceholders() {
        val appXml = """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="com.example.demo">
                <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="34" />
                <uses-permission android:name="android.permission.CAMERA" />
                <application android:name=".App">
                    <activity android:name=".MainActivity" android:exported="true">
                        <intent-filter>
                            <action android:name="android.intent.action.MAIN" />
                            <category android:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity>
                </application>
            </manifest>
        """.trimIndent()

        val libXml = """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="com.example.analytics">
                <uses-permission android:name="android.permission.INTERNET" />
                <application>
                    <provider
                        android:name="com.example.analytics.InitProvider"
                        android:authorities="${'$'}{applicationId}.analytics-init"
                        android:exported="false" />
                </application>
            </manifest>
        """.trimIndent()

        val report = ManifestAnalyzer.analyzeXml(
            primaryXml = appXml,
            sources = listOf(ManifestAnalyzer.SourceInput("analytics-aar", "AAR", libXml)),
            placeholders = mapOf("applicationId" to "com.example.demo.debug"),
        )

        assertNull(report.error)
        assertEquals("com.example.demo", report.packageName)
        assertEquals(26, report.minSdk)
        assertEquals(34, report.targetSdk)

        val camera = report.permissions.first { it.simpleName == "CAMERA" }
        assertEquals(PermissionProtectionUi.DANGEROUS, camera.protection)
        assertEquals("App manifest", camera.introducedBy)

        val internet = report.permissions.first { it.simpleName == "INTERNET" }
        assertEquals(PermissionProtectionUi.NORMAL, internet.protection)
        assertEquals("analytics-aar", internet.introducedBy)

        assertTrue("com.example.demo.debug.analytics-init" in report.mergedXml, report.mergedXml)
        assertEquals(2, report.components.size)
        assertEquals(2, report.sources.size)
    }

    @Test
    fun auditsMissingExportedAndCleartextAndSpecialPermissions() {
        val insecureXml = """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="com.example.audit">
                <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="34" />
                <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" />
                <application android:usesCleartextTraffic="true">
                    <receiver android:name=".BootReceiver">
                        <intent-filter>
                            <action android:name="android.intent.action.BOOT_COMPLETED" />
                        </intent-filter>
                    </receiver>
                    <service android:name=".OpenService" android:exported="true" />
                </application>
            </manifest>
        """.trimIndent()

        val report = ManifestAnalyzer.analyzeXml(insecureXml)
        assertNull(report.error)
        assertTrue(report.usesCleartextTraffic)
        assertTrue(report.findings.any { it.severity == AuditSeverityUi.ERROR && "exported" in it.title.lowercase() })
        assertTrue(report.findings.any { it.severity == AuditSeverityUi.WARNING && "cleartext" in it.title.lowercase() })
        assertTrue(report.findings.any { it.severity == AuditSeverityUi.WARNING && "without permission guard" in it.title.lowercase() })
        assertTrue(report.permissions.any { it.simpleName == "SYSTEM_ALERT_WINDOW" && it.protection == PermissionProtectionUi.SPECIAL })
    }
}
