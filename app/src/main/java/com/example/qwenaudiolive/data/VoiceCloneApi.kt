// Voice cloning HTTP API (voice-enrollment): create_voice / query_voice /
// delete_voice. Qwen-Audio-Live supports only these three operations, so
// created ids are kept locally.
package com.example.qwenaudiolive.data

import com.example.qwenaudiolive.core.protocol.Endpoints
import com.example.qwenaudiolive.core.protocol.Region
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.JsonValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

enum class VoiceStatus(val key: String, val label: String) {
    DEPLOYING("DEPLOYING", "处理中"),
    OK("OK", "可用"),
    UNDEPLOYED("UNDEPLOYED", "未通过"),
    ERROR("ERROR", "出错");

    companion object {
        fun of(raw: String?): VoiceStatus = entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: ERROR
    }
}

data class VoiceRecord(
    val id: String,
    val prefix: String,
    val region: Region,
    val status: VoiceStatus,
    val createdAt: Long,
    val updatedAt: Long,
    val targetModel: String = "qwen-audio-4-live",
    val source: String = "",
    val note: String? = null,
) {
    fun toJson(): JsonValue = JsonValue.of(
        "id" to id, "prefix" to prefix, "region" to region.key, "status" to status.key,
        "created_at" to createdAt, "updated_at" to updatedAt, "target_model" to targetModel,
        "source" to source, "note" to note,
    )

    companion object {
        fun fromJson(v: JsonValue): VoiceRecord? {
            val id = v["id"]?.string ?: return null
            val region = Region.of(v["region"]?.string)
            return VoiceRecord(
                id = id,
                prefix = v["prefix"]?.string.orEmpty(),
                region = region,
                status = VoiceStatus.of(v["status"]?.string),
                createdAt = v["created_at"]?.long ?: 0L,
                updatedAt = v["updated_at"]?.long ?: 0L,
                targetModel = v["target_model"]?.string ?: "qwen-audio-4-live",
                source = v["source"]?.string.orEmpty(),
                note = v["note"]?.string,
            )
        }
    }
}

class VoiceRepository(dir: File, private val clock: () -> Long = { System.currentTimeMillis() }) {
    private val file = File(dir.apply { mkdirs() }, "voices.json")
    private val list = ArrayList<VoiceRecord>()
    private val _records = kotlinx.coroutines.flow.MutableStateFlow<List<VoiceRecord>>(emptyList())
    val records: kotlinx.coroutines.flow.StateFlow<List<VoiceRecord>> = _records

    init {
        load()
    }

    private fun load() {
        val arr = runCatching { JsonValue.parse(file.readText())?.array }.getOrNull().orEmpty()
        list.clear()
        arr.mapNotNull { VoiceRecord.fromJson(it) }.forEach { list.add(it) }
        list.sortByDescending { it.updatedAt }
        _records.value = list.toList()
    }

    private fun save() {
        val tmp = File(file.parentFile, "voices.json.tmp")
        tmp.writeText(JsonValue.Arr(list.map { it.toJson() }).text)
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
        _records.value = list.toList()
    }

    fun upsert(record: VoiceRecord) {
        synchronized(list) {
            val i = list.indexOfFirst { it.id == record.id }
            if (i >= 0) list[i] = record else list.add(0, record)
            list.sortByDescending { it.updatedAt }
            save()
        }
    }

    fun remove(id: String) {
        synchronized(list) {
            list.removeAll { it.id == id }
            save()
        }
    }

    fun get(id: String): VoiceRecord? = list.firstOrNull { it.id == id }

    fun clearAll() {
        synchronized(list) {
            list.clear()
            save()
        }
    }
}

sealed interface VoiceAudioSource {
    data class Url(val url: String) : VoiceAudioSource
    data class Bytes(val bytes: ByteArray, val mime: String) : VoiceAudioSource
}

data class VoiceCreateOptions(
    val languageHint: String = "zh",
    val maxPromptAudioLength: Double = 10.0,
    val enablePreprocess: Boolean = false,
    val enableVolumeNormalization: Boolean = false,
)

data class VoiceCreateResult(val voiceId: String, val requestId: String?, val usageCount: Int?)
data class VoiceQueryResult(val status: VoiceStatus, val rawStatus: String?, val targetModel: String?, val resourceLink: String?, val raw: JsonValue)

