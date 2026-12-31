@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.example.qwenaudiolive.ui.live

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.qwenaudiolive.AppGraph
import com.example.qwenaudiolive.core.protocol.AppConfig
import com.example.qwenaudiolive.core.protocol.DelegationMode
import com.example.qwenaudiolive.core.protocol.Endpoints
import com.example.qwenaudiolive.core.protocol.HistoryMessage
import com.example.qwenaudiolive.core.protocol.HistoryValidator
import com.example.qwenaudiolive.core.protocol.Presets
import com.example.qwenaudiolive.core.protocol.Prompts
import com.example.qwenaudiolive.core.protocol.PromptMode
import com.example.qwenaudiolive.core.protocol.Region
import com.example.qwenaudiolive.core.protocol.TransportKind
import com.example.qwenaudiolive.core.protocol.Voices
import com.example.qwenaudiolive.core.session.LiveUiState
import com.example.qwenaudiolive.core.tools.DemoTools
import com.example.qwenaudiolive.data.VoiceStatus
import com.example.qwenaudiolive.design.IosFont
import com.example.qwenaudiolive.design.Theme
import com.example.qwenaudiolive.support.Platform
import com.example.qwenaudiolive.ui.theme.*

@Composable
fun ConfigSheet(graph: AppGraph, state: LiveUiState, onDismiss: () -> Unit) {
    val settings = graph.settings
    val config by settings.config.collectAsState()
    val savedKey by settings.apiKey.collectAsState()
    val remember by settings.rememberKey.collectAsState()
    val cloned by graph.voices.records.collectAsState()
    var keyDraft by remember { mutableStateOf(savedKey) }
    var showKey by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
    var showSchemas by remember { mutableStateOf(false) }
    var keyNotice by remember { mutableStateOf<String?>(null) }
    var voiceNotice by remember { mutableStateOf<String?>(null) }
    var stunDraft by remember { mutableStateOf(config.stunServers.joinToString("\n")) }

    fun saveKey() {
        val v = keyDraft.trim()
        if (v != savedKey) {
            val ok = settings.setKey(v, remember)
            keyNotice = if (ok) null else "未能加密保存到本机：Key 仅在本次运行生效，请检查系统密钥环后重试。"
        }
    }
    fun update(transform: (AppConfig) -> AppConfig) {
        settings.update(transform)
    }
    fun close() {
        saveKey()
        onDismiss()
    }
    val active = state.active
    val historyErrors = remember(config.history) { HistoryValidator.validate(config.history) }
    val historyBytes = remember(config.history) { HistoryValidator.build(config.history).text.toByteArray(Charsets.UTF_8).size }
    val endpointError = remember(config.endpointOverride) { Endpoints.validateOverride(config.endpointOverride) }

    QSheet("会话配置", onDismiss = { close() }) {
        LazyColumn(
            Modifier.fillMaxWidth().fillMaxHeight(0.92f).imePadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (active) {
                item("active_note") {
                    CardBox(color = Color(0xFFFFF4D6), edge = Color(0xFFF0D9A8), padding = 10.dp) {
                        T("会话进行中：除音色外的修改会在下次连接生效；真实会话切换音色会保存为下次连接使用（离线演示可即时切换）。", IosFont.caption, Color(0xFF6B4B00))
                    }
                }
            }
            item("presets") {
                SectionHeader("预设", trailing = "一键填充提示词/委派/工具")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (p in Presets.all) {
                        QButton(p.title, { settings.applyPreset(p.key) }, primary = false, compact = true)
                    }
                }
                T("预设不会改动地域、传输、Key、待机与历史。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 4.dp))
            }

            item("connection_head") { SectionHeader("连接与鉴权") }
            item("connection") {
                CardBox {
                    T("地域与接入点", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                    Spacer(Modifier.height(6.dp))
                    ChoiceChips(Region.entries.map { it.key to it.label }, config.region.key, { k -> update { it.copy(region = Region.of(k), endpointOverride = "") } })
                    val shownWs = remember(config.region, config.endpointOverride) {
                        runCatching { Endpoints.liveWsUrl(config) }.getOrElse { config.endpointOverride.ifBlank { "wss://${config.region.host}/api-ws/v1/live?model=${Endpoints.LIVE_SERVICE_MODEL}" } }
                    }
                    T(shownWs, IosFont.caption2.copy(fontFamily = com.example.qwenaudiolive.design.Mono), Theme.Text.secondary, Modifier.padding(top = 6.dp))
                    if (config.endpointOverride.isNotBlank()) {
                        T("当前使用自定义 WSS 地址（覆盖地域默认地址）；切换地域会清空自定义地址。", IosFont.caption2, Color(0xFF8A6100), Modifier.padding(top = 3.dp))
                    }
                    Spacer(Modifier.height(12.dp))
                    T("传输", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                    Spacer(Modifier.height(6.dp))
                    ChoiceChips(
                        TransportKind.entries.map { it.key to it.label },
                        config.transport.key,
                        { k -> update { it.copy(transport = TransportKind.of(k)) } },
                    )
                    val aoqOk = Platform.hasArmAbi
                    T(
                        when (config.transport) {
                            TransportKind.WEBSOCKET -> "纯 WebSocket：控制与 16k/24k PCM 音频同连接；支持仅文字静音帧回退。"
                            TransportKind.WEBRTC -> "WebRTC：Offer 经控制 WebSocket 交换；需要麦克风权限，NAT 严格时请配置 STUN。"
                            TransportKind.AOQ -> if (aoqOk) "AOQ：控制 WS 获取临时凭证后连接 Relay；凭证不落日志。" else "AOQ 原生库仅支持 armeabi-v7a/arm64-v8a；当前设备（${Platform.abis.joinToString("/")}）不可用。"
                            TransportKind.DEMO -> "离线演示：本地脚本模拟事件，不联网、不产生费用、不计入用量账本。"
                        },
                        IosFont.caption, if (config.transport == TransportKind.AOQ && !aoqOk) Theme.P.destructive.value else Theme.Text.secondary,
                        Modifier.padding(top = 6.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    T("API Key", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                    Spacer(Modifier.height(6.dp))
                    QTextField(
                        value = keyDraft, onValueChange = { keyDraft = it },
                        placeholder = "sk-…（仅本地保存，不写入日志与诊断包）",
                        password = !showKey, singleLine = true,
                    )
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QButton("保存 Key", { saveKey() }, compact = true, enabled = keyDraft.trim() != savedKey)
                        QButton(if (showKey) "隐藏" else "显示", { showKey = !showKey }, primary = false, compact = true)
                        QButton("清除", { keyDraft = ""; settings.clearKey() }, primary = false, compact = true, enabled = savedKey.isNotEmpty() || keyDraft.isNotEmpty())
                        Spacer(Modifier.weight(1f))
                        Pill(if (savedKey.isNotBlank()) "已配置" else "未配置", if (savedKey.isNotBlank()) Color(0xFF3F8F72) else Color(0xFFAE7D53))
                    }
                    SettingSwitchRow("加密保存到本机", "关闭则仅本次使用；开启使用 AndroidKeyStore AES-GCM", remember, { r ->
                        val ok = settings.setKey(keyDraft.ifBlank { savedKey }, r)
                        keyNotice = if (ok) null else "未能加密保存到本机：Key 仅在本次运行生效，请检查系统密钥环后重试。"
                    })
                    keyNotice?.let { T(it, IosFont.caption, Color(0xFF8A2E28), Modifier.padding(top = 4.dp)) }
                    T("示例应用直接使用用户输入的 Key；正式产品应放在服务端代理或临时 Key 之后，不要把长期 Key 打进 APK。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 2.dp))
                }
            }

            item("model_head") { SectionHeader("模型与音色") }
            item("model") {
                CardBox {
                    T("会话模型（session.model）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                    Spacer(Modifier.height(6.dp))
                    ChoiceChips(listOf("beta" to "beta（默认，12 音色/待机）", "alpha" to "alpha（实验）"), config.modelVariant, { k -> update { it.copy(modelVariant = k) } })
                    if (config.modelVariant == "alpha") T("alpha 未文档化支持全部 12 个系统音色与待机，建议仅用于对比测试。", IosFont.caption, Color(0xFF8A6100), Modifier.padding(top = 5.dp))
                    Spacer(Modifier.height(12.dp))
                    T("输出模态（modalities）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                    Spacer(Modifier.height(6.dp))
                    ChoiceChips(listOf("full" to "语音 + 字幕", "text" to "仅文字（不播报）"), if (config.textOnlyOutput) "text" else "full", { k -> update { it.copy(textOnlyOutput = k == "text") } })
                    Spacer(Modifier.height(12.dp))
                    T("音色（session.voice）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                    val current = if (state.active) state.voice.ifBlank { config.voice } else config.voice
                    val voiceOptions = ArrayList<Pair<String, String>>()
                    for (v in Voices.all) voiceOptions.add(v.id to "${v.name} · ${v.style.take(8)}")
                    for (v in cloned.filter { it.status == VoiceStatus.OK }) voiceOptions.add(v.id to "克隆 ${v.prefix}（${v.region.label}）")
                    ChoiceChips(voiceOptions, current, { id ->
                        if (state.active) {
                            val hot = graph.live.switchVoice(id)
                            voiceNotice = if (hot) "正在切换音色到 ${Voices.display(id)}，等待服务端确认…" else "当前会话保持 ${Voices.display(state.voice)}；已为下次连接保存 ${Voices.display(id)}，结束会话后重连生效。"
                        } else {
                            update { it.copy(voice = id) }
                            voiceNotice = null
                        }
                    })
                    val selected = Voices.byId[current]
                    T(
                        when {
                            state.pendingVoice != null -> "正在切换音色为 ${Voices.display(state.pendingVoice!!)}，等待 session.updated 确认…"
                            selected != null -> "${selected.name}：${selected.style}"
                            else -> "克隆音色 ${current}（需与创建时的地域/业务空间一致；状态必须为 OK）"
                        },
                        IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 6.dp),
                    )
                    voiceNotice?.let { T(it, IosFont.caption, Color(0xFF8A6100), Modifier.padding(top = 3.dp)) }
                    if (config.voice.startsWith("qwen-audio-4-live-") || cloned.any { it.id == config.voice }) {
                        val rec = cloned.firstOrNull { it.id == config.voice }
                        if (rec != null && rec.region != config.region) T("该克隆音色创建于 ${rec.region.label}，当前地域为 ${config.region.label}；请切换地域或在同地域重连。", IosFont.caption, Color(0xFF8A6100), Modifier.padding(top = 4.dp))
                    }
                }
            }

            item("delegation_head") { SectionHeader("提示词、委派与工具") }
            item("delegation") {
                CardBox {
                    T("委派模式（session.delegation.type）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                    Spacer(Modifier.height(6.dp))
                    ChoiceChips(DelegationMode.entries.map { it.key to it.label }, config.delegation.key, { k -> update { it.copy(delegation = DelegationMode.of(k)) } })
                    T(config.delegation.hint, IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 5.dp))
                    Spacer(Modifier.height(12.dp))

                    T("前台提示词（instructions）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                    Spacer(Modifier.height(6.dp))
                    SegmentedPicker(PromptMode.entries.map { it.key to it.label }, config.promptMode.key, { k -> update { it.copy(promptMode = PromptMode.of(k)) } })
                    when (config.promptMode) {
                        PromptMode.DEFAULT -> T(
                            if (config.delegation == DelegationMode.NONE) "none 模式首次配置省略 instructions 时不会加载默认人设；建议自定义或使用预设。" else "省略前台提示词：服务端加载内置人设 + 委派判断规则。",
                            IosFont.caption, if (config.delegation == DelegationMode.NONE) Color(0xFF8A6100) else Theme.Text.secondary, Modifier.padding(top = 6.dp),
                        )
                        PromptMode.CLEAR -> T("将发送 instructions:\"\"，清空前台基础提示词；Client/Responses 的默认委派规则也会被清空。", IosFont.caption, Color(0xFF8A6100), Modifier.padding(top = 6.dp))
                        PromptMode.CUSTOM -> {
                            Spacer(Modifier.height(6.dp))
                            QTextField(config.instructions, { v -> update { it.copy(instructions = v) } }, singleLine = false, minLines = 5, placeholder = "前台人设与交互规则…")
                            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (config.delegation == DelegationMode.CLIENT) QButton("填入 Client 示例", { update { it.copy(instructions = Prompts.CLIENT_STOCK) } }, primary = false, compact = true)
                                if (config.delegation == DelegationMode.RESPONSES) QButton("填入 Responses 示例", { update { it.copy(instructions = Prompts.RESPONSES_FRONT) } }, primary = false, compact = true)
                                if (config.delegation == DelegationMode.NONE) QButton("填入口算陪练", { update { it.copy(instructions = Prompts.NONE_TUTOR) } }, primary = false, compact = true)
                            }
                            if (config.delegation != DelegationMode.NONE && !config.instructions.contains("Delegation Policy", ignoreCase = true)) {
                                T("自定义提示词会替换内置“人设 + 委派规则”；缺少委派策略时模型可能不调用委派。", IosFont.caption, Color(0xFF8A6100), Modifier.padding(top = 5.dp))
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))

                    T("前台函数（session.tools）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                    T("所有模式可用；收到 session.event → function_call 后按 call_id 执行并回 session.item.create（不补 response.create）。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 2.dp))
                    for (tool in DemoTools.all.filter { it.front }) {
                        SettingSwitchRow(
                            tool.name, tool.description.take(78),
                            checked = tool.name in config.frontTools,
                            onChange = { on ->
                                update { c -> c.copy(frontTools = if (on) c.frontTools + tool.name else c.frontTools - tool.name) }
                            },
                        )
                    }
                    Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        T("生成的 JSON Schema", IosFont.caption, Theme.Text.secondary, Modifier.weight(1f))
                        T(if (showSchemas) "收起" else "展开", IosFont.caption.copy(fontWeight = FontWeight.SemiBold), Color(0xFF5B7FBF), Modifier.clickable(
                            indication = null, interactionSource = remember { MutableInteractionSource() }) { showSchemas = !showSchemas })
                    }
                    if (showSchemas) {
                        MonoBlock(DemoTools.frontSchemas(config.frontTools).joinToString("\n") { it.prettyText }.ifBlank { "[]" }, maxHeight = 180.dp, modifier = Modifier.padding(top = 4.dp))
                    }

                    if (config.delegation == DelegationMode.RESPONSES) {
                        Spacer(Modifier.height(12.dp))
                        Hairline()
                        Spacer(Modifier.height(12.dp))
                        T("后台模型（delegation.responses.model）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                        Spacer(Modifier.height(6.dp))
                        QTextField(config.backendModel, { v -> update { it.copy(backendModel = v) } }, placeholder = "例如 qwen4-max", singleLine = true)
                        ChoiceChips(listOf("qwen4-max" to "qwen4-max", "qwen3.8-flash" to "qwen3.8-flash"), config.backendModel.trim(), { k -> update { it.copy(backendModel = k) } }, Modifier.padding(top = 6.dp))
                        Spacer(Modifier.height(10.dp))
                        T("后台提示词（delegation.responses.instructions）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                        Spacer(Modifier.height(6.dp))
                        SegmentedPicker(PromptMode.entries.map { it.key to it.label }, config.backendPromptMode.key, { k -> update { it.copy(backendPromptMode = PromptMode.of(k)) } })
                        when (config.backendPromptMode) {
                            PromptMode.DEFAULT -> T("省略后台提示词：4-live 使用内置后台任务默认提示词。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 5.dp))
                            PromptMode.CLEAR -> T("将发送空字符串，清空后台基础提示词。", IosFont.caption, Color(0xFF8A6100), Modifier.padding(top = 5.dp))
                            PromptMode.CUSTOM -> {
                                Spacer(Modifier.height(6.dp))
                                QTextField(config.backendInstructions, { v -> update { it.copy(backendInstructions = v) } }, singleLine = false, minLines = 4, placeholder = "后台任务提示词…")
                                QButton("填入示例后台提示词", { update { it.copy(backendInstructions = Prompts.RESPONSES_BACKEND) } }, primary = false, compact = true, modifier = Modifier.padding(top = 6.dp))
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        T("后台函数（delegation.responses.tools）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                        for (tool in DemoTools.all.filter { it.backend }) {
                            SettingSwitchRow(tool.name, tool.description.take(78), tool.name in config.backendTools, { on ->
                                update { c -> c.copy(backendTools = if (on) c.backendTools + tool.name else c.backendTools - tool.name) }
                            })
                        }
                        T("request_user_input 由平台自动提供，App 不会声明、执行或回传其 function_call_output。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 4.dp))
                    }
                }
            }

            item("standby_head") { SectionHeader("待机与唤醒") }
            item("standby") {
                CardBox {
                    SettingSwitchRow("启用服务端待机（idle_timeout_s + wake_policy）", "仅首次 session.update 可设置且不可变；待机时仍继续上行音频，静音会阻断语音唤醒。", config.standbyEnabled, { on -> update { it.copy(standbyEnabled = on) } })
                    if (config.standbyEnabled) {
                        T("空闲进入待机：${config.idleTimeoutS} 秒", IosFont.footnote, Theme.Text.primary, Modifier.padding(top = 6.dp))
                        Slider(
                            value = config.idleTimeoutS.toFloat(), onValueChange = { v -> update { it.copy(idleTimeoutS = v.toInt().coerceIn(5, 60)) } },
                            valueRange = 5f..60f, steps = 54,
                            colors = SliderDefaults.colors(thumbColor = Theme.P.primary.value, activeTrackColor = Theme.P.primary.value),
                        )
                        T("待机语音阈值：${"%.2f".format(config.vadThreshold)}（越小越灵敏）", IosFont.footnote, Theme.Text.primary)
                        Slider(
                            value = config.vadThreshold.toFloat(), onValueChange = { v -> update { it.copy(vadThreshold = (v * 100).toInt() / 100.0) } },
                            valueRange = 0f..1f, steps = 19,
                            colors = SliderDefaults.colors(thumbColor = Theme.P.primary.value, activeTrackColor = Theme.P.primary.value),
                        )
                    }
                    val actual = state.standbyActual
                    if (active && actual != null) {
                        T(
                            if (actual.enabled) "服务端实际状态：${if (actual.autoEnabled) "自动启用" else "已启用"}，空闲 ${actual.idleTimeoutS} 秒，阈值 ${actual.vadThreshold ?: 0.5}" else "服务端未启用待机（session.updated 未同时返回两项）",
                            IosFont.caption, if (actual.enabled) Color(0xFF3F8F72) else Color(0xFF8A6100), Modifier.padding(top = 5.dp),
                        )
                    }
                }
            }

            item("history_head") { SectionHeader("初始历史", trailing = "${config.history.size}/128 条 · ${historyBytes / 1024} KiB / 1 MiB") }
            item("history") {
                CardBox {
                    T("仅首次 session.update 生效；按时间顺序，不触发回复/工具、不回显。校验失败会阻止连接。", IosFont.caption, Theme.Text.secondary)
                    if (config.history.isNotEmpty()) Spacer(Modifier.height(8.dp))
                    config.history.forEachIndexed { index, item ->
                        Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Pill(if (item.isUser) "用户" else "助手", if (item.isUser) Color(0xFF5B7FBF) else Color(0xFF4E9A8C))
                                Spacer(Modifier.weight(1f))
                                QButton("切换角色", {
                                    update { c ->
                                        val list = c.history.toMutableList()
                                        list[index] = item.copy(role = if (item.isUser) "assistant" else "user")
                                        c.copy(history = list)
                                    }
                                }, primary = false, compact = true)
                                Icon(
                                    Icons.Rounded.Delete, "删除", tint = Theme.Text.secondary,
                                    modifier = Modifier.size(20.dp).clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) {
                                        update { c -> c.copy(history = c.history.filterIndexed { i, _ -> i != index }) }
                                    },
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            QTextField(item.text, { v ->
                                update { c ->
                                    val list = c.history.toMutableList()
                                    list[index] = item.copy(text = v)
                                    c.copy(history = list)
                                }
                            }, singleLine = false, minLines = 2, placeholder = if (item.isUser) "用户历史消息…" else "助手历史消息…")
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QButton("添加消息", {
                            update { c -> c.copy(history = c.history + HistoryMessage(if (c.history.lastOrNull()?.isUser == true) "assistant" else "user", "")) }
                        }, icon = Icons.Rounded.Add, compact = true)
                        QButton("从当前字幕载入", {
                            val pairs = state.segments.filter { it.text.isNotBlank() }.takeLast(40).map { HistoryMessage(if (it.speaker == com.example.qwenaudiolive.core.session.Speaker.USER) "user" else "assistant", it.text) }
                            update { c -> c.copy(history = pairs) }
                        }, primary = false, compact = true, enabled = state.segments.isNotEmpty())
                        QButton("清空", { update { it.copy(history = emptyList()) } }, primary = false, compact = true, enabled = config.history.isNotEmpty())
                    }
                    historyErrors.take(3).forEach { T("· $it", IosFont.caption, Theme.P.destructive.value, Modifier.padding(top = 4.dp)) }
                }
            }

            item("advanced") {
                CardBox {
                    Row(
                        Modifier.fillMaxWidth().clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { showAdvanced = !showAdvanced },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        T("高级选项", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, Modifier.weight(1f))
                        Icon(if (showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = Theme.Text.secondary)
                    }
                    if (showAdvanced) {
                        Spacer(Modifier.height(8.dp))
                        T("自定义 WSS 地址（可选）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                        QTextField(config.endpointOverride, { v -> update { it.copy(endpointOverride = v) } }, placeholder = "wss://your-workspace.example/api-ws/v1/live", singleLine = true, mono = true)
                        if (endpointError != null) T(endpointError, IosFont.caption, Theme.P.destructive.value, Modifier.padding(top = 3.dp))
                        T("必须是 wss://；未填写时使用地域默认地址。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 3.dp))
                        if (config.transport == TransportKind.WEBRTC) {
                            Spacer(Modifier.height(10.dp))
                            T("STUN 服务器（逗号或换行分隔）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                            QTextField(stunDraft, { v ->
                                // Keep the raw draft so commas/newlines survive while typing; persist parsed list.
                                stunDraft = v
                                update { it.copy(stunServers = v.split(',', '\n').map { s -> s.trim() }.filter { s -> s.isNotEmpty() }) }
                            }, singleLine = false, minLines = 2, placeholder = "stun:stun.miwifi.com:3478", mono = true)
                            T("文档示例默认空 ICE 列表；运营商 NAT 下可能失败，可填 stun:stun.miwifi.com:3478 或 stun:stun.cloudflare.com:3478（当前仅支持 stun:，暂不支持 TURN 认证）。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 3.dp))
                        }
                        if (config.transport == TransportKind.AOQ) {
                            Spacer(Modifier.height(10.dp))
                            T("AOQ 音频编码", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                            ChoiceChips(listOf("opus" to "Opus（推荐）", "pcm" to "PCM（排查）"), config.aoqCodec, { k -> update { it.copy(aoqCodec = k) } })
                            Spacer(Modifier.height(8.dp))
                            T("上行采样率", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                            ChoiceChips(listOf("16000" to "16 kHz", "48000" to "48 kHz"), config.aoqUplinkRate.toString(), { k -> update { it.copy(aoqUplinkRate = k.toInt()) } })
                            Spacer(Modifier.height(8.dp))
                            T("下行采样率", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                            ChoiceChips(listOf("24000" to "24 kHz", "48000" to "48 kHz"), config.aoqDownlinkRate.toString(), { k -> update { it.copy(aoqDownlinkRate = k.toInt()) } })
                            SettingSwitchRow("ws_audio（WebSocket 兼收下行副本）", "仅用于诊断；AOQ 播放仍走媒体轨，不会重复出声。", config.aoqWsAudio, { on -> update { it.copy(aoqWsAudio = on) } })
                            T("Live AOQ 文档未明确采样率；默认按 Realtime Android 教程使用 16k/24k Opus，可在真机排查时切换 48k 或 PCM。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 3.dp))
                        }
                    }
                }
            }

            item("done") {
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QButton("保存并关闭", { close() }, modifier = Modifier.weight(1f))
                }
                T("Key 与配置修改保存后生效；连接中修改除音色外的配置需重新连接。诊断日志不包含 Key。", IosFont.caption2, Theme.Text.secondary, Modifier.padding(top = 6.dp))
            }
        }
    }
}
