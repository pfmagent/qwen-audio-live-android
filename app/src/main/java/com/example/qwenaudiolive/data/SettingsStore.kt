// Settings persistence. The API key never enters this JSON: it lives in
// AndroidKeyStore-sealed SharedPreferences (or memory when "仅本次使用").
package com.example.qwenaudiolive.data

import android.content.Context
import com.example.qwenaudiolive.core.protocol.AppConfig
import com.example.qwenaudiolive.core.protocol.Appearance
import com.example.qwenaudiolive.core.protocol.DelegationMode
import com.example.qwenaudiolive.core.protocol.HistoryMessage
import com.example.qwenaudiolive.core.protocol.Presets
import com.example.qwenaudiolive.core.protocol.PromptMode
import com.example.qwenaudiolive.core.protocol.Region
import com.example.qwenaudiolive.core.protocol.SessionUpdateBuilder
import com.example.qwenaudiolive.core.protocol.TransportKind
import com.example.qwenaudiolive.support.Defaults
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.JsonValue
import com.example.qwenaudiolive.support.Keychain
import com.example.qwenaudiolive.support.LogLevel
import com.example.qwenaudiolive.support.Platform
import com.example.qwenaudiolive.support.Redactor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

object AppConfigCodec {
    fun toJson(c: AppConfig): JsonValue = JsonValue.of(
        "v" to 1,
        "region" to c.region.key,
        "transport" to c.transport.key,
        "model_variant" to c.modelVariant,
        "voice" to c.voice,
        "text_only" to c.textOnlyOutput,
        "prompt_mode" to c.promptMode.key,
        "instructions" to c.instructions,
        "delegation" to c.delegation.key,
        "backend_model" to c.backendModel,
        "backend_prompt_mode" to c.backendPromptMode.key,
        "backend_instructions" to c.backendInstructions,
        "front_tools" to c.frontTools.sorted(),
        "backend_tools" to c.backendTools.sorted(),
        "standby" to c.standbyEnabled,
        "idle_timeout_s" to c.idleTimeoutS,
        "vad_threshold" to c.vadThreshold,
        "history" to c.history.map { JsonValue.of("role" to it.role, "text" to it.text) },
        "endpoint_override" to c.endpointOverride,
        "stun_servers" to c.stunServers,
        "aoq_ws_audio" to c.aoqWsAudio,
        "aoq_codec" to c.aoqCodec,
        "aoq_uplink_rate" to c.aoqUplinkRate,
        "aoq_downlink_rate" to c.aoqDownlinkRate,
        "appearance" to c.appearance.key,
        "record_text_logs" to c.recordTextLogs,
        "debug_logs" to c.debugLogs,
        "use_custom_backend_rates" to c.useCustomBackendRates,
        "backend_input_rate" to c.backendInputRate,
        "backend_output_rate" to c.backendOutputRate,
    )

    fun fromJson(v: JsonValue?): AppConfig {
        if (v == null) return AppConfig()
        val d = AppConfig()
        val history = v["history"]?.array.orEmpty().mapNotNull { h ->
            val role = h["role"]?.string ?: return@mapNotNull null
            val text = h["text"]?.string ?: return@mapNotNull null
            if (role == "user" || role == "assistant") HistoryMessage(role, text) else null
        }
        return AppConfig(
            region = Region.of(v["region"]?.string),
            transport = TransportKind.of(v["transport"]?.string),
            modelVariant = v["model_variant"]?.string ?: d.modelVariant,
            voice = v["voice"]?.string ?: d.voice,
            textOnlyOutput = v["text_only"]?.bool ?: d.textOnlyOutput,
            promptMode = PromptMode.of(v["prompt_mode"]?.string),
            instructions = v["instructions"]?.string ?: d.instructions,
            delegation = DelegationMode.of(v["delegation"]?.string),
            backendModel = v["backend_model"]?.string ?: d.backendModel,
            backendPromptMode = PromptMode.of(v["backend_prompt_mode"]?.string),
            backendInstructions = v["backend_instructions"]?.string ?: "",
            frontTools = v["front_tools"]?.array?.mapNotNull { it.string }?.toSet() ?: d.frontTools,
            backendTools = v["backend_tools"]?.array?.mapNotNull { it.string }?.toSet() ?: d.backendTools,
            standbyEnabled = v["standby"]?.bool ?: d.standbyEnabled,
            idleTimeoutS = (v["idle_timeout_s"]?.int ?: d.idleTimeoutS).coerceIn(5, 60),
            vadThreshold = (v["vad_threshold"]?.double ?: d.vadThreshold).coerceIn(0.0, 1.0),
            history = history,
            endpointOverride = v["endpoint_override"]?.string ?: "",
            stunServers = v["stun_servers"]?.array?.mapNotNull { it.string } ?: emptyList(),
            aoqWsAudio = v["aoq_ws_audio"]?.bool ?: false,
            aoqCodec = v["aoq_codec"]?.string ?: "opus",
            aoqUplinkRate = v["aoq_uplink_rate"]?.int ?: 16000,
            aoqDownlinkRate = v["aoq_downlink_rate"]?.int ?: 24000,
            appearance = Appearance.of(v["appearance"]?.string),
            recordTextLogs = v["record_text_logs"]?.bool ?: true,
            debugLogs = v["debug_logs"]?.bool ?: false,
            useCustomBackendRates = v["use_custom_backend_rates"]?.bool ?: false,
            backendInputRate = v["backend_input_rate"]?.double,
            backendOutputRate = v["backend_output_rate"]?.double,
        )
    }
}

