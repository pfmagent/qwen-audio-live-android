@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.example.qwenaudiolive.ui.live

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Functions
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.qwenaudiolive.AppGraph
import com.example.qwenaudiolive.core.delegation.DelegationTaskView
import com.example.qwenaudiolive.core.delegation.TaskState
import com.example.qwenaudiolive.core.protocol.DelegationMode
import com.example.qwenaudiolive.core.protocol.TransportKind
import com.example.qwenaudiolive.core.protocol.Voices
import com.example.qwenaudiolive.core.session.BackendTaskState
import com.example.qwenaudiolive.core.session.BackendTaskView
import com.example.qwenaudiolive.core.session.LivePhase
import com.example.qwenaudiolive.core.session.LiveUiState
import com.example.qwenaudiolive.core.session.MicState
import com.example.qwenaudiolive.core.session.Speaker
import com.example.qwenaudiolive.core.session.ToolCallStatus
import com.example.qwenaudiolive.core.session.ToolCallView
import com.example.qwenaudiolive.core.session.TranscriptSegment
import com.example.qwenaudiolive.design.IosFont
import com.example.qwenaudiolive.design.Mono
import com.example.qwenaudiolive.design.Theme
import com.example.qwenaudiolive.service.LiveCallService
import com.example.qwenaudiolive.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.sin

