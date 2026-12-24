package dev.ide.core.agent.external

import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Pure-JVM HTTP client for the official `opencode serve` API (V2 `/api/...` routes with graceful V1 fallback).
 * Zero external HTTP deps — uses `HttpURLConnection` (Android API-26 safe) and `kotlinx.serialization.json`.
 */
class OpenCodeClient(
    baseUrl: String = ExternalAgentPresets.DEFAULT_OPENCODE_URL,
    private val password: String = "",
    private val username: String = "opencode",
    private val timeoutMs: Int = 20_000,
) {
    private val rootUrl: String = ExternalAgentPresets.normalizeBaseUrl(baseUrl)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    data class ServerInfo(val online: Boolean, val summary: String, val apiVersion: String = "v2")
    data class Session(val id: String, val title: String, val updatedMs: Long = 0L)
    data class Message(val id: String, val role: String, val text: String)

    fun checkHealth(): Result<ServerInfo> = runCatching {
        // OpenCode V2 exposes GET /api/info; older V1 builds exposed GET /global/health.
        val v2 = runCatching { httpRequest("GET", "/api/info") }
        if (v2.isSuccess) {
            val body = v2.getOrThrow()
            val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            val ver = obj?.str("version")?.ifBlank { null } ?: "v2"
            val status = obj?.str("status")?.ifBlank { null } ?: "ready"
            return@runCatching ServerInfo(true, "Online ($status, $ver)", apiVersion = "v2")
        }
        val v1 = httpRequest("GET", "/global/health")
        ServerInfo(true, "Online (v1: ${v1.take(80).replace('\n', ' ')})", apiVersion = "v1")
    }

    fun listSessions(): Result<List<Session>> = runCatching {
        val body = requestWithFallback("GET", "/api/session", "/session")
        val el = json.parseToJsonElement(body)
        val arr: JsonArray = when (el) {
            is JsonArray -> el
            is JsonObject -> (el["sessions"] as? JsonArray) ?: (el["data"] as? JsonArray) ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id").ifBlank { obj.str("sessionID") }.ifBlank { return@mapNotNull null }
            val title = obj.str("title").ifBlank { id }
            Session(id = id, title = title)
        }
    }

    fun createSession(title: String = "RebyB Code Assist"): Result<Session> = runCatching {
        val payload = buildJsonObject {
            if (title.isNotBlank()) put("title", title.trim())
        }.toString()
        val body = requestWithFallback("POST", "/api/session", "/session", payload)
        val obj = json.parseToJsonElement(body).jsonObject
        val id = obj.str("id").ifBlank { obj.str("sessionID") }
        if (id.isBlank()) error("OpenCode server returned no session id: ${body.take(160)}")
        Session(id = id, title = obj.str("title").ifBlank { title })
    }

    fun listMessages(sessionId: String): Result<List<Message>> = runCatching {
        val safeId = sessionId.trim()
        val body = requestWithFallback("GET", "/api/session/$safeId/message", "/session/$safeId/message")
        val el = json.parseToJsonElement(body)
        val arr: JsonArray = when (el) {
            is JsonArray -> el
            is JsonObject -> (el["messages"] as? JsonArray) ?: (el["data"] as? JsonArray) ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        arr.mapNotNull { parseMessageElement(it) }
    }

    fun sendPrompt(sessionId: String, prompt: String, model: String = ""): Result<Message> = runCatching {
        val safeId = sessionId.trim()
        val payload = buildJsonObject {
            put(
                "parts",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", prompt)
                        },
                    )
                },
            )
            if (model.isNotBlank()) put("model", model.trim())
        }.toString()
        val body = runCatching {
            httpRequest("POST", "/api/session/$safeId/prompt", payload)
        }.recoverCatching {
            httpRequest("POST", "/api/session/$safeId/message", payload)
        }.recoverCatching {
            httpRequest("POST", "/session/$safeId/message", payload)
        }.getOrThrow()

        val parsed = runCatching { parseMessageElement(json.parseToJsonElement(body)) }.getOrNull()
        parsed ?: Message(id = "reply-${System.currentTimeMillis()}", role = "assistant", text = body.take(2000))
    }

    fun abortSession(sessionId: String): Result<Unit> = runCatching {
        val safeId = sessionId.trim()
        requestWithFallback("POST", "/api/session/$safeId/abort", "/session/$safeId/abort", "{}")
        Unit
    }

    /** Probe a user-hosted Google Antigravity SDK HTTP wrapper (or any compatible agent health endpoint). */
    fun probeEndpoint(bearerToken: String = ""): Result<String> = runCatching {
        val conn = openConnection("$rootUrl/", "GET")
        if (bearerToken.isNotBlank()) {
            conn.setRequestProperty("Authorization", "Bearer ${bearerToken.trim()}")
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        if (code in 200..499) "HTTP $code: ${text.take(120).replace('\n', ' ').ifBlank { "reachable" }}"
        else error("HTTP $code: ${text.take(160)}")
    }

    private fun requestWithFallback(method: String, primaryPath: String, fallbackPath: String, body: String? = null): String {
        val first = runCatching { httpRequest(method, primaryPath, body) }
        if (first.isSuccess) return first.getOrThrow()
        val err = first.exceptionOrNull()
        if (err is HttpStatusException && err.code == 404) {
            return httpRequest(method, fallbackPath, body)
        }
        throw err ?: IllegalStateException("Request failed")
    }

    private fun httpRequest(method: String, path: String, body: String? = null): String {
        val conn = openConnection(rootUrl + path, method)
        if (password.isNotBlank()) {
            val raw = "$username:$password".toByteArray(Charsets.UTF_8)
            val encoded = Base64.getEncoder().encodeToString(raw)
            conn.setRequestProperty("Authorization", "Basic $encoded")
        }
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        if (code !in 200..299) {
            throw HttpStatusException(code, text.take(240).ifBlank { "HTTP $code" })
        }
        return text
    }

    private fun openConnection(url: String, method: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "RebyB-CodeAssist")
        }

    private fun parseMessageElement(el: JsonElement): Message? {
        val obj = el as? JsonObject ?: return null
        val info = obj["info"] as? JsonObject
        val id = obj.str("id").ifBlank { info?.str("id").orEmpty() }.ifBlank { "msg" }
        val role = obj.str("role").ifBlank { info?.str("role").orEmpty() }.ifBlank { "assistant" }
        val parts = (obj["parts"] as? JsonArray)?.mapNotNull { part ->
            val po = part as? JsonObject ?: return@mapNotNull null
            if (po.str("type") == "text" || po.containsKey("text")) po.str("text").takeIf { it.isNotEmpty() } else null
        }.orEmpty()
        val text = if (parts.isNotEmpty()) parts.joinToString("\n") else obj.str("text")
        return Message(id = id, role = role, text = text)
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString || it.content != "null" }?.content.orEmpty()

    private class HttpStatusException(val code: Int, message: String) : RuntimeException("HTTP $code: $message")
}
