package com.example.qwenaudiolive.ui.diag

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.qwenaudiolive.AppGraph
import com.example.qwenaudiolive.design.IosFont
import com.example.qwenaudiolive.design.Mono
import com.example.qwenaudiolive.design.Theme
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.LogEntry
import com.example.qwenaudiolive.support.LogLevel
import com.example.qwenaudiolive.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private enum class LogRange(val key: String, val label: String, val hours: Long?) {
    H1("1h", "最近 1 小时", 1),
    H6("6h", "最近 6 小时", 6),
    H24("24h", "最近 24 小时", 24),
    ALL("all", "全部", null),
    CUSTOM("custom", "自定义", null),
}

@Composable
fun LogScreen(graph: AppGraph, initialTrace: String?, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var range by remember { mutableStateOf(if (initialTrace != null) LogRange.H24 else LogRange.ALL) }
    var customFrom by remember { mutableStateOf<Instant?>(null) }
    var customTo by remember { mutableStateOf<Instant?>(null) }
    var entries by remember { mutableStateOf<List<LogEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var traceFilter by remember { mutableStateOf(initialTrace.orEmpty()) }
    var onlyErrors by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var paused by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    fun bounds(): Pair<Instant?, Instant?> = when (range) {
        LogRange.H1 -> Instant.now().minus(Duration.ofHours(1)) to null
        LogRange.H6 -> Instant.now().minus(Duration.ofHours(6)) to null
        LogRange.H24 -> Instant.now().minus(Duration.ofHours(24)) to null
        LogRange.ALL -> null to null
        LogRange.CUSTOM -> customFrom to customTo
    }

    suspend fun refresh() {
        val (from, to) = bounds()
        val loaded = withContext(Dispatchers.IO) {
            runCatching { Diag.range(from, to) }.getOrDefault(emptyList()).ifEmpty {
                if (from == null && to == null) Diag.entries() else emptyList()
            }
        }
        entries = loaded
        loading = false
    }

    LaunchedEffect(range, customFrom, customTo) {
        loading = true
        refresh()
    }
    LaunchedEffect(range, customFrom, customTo, paused) {
        while (isActive && !paused) {
            delay(2000)
            refresh()
        }
    }

    val filtered = remember(entries, traceFilter, onlyErrors, query) {
        entries.filter { e ->
            (traceFilter.isBlank() || e.trace == traceFilter.trim()) &&
                (!onlyErrors || e.level == LogLevel.ERROR) &&
                (query.isBlank() || e.msg.contains(query.trim(), true) || e.event.contains(query.trim(), true) ||
                    e.cat.contains(query.trim(), true) || e.toLine().contains(query.trim(), true))
        }.sortedByDescending { it.at }
    }

    fun pickCustom() {
        val now = LocalDateTime.now()
        fun pick(title: String, initial: LocalDateTime, then: (LocalDateTime) -> Unit) {
            DatePickerDialog(context, { _, y, m, d ->
                TimePickerDialog(context, { _, h, min -> then(LocalDateTime.of(y, m + 1, d, h, min)) }, initial.hour, initial.minute, true).apply { setTitle(title) }.show()
            }, initial.year, initial.monthValue - 1, initial.dayOfMonth).apply { setTitle(title); datePicker.maxDate = System.currentTimeMillis() }.show()
        }
        val zone = ZoneId.systemDefault()
        pick("开始日期", now.minusHours(1)) { a ->
            pick("结束日期", now) { b ->
                val from = a.atZone(zone).toInstant()
                val to = b.atZone(zone).toInstant().plusSeconds(59)
                if (to.isAfter(from)) {
                    customFrom = from; customTo = to; range = LogRange.CUSTOM
                } else {
                    customFrom = to; customTo = from; range = LogRange.CUSTOM
                }
            }
        }
    }

    Column(Modifier.fillMaxSize().background(Theme.Surface.background).statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 12.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconCircleButton(Icons.Rounded.ArrowBack, "返回", onClose)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                T("日志与诊断", IosFont.title3.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                T("${filtered.size}/${entries.size} 条 · 每行 JSONL · trace 可关联", IosFont.caption, Theme.Text.secondary)
            }
            IconCircleButton(Icons.Rounded.Refresh, "刷新", {
                scope.launch { loading = true; refresh(); notice = "已刷新 ${entries.size} 条" }
            }, size = 36.dp)
            Spacer(Modifier.width(4.dp))
            IconCircleButton(Icons.Rounded.ContentCopy, "复制诊断摘要", {
                scope.launch {
                    val text = DiagnosticsExport.brief(context, graph, bounds().first, bounds().second)
                    DiagnosticsExport.copyText(context, "Qwen Audio Live 诊断摘要", text)
                    notice = "已复制诊断摘要到剪贴板"
                }
            }, size = 36.dp)
            Spacer(Modifier.width(4.dp))
            IconCircleButton(Icons.Rounded.Share, "导出诊断包", {
                scope.launch {
                    notice = "正在生成诊断包…"
                    runCatching {
                        val built = DiagnosticsExport.build(context, graph, bounds().first, bounds().second)
                        DiagnosticsExport.share(context, built.file)
                        notice = "已生成 ${built.file.name}（${built.entries.size} 条，含 summary.md）"
                    }.onFailure { notice = "导出失败：${it.message}" }
                }
            }, size = 36.dp, background = Theme.P.primary.value, tint = Theme.P.primaryForeground.value)
        }
        notice?.let {
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = 4.dp)) {
                Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Theme.P.muted.value).padding(horizontal = 10.dp, vertical = 6.dp)) {
                    T(it, IosFont.caption, Theme.Text.secondary)
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
            // Five range chips overflow narrow (360dp) screens; scroll horizontally so "自定义" stays reachable.
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                for (r in LogRange.entries) {
                    val on = r == range
                    Box(
                        Modifier.clip(RoundedCornerShape(50))
                            .background(if (on) Theme.P.primary.value else Theme.P.muted.value)
                            .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) {
                                if (r == LogRange.CUSTOM) pickCustom() else range = r
                            }.padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        T(r.label, IosFont.caption.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal), if (on) Theme.P.primaryForeground.value else Theme.Text.primary, maxLines = 1)
                    }
                }
            }
            if (range == LogRange.CUSTOM && customFrom != null && customTo != null) {
                T("${fmtInstant(customFrom!!)} → ${fmtInstant(customTo!!)}", IosFont.caption2, Theme.Text.secondary, Modifier.padding(top = 4.dp))
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QTextField(
                    value = traceFilter, onValueChange = { traceFilter = it.filter { c -> c.isLetterOrDigit() }.take(12) },
                    placeholder = "按诊断编号 trace 过滤", modifier = Modifier.weight(1f), singleLine = true, mono = true,
                )
                QTextField(
                    value = query, onValueChange = { query = it },
                    placeholder = "搜索事件/中文说明", modifier = Modifier.weight(1f), singleLine = true,
                )
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                T("仅错误", IosFont.caption, Theme.Text.primary)
                Spacer(Modifier.width(6.dp))
                Switch(
                    checked = onlyErrors, onCheckedChange = { onlyErrors = it }, modifier = Modifier.height(30.dp),
                    colors = SwitchDefaults.colors(checkedThumbColor = Theme.P.primaryForeground.value, checkedTrackColor = Theme.P.primary.value, uncheckedTrackColor = Theme.P.muted.value, uncheckedThumbColor = Theme.P.mutedForeground.value),
                )
                Spacer(Modifier.width(12.dp))
                T("暂停实时刷新", IosFont.caption, Theme.Text.primary)
                Spacer(Modifier.width(6.dp))
                Switch(
                    checked = paused, onCheckedChange = { paused = it }, modifier = Modifier.height(30.dp),
                    colors = SwitchDefaults.colors(checkedThumbColor = Theme.P.primaryForeground.value, checkedTrackColor = Theme.P.primary.value, uncheckedTrackColor = Theme.P.muted.value, uncheckedThumbColor = Theme.P.mutedForeground.value),
                )
                Spacer(Modifier.weight(1f))
                if (traceFilter.isNotEmpty()) {
                    T("清除 trace", IosFont.caption.copy(fontWeight = FontWeight.SemiBold), Color(0xFF5B7FBF), Modifier.clickable(
                        indication = null, interactionSource = remember { MutableInteractionSource() }) { traceFilter = "" })
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Theme.P.line2.value).padding(top = 6.dp))
        if (loading && entries.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                androidx.compose.material3.CircularProgressIndicator(color = Theme.Text.primary, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
            }
        } else if (filtered.isEmpty()) {
            EmptyState(
                "没有符合条件的日志",
                if (traceFilter.isNotBlank()) "诊断编号 ${traceFilter} 在当前时间范围内没有记录；可切到“全部”。" else "当前时间范围内没有日志；可切换范围或先连接一次会话。",
                Icons.Rounded.ContentCopy,
            )
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(filtered, key = { idx, e -> if (e.seq > 0) logKey(e) else "old-$idx-${logKey(e)}" }) { _, e ->
                    LogRow(e, expanded = expanded == logKey(e), recordText = Diag.recordText,
                        onToggle = { expanded = if (expanded == logKey(e)) null else logKey(e) },
                        onCopy = {
                            DiagnosticsExport.copySingle(context, e, Diag.recordText)
                            notice = "已复制单条事件（已脱敏）"
                        })
                }
            }
        }
        T(
            DiagnosticsExport.adbHint(),
            style = IosFont.caption2.copy(fontFamily = Mono),
            color = Theme.Text.tertiary,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        )
    }
}

