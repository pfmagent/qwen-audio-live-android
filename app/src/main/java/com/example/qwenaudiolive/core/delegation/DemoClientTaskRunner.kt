// Client-mode demo execution engine. It follows the docs' operation graph:
// each created/update/get/cancel event carries its OWN delegation_id; replies
// must use that operation's id, never the target's. The work itself is a
// deterministic local inventory lookup so every delegation path is exercisable
// without a real store backend.
package com.example.qwenaudiolive.core.delegation

import com.example.qwenaudiolive.core.protocol.Outbound
import com.example.qwenaudiolive.core.tools.DemoTools
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.JsonValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

enum class TaskState(val key: String, val label: String) {
    RUNNING("running", "进行中"),
    WAITING_INPUT("waiting_input", "等待补充"),
    COMPLETED("completed", "已完成"),
    CANCELLED("cancelled", "已取消"),
    FAILED("failed", "失败"),
}

data class DelegationOpView(
    val id: String,
    val kind: String, // created / update / get / cancel
    val summary: String,
    val at: Long,
)

data class DelegationTaskView(
    val id: String,
    val objective: String,
    val item: String?,
    val color: String?,
    val state: TaskState,
    val progress: String,
    val result: String?,
    val error: String?,
    val activeOpId: String,
    val ops: List<DelegationOpView>,
    val createdAt: Long,
    val updatedAt: Long,
    val isDemo: Boolean = true,
)

/**
 * @param send called for every outbound event (already logged by the caller).
 * @param onState called whenever a task's visible state changes.
 * @param stepDelayMs per-stage artificial delay; tests use 0/advanceTimeBy.
 */