@Composable
fun LiveScreen(
    graph: AppGraph,
    state: LiveUiState,
    onOpenConfig: () -> Unit,
    onOpenLab: () -> Unit,
    onOpenLogs: (String?) -> Unit,
) {
    val context = LocalContext.current
    val config by graph.settings.config.collectAsState()
    val apiKey by graph.settings.apiKey.collectAsState()
    var waitingPermission by remember { mutableStateOf(false) }
    var pendingMicGranted by remember { mutableStateOf(true) }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Notifications are optional for the call itself; connect regardless of the answer.
        graph.live.connect(pendingMicGranted)
    }
    fun connectWithOptionalNotifications(micGranted: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pendingMicGranted = micGranted
            runCatching { notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }.onFailure { graph.live.connect(micGranted) }
        } else graph.live.connect(micGranted)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        waitingPermission = false
        connectWithOptionalNotifications(granted)
    }
    fun beginConnect() {
        if (config.transport == TransportKind.DEMO) {
            graph.live.connect(true)
            return
        }
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (granted) connectWithOptionalNotifications(true) else {
            waitingPermission = true
            permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    // Foreground service keeps real transports alive with the screen off (demo has no microphone).
    LaunchedEffect(state.phase, state.transport) {
        if (state.active && state.transport != TransportKind.DEMO) LiveCallService.start(context) else LiveCallService.stop(context)
    }
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val hasFeed = state.segments.isNotEmpty() || state.delegations.isNotEmpty() || state.backendTasks.isNotEmpty() ||
        state.toolCalls.isNotEmpty() || state.marks.isNotEmpty()
    val landing = !state.active && !hasFeed && state.phase != LivePhase.CLOSING

    Column(Modifier.fillMaxSize().background(Theme.Surface.background).statusBarsPadding().imePadding()) {
        TopBar(
            title = "Qwen Audio Live",
            subtitle = when {
                state.active -> "${state.transport.label} · ${state.region.label} · ${Voices.display(state.voice.ifBlank { config.voice })}"
                else -> "实时语音示例 · 全双工 · 委派 · 用量"
            },
        ) {
            IconCircleButton(Icons.Rounded.Science, "实验室", onOpenLab)
            Spacer(Modifier.width(6.dp))
            IconCircleButton(Icons.Rounded.BugReport, "日志与诊断", { onOpenLogs(null) })
            Spacer(Modifier.width(6.dp))
            IconCircleButton(Icons.Rounded.Tune, "会话配置", onOpenConfig)
        }
        StatusStrip(state, onOpenLogs)
        if (landing) {
            Landing(
                graph = graph, state = state, config = config, hasKey = apiKey.isNotBlank(),
                waitingPermission = waitingPermission, onConnect = { beginConnect() }, onOpenConfig = onOpenConfig,
                onOpenLogs = onOpenLogs,
            )
        } else {
            Box(Modifier.weight(1f)) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (state.segments.isEmpty() && state.delegations.isEmpty() && state.backendTasks.isEmpty() && state.toolCalls.isEmpty()) {
                        item("hero") {
                            Column(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                VoiceOrb(state = state, size = 128.dp, idle = false)
                                Spacer(Modifier.height(10.dp))
                                T(
                                    when {
                                        state.isDemo -> "离线演示已连接：点击下方快捷提示词，或输入文字体验委派、工具与待机。"
                                        state.phase == LivePhase.PAUSED -> "待机中：继续发送音频，直接说话即可唤醒。"
                                        state.muted -> "已静音：连接与计费继续；恢复麦克风后可继续通话。"
                                        state.micState == MicState.TEXT_ONLY -> "仅文字模式：未使用麦克风，正在发送 20ms 合成静音帧推进媒体时间线。"
                                        state.delegation == DelegationMode.CLIENT -> "直接说话，或点下方提示词：库存查询会交给本地演示业务任务执行。"
                                        state.delegation == DelegationMode.RESPONSES -> "直接说话，或点下方提示词：计算/库存会委派给后台模型并调用工具。"
                                        else -> "直接说话开始对话；文字消息用于补充当前对话（与语音同轮处理），离线演示可独立触发。"
                                    },
                                    IosFont.footnote, Theme.Text.secondary, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 18.dp),
                                )
                            }
                        }
                    }
                    if (state.historyContext.isNotEmpty()) {
                        item("history") { HistoryCard(state.historyContext) }
                    }
                    if (state.segments.isNotEmpty()) {
                        item("seg_head") { SectionHeader("对话字幕", trailing = "按 start_ms 排序 · ${state.segments.size} 段") }
                        items(state.segments.size, key = { "seg_${state.segments[it].id}" }) { i ->
                            TranscriptBubble(state.segments[i], debug = config.debugLogs)
                        }
                    }
                    if (state.delegations.isNotEmpty()) {
                        item("del_head") { SectionHeader("Client 委派任务", trailing = "本地演示业务") }
                        items(state.delegations.size, key = { "del_${state.delegations[it].id}" }) { i ->
                            ClientTaskCard(state.delegations[i])
                        }
                    }
                    if (state.backendTasks.isNotEmpty()) {
                        item("be_head") { SectionHeader("后台任务", trailing = "Responses / 独立任务") }
                        items(state.backendTasks.size, key = { "be_${state.backendTasks[it].id}_${state.backendTasks[it].updatedAt}" }) { i ->
                            BackendTaskCard(state.backendTasks[i])
                        }
                    }
                    if (state.toolCalls.isNotEmpty()) {
                        item("tool_head") { SectionHeader("工具调用", trailing = "call_id 去重") }
                        items(state.toolCalls.size, key = { "tool_${state.toolCalls[it].id}_${state.toolCalls[it].status}" }) { i ->
                            ToolCallCard(state.toolCalls[i])
                        }
                    }
                    if (state.marks.isNotEmpty()) {
                        item("marks") { MarksCard(state.marks.takeLast(5).reversed()) }
                    }
                }
                if (state.active && state.phase == LivePhase.CLOSING) {
                    Box(Modifier.fillMaxSize().background(Theme.Surface.background.copy(alpha = 0.72f)), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            androidx.compose.material3.CircularProgressIndicator(color = Theme.Text.primary, strokeWidth = 2.dp, modifier = Modifier.size(26.dp))
                            T("正在结束会话并等待最终用量…", IosFont.footnote, Theme.Text.secondary)
                        }
                    }
                }
            }
            Column(Modifier.fillMaxWidth().background(Theme.Surface.background).padding(horizontal = 14.dp).padding(top = 4.dp, bottom = 10.dp)) {
                state.error?.let { err ->
                    ErrorBanner(err, onOpenLogs = { onOpenLogs(err.trace) }, onDismiss = { graph.live.dismissError() })
                    Spacer(Modifier.height(8.dp))
                }
                if (state.standby) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFFFFF4D6)).padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.WarningAmber, null, tint = Color(0xFF8A6100), modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        T("待机中 · 继续发送音频，说话即可唤醒${if (state.muted) "（当前静音会影响唤醒）" else ""}", IosFont.caption, Color(0xFF6B4B00), Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(8.dp))
                }
                if (state.canText && (state.isDemo || state.segments.isNotEmpty())) {
                    val prompts = quickPrompts(state)
                    if (prompts.isNotEmpty()) {
                        HorizontalChips(prompts.map { it }, onPick = { text ->
                            graph.live.sendText(text)
                        })
                        Spacer(Modifier.height(8.dp))
                    }
                }
                if (state.phase == LivePhase.CLOSED || state.phase == LivePhase.ERROR) {
                    ClosedFooter(state, onReconnect = { beginConnect() }, onOpenLogs = { onOpenLogs(state.error?.trace ?: state.trace) })
                } else if (state.active) {
                    ActiveControls(
                        state = state,
                        onMute = { graph.live.toggleMute() },
                        onEnd = { graph.live.disconnect() },
                    )
                    if (state.canText) {
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            QTextField(
                                value = input, onValueChange = { input = it },
                                modifier = Modifier.weight(1f),
                                placeholder = if (state.standby) "输入文字补充（待机时暂存，唤醒后处理）" else "输入文字补充当前对话（无单独回执）",
                                singleLine = true,
                            )
                            Spacer(Modifier.width(8.dp))
                            IconCircleButton(
                                Icons.Rounded.Send, "发送文字",
                                onClick = { val t = input.trim(); if (t.isNotEmpty()) { input = ""; graph.live.sendText(t) } },
                                background = if (input.isNotBlank()) Theme.P.primary.value else Theme.P.muted.value,
                                tint = if (input.isNotBlank()) Theme.P.primaryForeground.value else Theme.Text.secondary,
                                size = 44.dp,
                            )
                        }
                    }
                } else {
                    // Not active but showing a previous transcript / closed state.
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        QButton("重新连接", { beginConnect() }, icon = Icons.Rounded.GraphicEq)
                    }
                }
            }
        }
    }
    // Keep the feed pinned to the newest event.
    LaunchedEffect(hasFeed) {
        if (!landing) {
            snapshotFlowCount(listState).collect { count ->
                if (count > 0) runCatching { listState.animateScrollToItem(count - 1) }
            }
        }
    }
}

