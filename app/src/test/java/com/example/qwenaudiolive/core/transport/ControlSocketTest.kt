package com.example.qwenaudiolive.core.transport

import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.JsonValue
import com.example.qwenaudiolive.support.LogEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlSocketTest {
    @Test fun connectsWithBearerReceivesSendsAndCountsBytes() = runBlocking {
        val server = MockWebServer()
        server.start()
        val entries = ArrayList<LogEntry>()
        Diag.testInit({ entries.add(it) })
        try {
            val clientGot = CompletableDeferred<JsonValue>()
            val opened = CompletableDeferred<Unit>()
            val serverGot = CompletableDeferred<String>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("{\"type\":\"session.created\",\"event_id\":\"srv_1\",\"session\":{\"id\":\"sess_x\"}}")
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    serverGot.complete(text)
                }
            }))
            var failed: Throwable? = null
            val socket = ControlSocket(
                url = server.url("/api-ws/v1/live?model=qwen-audio-4-live").toString(),
                apiKey = "key-abc-123456", trace = "tr123456", conn = "conn1",
                onOpen = { opened.complete(Unit) },
                onMessage = { clientGot.complete(it) },
                onClosed = { _, _ -> },
                onFailure = { t, _ -> failed = t },
            )
            socket.connect()
            withTimeout(5000) { opened.await() }
            val got = withTimeout(5000) { clientGot.await() }
            assertEquals("session.created", got["type"]?.string)
            assertEquals("sess_x", got["session"]?.get("id")?.string)
            assertNull(failed)
            assertTrue(socket.send(JsonValue.of("type" to "session.close", "event_id" to "close_1")))
            val sent = withTimeout(5000) { serverGot.await() }
            val sentJson = JsonValue.parse(sent)!!
            assertEquals("session.close", sentJson["type"]?.string)
            assertEquals("close_1", sentJson["event_id"]?.string)
            assertTrue(socket.bytesSent.get() > 0)
            assertTrue(socket.bytesReceived.get() > 0)
            assertEquals(1L, socket.messagesSent.get())
            assertEquals(1L, socket.messagesReceived.get())
            val req = server.takeRequest()
            assertEquals("Bearer key-abc-123456", req.getHeader("Authorization"))
            assertFalse("API key must never enter logs", entries.joinToString("\n") { it.toLine() }.contains("key-abc-123456"))
            assertTrue(entries.any { it.event == "ws.open" && it.trace == "tr123456" })
            assertTrue(entries.any { it.event == "ws.connect" && it.trace == "tr123456" })
            socket.close()
        } finally {
            runCatching { server.shutdown() }
            Diag.testShutdown()
        }
    }

    @Test fun handshake401ReportsFailureWithResponse() = runBlocking {
        val server = MockWebServer()
        server.start()
        Diag.testInit({})
        try {
            server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
            val failure = CompletableDeferred<Pair<Throwable, Int?>>()
            val socket = ControlSocket(
                url = server.url("/api-ws/v1/live").toString(), apiKey = "bad-key-123", trace = "tr401", conn = "c2",
                onOpen = { failure.complete(IllegalStateException("should not open") to null) },
                onMessage = {},
                onClosed = { _, _ -> },
                onFailure = { t, r -> failure.complete(t to r?.code) },
            )
            socket.connect()
            val (_, code) = withTimeout(5000) { failure.await() }
            assertEquals(401, code)
            socket.cancel()
        } finally {
            runCatching { server.shutdown() }
            Diag.testShutdown()
        }
    }

    @Test fun malformedJsonMessageIsIgnoredAndLogged() = runBlocking {
        val server = MockWebServer()
        server.start()
        val entries = ArrayList<LogEntry>()
        Diag.testInit({ entries.add(it) })
        try {
            val opened = CompletableDeferred<Unit>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("not json at all")
                }
            }))
            val socket = ControlSocket(
                url = server.url("/live").toString(), apiKey = "k123456", trace = "trbad", conn = "c3",
                onOpen = { opened.complete(Unit) }, onMessage = {}, onClosed = { _, _ -> }, onFailure = { _, _ -> },
            )
            socket.connect()
            withTimeout(5000) { opened.await() }
            // Give onMessage a moment to arrive.
            Thread.sleep(200)
            assertTrue(entries.any { it.event == "ws.bad_json" })
            socket.cancel()
        } finally {
            runCatching { server.shutdown() }
            Diag.testShutdown()
        }
    }
}