private fun logKey(e: LogEntry): String =
    if (e.seq > 0) "${e.at.toEpochMilli()}-${e.seq}" else "${e.at.toEpochMilli()}-${e.monoMs}-${e.event}-${e.msg.hashCode()}"
private val fullFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
private fun fmtInstant(i: Instant): String = fullFmt.format(i)

@Composable
private fun LogRow(e: LogEntry, expanded: Boolean, recordText: Boolean, onToggle: () -> Unit, onCopy: () -> Unit) {
    val dark = com.example.qwenaudiolive.design.LocalDark.current
    val color = when (e.level) {
        LogLevel.ERROR -> Theme.P.destructive.resolve(dark)
        LogLevel.WARN -> Color(0xFF8A6100)
        else -> Theme.Text.primary
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Theme.P.card.resolve(dark))
            .border(1.dp, if (e.level == LogLevel.ERROR) color.copy(alpha = 0.45f) else Theme.P.border.resolve(dark), RoundedCornerShape(12.dp))
            .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onToggle() }
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            T(e.localStamp(), IosFont.caption2.copy(fontFamily = Mono), Theme.Text.tertiary, maxLines = 1)
            T(e.level.label, IosFont.caption2.copy(fontWeight = FontWeight.SemiBold), color, maxLines = 1)
            Pill(e.cat, Color(0xFF5B7FBF))
            if (!e.trace.isNullOrEmpty()) T("trace=${e.trace}", IosFont.caption2.copy(fontFamily = Mono), Theme.Text.tertiary, maxLines = 1)
            Spacer(Modifier.weight(1f))
            T(e.event, IosFont.caption2.copy(fontFamily = Mono), Theme.Text.secondary, maxLines = 1)
        }
        T(e.msg, IosFont.caption, color, Modifier.padding(top = 4.dp), maxLines = if (expanded) Int.MAX_VALUE else 3)
        if (expanded) {
            Spacer(Modifier.height(6.dp))
            Hairline()
            Spacer(Modifier.height(6.dp))
            val raw = com.example.qwenaudiolive.support.Redactor.redactValue(e.toJson(), recordText)
            MonoBlock(raw.prettyText, maxHeight = 320.dp)
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QButton("复制此条（脱敏）", onCopy, compact = true, primary = false, icon = Icons.Rounded.ContentCopy)
                if (!e.trace.isNullOrEmpty()) T("trace ${e.trace} · 与诊断编号对应", IosFont.caption2.copy(fontFamily = Mono), Theme.Text.tertiary, Modifier.align(Alignment.CenterVertically))
            }
        }
    }
}
