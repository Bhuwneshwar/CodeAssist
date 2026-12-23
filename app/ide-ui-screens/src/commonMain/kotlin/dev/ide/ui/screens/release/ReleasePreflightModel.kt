package dev.ide.ui.screens.release

import dev.ide.ui.backend.AuditSeverityUi
import dev.ide.ui.backend.ManifestAnalysisUi
import dev.ide.ui.backend.PermissionProtectionUi
import dev.ide.ui.backend.RunTaskOption
import dev.ide.ui.backend.UiSigningAssignments

enum class PreflightStatus {
    PASS,
    WARN,
    FAIL,
}

data class PreflightCheck(
    val id: String,
    val title: String,
    val detail: String,
    val status: PreflightStatus,
    val actionLabel: String? = null,
    val actionTarget: String? = null,
)

data class PreflightReport(
    val checks: List<PreflightCheck>,
    val score: Int,
    val blockers: Int,
    val warnings: Int,
    val passed: Int,
) {
    val readyForPlayStore: Boolean get() = blockers == 0
}

object ReleasePreflightModel {

    const val ACTION_MANIFEST = "manifest"
    const val ACTION_KEYSTORE = "keystore"
    const val ACTION_R8 = "r8"
    const val ACTION_MODULE_CONFIG = "moduleConfig"

