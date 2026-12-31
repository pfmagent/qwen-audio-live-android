// Local usage ledger. One record per connection; JSONL on disk, an in-progress
// draft survives process death and is finalized as "未确认" on next launch.
package com.example.qwenaudiolive.data

import com.example.qwenaudiolive.core.protocol.DelegationMode
import com.example.qwenaudiolive.core.protocol.Region
import com.example.qwenaudiolive.core.protocol.TransportKind
import com.example.qwenaudiolive.support.Iso
import com.example.qwenaudiolive.support.JsonValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class UsageRecord(
    val id: String,
    val trace: String,
    val conn: String,
    val sid: String?,
    val startedAt: Long,
    val endedAt: Long,
    val region: Region,
    val transport: TransportKind,
    val modelVariant: String,
    val voice: String,
    val delegation: DelegationMode,
    val backendModel: String?,
    val closeReason: String?,
    val activeSeconds: Double,
    val pausedSeconds: Double,
    val totalSeconds: Double,
    val backendInputTokens: Long,
    val backendOutputTokens: Long,
    val backendTotalTokens: Long,
    val backendResponses: Int,
    val activeRate: Double,
    val pausedRate: Double,
    val backendInputRate: Double,
    val backendOutputRate: Double,
    val backendRated: Boolean,
    val sessionCost: Double,
    val backendCost: Double,
    val totalCost: Double,
    val confirmed: Boolean,
    val firstAudioLatencyMs: Long? = null,
    val configLatencyMs: Long? = null,
    val delegations: Int = 0,
    val frontToolCalls: Int = 0,
    val backendToolCalls: Int = 0,
    val errors: Int = 0,
    val bytesSent: Long = 0,
    val bytesReceived: Long = 0,
    val networkNote: String? = null,
) {
    val date: String get() = dayFormat.format(Instant.ofEpochMilli(startedAt).atZone(ZoneId.systemDefault()))
    val closeReasonLabel: String get() = closeReasonLabel(closeReason)
    val rated: Boolean get() = backendRated || backendTotalTokens == 0L

    fun toJson(): JsonValue = JsonValue.of(
        "v" to 1,
        "id" to id,
        "trace" to trace,
        "conn" to conn,
        "sid" to sid,
        "started_at" to Iso.format(Instant.ofEpochMilli(startedAt)),
        "ended_at" to Iso.format(Instant.ofEpochMilli(endedAt)),
        "region" to region.key,
        "transport" to transport.key,
        "model_variant" to modelVariant,
        "voice" to voice,
        "delegation" to delegation.key,
        "backend_model" to backendModel,
        "close_reason" to closeReason,
        "active_seconds" to activeSeconds,
        "paused_seconds" to pausedSeconds,
        "total_seconds" to totalSeconds,
        "backend_input_tokens" to backendInputTokens,
        "backend_output_tokens" to backendOutputTokens,
        "backend_total_tokens" to backendTotalTokens,
        "backend_responses" to backendResponses,
        "active_rate" to activeRate,
        "paused_rate" to pausedRate,
        "backend_input_rate" to backendInputRate,
        "backend_output_rate" to backendOutputRate,
        "backend_rated" to backendRated,
        "session_cost" to sessionCost,
        "backend_cost" to backendCost,
        "total_cost" to totalCost,
        "confirmed" to confirmed,
        "first_audio_latency_ms" to firstAudioLatencyMs,
        "config_latency_ms" to configLatencyMs,
        "delegations" to delegations,
        "front_tool_calls" to frontToolCalls,
        "backend_tool_calls" to backendToolCalls,
        "errors" to errors,
        "bytes_sent" to bytesSent,
        "bytes_received" to bytesReceived,
        "network_note" to networkNote,
    )

    companion object {
        private val dayFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault())

        fun closeReasonLabel(reason: String?): String = when (reason) {
            "close_requested" -> "正常结束"
            "expired" -> "会话超时"
            "content" -> "内容安全关闭"
            "remote_hangup" -> "服务端挂断"
            "error" -> "错误关闭"
            "connection_lost" -> "连接中断"
            "local_force" -> "本地强制结束"
            "close_timeout", "error_timeout", "close_failed", "session_updated_timeout" -> "未确认（未收到关闭回执）"
            "connection_failed" -> "连接失败"
            "media_failed" -> "媒体连接失败"
            "media_missing" -> "媒体未初始化"
            "prepare_failed" -> "传输初始化失败"
            "send_failed" -> "请求发送失败"
            "handle_exception" -> "内部处理异常"
            null -> "未确认"
            else -> "异常结束（$reason）"
        }

        fun fromJson(v: JsonValue): UsageRecord? {
            val id = v["id"]?.string ?: return null
            val started = Iso.parse(v["started_at"]?.string)?.toEpochMilli() ?: return null
            val ended = Iso.parse(v["ended_at"]?.string)?.toEpochMilli() ?: started
            return UsageRecord(
                id = id,
                trace = v["trace"]?.string.orEmpty(),
                conn = v["conn"]?.string.orEmpty(),
                sid = v["sid"]?.string,
                startedAt = started,
                endedAt = ended,
                region = Region.of(v["region"]?.string),
                transport = TransportKind.of(v["transport"]?.string),
                modelVariant = v["model_variant"]?.string ?: "beta",
                voice = v["voice"]?.string.orEmpty(),
                delegation = DelegationMode.of(v["delegation"]?.string),
                backendModel = v["backend_model"]?.string,
                closeReason = v["close_reason"]?.string,
                activeSeconds = v["active_seconds"]?.double ?: 0.0,
                pausedSeconds = v["paused_seconds"]?.double ?: 0.0,
                totalSeconds = v["total_seconds"]?.double ?: 0.0,
                backendInputTokens = v["backend_input_tokens"]?.long ?: 0L,
                backendOutputTokens = v["backend_output_tokens"]?.long ?: 0L,
                backendTotalTokens = v["backend_total_tokens"]?.long ?: 0L,
                backendResponses = v["backend_responses"]?.int ?: 0,
                activeRate = v["active_rate"]?.double ?: 0.0,
                pausedRate = v["paused_rate"]?.double ?: 0.0,
                backendInputRate = v["backend_input_rate"]?.double ?: 0.0,
                backendOutputRate = v["backend_output_rate"]?.double ?: 0.0,
                backendRated = v["backend_rated"]?.bool ?: false,
                sessionCost = v["session_cost"]?.double ?: 0.0,
                backendCost = v["backend_cost"]?.double ?: 0.0,
                totalCost = v["total_cost"]?.double ?: 0.0,
                confirmed = v["confirmed"]?.bool ?: false,
                firstAudioLatencyMs = v["first_audio_latency_ms"]?.long,
                configLatencyMs = v["config_latency_ms"]?.long,
                delegations = v["delegations"]?.int ?: 0,
                frontToolCalls = v["front_tool_calls"]?.int ?: 0,
                backendToolCalls = v["backend_tool_calls"]?.int ?: 0,
                errors = v["errors"]?.int ?: 0,
                bytesSent = v["bytes_sent"]?.long ?: 0L,
                bytesReceived = v["bytes_received"]?.long ?: 0L,
                networkNote = v["network_note"]?.string,
            )
        }
    }
}