class DemoClientTaskRunner(
    parentScope: CoroutineScope,
    private val send: (JsonValue) -> Unit,
    private val onState: (List<DelegationTaskView>) -> Unit,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val stepDelayMs: Long = 1200L,
    private val trace: String? = null,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val lock = Any()
    private val tasks = LinkedHashMap<String, DelegationTaskView>()
    private val opToTask = HashMap<String, String>()
    private val seenOps = HashSet<String>()
    private val jobs = HashMap<String, Job>()
    @Volatile private var closed = false

    private data class Query(val item: String? = null, val color: String? = null)

    fun close() {
        closed = true
        synchronized(lock) { jobs.values.forEach { it.cancel() }; jobs.clear() }
        scope.cancel()
    }

    fun snapshot(): List<DelegationTaskView> = synchronized(lock) { tasks.values.toList() }

    /** Handle one server event. Returns true when it was a delegation operation. */
    fun onEvent(event: JsonValue): Boolean {
        if (closed) return false
        val type = event["type"]?.string ?: return false
        if (!type.startsWith("session.delegation.")) return false
        val opId = event["delegation_id"]?.string.orEmpty()
        if (opId.isEmpty()) return true
        synchronized(lock) {
            if (!seenOps.add(opId)) {
                Diag.debug("delegation", "delegation.duplicate", "忽略重复的委派操作 $opId", trace = trace, ids = mapOf("delegation_id" to opId))
                return true
            }
        }
        when (type) {
            "session.delegation.created" -> onCreated(opId, event)
            "session.delegation.update" -> onUpdate(opId, event)
            "session.delegation.get" -> onGet(opId, event)
            "session.delegation.cancel" -> onCancel(opId, event)
        }
        return true
    }

    private fun emit() {
        if (closed) return
        val snap = snapshot()
        onState(snap)
    }

    private fun update(taskId: String, mutate: (DelegationTaskView) -> DelegationTaskView) {
        synchronized(lock) {
            val cur = tasks[taskId] ?: return
            tasks[taskId] = mutate(cur)
        }
        emit()
    }

    private fun sendSafe(event: JsonValue, taskId: String? = null) {
        if (closed) return
        runCatching { send(event) }.onFailure {
            Diag.error("delegation", "delegation.send_failed", "发送委派回传事件失败：${it.message}", trace = trace, ids = taskId?.let { id -> mapOf("delegation_id" to id) } ?: emptyMap(), err = Diag.throwableError(it))
        }
    }

    /** Context first, then the newest user condition last, so "latest mention wins" is well-defined. */
    private fun fullText(event: JsonValue): String {
        val parts = ArrayList<String>()
        event["context"]?.get("summary")?.string?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        event["context"]?.get("messages")?.array?.forEach { m -> m["content"]?.string?.takeIf { it.isNotBlank() }?.let { parts.add(it) } }
        event["arguments"]?.string?.let { raw ->
            JsonValue.parse(raw)?.let { a ->
                a["summary"]?.string?.let { parts.add(it) }
                a["request"]?.string?.let { parts.add(it) }
            }
        }
        event["supplements"]?.array?.forEach { s ->
            s["context"]?.get("messages")?.array?.forEach { m -> m["content"]?.string?.takeIf { it.isNotBlank() }?.let { parts.add(it) } }
            s["summary"]?.string?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        }
        event["summary"]?.string?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        return parts.joinToString("\n")
    }

    /**
     * Only the newest condition text of an update operation (summary / arguments / latest
     * supplement). Old context of the root task must not override what the user just asked.
     */
    private fun latestConditionText(event: JsonValue): String {
        val parts = ArrayList<String>()
        event["arguments"]?.string?.let { raw -> JsonValue.parse(raw)?.get("summary")?.string?.let { parts.add(it) } }
        event["supplements"]?.array?.lastOrNull()?.get("summary")?.string?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        event["summary"]?.string?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        return parts.joinToString("\n").ifBlank { fullText(event) }
    }

    /** Picks the candidate mentioned LAST in the text (e.g. "把黑色改成蓝色" → 蓝色). */
    private fun parseQuery(text: String): Query {
        fun lastMention(candidates: List<String>): String? =
            candidates.filter { text.contains(it) }.maxByOrNull { text.lastIndexOf(it) }
        val item = lastMention(listOf("折叠伞", "雨伞", "水杯", "背包", "雨衣"))
        val color = lastMention(listOf("黑色", "白色", "蓝色", "灰色", "黄色"))
        return Query(item, color)
    }

    private fun onCreated(opId: String, event: JsonValue) {
        val text = fullText(event)
        val q = parseQuery(text)
        val objective = event["summary"]?.string?.takeIf { it.isNotBlank() } ?: text.take(80).ifBlank { "门店库存查询" }
        val now = clock()
        val view = DelegationTaskView(
            id = opId, objective = objective, item = q.item, color = q.color,
            state = TaskState.RUNNING, progress = "已接收任务", result = null, error = null,
            activeOpId = opId, ops = listOf(DelegationOpView(opId, "created", objective, now)),
            createdAt = now, updatedAt = now,
        )
        synchronized(lock) {
            tasks[opId] = view
            opToTask[opId] = opId
        }
        Diag.info("delegation", "delegation.created", "收到 Client 委派任务（${objective.length} 字）", trace = trace, ids = mapOf("delegation_id" to opId), data = JsonValue.of("item" to q.item, "color" to q.color, "summary" to summaryText(objective, 200)))
        emit()
        startQuery(opId, opId, q, resumed = false)
    }

    private fun onUpdate(opId: String, event: JsonValue) {
        val target = event["target_delegation_id"]?.string.orEmpty()
        val taskId = synchronized(lock) { opToTask[target] }
        val summary = event["summary"]?.string.orEmpty()
        val now = clock()
        if (taskId == null) {
            Diag.warn("delegation", "delegation.update.unknown", "无法更新未知任务：$target", trace = trace, ids = mapOf("delegation_id" to opId, "target_delegation_id" to target))
            sendSafe(Outbound.commentaryAppend(opId, "找不到要修改的任务（目标：$target）。", error = JsonValue.of("outcome" to "unknown")))
            return
        }
        synchronized(lock) { opToTask[opId] = taskId }
        val q = parseQuery(latestConditionText(event))
        var merged: Query? = null
        update(taskId) { t ->
            val mq = Query(q.item ?: t.item, q.color ?: t.color)
            merged = mq
            t.copy(
                item = mq.item, color = mq.color,
                objective = if (summary.isNotBlank()) summary.trim() else t.objective,
                ops = t.ops + DelegationOpView(opId, "update", summary, now),
                activeOpId = opId,
                updatedAt = now,
            )
        }
        val mq = merged ?: return
        Diag.info("delegation", "delegation.update", "任务收到补充条件（${summary.length} 字）", trace = trace, ids = mapOf("delegation_id" to opId, "target_delegation_id" to target), data = JsonValue.of("item" to mq.item, "color" to mq.color, "summary" to summaryText(summary, 200)))
        // Cancel any in-flight pass; the update operation gets the new progress/result.
        synchronized(lock) { jobs.remove(taskId)?.cancel() }
        startQuery(taskId, opId, mq, resumed = true)
    }

    private fun onGet(opId: String, event: JsonValue) {
        val targets = event["target_delegation_ids"]?.array?.mapNotNull { it.string }.orEmpty()
        val now = clock()
        val (content, unknown) = synchronized(lock) {
            val ids = if (targets.isEmpty()) tasks.keys.toList() else targets
            val lines = ArrayList<String>()
            var missing = 0
            for (id in ids) {
                val taskId = opToTask[id]
                val t = taskId?.let { tasks[it] }
                if (t == null) {
                    missing++
                    lines.add("$id：未知任务")
                    continue
                }
                val stateText = when (t.state) {
                    TaskState.RUNNING -> "进行中（${t.progress}）"
                    TaskState.WAITING_INPUT -> "等待用户补充商品信息"
                    TaskState.COMPLETED -> "已完成（${t.result ?: "无结果"}）"
                    TaskState.CANCELLED -> "已取消"
                    TaskState.FAILED -> "失败（${t.error ?: "未知错误"}）"
                }
                lines.add("$id：$stateText")
            }
            val text = if (lines.isEmpty()) "当前没有进行中的任务。" else "任务进度：\n" + lines.joinToString("\n")
            text to (if (ids.isNotEmpty() && missing == ids.size) true else false)
        }
        Diag.info("delegation", "delegation.get", "任务进度查询返回 ${targets.size.takeIf { it > 0 } ?: "全部" } 项", trace = trace, ids = mapOf("delegation_id" to opId))
        val err = if (unknown) JsonValue.of("outcome" to "unknown") else null
        sendSafe(Outbound.commentaryAppend(opId, content, error = err))
    }

    private fun onCancel(opId: String, event: JsonValue) {
        val single = event["target_delegation_id"]?.string
        val many = event["target_delegation_ids"]?.array?.mapNotNull { it.string }.orEmpty()
        val targets = when {
            !single.isNullOrEmpty() -> listOf(single)
            many.isNotEmpty() -> many
            else -> emptyList()
        }
        val now = clock()
        val stopped = ArrayList<String>()
        val refused = ArrayList<String>()
        val unknown = ArrayList<String>()
        for (id in targets) {
            val taskId = synchronized(lock) { opToTask[id] }
            val job = taskId?.let { synchronized(lock) { jobs.remove(it) } }
            if (taskId == null) {
                unknown.add(id)
                continue
            }
            val cur = synchronized(lock) { tasks[taskId] }
            if (cur == null) {
                unknown.add(id)
                continue
            }
            if (cur.state == TaskState.RUNNING || cur.state == TaskState.WAITING_INPUT) {
                job?.cancel()
                update(taskId) { t ->
                    t.copy(
                        state = TaskState.CANCELLED, progress = "已取消", error = null,
                        ops = t.ops + DelegationOpView(opId, "cancel", "取消任务", now),
                        activeOpId = opId, updatedAt = now,
                    )
                }
                stopped.add(id)
                Diag.info("delegation", "delegation.cancelled", "任务已按请求取消：$id", trace = trace, ids = mapOf("delegation_id" to opId))
            } else {
                refused.add("${id}（${cur.state.label}）")
            }
        }
        val content: String
        val error: JsonValue?
        when {
            stopped.isNotEmpty() && refused.isEmpty() && unknown.isEmpty() -> {
                content = "已停止任务：${stopped.joinToString("、")}。"
                error = null
            }
            stopped.isNotEmpty() -> {
                val parts = ArrayList<String>()
                parts.add("已停止：${stopped.joinToString("、")}")
                if (refused.isNotEmpty()) parts.add("未能停止：${refused.joinToString("、")}")
                if (unknown.isNotEmpty()) parts.add("未知任务：${unknown.joinToString("、")}")
                content = parts.joinToString("；") + "。"
                error = JsonValue.of("outcome" to "partial", "stopped" to stopped, "not_stopped" to (refused + unknown))
            }
            unknown.isNotEmpty() && refused.isEmpty() -> {
                content = "找不到要取消的任务：${unknown.joinToString("、")}。"
                error = JsonValue.of("outcome" to "unknown", "not_stopped" to unknown)
            }
            else -> {
                val why = refused.ifEmpty { unknown }.joinToString("、")
                content = "没有可取消的进行中任务：$why 已结束或不存在，因此无法取消。"
                error = JsonValue.of("outcome" to "rejected", "not_stopped" to refused + unknown)
            }
        }
        Diag.info("delegation", "delegation.cancel_reply", "取消请求处理完成：停止 ${stopped.size}，拒绝 ${refused.size}，未知 ${unknown.size}", trace = trace, ids = mapOf("delegation_id" to opId), data = JsonValue.of("stopped" to stopped, "refused" to refused, "unknown" to unknown, "error" to error?.text))
        sendSafe(Outbound.commentaryAppend(opId, content, error = error))
    }

    private fun startQuery(taskId: String, opId: String, query: Query, resumed: Boolean) {
        if (closed) return
        val item = query.item
        if (item == null) {
            update(taskId) { it.copy(state = TaskState.WAITING_INPUT, progress = "等待用户补充商品信息", updatedAt = clock(), activeOpId = opId) }
            val content = "请询问用户要查询哪件商品（例如雨伞、折叠伞、水杯），以及是否需要限定颜色。"
            Diag.info("delegation", "delegation.ask_user", "缺少商品名称，向用户追问", trace = trace, ids = mapOf("delegation_id" to opId))
            sendSafe(Outbound.instructionAppend(opId, content))
            return
        }
        update(taskId) {
            it.copy(
                state = TaskState.RUNNING, progress = if (resumed) "已按补充条件重新查询" else "正在查询示例门店库存",
                error = null, activeOpId = opId, updatedAt = clock(),
            )
        }
        val job = scope.launch {
            try {
                val steps = listOf(
                    "正在连接示例门店库存系统…",
                    "正在核对商品编码与查询条件…",
                    if (query.color != null) "正在核对${query.color}${item}的库存…" else "正在汇总${item}各颜色的库存…",
                )
                for ((i, step) in steps.withIndex()) {
                    if (closed) return@launch
                    val delayMs = if (i == 0 && resumed) (stepDelayMs / 2).coerceAtLeast(0) else stepDelayMs
                    if (delayMs > 0) delay(delayMs)
                    if (closed) return@launch
                    update(taskId) { t ->
                        t.copy(state = TaskState.RUNNING, progress = step, activeOpId = opId, updatedAt = clock())
                    }
                    Diag.info("delegation", "delegation.progress", "发送任务进度：$step", trace = trace, ids = mapOf("delegation_id" to opId))
                    sendSafe(Outbound.thinkingAppend(opId, step), taskId)
                }
                if (closed) return@launch
                val result = resultText(item, query.color)
                update(taskId) { t ->
                    t.copy(
                        state = TaskState.COMPLETED, progress = "查询完成", result = result,
                        activeOpId = opId, updatedAt = clock(),
                    )
                }
                Diag.info("delegation", "delegation.result", "任务完成并回传结果（${result.length} 字）", trace = trace, ids = mapOf("delegation_id" to opId), data = JsonValue.of("item" to item, "color" to query.color, "result" to summaryText(result, 300)))
                sendSafe(Outbound.commentaryAppend(opId, result), taskId)
            } catch (_: CancellationException) {
                // Cancelled by cancel/update/close.
            } catch (t: Throwable) {
                if (!closed) {
                    val msg = "示例库存查询失败：${t.message ?: t.javaClass.simpleName}"
                    update(taskId) { it.copy(state = TaskState.FAILED, progress = "查询失败", error = msg, updatedAt = clock()) }
                    Diag.error("delegation", "delegation.failed", msg, trace = trace, ids = mapOf("delegation_id" to opId), err = Diag.throwableError(t))
                    sendSafe(Outbound.commentaryAppend(opId, "查询没有完成：$msg", error = JsonValue.of("outcome" to "failed")), taskId)
                }
            }
        }
        synchronized(lock) { jobs[taskId] = job }
    }

    private fun summaryText(raw: String, max: Int): com.example.qwenaudiolive.support.JsonValue =
        com.example.qwenaudiolive.support.Redactor.summarizeText(raw, Diag.recordText, max)

    private fun resultText(item: String, color: String?): String {
        val r = DemoTools.lookupStock(item, color)
        if (r["error"] != null) {
            val available = r["available_items"]?.array?.mapNotNull { it.string }?.joinToString("、").orEmpty()
            if (available.isNotEmpty()) {
                return "没有找到「$item」这个商品。示例门店目前有：$available。（演示数据）"
            }
            val c = color?.let { "「$item」$it" } ?: "「$item」"
            return "${c}目前库存为 0，暂时缺货。（示例门店演示数据）"
        }
        val stock = r["stock"]?.int ?: 0
        val details = r["details"]?.array.orEmpty()
        if (stock <= 0) {
            val c = color?.let { "「$item」$it" } ?: "「$item」"
            return "${c}目前库存为 0，暂时缺货。（示例门店演示数据）"
        }
        if (!color.isNullOrBlank() && details.size <= 1) {
            return "「$item」${color}还有 $stock 件。（示例门店演示数据）"
        }
        if (details.size > 1) {
            val parts = details.joinToString("、") { d -> "${d["color"]?.string ?: "未知"} ${d["stock"]?.int ?: 0} 件" }
            return "「$item」当前各颜色库存：$parts，共 $stock 件。（示例门店演示数据）"
        }
        return "「$item」还有 $stock 件。（示例门店演示数据）"
    }
}