class VoiceCloneApi(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build(),
    private val endpoint: (Region) -> String = { Endpoints.voiceCloneUrl(it) },
    private val trace: String? = null,
    private val recordText: () -> Boolean = { Diag.recordText },
) {
    companion object {
        const val TARGET_MODEL = "qwen-audio-4-live"
        const val MAX_BYTES = 10 * 1024 * 1024
        const val MAX_PROMPT_SECONDS = 60.0
        const val RECOMMENDED_MIN_SECONDS = 10.0
        const val RECOMMENDED_MAX_SECONDS = 20.0
        const val PREFIX_REGEX = "^[A-Za-z0-9]{1,10}$"

        fun validatePrefix(prefix: String): String? =
            if (Regex(PREFIX_REGEX).matches(prefix)) null else "prefix 只能是 1–10 位字母或数字"

        fun validateUrl(url: String): String? {
            val s = url.trim()
            if (s.isEmpty()) return "请填写音频 URL"
            return try {
                val u = java.net.URI(s)
                when {
                    u.scheme != "https" -> "音频 URL 必须使用 https://"
                    u.host.isNullOrBlank() -> "音频 URL 缺少主机名"
                    else -> null
                }
            } catch (_: Throwable) {
                "音频 URL 格式无效"
            }
        }

        fun validateBytes(bytes: ByteArray, mime: String): String? {
            if (bytes.isEmpty()) return "音频内容为空"
            if (bytes.size > MAX_BYTES) return "音频文件 ${bytes.size / 1024 / 1024} MB，超过 10 MB 上限"
            if (mime !in setOf("audio/wav", "audio/x-wav", "audio/mpeg", "audio/mp4", "audio/m4a", "audio/x-m4a")) {
                return "仅支持 WAV（16 位）、MP3、M4A；当前类型：$mime"
            }
            return null
        }
    }

    private fun auth(region: Region, apiKey: String): Request.Builder =
        Request.Builder().url(endpoint(region)).header("Authorization", "Bearer $apiKey").header("Content-Type", "application/json")

    private fun call(region: Region, apiKey: String, action: String, input: JsonValue): Result<JsonValue> {
        val body = JsonValue.of("model" to "voice-enrollment", "input" to input.merging(JsonValue.of("action" to action))).text
        val req = auth(region, apiKey).post(body.toRequestBody("application/json".toMediaType())).build()
        Diag.info("voice", "voice.$action.request", "发送音色服务请求 $action", trace = trace, data = JsonValue.of("action" to action, "region" to region.key, "endpoint" to Endpoints.voiceCloneUrl(region)))
        return try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val json = JsonValue.parse(text)
                if (!resp.isSuccessful) {
                    val msg = json?.get("message")?.string ?: json?.get("error")?.get("message")?.string ?: resp.message
                    val code = json?.get("code")?.string ?: "http_${resp.code}"
                    val friendly = when (resp.code) {
                        401, 403 -> "API Key 无效或与地域不匹配（HTTP ${resp.code}）"
                        400 -> "请求参数被拒绝：$msg"
                        429 -> "请求过于频繁，请稍后重试"
                        else -> "音色服务返回 HTTP ${resp.code}：$msg"
                    }
                    Diag.warn("voice", "voice.$action.failed", friendly, trace = trace, data = JsonValue.of("http" to resp.code, "code" to code, "message" to (com.example.qwenaudiolive.support.Redactor.redactText(msg, 500))))
                    Result.failure(VoiceApiException(resp.code, code, friendly))
                } else if (json == null) {
                    Result.failure(VoiceApiException(resp.code, "invalid_json", "音色服务返回了无法解析的内容"))
                } else {
                    Diag.info("voice", "voice.$action.ok", "音色服务请求 $action 成功", trace = trace, data = JsonValue.of("http" to resp.code, "output" to (json["output"]?.takeIf { recordText() } ?: JsonValue.of("_redacted" to true))))
                    Result.success(json)
                }
            }
        } catch (t: Throwable) {
            val msg = "无法连接音色服务：${t.message ?: t.javaClass.simpleName}"
            Diag.error("voice", "voice.$action.transport", msg, trace = trace, err = Diag.throwableError(t))
            Result.failure(VoiceApiException(0, "network", msg, t))
        }
    }

    suspend fun create(region: Region, apiKey: String, prefix: String, audio: VoiceAudioSource, options: VoiceCreateOptions = VoiceCreateOptions()): Result<VoiceCreateResult> = withContext(Dispatchers.IO) {
        validatePrefix(prefix)?.let { return@withContext Result.failure(IllegalArgumentException(it)) }
        if (apiKey.isBlank()) return@withContext Result.failure(IllegalStateException("请先填写 API Key"))
        val audioValue: String = when (audio) {
            is VoiceAudioSource.Url -> {
                validateUrl(audio.url)?.let { return@withContext Result.failure(IllegalArgumentException(it)) }
                audio.url.trim()
            }
            is VoiceAudioSource.Bytes -> {
                validateBytes(audio.bytes, audio.mime)?.let { return@withContext Result.failure(IllegalArgumentException(it)) }
                val b64 = Base64.getEncoder().encodeToString(audio.bytes)
                "data:${audio.mime};base64,$b64"
            }
        }
        val input = JsonValue.of(
            "target_model" to TARGET_MODEL,
            "prefix" to prefix,
            "audio" to audioValue,
            "language_hints" to listOf(options.languageHint),
            "max_prompt_audio_length" to options.maxPromptAudioLength.coerceIn(3.0, 30.0),
            "enable_preprocess" to options.enablePreprocess,
            "enable_volume_normalization" to if (options.enableVolumeNormalization) "true" else "false",
        )
        call(region, apiKey, "create_voice", input).mapCatching { json ->
            val out = json["output"] ?: throw VoiceApiException(200, "missing_output", "响应缺少 output")
            val id = out["voice_id"]?.string?.takeIf { it.isNotBlank() } ?: throw VoiceApiException(200, "missing_voice_id", "响应缺少 voice_id")
            VoiceCreateResult(id, json["request_id"]?.string, json["usage"]?.get("count")?.int)
        }
    }

    suspend fun query(region: Region, apiKey: String, voiceId: String): Result<VoiceQueryResult> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext Result.failure(IllegalStateException("请先填写 API Key"))
        call(region, apiKey, "query_voice", JsonValue.of("voice_id" to voiceId)).mapCatching { json ->
            val out = json["output"] ?: throw VoiceApiException(200, "missing_output", "响应缺少 output")
            val raw = out["status"]?.string
            VoiceQueryResult(VoiceStatus.of(raw), raw, out["target_model"]?.string, out["resource_link"]?.string, out)
        }
    }

    suspend fun delete(region: Region, apiKey: String, voiceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext Result.failure(IllegalStateException("请先填写 API Key"))
        call(region, apiKey, "delete_voice", JsonValue.of("voice_id" to voiceId)).map { }
    }

    /**
     * Poll query_voice once per second up to [attempts] times. DEPLOYING keeps
     * waiting; OK/UNDEPLOYED finish; running past the cap returns the last
     * DEPLOYING so the user can continue polling later.
     */
    suspend fun poll(
        region: Region,
        apiKey: String,
        voiceId: String,
        attempts: Int = 30,
        intervalMs: Long = 1000L,
        onAttempt: (Int, VoiceQueryResult) -> Unit = { _, _ -> },
    ): Result<VoiceQueryResult> {
        var last: VoiceQueryResult? = null
        for (i in 1..attempts) {
            val r = query(region, apiKey, voiceId).getOrElse { return Result.failure(it) }
            last = r
            onAttempt(i, r)
            when (r.status) {
                VoiceStatus.OK -> return Result.success(r)
                VoiceStatus.UNDEPLOYED -> return Result.success(r)
                VoiceStatus.ERROR -> return Result.failure(VoiceApiException(200, "bad_status", "音色状态异常：${r.rawStatus ?: "未知"}"))
                VoiceStatus.DEPLOYING -> if (i < attempts) delay(intervalMs)
            }
        }
        return Result.success(last ?: VoiceQueryResult(VoiceStatus.DEPLOYING, "DEPLOYING", null, null, JsonValue.Null))
    }
}

class VoiceApiException(val http: Int, val code: String, message: String, cause: Throwable? = null) : Exception(message, cause)