class UsageRepository(
    private val dir: File,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val file = File(dir, "sessions.jsonl")
    private val draftFile = File(dir, "draft.json")
    private val _records = MutableStateFlow<List<UsageRecord>>(emptyList())
    val records: StateFlow<List<UsageRecord>> = _records
    var recoveredDraft: UsageRecord? = null
        private set

    init {
        dir.mkdirs()
        val loaded = loadFile()
        val recovered = readDraft()
        val merged = ArrayList(loaded)
        if (recovered != null) {
            if (merged.none { it.id == recovered.id }) {
                // A draft was never closed normally: do not keep a stale close reason, and keep the
                // last known timestamp so a session crossing midnight stays on its original day.
                val provisional = recovered.copy(
                    confirmed = false, closeReason = null,
                    endedAt = recovered.endedAt.coerceAtLeast(recovered.startedAt),
                )
                merged.add(provisional)
                recoveredDraft = provisional
            }
            writeFile(merged)
            draftFile.delete()
        }
        _records.value = merged.sortedBy { it.startedAt }
    }

    private fun loadFile(): List<UsageRecord> {
        if (!file.isFile) return emptyList()
        return runCatching {
            file.readLines().mapNotNull { line -> JsonValue.parse(line)?.let { UsageRecord.fromJson(it) } }
        }.getOrDefault(emptyList())
    }

    private fun readDraft(): UsageRecord? =
        if (!draftFile.isFile) null else runCatching { JsonValue.parse(draftFile.readText())?.let { UsageRecord.fromJson(it) } }.getOrNull()

    private fun writeFile(list: List<UsageRecord>) {
        dir.mkdirs()
        val tmp = File(dir, "sessions.jsonl.tmp")
        tmp.writeText(list.joinToString("") { it.toJson().text + "\n" })
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }

    private fun writeDraft(record: UsageRecord) {
        dir.mkdirs()
        val tmp = File(dir, "draft.json.tmp")
        tmp.writeText(record.toJson().text)
        if (!tmp.renameTo(draftFile)) {
            draftFile.writeText(tmp.readText())
            tmp.delete()
        }
    }

    fun snapshot(): List<UsageRecord> = _records.value

    /** Persist a closed (or provisional) record and clear the draft. */
    fun add(record: UsageRecord) {
        synchronized(lock) {
            val current = _records.value.toMutableList()
            val idx = current.indexOfFirst { it.id == record.id }
            if (idx >= 0) current[idx] = record else current.add(record)
            current.sortBy { it.startedAt }
            val capped = if (current.size > MAX_RECORDS) current.takeLast(MAX_RECORDS) else current
            writeFile(capped)
            draftFile.delete()
            _records.value = capped
        }
    }

    /** Called on each usage snapshot so a process death still leaves an estimate. */
    fun saveDraft(record: UsageRecord) {
        synchronized(lock) {
            runCatching { writeDraft(record) }
        }
    }

    fun clearDraft() {
        synchronized(lock) { runCatching { draftFile.delete() } }
    }

    fun clearAll() {
        synchronized(lock) {
            runCatching { file.writeText("") }
            runCatching { draftFile.delete() }
            _records.value = emptyList()
            recoveredDraft = null
        }
    }

    fun exportJson(): JsonValue = JsonValue.Arr(_records.value.map { it.toJson() })

    companion object {
        const val MAX_RECORDS = 5000
    }
}
