package dev.ide.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.LtrContent
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.LocalExternalAgentBridge
import dev.ide.ui.components.Chip
import dev.ide.ui.components.ExpressiveScaffold
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Ide
import kotlinx.coroutines.launch

private enum class ExternalAgentTab(val label: String) {
    OpenCode("OpenCode"),
    Antigravity("Google Antigravity"),
    McpConfigs("MCP Configs"),
}

/**
 * Unified hub for connecting **OpenCode** (`opencode serve` HTTP API + MCP + Termux CLI) and
 * **Google Antigravity** (official MCP `mcp_config.json`, Relay, `agy` CLI, and custom SDK HTTP endpoint).
 */
@Composable
fun ExternalAgentsScreen(
    backend: IdeBackend?,
    onBack: () -> Unit,
) {
    val bridge = LocalExternalAgentBridge.current
    val state by bridge.state.collectAsState()
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var tab by remember { mutableStateOf(ExternalAgentTab.OpenCode) }
    var ocUrl by remember { mutableStateOf("http://127.0.0.1:4096") }
    var ocPassword by remember { mutableStateOf("") }
    var ocPrompt by remember { mutableStateOf("") }
    var ocCliPrompt by remember { mutableStateOf("Inspect the latest app crash and suggest a fix") }
    var agyPrompt by remember { mutableStateOf("") }
    var agyCustomUrl by remember { mutableStateOf("http://127.0.0.1:8080") }
    var agyCustomToken by remember { mutableStateOf("") }

    LaunchedEffect(bridge) {
        bridge.refreshStatus()
    }

    ExpressiveScaffold(
        title = "External AI Agents",
        onBack = onBack,
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Mode tabs
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ExternalAgentTab.entries.forEach { t ->
                    val sel = tab == t
                    Chip(
                        text = t.label,
                        modifier = Modifier.clickable { tab = t },
                        fill = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                        textColor = if (sel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButtonCa(CaIcons.refresh, "Refresh status", { bridge.refreshStatus() }, boxSize = 28, iconSize = 15)
            }

            state.statusMessage?.let { msg ->
                Text(msg, style = MaterialTheme.typography.labelSmall, color = Ide.colors.success)
            }
            state.errorMessage?.let { err ->
                Text(err, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            }

            when (tab) {
                ExternalAgentTab.OpenCode -> {
                    Column(
                        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AgentCard("OpenCode HTTP Server (opencode serve)") {
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Chip(
                                    text = if (state.openCodeOnline) "OpenCode: ${state.openCodeStatus}" else "OpenCode: ${state.openCodeStatus}",
                                    fill = (if (state.openCodeOnline) Ide.colors.success else Ide.colors.warning).copy(alpha = 0.16f),
                                    textColor = if (state.openCodeOnline) Ide.colors.success else Ide.colors.warning,
                                )
                                Chip(
                                    text = if (state.termuxInstalled && state.termuxPermissionGranted) "Termux: Ready" else "Termux: Check setup",
                                    fill = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            AgentField("Server URL", ocUrl, { ocUrl = it })
                            AgentField("Server Password (OPENCODE_SERVER_PASSWORD, optional)", ocPassword, { ocPassword = it }, masked = true)
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                AgentPill("Check / Connect", CaIcons.refresh, primary = true) {
                                    scope.launch { bridge.checkOpenCode(ocUrl, ocPassword) }
                                }
                                AgentPill("New Session", CaIcons.sparkle) {
                                    scope.launch { bridge.createOpenCodeSession(ocUrl, ocPassword, "RebyB Code Assist") }
                                }
                                AgentPill("Start in Termux", CaIcons.terminal) {
                                    bridge.launchInTermux(bridge.buildOpenCodeServeCommand(4096, ocPassword), background = false)
                                }
                                AgentPill("Copy Install Script", CaIcons.copy) {
                                    clipboard.setText(AnnotatedString(bridge.buildOpenCodeInstallScript()))
                                }
                            }
                        }

                        if (state.openCodeSessions.isNotEmpty()) {
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("Sessions:", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                                state.openCodeSessions.forEach { s ->
                                    val sel = s.id == state.selectedSessionId
                                    Chip(
                                        text = s.title.take(24),
                                        modifier = Modifier.clickable {
                                            scope.launch { bridge.selectOpenCodeSession(ocUrl, ocPassword, s.id) }
                                        },
                                        fill = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                        textColor = if (sel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        AgentCard("Session Chat") {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 120.dp, max = 260.dp)
                                    .clip(RoundedCornerShape(Ca.radius.sm))
                                    .background(Ide.colors.consoleBg)
                                    .padding(8.dp),
                            ) {
                                if (state.openCodeMessages.isEmpty()) {
                                    Text(
                                        "Connect to `opencode serve` and send a prompt (or start a session) to chat here.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.outline,
                                    )
                                } else {
                                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        items(state.openCodeMessages, key = { it.id }) { msg ->
                                            SelectionContainer {
                                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                    Text(
                                                        msg.role.uppercase(),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontWeight = FontWeight.Bold,
                                                        color = if (msg.role == "user") MaterialTheme.colorScheme.primary else Ide.colors.success,
                                                    )
                                                    Text(msg.text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(Modifier.weight(1f)) {
                                    AgentField("Prompt", ocPrompt, { ocPrompt = it })
                                }
                                if (state.busy && state.selectedSessionId.isNotBlank()) {
                                    AgentPill("Abort", CaIcons.stop) {
                                        scope.launch { bridge.abortOpenCode(ocUrl, ocPassword, state.selectedSessionId) }
                                    }
                                } else {
                                    AgentPill("Send", CaIcons.play, primary = true) {
                                        val toSend = ocPrompt
                                        ocPrompt = ""
                                        scope.launch {
                                            bridge.sendOpenCodePrompt(ocUrl, ocPassword, state.selectedSessionId, toSend)
                                        }
                                    }
                                }
                            }
                        }

                        AgentCard("Headless CLI (Termux `opencode run`)") {
                            AgentField("One-shot prompt", ocCliPrompt, { ocCliPrompt = it })
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                val cmd = bridge.buildOpenCodeRunCommand(ocCliPrompt, if (state.openCodeOnline) ocUrl else "")
                                AgentPill("Run in Termux", CaIcons.terminal, primary = true) {
                                    bridge.launchInTermux(cmd, background = false)
                                }
                                AgentPill("Copy Command", CaIcons.copy) {
                                    clipboard.setText(AnnotatedString(cmd))
                                }
                            }
                        }
                    }
                }

                ExternalAgentTab.Antigravity -> {
                    Column(
                        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AgentCard("Official Ban-Safe Integration") {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(CaIcons.sparkle, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                Text(
                                    "Uses official MCP (`mcp_config.json`), hosted Relay, Antigravity CLI (`agy`), or your own Python SDK HTTP endpoint. No OAuth spoofing or undocumented internal endpoints.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                "Note: Built-in Gemini API (Google AI Studio key) is also available in the IDE's AI Agent panel.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.outline,
                            )
                        }

                        val activeMcpUrl = state.mcpRelayUrl.ifBlank { state.mcpHostUrl }
                        AgentCard("1-Click Antigravity MCP Config") {
                            Text(
                                "Active MCP URL: $activeMcpUrl (${if (state.mcpHostRunning) "server running" else "start MCP server in Use with Claude / AI settings"})",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                "Exposes project editing, diagnostics, build tasks, plus new read-only crash tools: list_crashes & get_crash_detail.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.outline,
                            )
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                AgentPill("Copy mcp_config.json", CaIcons.copy, primary = true) {
                                    clipboard.setText(AnnotatedString(bridge.buildAntigravityMcpConfigJson(activeMcpUrl)))
                                }
                                AgentPill("Copy adb forward", CaIcons.code) {
                                    clipboard.setText(AnnotatedString("adb forward tcp:${state.mcpHostPort} tcp:${state.mcpHostPort}"))
                                }
                            }
                        }

                        AgentCard("Antigravity CLI (`agy`) via Termux") {
                            AgentField("Initial prompt (optional)", agyPrompt, { agyPrompt = it })
                            val agyCmd = bridge.buildAntigravityCliCommand(agyPrompt)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                AgentPill("Launch `agy` in Termux", CaIcons.terminal, primary = true) {
                                    bridge.launchInTermux(agyCmd, background = false)
                                }
                                AgentPill("Copy Command", CaIcons.copy) {
                                    clipboard.setText(AnnotatedString(agyCmd))
                                }
                            }
                        }

                        AgentCard("Custom Antigravity SDK HTTP Endpoint") {
                            AgentField("Endpoint URL", agyCustomUrl, { agyCustomUrl = it })
                            AgentField("Bearer Token (optional)", agyCustomToken, { agyCustomToken = it }, masked = true)
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                AgentPill("Probe Endpoint", CaIcons.refresh) {
                                    scope.launch { bridge.probeCustomEndpoint(agyCustomUrl, agyCustomToken) }
                                }
                                if (state.customEndpointStatus.isNotBlank()) {
                                    Text(
                                        state.customEndpointStatus,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                ExternalAgentTab.McpConfigs -> {
                    val activeMcpUrl = state.mcpRelayUrl.ifBlank { state.mcpHostUrl }
                    val ocJson = remember(activeMcpUrl) { bridge.buildOpenCodeConfigJson(activeMcpUrl) }
                    val agJson = remember(activeMcpUrl) { bridge.buildAntigravityMcpConfigJson(activeMcpUrl) }
                    Column(
                        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AgentCard("Connection Info") {
                            Text(
                                "Local MCP Server: ${state.mcpHostUrl} (${if (state.mcpHostRunning) "RUNNING" else "OFF"})",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (state.mcpRelayUrl.isNotBlank()) {
                                Text(
                                    "Public Relay URL: ${state.mcpRelayUrl}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Ide.colors.success,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                AgentPill("Copy adb forward", CaIcons.copy) {
                                    clipboard.setText(AnnotatedString("adb forward tcp:${state.mcpHostPort} tcp:${state.mcpHostPort}"))
                                }
                            }
                        }
                        AgentCard("OpenCode (`opencode.jsonc`)") {
                            CodeSnippetCard(ocJson)
                            AgentPill("Copy OpenCode Config", CaIcons.copy, primary = true) {
                                clipboard.setText(AnnotatedString(ocJson))
                            }
                        }
                        AgentCard("Google Antigravity (`mcp_config.json`)") {
                            CodeSnippetCard(agJson)
                            AgentPill("Copy Antigravity Config", CaIcons.copy, primary = true) {
                                clipboard.setText(AnnotatedString(agJson))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentCard(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Ca.radius.md))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
        content()
    }
}

@Composable
private fun CodeSnippetCard(text: String) {
    LtrContent {
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Ca.radius.sm))
                .background(Ide.colors.consoleBg)
                .padding(8.dp)
                .horizontalScroll(rememberScrollState()),
        ) {
            SelectionContainer {
                Text(text, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, softWrap = false)
            }
        }
    }
}

@Composable
private fun AgentPill(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = if (primary) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (primary) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .clip(RoundedCornerShape(Ca.radius.pill))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, null, Modifier.size(14.dp), tint = fg)
        Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1)
    }
}

@Composable
private fun AgentField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    masked: Boolean = false,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Ca.radius.sm))
                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.sm))
                .padding(horizontal = 8.dp, vertical = 7.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                textStyle = Ide.type.codeSmall.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                visualTransformation = if (masked) PasswordVisualTransformation() else VisualTransformation.None,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
