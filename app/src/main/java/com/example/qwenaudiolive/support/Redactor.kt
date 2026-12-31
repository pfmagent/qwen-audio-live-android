// Redaction happens before anything is written to the diagnostic log, the in-app
// log viewer, the event lab, or an exported bundle. Nothing here depends on
// callers remembering to scrub secrets.
package com.example.qwenaudiolive.support

import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet

object Redactor {
    const val PLACEHOLDER = "«已脱敏»"
    private val secrets = CopyOnWriteArraySet<String>()

    private val bearer = Regex("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]+")
    private val dashKey = Regex("\\bsk-[A-Za-z0-9_-]{8,}\\b")
    private val dataUri = Regex("(?i)data:audio/[a-z0-9.+-]+;base64,[A-Za-z0-9+/=]+")

    /** Register a live secret so it is scrubbed even if it leaks into a message. */
    fun addSecret(value: String?) {
        val v = value?.trim().orEmpty()
        if (v.length >= 6) secrets.add(v)
    }

    fun clearSecrets() {
        keyEntry = null
        secrets.clear()
    }

    @Volatile private var keyEntry: String? = null

    @Synchronized
    fun registerKey(key: String?) {
        // Replace only the previous API key; never wipe AOQ/other temporarily registered secrets.
        keyEntry?.let { old ->
            secrets.remove(old)
            secrets.remove("Bearer $old")
        }
        val v = key?.trim().orEmpty()
        if (v.length >= 6) {
            keyEntry = v
            secrets.add(v)
            secrets.add("Bearer $v")
        } else {
            keyEntry = null
        }
    }

    /** Secrets currently registered, longest first so partial prefixes never win. */
    private fun registered(): List<String> = secrets.sortedByDescending { it.length }

    fun redactText(input: String, max: Int = Int.MAX_VALUE): String {
        var out = input
        for (s in registered()) out = out.replace(s, PLACEHOLDER)
        out = bearer.replace(out, "Bearer $PLACEHOLDER")
        out = dashKey.replace(out, PLACEHOLDER)
        out = dataUri.replace(out, "«音频 data URI 已省略»")
        return clip(out, max)
    }

    fun clip(s: String, max: Int): String =
        if (max == Int.MAX_VALUE || s.length <= max) s else s.take(max) + "…（共 ${s.length} 字符）"

    fun hashPrefix(s: String): String = try {
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .take(4).joinToString("") { "%02x".format(it) }
    } catch (_: Throwable) {
        "--------"
    }

    /**
     * Text fields (transcripts, tool arguments, prompt snippets). With
     * [recordText] off, only length and a short hash remain; with it on, the
     * redacted text is clipped to [max].
     */
    fun summarizeText(raw: String?, recordText: Boolean, max: Int = 200): JsonValue {
        if (raw == null) return JsonValue.Null
        val clean = redactText(raw)
        return if (recordText) {
            JsonValue.of("_summary" to true, "text" to clip(clean, max), "chars" to raw.length)
        } else {
            JsonValue.of("_summary" to true, "chars" to raw.length, "sha256_8" to hashPrefix(raw), "text" to "<未记录文本>")
        }
    }

    fun summarizeBase64(raw: String?): JsonValue {
        val s = raw.orEmpty()
        val bytes = (s.length * 3L) / 4L
        return JsonValue.of("omitted" to "base64 音频", "base64_chars" to s.length, "pcm_bytes" to bytes)
    }

    fun sdpSummary(sdp: String): JsonValue {
        val lines = sdp.lines()
        val counts = LinkedHashMap<String, Int>()
        for (line in lines) {
            val m = Regex("a=candidate:[^ ]+ [0-9]+ [a-z0-9-]+ [0-9]+ [^ ]+ [0-9]+ typ ([a-z]+)").find(line) ?: continue
            val typ = m.groupValues[1]
            counts[typ] = (counts[typ] ?: 0) + 1
        }
        val sections = lines.mapNotNull { line ->
            when {
                line.startsWith("m=audio") -> "audio"
                line.startsWith("m=video") -> "video"
                line.startsWith("m=application") -> "application"
                else -> null
            }
        }
        return JsonValue.of(
            "_redacted" to "sdp",
            "chars" to sdp.length,
            "lines" to lines.size,
            "sections" to sections,
            "candidates" to counts,
        )
    }

