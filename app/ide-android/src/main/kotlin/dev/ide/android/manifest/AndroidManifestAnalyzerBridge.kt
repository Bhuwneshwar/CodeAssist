package dev.ide.android.manifest

import dev.ide.core.IdeServicesBackend
import dev.ide.core.android.ManifestAnalyzer
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.ManifestAnalysisUi
import dev.ide.ui.backend.ManifestAnalyzerBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Android host [ManifestAnalyzerBridge]: delegates manifest merging, placeholder resolution,
 * AAR attribution, and permission/security auditing directly to [ManifestAnalyzer].
 */
class AndroidManifestAnalyzerBridge(
    private val backend: IdeBackend?,
) : ManifestAnalyzerBridge {

    override val supported: Boolean = true

    private val _state = MutableStateFlow(ManifestAnalysisUi())
    override val state: StateFlow<ManifestAnalysisUi> = _state.asStateFlow()

    override suspend fun analyzeModule(moduleName: String?, primaryOverrideXml: String?) {
        _state.value = _state.value.copy(busy = true, error = null)
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val services = (backend as? IdeServicesBackend)?.servicesOrNull
                ManifestAnalyzer.analyzeModule(
                    services = services,
                    moduleName = moduleName,
                    primaryOverrideXml = primaryOverrideXml,
                )
            }.getOrElse { err ->
                ManifestAnalysisUi(
                    moduleName = moduleName.orEmpty(),
                    error = err.message ?: "Manifest analysis failed",
                )
            }
        }
        _state.value = result.copy(busy = false)
    }
}
