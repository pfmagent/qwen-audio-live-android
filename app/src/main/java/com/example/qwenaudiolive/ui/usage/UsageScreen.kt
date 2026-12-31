package com.example.qwenaudiolive.ui.usage

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.qwenaudiolive.AppGraph
import com.example.qwenaudiolive.core.session.LivePhase
import com.example.qwenaudiolive.core.session.LiveUiState
import com.example.qwenaudiolive.data.Pricing
import com.example.qwenaudiolive.data.UsageBar
import com.example.qwenaudiolive.data.UsageMetric
import com.example.qwenaudiolive.data.UsagePeriod
import com.example.qwenaudiolive.data.UsageRecord
import com.example.qwenaudiolive.data.UsageShare
import com.example.qwenaudiolive.data.UsageStats
import com.example.qwenaudiolive.data.UsageSummary
import com.example.qwenaudiolive.design.IosFont
import com.example.qwenaudiolive.design.Mono
import com.example.qwenaudiolive.design.Theme
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.JsonValue
import com.example.qwenaudiolive.ui.diag.DiagnosticsExport
import com.example.qwenaudiolive.ui.theme.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

@Composable
fun UsageScreen(graph: AppGraph, live: LiveUiState, onOpenLive: () -> Unit) {
    val records by graph.usage.records.collectAsState()
    val context = LocalContext.current
    val config by graph.settings.config.collectAsState()
    var period by remember { mutableStateOf(UsagePeriod.MONTH) }
    var metric by remember { mutableStateOf(UsageMetric.COST) }
    var selectedBar by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<UsageRecord?>(null) }
    val today = remember { java.time.LocalDate.now() }
    val summary = remember(records, period) { UsageStats.aggregate(records, period) }
    val filteredRecords = remember(records, period, today) {
        UsageStats.filter(records, period, Instant.now(), ZoneId.systemDefault()).sortedByDescending { it.endedAt }
    }
    // Use the price snapshot captured at session start (same source as the ledger record), so
    // editing settings mid-session or after closing never changes the displayed estimate.
    val livePricing = remember(live.sessionPricing, live.region, config) { live.sessionPricing ?: Pricing.snapshot(config, live.region) }
    val liveSessionCost = if (live.isDemo) 0.0 else Pricing.sessionCost(live.usage.activeSeconds, live.usage.pausedSeconds, livePricing)
    val liveBackendCost = if (live.isDemo) 0.0 else Pricing.backendCost(live.backendUsage, livePricing)

    Box(Modifier.fillMaxSize().background(Theme.Surface.grouped).statusBarsPadding()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item("top") { TopBar("用量", "本地账本 · 按刊例价估算") }
            if (live.active || live.usage.hasAny || live.backendUsage.totalTokens > 0) {
                item("live") {
                    Box(Modifier.padding(horizontal = 14.dp)) {
                        CardBox {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(8.dp).clip(RoundedCornerShape(50)).background(if (live.isDemo) Color(0xFF4E9A8C) else Color(0xFF3F8F72)))
                                Spacer(Modifier.width(7.dp))
                                T(if (live.isDemo) "离线演示实时用量（不记账）" else if (live.active) "当前会话实时用量" else "最近会话用量（已结束）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, Modifier.weight(1f))
                                Pill(if (live.usageFinal) "最终" else if (live.usageUnconfirmed) "未确认" else "约 5 秒更新", if (live.usageFinal) Color(0xFF3F8F72) else Color(0xFFAE7D53))
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                LiveFigure("活跃", Pricing.seconds(live.usage.activeSeconds), Modifier.weight(1f))
                                LiveFigure("待机", Pricing.seconds(live.usage.pausedSeconds), Modifier.weight(1f))
                                LiveFigure("总计", Pricing.seconds(live.usage.totalSeconds), Modifier.weight(1f))
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                LiveFigure("会话估算", if (live.isDemo) "不计费" else Pricing.money(liveSessionCost), Modifier.weight(1f))
                                LiveFigure("后台 Token", Pricing.tokens(live.backendUsage.totalTokens) + when {
                                    live.backendUsage.totalTokens <= 0 -> ""
                                    live.isDemo -> "（模拟）"
                                    else -> "（${Pricing.money(liveBackendCost)}）"
                                }, Modifier.weight(1f))
                            }
                            T(
                                "上下文 ${live.contextRatio?.let { "${(it * 100).toInt()}%" } ?: "—"} · 首包 ${live.firstOutputLatencyMs?.let { "${it}ms" } ?: "—"} · 配置 ${live.configLatencyMs?.let { "${it}ms" } ?: "—"} · ${live.transport.label}",
                                IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 6.dp),
                            )
                            if (live.active) {
                                QButton("返回对话", onOpenLive, compact = true, primary = false, icon = Icons.Rounded.GraphicEq, modifier = Modifier.padding(top = 8.dp))
                            }
                        }
                    }
                }
            }
            if (graph.usage.recoveredDraft != null) {
                item("recovered") {
                    Box(Modifier.padding(horizontal = 14.dp)) {
                        CardBox(color = Color(0xFFFFF4D6), edge = Color(0xFFF0D9A8), padding = 10.dp) {
                            T("上次会话未收到 session.closed，已用最后快照自动落账并标记为“未确认”。", IosFont.caption, Color(0xFF6B4B00))
                        }
                    }
                }
            }
            item("controls") {
                Column(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SegmentedPicker(UsagePeriod.entries.map { it.key to it.label }, period.key, { period = UsagePeriod.of(it); selectedBar = null })
                    SegmentedPicker(UsageMetric.entries.map { it.key to it.label }, metric.key, { metric = UsageMetric.of(it); selectedBar = null })
                }
            }
            if (summary.isEmpty && records.isEmpty()) {
                item("empty") {
                    Box(Modifier.padding(horizontal = 14.dp)) {
                        CardBox {
                            EmptyState(
                                "还没有用量记录",
                                "完成一次真实会话（WebSocket / WebRTC / AOQ）后，最终时长、费用估算与后台 Token 会记录在这里；离线演示不记账。",
                                Icons.Rounded.BarChart,
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                                QButton("去开始一次对话", onOpenLive, compact = true, icon = Icons.Rounded.GraphicEq)
                            }
                        }
                    }
                }
            } else {
                item("figures") {
                    Box(Modifier.padding(horizontal = 14.dp)) {
                        FiguresCard(summary, metric, selectedBar, onPickMetric = { metric = it }, onPickBar = { selectedBar = it }, bars = summary.bars, onOpenLive = onOpenLive)
                    }
                }
                if (summary.sessions > 0) {
                    item("shares") {
                        Box(Modifier.padding(horizontal = 14.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                BreakdownCard("按传输", UsageStats.sorted(summary.byTransport, metric), metric, summary.metricValue(metric))
                                BreakdownCard("按委派模式", UsageStats.sorted(summary.byMode, metric), metric, summary.metricValue(metric))
                                BreakdownCard("按音色", UsageStats.sorted(summary.byVoice, metric), metric, summary.metricValue(metric))
                            }
                        }
                    }
                }
                item("quota") {
                    Box(Modifier.padding(horizontal = 14.dp)) {
                        QuotaCard(summary)
                    }
                }
                item("sessions_head") {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        T("会话记录", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.secondary, Modifier.weight(1f))
                        T("${filteredRecords.size} 条 · 点击查看明细", IosFont.caption2, Theme.Text.secondary)
                    }
                }
                if (filteredRecords.isEmpty()) {
                    item("no_sessions") {
                        Box(Modifier.padding(horizontal = 14.dp)) {
                            CardBox { T("该时间范围内没有会话记录。", IosFont.footnote, Theme.Text.secondary) }
                        }
                    }
                } else {
                    items(filteredRecords, key = { it.id }) { r ->
                        Box(Modifier.padding(horizontal = 14.dp)) {
                            SessionRow(r, metric, onClick = { detail = r })
                        }
                    }
                }
                item("disclaimer") {
                    T(
                        "费用按公开刊例价估算（qwen-audio-4-live：北京 ¥0.003/¥0.0015 每秒，新加坡 ¥0.004740/¥0.002370 每秒；后台模型默认单价见设置），不含免费额度、折扣或缓存优惠，最终以千问控制台账单为准。数据仅保存在本机。",
                        IosFont.caption2, Theme.Text.secondary, Modifier.padding(horizontal = 18.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
    detail?.let { r ->
        UsageDetailSheet(r, onDismiss = { detail = null }, onCopy = {
            DiagnosticsExport.copyText(context, "Qwen Audio Live 用量记录", r.toJson().prettyText)
        })
    }
}

@Composable
private fun LiveFigure(title: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        T(title, IosFont.caption2, Theme.Text.secondary)
        T(value, IosFont.callout.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, maxLines = 1)
    }
}

@Composable
private fun FiguresCard(
    summary: UsageSummary, metric: UsageMetric, picked: String?,
    onPickMetric: (UsageMetric) -> Unit, onPickBar: (String?) -> Unit,
    bars: List<UsageBar>, onOpenLive: () -> Unit,
) {
    val bar = bars.firstOrNull { it.id == picked }
    CardBox {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Figure("估算费用" + (bar?.let { " · ${it.label}" } ?: ""), if (bar != null) Pricing.money(bar.cost) else Pricing.money(summary.totalCost), metric == UsageMetric.COST, Modifier.weight(1f)) { onPickMetric(UsageMetric.COST) }
            Figure("时长" + (bar?.let { " · ${it.label}" } ?: ""), if (bar != null) Pricing.seconds(bar.seconds) else Pricing.seconds(summary.totalSeconds), metric == UsageMetric.TIME, Modifier.weight(1f)) { onPickMetric(UsageMetric.TIME) }
            Figure("后台 Token" + (bar?.let { " · ${it.label}" } ?: ""), Pricing.tokens((bar?.tokens ?: summary.backendTotalTokens)), metric == UsageMetric.TOKENS, Modifier.weight(1f)) { onPickMetric(UsageMetric.TOKENS) }
        }
        if (bars.size > 1) {
            Spacer(Modifier.height(10.dp))
            UsageBars(bars, metric, picked, onPickBar)
        }
        Spacer(Modifier.height(10.dp))
        Hairline()
        Spacer(Modifier.height(8.dp))
        FigureLine("会话数", "${summary.sessions}")
        FigureLine("活跃 / 待机", "${Pricing.seconds(summary.activeSeconds)} / ${Pricing.seconds(summary.pausedSeconds)}")
        FigureLine("会话时长费", Pricing.money(summary.sessionCost))
        FigureLine("后台 Token（输入 / 输出 / 总计）", "${Pricing.tokens(summary.backendInputTokens)} / ${Pricing.tokens(summary.backendOutputTokens)} / ${Pricing.tokens(summary.backendTotalTokens)}")
        FigureLine("后台 Token 估算", Pricing.money(summary.backendCost) + if (summary.backendTotalTokens > 0 && summary.backendCost == 0.0) "（未配置单价）" else "")
        if (summary.unconfirmedSeconds > 0) FigureLine("其中未确认时长", Pricing.seconds(summary.unconfirmedSeconds))
    }
}