    private fun isAudioDelta(event: JsonValue): Boolean =
        event["type"]?.string == "session.output_audio.delta"

    private fun isAudioAppend(event: JsonValue): Boolean =
        event["type"]?.string == "session.input_audio.append"

    /** Redact a protocol event (or any object shaped like one) before logging. */
    fun redactEvent(event: JsonValue, recordText: Boolean = true): JsonValue {
        val type = event["type"]?.string.orEmpty()
        val obj = event.obj ?: return redactValue(event, recordText)
        val out = LinkedHashMap<String, JsonValue>()
        for ((k, v) in obj) {
            out[k] = when {
                k == "audio" -> summarizeBase64(v.string)
                k == "delta" && isAudioDelta(event) -> summarizeBase64(v.string)
                k == "delta" -> summarizeText(v.string, recordText, 200)
                k == "instructions" -> summarizeText(v.string, recordText, 1000)
                k == "summary" -> summarizeText(v.string, recordText, 500)
                k == "sdp" -> sdpSummary(v.string.orEmpty())
                k == "transport" -> redactTransport(v)
                k == "aoq" -> redactAoq(v)
                k == "arguments" -> summarizeText(v.string, recordText, 500)
                k == "output" -> summarizeText(v.string, recordText, 500)
                k == "content" && type.startsWith("session.") && isDelegationAppend(type) ->
                    summarizeText(v.string, recordText, 500)
                k == "content" -> redactContent(v, recordText)
                k == "text" -> summarizeText(v.string, recordText, 500)
                k == "input" && type == "session.update" -> redactHistory(v, recordText)
                k == "error" -> redactError(v, recordText)
                else -> redactValue(v, recordText)
            }
        }
        return JsonValue.Obj(out)
    }

    private fun isDelegationAppend(type: String) =
        type == "session.thinking.append" || type == "session.instruction.append" || type == "session.commentary.append"

    private fun redactError(v: JsonValue, recordText: Boolean): JsonValue {
        val obj = v.obj ?: return redactValue(v, recordText)
        return JsonValue.Obj(obj.mapValues { (k, x) ->
            when (k) {
                "message" -> JsonValue.Str(redactText(x.string.orEmpty(), 1000))
                "stack" -> JsonValue.Str(redactText(x.string.orEmpty(), 4000))
                else -> redactValue(x, recordText)
            }
        })
    }

    private fun redactHistory(v: JsonValue, recordText: Boolean): JsonValue {
        val list = v.array ?: return redactValue(v, recordText)
        return JsonValue.Arr(list.map { item ->
            val content = item["content"]?.array
            if (content == null) redactValue(item, recordText)
            else JsonValue.Obj(item.obj.orEmpty().mapValues { (k, x) ->
                if (k == "content") JsonValue.Arr(content.map { part ->
                    JsonValue.Obj(part.obj.orEmpty().mapValues { (pk, pv) ->
                        if (pk == "text") summarizeText(pv.string, recordText, 200) else redactValue(pv, recordText)
                    })
                }) else redactValue(x, recordText)
            })
        })
    }

    private fun redactContent(v: JsonValue, recordText: Boolean): JsonValue {
        v.string?.let { return summarizeText(it, recordText, 500) }
        val list = v.array ?: return redactValue(v, recordText)
        return JsonValue.Arr(list.map { part ->
            val obj = part.obj
            when {
                part.string != null -> summarizeText(part.string, recordText, 500)
                obj != null -> JsonValue.Obj(obj.mapValues { (k, x) ->
                    if (k == "text" && x.string != null) summarizeText(x.string, recordText, 500) else redactValue(x, recordText)
                })
                else -> redactValue(part, recordText)
            }
        })
    }

