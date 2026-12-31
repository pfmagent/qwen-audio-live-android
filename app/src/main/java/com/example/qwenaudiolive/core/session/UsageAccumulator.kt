// Usage accounting rules from the Qwen-Audio-Live docs:
//  - session.usage.updated is a cumulative snapshot; REPLACE, never sum.
//  - session.closed.usage is authoritative; once closed, ignore late snapshots.
//  - backend token usage lives in response.event -> event.response.usage, one
//    per inner response.id; multiple reasoning rounds are summed once per id and
//    never mixed into session seconds.
package com.example.qwenaudiolive.core.session

import com.example.qwenaudiolive.support.JsonValue

data class UsageNumbers(
    val seconds: Double = 0.0,
    val activeSeconds: Double = 0.0,
    val pausedSeconds: Double = 0.0,
    val contextRatio: Double? = null,
) {
    val hasAny: Boolean get() = seconds > 0.0 || activeSeconds > 0.0 || pausedSeconds > 0.0
    val totalSeconds: Double get() = if (seconds > 0.0) seconds else activeSeconds + pausedSeconds

    fun toJson(): JsonValue = JsonValue.of(
        "seconds" to seconds,
        "active_seconds" to activeSeconds,
        "paused_seconds" to pausedSeconds,
        "context_ratio" to (contextRatio ?: JsonValue.Null),
    )

    companion object {
        fun from(v: JsonValue?): UsageNumbers {
            val u = v?.get("usage") ?: v ?: return UsageNumbers()
            val sec = u["seconds"]?.double ?: 0.0
            val active = u["active_seconds"]?.double ?: sec
            val paused = u["paused_seconds"]?.double ?: (sec - active).coerceAtLeast(0.0)
            val ctx = v?.get("context_window")?.get("usage_ratio")?.double
            return UsageNumbers(sec.coerceAtLeast(0.0), active.coerceAtLeast(0.0), paused.coerceAtLeast(0.0), ctx)
        }
    }
}

data class BackendTokenUsage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val totalTokens: Long = 0,
    val responses: Int = 0,
) {
    fun toJson(): JsonValue = JsonValue.of(
        "input_tokens" to inputTokens,
        "output_tokens" to outputTokens,
        "total_tokens" to totalTokens,
        "responses" to responses,
    )
}

class UsageAccumulator {
    private var latest = UsageNumbers()
    private var final: UsageNumbers? = null
    private var closed = false
    private var closeReason: String? = null
    private var serverSessionId: String? = null
    private var snapshots = 0

    private data class TokenRow(val input: Long, val output: Long, val total: Long)
    private val backendByResponse = LinkedHashMap<String, TokenRow>()
    private var anonymousSeq = 0

    companion object {
        private val USAGE_NUM_KEYS = setOf("seconds", "active_seconds", "paused_seconds")
    }

    fun reset() {
        latest = UsageNumbers()
        final = null
        closed = false
        closeReason = null
        serverSessionId = null
        snapshots = 0
        backendByResponse.clear()
        anonymousSeq = 0
    }

    val isClosed: Boolean get() = closed
    val isFinal: Boolean get() = final != null
    val latestSnapshot: UsageNumbers get() = latest
    val finalNumbers: UsageNumbers? get() = final
    val reason: String? get() = closeReason
    val sessionId: String? get() = serverSessionId
    val snapshotCount: Int get() = snapshots

    /** For display while live; once closed, the final (or best available) values. */
    fun display(): UsageNumbers = final ?: latest

    fun onSessionCreated(event: JsonValue) {
        event["session"]?.get("id")?.string?.takeIf { it.isNotEmpty() }?.let { serverSessionId = it }
    }

    fun onUpdated(event: JsonValue) {
        event["session"]?.get("id")?.string?.takeIf { it.isNotEmpty() }?.let { serverSessionId = it }
    }

    /** A usage object is valid only when it carries at least one numeric seconds field. */
    private fun validUsage(v: JsonValue?): Boolean {
        val o = v?.obj ?: return false
        return USAGE_NUM_KEYS.any { key -> o[key] is JsonValue.Num }
    }

    /** Returns true when the snapshot was accepted. */
    fun onUsageUpdated(event: JsonValue): Boolean {
        if (closed) return false
        if (!validUsage(event["usage"])) return false
        latest = UsageNumbers.from(event)
        snapshots++
        return true
    }

    /** Final usage; returns false when the closed event carried no valid usage object. */
    fun onClosed(event: JsonValue): Boolean {
        if (closed) return final != null
        closed = true
        closeReason = event["reason"]?.string
        event["session"]?.get("id")?.string?.takeIf { it.isNotEmpty() }?.let { serverSessionId = it }
        val u = event["usage"]
        if (!validUsage(u)) {
            final = null
            return false
        }
        final = UsageNumbers.from(event)
        return true
    }

    /** Transport died / close timed out: keep the last snapshot as provisional (never "final"). */
    fun markUnconfirmed(reason: String? = "connection_lost") {
        if (!closed) closed = true
        if (closeReason == null) closeReason = reason
        // `final` stays null: display() falls back to the last cumulative snapshot,
        // and isFinal remains false so the record is clearly marked unconfirmed.
    }

    /**
     * Extract backend token usage from a response.event wrapper. Returns true
     * when a usage object was found and recorded. The inner response id is the
     * dedupe key; repeated usage events for the same response replace, not add.
     */
    fun onResponseEvent(event: JsonValue): Boolean {
        if (event["type"]?.string != "response.event") return false
        val inner = event["event"] ?: return false
        val response = inner["response"] ?: return false
        val usage = response["usage"] ?: return false
        val input = (usage["input_tokens"]?.long ?: 0L).coerceAtLeast(0L)
        val output = (usage["output_tokens"]?.long ?: 0L).coerceAtLeast(0L)
        val declared = (usage["total_tokens"]?.long ?: 0L).coerceAtLeast(0L)
        val total = if (declared > 0) declared else input + output
        val id = response["id"]?.string?.takeIf { it.isNotBlank() }
            ?: event["client_event_id"]?.string?.takeIf { it.isNotBlank() }
            ?: inner["response_id"]?.string?.takeIf { it.isNotBlank() }
            ?: "anon_${++anonymousSeq}"
        backendByResponse[id] = TokenRow(input, output, maxOf(total, input + output))
        return true
    }

    fun backend(): BackendTokenUsage {
        var input = 0L
        var output = 0L
        var total = 0L
        for (row in backendByResponse.values) {
            input += row.input
            output += row.output
            total += row.total
        }
        return BackendTokenUsage(input, output, total, backendByResponse.size)
    }
}
