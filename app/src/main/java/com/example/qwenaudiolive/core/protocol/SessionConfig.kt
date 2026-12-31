// Session configuration, history validation, prompt presets and first-update
// construction. Pure Kotlin so every wire-level invariant is JVM-testable.
package com.example.qwenaudiolive.core.protocol

import com.example.qwenaudiolive.core.tools.DemoTools
import com.example.qwenaudiolive.support.JsonValue
import java.net.URI
import java.util.Locale

enum class Region(
    val key: String,
    val label: String,
    val host: String,
    val activeRatePerSec: Double,
    val pausedRatePerSec: Double,
) {
    BEIJING("beijing", "北京（华北2）", "cn-beijing.maas.qianwenaiapi.com", 0.003, 0.0015),
    SINGAPORE("singapore", "新加坡", "ap-southeast-1.maas.qianwenaiapi.com", 0.004740, 0.002370);

    /** Default backend-token list prices in CNY per million input/output tokens. */
    val builtInBackendRates: Map<String, Pair<Double, Double>>
        get() = when (this) {
            BEIJING -> mapOf("qwen4-max" to (10.0 to 30.0), "qwen3.8-flash" to (0.8 to 2.7))
            // 新加坡采用文档“国际”部署口径，与 4-live/qwen4-max 的取价口径一致。
            SINGAPORE -> mapOf("qwen4-max" to (10.938 to 32.813), "qwen3.8-flash" to (1.094 to 3.427))
        }

    companion object {
        fun of(key: String?): Region = entries.firstOrNull { it.key == key } ?: BEIJING
    }
}

enum class TransportKind(val key: String, val label: String) {
    WEBSOCKET("websocket", "WebSocket"),
    WEBRTC("rtc", "WebRTC"),
    AOQ("aoq", "AOQ"),
    DEMO("demo", "离线演示");

    companion object {
        fun of(key: String?): TransportKind = entries.firstOrNull { it.key == key } ?: WEBSOCKET
    }
}

enum class DelegationMode(val key: String, val label: String, val hint: String) {
    NONE("none", "关闭委派", "前台直接对话；仍可使用前台函数"),
    CLIENT("client", "Client 应用执行", "App 执行业务任务并用 commentary 回传结果"),
    RESPONSES("responses", "Responses 后台模型", "平台调用后台模型，App 执行后台自定义函数");

    companion object {
        fun of(key: String?): DelegationMode = entries.firstOrNull { it.key == key } ?: NONE
    }
}

enum class PromptMode(val key: String, val label: String) {
    DEFAULT("default", "服务默认"),
    CUSTOM("custom", "自定义"),
    CLEAR("clear", "清空");