@Composable
private fun Figure(title: String, value: String, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(10.dp))
            .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onClick() }
            .padding(vertical = 4.dp),
    ) {
        T(title, IosFont.caption2, Theme.Text.secondary, maxLines = 1)
        T(value, IosFont.title3.copy(fontWeight = FontWeight.SemiBold), if (on) Theme.Text.primary else Theme.Text.secondary, Modifier.padding(top = 2.dp), maxLines = 1)
        Box(Modifier.padding(top = 3.dp).width(22.dp).height(2.dp).clip(RoundedCornerShape(2.dp)).background(if (on) Theme.P.primary.value else Color.Transparent))
    }
}

@Composable
private fun FigureLine(title: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        T(title, IosFont.footnote, Theme.Text.primary, Modifier.weight(1f))
        T(value, IosFont.footnote.copy(fontWeight = FontWeight.Medium), Theme.Text.secondary, maxLines = 1)
    }
}

@Composable
private fun UsageBars(bars: List<UsageBar>, metric: UsageMetric, picked: String?, pick: (String?) -> Unit) {
    val dark = com.example.qwenaudiolive.design.LocalDark.current
    val top = bars.maxOfOrNull { UsageStats.barValue(it, metric) } ?: 0.0
    val ink = Theme.P.ctlFg.resolve(dark)
    val on = Theme.P.primary.resolve(dark)
    val above = Theme.P.line2.resolve(dark)
    val below = Theme.P.border.resolve(dark)
    val now by rememberUpdatedState(picked)
    val report by rememberUpdatedState(pick)
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            T("点击柱状图查看该时段", IosFont.caption2, Theme.Text.secondary, Modifier.weight(1f))
            if (picked != null) T("已选 ${bars.firstOrNull { it.id == picked }?.label ?: picked} · 点击取消", IosFont.caption2, Theme.Text.secondary)
        }
        Spacer(Modifier.height(4.dp))
        Box(
            Modifier.fillMaxWidth().height(112.dp)
                .pointerInput(bars) {
                    detectTapGestures { p ->
                        val i = ((p.x / size.width) * bars.size).toInt().coerceIn(0, bars.size - 1)
                        val id = bars[i].id
                        report(if (id == now) null else id)
                    }
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val slot = size.width / bars.size
                val gap = min(2.dp.toPx(), slot * 0.3f)
                val w = min(22.dp.toPx(), slot - gap)
                val r = CornerRadius(min(4.dp.toPx(), w / 2))
                val hair = max(1f, 0.5.dp.toPx())
                drawRect(above, Offset.Zero, Size(size.width, hair))
                bars.forEachIndexed { i, b ->
                    val v = UsageStats.barValue(b, metric)
                    if (v <= 0.0 || top <= 0.0) return@forEachIndexed
                    val h = max(2.dp.toPx(), (size.height * v / top).toFloat())
                    val x = slot * i + (slot - w) / 2
                    val shape = Path().apply { addRoundRect(RoundRect(Rect(x, size.height - h, x + w, size.height), topLeft = r, topRight = r)) }
                    drawPath(shape, if (b.id == picked) on else ink, alpha = if (picked == null || b.id == picked) 1f else 0.35f)
                }
                drawRect(below, Offset(0f, size.height - hair), Size(size.width, hair))
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            T(bars.first().label, IosFont.caption2, Theme.Text.secondary, Modifier.weight(1f))
            T(bars.last().label, IosFont.caption2, Theme.Text.secondary)
        }
    }
}