private fun snapshotFlowCount(state: androidx.compose.foundation.lazy.LazyListState) =
    androidx.compose.runtime.snapshotFlow { state.layoutInfo.totalItemsCount }.map { it }.distinctUntilChanged()

@Composable
private fun StatusStrip(state: LiveUiState, onOpenLogs: (String?) -> Unit) {
    val dark = com.example.qwenaudiolive.design.LocalDark.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val (label, color) = when {
                state.isDemo -> state.statusLabel to Color(0xFF4E9A8C)
                state.phase == LivePhase.LIVE && state.muted -> "已静音" to Color(0xFFAE7D53)
                state.phase == LivePhase.LIVE -> "通话中" to Color(0xFF3F8F72)
                state.phase == LivePhase.PAUSED -> "待机中" to Color(0xFFAE7D53)
                state.phase == LivePhase.CLOSED || state.phase == LivePhase.ERROR -> state.phase.label to Theme.P.destructive.resolve(dark)
                else -> state.statusLabel to Theme.P.mutedForeground.resolve(dark)
            }
            Row(
                Modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.14f)).padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(color))
                Spacer(Modifier.width(5.dp))
                T(label, IosFont.caption2.copy(fontWeight = FontWeight.SemiBold), color, maxLines = 1)
            }
            if (state.isDemo) Pill("离线演示 · 模拟事件", Color(0xFF4E9A8C))
            if (state.trace != null) {
                Box(
                    Modifier.clip(RoundedCornerShape(50)).background(Theme.P.muted.resolve(dark))
                        .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onOpenLogs(state.trace) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    T("诊断 ${state.trace}", IosFont.caption2.copy(fontFamily = Mono), Theme.Text.secondary, maxLines = 1)
                }
            }
        }
        val detail = buildString {
            append("模型 ${state.modelVariant} · ${state.delegation.label}")
            state.audioStats.note.takeIf { it.isNotBlank() }?.let { append(" · $it") }
        }
        T(state.statusMessage.ifBlank { detail }, IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 4.dp), maxLines = 2)
    }
}

