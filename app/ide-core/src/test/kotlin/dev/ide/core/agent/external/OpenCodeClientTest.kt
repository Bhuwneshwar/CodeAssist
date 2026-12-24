package dev.ide.core.agent.external

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpenCodeClientTest {

    @Test
    fun healthBasicAuthSessionsMessagesAndV1Fallback() {
        val lastAuth = AtomicReference<String?>(null)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        try {
            server.createContext("/api/info") { ex ->
                lastAuth.set(ex.requestHeaders.getFirst("Authorization"))
                val body = """{"status":"ready","version":"2.1.0"}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.createContext("/api/session") { ex ->
                val body = when (ex.requestMethod) {
                    "GET" -> """[{"id":"ses_1","title":"Demo"}]"""
                    "POST" -> """{"id":"ses_2","title":"Created"}"""
                    else -> "{}"
                }.toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.createContext("/api/session/ses_2/prompt") { ex ->
                val body = """{"id":"msg_1","role":"assistant","parts":[{"type":"text","text":"All fixed!"}]}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.createContext("/api/session/ses_2/message") { ex ->
                val body = """[{"id":"msg_1","role":"assistant","parts":[{"type":"text","text":"All fixed!"}]}]""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.createContext("/api/session/ses_2/abort") { ex ->
                val body = """{"ok":true}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.start()

            val client = OpenCodeClient("http://127.0.0.1:$port", password = "pw")
            val health = client.checkHealth().getOrThrow()
            assertTrue(health.online)
            assertEquals("v2", health.apiVersion)
            assertTrue(lastAuth.get()?.startsWith("Basic ") == true)

            val sessions = client.listSessions().getOrThrow()
            assertEquals(1, sessions.size)
            assertEquals("ses_1", sessions[0].id)

            val created = client.createSession("Created").getOrThrow()
            assertEquals("ses_2", created.id)

            val reply = client.sendPrompt("ses_2", "fix crash").getOrThrow()
            assertEquals("assistant", reply.role)
            assertEquals("All fixed!", reply.text)

            val msgs = client.listMessages("ses_2").getOrThrow()
            assertEquals(1, msgs.size)
            assertEquals("All fixed!", msgs[0].text)

            assertTrue(client.abortSession("ses_2").isSuccess)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun fallsBackToV1GlobalHealthWhenApiInfoReturns404() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        try {
            server.createContext("/api/info") { ex ->
                ex.sendResponseHeaders(404, 0)
                ex.responseBody.close()
            }
            server.createContext("/global/health") { ex ->
                val body = """{"healthy":true}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.start()

            val info = OpenCodeClient("http://127.0.0.1:$port").checkHealth().getOrThrow()
            assertTrue(info.online)
            assertEquals("v1", info.apiVersion)
        } finally {
            server.stop(0)
        }
    }
}
