package dev.ide.ui.backend

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class PermissionProtectionUi {
    DANGEROUS,
    SPECIAL,
    SIGNATURE,
    NORMAL,
}

enum class AuditSeverityUi {
    ERROR,
    WARNING,
    INFO,
}

data class ManifestPermissionUi(
    val name: String,
    val simpleName: String,
    val protection: PermissionProtectionUi,
    val maxSdkVersion: Int? = null,
    val introducedBy: String = "App manifest",
    val note: String = "",
)

data class ManifestComponentUi(
    val kind: String,
    val name: String,
    val exported: String? = null,
    val permission: String? = null,
    val intentActions: List<String> = emptyList(),
    val hasIntentFilter: Boolean = false,
)

data class ManifestAuditFindingUi(
    val severity: AuditSeverityUi,
    val title: String,
    val detail: String,
    val target: String = "",
)

data class ManifestSourceUi(
    val label: String,
    val kind: String,
    val permissionCount: Int = 0,
    val componentCount: Int = 0,
)

data class ManifestDiagnosticUi(
    val severity: AuditSeverityUi,
    val message: String,
)

data class ManifestAnalysisUi(
    val moduleName: String = "",
    val variantName: String = "",
    val availableModules: List<String> = emptyList(),
    val packageName: String = "",
    val minSdk: Int? = null,
    val targetSdk: Int? = null,
    val versionCode: String? = null,
    val versionName: String? = null,
    val usesCleartextTraffic: Boolean = false,
    val allowBackup: Boolean? = null,
    val permissions: List<ManifestPermissionUi> = emptyList(),
    val features: List<String> = emptyList(),
    val components: List<ManifestComponentUi> = emptyList(),
    val findings: List<ManifestAuditFindingUi> = emptyList(),
    val sources: List<ManifestSourceUi> = emptyList(),
    val diagnostics: List<ManifestDiagnosticUi> = emptyList(),
    val mergedXml: String = "",
    val busy: Boolean = false,
    val error: String? = null,
)

/**
 * Multiplatform bridge for Merged Manifest & Permissions Analysis (Phase 5).
 */
interface ManifestAnalyzerBridge {
    val supported: Boolean get() = false
    val state: StateFlow<ManifestAnalysisUi>

    suspend fun analyzeModule(moduleName: String? = null, primaryOverrideXml: String? = null) {}

    object Unsupported : ManifestAnalyzerBridge {
        override val state: StateFlow<ManifestAnalysisUi> = MutableStateFlow(ManifestAnalysisUi())
    }
}

val LocalManifestAnalyzerBridge = staticCompositionLocalOf<ManifestAnalyzerBridge> { ManifestAnalyzerBridge.Unsupported }