@Composable
private fun Landing(
    graph: AppGraph,
    state: LiveUiState,
    config: com.example.qwenaudiolive.core.protocol.AppConfig,
    hasKey: Boolean,
    waitingPermission: Boolean,
    onConnect: () -> Unit,
    onOpenConfig: () -> Unit,
    onOpenLogs: (String?) -> Unit,
) {
    val scroll = rememberScrollState()
    Column(
        Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 18.dp).padding(top = 4.dp, bottom = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        VoiceOrb(state = state, size = 176.dp, idle = !state.active)
        Spacer(Modifier.height(8.dp))
        T("和 Qwen-Audio-4-Live 实时对话", IosFont.title3.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, textAlign = TextAlign.Center)
        T("全双工语音与字幕 · 三种委派 · 前后台工具 · 音色复刻 · 用量统计", IosFont.footnote, Theme.Text.secondary, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp, bottom = 14.dp))
        state.error?.let { err ->
            ErrorBanner(err, onOpenLogs = { onOpenLogs(err.trace) }, onDismiss = { graph.live.dismissError() })
            Spacer(Modifier.height(10.dp))
        }
        if (config.transport != TransportKind.DEMO && !hasKey) {
            CardBox(color = Color(0xFFFFF7E5), edge = Color(0xFFF0D9A8)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.WarningAmber, null, tint = Color(0xFF8A6100), modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        T("尚未填写 API Key", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Color(0xFF6B4B00))
                        T("填写后连接真实服务；示例仅本地加密保存，不会写入日志。", IosFont.caption, Color(0xFF6B4B00).copy(alpha = 0.85f))
                    }
                    Spacer(Modifier.width(8.dp))
                    QButton("填写 Key", onOpenConfig, compact = true)
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        CardBox {
            SettingLine("地域", config.region.label)
            Hairline()
            SettingLine("传输", config.transport.label + if (config.transport == TransportKind.AOQ && !com.example.qwenaudiolive.support.Platform.hasArmAbi) "（当前 ABI 不支持）" else "")
            Hairline()
            SettingLine("委派模式", config.delegation.label)
            Hairline()
            SettingLine("音色", Voices.display(config.voice))
            Hairline()
            SettingLine("模型", "qwen-audio-4-live · ${config.modelVariant}${if (config.standbyEnabled) " · 待机 ${config.idleTimeoutS}s" else ""}")
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QButton("开始对话", onConnect, modifier = Modifier.weight(1f), enabled = !waitingPermission, icon = Icons.Rounded.GraphicEq)
                QButton("配置", onOpenConfig, primary = false, compact = true)
            }
            if (config.transport == TransportKind.DEMO) {
                T("离线演示不访问网络、不产生费用；如需真实语音请在配置中填写 API Key 并选择传输。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 8.dp))
            }
        }
        Spacer(Modifier.height(12.dp))
        CardBox {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Functions, null, tint = Theme.Text.secondary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                T("已实现的协议能力", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
            }
            Spacer(Modifier.height(6.dp))
            for (line in listOf(
                "全部客户端事件与服务端事件，含待机、历史、文字、静音与打断",
                "Client 委派操作图、Responses 后台工具、前台函数与独立后台任务",
                "WebSocket / WebRTC / AOQ 三种传输（AOQ 需 arm 真机）",
                "音色复刻 create/query/delete，中文日志与可导出的 AI 诊断包",
            )) {
                Row(Modifier.padding(vertical = 3.dp)) {
                    Icon(Icons.Rounded.CheckCircle, null, tint = Color(0xFF3F8F72), modifier = Modifier.size(14.dp).padding(top = 2.dp))
                    Spacer(Modifier.width(7.dp))
                    T(line, IosFont.caption, Theme.Text.secondary, Modifier.weight(1f))
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedMini("查看日志与诊断", Icons.Rounded.BugReport) { onOpenLogs(null) }
            OutlinedMini("离线演示", Icons.Rounded.Science) {
                // One-off demo session: do not overwrite the saved real transport.
                graph.live.connectDemo()
            }
        }
        Spacer(Modifier.height(6.dp))
        T("示例应用 · 非官方客户端 · 计费为刊例价估算", IosFont.caption2, Theme.Text.tertiary)
    }
}

@Composable
private fun SettingLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        T(label, IosFont.footnote, Theme.Text.secondary, Modifier.width(68.dp))
        T(value, IosFont.footnote, Theme.Text.primary, Modifier.weight(1f), maxLines = 2)
    }
}

@Composable
private fun RowScope.OutlinedMini(text: String, icon: ImageVector, onClick: () -> Unit) {
    val dark = com.example.qwenaudiolive.design.LocalDark.current
    Row(
        Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).border(1.dp, Theme.P.border.resolve(dark), RoundedCornerShape(12.dp))
            .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onClick() }.padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = Theme.Text.secondary, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(6.dp))
        T(text, IosFont.footnote, Theme.Text.primary, maxLines = 1)
    }
}