@Composable
private fun BreakdownCard(title: String, shares: List<UsageShare>, metric: UsageMetric, total: Double) {
    if (shares.isEmpty()) return
    CardBox {
        T(title, IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
        Spacer(Modifier.height(4.dp))
        for (s in shares) {
            val value = UsageStats.shareValue(s, metric)
            val frac = UsageStats.fraction(value, total)
            Column(Modifier.padding(vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    T(s.label, IosFont.footnote, Theme.Text.primary, Modifier.weight(1f), maxLines = 1)
                    T(UsageStats.metricText(value, metric), IosFont.footnote.copy(fontWeight = FontWeight.Medium), Theme.Text.primary)
                }
                Spacer(Modifier.height(3.dp))
                Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(4.dp)).background(Theme.P.muted.value)) {
                    if (frac > 0f) Box(Modifier.fillMaxWidth(frac.coerceAtLeast(0.02f)).height(4.dp).clip(RoundedCornerShape(4.dp)).background(Theme.P.primary.value))
                }
                T("${s.sessions} 次 · ${Pricing.seconds(s.seconds)} · ${Pricing.tokens(s.tokens)} tokens", IosFont.caption2, Theme.Text.secondary, Modifier.padding(top = 2.dp))
            }
        }
    }
}

@Composable
private fun QuotaCard(summary: UsageSummary) {
    val used = summary.beijingFreeQuotaUsedSeconds
    val quota = summary.beijingFreeQuotaSeconds
    val frac = (used / quota).coerceIn(0.0, 1.0).toFloat()
    CardBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            T("北京 4-live 免费额度本机参考", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, Modifier.weight(1f))
            Pill("非账单", Color(0xFF5B7FBF))
        }
        Spacer(Modifier.height(6.dp))
        T("已累计 ${Pricing.seconds(used)} / 36,000 秒（按本机全部北京会话估算）", IosFont.caption, Theme.Text.secondary)
        Spacer(Modifier.height(4.dp))
        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(6.dp)).background(Theme.P.muted.value)) {
            if (frac > 0f) Box(Modifier.fillMaxWidth(frac.coerceAtLeast(0.01f)).height(6.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFF4E9A8C)))
        }
        T("免费额度以平台账户为准（北京 36,000 秒、90 天有效）；新加坡无新用户免费额度。本卡片不能用于对账。", IosFont.caption2, Theme.Text.secondary, Modifier.padding(top = 5.dp))
    }
}

