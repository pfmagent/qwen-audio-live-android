package com.example.qwenaudiolive.ui.live

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Send
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.qwenaudiolive.AppGraph
import com.example.qwenaudiolive.core.protocol.DelegationMode
import com.example.qwenaudiolive.core.session.LiveUiState
import com.example.qwenaudiolive.core.session.ProtocolLogItem
import com.example.qwenaudiolive.data.Pricing
import com.example.qwenaudiolive.design.IosFont
import com.example.qwenaudiolive.design.Mono
import com.example.qwenaudiolive.design.Theme
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.ui.diag.DiagnosticsExport
import com.example.qwenaudiolive.ui.theme.*
import java.util.Locale

private enum class ProtoFilter(val label: String) { ALL("全部"), TX("发送"), RX("接收"), ERROR("错误") }

@Composable
fun LabSheet(graph: AppGraph, state: LiveUiState, onDismiss: () -> Unit, onOpenLogs: (String?) -> Unit) {
    val context = LocalContext.current
    val config by graph.settings.config.collectAsState()
    var filter by remember { mutableStateOf(ProtoFilter.ALL) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var commentary by remember { mutableStateOf("") }
    var backendText by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<String?>(null) }
    val log = state.protocolLog
    val filtered = remember(log, filter) {
        log.filter { item ->
            when (filter) {
                ProtoFilter.ALL -> true
                ProtoFilter.TX -> item.dir == "TX"
                ProtoFilter.RX -> item.dir == "RX"
                ProtoFilter.ERROR -> item.type == "error" || item.raw?.get("type")?.string == "error" || item.summary.contains("error", true)
            }
        }.reversed()
    }
    QSheet("实验室 · 协议事件与诊断", onDismiss = onDismiss) {
        LazyColumn(
            Modifier.fillMaxWidth().fillMaxHeight(0.9f).imePadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item("overview") {
                CardBox {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        T("当前连接", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, Modifier.weight(1f))
                        Pill(state.statusLabel, when (state.phase) {
                            com.example.qwenaudiolive.core.session.LivePhase.LIVE -> Color(0xFF3F8F72)
                            com.example.qwenaudiolive.core.session.LivePhase.PAUSED -> Color(0xFFAE7D53)
                            com.example.qwenaudiolive.core.session.LivePhase.CLOSED, com.example.qwenaudiolive.core.session.LivePhase.ERROR -> Color(0xFFA9605A)
                            com.example.qwenaudiolive.core.session.LivePhase.IDLE -> Theme.Text.secondary
                            else -> Color(0xFF4E9A8C)
                        })
                    }
                    val sid = state.sessionId ?: "—"
                    T("trace=${state.trace ?: "—"} · sid=$sid · ${state.transport.label} · ${state.delegation.label}", IosFont.caption.copy(fontFamily = Mono), Theme.Text.secondary, Modifier.padding(top = 5.dp))
                    T(
                        "音频：上行 ${state.audioStats.framesSent} 帧/${state.audioStats.bytesSent} B · 下行 ${state.audioStats.framesPlayed} 块/${state.audioStats.bytesPlayed} B · 队列 ${state.audioStats.queueMs} ms",
                        IosFont.caption2.copy(fontFamily = Mono), Theme.Text.secondary, Modifier.padding(top = 3.dp),
                    )
                    T(
                        "用量：活跃 ${"%.1f".format(Locale.US, state.usage.activeSeconds)}s · 待机 ${"%.1f".format(Locale.US, state.usage.pausedSeconds)}s · 总 ${"%.1f".format(Locale.US, state.usage.totalSeconds)}s · 后台 Token ${state.backendUsage.totalTokens}",
                        IosFont.caption2.copy(fontFamily = Mono), Theme.Text.secondary, Modifier.padding(top = 3.dp),
                    )
                    T(
                        "会话估算 ${Pricing.money(Pricing.sessionCost(state.usage.activeSeconds, state.usage.pausedSeconds, Pricing.snapshot(config, state.region)))} · 上下文比例 ${state.contextRatio?.let { "${(it * 100).toInt()}%" } ?: "—"} · 首包延迟 ${state.firstOutputLatencyMs?.let { "${it}ms" } ?: "—"} · 配置延迟 ${state.configLatencyMs?.let { "${it}ms" } ?: "—"}",
                        IosFont.caption2, Theme.Text.secondary, Modifier.padding(top = 3.dp),
                    )
                    if (state.audioStats.note.isNotBlank()) T(state.audioStats.note, IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 4.dp))
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QButton("日志与诊断", { onDismiss(); onOpenLogs(state.trace) }, compact = true, icon = Icons.Rounded.BugReport)
                        QButton("复制事件流", {
                            val text = log.joinToString("\n") { "${it.dir} ${it.type} src=${it.source}: ${it.summary}" }
                            DiagnosticsExport.copyText(context, "Qwen Audio Live 协议事件", text)
                            notice = "已复制 ${log.size} 条协议事件摘要（无密钥/音频 base64）"
                        }, compact = true, primary = false, icon = Icons.Rounded.ContentCopy)
                        QButton("清空", { graph.live.clearProtocolLog() }, compact = true, primary = false, icon = Icons.Rounded.Delete)
                    }
                }
            }
            item("actions") {
                CardBox {
                    T("手动操作", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                    T("用于演示不易用语音触发的协议路径；失败原因会写入诊断日志。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 2.dp))
                    Spacer(Modifier.height(8.dp))
                    T("commentary 用户文本（session.commentary.append，无 delegation_id）", IosFont.caption, Theme.Text.secondary)
                    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        QTextField(commentary, { commentary = it }, placeholder = "不必发送 response.create", modifier = Modifier.weight(1f), singleLine = true)
                        Spacer(Modifier.width(8.dp))
                        QButton("发送", {
                            if (commentary.isNotBlank() && state.canText) {
                                if (graph.live.sendCommentaryText(commentary)) {
                                    commentary = ""
                                    notice = "已发送 commentary 用户文本"
                                } else notice = "发送失败：连接未就绪或正在关闭"
                            } else notice = "仅在通话中/待机中可用"
                        }, compact = true, enabled = commentary.isNotBlank() && state.canText)
                    }
                    Spacer(Modifier.height(10.dp))
                    T("独立后台任务（response.item.create + response.create）", IosFont.caption, Theme.Text.secondary)
                    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        QTextField(backendText, { backendText = it }, placeholder = "输入交给后台模型的文本…", modifier = Modifier.weight(1f), singleLine = true)
                        Spacer(Modifier.width(8.dp))
                        QButton("启动", {
                            if (backendText.isNotBlank() && state.canText) {
                                if (graph.live.startBackendTask(backendText)) {
                                    backendText = ""
                                    notice = "已提交独立后台任务；等待 response.event"
                                } else notice = "未启动：请确认处于 Responses 模式且当前没有进行中的后台任务"
                            } else notice = "需要连接中且为 Responses 模式"
                        }, compact = true, enabled = backendText.isNotBlank() && state.canText && state.delegation == DelegationMode.RESPONSES)
                    }
                    if (state.delegation != DelegationMode.RESPONSES) T("当前委派模式为 ${state.delegation.label}；请先在配置中切换为 Responses。", IosFont.caption, Color(0xFF8A6100), Modifier.padding(top = 4.dp))
                }
            }
            notice?.let { n ->
                item("notice") { T(n, IosFont.caption, Theme.Text.secondary, Modifier.padding(horizontal = 4.dp)) }
            }
            item("filter") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (f in ProtoFilter.entries) {
                        val on = f == filter
                        Box(
                            Modifier.clip(RoundedCornerShape(50)).background(if (on) Theme.P.primary.value else Theme.P.muted.value)
                                .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { filter = f }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) { T("${f.label}${if (f == ProtoFilter.ALL) " ${log.size}" else ""}", IosFont.caption.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal), if (on) Theme.P.primaryForeground.value else Theme.Text.primary, maxLines = 1) }
                    }
                    Spacer(Modifier.weight(1f))
                    T("音频帧已聚合，不逐帧展示", IosFont.caption2, Theme.Text.tertiary, maxLines = 1)
                }
            }
            if (filtered.isEmpty()) {
                item("empty") { EmptyState("暂无协议事件", "连接会话后，这里按 TX/RX 显示协议摘要；完整原始 JSON 展开可见（已脱敏）。") }
            } else {
                items(filtered, key = { it.id }) { item ->
                    ProtocolRow(
                        item = item,
                        expanded = expanded == item.id,
                        onToggle = { expanded = if (expanded == item.id) null else item.id },
                        onCopy = {
                            DiagnosticsExport.copyText(context, "Qwen Audio Live 协议事件", item.raw?.prettyText ?: item.summary)
                            notice = "已复制 ${item.type}（已脱敏）"
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ProtocolRow(item: ProtocolLogItem, expanded: Boolean, onToggle: () -> Unit, onCopy: () -> Unit) {
    val dark = com.example.qwenaudiolive.design.LocalDark.current
    val tx = item.dir == "TX"
    val color = if (tx) Color(0xFF5B7FBF) else Color(0xFF4E9A8C)
    val err = item.type == "error"
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Theme.P.card.resolve(dark))
            .border(1.dp, if (err) Theme.P.destructive.resolve(dark).copy(alpha = 0.4f) else Theme.P.border.resolve(dark), RoundedCornerShape(12.dp))
            .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onToggle() }
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Pill(if (tx) "TX" else "RX", color, filled = false)
            T(item.type, IosFont.caption.copy(fontFamily = Mono, fontWeight = FontWeight.SemiBold), if (err) Theme.P.destructive.resolve(dark) else Theme.Text.primary, Modifier.weight(1f), maxLines = 1)
            T(item.source, IosFont.caption2.copy(fontFamily = Mono), Theme.Text.tertiary)
            T(java.time.Instant.ofEpochMilli(item.at).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss.SSS")), IosFont.caption2.copy(fontFamily = Mono), Theme.Text.tertiary)
        }
        T(item.summary, IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 3.dp), maxLines = 2)
        if (expanded) {
            Spacer(Modifier.height(6.dp))
            MonoBlock(item.raw?.prettyText ?: item.summary, maxHeight = 260.dp)
            QButton("复制原始 JSON（已脱敏）", onCopy, compact = true, primary = false, icon = Icons.Rounded.ContentCopy, modifier = Modifier.padding(top = 6.dp))
        }
    }
}
