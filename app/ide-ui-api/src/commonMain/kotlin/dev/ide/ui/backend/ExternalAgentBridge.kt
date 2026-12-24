package dev.ide.ui.backend

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class OpenCodeSessionUi(
    val id: String,
    val title: String,
)

data class OpenCodeMessageUi(
    val id: String,
    val role: String,
    val text: String,
)

data class ExternalAgentUiState(
    val mcpHostRunning: Boolean = false,
    val mcpHostUrl: String = "http://127.0.0.1:8765/mcp",
    val mcpHostPort: Int = 8765,
    val mcpRelayUrl: String = "",
    val openCodeOnline: Boolean = false,
    val openCodeStatus: String = "Not checked",
    val openCodeSessions: List<OpenCodeSessionUi> = emptyList(),
    val selectedSessionId: String = "",
    val openCodeMessages: List<OpenCodeMessageUi> = emptyList(),
    val customEndpointStatus: String = "",
    val termuxInstalled: Boolean = false,
    val termuxPermissionGranted: Boolean = false,
    val busy: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

/**
 * Multiplatform bridge for integrating external AI agents (**OpenCode** & **Google Antigravity**) via
 * official, ban-safe protocols only: MCP Streamable HTTP / Relay, `opencode serve` HTTP API, and Termux CLI.
 * Kept separate from `IdeBackend` so `RemoteIdeBackend` stays untouched.
 */
interface ExternalAgentBridge {
    val supported: Boolean get() = false
    val state: StateFlow<ExternalAgentUiState>

    fun refreshStatus() {}
    suspend fun checkOpenCode(baseUrl: String, password: String = "") {}
    suspend fun refreshOpenCodeSessions(baseUrl: String, password: String = "") {}
    suspend fun createOpenCodeSession(baseUrl: String, password: String = "", title: String = "RebyB Code Assist") {}
    suspend fun selectOpenCodeSession(baseUrl: String, password: String = "", sessionId: String) {}
    suspend fun sendOpenCodePrompt(baseUrl: String, password: String = "", sessionId: String, prompt: String) {}
    suspend fun abortOpenCode(baseUrl: String, password: String = "", sessionId: String) {}
    suspend fun probeCustomEndpoint(url: String, bearerToken: String = "") {}

    fun buildOpenCodeConfigJson(mcpUrl: String): String = ""
    fun buildAntigravityMcpConfigJson(mcpUrl: String): String = ""
    fun buildOpenCodeInstallScript(): String = ""
    fun buildOpenCodeServeCommand(port: Int = 4096, password: String = ""): String = ""
    fun buildOpenCodeRunCommand(prompt: String, attachUrl: String = ""): String = ""
    fun buildAntigravityCliCommand(prompt: String = ""): String = ""
    fun launchInTermux(script: String, background: Boolean = false) {}

    object Unsupported : ExternalAgentBridge {
        override val state: StateFlow<ExternalAgentUiState> = MutableStateFlow(ExternalAgentUiState())
    }
}

val LocalExternalAgentBridge = staticCompositionLocalOf<ExternalAgentBridge> { ExternalAgentBridge.Unsupported }