@Composable
private fun HistoryCard(history: List<com.example.qwenaudiolive.core.protocol.HistoryMessage>) {
    CardBox(color = Theme.P.grouped.value, edge = Theme.P.border.value) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            T("带入的初始历史", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.secondary, Modifier.weight(1f))
            T("${history.size} 条 · 不回显不触发回复", IosFont.caption2, Theme.Text.secondary)
        }
        history.take(6).forEach { h ->
            T("${if (h.isUser) "你" else "助手"}：${h.text.take(120)}", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 4.dp), maxLines = 2)
        }
        if (history.size > 6) T("… 以及另外 ${history.size - 6} 条", IosFont.caption2, Theme.Text.tertiary, Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun TranscriptBubble(seg: TranscriptSegment, debug: Boolean) {
    val user = seg.speaker == Speaker.USER
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (user) Arrangement.End else Arrangement.Start) {
        Column(Modifier.widthIn(max = 320.dp), horizontalAlignment = if (user) Alignment.End else Alignment.Start) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                T(if (user) "你" else "助手", IosFont.caption2.copy(fontWeight = FontWeight.SemiBold), Theme.Text.secondary)
                if (debug) T("${seg.startMs}–${seg.endMs}ms · ${seg.id.take(18)}", IosFont.caption2.copy(fontFamily = Mono), Theme.Text.tertiary, maxLines = 1)
            }
            Spacer(Modifier.height(3.dp))
            Box(
                Modifier.clip(RoundedCornerShape(16.dp))
                    .background(if (user) Theme.Bubble.user else Theme.P.card.value)
                    .border(1.dp, if (user) Color.Transparent else Theme.P.border.value, RoundedCornerShape(16.dp))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
            ) {
                T(seg.text, IosFont.callout, if (user) Theme.Bubble.userText else Theme.Text.primary)
            }
        }
    }
}

@Composable
fun ClientTaskCard(task: DelegationTaskView) {
    val (color, label) = when (task.state) {
        TaskState.RUNNING -> Color(0xFF4E9A8C) to task.state.label
        TaskState.WAITING_INPUT -> Color(0xFFAE7D53) to task.state.label
        TaskState.COMPLETED -> Color(0xFF3F8F72) to task.state.label
        TaskState.CANCELLED -> Theme.Text.secondary to task.state.label
        TaskState.FAILED -> Color(0xFFA9605A) to task.state.label
    }
    CardBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Functions, null, tint = color, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            T("Client 委派 · 本地演示任务", IosFont.caption2.copy(fontWeight = FontWeight.SemiBold), Theme.Text.secondary, Modifier.weight(1f))
            Pill(label, color)
        }
        T(task.objective, IosFont.callout.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, Modifier.padding(top = 6.dp))
        if (task.progress.isNotBlank()) T(task.progress, IosFont.footnote, Theme.Text.secondary, Modifier.padding(top = 3.dp))
        task.result?.let { T("回传结果：$it", IosFont.footnote, Theme.Text.primary, Modifier.padding(top = 4.dp)) }
        task.error?.let { T("错误：$it", IosFont.footnote, Theme.P.destructive.value, Modifier.padding(top = 4.dp)) }
        val lastOps = task.ops.takeLast(3).joinToString(" → ") { "${it.kind}:${it.id.take(22)}" }
        if (lastOps.isNotBlank()) T("操作 ID：$lastOps", IosFont.caption2.copy(fontFamily = Mono), Theme.Text.tertiary, Modifier.padding(top = 5.dp), maxLines = 2)
    }
}