@Composable
private fun SessionRow(r: UsageRecord, metric: UsageMetric, onClick: () -> Unit) {
    val startFmt = remember { DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()) }
    val (color, label) = when {
        !r.confirmed -> Color(0xFFAE7D53) to "未确认"
        r.closeReason == "close_requested" -> Color(0xFF3F8F72) to "已确认"
        else -> Color(0xFF8A6100) to r.closeReasonLabel
    }
    CardBox(modifier = Modifier.clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onClick() }, padding = 12.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            T(startFmt.format(Instant.ofEpochMilli(r.startedAt)), IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, Modifier.weight(1f))
            Pill(label, color)
        }
        T("${r.transport.label} · ${r.delegation.label} · ${r.modelVariant} · ${com.example.qwenaudiolive.core.protocol.Voices.display(r.voice)}", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 3.dp), maxLines = 1)
        Row(Modifier.padding(top = 5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            T("时长 ${Pricing.seconds(r.totalSeconds)}", IosFont.caption, Theme.Text.primary)
            T("费用 ${Pricing.money(r.totalCost)}", IosFont.caption, Theme.Text.primary)
            if (r.backendTotalTokens > 0) T("Token ${Pricing.tokens(r.backendTotalTokens)}", IosFont.caption, Theme.Text.primary)
        }
        T("活跃 ${Pricing.seconds(r.activeSeconds)} / 待机 ${Pricing.seconds(r.pausedSeconds)} · 后台 ${r.backendResponses} 轮 · 委派 ${r.delegations} · 工具 ${r.frontToolCalls + r.backendToolCalls}", IosFont.caption2, Theme.Text.secondary, Modifier.padding(top = 3.dp))
    }
}

