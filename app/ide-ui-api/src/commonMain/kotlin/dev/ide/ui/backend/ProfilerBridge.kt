package dev.ide.ui.backend

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class ProfilerSourceMode(val label: String) {
    AUTO("Auto (Binder + ADB)"),
    BINDER("Binder Agent"),
    ADB("Wireless ADB"),
}

data class ProfilerThreadUi(
    val name: String,
    val state: String,
)

data class ProfilerSampleUi(
    val timestampMs: Long,
    val source: String,
    val fps: Float,
    val totalFrames: Int,
    val jankyFrames: Int,
    val p95FrameMs: Float,
    val javaHeapUsedMb: Float,
    val javaHeapMaxMb: Float,
    val nativeHeapMb: Float,
    val pssTotalMb: Float,
    val cpuPercent: Float,
    val threadCount: Int,
)

data class ProfilerUiState(
    val recording: Boolean = false,
    val sourceMode: ProfilerSourceMode = ProfilerSourceMode.AUTO,
    val binderConnected: Boolean = false,
    val packageName: String = "",
    val samples: List<ProfilerSampleUi> = emptyList(),
    val threads: List<ProfilerThreadUi> = emptyList(),
    val errorMessage: String? = null,
)

/**
 * Multiplatform Performance Profiler bridge (Phase 4): streams real-time FPS, jank, heap/PSS memory, CPU %,
 * and threads from `:applog-runtime`'s Binder agent and/or Wireless ADB `dumpsys`.
 */
interface ProfilerBridge {
    val supported: Boolean get() = false
    val state: StateFlow<ProfilerUiState>

    fun setSourceMode(mode: ProfilerSourceMode) {}
    fun setTargetPackage(packageName: String) {}
    fun setRecording(recording: Boolean) {}
    suspend fun sampleOnce() {}
    suspend fun forceGc() {}
    fun clearHistory() {}

    object Unsupported : ProfilerBridge {
        override val state: StateFlow<ProfilerUiState> = MutableStateFlow(ProfilerUiState())
    }
}

val LocalProfilerBridge = staticCompositionLocalOf<ProfilerBridge> { ProfilerBridge.Unsupported }
