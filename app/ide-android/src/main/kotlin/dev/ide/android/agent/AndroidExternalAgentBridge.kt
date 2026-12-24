package dev.ide.android.agent

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import dev.ide.core.agent.external.ExternalAgentPresets
import dev.ide.core.agent.external.OpenCodeClient
import dev.ide.core.build.TermuxGradleBridge
import dev.ide.ui.backend.ExternalAgentBridge
import dev.ide.ui.backend.ExternalAgentUiState
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.OpenCodeMessageUi
import dev.ide.ui.backend.OpenCodeSessionUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Android host [ExternalAgentBridge] connecting **OpenCode** (`opencode serve` HTTP API + MCP + Termux CLI)
 * and **Google Antigravity** (official MCP `mcp_config.json`, Relay, `agy` CLI, and custom SDK HTTP endpoint).
 * Zero unofficial OAuth spoofing or undocumented endpoints.
 */
class AndroidExternalAgentBridge(
    private val backend: IdeBackend?,
    private val context: Context,
) : ExternalAgentBridge {

    override val supported: Boolean = true

    private val _state = MutableStateFlow(ExternalAgentUiState())
    override val state: StateFlow<ExternalAgentUiState> = _state.asStateFlow()

    override fun refreshStatus() {
        val mcpHost = runCatching { backend?.agent?.mcpHost?.value }.getOrNull()
        val mcpRelay = runCatching { backend?.agent?.mcpRelay?.value }.getOrNull()
        val installed = runCatching {
            context.packageManager.getPackageInfo(TermuxGradleBridge.TERMUX_PACKAGE, 0)
        }.isSuccess
        val permGranted = installed &&
            context.checkSelfPermission(TermuxGradleBridge.TERMUX_RUN_COMMAND_PERMISSION) == PackageManager.PERMISSION_GRANTED
        val port = mcpHost?.port?.takeIf { it > 0 } ?: ExternalAgentPresets.DEFAULT_MCP_PORT
        val hostUrl = mcpHost?.url?.takeIf { it.isNotBlank() } ?: "http://127.0.0.1:$port/mcp"
        _state.update { cur ->
            cur.copy(
                mcpHostRunning = mcpHost?.running == true,
                mcpHostPort = port,
                mcpHostUrl = hostUrl,
                mcpRelayUrl = mcpRelay?.url.orEmpty(),
                termuxInstalled = installed,
                termuxPermissionGranted = permGranted,
            )
        }
    }

    override suspend fun checkOpenCode(baseUrl: String, password: String) = withContext(Dispatchers.IO) {
        _state.update { it.copy(busy = true, errorMessage = null, statusMessage = null) }
        val res = OpenCodeClient(baseUrl, password).checkHealth()
        _state.update { cur ->
            res.fold(
                onSuccess = { info ->
                    cur.copy(
                        busy = false,
                        openCodeOnline = info.online,
                        openCodeStatus = info.summary,
                        statusMessage = "Connected to OpenCode (${info.apiVersion}).",
                        errorMessage = null,
                    )
                },
                onFailure = { err ->
                    cur.copy(
                        busy = false,
                        openCodeOnline = false,
                        openCodeStatus = "Offline",
                        errorMessage = "OpenCode unreachable: ${err.message}",
                    )
                },
            )
        }
        if (res.isSuccess) refreshOpenCodeSessions(baseUrl, password)
    }

    override suspend fun refreshOpenCodeSessions(baseUrl: String, password: String) = withContext(Dispatchers.IO) {
        val res = OpenCodeClient(baseUrl, password).listSessions()
        _state.update { cur ->
            res.fold(
                onSuccess = { list ->
                    val uiList = list.map { OpenCodeSessionUi(it.id, it.title) }
                    val keepId = cur.selectedSessionId.takeIf { id -> uiList.any { it.id == id } }
                        ?: uiList.firstOrNull()?.id.orEmpty()
                    cur.copy(openCodeSessions = uiList, selectedSessionId = keepId, errorMessage = null)
                },
                onFailure = { err ->
                    cur.copy(errorMessage = "Could not list sessions: ${err.message}")
                },
            )
        }
    }

    override suspend fun createOpenCodeSession(baseUrl: String, password: String, title: String) = withContext(Dispatchers.IO) {
        _state.update { it.copy(busy = true, errorMessage = null) }
        val res = OpenCodeClient(baseUrl, password).createSession(title)
        _state.update { cur ->
            res.fold(
                onSuccess = { s ->
                    val item = OpenCodeSessionUi(s.id, s.title)
                    cur.copy(
                        busy = false,
                        openCodeOnline = true,
                        openCodeSessions = listOf(item) + cur.openCodeSessions.filterNot { it.id == s.id },
                        selectedSessionId = s.id,
                        openCodeMessages = emptyList(),
                        statusMessage = "Created session '${s.title}'.",
                    )
                },
                onFailure = { err ->
                    cur.copy(busy = false, errorMessage = "Failed to create session: ${err.message}")
                },
            )
        }
    }

    override suspend fun selectOpenCodeSession(baseUrl: String, password: String, sessionId: String) = withContext(Dispatchers.IO) {
        _state.update { it.copy(selectedSessionId = sessionId, busy = true, errorMessage = null) }
        val res = OpenCodeClient(baseUrl, password).listMessages(sessionId)
        _state.update { cur ->
            res.fold(
                onSuccess = { msgs ->
                    cur.copy(
                        busy = false,
                        openCodeMessages = msgs.map { OpenCodeMessageUi(it.id, it.role, it.text) },
                    )
                },
                onFailure = { err ->
                    cur.copy(busy = false, errorMessage = "Failed to load messages: ${err.message}")
                },
            )
        }
    }

    override suspend fun sendOpenCodePrompt(
        baseUrl: String,
        password: String,
        sessionId: String,
        prompt: String,
    ) = withContext(Dispatchers.IO) {
        val text = prompt.trim()
        if (text.isEmpty()) return@withContext
        val userMsg = OpenCodeMessageUi("local-${System.currentTimeMillis()}", "user", text)
        _state.update { cur ->
            cur.copy(
                busy = true,
                errorMessage = null,
                openCodeMessages = cur.openCodeMessages + userMsg,
            )
        }
        val client = OpenCodeClient(baseUrl, password)
        val activeSession = sessionId.trim().ifBlank {
            val created = client.createSession("RebyB Code Assist")
            if (created.isFailure) {
                _state.update { it.copy(busy = false, errorMessage = "Session error: ${created.exceptionOrNull()?.message}") }
                return@withContext
            }
            val s = created.getOrThrow()
            _state.update { cur ->
                cur.copy(
                    selectedSessionId = s.id,
                    openCodeSessions = listOf(OpenCodeSessionUi(s.id, s.title)) + cur.openCodeSessions,
                )
            }
            s.id
        }

        val res = client.sendPrompt(activeSession, text)
        _state.update { cur ->
            res.fold(
                onSuccess = { reply ->
                    cur.copy(
                        busy = false,
                        openCodeMessages = cur.openCodeMessages + OpenCodeMessageUi(reply.id, reply.role, reply.text),
                        statusMessage = "Reply received.",
                    )
                },
                onFailure = { err ->
                    cur.copy(busy = false, errorMessage = "Prompt failed: ${err.message}")
                },
            )
        }
    }

    override suspend fun abortOpenCode(baseUrl: String, password: String, sessionId: String) = withContext(Dispatchers.IO) {
        if (sessionId.isBlank()) return@withContext
        val res = OpenCodeClient(baseUrl, password).abortSession(sessionId)
        _state.update {
            if (res.isSuccess) it.copy(busy = false, statusMessage = "Abort sent.")
            else it.copy(busy = false, errorMessage = "Abort failed: ${res.exceptionOrNull()?.message}")
        }
    }

    override suspend fun probeCustomEndpoint(url: String, bearerToken: String) = withContext(Dispatchers.IO) {
        _state.update { it.copy(busy = true, errorMessage = null, customEndpointStatus = "") }
        val res = OpenCodeClient(url).probeEndpoint(bearerToken)
        _state.update { cur ->
            res.fold(
                onSuccess = { info ->
                    cur.copy(busy = false, customEndpointStatus = info, statusMessage = "Endpoint reachable.")
                },
                onFailure = { err ->
                    cur.copy(busy = false, customEndpointStatus = "Unreachable", errorMessage = "Endpoint error: ${err.message}")
                },
            )
        }
    }

    override fun buildOpenCodeConfigJson(mcpUrl: String): String =
        ExternalAgentPresets.openCodeConfigJson(mcpUrl)

    override fun buildAntigravityMcpConfigJson(mcpUrl: String): String =
        ExternalAgentPresets.antigravityMcpConfigJson(mcpUrl)

    override fun buildOpenCodeInstallScript(): String =
        ExternalAgentPresets.termuxOpenCodeInstallScript()

    override fun buildOpenCodeServeCommand(port: Int, password: String): String =
        ExternalAgentPresets.termuxOpenCodeServeCommand(port, password)

    override fun buildOpenCodeRunCommand(prompt: String, attachUrl: String): String =
        ExternalAgentPresets.termuxOpenCodeRunCommand(prompt, attachUrl = attachUrl)

    override fun buildAntigravityCliCommand(prompt: String): String =
        ExternalAgentPresets.termuxAntigravityCliCommand(prompt)

    override fun launchInTermux(script: String, background: Boolean) {
        refreshStatus()
        val snap = _state.value
        if (!snap.termuxInstalled) {
            _state.update { it.copy(errorMessage = "Termux (com.termux) is not installed.") }
            return
        }
        if (!snap.termuxPermissionGranted) {
            _state.update {
                it.copy(errorMessage = "Grant 'Run commands in Termux environment' permission in App Info → Permissions, and enable allow-external-apps = true in ~/.termux/termux.properties.")
            }
            return
        }
        val res = runCatching {
            val intent = Intent(TermuxGradleBridge.TERMUX_RUN_COMMAND_ACTION).apply {
                component = ComponentName(TermuxGradleBridge.TERMUX_PACKAGE, TermuxGradleBridge.TERMUX_RUN_COMMAND_SERVICE)
                putExtra(TermuxGradleBridge.EXTRA_COMMAND_PATH, TermuxGradleBridge.TERMUX_BASH_PATH)
                putExtra(TermuxGradleBridge.EXTRA_ARGUMENTS, TermuxGradleBridge.buildTermuxBashArgs(script))
                putExtra(TermuxGradleBridge.EXTRA_BACKGROUND, background)
                putExtra(TermuxGradleBridge.EXTRA_SESSION_ACTION, "0")
            }
            context.startService(intent)
        }
        _state.update {
            if (res.isSuccess) it.copy(statusMessage = "Dispatched command to Termux.", errorMessage = null)
            else it.copy(errorMessage = "Termux dispatch failed: ${res.exceptionOrNull()?.message}")
        }
    }
}
