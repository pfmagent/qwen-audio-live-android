package com.example.qwenaudiolive.core.session

import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.JsonValue

object ErrorMapper {
    fun fromServer(event: JsonValue, trace: String?): LiveError {
        val e = event["error"] ?: return LiveError("服务端错误", "服务端返回了未包含详情的错误。", trace = trace, recoverable = false, raw = event)
        val type = e["type"]?.string.orEmpty()
        val code = e["code"]?.string.orEmpty()
        val param = e["param"]?.string
        val msg = e["message"]?.string.orEmpty().ifBlank { "服务端未提供错误说明" }
        val reqId = e["event_id"]?.string
        // Configuration rejection cannot be fixed within the same session: treat as fatal so the
        // real error is shown immediately instead of waiting for the 20 s session.updated timeout.
        val recoverable = type == "invalid_request_error" && !code.contains("invalid_session_configuration")
        val (title, friendly) = when {
            code.contains("invalid_session_configuration") && param == "session.voice" ->
                "音色不可用" to "当前音色不被该会话接受${param?.let { "（$it）" }.orEmpty()}。请换用系统音色、检查克隆音色状态，或确认当前为 beta 模型。"
            (code.contains("invalid_value") || code.contains("unsupported_value")) && param == "session.voice" ->
                "当前会话不可切换音色" to "服务端不允许在会话中更换音色（param=session.voice）。已保持原音色；请结束会话后以新音色重新连接。"
            code.contains("invalid_session_configuration") ->
                "会话配置被拒绝" to "服务端拒绝了会话参数${param?.let { "（$it）" }.orEmpty()}：$msg。请检查提示词、工具、委派或历史配置。"
            code.contains("invalid_event_state") ->
                "当前状态不允许该操作" to "会话尚未就绪或已进入不允许该事件的状态：$msg。请等待 session.updated 后再试。"
            code.contains("audio_requires_aoq_media") ->
                "音频通道使用错误" to "AOQ 会话必须通过 AOQ 媒体连接发送上行音频，不能使用 WebSocket append。请重新连接或切换传输。"
            code.equals("CONFLICT", ignoreCase = true) ->
                "任务回传冲突" to "服务端拒绝了本次任务回传：$msg。请检查 delegation_id 是否为当前操作的 ID、任务是否已失效。"
            code.contains("rate", ignoreCase = true) || code.contains("limit", ignoreCase = true) ->
                "请求过于频繁" to "已触发限流或并发上限：$msg。请稍后重试（4-live 默认 60 RPM / 20 并发 WebSocket）。"
            type == "server_error" ->
                "服务端内部错误" to "服务端处理失败：$msg。可尝试重新连接。"
            else ->
                "服务端报错" to "$msg（code=$code${param?.let { ", param=$it" }.orEmpty()}）"
        }
        return LiveError(
            title = title,
            message = friendly,
            code = code.takeIf { it.isNotBlank() },
            param = param,
            eventId = reqId,
            trace = trace,
            recoverable = recoverable,
            raw = event,
        )
    }

    fun fromHttpHandshake(code: Int, message: String?, trace: String?): LiveError {
        val title: String
        val friendly: String
        val recoverable = false
        when (code) {
            401, 403 -> {
                title = "鉴权失败"
                friendly = "API Key 无效，或 Key 与当前地域不匹配（HTTP $code）。北京与新加坡的 Key 不可混用。"
            }
            404 -> {
                title = "服务地址不存在"
                friendly = "WebSocket 地址返回 404。请确认使用 /api-ws/v1/live 且自定义地址正确（HTTP $code）。"
            }
            429 -> {
                title = "并发或频率超限"
                friendly = "服务端限流（HTTP 429）。请稍后重试，并确认没有残留连接。"
            }
            in 500..599 -> {
                title = "服务端不可用"
                friendly = "服务暂时不可用（HTTP $code）。请稍后重试。"
            }
            else -> {
                title = "连接被拒绝"
                friendly = "WebSocket 握手失败（HTTP $code${message?.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty()}）。"
            }
        }
        return LiveError(title, friendly, code = "http_$code", trace = trace, recoverable = recoverable)
    }

    fun fromException(t: Throwable, trace: String?, title: String = "连接失败"): LiveError {
        val raw = t.message.orEmpty()
        val (t2, msg) = when {
            raw.contains("Failed to connect", true) || raw.contains("connect", true) && raw.contains("timeout", true) ->
                title to "无法连接到服务：请检查网络、代理或服务地址。原始信息：$raw"
            raw.contains("timeout", true) -> title to "连接超时：${raw.ifBlank { "服务端未在预期时间内响应" }}"
            raw.contains("SSL", true) || raw.contains("certificate", true) -> "TLS 握手失败" to "安全连接失败：${raw.take(200)}"
            else -> title to (raw.ifBlank { t.javaClass.simpleName })
        }
        return LiveError(t2, msg, code = t.javaClass.simpleName, trace = trace, recoverable = false, raw = Diag.throwableError(t))
    }

    fun fromCloseReason(reason: String?): String? = when (reason) {
        "close_requested" -> null
        "expired" -> "会话已达到服务端时长/空闲上限，自动结束。"
        "content" -> "会话因内容安全策略被服务端关闭，请调整对话或提示词后重连。"
        "remote_hangup" -> "服务端主动挂断。"
        "error" -> "服务端因错误关闭会话。"
        "connection_lost" -> "连接中断，服务端未收到正常关闭。"
        else -> reason?.let { "会话关闭：$it" }
    }

    fun fromTimeout(what: String, trace: String?): LiveError = LiveError(
        title = "${what}超时",
        message = "等待${what}超时，请检查网络后重试。",
        code = "timeout",
        trace = trace,
    )
}
