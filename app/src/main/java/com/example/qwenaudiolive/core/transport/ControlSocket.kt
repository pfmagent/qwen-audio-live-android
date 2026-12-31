// One authenticated control WebSocket. JSON only; audio frames ride on it for
// the WebSocket transport and are handled by WsAudio.
package com.example.qwenaudiolive.core.transport

import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.JsonValue
import com.example.qwenaudiolive.support.Redactor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class ControlSocket(
    private val url: String,
    private val apiKey: String,
    private val trace: String,
    private val conn: String,
    private val onOpen: () -> Unit,
    private val onMessage: (JsonValue) -> Unit,
    private val onClosed: (code: Int, reason: String) -> Unit,
    private val onFailure: (Throwable, Response?) -> Unit,
) {
    private val lock = Any()
    private var socket: WebSocket? = null
    private val terminated = AtomicBoolean(false)
    val bytesSent = AtomicLong(0)
    val bytesReceived = AtomicLong(0)
    val messagesSent = AtomicLong(0)
    val messagesReceived = AtomicLong(0)
    private val openedAt = AtomicLong(0)

    fun connect() {
        Diag.info("ws", "ws.connect", "正在连接控制 WebSocket：${Redactor.safeUrl(url)}", trace = trace, conn = conn)
        try {
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $apiKey")
                .header("User-Agent", "QwenAudioLive-Android/1.0")
                .build()
            val ws = shared.newWebSocket(req, listener)
            synchronized(lock) { socket = ws }
        } catch (t: Throwable) {
            // OkHttp validates URLs and header values synchronously; surface it through onFailure
            // instead of crashing the UI thread.
            Diag.error("ws", "ws.connect_failed", "创建 WebSocket 连接失败：${t.message ?: t.javaClass.simpleName}", trace = trace, conn = conn, err = Diag.throwableError(t))
            if (terminated.compareAndSet(false, true)) onFailure(t, null)
        }
    }

    fun send(event: JsonValue): Boolean {
        val text = event.text
        val ws = synchronized(lock) { socket }
        if (ws == null) {
            Diag.warn("ws", "ws.send_no_socket", "WebSocket 尚未建立，无法发送 ${event["type"]?.string}", trace = trace, conn = conn)
            return false
        }
        val ok = ws.send(text)
        if (ok) {
            bytesSent.addAndGet(text.toByteArray(Charsets.UTF_8).size.toLong())
            messagesSent.incrementAndGet()
        } else {
            Diag.warn("ws", "ws.send_failed", "WebSocket 发送失败：${event["type"]?.string}", trace = trace, conn = conn)
        }
        return ok
    }

    fun close(code: Int = 1000, reason: String = "client closing") {
        val ws = synchronized(lock) { socket }
        runCatching { ws?.close(code, reason) }
    }

    /** Hard abort (no close handshake). */
    fun cancel() {
        val ws = synchronized(lock) { socket }
        if (terminated.compareAndSet(false, true)) {
            runCatching { ws?.cancel() }
        } else {
            runCatching { ws?.cancel() }
        }
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(lock) { socket = webSocket }
            openedAt.set(System.currentTimeMillis())
            Diag.info("ws", "ws.open", "控制 WebSocket 已连接（HTTP ${response.code}）", trace = trace, conn = conn)
            onOpen()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            bytesReceived.addAndGet(text.toByteArray(Charsets.UTF_8).size.toLong())
            messagesReceived.incrementAndGet()
            val json = JsonValue.parse(text)
            if (json == null) {
                Diag.warn("ws", "ws.bad_json", "收到无法解析的 WebSocket 文本，长度 ${text.length}", trace = trace, conn = conn)
                return
            }
            onMessage(json)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            bytesReceived.addAndGet(bytes.size.toLong())
            messagesReceived.incrementAndGet()
            val json = runCatching { JsonValue.parse(bytes.toByteArray()) }.getOrNull()
            if (json != null) onMessage(json) else Diag.warn("ws", "ws.bad_binary", "收到无法解析的二进制帧（${bytes.size} 字节）", trace = trace, conn = conn)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Diag.info("ws", "ws.closing", "服务端请求关闭 WebSocket：$code ${reason.take(80)}", trace = trace, conn = conn)
            runCatching { webSocket.close(1000, null) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            Diag.info("ws", "ws.closed", "控制 WebSocket 已关闭：$code ${reason.take(80)}", trace = trace, conn = conn, durMs = if (openedAt.get() > 0) System.currentTimeMillis() - openedAt.get() else null)
            if (terminated.compareAndSet(false, true)) onClosed(code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            Diag.error("ws", "ws.failure", "控制 WebSocket 连接失败：${code?.let { "HTTP $it" } ?: t.message ?: t.javaClass.simpleName}", trace = trace, conn = conn, err = Diag.throwableError(t))
            runCatching { response?.close() }
            if (terminated.compareAndSet(false, true)) onFailure(t, response)
        }
    }

    companion object {
        private val shared: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()
        }
    }
}
