package dev.ide.core.agent.external

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExternalAgentPresetsTest {

    @Test
    fun generatesValidOpenCodeAndAntigravityMcpConfigs() {
        val json = Json
        val ocRaw = ExternalAgentPresets.openCodeConfigJson("http://127.0.0.1:8765/mcp")
        val oc = json.parseToJsonElement(ocRaw).jsonObject
        val ocServer = oc["mcp"]!!.jsonObject["rebyb-codeassist"]!!.jsonObject
        assertEquals("remote", ocServer["type"]!!.jsonPrimitive.content)
        assertEquals("http://127.0.0.1:8765/mcp", ocServer["url"]!!.jsonPrimitive.content)

        val agHttpRaw = ExternalAgentPresets.antigravityMcpConfigJson("https://relay.example/mcp")
        val agHttp = json.parseToJsonElement(agHttpRaw).jsonObject
        val agServer = agHttp["mcpServers"]!!.jsonObject["rebyb-codeassist"]!!.jsonObject
        assertEquals("https://relay.example/mcp", agServer["serverUrl"]!!.jsonPrimitive.content)
        assertEquals("http", agServer["type"]!!.jsonPrimitive.content)

        val agStdioRaw = ExternalAgentPresets.antigravityMcpConfigJson(
            stdioJarOrBin = "/opt/agent-mcp.jar",
            projectDir = "/work/app",
        )
        val agStdio = json.parseToJsonElement(agStdioRaw).jsonObject
        val args = agStdio["mcpServers"]!!.jsonObject["rebyb-codeassist"]!!.jsonObject["args"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertEquals(listOf("-jar", "/opt/agent-mcp.jar", "--project", "/work/app"), args)
    }

    @Test
    fun normalizesUrlsAndBuildsSafeTermuxCommands() {
        assertEquals("http://127.0.0.1:4096", ExternalAgentPresets.normalizeBaseUrl("127.0.0.1:4096/"))
        assertEquals("https://ai.example.com", ExternalAgentPresets.normalizeBaseUrl("https://ai.example.com///"))
        assertEquals("adb forward tcp:8765 tcp:8765", ExternalAgentPresets.adbForwardCommand(8765))

        val serve = ExternalAgentPresets.termuxOpenCodeServeCommand(4096, "s'ecret")
        assertTrue(serve.contains("OPENCODE_SERVER_PASSWORD='s'\"'\"'ecret'"))
        assertTrue(serve.contains("opencode serve --port 4096"))

        val run = ExternalAgentPresets.termuxOpenCodeRunCommand("Fix bug's crash", attachUrl = "http://127.0.0.1:4096")
        assertTrue(run.contains("--format json"))
        assertTrue(run.contains("--attach 'http://127.0.0.1:4096'"))
        assertTrue(run.contains("'Fix bug'\"'\"'s crash'"))

        val agy = ExternalAgentPresets.termuxAntigravityCliCommand("Check diagnostics")
        assertEquals("agy 'Check diagnostics'", agy)
    }
}