class SettingsStore(private val context: Context) {
    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<AppConfig> = _config

    private val _apiKey = MutableStateFlow(loadKey())
    val apiKey: StateFlow<String> = _apiKey
    private val _rememberKey = MutableStateFlow(Defaults.bool(KEY_REMEMBER, true))
    val rememberKey: StateFlow<Boolean> = _rememberKey

    init {
        Diag.recordText = _config.value.recordTextLogs
        Diag.minLevel = if (_config.value.debugLogs) LogLevel.DEBUG else LogLevel.INFO
        Redactor.registerKey(_apiKey.value)
    }

    private fun loadConfig(): AppConfig {
        val raw = Defaults.json(KEY_CONFIG)
        return runCatching { AppConfigCodec.fromJson(raw) }.getOrElse {
            Diag.warn("config", "config.load_failed", "读取配置失败，已使用默认配置：${it.message}")
            AppConfig()
        }
    }

    private fun loadKey(): String = runCatching { Keychain.get(KEY_API) }.getOrNull().orEmpty()

    fun update(transform: (AppConfig) -> AppConfig): AppConfig {
        val next = transform(_config.value)
        _config.value = next
        Defaults.setJson(KEY_CONFIG, AppConfigCodec.toJson(next))
        Diag.recordText = next.recordTextLogs
        Diag.minLevel = if (next.debugLogs) LogLevel.DEBUG else LogLevel.INFO
        return next
    }

    fun applyPreset(key: String) {
        val preset = Presets.all.firstOrNull { it.key == key } ?: return
        update { preset.apply(it) }
        Diag.info("config", "config.preset", "已应用预设：${preset.title}")
    }

    fun reset() {
        update { AppConfig() }
        Diag.info("config", "config.reset", "已恢复默认配置")
    }

    /**
     * [remember] true seals the key in AndroidKeyStore; false keeps it in memory only.
     * Returns false when persisting/removing the sealed key failed; in that case the key
     * stays usable for this run only and the caller must tell the user instead of
     * claiming it was saved.
     */
    fun setKey(raw: String, remember: Boolean = _rememberKey.value): Boolean {
        val key = raw.trim()
        _apiKey.value = key
        var effectiveRemember = remember
        var persisted = true
        if (remember && key.isNotEmpty()) {
            persisted = runCatching { Keychain.set(key, KEY_API) }.onFailure {
                Diag.error("config", "config.key_store_failed", "保存 API Key 到 AndroidKeyStore 失败：${it.message ?: it.javaClass.simpleName}", err = Diag.throwableError(it))
            }.isSuccess
            if (!persisted) {
                // Never leave an older sealed key behind to be silently loaded next launch.
                runCatching { Keychain.remove(KEY_API) }
                effectiveRemember = false
            }
        } else if (!remember) {
            runCatching { Keychain.remove(KEY_API) }.onFailure {
                persisted = false
                Diag.error("config", "config.key_store_clear_failed", "移除本机加密保存的 API Key 失败：${it.message ?: it.javaClass.simpleName}", err = Diag.throwableError(it))
            }
        }
        if (!persisted) {
            _rememberKey.value = false
            Defaults.set(KEY_REMEMBER, false)
        } else {
            _rememberKey.value = effectiveRemember
            Defaults.set(KEY_REMEMBER, effectiveRemember)
        }
        Redactor.registerKey(key)
        val msg = when {
            key.isEmpty() -> if (persisted) "已清除 API Key" else "已清除内存中的 API Key（本机加密存储移除失败）"
            persisted -> "已更新 API Key（${if (effectiveRemember) "加密保存" else "仅本次使用"}）"
            else -> "已更新 API Key（仅本次内存生效，持久化失败）"
        }
        Diag.info("config", "config.key_changed", msg, data = JsonValue.of("chars" to key.length, "remember" to effectiveRemember, "persisted" to persisted))
        return persisted
    }

    fun clearKey() = setKey("")

    fun configForDiagnostics(): JsonValue {
        val c = _config.value
        val base = SessionUpdateBuilder.summary(c)
        return base.merging(
            JsonValue.of(
                "appearance" to c.appearance.key,
                "record_text_logs" to c.recordTextLogs,
                "debug_logs" to c.debugLogs,
                "has_api_key" to _apiKey.value.isNotBlank(),
                "remember_key" to _rememberKey.value,
                "ws_url" to Redactor.safeUrl(runCatching { com.example.qwenaudiolive.core.protocol.Endpoints.liveWsUrl(c) }.getOrDefault("")),
                "voice_clone_url" to com.example.qwenaudiolive.core.protocol.Endpoints.voiceCloneUrl(c.region),
                "backend_rates_override" to c.useCustomBackendRates,
                "backend_input_rate" to c.backendInputRate,
                "backend_output_rate" to c.backendOutputRate,
                "prompt_chars" to c.instructions.length,
                "backend_prompt_chars" to c.backendInstructions.length,
            )
        )
    }

    companion object {
        private const val KEY_CONFIG = "config.v1"
        private const val KEY_API = "qwen.apiKey"
        private const val KEY_REMEMBER = "qwen.apiKey.remember"
    }
}