    fun evaluate(
        moduleName: String,
        manifest: ManifestAnalysisUi,
        signing: UiSigningAssignments?,
        proguardRulesText: String?,
        nowEpochMs: Long,
    ): PreflightReport {
        val checks = ArrayList<PreflightCheck>()

        // 1. Package ID
        val pkg = manifest.packageName.trim()
        checks += when {
            pkg.isEmpty() -> PreflightCheck(
                "pkg", "Application ID / Package", "Missing package name in AndroidManifest.xml.",
                PreflightStatus.FAIL, "Module Config", ACTION_MODULE_CONFIG,
            )
            pkg.startsWith("com.example.") -> PreflightCheck(
                "pkg", "Application ID ($pkg)", "Google Play rejects placeholder 'com.example.*' application IDs.",
                PreflightStatus.WARN, "Module Config", ACTION_MODULE_CONFIG,
            )
            else -> PreflightCheck("pkg", "Application ID ($pkg)", "Valid non-example package name.", PreflightStatus.PASS)
        }

        // 2. Version code / name
        val vc = manifest.versionCode?.toIntOrNull()
        val vn = manifest.versionName?.trim().orEmpty()
        checks += when {
            vc == null || vc <= 0 || vn.isEmpty() -> PreflightCheck(
                "version", "Version Code & Name",
                "Set versionCode (>0) and versionName (found code=${manifest.versionCode ?: "unset"}, name=${vn.ifEmpty { "unset" }}).",
                PreflightStatus.FAIL, "Module Config", ACTION_MODULE_CONFIG,
            )
            else -> PreflightCheck("version", "Version ($vn / code $vc)", "Version metadata is ready for Play Console.", PreflightStatus.PASS)
        }

        // 3. Target SDK level
        val targetSdk = manifest.targetSdk
        checks += when {
            targetSdk == null -> PreflightCheck(
                "targetSdk", "Target SDK", "targetSdkVersion could not be determined.",
                PreflightStatus.WARN, "Module Config", ACTION_MODULE_CONFIG,
            )
            targetSdk < 33 -> PreflightCheck(
                "targetSdk", "Target SDK ($targetSdk)", "Google Play requires API 34+ for new app submissions & updates.",
                PreflightStatus.FAIL, "Module Config", ACTION_MODULE_CONFIG,
            )
            targetSdk == 33 -> PreflightCheck(
                "targetSdk", "Target SDK ($targetSdk)", "Consider upgrading targetSdk to 34 or 35 for current Play policy.",
                PreflightStatus.WARN, "Module Config", ACTION_MODULE_CONFIG,
            )
            else -> PreflightCheck("targetSdk", "Target SDK ($targetSdk)", "Meets modern Android target SDK requirements.", PreflightStatus.PASS)
        }

        // 4. Merged Manifest merger & API 31+ exported audit
        val manifestErrors = manifest.findings.count { it.severity == AuditSeverityUi.ERROR }
        checks += when {
            manifest.error != null -> PreflightCheck(
                "manifest", "Merged Manifest Audit", manifest.error ?: "Manifest merge failed.",
                PreflightStatus.FAIL, "Merged Manifest", ACTION_MANIFEST,
            )
            manifestErrors > 0 -> PreflightCheck(
                "manifest", "Merged Manifest Audit", "$manifestErrors critical manifest error(s) (e.g. missing android:exported).",
                PreflightStatus.FAIL, "Merged Manifest", ACTION_MANIFEST,
            )
            manifest.usesCleartextTraffic -> PreflightCheck(
                "manifest", "Cleartext Traffic Enabled", "android:usesCleartextTraffic=\"true\" is enabled; disable for production HTTPS safety.",
                PreflightStatus.WARN, "Merged Manifest", ACTION_MANIFEST,
            )
            else -> PreflightCheck("manifest", "Merged Manifest Audit", "No critical manifest errors or cleartext HTTP flags.", PreflightStatus.PASS)
        }

        // 5. Special permissions note
        val specialCount = manifest.permissions.count { it.protection == PermissionProtectionUi.SPECIAL }
        if (specialCount > 0) {
            checks += PreflightCheck(
                "specialPerms", "Special Permissions ($specialCount)",
                "Prepare Play Console declaration forms for special-access permissions.",
                PreflightStatus.WARN, "Merged Manifest", ACTION_MANIFEST,
            )
        }

        // 6. Release Signing Keystore
        val releaseAssign = signing?.assignments?.firstOrNull { it.buildType.equals("release", ignoreCase = true) }
        val ks = releaseAssign?.keystoreId?.let { id -> signing.keystores.firstOrNull { it.id == id } }
        val validUntil = ks?.validUntilEpochMs
        val thirtyDaysMs = 30L * 24L * 60L * 60L * 1000L
        checks += when {
            releaseAssign?.keystoreId == null -> PreflightCheck(
                "signing", "Release Signing Keystore",
                "No release keystore assigned to :$moduleName; Play Store requires a non-debug upload key.",
                PreflightStatus.FAIL, "Keystores", ACTION_KEYSTORE,
            )
            validUntil != null && validUntil < nowEpochMs -> PreflightCheck(
                "signing", "Release Keystore Expired",
                "Keystore '${ks.name}' certificate has expired.",
                PreflightStatus.FAIL, "Keystores", ACTION_KEYSTORE,
            )
            validUntil != null && validUntil < nowEpochMs + thirtyDaysMs -> PreflightCheck(
                "signing", "Keystore Expiring Soon",
                "Keystore '${ks.name}' expires within 30 days.",
                PreflightStatus.WARN, "Keystores", ACTION_KEYSTORE,
            )
            else -> PreflightCheck(
                "signing", "Release Signing (${releaseAssign.keystoreName ?: "Assigned"})",
                "Upload keystore is configured for the release build type.",
                PreflightStatus.PASS,
            )
        }

        // 7. R8 / ProGuard rules readiness
        checks += when {
            proguardRulesText == null -> PreflightCheck(
                "proguard", "R8 / ProGuard Rules",
                "No proguard-rules.pro file detected. Add keep rules & line numbers before enabling R8 minify.",
                PreflightStatus.WARN, "R8 Studio", ACTION_R8,
            )
            "linenumbertable" !in proguardRulesText.lowercase() -> PreflightCheck(
                "proguard", "R8 Retrace Line Numbers",
                "proguard-rules.pro does not explicitly keep SourceFile/LineNumberTable for crash retracing.",
                PreflightStatus.WARN, "R8 Studio", ACTION_R8,
            )
            else -> PreflightCheck(
                "proguard", "R8 / ProGuard Rules",
                "proguard-rules.pro found with SourceFile/LineNumberTable configured.",
                PreflightStatus.PASS,
            )
        }

        val passed = checks.count { it.status == PreflightStatus.PASS }
        val warnings = checks.count { it.status == PreflightStatus.WARN }
        val blockers = checks.count { it.status == PreflightStatus.FAIL }
        val rawScore = if (checks.isEmpty()) 0 else {
            ((passed * 100) + (warnings * 55)) / checks.size
        }

        return PreflightReport(
            checks = checks,
            score = rawScore.coerceIn(0, 100),
            blockers = blockers,
            warnings = warnings,
            passed = passed,
        )
    }

    /** Locate the preferred release bundle (.aab) and release APK assemble tasks for [moduleName]. */
    fun findReleaseTasks(
        tasks: List<RunTaskOption>,
        moduleName: String,
    ): Pair<RunTaskOption?, RunTaskOption?> {
        val bundle = tasks.firstOrNull { it.id.startsWith("bundle:$moduleName:") && "release" in it.id.lowercase() }
            ?: tasks.firstOrNull { it.id.startsWith("bundle:$moduleName:") }
        val assemble = tasks.firstOrNull { it.id.startsWith("assemble:$moduleName:") && "release" in it.id.lowercase() }
            ?: tasks.firstOrNull { it.id.startsWith("build:$moduleName:") && "release" in it.id.lowercase() }
        return bundle to assemble
    }
}