@Composable
private fun BackendTaskCard(task: BackendTaskView) {
    val (color, label) = when (task.state) {
        BackendTaskState.RUNNING -> Color(0xFF4E9A8C) to "进行中"
        BackendTaskState.COMPLETED -> Color(0xFF3F8F72) to "已完成"
        BackendTaskState.FAILED -> Color(0xFFA9605A) to "失败"
        BackendTaskState.CANCELLED -> Theme.Text.secondary to "已取消"
    }
    CardBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.ChatBubbleOutline, null, tint = color, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(6.dp))
            T(if (task.auto) "Responses 自动委派" else "独立后台任务", IosFont.caption2.copy(fontWeight = FontWeight.SemiBold), Theme.Text.secondary, Modifier.weight(1f))
            Pill(label, color)
        }
        T(task.title, IosFont.callout.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, Modifier.padding(top = 6.dp))
    val plain = task.text.replace("**", "").replace("__", "").replace("`", "")
    if (plain.isNotBlank()) {
        T(plain, IosFont.footnote, Theme.Text.primary, Modifier.padding(top = 4.dp), maxLines = 8)
    }
        task.note?.let { T(it, IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 4.dp)) }
        task.error?.let { T("错误：$it", IosFont.caption, Theme.P.destructive.value, Modifier.padding(top = 3.dp)) }
        T("任务 ID：${task.id.take(40)}", IosFont.caption2.copy(fontFamily = Mono), Theme.Text.tertiary, Modifier.padding(top = 5.dp), maxLines = 1)
    }
}

@Composable
private fun ToolCallCard(call: ToolCallView) {
    val color = when (call.status) {
        ToolCallStatus.RUNNING -> Color(0xFF4E9A8C)
        ToolCallStatus.SENT -> Color(0xFF3F8F72)
        ToolCallStatus.IGNORED -> Color(0xFFAE7D53)
        ToolCallStatus.ERROR -> Color(0xFFA9605A)
    }
    CardBox(padding = 12.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (call.source == "front") Icons.Rounded.Functions else Icons.Rounded.GraphicEq, null, tint = color, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(6.dp))
            T("${if (call.source == "front") "前台函数" else "后台函数"} · ${call.name}", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, Modifier.weight(1f), maxLines = 1)
            if (call.durationMs != null) T("${call.durationMs}ms", IosFont.caption2.copy(fontFamily = Mono), Theme.Text.tertiary)
            Spacer(Modifier.width(6.dp))
            Pill(call.status.label, color)
        }
        T("call_id ${call.id.take(34)} · args ${call.arguments.take(140)}", IosFont.caption2.copy(fontFamily = Mono), Theme.Text.secondary, Modifier.padding(top = 5.dp), maxLines = 3)
        call.output?.let { T("output ${it.take(240)}", IosFont.caption.copy(fontFamily = Mono), Theme.Text.primary, Modifier.padding(top = 4.dp), maxLines = 4) }
        call.note?.let { T(it, IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 3.dp)) }
    }
}

@Composable
private fun MarksCard(marks: List<com.example.qwenaudiolive.core.session.SystemMark>) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        for (m in marks) {
            val color = when (m.kind) {
                "error" -> Theme.P.destructive.value
                "standby" -> Color(0xFF8A6100)
                "success" -> Color(0xFF3F8F72)
                "interrupt" -> Color(0xFFAE7D53)
                else -> Theme.Text.secondary
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.size(5.dp).clip(CircleShape).background(color))
                Spacer(Modifier.width(7.dp))
                T(m.text, IosFont.caption, color, Modifier.weight(1f), maxLines = 2)
            }
        }
    }
}

@Composable
private fun ErrorBanner(err: com.example.qwenaudiolive.core.session.LiveError, onOpenLogs: () -> Unit, onDismiss: () -> Unit) {
    val dark = com.example.qwenaudiolive.design.LocalDark.current
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Theme.P.destructive.resolve(dark).copy(alpha = 0.08f))
            .border(1.dp, Theme.P.destructive.resolve(dark).copy(alpha = 0.35f), RoundedCornerShape(14.dp)).padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.ErrorOutline, null, tint = Theme.P.destructive.resolve(dark), modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(6.dp))
            T(err.title, IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.P.destructive.resolve(dark), Modifier.weight(1f))
            Icon(
                Icons.Rounded.Close, "关闭错误", tint = Theme.Text.secondary,
                modifier = Modifier.size(18.dp).clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onDismiss() },
            )
        }
        T(err.message, IosFont.footnote, Theme.Text.primary, Modifier.padding(top = 5.dp))
        Row(Modifier.padding(top = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            err.code?.let { Pill(it, Theme.P.destructive.value) }
            if (err.trace != null) {
                Pill("诊断编号 ${err.trace}", Color(0xFF5B7FBF))
            }
            if (err.trace != null) {
                T("查看该连接日志 →", IosFont.caption.copy(fontWeight = FontWeight.SemiBold), Color(0xFF5B7FBF), Modifier.clickable(
                    indication = null, interactionSource = remember { MutableInteractionSource() }) { onOpenLogs() })
            }
        }
    }
}