    companion object {
        fun of(key: String?): PromptMode = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

enum class Appearance(val key: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色"),
    DARK("dark", "深色");

    companion object {
        fun of(key: String?): Appearance = entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

data class SystemVoice(val id: String, val name: String, val style: String)

object Voices {
    val all: List<SystemVoice> = listOf(
        SystemVoice("zhixia", "知夏", "亲切坦率、自然幽默（默认）"),
        SystemVoice("yunshu", "云舒", "从容知性、理性清晰"),
        SystemVoice("xiaoman", "小满", "明亮热情、开朗真诚"),
        SystemVoice("wanfeng", "晚风", "温柔体贴、耐心周到"),
        SystemVoice("qingyou", "青柚", "清爽坦率、条理清晰"),
        SystemVoice("poxiao", "破晓", "积极果敢、干脆利落"),
        SystemVoice("maiya", "麦芽", "好奇俏皮、幽默风趣"),
        SystemVoice("wulong", "乌龙", "老练诙谐、幽默从容"),
        SystemVoice("xuesong", "雪松", "沉稳笃定、温和包容"),
        SystemVoice("tinglan", "听澜", "善于倾听、细腻共情"),
        SystemVoice("xiyu", "溪语", "深入浅出、接话自然"),
        SystemVoice("nanchuan", "南川", "贴近生活、表达清晰"),
    )

    val byId: Map<String, SystemVoice> = all.associateBy { it.id }
    const val DEFAULT = "zhixia"

    fun display(id: String): String = byId[id]?.let { "${it.name}（${it.id}）" } ?: "克隆音色（$id）"

    /** All 12 documented voices are only documented for `session.model=beta`. */
    fun allowedOnAlpha(id: String): Boolean = byId[id] == null || id == DEFAULT
}

data class HistoryMessage(val role: String, val text: String) {
    val isUser: Boolean get() = role == "user"
    val isAssistant: Boolean get() = role == "assistant"
}

data class AppConfig(
    val region: Region = Region.BEIJING,
    val transport: TransportKind = TransportKind.WEBSOCKET,
    val modelVariant: String = "beta",
    val voice: String = Voices.DEFAULT,
    val textOnlyOutput: Boolean = false,
    val promptMode: PromptMode = PromptMode.CUSTOM,
    val instructions: String = Prompts.NONE_TUTOR,
    val delegation: DelegationMode = DelegationMode.NONE,
    val backendModel: String = "qwen4-max",
    val backendPromptMode: PromptMode = PromptMode.DEFAULT,
    val backendInstructions: String = "",
    val frontTools: Set<String> = emptySet(),
    val backendTools: Set<String> = emptySet(),
    val standbyEnabled: Boolean = false,
    val idleTimeoutS: Int = 10,
    val vadThreshold: Double = 0.5,
    val history: List<HistoryMessage> = emptyList(),
    val endpointOverride: String = "",
    val stunServers: List<String> = emptyList(),
    val aoqWsAudio: Boolean = false,
    val aoqCodec: String = "opus",
    val aoqUplinkRate: Int = 16000,
    val aoqDownlinkRate: Int = 24000,
    val appearance: Appearance = Appearance.SYSTEM,
    val recordTextLogs: Boolean = true,
    val debugLogs: Boolean = false,
    val useCustomBackendRates: Boolean = false,
    val backendInputRate: Double? = null,
    val backendOutputRate: Double? = null,
) {
    val modelService: String get() = "qwen-audio-4-live"
    val outputModalities: List<String> get() = if (textOnlyOutput) listOf("text") else listOf("text", "audio")
}

data class ConfigValidation(val errors: List<String>, val warnings: List<String>) {
    val ok: Boolean get() = errors.isEmpty()
    fun requireOk(): ConfigValidation {
        if (errors.isNotEmpty()) throw IllegalArgumentException(errors.joinToString("；"))
        return this
    }
}

object Prompts {
    const val NONE_TUTOR = "你是口算陪练。用简短的中文回答，数数时逐个读出数字。听不清时请用户重复，不猜测题目。"
    const val NONE_ASSISTANT = "你是简洁、自然的中文语音助手。遇到查询时间、设备信息、库存或计算时，优先调用已提供的前台函数；拿到结果后用一两句话播报，不要编造工具未返回的数据。"

    const val CLIENT_STOCK = """你是「示例门店」的语音助手，用简洁自然的中文与用户交流。

## Delegation Policy
Delegate to the backend when:
- 用户要查询、修改或取消门店库存、补货、订单等业务任务时，必须把事情交给应用处理（SpawnBackendAgent），不要自己编造库存或直接作答。
- 用户补充条件、询问任务进度或要求取消时，也交给应用处理。
Do not delegate to the backend when:
- 寒暄、闲聊、解释概念、复述结果、询问怎么使用等简单请求，直接回答。
- 用户只问了当前时间、手机型号等小问题，可使用前台函数直接回答。

收到应用的进度回执时不要当成最终结果；收到结果后用一句自然的话播报；若应用追问条件，请原样、简短地向用户提问。"""

    const val RESPONSES_FRONT = """你是「示例门店」与计算助手，用简洁自然的中文与用户交流。

## Delegation Policy
Delegate to the backend when:
- 用户需要计算金额、折扣、总价，或需要查询示例门店库存、汇总多件商品时，交给后台模型处理（SpawnBackendAgent），不要凭猜测给出数字。
- 用户补充或修改计算/查询条件时，继续交给后台处理。
Do not delegate to the backend when:
- 寒暄、闲聊、复述结果、解释概念、询问怎么使用等简单请求，直接回答。
- 缺少条件时，先用一句话向用户确认缺失项；条件齐全后再委派。

收到后台结果后，用一句自然的话播报，保留金额、币种或库存数量；不要重复后台的完整推理过程。"""

    const val RESPONSES_BACKEND = """你负责完成前台委派的任务。严格依据工具返回的真实结果作答；缺少必要信息时只追问缺失项，不要猜测。

- 计算金额/折扣时调用 calculate，必要时可先调用 lookup_stock 获取单价类演示数据；演示库存只来自 lookup_stock。
- 查询库存时调用 lookup_stock；用户指定颜色就传 color，未指定则汇总全部颜色。
- 工具结果不足以回答时，说明缺少什么，不要编造库存或价格。
- 若平台提供 request_user_input，并且确实缺少无法从上下文推断的必要条件，可单独调用它；不要与业务工具同时调用。
- 不要重新索要上下文中已经给出的条件，不要重复已经完成的查询。
- 最终结论简洁明确：金额保留两位小数并注明人民币；库存写明商品、颜色与数量。
- 输出纯文本，不要使用 Markdown 标记（如 **、列表符号或代码块），因为结果可能被直接朗读。"""

    const val TOOL_FIRST = NONE_ASSISTANT
}

object Presets {
    data class Preset(val key: String, val title: String, val subtitle: String, val apply: (AppConfig) -> AppConfig)

    val all: List<Preset> = listOf(
        Preset("quick", "快速开始", "关闭委派 + 口算陪练人设") { base ->
            base.copy(
                delegation = DelegationMode.NONE,
                promptMode = PromptMode.CUSTOM,
                instructions = Prompts.NONE_TUTOR,
                frontTools = emptySet(),
                backendTools = emptySet(),
                backendPromptMode = PromptMode.DEFAULT,
                backendInstructions = "",
                modelVariant = "beta",
                voice = Voices.DEFAULT,
            )
        },
        Preset("tools", "前台工具", "none + 时间/设备/库存/计算函数") { base ->
            base.copy(
                delegation = DelegationMode.NONE,
                promptMode = PromptMode.CUSTOM,
                instructions = Prompts.NONE_ASSISTANT,
                frontTools = setOf(DemoTools.GET_CURRENT_TIME, DemoTools.GET_DEVICE_INFO, DemoTools.LOOKUP_STOCK, DemoTools.CALCULATE),
                backendTools = emptySet(),
                backendPromptMode = PromptMode.DEFAULT,
                backendInstructions = "",
            )
        },
        Preset("client", "库存 Client", "应用执行业务任务，支持改条件/查进度/取消") { base ->
            base.copy(
                delegation = DelegationMode.CLIENT,
                promptMode = PromptMode.CUSTOM,
                instructions = Prompts.CLIENT_STOCK,
                frontTools = setOf(DemoTools.GET_CURRENT_TIME, DemoTools.GET_DEVICE_INFO),
                backendTools = emptySet(),
                backendPromptMode = PromptMode.DEFAULT,
                backendInstructions = "",
            )
        },
        Preset("responses", "计算器 Responses", "qwen4-max 后台 + 库存/计算工具") { base ->
            base.copy(
                delegation = DelegationMode.RESPONSES,
                promptMode = PromptMode.CUSTOM,
                instructions = Prompts.RESPONSES_FRONT,
                backendModel = "qwen4-max",
                backendPromptMode = PromptMode.CUSTOM,
                backendInstructions = Prompts.RESPONSES_BACKEND,
                frontTools = setOf(DemoTools.GET_CURRENT_TIME, DemoTools.GET_DEVICE_INFO),
                backendTools = setOf(DemoTools.CALCULATE, DemoTools.LOOKUP_STOCK),
            )
        },
    )
}

object HistoryValidator {
    const val MAX_ITEMS = 128
    const val MAX_BYTES = 1024 * 1024

    fun validate(list: List<HistoryMessage>): List<String> {
        val errors = ArrayList<String>()
        if (list.size > MAX_ITEMS) errors.add("历史消息最多 ${MAX_ITEMS} 条，当前 ${list.size} 条")
        list.forEachIndexed { i, m ->
            when (m.role) {
                "user", "assistant" -> Unit
                else -> errors.add("第 ${i + 1} 条历史消息角色无效：${m.role}")
            }
            if (m.text.isBlank()) errors.add("第 ${i + 1} 条历史消息内容为空")
        }
        if (errors.isEmpty()) {
            val json = build(list)
            val bytes = json.text.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_BYTES) errors.add("历史消息序列化后约 ${bytes / 1024} KiB，超过 1 MiB 上限")
        }
        return errors
    }

    fun build(list: List<HistoryMessage>): JsonValue = JsonValue.Arr(list.map { m ->
        JsonValue.of(
            "type" to "message",
            "role" to m.role,
            "content" to listOf(
                JsonValue.of(
                    "type" to if (m.isUser) "input_text" else "output_text",
                    "text" to m.text,
                )
            ),
        )
    })
}

object Endpoints {
    const val LIVE_SERVICE_MODEL = "qwen-audio-4-live"
    const val LIVE_PATH = "/api-ws/v1/live"

    fun liveWsUrl(config: AppConfig): String {
        val raw = config.endpointOverride.trim()
        if (raw.isEmpty()) {
            return "wss://${config.region.host}$LIVE_PATH?model=$LIVE_SERVICE_MODEL"
        }
        val uri = URI(raw)
        require(uri.scheme == "wss") { "自定义服务地址必须使用 wss://" }
        require(!uri.host.isNullOrBlank()) { "自定义服务地址缺少主机名" }
        require(uri.userInfo.isNullOrBlank()) { "自定义服务地址不能内嵌用户名或密码" }
        require(uri.port in -1..65535) { "自定义服务地址端口需在 1–65535 之间" }
        val pairs = LinkedHashMap<String, String>()
        (uri.rawQuery ?: "").split("&").filter { it.isNotBlank() }.forEach { part ->
            val k = part.substringBefore("=").trim()
            if (k.isNotEmpty() && k != "model") pairs[k] = part.substringAfter("=", "")
        }
        pairs["model"] = LIVE_SERVICE_MODEL
        val query = pairs.entries.joinToString("&") { (k, v) -> if (v.isEmpty()) k else "$k=$v" }
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val path = uri.rawPath?.takeIf { it.isNotBlank() } ?: LIVE_PATH
        return "wss://${uri.host}$port$path?$query"
    }

    fun voiceCloneUrl(region: Region): String = "https://${region.host}/api/v1/services/audio/tts/customization"

    fun httpBase(region: Region): String = "https://${region.host}"

    fun validateOverride(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        return try {
            val u = URI(s)
            when {
                u.scheme != "wss" -> "自定义地址必须为 wss://"
                u.host.isNullOrBlank() -> "自定义地址缺少主机名"
                !u.userInfo.isNullOrBlank() -> "自定义地址不能包含用户名/密码"
                u.port !in -1..65535 -> "自定义地址端口需在 1–65535 之间"
                else -> null
            }
        } catch (_: Throwable) {
            "自定义地址格式无效"
        }
    }
}

object SessionUpdateBuilder {
    fun validate(
        config: AppConfig,
        hasApiKey: Boolean,
        aoqSupported: Boolean,
        endpointOk: Boolean = true,
        abiLabel: String = "",
    ): ConfigValidation {
        val errors = ArrayList<String>()
        val warnings = ArrayList<String>()
        if (config.transport != TransportKind.DEMO && !hasApiKey) errors.add("请先填写 API Key，或选择“离线演示”")
        if (!endpointOk) errors.add("自定义服务地址无效，需为无内嵌凭据的 wss:// 地址")
        if (config.modelVariant !in setOf("beta", "alpha")) errors.add("session.model 只能是 beta 或 alpha")
        if (config.voice.isBlank()) errors.add("音色不能为空")
        if (config.modelVariant == "alpha" && !Voices.allowedOnAlpha(config.voice)) {
            warnings.add("alpha 模型未文档化支持全部 12 个系统音色，建议使用 beta 或知夏")
        }
        when (config.delegation) {
            DelegationMode.RESPONSES -> {
                if (config.backendModel.isBlank()) errors.add("Responses 模式必须填写后台模型，例如 qwen4-max")
                if (config.backendTools.any { it == "request_user_input" }) errors.add("request_user_input 由平台提供，不能重复声明")
            }
            else -> Unit
        }
        if (config.delegation != DelegationMode.RESPONSES && config.backendTools.isNotEmpty()) {
            warnings.add("只有 Responses 模式会使用后台工具")
        }
        config.frontTools.forEach { name ->
            if (DemoTools.spec(name)?.front != true) errors.add("未知或不支持的前台工具：$name")
        }
        config.backendTools.forEach { name ->
            if (DemoTools.spec(name)?.backend != true) errors.add("未知或不支持的后台工具：$name")
        }
        if (config.standbyEnabled) {
            if (config.idleTimeoutS !in 5..60) errors.add("待机超时需为 5–60 秒的整数")
            if (config.vadThreshold !in 0.0..1.0) errors.add("语音唤醒阈值需在 0–1 之间")
        }
        errors += HistoryValidator.validate(config.history)
        if (config.transport == TransportKind.AOQ && !aoqSupported) {
            val abis = abiLabel.ifBlank { "当前设备" }
            errors.add("AOQ 原生库仅支持 armeabi-v7a/arm64-v8a，$abis 不可用；请改用真机或 WebSocket")
        }
        config.stunServers.filter { it.isNotBlank() }.forEach { s ->
            if (!s.startsWith("stun:") && !s.startsWith("stun://")) {
                errors.add("ICE 服务器格式无效：$s（当前仅支持 stun: 地址）")
            }
        }
        if (config.delegation == DelegationMode.NONE && config.promptMode == PromptMode.DEFAULT) {
            warnings.add("none 模式省略前台提示词不会加载默认人设；建议使用口算陪练或前台工具预设")
        }
        if (config.delegation != DelegationMode.NONE && config.promptMode == PromptMode.CUSTOM &&
            !config.instructions.contains("Delegation Policy", ignoreCase = true)
        ) {
            warnings.add("自定义前台提示词会替换内置委派规则；建议保留 Delegation Policy 段落或使用预设")
        }
        if (config.standbyEnabled && config.transport == TransportKind.DEMO) {
            warnings.add("离线演示仅模拟待机状态，不产生真实计费")
        }
        return ConfigValidation(errors, warnings)
    }

    /** Full first session.update. For RTC/AOQ [transportExtra] is merged into session.transport. */
    fun firstUpdate(config: AppConfig, transportExtra: JsonValue? = null): JsonValue {
        val session = LinkedHashMap<String, JsonValue>()
        session["model"] = JsonValue.Str(config.modelVariant)
        session["modalities"] = JsonValue.Arr(config.outputModalities.map { JsonValue.Str(it) })
        session["voice"] = JsonValue.Str(config.voice)
        when (config.promptMode) {
            PromptMode.DEFAULT -> Unit
            PromptMode.CUSTOM -> session["instructions"] = JsonValue.Str(config.instructions)
            PromptMode.CLEAR -> session["instructions"] = JsonValue.Str("")
        }
        val front = DemoTools.frontSchemas(config.frontTools.sorted())
        if (front.isNotEmpty()) session["tools"] = JsonValue.Arr(front)
        session["delegation"] = delegationObject(config)
        if (config.standbyEnabled) {
            session["idle_timeout_s"] = JsonValue.Num(config.idleTimeoutS.toDouble())
            session["wake_policy"] = JsonValue.of(
                "type" to "speech",
                "vad_threshold" to config.vadThreshold,
            )
        }
        if (config.history.isNotEmpty()) session["input"] = HistoryValidator.build(config.history)
        transportExtra?.let { session["transport"] = it }
        return JsonValue.of("type" to "session.update", "session" to JsonValue.Obj(session))
    }

    /** Later voice-only update: every other field is preserved by the server. */
    fun voiceUpdate(voice: String): JsonValue = JsonValue.of(
        "type" to "session.update",
        "session" to JsonValue.of("voice" to voice),
    )

    fun delegationObject(config: AppConfig): JsonValue = when (config.delegation) {
        DelegationMode.NONE -> JsonValue.of("type" to "none")
        DelegationMode.CLIENT -> JsonValue.of("type" to "client")
        DelegationMode.RESPONSES -> {
            val resp = LinkedHashMap<String, JsonValue>()
            resp["model"] = JsonValue.Str(config.backendModel.trim())
            when (config.backendPromptMode) {
                PromptMode.DEFAULT -> Unit
                PromptMode.CUSTOM -> resp["instructions"] = JsonValue.Str(config.backendInstructions)
                PromptMode.CLEAR -> resp["instructions"] = JsonValue.Str("")
            }
            val tools = DemoTools.backendSchemas(config.backendTools.sorted())
            if (tools.isNotEmpty()) resp["tools"] = JsonValue.Arr(tools)
            JsonValue.of(
                "type" to "responses",
                "responses" to JsonValue.Obj(resp),
            )
        }
    }

    /** A short human-readable summary of the config for the diagnostic bundle/logs. */
    fun summary(config: AppConfig): JsonValue = JsonValue.of(
        "region" to config.region.key,
        "transport" to config.transport.key,
        "model" to "qwen-audio-4-live",
        "session_model" to config.modelVariant,
        "voice" to config.voice,
        "modalities" to config.outputModalities,
        "delegation" to config.delegation.key,
        "backend_model" to (if (config.delegation == DelegationMode.RESPONSES) config.backendModel else null),
        "front_tools" to config.frontTools.sorted(),
        "backend_tools" to config.backendTools.sorted(),
        "prompt_mode" to config.promptMode.key,
        "backend_prompt_mode" to config.backendPromptMode.key,
        "standby" to config.standbyEnabled,
        "idle_timeout_s" to (if (config.standbyEnabled) config.idleTimeoutS else null),
        "vad_threshold" to (if (config.standbyEnabled) config.vadThreshold else null),
        "history_count" to config.history.size,
        "endpoint_override" to (config.endpointOverride.takeIf { it.isNotBlank() }?.let { com.example.qwenaudiolive.support.Redactor.safeUrl(it) }),
        "text_only" to config.textOnlyOutput,
    )

    fun normalizedBackendModel(config: AppConfig): String = config.backendModel.trim().lowercase(Locale.ROOT)
}
