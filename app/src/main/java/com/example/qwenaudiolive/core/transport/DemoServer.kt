// Local fake Qwen-Audio-Live server for the "离线演示" transport. It emits the
// same protocol events as the real service (without real audio) so every UI
// state, delegation path and usage meter can be explored without an API key.
// Demo sessions are never written to the usage ledger.
package com.example.qwenaudiolive.core.transport

import com.example.qwenaudiolive.core.protocol.AppConfig
import com.example.qwenaudiolive.core.protocol.DelegationMode
import com.example.qwenaudiolive.core.protocol.EventIds
import com.example.qwenaudiolive.core.protocol.Outbound
import com.example.qwenaudiolive.core.protocol.SessionUpdateBuilder
import com.example.qwenaudiolive.core.session.AudioStats
import com.example.qwenaudiolive.core.tools.DemoTools
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.JsonValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToLong

class DemoServer(
    private val scope: CoroutineScope,
    private val config: AppConfig,
    private val trace: String,
    private val conn: String,
    private val emit: (JsonValue) -> Unit,
    private val onStats: (AudioStats) -> Unit,
    private val onPlaying: (Boolean) -> Unit,
    private val onNote: (String) -> Unit,
) {
    private val name = "sess_demo_${conn.take(6)}"
    @Volatile private var closed = false
    @Volatile private var sessionReady = false
    @Volatile private var muted = false
    @Volatile private var paused = false
    private var currentVoice = config.voice
    private var tickJob: Job? = null
    private val jobs = ArrayList<Job>()

    private var startedNs = System.nanoTime()
    private var activeNs = 0L
    private var pausedNs = 0L
    private var pausedAtNs = 0L
    private var taskSeq = 0
    private var transcriptSeq = 0
    private var lastOutputEndMs = 0L

    private var clientRootOp: String? = null
    private var clientActiveOp: String? = null
    private var awaitingClientInput = false
    private var pendingFrontCall: PendingCall? = null
    private var pendingBackendCall: PendingCall? = null
    private var pendingBackendDelegation: String? = null
    private var proactiveText: String? = null
    private val demoStartWall = System.currentTimeMillis()

    private data class PendingCall(val callId: String, val name: String, val args: String, val source: String)
    private data class DemoAnswer(val text: String, val usage: JsonValue? = null)

    companion object {
        /** Larger than TranscriptStore's 1.2 s merge gap. */
        private const val SEGMENT_GAP_MS = 1300L
    }

    fun startAudio() {
        onNote("离线演示：仅模拟字幕与状态，不产生真实语音")
        onStats(AudioStats(note = "离线演示：模拟音频状态，无真实语音"))
    }

    fun stopAudio() {
        onPlaying(false)
    }

    fun setMuted(m: Boolean) {
        muted = m
    }

    fun close() {
        closed = true
        tickJob?.cancel()
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    private fun later(ms: Long, block: () -> Unit) {
        if (closed) return
        val j = scope.launch {
            delay(ms)
            if (!closed) block()
        }
        jobs.add(j)
    }

    private fun send(vararg pairs: Pair<String, Any?>): JsonValue {
        val base = JsonValue.of(*pairs)
        val type = base["type"]?.string ?: "?"
        val event = JsonValue.of("type" to type, "event_id" to EventIds.new("demo")).merging(base)
        if (!closed || type == "session.closed") emit(event)
        return event
    }

    private fun usageJson(): JsonValue {
        val now = System.nanoTime()
        val active = activeNs + if (!paused) now - startedNs else 0L
        val pausedTotal = pausedNs + if (paused) now - pausedAtNs else 0L
        val a = active / 1_000_000_000.0
        val p = pausedTotal / 1_000_000_000.0
        return JsonValue.of("seconds" to (a + p), "active_seconds" to a, "paused_seconds" to p)
    }

    private fun startTick() {
        tickJob?.cancel()
        tickJob = scope.launch {
            while (!closed && sessionReady) {
                delay(1000)
                if (closed || !sessionReady) break
                send("type" to "session.usage.updated", "usage" to usageJson(), "context_window" to JsonValue.of("usage_ratio" to 0.08))
            }
        }
    }

    private fun pauseForStandby() {
        if (paused || closed) return
        val now = System.nanoTime()
        activeNs += now - startedNs
        pausedAtNs = now
        paused = true
        send("type" to "session.paused")
        Diag.info("demo", "demo.paused", "离线演示进入待机", trace = trace, conn = conn)
    }

    private fun resumeFromStandby() {
        if (!paused || closed) return
        val now = System.nanoTime()
        pausedNs += now - pausedAtNs
        startedNs = now
        paused = false
        send("type" to "session.resumed")
        Diag.info("demo", "demo.resumed", "离线演示从待机恢复", trace = trace, conn = conn)
    }

    private fun instructionText(raw: String): String {
        return raw.replace("请询问用户", "请问").replace("要查询哪件商品", "想查询哪件商品").trim().ifEmpty { "请问您需要查询什么？" }
    }

    private fun speak(text: String, then: (() -> Unit)? = null) {
        if (closed) return
        transcriptSeq++
        // Demo captions share the real start_ms timeline: advance with wall time and leave more
        // than the 1.2 s segmentation gap so separate turns never merge into one bubble.
        val start = maxOf(lastOutputEndMs + SEGMENT_GAP_MS, elapsedMs())
        val end = start + (text.length * 45L).coerceAtMost(2500L)
        lastOutputEndMs = end
        send("type" to "session.output_transcript.delta", "delta" to text, "start_ms" to start, "end_ms" to end)
        onPlaying(true)
        onStats(AudioStats(framesPlayed = transcriptSeq, bytesPlayed = text.length * 48L, queueMs = 400, outputLevel = 0.5f, note = "离线演示：模拟播放"))
        later(450) {
            onPlaying(false)
            onStats(AudioStats(framesPlayed = transcriptSeq, bytesPlayed = text.length * 48L, queueMs = 0, outputLevel = 0f, note = "离线演示：模拟播放结束"))
            then?.invoke()
        }
    }

    fun onClientEvent(event: JsonValue) {
        if (closed) return
        when (event["type"]?.string) {
            "session.update" -> onUpdate(event)
            "session.item.create" -> onItemCreate(event)
            "response.item.create" -> onResponseItemCreate(event)
            "response.create" -> onResponseCreate(event)
            "session.input_audio.mute" -> onMute(event, true)
            "session.input_audio.unmute" -> onMute(event, false)
            "session.thinking.append", "session.instruction.append", "session.commentary.append" -> onAppend(event)
            "session.close" -> onClose(event)
        }
    }

    private fun onUpdate(event: JsonValue) {
        val session = event["session"] ?: return
        val voice = session["voice"]?.string
        if (voice != null && session.obj?.size == 1 && sessionReady) {
            currentVoice = voice
            later(150) { send("type" to "session.updated", "session" to JsonValue.of("id" to name, "voice" to currentVoice)) }
            return
        }
        if (sessionReady) return
        currentVoice = voice ?: currentVoice
        send("type" to "session.created", "session" to JsonValue.of("id" to name, "object" to "realtime.session", "model" to "beta", "voice" to currentVoice, "modalities" to listOf("text", "audio")))
        val out = LinkedHashMap<String, JsonValue>()
        out["id"] = JsonValue.Str(name)
        out["object"] = JsonValue.Str("realtime.session")
        out["model"] = JsonValue.Str(session["model"]?.string ?: "beta")
        out["modalities"] = session["modalities"] ?: JsonValue.Arr(listOf(JsonValue.Str("audio"), JsonValue.Str("text")))
        out["voice"] = JsonValue.Str(currentVoice)
        out["delegation"] = session["delegation"] ?: JsonValue.of("type" to config.delegation.key)
        if (session["idle_timeout_s"] != null) out["idle_timeout_s"] = session["idle_timeout_s"]!!
        if (session["wake_policy"] != null) out["wake_policy"] = session["wake_policy"]!!
        later(250) {
            sessionReady = true
            startedNs = System.nanoTime()
            send("type" to "session.updated", "session" to JsonValue.Obj(out))
            startTick()
            Diag.info("demo", "demo.ready", "离线演示服务已就绪", trace = trace, conn = conn)
        }
    }

    private fun onMute(event: JsonValue, m: Boolean) {
        val id = event["event_id"]?.string
        muted = m
        later(120) {
            send("type" to if (m) "session.input_audio.muted" else "session.input_audio.unmuted", "client_event_id" to id)
        }
    }

    private fun onItemCreate(event: JsonValue) {
        val item = event["item"] ?: return
        when (item["type"]?.string) {
            "function_call_output" -> onFunctionOutput(item["call_id"]?.string, item["output"]?.string)
            "message" -> {
                val text = item["content"]?.array?.mapNotNull { it["text"]?.string }?.joinToString(" ").orEmpty().trim()
                if (text.isNotEmpty()) onUserText(text)
            }
        }
    }

    private fun onUserText(text: String) {
        if (paused) { resumeFromStandby(); later(250) { handleUserText(text) } } else handleUserText(text)
    }

    private fun handleUserText(raw: String) {
        val text = raw.trim()
        val lower = text.lowercase()
        // Client-mode follow-ups go through the delegation operation graph.
        if (config.delegation == DelegationMode.CLIENT && clientRootOp != null) {
            val active = clientActiveOp ?: clientRootOp!!
            if (lower.contains("取消")) {
                val op = "cancel_${++taskSeq}"
                send("type" to "session.delegation.cancel", "offset_ms" to elapsedMs(), "delegation_id" to op, "target_delegation_id" to active)
                return
            }
            if (lower.contains("进度") || lower.contains("怎么样") || lower.contains("完成了吗")) {
                val op = "get_${++taskSeq}"
                send("type" to "session.delegation.get", "offset_ms" to elapsedMs(), "delegation_id" to op, "target_delegation_ids" to listOf(active))
                return
            }
            val isExplicitFollowUp = awaitingClientInput ||
                listOf("只查", "只看", "改成", "改为", "换成", "补充", "限定").any { lower.contains(it) }
            val isColorOnly = (lower.contains("黑色") || lower.contains("蓝色") || lower.contains("白色") || lower.contains("灰色") || lower.contains("黄色")) &&
                listOf("帮我查", "查一下", "查询一下", "查查", "查一查").none { text.contains(it) }
            if (isExplicitFollowUp || isColorOnly) {
                val op = "update_${++taskSeq}"
                awaitingClientInput = false
                clientActiveOp = op
                send("type" to "session.delegation.update", "offset_ms" to elapsedMs(), "delegation_id" to op, "target_delegation_id" to active, "summary" to text, "supplements" to listOf(JsonValue.of("summary" to text)))
                return
            }
        }
        if (lower.contains("待机") || lower.contains("休眠")) {
            speak("好的，我将在几秒后进入待机测试；再次说话或发送文字即可唤醒。") {
                later(800) { pauseForStandby() }
            }
            return
        }
        val hasStock = listOf("库存", "雨伞", "折叠伞", "水杯", "背包", "雨衣", "还有多少", "有没有货").any { text.contains(it) }
        val hasCalc = listOf("计算", "算一下", "多少钱", "总价", "折扣", "乘以", "＋", "+", "*", "×").any { text.contains(it) } || Regex("\\d+\\s*[+\\-*/×÷]\\s*\\d+").containsMatchIn(text)
        val hasTime = text.contains("几点") || text.contains("时间") || text.contains("日期")
        val hasDevice = text.contains("手机型号") || text.contains("什么手机") || text.contains("设备信息") || text.contains("机型")

        if (config.delegation == DelegationMode.CLIENT && hasStock) {
            val root = "task_${++taskSeq}"
            clientRootOp = root
            clientActiveOp = root
            awaitingClientInput = false
            later(350) {
                send(
                    "type" to "session.delegation.created", "offset_ms" to elapsedMs(), "delegation_id" to root,
                    "summary" to text,
                    "context" to JsonValue.of("summary" to "", "messages" to listOf(JsonValue.of("seq" to 1, "item_id" to "item_${taskSeq}", "role" to "user", "source" to "text", "content" to text)), "incomplete" to false, "truncated" to false),
                    "supplements" to listOf(JsonValue.of("summary" to text, "context" to JsonValue.of("summary" to "", "messages" to emptyList<Any>()))),
                )
            }
            return
        }
        if (config.delegation == DelegationMode.RESPONSES && (hasStock || hasCalc)) {
            startBackendDelegation(text, hasStock, hasCalc)
            return
        }
        // none mode + front functions, or fallback for Responses when no tool applies.
        val frontTool = when {
            hasTime && config.frontTools.contains(DemoTools.GET_CURRENT_TIME) -> DemoCall(DemoTools.GET_CURRENT_TIME, "{}")
            hasDevice && config.frontTools.contains(DemoTools.GET_DEVICE_INFO) -> DemoCall(DemoTools.GET_DEVICE_INFO, "{}")
            hasStock && config.frontTools.contains(DemoTools.LOOKUP_STOCK) -> DemoCall(DemoTools.LOOKUP_STOCK, stockArgs(text))
            hasCalc && config.frontTools.contains(DemoTools.CALCULATE) -> DemoCall(DemoTools.CALCULATE, calcArgs(text))
            else -> null
        }
        if (frontTool != null) {
            val callId = "call_front_${++taskSeq}"
            pendingFrontCall = PendingCall(callId, frontTool.name, frontTool.args, "front")
            later(300) {
                send(
                    "type" to "session.event",
                    "event" to JsonValue.of(
                        "type" to "response.output_item.done",
                        "item" to JsonValue.of("type" to "function_call", "name" to frontTool.name, "call_id" to callId, "arguments" to frontTool.args, "id" to "item_$callId", "status" to "completed"),
                        "output_index" to 0, "response_id" to "resp_front_$taskSeq",
                    ),
                )
            }
            return
        }
        speak(cannedReply(text))
    }

    private data class DemoCall(val name: String, val args: String)

    private fun startBackendDelegation(text: String, hasStock: Boolean, hasCalc: Boolean) {
        val taskId = "auto_${++taskSeq}"
        send(
            "type" to "session.delegation.created", "offset_ms" to elapsedMs(), "delegation_id" to taskId,
            "summary" to text,
            "context" to JsonValue.of("summary" to "", "messages" to listOf(JsonValue.of("seq" to 1, "item_id" to "item_$taskSeq", "role" to "user", "content" to text)), "incomplete" to false, "truncated" to false),
        )
        val name: String?
        val args: String
        if (hasStock && config.backendTools.contains(DemoTools.LOOKUP_STOCK)) {
            name = DemoTools.LOOKUP_STOCK
            args = stockArgs(text)
        } else if (hasCalc && config.backendTools.contains(DemoTools.CALCULATE)) {
            name = DemoTools.CALCULATE
            args = calcArgs(text)
        } else {
            name = null
            args = ""
        }
        later(400) {
            if (name == null) {
                later(500) {
                    send("type" to "response.event", "delegation_id" to taskId, "event" to JsonValue.of("type" to "response.output_text.delta", "delta" to "离线演示：后台模型已直接回答「$text」。"))
                    send("type" to "response.event", "delegation_id" to taskId, "event" to JsonValue.of("type" to "response.completed", "response" to JsonValue.of("id" to "resp_$taskId", "usage" to JsonValue.of("input_tokens" to 28, "output_tokens" to 16, "total_tokens" to 44))))
                    send("type" to "response.event", "delegation_id" to taskId, "event" to JsonValue.of("type" to "task.updated", "task_status" to "completed"))
                    speak("后台模型已完成：这是离线演示回答。")
                }
                return@later
            }
            val callId = "call_backend_${++taskSeq}"
            pendingBackendCall = PendingCall(callId, name, args, "backend")
            pendingBackendDelegation = taskId
            send("type" to "response.event", "delegation_id" to taskId, "event" to JsonValue.of("type" to "response.output_item.done", "item" to JsonValue.of("type" to "function_call", "name" to name, "call_id" to callId, "arguments" to args, "status" to "completed"), "response_id" to "resp_$taskId"))
        }
    }

    private fun onFunctionOutput(callId: String?, rawOutput: String?) {
        val output = rawOutput?.let { JsonValue.parse(it) }
        val front = pendingFrontCall
        if (front != null && front.callId == callId) {
            pendingFrontCall = null
            later(250) { speak("工具结果：${describeOutput(front.name, output)}") }
            return
        }
        val back = pendingBackendCall
        if (back != null && back.callId == callId) {
            pendingBackendCall = null
            val taskId = pendingBackendDelegation ?: "auto_task"
            val reply = "后台计算结果：${describeOutput(back.name, output)}"
            later(350) {
                send("type" to "response.event", "delegation_id" to taskId, "event" to JsonValue.of("type" to "response.output_text.delta", "delta" to reply))
                send("type" to "response.event", "delegation_id" to taskId, "event" to JsonValue.of("type" to "response.completed", "response" to JsonValue.of("id" to "resp_${taskId}_2", "usage" to JsonValue.of("input_tokens" to 52, "output_tokens" to 24, "total_tokens" to 76))))
                send("type" to "response.event", "delegation_id" to taskId, "event" to JsonValue.of("type" to "task.updated", "task_status" to "completed"))
                speak(reply)
            }
        }
    }

    private fun describeOutput(name: String, output: JsonValue?): String {
        if (output == null) return "工具没有返回内容"
        output["error"]?.string?.let { return it }
        return when (name) {
            DemoTools.LOOKUP_STOCK -> {
                val item = output["item"]?.string ?: "商品"
                val color = output["color"]?.string ?: "全部"
                val stock = output["stock"]?.int ?: 0
                if (stock <= 0) "「$item」$color 库存为 0" else "「$item」$color 还有 $stock 件（演示数据）"
            }
            DemoTools.CALCULATE -> {
                val expr = output["expression"]?.string ?: ""
                val fmt = output["formatted"]?.string ?: output["result"]?.double?.toString() ?: "?"
                "$expr = $fmt"
            }
            DemoTools.GET_CURRENT_TIME -> output["local"]?.string?.let { "现在是 $it（${output["timezone"]?.string ?: ""}）" } ?: "已获取时间"
            DemoTools.GET_DEVICE_INFO -> "${output["manufacturer"]?.string ?: ""} ${output["model"]?.string ?: ""}（Android ${output["android"]?.string ?: "?"}）"
            else -> output.text.take(120)
        }
    }

    private fun onAppend(event: JsonValue) {
        val type = event["type"]?.string ?: return
        val id = event["event_id"]?.string
        val text = event["content"]?.string.orEmpty()
        val end = lastOutputEndMs + 20
        val receiptType = when (type) {
            "session.thinking.append" -> "session.thinking.appended"
            "session.instruction.append" -> "session.instructions.appended"
            else -> "session.commentary.appended"
        }
        send("type" to receiptType, "client_event_id" to id, "start_ms" to end, "end_ms" to end)
        when (type) {
            "session.thinking.append" -> Unit
            "session.instruction.append" -> {
                awaitingClientInput = true
                later(200) { speak(instructionText(text)) }
            }
            "session.commentary.append" -> {
                if (event["delegation_id"]?.string != null) {
                    val err = event["error"]
                    if (err == null && !text.startsWith("任务进度")) awaitingClientInput = false
                    if (text.isNotBlank()) {
                        val prefix = when {
                            text.startsWith("任务进度") -> ""
                            err != null -> "任务状态："
                            else -> ""
                        }
                        later(250) { speak(prefix + text) }
                    }
                } else if (text.isNotBlank()) {
                    later(200) { speak("补充信息已收到：$text") }
                }
            }
        }
    }

    private fun onResponseItemCreate(event: JsonValue) {
        val item = event["item"] ?: return
        if (item["type"]?.string == "function_call_output") {
            onFunctionOutput(item["call_id"]?.string, item["output"]?.string)
        } else if (item["type"]?.string == "message") {
            proactiveText = item["content"]?.array?.mapNotNull { it["text"]?.string }?.joinToString(" ").orEmpty()
        }
    }

    private fun onResponseCreate(event: JsonValue) {
        val text = proactiveText ?: "未提供输入"
        proactiveText = null
        later(450) {
            val responseId = "proactive_${++taskSeq}"
            send("type" to "response.event", "event" to JsonValue.of("type" to "response.output_text.delta", "response_id" to responseId, "response" to JsonValue.of("id" to responseId), "delta" to "离线演示：已处理独立后台任务「$text」。"))
            send("type" to "response.event", "event" to JsonValue.of("type" to "response.completed", "response" to JsonValue.of("id" to responseId, "usage" to JsonValue.of("input_tokens" to 20, "output_tokens" to 14, "total_tokens" to 34))))
        }
    }

    private fun onClose(event: JsonValue) {
        if (closed) return
        closed = true
        tickJob?.cancel()
        jobs.forEach { it.cancel() }
        val u = usageJson()
        val payload = JsonValue.of(
            "type" to "session.closed", "event_id" to EventIds.new("demo"),
            "reason" to "close_requested",
            "session" to JsonValue.of("id" to name, "object" to "realtime.session", "status" to "active", "model" to "beta"),
            "usage" to u,
        )
        emit(payload)
        Diag.info("demo", "demo.closed", "离线演示会话已关闭", trace = trace, conn = conn, data = JsonValue.of("usage" to u))
    }

    private fun elapsedMs(): Long = (System.currentTimeMillis() - demoStartWall).coerceAtLeast(0)

    private fun cannedReply(text: String): String = when {
        text.contains("你好") || text.contains("嗨") -> "你好！这里是 Qwen Audio Live 离线演示。你可以试试“帮我查一下黑色折叠伞的库存”“算一下 128 乘以 37 再打九折”，或开启待机测试。"
        text.contains("你是谁") || text.contains("介绍") -> "我是 Qwen Audio Live 示例应用的离线演示脚本，用来展示会话、字幕、委派、工具和用量界面；真实语音需要填写 API Key 后连接服务。"
        else -> "离线演示已收到：“$text”。当前为模拟事件，不会访问云端；可在设置中填写 API Key 体验真实 Qwen-Audio-4-Live。"
    }

    private fun stockArgs(text: String): String {
        val item = listOf("折叠伞", "雨伞", "水杯", "背包", "雨衣").firstOrNull { text.contains(it) }
        val color = listOf("黑色", "白色", "蓝色", "灰色", "黄色").firstOrNull { text.contains(it) }
        val args = LinkedHashMap<String, Any?>()
        if (item != null) args["item"] = item
        if (color != null) args["color"] = color
        return JsonValue.of(*args.entries.map { it.key to it.value }.toTypedArray()).text
    }

    private fun calcArgs(text: String): String {
        val m = Regex("(\\d+(?:\\.\\d+)?\\s*(?:[+\\-*/×÷]\\s*\\d+(?:\\.\\d+)?)+)").find(text.replace("乘以", "*").replace("除以", "/"))
        var expr = m?.groupValues?.get(1)?.replace("×", "*")?.replace("÷", "/") ?: "128 * 37 * 0.9"
        if (text.contains("九折") || text.contains("9折") || text.contains("0.9")) {
            if (!expr.contains("* 0.9") && !expr.contains("*0.9")) expr = "($expr) * 0.9"
        }
        return JsonValue.of("expression" to expr).text
    }
}