@Composable
private fun ClosedFooter(state: LiveUiState, onReconnect: () -> Unit, onOpenLogs: () -> Unit) {
    CardBox(padding = 12.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            T(if (state.usageUnconfirmed) "会话已结束（用量未确认）" else "会话已结束", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, Modifier.weight(1f))
            if (state.usageFinal) Pill("最终用量已确认", Color(0xFF3F8F72)) else Pill("估算", Color(0xFFAE7D53))
        }
        val close = com.example.qwenaudiolive.data.UsageRecord.closeReasonLabel(state.closeReason)
        T("原因：$close · 活跃 ${"%.1f".format(Locale.US, state.usage.activeSeconds)}s / 待机 ${"%.1f".format(Locale.US, state.usage.pausedSeconds)}s · 总 ${"%.1f".format(Locale.US, state.usage.totalSeconds)}s", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 4.dp))
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QButton("重新连接", onReconnect, compact = true, icon = Icons.Rounded.GraphicEq)
            QButton("查看诊断", onOpenLogs, primary = false, compact = true, icon = Icons.Rounded.BugReport)
        }
    }
}

@Composable
private fun ActiveControls(state: LiveUiState, onMute: () -> Unit, onEnd: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        val muted = state.muted
        val pending = state.mutePending
        val micLabel = when {
            pending -> state.mutePendingLabel
            muted -> "已静音"
            state.isDemo -> "离线演示"
            state.phase == LivePhase.PAUSED -> "待机中 · 说话唤醒"
            state.micState == MicState.TEXT_ONLY -> "仅文字 · 静音帧"
            state.phase == LivePhase.NEGOTIATING || state.phase == LivePhase.CONFIGURING || state.phase == LivePhase.CONNECTING -> "连接中"
            state.playing -> "助手说话中"
            else -> "我在听"
        }
        Box(
            Modifier.size(54.dp).clip(CircleShape)
                .background(if (muted) Theme.P.destructive.value else Theme.P.primary.value)
                .clickable(enabled = state.canMute && !pending, indication = null, interactionSource = remember { MutableInteractionSource() }) { onMute() },
            contentAlignment = Alignment.Center,
        ) {
            if (pending) {
                androidx.compose.material3.CircularProgressIndicator(color = Theme.P.primaryForeground.value, strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
            } else {
                Icon(if (muted) Icons.Rounded.MicOff else Icons.Rounded.Mic, if (muted) "恢复麦克风" else "静音", tint = Theme.P.primaryForeground.value, modifier = Modifier.size(24.dp))
            }
        }
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            T(micLabel, IosFont.callout.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
            T(
                when {
                    state.isDemo -> "离线演示：模拟音频状态，无真实语音"
                    state.phase == LivePhase.NEGOTIATING || state.phase == LivePhase.CONFIGURING || state.phase == LivePhase.CONNECTING -> state.phaseDetail.ifBlank { state.statusMessage }
                    state.audioStats.note.isNotBlank() -> state.audioStats.note
                    else -> "全双工 · 播放时继续上行 ${state.audioStats.framesSent} 帧"
                },
                IosFont.caption, Theme.Text.secondary, maxLines = 2,
            )
        }
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier.size(54.dp).clip(CircleShape).background(Theme.P.destructive.value)
                .clickable(enabled = state.phase != LivePhase.CLOSING, indication = null, interactionSource = remember { MutableInteractionSource() }) { onEnd() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.CallEnd, "结束会话", tint = Color.White, modifier = Modifier.size(24.dp))
        }
    }
}

