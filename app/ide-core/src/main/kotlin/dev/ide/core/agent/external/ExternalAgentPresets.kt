package dev.ide.core.agent.external

import dev.ide.core.build.TermuxGradleBridge
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Pure-JVM configuration and command preset generators for connecting **OpenCode** and **Google Antigravity**
 * to RebyB Code Assist through official, documented, ban-safe protocols only (MCP Streamable HTTP / Relay /
 * stdio, `opencode serve` HTTP API, and CLI launchers via Termux `RUN_COMMAND`).
 */
object ExternalAgentPresets {

    const val DEFAULT_MCP_PORT = 8765
    const val DEFAULT_MCP_URL = "http://127.0.0.1:$DEFAULT_MCP_PORT/mcp"
    const val DEFAULT_OPENCODE_URL = "http://127.0.0.1:4096"

    private val prettyJson = Json { prettyPrint = true }

    fun normalizeBaseUrl(raw: String, fallback: String = DEFAULT_OPENCODE_URL): String {
        val trimmed = raw.trim().ifBlank { fallback }
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "http://$trimmed"
        }
        return withScheme.trimEnd('/')
    }

    /** Generates an official OpenCode `opencode.jsonc` / `opencode.json` remote MCP config entry. */
    fun openCodeConfigJson(
        mcpUrl: String = DEFAULT_MCP_URL,
        serverName: String = "rebyb-codeassist",
    ): String {
        val safeUrl = mcpUrl.trim().ifBlank { DEFAULT_MCP_URL }
        val obj = buildJsonObject {
            put("\$schema", "https://opencode.ai/config.json")
            putJsonObject("mcp") {
                put(
                    serverName,
                    buildJsonObject {
                        put("type", "remote")
                        put("url", safeUrl)
                        put("enabled", true)
                    },
                )
            }
        }
        return prettyJson.encodeToString(JsonObject.serializer(), obj)
    }

    /**
     * Generates an official Google Antigravity `mcp_config.json` entry (Streamable HTTP for phone/ADB/Relay,
     * or stdio if [stdioJarOrBin] is provided for desktop).
     */
    fun antigravityMcpConfigJson(
        mcpUrl: String = DEFAULT_MCP_URL,
        serverName: String = "rebyb-codeassist",
        stdioJarOrBin: String = "",
        projectDir: String = "",
    ): String {
        val obj = buildJsonObject {
            putJsonObject("mcpServers") {
                val stdio = stdioJarOrBin.trim()
                if (stdio.isNotEmpty()) {
                    put(
                        serverName,
                        buildJsonObject {
                            put("command", "java")
                            put(
                                "args",
                                buildJsonArray {
                                    add(kotlinx.serialization.json.JsonPrimitive("-jar"))
                                    add(kotlinx.serialization.json.JsonPrimitive(stdio))
                                    if (projectDir.isNotBlank()) {
                                        add(kotlinx.serialization.json.JsonPrimitive("--project"))
                                        add(kotlinx.serialization.json.JsonPrimitive(projectDir.trim()))
                                    }
                                },
                            )
                        },
                    )
                } else {
                    val safeUrl = mcpUrl.trim().ifBlank { DEFAULT_MCP_URL }
                    put(
                        serverName,
                        buildJsonObject {
                            put("serverUrl", safeUrl)
                            put("type", "http")
                            put("url", safeUrl)
                        },
                    )
                }
            }
        }
        return prettyJson.encodeToString(JsonObject.serializer(), obj)
    }

    fun adbForwardCommand(port: Int = DEFAULT_MCP_PORT): String =
        "adb forward tcp:$port tcp:$port"

    /** User-triggered Termux install script for OpenCode CLI (never executed automatically by the IDE). */
    fun termuxOpenCodeInstallScript(): String = buildString {
        append("#!/data/data/com.termux/files/usr/bin/bash\n")
        append("set -e\n")
        append("echo '=== Install OpenCode CLI in Termux ==='\n")
        append("pkg update -y && pkg install -y nodejs-lts curl\n")
        append("npm install -g @opencode/cli || curl -fsSL https://opencode.ai/v2/install | bash\n")
        append("opencode --version || true\n")
        append("echo 'Done! Return to RebyB Code Assist -> External AI Agents.'\n")
    }

    /** Shell script to launch `opencode serve` locally in Termux with optional Basic Auth password. */
    fun termuxOpenCodeServeCommand(port: Int = 4096, password: String = ""): String = buildString {
        val cleanPass = password.trim()
        if (cleanPass.isNotEmpty()) {
            append("export OPENCODE_SERVER_PASSWORD=").append(TermuxGradleBridge.shellQuote(cleanPass)).append(" && ")
        }
        append("opencode serve --port ").append(port)
    }

    /** Builds a headless `opencode run --format json` command safely single-quoted. */
    fun termuxOpenCodeRunCommand(
        prompt: String,
        model: String = "",
        attachUrl: String = "",
    ): String = buildString {
        append("opencode run --format json")
        val cleanAttach = attachUrl.trim()
        if (cleanAttach.isNotEmpty()) {
            append(" --attach ").append(TermuxGradleBridge.shellQuote(cleanAttach))
        }
        val cleanModel = model.trim()
        if (cleanModel.isNotEmpty()) {
            append(" --model ").append(TermuxGradleBridge.shellQuote(cleanModel))
        }
        val cleanPrompt = prompt.trim().ifBlank { "Review the project for errors." }
        append(' ').append(TermuxGradleBridge.shellQuote(cleanPrompt))
    }

    /** Builds a command to start Google Antigravity CLI (`agy`) in Termux/Proot. */
    fun termuxAntigravityCliCommand(prompt: String = ""): String {
        val p = prompt.trim()
        return if (p.isEmpty()) "agy" else "agy " + TermuxGradleBridge.shellQuote(p)
    }
}
