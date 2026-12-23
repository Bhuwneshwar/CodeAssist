package dev.ide.android.profiler

import dev.ide.android.adb.AndroidAdbBridge
import dev.ide.android.inspector.AndroidAppInspectorBridge
import dev.ide.core.adb.AdbDeviceOps
import dev.ide.core.inspector.InspectorWire
import dev.ide.core.profiler.ProfilerWire
import dev.ide.ui.backend.ProfilerBridge
import dev.ide.ui.backend.ProfilerSampleUi
import dev.ide.ui.backend.ProfilerSourceMode
import dev.ide.ui.backend.ProfilerThreadUi
import dev.ide.ui.backend.ProfilerUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Android host [ProfilerBridge]: captures live CPU, Java/Native/PSS memory, and Choreographer FPS/jank via
 * `:applog-runtime`'s Binder agent when attached, and seamlessly falls back to Wireless ADB `dumpsys meminfo`,
 * `dumpsys gfxinfo`, and `ps` for any target package.
 */
class AndroidProfilerBridge(
    private val inspectorBridge: AndroidAppInspectorBridge,
    private val adbBridge: AndroidAdbBridge,
) : ProfilerBridge {

    override val supported: Boolean = true

    private val _state = MutableStateFlow(ProfilerUiState())
    override val state: StateFlow<ProfilerUiState> = _state.asStateFlow()

    override fun setSourceMode(mode: ProfilerSourceMode) {
        _state.update { it.copy(sourceMode = mode, errorMessage = null) }
    }

    override fun setTargetPackage(packageName: String) {
        _state.update { it.copy(packageName = packageName.trim()) }
    }

    override fun setRecording(recording: Boolean) {
        _state.update { it.copy(recording = recording, errorMessage = null) }
    }

    override fun clearHistory() {
        _state.update { it.copy(samples = emptyList(), errorMessage = null) }
    }

    override suspend fun forceGc() = withContext(Dispatchers.IO) {
        if (!inspectorBridge.isAgentBound) {
            _state.update { it.copy(errorMessage = "Force GC requires an active debuggable Binder Agent session.") }
            return@withContext
        }
        val raw = inspectorBridge.transactAgentJson(InspectorWire.CMD_FORCE_GC)
        if (raw != null) {
            appendSampleJson(raw)
        }
    }

    override suspend fun sampleOnce() = withContext(Dispatchers.IO) {
        val cur = _state.value
        val bound = inspectorBridge.isAgentBound
        val boundPkg = inspectorBridge.boundPackageName
        if (boundPkg.isNotEmpty() && cur.packageName.isEmpty()) {
            _state.update { it.copy(packageName = boundPkg) }
        }
        val tryBinder = bound && cur.sourceMode != ProfilerSourceMode.ADB
        if (tryBinder) {
            val raw = inspectorBridge.transactAgentJson(InspectorWire.CMD_GET_PROFILER_SAMPLE)
            if (raw != null && appendSampleJson(raw)) {
                _state.update { it.copy(binderConnected = true, errorMessage = null) }
                return@withContext
            }
        }
        if (cur.sourceMode == ProfilerSourceMode.BINDER) {
            _state.update {
                it.copy(
                    binderConnected = bound,
                    errorMessage = "Binder Agent not connected. Run a debug build or switch mode to Auto / Wireless ADB.",
                )
            }
            return@withContext
        }

        // Fallback: Wireless ADB dumpsys
        val pkg = _state.value.packageName.ifBlank { boundPkg }
        if (pkg.isBlank()) {
            _state.update { it.copy(binderConnected = bound, errorMessage = "Enter a target package name for Wireless ADB profiling.") }
            return@withContext
        }
        val client = adbBridge.ensureAdbClient()
        if (client == null) {
            _state.update { it.copy(binderConnected = bound, errorMessage = "Connect Wireless ADB or attach a debug build.") }
            return@withContext
        }
        val q = AdbDeviceOps.shellQuote(pkg)
        val memRaw = runCatching { client.execShell("dumpsys meminfo $q") }.getOrDefault("")
        val gfxRaw = runCatching { client.execShell("dumpsys gfxinfo $q") }.getOrDefault("")
        val psRaw = runCatching { client.execShell("ps -A -o PID,%CPU,ARGS | grep $q") }.getOrDefault("")
        val mem = ProfilerWire.parseDumpsysMeminfo(memRaw)
        val gfx = ProfilerWire.parseDumpsysGfxinfo(gfxRaw)
        val cpu = ProfilerWire.parsePsCpu(pkg, psRaw)

        val uiSample = ProfilerSampleUi(
            timestampMs = System.currentTimeMillis(),
            source = "adb",
            fps = gfx.fps,
            totalFrames = gfx.totalFrames,
            jankyFrames = gfx.jankyFrames,
            p95FrameMs = gfx.p95FrameMs,
            javaHeapUsedMb = mem.javaHeapMb,
            javaHeapMaxMb = mem.javaHeapMb.coerceAtLeast(64f),
            nativeHeapMb = mem.nativeHeapMb,
            pssTotalMb = mem.pssTotalMb,
            cpuPercent = cpu,
            threadCount = 0,
        )
        _state.update { st ->
            st.copy(
                binderConnected = bound,
                samples = (st.samples + uiSample).takeLast(90),
                errorMessage = if (mem.pssTotalMb == 0f && gfx.totalFrames == 0) "No ADB metrics found for '$pkg' (is app running?)." else null,
            )
        }
    }

    private fun appendSampleJson(rawJson: String): Boolean {
        val parsed = ProfilerWire.parseBinderSample(rawJson) ?: return false
        val uiSample = ProfilerSampleUi(
            timestampMs = parsed.timestampMs,
            source = parsed.source,
            fps = parsed.fps,
            totalFrames = parsed.totalFrames,
            jankyFrames = parsed.jankyFrames,
            p95FrameMs = parsed.p95FrameMs,
            javaHeapUsedMb = parsed.javaHeapUsedMb,
            javaHeapMaxMb = parsed.javaHeapMaxMb,
            nativeHeapMb = parsed.nativeHeapMb,
            pssTotalMb = parsed.pssTotalMb,
            cpuPercent = parsed.cpuPercent,
            threadCount = parsed.threadCount,
        )
        val threadUis = parsed.threads.map { ProfilerThreadUi(it.name, it.state) }
        _state.update { st ->
            st.copy(
                samples = (st.samples + uiSample).takeLast(90),
                threads = threadUis,
                errorMessage = null,
            )
        }
        return true
    }
}