@Composable
private fun VoiceOrb(state: LiveUiState, size: androidx.compose.ui.unit.Dp, idle: Boolean) {
    val dark = com.example.qwenaudiolive.design.LocalDark.current
    val live = state.phase == LivePhase.LIVE || state.phase == LivePhase.PAUSED || state.phase == LivePhase.NEGOTIATING
    val base = when {
        state.phase == LivePhase.ERROR || state.phase == LivePhase.CLOSED -> Theme.P.destructive.resolve(dark)
        state.phase == LivePhase.PAUSED -> Color(0xFFAE7D53)
        state.phase == LivePhase.IDLE || state.phase == LivePhase.CONNECTING || state.phase == LivePhase.CONFIGURING -> Color(0xFF4E9A8C)
        else -> Color(0xFF3F8F72)
    }
    val endless = rememberInfiniteTransition(label = "orb")
    val t by endless.animateFloat(0f, 1f, infiniteRepeatable(tween(2600, easing = LinearEasing)), label = "t")
    val amp by animateFloatAsState(if (state.playing) 0.4f + state.outputLevel * 0.6f else state.micLevel, label = "amp")
    val activity = if (live) (0.18f + amp * 0.82f) else 0.12f
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.matchParentSize()) {
            val c = center
            val r = this.size.minDimension / 2f
            drawCircle(
                brush = Brush.radialGradient(
                    listOf(base.copy(alpha = 0.28f * (0.6f + activity)), base.copy(alpha = 0.07f), Color.Transparent),
                    center = c, radius = r,
                ),
                radius = r, center = c,
            )
            for (i in 1..3) {
                val rr = r * (0.42f + i * 0.13f)
                drawCircle(base.copy(alpha = 0.16f / i), radius = rr, center = c, style = Stroke(width = 1.2.dp.toPx()))
            }
            val bars = 34
            for (i in 0 until bars) {
                val angle = (i.toFloat() / bars) * Math.PI * 2 + t * Math.PI * 2
                val wave = (0.35f + 0.65f * kotlin.math.abs(sin(angle * 3f + t * 8f))).toFloat()
                val inner = r * 0.58f
                val len = r * (0.05f + 0.19f * activity * wave)
                val a = Offset(c.x + kotlin.math.cos(angle).toFloat() * inner, c.y + kotlin.math.sin(angle).toFloat() * inner)
                val b = Offset(c.x + kotlin.math.cos(angle).toFloat() * (inner + len), c.y + kotlin.math.sin(angle).toFloat() * (inner + len))
                drawLine(base.copy(alpha = 0.35f + 0.45f * activity), a, b, strokeWidth = 2.2.dp.toPx(), cap = StrokeCap.Round)
            }
            drawCircle(
                brush = Brush.radialGradient(listOf(base.copy(alpha = 0.92f), base.copy(alpha = 0.72f)), center = c, radius = r * 0.48f),
                radius = r * 0.48f, center = c,
            )
            val r2 = r * 0.48f
            drawArc(Color.White.copy(alpha = 0.22f), -150f, 120f, false, Offset(c.x - r2, c.y - r2), Size(r2 * 2, r2 * 2), style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                when {
                    state.phase == LivePhase.PAUSED -> Icons.Rounded.WarningAmber
                    state.muted -> Icons.Rounded.MicOff
                    state.playing -> Icons.Rounded.GraphicEq
                    else -> Icons.Rounded.Mic
                },
                null, tint = Color.White, modifier = Modifier.size(size * 0.18f),
            )
            Spacer(Modifier.height(2.dp))
            T(
                when {
                    idle -> "待连接"
                    state.phase == LivePhase.PAUSED -> "待机"
                    state.muted -> "静音"
                    state.playing -> "播报中"
                    else -> "倾听中"
                },
                IosFont.caption2.copy(fontWeight = FontWeight.SemiBold), Color.White.copy(alpha = 0.92f),
            )
        }
    }
}

private fun quickPrompts(state: LiveUiState): List<String> {
    val list = ArrayList<String>()
    // Use the session-start snapshots (state.delegation / state.frontTools) rather than the
    // latest settings draft, which only applies to the next connection.
    when (state.delegation) {
        DelegationMode.CLIENT -> {
            list.add("帮我查一下黑色折叠伞的库存")
            if (state.delegations.isNotEmpty()) {
                list.add("只看黑色款")
                list.add("现在进度怎么样")
                list.add("取消查询")
            }
        }
        DelegationMode.RESPONSES -> {
            list.add("算一下 128×37 再打九折")
            list.add("帮我查一下雨伞还有多少库存")
            list.add("你好，介绍一下你自己")
        }
        DelegationMode.NONE -> {
            if (state.frontTools.contains("get_current_time")) list.add("现在几点了？")
            if (state.frontTools.contains("get_device_info")) list.add("我的手机型号是什么？")
            if (state.frontTools.contains("lookup_stock")) list.add("查一下黑色折叠伞的库存")
            if (state.frontTools.contains("calculate")) list.add("计算 128×37")
            list.add("你好")
        }
    }
    return list.distinct().take(5)
}