@Composable
private fun UsageDetailSheet(r: UsageRecord, onDismiss: () -> Unit, onCopy: () -> Unit) {
    val startFmt = remember { DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()) }
    QSheet("用量明细", onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 18.dp).padding(bottom = 20.dp).verticalScroll(rememberScrollState())) {
            CardBox {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    T(if (r.confirmed) "最终用量已确认" else "未确认（使用最后快照）", IosFont.headline, Theme.Text.primary, Modifier.weight(1f))
                    Pill(r.closeReasonLabel, if (r.confirmed) Color(0xFF3F8F72) else Color(0xFFAE7D53))
                }
                DetailLine("开始", startFmt.format(Instant.ofEpochMilli(r.startedAt)))
                DetailLine("结束", startFmt.format(Instant.ofEpochMilli(r.endedAt)))
                DetailLine("trace / sid", "${r.trace} / ${r.sid ?: "—"}")
                DetailLine("地域 / 传输", "${r.region.label} / ${r.transport.label}")
                DetailLine("模型 / 模式", "qwen-audio-4-live · ${r.modelVariant} / ${r.delegation.label}")
                DetailLine("音色", com.example.qwenaudiolive.core.protocol.Voices.display(r.voice))
                r.backendModel?.let { DetailLine("后台模型", it) }
            }
            Spacer(Modifier.height(10.dp))
            CardBox {
                T("时长与费用", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                DetailLine("活跃时长", "${"%.2f".format(Locale.US, r.activeSeconds)} 秒 × ¥${r.activeRate}/秒")
                DetailLine("待机时长", "${"%.2f".format(Locale.US, r.pausedSeconds)} 秒 × ¥${r.pausedRate}/秒")
                DetailLine("总时长", "${"%.2f".format(Locale.US, r.totalSeconds)} 秒")
                DetailLine("会话费用", Pricing.moneyExact(r.sessionCost))
                DetailLine("后台 Token（输入 / 输出 / 总）", "${r.backendInputTokens} / ${r.backendOutputTokens} / ${r.backendTotalTokens}（${r.backendResponses} 轮）")
                DetailLine("后台单价（每百万）", if (r.backendRated) "¥${r.backendInputRate} / ¥${r.backendOutputRate}" else "未定价")
                DetailLine("后台费用", if (r.backendRated) Pricing.moneyExact(r.backendCost) else "—")
                DetailLine("合计估算", Pricing.moneyExact(r.totalCost))
                T("按公开刊例价估算，不含免费额度与折扣；最终以千问控制台账单为准。", IosFont.caption2, Theme.Text.secondary, Modifier.padding(top = 4.dp))
            }
            Spacer(Modifier.height(10.dp))
            CardBox {
                T("连接与诊断", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                DetailLine("配置生效延迟", r.configLatencyMs?.let { "${it} ms" } ?: "—")
                DetailLine("首包延迟（就绪→首回复）", r.firstAudioLatencyMs?.let { "${it} ms" } ?: "—")
                DetailLine("委派 / 前台工具 / 后台工具", "${r.delegations} / ${r.frontToolCalls} / ${r.backendToolCalls}")
                DetailLine("错误次数", "${r.errors}")
                DetailLine("网络字节（发 / 收）", "${r.bytesSent} / ${r.bytesReceived}")
                r.networkNote?.let { DetailLine("网络统计口径", it) }
                DetailLine("关闭原因", "${r.closeReason ?: "—"}（${r.closeReasonLabel}）")
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QButton("复制 JSON", onCopy, compact = true, icon = Icons.Rounded.ContentCopy)
                QButton("关闭", onDismiss, compact = true, primary = false)
            }
        }
    }
}

@Composable
private fun DetailLine(title: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        T(title, IosFont.caption, Theme.Text.secondary, Modifier.width(150.dp))
        T(value, IosFont.caption.copy(fontFamily = Mono), Theme.Text.primary, Modifier.weight(1f))
    }
}
