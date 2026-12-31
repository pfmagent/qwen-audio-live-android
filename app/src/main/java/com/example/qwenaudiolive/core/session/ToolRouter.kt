// Executes front-stage functions (session.event -> session.item.create) and
// backend Responses functions (response.event -> response.item.create). It
// never executes request_user_input or undeclared tools, dedupes by call_id,
// and by default never sends response.create after auto-delegated function
// outputs (the reference contract; the Android tutorial's batch variant is
// intentionally not used for auto delegation).
package com.example.qwenaudiolive.core.session

import com.example.qwenaudiolive.core.protocol.Outbound
import com.example.qwenaudiolive.core.tools.DemoTools
import com.example.qwenaudiolive.core.tools.ToolContext
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.JsonValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

enum class ToolCallStatus(val label: String) {
    RUNNING("执行中"),
    SENT("已回传"),
    IGNORED("平台处理"),
    ERROR("失败"),
}

data class ToolCallView(
    val id: String,
    val name: String,
    val arguments: String,
    val source: String, // front / backend
    val status: ToolCallStatus,
    val output: String? = null,
    val startedAt: Long,
    val durationMs: Long? = null,
    val note: String? = null,
)

class ToolRouter(
    parentScope: CoroutineScope,
    private val send: (JsonValue) -> Unit,
    private val onCall: (ToolCallView) -> Unit,
    private val toolContext: () -> ToolContext,
    private val recordText: () -> Boolean = { Diag.recordText },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val trace: String? = null,
    private val allowedBackendTools: () -> Set<String> = { emptySet() },
    /** Declared front tools; null keeps the router permissive (used by unit tests). */
    private val allowedFrontTools: () -> Set<String>? = { null },
    private val workDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val started = ConcurrentHashMap<String, Boolean>()
    private val calls = ConcurrentHashMap<String, ToolCallView>()
    private val batches = ConcurrentHashMap<String, Batch>()
    private val failedResponses = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var closed = false

    private class Batch(
        val responseId: String,
        val needsContinuation: Boolean,
    ) {
        val calls = LinkedHashMap<String, CallItem>()
        var completed = false
        var failed = false
        var pendingOutputs = 0
        var continuationSent = false
        /** Calls for which this app actually answered with function_call_output. */
        var executableCalls = 0
    }

    private data class CallItem(val name: String, val args: JsonValue?)

    fun close() {
        closed = true
        scope.cancel()
    }

    fun snapshot(): List<ToolCallView> = calls.values.sortedBy { it.startedAt }

    private fun publish(view: ToolCallView) {
        calls[view.id] = view
        onCall(view)
    }

    private fun summarizeArgs(raw: String): String =
        if (recordText()) RedactorText.clip(raw, 300) else "<参数 ${raw.length} 字符>"

    object RedactorText {
        fun clip(s: String, max: Int): String = com.example.qwenaudiolive.support.Redactor.redactText(s, max)
    }

    /** Front-stage function call in session.event. */
    fun onSessionEvent(outer: JsonValue) {
        if (closed) return
        val inner = outer["event"] ?: return
        val item = inner["item"] ?: return
        if (inner["type"]?.string != "response.output_item.done") return
        if (item["type"]?.string != "function_call") return
        val callId = item["call_id"]?.string?.takeIf { it.isNotBlank() } ?: return
        if (started.putIfAbsent("front:$callId", true) != null) return
        val name = item["name"]?.string.orEmpty()
        val rawArgs = item["arguments"]?.string.orEmpty()
        val parsed = parseArgs(rawArgs)
        val startedAt = clock()
        publish(ToolCallView(callId, name, summarizeArgs(rawArgs), "front", ToolCallStatus.RUNNING, startedAt = startedAt))
        Diag.info("tool", "tool.front.received", "前台函数调用：$name", trace = trace, durMs = null, ids = mapOf("call_id" to callId), data = JsonValue.of("name" to name, "arguments_chars" to rawArgs.length))
        scope.launch(workDispatcher) {
            val startedNs = System.nanoTime()
            val declared = allowedFrontTools().let { it == null || name in it }
            val output = if (!declared || DemoTools.spec(name)?.front != true) {
                JsonValue.of("error" to "未声明或不可用的前台函数：$name", "code" to "unknown_tool")
            } else {
                DemoTools.execute(name, parsed, toolContext())
            }
            val dur = (System.nanoTime() - startedNs) / 1_000_000
            if (closed) return@launch
            val event = Outbound.itemCreateFunctionOutput(callId, output)
            val ok = runCatching { send(event) }.isSuccess
            publish(
                ToolCallView(
                    callId, name, summarizeArgs(rawArgs), "front",
                    if (ok) ToolCallStatus.SENT else ToolCallStatus.ERROR,
                    output = if (recordText()) RedactorText.clip(output.text, 500) else "<输出 ${output.text.length} 字符>",
                    startedAt = startedAt, durationMs = dur,
                    note = if (ok) "已通过 session.item.create 回传，无需 response.create" else "回传发送失败",
                )
            )
            Diag.info("tool", "tool.front.result", "前台函数 $name 已回传结果", trace = trace, durMs = dur, ids = mapOf("call_id" to callId), data = JsonValue.of("name" to name, "ok" to ok, "output" to RedactorText.clip(output.text, 300)))
        }
    }

    /**
     * Backend function calls in response.event. [proactiveActive] tells the
     * router whether a task started by our own response.create is in flight;
     * only in that case is a single continuation response.create sent once a
     * completed round's function outputs are all submitted.
     */
    fun onResponseEvent(outer: JsonValue, proactiveActive: Boolean = false) {
        if (closed) return
        val inner = outer["event"] ?: return
        val type = inner["type"]?.string.orEmpty()
        val responseId = responseId(outer, inner)
        if (responseId in failedResponses) return
        val auto = !outer["delegation_id"]?.string.isNullOrBlank()
        val needsContinuation = !auto && proactiveActive
        val batch = batches.computeIfAbsent(responseId) {
            if (batches.size >= 200) batches.keys.firstOrNull()?.let { old -> batches.remove(old) }
            Batch(responseId, needsContinuation)
        }
        when (type) {
            "response.output_item.done" -> {
                inner["item"]?.let { collectCall(batch, it, outer) }
            }
            "response.completed" -> {
                inner["response"]?.get("output")?.array?.forEach { collectCall(batch, it, outer) }
                batch.completed = true
                maybeContinue(batch)
            }
            "response.failed", "response.incomplete" -> {
                batch.failed = true
                failedResponses.add(responseId)
                batches.remove(responseId)
            }
        }
    }

    /** Drop batch tracking for a task when the outer task finishes. */
    fun finishTask(delegationId: String?) {
        if (delegationId.isNullOrBlank()) return
        batches.keys.filter { it == delegationId || it.startsWith("$delegationId#") }.forEach { batches.remove(it) }
    }

    fun clear() {
        started.clear()
        calls.clear()
        batches.clear()
        failedResponses.clear()
    }

    private fun responseId(outer: JsonValue, inner: JsonValue): String {
        // Prefer the outer delegation/response.create id: it is stable across every inner event
        // (output_item.done often has no response.id, while completed carries a new one per round).
        outer["delegation_id"]?.string?.takeIf { it.isNotBlank() }?.let { return it }
        val response = inner["response"]
        response?.get("id")?.string?.takeIf { it.isNotBlank() }?.let { return it }
        val rid = inner["response_id"]?.string?.takeIf { it.isNotBlank() }
        if (rid != null) return rid
        outer["client_event_id"]?.string?.takeIf { it.isNotBlank() }?.let { return it }
        return "anon_${outer["event_id"]?.string ?: "doc"}"
    }

    private fun collectCall(batch: Batch, item: JsonValue, outer: JsonValue) {
        if (item["type"]?.string != "function_call") return
        val callId = item["call_id"]?.string?.takeIf { it.isNotBlank() } ?: return
        val name = item["name"]?.string.orEmpty()
        val rawArgs = item["arguments"]?.string.orEmpty()
        val parsed = parseArgs(rawArgs)
        synchronized(batch) {
            if (batch.calls.containsKey(callId)) return
            batch.calls[callId] = CallItem(name, parsed)
        }
        if (name == "request_user_input") {
            // Platform-provided; must not be redeclared, executed, or answered by the app.
            if (started.putIfAbsent("ignored:$callId", true) == null) {
                val startedAt = clock()
                val raw = if (recordText()) RedactorText.clip(rawArgs, 300) else "<参数 ${rawArgs.length} 字符>"
                publish(ToolCallView(callId, name, raw, "backend", ToolCallStatus.IGNORED, startedAt = startedAt, note = "由平台处理用户补充，App 不执行也不回传"))
                Diag.info("tool", "tool.backend.platform", "后台调用 request_user_input，交由平台处理", trace = trace, ids = mapOf("call_id" to callId, "response_id" to batch.responseId))
            }
            return
        }
        if (started.putIfAbsent("backend:$callId", true) != null) return
        val allowed = name in allowedBackendTools() && DemoTools.spec(name)?.backend == true
        val startedAt = clock()
        publish(ToolCallView(callId, name, summarizeArgs(rawArgs), "backend", ToolCallStatus.RUNNING, startedAt = startedAt))
        Diag.info("tool", "tool.backend.received", "后台函数调用：$name", trace = trace, ids = mapOf("call_id" to callId, "response_id" to batch.responseId), data = JsonValue.of("name" to name, "allowed" to allowed))
        synchronized(batch) { batch.pendingOutputs++; batch.executableCalls++ }
        scope.launch(workDispatcher) {
            val startedNs = System.nanoTime()
            val output = if (!allowed) {
                JsonValue.of("error" to "未声明或不可用的后台函数：$name", "code" to "unknown_tool")
            } else {
                DemoTools.execute(name, parsed, toolContext())
            }
            val dur = (System.nanoTime() - startedNs) / 1_000_000
            if (closed) return@launch
            val event = Outbound.responseItemCreateFunctionOutput(callId, output)
            val ok = runCatching { send(event) }.isSuccess
            publish(
                ToolCallView(
                    callId, name, summarizeArgs(rawArgs), "backend",
                    if (ok) ToolCallStatus.SENT else ToolCallStatus.ERROR,
                    output = if (recordText()) RedactorText.clip(output.text, 500) else "<输出 ${output.text.length} 字符>",
                    startedAt = startedAt, durationMs = dur,
                    note = if (ok) "已通过 response.item.create 回传" else "回传发送失败",
                )
            )
            Diag.info("tool", "tool.backend.result", "后台函数 $name 已回传结果", trace = trace, durMs = dur, ids = mapOf("call_id" to callId, "response_id" to batch.responseId), data = JsonValue.of("name" to name, "ok" to ok))
            synchronized(batch) { batch.pendingOutputs = (batch.pendingOutputs - 1).coerceAtLeast(0) }
            maybeContinue(batch)
        }
    }

    private fun maybeContinue(batch: Batch) {
        synchronized(batch) {
            if (closed || batch.failed || !batch.completed || batch.continuationSent) return
            if (!batch.needsContinuation) return
            // Only continue when this app actually submitted at least one function result;
            // a plain text round (or one with only request_user_input) must never trigger a
            // duplicate response.create.
            if (batch.executableCalls <= 0) return
            if (batch.pendingOutputs > 0) return
            batch.continuationSent = true
        }
        Diag.info("tool", "tool.backend.continue", "独立后台任务一轮工具结果已收齐，发送一次 response.create 继续", trace = trace, ids = mapOf("response_id" to batch.responseId))
        runCatching { send(Outbound.responseCreate()) }
    }

    private fun parseArgs(raw: String): JsonValue? =
        if (raw.isBlank()) JsonValue.Obj(emptyMap()) else JsonValue.parse(raw)
}