    private fun redactTransport(v: JsonValue): JsonValue {
        val obj = v.obj ?: return redactValue(v, true)
        return JsonValue.Obj(obj.mapValues { (k, x) ->
            when (k) {
                "aoq" -> redactAoq(x)
                "sdp" -> sdpSummary(x.string.orEmpty())
                else -> redactValue(x, true)
            }
        })
    }

    private fun redactAoq(v: JsonValue): JsonValue {
        if (v is JsonValue.Null) return v
        return JsonValue.of("_redacted" to "AOQ 临时凭证已脱敏")
    }

    private val sensitiveKeys = setOf(
        "authorization", "api_key", "apikey", "api-key", "x-api-key", "access_token", "refresh_token",
        "token", "password", "secret", "aoqtokenforclient", "clientrelaycertfingerprint",
        "clientrelayendpoints", "workspaceidhash", "certfingerprint", "cert_fingerprint",
    )

    /** Generic recursive redaction for arbitrary nested structures (config, error details, etc.). */
    fun redactValue(value: JsonValue, recordText: Boolean = true): JsonValue = when (value) {
        is JsonValue.Null, is JsonValue.Bool, is JsonValue.Num -> value
        is JsonValue.Str -> JsonValue.Str(redactText(value.value, if (recordText) 4000 else 400))
        is JsonValue.Arr -> JsonValue.Arr(value.value.map { redactValue(it, recordText) })
        is JsonValue.Obj -> {
            if (value.value["_summary"]?.bool == true) {
                // Already summarized: re-scrub text only, never nest a second summary layer.
                JsonValue.Obj(value.value.mapValues { (k, v) ->
                    if (k == "text" && v is JsonValue.Str) JsonValue.Str(redactText(v.value, 500)) else v
                })
            } else JsonValue.Obj(value.value.mapValues { (k, v) ->
                when {
                    k.lowercase() in sensitiveKeys -> JsonValue.Str(PLACEHOLDER)
                    k == "aoq" -> redactAoq(v)
                    k == "sdp" -> sdpSummary(v.string.orEmpty())
                    k == "audio" -> summarizeBase64(v.string)
                    k == "instructions" && v.string != null -> summarizeText(v.string, recordText, 1000)
                    k == "delta" && v.string != null -> summarizeText(v.string, recordText, 500)
                    k == "summary" && v.string != null -> summarizeText(v.string, recordText, 500)
                    k == "preview" && v.string != null -> summarizeText(v.string, recordText, 500)
                    k == "excerpt" && v.string != null -> summarizeText(v.string, recordText, 500)
                    k == "content" && v.obj == null -> redactContent(v, recordText)
                    (k == "arguments" || k == "output") && v.string != null -> summarizeText(v.string, recordText, 500)
                    k == "text" && v.string != null -> summarizeText(v.string, recordText, 500)
                    else -> redactValue(v, recordText)
                }
            })
        }
    }

    /** Redacted payload safe to place in `data.raw`; clipped so one event cannot flood the log. */
    fun rawForLog(event: JsonValue, recordText: Boolean, maxChars: Int = 4000): JsonValue {
        val redacted = redactEvent(event, recordText)
        val text = redacted.text
        return if (text.length <= maxChars) redacted else JsonValue.of(
            "_truncated" to true,
            "type" to (event["type"]?.string ?: ""),
            "chars" to text.length,
            "preview" to text.take(maxChars),
        )
    }

    /** Strip credentials from a URL before logging it (query params stay, userinfo goes). */
    fun safeUrl(raw: String): String = try {
        val u = URI(raw)
        val host = (u.host ?: "").ifEmpty { "?" }
        val port = if (u.port > 0) ":${u.port}" else ""
        val path = u.path ?: ""
        val query = u.query?.split("&")?.joinToString("&") { pair ->
            val k = pair.substringBefore("=")
            if (k.lowercase() in sensitiveKeys) "$k=$PLACEHOLDER" else pair
        }?.let { "?$it" }.orEmpty()
        redactText("${u.scheme ?: "wss"}://$host$port$path$query", 400)
    } catch (_: Throwable) {
        redactText(raw, 200)
    }
}
