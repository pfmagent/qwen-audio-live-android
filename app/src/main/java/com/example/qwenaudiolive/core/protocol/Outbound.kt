// Builders for the 11 Qwen-Audio-Live client events. Every builder sets a
// unique event_id; callers pass it back to correlate receipts.
package com.example.qwenaudiolive.core.protocol

import com.example.qwenaudiolive.support.JsonValue
import java.util.Base64
import java.util.UUID

object EventIds {
    fun new(prefix: String = "evt"): String = "${prefix}_" + UUID.randomUUID().toString().replace("-", "").take(28)
    fun audio(conn: String, seq: Long): String = "aud_${conn.take(8)}_$seq"
}

object AudioCodec {
    const val INPUT_RATE = 16_000
    const val OUTPUT_RATE = 24_000
    const val FRAME_MS = 20
    const val INPUT_FRAME_SAMPLES = INPUT_RATE * FRAME_MS / 1000 // 320
    const val INPUT_FRAME_BYTES = INPUT_FRAME_SAMPLES * 2 // 640
    const val BYTES_PER_MS_INPUT = INPUT_RATE * 2 / 1000 // 32

    private val enc: Base64.Encoder = Base64.getEncoder()
    private val dec: Base64.Decoder = Base64.getDecoder()

    fun encode(bytes: ByteArray): String = enc.encodeToString(bytes)
    fun decode(text: String): ByteArray? = try {
        dec.decode(text)
    } catch (_: Throwable) {
        null
    }

    /** 16-bit LE samples to bytes (does not convert; input is already PCM16LE). */
    fun pcm16Le(frame: ByteArray): ByteArray = frame
}

object Outbound {
    private fun withId(event: JsonValue, eventId: String): JsonValue {
        require(eventId.isNotEmpty() && eventId.length <= 128) { "event_id 必须非空且不超过 128 字符" }
        val m = LinkedHashMap<String, JsonValue>()
        m["type"] = event["type"] ?: JsonValue.Str("")
        m["event_id"] = JsonValue.Str(eventId)
        event.obj?.forEach { (k, v) -> if (k != "type" && k != "event_id") m[k] = v }
        return JsonValue.Obj(m)
    }

    fun sessionUpdate(config: AppConfig, transportExtra: JsonValue? = null, eventId: String = EventIds.new()): JsonValue =
        withId(SessionUpdateBuilder.firstUpdate(config, transportExtra), eventId)

    fun voiceUpdate(voice: String, eventId: String = EventIds.new()): JsonValue =
        withId(SessionUpdateBuilder.voiceUpdate(voice), eventId)

    fun inputAudioAppend(base64: String, eventId: String = EventIds.new("aud")): JsonValue =
        JsonValue.of("type" to "session.input_audio.append", "event_id" to eventId, "audio" to base64)

    fun inputMute(eventId: String = EventIds.new("mute")): JsonValue =
        JsonValue.of("type" to "session.input_audio.mute", "event_id" to eventId)

    fun inputUnmute(eventId: String = EventIds.new("unmute")): JsonValue =
        JsonValue.of("type" to "session.input_audio.unmute", "event_id" to eventId)

    fun itemCreateText(text: String, eventId: String = EventIds.new("text")): JsonValue =
        JsonValue.of(
            "type" to "session.item.create",
            "event_id" to eventId,
            "item" to JsonValue.of(
                "role" to "user",
                "type" to "message",
                "content" to listOf(JsonValue.of("type" to "input_text", "text" to text)),
            ),
        )

    fun itemCreateFunctionOutput(callId: String, output: JsonValue, eventId: String = EventIds.new("fout")): JsonValue =
        JsonValue.of(
            "type" to "session.item.create",
            "event_id" to eventId,
            "item" to JsonValue.of(
                "type" to "function_call_output",
                "call_id" to callId,
                "output" to output.text,
            ),
        )

    private fun appendEvent(
        type: String, delegationId: String, content: String, eventId: String,
        startMs: Long? = null, endMs: Long? = null,
    ): JsonValue {
        require(delegationId.isNotEmpty()) { "delegation_id 不能为空" }
        val m = LinkedHashMap<String, JsonValue>()
        m["type"] = JsonValue.Str(type)
        m["event_id"] = JsonValue.Str(eventId)
        m["delegation_id"] = JsonValue.Str(delegationId)
        m["content"] = JsonValue.Str(content)
        if (startMs != null || endMs != null) {
            require(startMs != null && endMs != null) { "start_ms 与 end_ms 必须成对出现" }
            require(startMs >= 0 && endMs >= 0 && endMs >= startMs) { "start_ms/end_ms 非法" }
            m["start_ms"] = JsonValue.Num(startMs.toDouble())
            m["end_ms"] = JsonValue.Num(endMs.toDouble())
        }
        return JsonValue.Obj(m)
    }

    fun thinkingAppend(
        delegationId: String, content: String, eventId: String = EventIds.new("think"),
        startMs: Long? = null, endMs: Long? = null,
    ): JsonValue = appendEvent("session.thinking.append", delegationId, content, eventId, startMs, endMs)

    fun instructionAppend(
        delegationId: String, content: String, eventId: String = EventIds.new("instr"),
        startMs: Long? = null, endMs: Long? = null,
    ): JsonValue = appendEvent("session.instruction.append", delegationId, content, eventId, startMs, endMs)

    fun commentaryAppend(
        delegationId: String?, content: String, eventId: String = EventIds.new("comm"),
        error: JsonValue? = null, startMs: Long? = null, endMs: Long? = null,
    ): JsonValue {
        if (delegationId != null) {
            val base = appendEvent("session.commentary.append", delegationId, content, eventId, startMs, endMs)
            if (error == null) return base
            return base.merging(JsonValue.of("error" to error))
        }
        require(startMs == null && endMs == null) { "用户文字不能携带 start_ms/end_ms" }
        val m = LinkedHashMap<String, JsonValue>()
        m["type"] = JsonValue.Str("session.commentary.append")
        m["event_id"] = JsonValue.Str(eventId)
        m["content"] = JsonValue.Str(content)
        if (error != null) m["error"] = error
        return JsonValue.Obj(m)
    }

    fun responseItemCreateText(text: String, eventId: String = EventIds.new("bitem")): JsonValue =
        JsonValue.of(
            "type" to "response.item.create",
            "event_id" to eventId,
            "item" to JsonValue.of(
                "role" to "user",
                "type" to "message",
                "content" to listOf(JsonValue.of("type" to "input_text", "text" to text)),
            ),
        )

    fun responseItemCreateFunctionOutput(callId: String, output: JsonValue, eventId: String = EventIds.new("bfout")): JsonValue =
        JsonValue.of(
            "type" to "response.item.create",
            "event_id" to eventId,
            "item" to JsonValue.of(
                "type" to "function_call_output",
                "call_id" to callId,
                "output" to output.text,
            ),
        )

    fun responseCreate(eventId: String = EventIds.new("bcreate")): JsonValue =
        JsonValue.of("type" to "response.create", "event_id" to eventId)

    fun sessionClose(eventId: String = EventIds.new("close")): JsonValue =
        JsonValue.of("type" to "session.close", "event_id" to eventId)
}
