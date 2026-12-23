package dev.ide.ui.backend

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class DebugSessionStatus {
    DISCONNECTED,
    WAITING_FOR_DEBUGGER,
    RUNNING,
    PAUSED,
}

data class BreakpointSpec(
    val filePath: String,
    val lineOneBased: Int,
    val enabled: Boolean = true,
)

data class DebugStackFrame(
    val frameId: Long,
    val threadId: Long,
    val className: String,
    val methodName: String,
    val sourceFile: String,
    val filePath: String?,
    val lineOneBased: Int,
)

data class DebugVariableNode(
    val id: String,
    val name: String,
    val typeName: String,
    val value: String,
    val expandable: Boolean = false,
    val objectId: Long = 0L,
    val tag: Int = 0,
    val children: List<DebugVariableNode> = emptyList(),
)

data class DebugWatchEntry(
    val expression: String,
    val value: String,
    val typeName: String = "",
)

data class DebugUiState(
    val status: DebugSessionStatus = DebugSessionStatus.DISCONNECTED,
    val targetPackage: String = "",
    val pid: Int? = null,
    val vmName: String = "",
    val suspendedThreadName: String = "",
    val pauseReason: String = "",
    val activeFilePath: String? = null,
    val activeLineOneBased: Int = -1,
    val selectedFrameId: Long? = null,
    val frames: List<DebugStackFrame> = emptyList(),
    val variables: List<DebugVariableNode> = emptyList(),
    val watches: List<DebugWatchEntry> = emptyList(),
    val breakpoints: List<BreakpointSpec> = emptyList(),
    val consoleLines: List<String> = emptyList(),
    val errorMessage: String? = null,
)

/**
 * Multiplatform host bridge for JDWP Step Debugging over Wireless ADB (`jdwp:<pid>`).
 * Breakpoints are tracked cleanly across all targets; live VM attach/stepping activates on Android hosts.
 */
interface DebugBridge {
    val supported: Boolean
    val state: StateFlow<DebugUiState>

    fun setProjectContext(rootPath: String?, defaultPackage: String?) {}
    fun toggleBreakpoint(filePath: String, lineOneBased: Int)
    fun setBreakpointEnabled(filePath: String, lineOneBased: Int, enabled: Boolean)
    fun removeBreakpoint(filePath: String, lineOneBased: Int)
    fun clearAllBreakpoints()

    suspend fun attachToRunningApp(packageName: String? = null)
    suspend fun launchAndDebugApp(packageName: String? = null)
    suspend fun selectStackFrame(frame: DebugStackFrame)
    suspend fun loadObjectChildren(variable: DebugVariableNode): List<DebugVariableNode>
    suspend fun addWatch(expression: String)
    fun removeWatch(expression: String)
    suspend fun stepOver()
    suspend fun stepInto()
    suspend fun stepOut()
    suspend fun resume()
    suspend fun pause()
    fun detach()

    /** Default local/desktop fallback: manages editor breakpoints reactively even when no ART JDWP target is present. */
    open class LocalOnly(override val supported: Boolean = false) : DebugBridge {
        protected val _state = MutableStateFlow(DebugUiState())
        override val state: StateFlow<DebugUiState> get() = _state

        override fun toggleBreakpoint(filePath: String, lineOneBased: Int) {
            if (lineOneBased <= 0) return
            _state.update { s ->
                val exists = s.breakpoints.any { it.filePath == filePath && it.lineOneBased == lineOneBased }
                val updated = if (exists) {
                    s.breakpoints.filterNot { it.filePath == filePath && it.lineOneBased == lineOneBased }
                } else {
                    (s.breakpoints + BreakpointSpec(filePath, lineOneBased)).sortedWith(compareBy({ it.filePath }, { it.lineOneBased }))
                }
                s.copy(breakpoints = updated)
            }
        }

        override fun setBreakpointEnabled(filePath: String, lineOneBased: Int, enabled: Boolean) {
            _state.update { s ->
                s.copy(
                    breakpoints = s.breakpoints.map { bp ->
                        if (bp.filePath == filePath && bp.lineOneBased == lineOneBased) bp.copy(enabled = enabled) else bp
                    },
                )
            }
        }

        override fun removeBreakpoint(filePath: String, lineOneBased: Int) {
            _state.update { s ->
                s.copy(breakpoints = s.breakpoints.filterNot { it.filePath == filePath && it.lineOneBased == lineOneBased })
            }
        }

        override fun clearAllBreakpoints() {
            _state.update { it.copy(breakpoints = emptyList()) }
        }

        override suspend fun attachToRunningApp(packageName: String?) {
            _state.update { it.copy(errorMessage = "Wireless ADB JDWP debugging requires Android runtime") }
        }

        override suspend fun launchAndDebugApp(packageName: String?) {
            _state.update { it.copy(errorMessage = "Wireless ADB JDWP debugging requires Android runtime") }
        }

        override suspend fun selectStackFrame(frame: DebugStackFrame) {}
        override suspend fun loadObjectChildren(variable: DebugVariableNode): List<DebugVariableNode> = emptyList()
        override suspend fun addWatch(expression: String) {
            val expr = expression.trim()
            if (expr.isEmpty()) return
            _state.update { s ->
                if (s.watches.any { it.expression == expr }) s
                else s.copy(watches = s.watches + DebugWatchEntry(expr, "<not attached>"))
            }
        }

        override fun removeWatch(expression: String) {
            _state.update { s -> s.copy(watches = s.watches.filterNot { it.expression == expression }) }
        }

        override suspend fun stepOver() {}
        override suspend fun stepInto() {}
        override suspend fun stepOut() {}
        override suspend fun resume() {}
        override suspend fun pause() {}
        override fun detach() {
            _state.update {
                it.copy(
                    status = DebugSessionStatus.DISCONNECTED,
                    pid = null,
                    frames = emptyList(),
                    variables = emptyList(),
                    activeFilePath = null,
                    activeLineOneBased = -1,
                )
            }
        }
    }
}

val LocalDebugBridge = staticCompositionLocalOf<DebugBridge> { DebugBridge.LocalOnly(supported = false) }
