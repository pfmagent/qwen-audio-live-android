package com.example.qwenaudiolive.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.qwenaudiolive.AppGraph
import com.example.qwenaudiolive.core.protocol.Appearance
import com.example.qwenaudiolive.core.session.LiveUiState
import com.example.qwenaudiolive.data.Pricing
import com.example.qwenaudiolive.data.UsageStats
import com.example.qwenaudiolive.design.IosFont
import com.example.qwenaudiolive.design.Mono
import com.example.qwenaudiolive.design.Theme
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.Platform
import com.example.qwenaudiolive.ui.diag.DiagnosticsExport
import com.example.qwenaudiolive.ui.theme.*
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun SettingsScreen(graph: AppGraph, live: LiveUiState, onOpenConfig: () -> Unit, onOpenLogs: () -> Unit) {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val config by graph.settings.config.collectAsState()
    val key by graph.settings.apiKey.collectAsState()
    val remember by graph.settings.rememberKey.collectAsState()
    val records by graph.usage.records.collectAsState()
    val cloned by graph.voices.records.collectAsState()
    val scope = rememberCoroutineScope()
    var confirmClearUsage by remember { mutableStateOf(false) }
    var confirmClearLogs by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var pricingNotice by remember { mutableStateOf<String?>(null) }
    var inputRate by remember { mutableStateOf(config.backendInputRate?.toString() ?: "") }
    var outputRate by remember { mutableStateOf(config.backendOutputRate?.toString() ?: "") }
    val dark = com.example.qwenaudiolive.design.LocalDark.current

    Box(Modifier.fillMaxSize().background(Theme.Surface.grouped).statusBarsPadding().imePadding()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item("top") { TopBar("设置", "外观 · 鉴权 · 日志诊断 · 计费与数据") }
            notice?.let { n ->
                item("notice") {
                    Box(Modifier.padding(horizontal = 14.dp)) {
                        CardBox(padding = 10.dp) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                T(n, IosFont.caption, Theme.Text.primary, Modifier.weight(1f))
                                T("知道了", IosFont.caption.copy(fontWeight = FontWeight.SemiBold), Color(0xFF5B7FBF), Modifier.padding(start = 8.dp).clip(RoundedCornerShape(8.dp)).background(Theme.P.muted.value).clickable { notice = null }.padding(horizontal = 8.dp, vertical = 3.dp))
                            }
                        }
                    }
                }
            }
            item("appearance") {
                Box(Modifier.padding(horizontal = 14.dp)) {
                    CardBox {
                        SectionHeader("外观")
                        ChoiceChips(Appearance.entries.map { it.key to it.label }, config.appearance.key, { k -> graph.settings.update { it.copy(appearance = Appearance.of(k)) } })
                        T("深浅色跟随 Magpie 设计 tokens；设置立即生效。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 6.dp))
                    }
                }
            }
            item("key") {
                Box(Modifier.padding(horizontal = 14.dp)) {
                    CardBox {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            T("API Key 与连接配置", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, Modifier.weight(1f))
                            Pill(if (key.isNotBlank()) "已配置" else "未配置", if (key.isNotBlank()) Color(0xFF3F8F72) else Color(0xFFAE7D53))
                        }
                        T(
                            if (key.isBlank()) "尚未填写 Key；可先使用离线演示，或打开会话配置填写。" else "Key 已配置（${key.length} 字符，${if (remember) "AndroidKeyStore 加密保存" else "仅本次内存"}）；不会显示、写入日志或诊断包。",
                            IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 4.dp),
                        )
                        T("当前：${config.region.label} · ${config.transport.label} · ${config.delegation.label} · ${com.example.qwenaudiolive.core.protocol.Voices.display(config.voice)}", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 3.dp))
                        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            QButton("打开会话配置", onOpenConfig, compact = true, icon = Icons.Rounded.Info)
                            if (key.isNotBlank()) QButton("清除 Key", { graph.settings.clearKey(); notice = "已清除 API Key" }, compact = true, primary = false)
                        }
                        T("正式应用不要把长期 Key 放入 APK：请通过服务端代理或临时 Key 调用。", IosFont.caption2, Color(0xFF8A6100), Modifier.padding(top = 6.dp))
                    }
                }
            }
            item("logging") {
                Box(Modifier.padding(horizontal = 14.dp)) {
                    CardBox {
                        SectionHeader("日志与诊断（AI 可分析 JSONL）")
                        SettingSwitchRow(
                            "记录对话文本（只写本机）",
                            "开启后字幕/工具参数以截断形式写入 JSONL；关闭后仅保留长度与哈希。Key、AOQ 凭证、SDP、音频 base64 永不记录。",
                            config.recordTextLogs,
                            { on -> graph.settings.update { it.copy(recordTextLogs = on) }; Diag.recordText = on; notice = if (on) "已开启文本片段记录（仅本地）" else "已关闭对话文本记录" },
                        )
                        SettingSwitchRow(
                            "调试级别日志（DEBUG）",
                            "包含音频统计、字幕增量、ICE 细节等；排查问题时可临时开启。",
                            config.debugLogs,
                            { on -> graph.settings.update { it.copy(debugLogs = on) }; notice = if (on) "已开启 DEBUG 日志" else "已恢复 INFO 日志" },
                        )
                        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            QButton("查看日志", onOpenLogs, compact = true, icon = Icons.Rounded.BugReport)
                            QButton("导出诊断包", {
                                scope.launch {
                                    notice = "正在生成诊断包…"
                                    runCatching {
                                        val b = DiagnosticsExport.build(context, graph, null, null)
                                        DiagnosticsExport.share(context, b.file)
                                        notice = "已生成 ${b.file.name}（${b.entries.size} 条）"
                                    }.onFailure { notice = "导出失败：${it.message}" }
                                }
                            }, compact = true, primary = false, icon = Icons.Rounded.Share)
                            QButton("清空日志", { confirmClearLogs = true }, compact = true, primary = false, icon = Icons.Rounded.Delete)
                        }
                        T("目录：files/diagnostics/events.jsonl；保留 7 天，自动轮转（≤16 MB）。也可在电脑上执行 adb 拉取（见日志页底部）。", IosFont.caption2, Theme.Text.secondary, Modifier.padding(top = 6.dp))
                    }
                }
            }
            item("pricing") {
                Box(Modifier.padding(horizontal = 14.dp)) {
                    CardBox {
                        SectionHeader("计费与单价")
                        T("qwen-audio-4-live 会话（每区域固定刊例价）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                        T("北京：活跃 ¥0.003/秒，待机 ¥0.0015/秒；新加坡：活跃 ¥0.004740/秒，待机 ¥0.002370/秒。免费额度：北京 36,000 秒（90 天，以平台为准）。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 3.dp))
                        Spacer(Modifier.height(8.dp))
                        T("Responses 后台 Token 单价（每百万 Token，CNY）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                        val rate = remember(config.region, config.backendModel, config.useCustomBackendRates, config.backendInputRate, config.backendOutputRate) { Pricing.modelRates(config, config.region) }
                        T(
                            if (rate.rated) "当前模型单价：${config.backendModel.ifBlank { "未设置" }} → 输入 ¥${rate.inputPerM} / 输出 ¥${rate.outputPerM}${if (rate.custom) "（自定义）" else "（内置预设）"}"
                            else "当前后台模型未定价：仅统计 Token 数，费用按 ¥0 估算；可在下方设置自定义单价。",
                            IosFont.caption, if (rate.rated) Theme.Text.secondary else Color(0xFF8A6100), Modifier.padding(top = 3.dp),
                        )
                        if (config.delegation != com.example.qwenaudiolive.core.protocol.DelegationMode.RESPONSES) {
                            T("当前委派模式为「${config.delegation.label}」：后台 Token 单价仅在 Responses 模式下参与计费。", IosFont.caption2, Theme.Text.secondary, Modifier.padding(top = 2.dp))
                        }
                        T("内置预设：qwen4-max 北京 ¥10/¥30、新加坡 ¥10.938/¥32.813；qwen3.8-flash 北京 ¥0.8/¥2.7、新加坡 ¥1.094/¥3.427（国际口径）。实际价格以控制台为准。", IosFont.caption2, Theme.Text.secondary, Modifier.padding(top = 3.dp))
                        SettingSwitchRow("使用自定义后台单价", "关闭则使用对应地域内置预设；未知模型默认不计费。", config.useCustomBackendRates, { on -> graph.settings.update { it.copy(useCustomBackendRates = on) } })
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            QTextField(inputRate, { inputRate = it.filter { c -> c.isDigit() || c == '.' } }, placeholder = "输入 元/百万", modifier = Modifier.weight(1f), singleLine = true, keyboardType = KeyboardType.Decimal, enabled = config.useCustomBackendRates)
                            QTextField(outputRate, { outputRate = it.filter { c -> c.isDigit() || c == '.' } }, placeholder = "输出 元/百万", modifier = Modifier.weight(1f), singleLine = true, keyboardType = KeyboardType.Decimal, enabled = config.useCustomBackendRates)
                        }
                        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            QButton("应用自定义单价", {
                                val i = inputRate.toDoubleOrNull()
                                val o = outputRate.toDoubleOrNull()
                                if (i == null || o == null || i < 0 || o < 0) {
                                    notice = "请输入非负数字"
                                    pricingNotice = "请输入非负数字"
                                } else {
                                    graph.settings.update { it.copy(backendInputRate = i, backendOutputRate = o, useCustomBackendRates = true) }
                                    notice = "已应用自定义后台单价：¥$i / ¥$o 每百万 Token"
                                    pricingNotice = notice
                                }
                            }, compact = true, enabled = config.useCustomBackendRates)
                            QButton("恢复内置预设", {
                                graph.settings.update { it.copy(useCustomBackendRates = false) }
                                notice = "已恢复内置预设单价"
                                pricingNotice = notice
                            }, compact = true, primary = false)
                        }
                        pricingNotice?.let { T(it, IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 6.dp)) }
                    }
                }
            }
            item("data") {
                Box(Modifier.padding(horizontal = 14.dp)) {
                    CardBox {
                        SectionHeader("本机数据")
                        T("用量记录 ${records.size} 条 · 克隆音色记录 ${cloned.size} 个 · 日志文件位于 files/diagnostics/events.jsonl。所有数据仅保存在本机。", IosFont.caption, Theme.Text.secondary)
                        if (graph.usage.recoveredDraft != null) T("已恢复上次未确认会话：${graph.usage.recoveredDraft!!.trace}（${Pricing.seconds(graph.usage.recoveredDraft!!.totalSeconds)}）", IosFont.caption, Color(0xFF8A6100), Modifier.padding(top = 4.dp))
                        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            QButton("清空用量", { confirmClearUsage = true }, compact = true, primary = false, icon = Icons.Rounded.Delete)
                            QButton("清空日志", { confirmClearLogs = true }, compact = true, primary = false, icon = Icons.Rounded.Delete)
                        }
                    }
                }
            }
            item("about") {
                Box(Modifier.padding(horizontal = 14.dp)) {
                    CardBox {
                        SectionHeader("关于")
                        T("Qwen Audio Live 示例应用 ${Platform.versionString}", IosFont.callout.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                        T("独立原生 Android 示例，非千问官方客户端；参考 Alma android-native 技术栈与设计实现。覆盖 qwen-audio-4-live 文档能力、音色复刻与本地用量统计。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 4.dp))
                        T("设备：${Diag.deviceLine}", IosFont.caption2.copy(fontFamily = Mono), Theme.Text.secondary, Modifier.padding(top = 4.dp))
                        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            QButton("Qwen-Audio-Live 文档", { runCatching { uri.openUri("https://platform.qianwenai.com/docs/developer-guides/speech/qwen-audio-live") } }, compact = true, primary = false)
                            QButton("事件参考", { runCatching { uri.openUri("https://platform.qianwenai.com/docs/api-reference/qwen-audio-live/overview") } }, compact = true, primary = false)
                        }
                        T("计费与免费额度按 2026-12-31 文档整理，可能变化；本应用所有费用均为本地估算，不构成账单。", IosFont.caption2, Theme.Text.secondary, Modifier.padding(top = 6.dp))
                    }
                }
            }
        }
    }
    if (confirmClearUsage) {
        AlertDialog(
            onDismissRequest = { confirmClearUsage = false },
            title = { T("清空本机用量记录？") },
            text = { T("将删除 ${records.size} 条会话用量与未完成的草稿，无法恢复。已产生的平台账单不受影响。", IosFont.footnote, Theme.Text.secondary) },
            confirmButton = { TextButton(onClick = { graph.usage.clearAll(); confirmClearUsage = false; notice = "已清空本机用量记录" }) { T("清空", color = Theme.P.destructive.value) } },
            dismissButton = { TextButton(onClick = { confirmClearUsage = false }) { T("取消") } },
            containerColor = Theme.P.background.value,
        )
    }
    if (confirmClearLogs) {
        AlertDialog(
            onDismissRequest = { confirmClearLogs = false },
            title = { T("清空诊断日志？") },
            text = { T("将清空内存与磁盘上的 JSONL 诊断日志（events.jsonl），不影响崩溃报告与用量记录。", IosFont.footnote, Theme.Text.secondary) },
            confirmButton = { TextButton(onClick = { Diag.clear(); confirmClearLogs = false; notice = "已清空诊断日志" }) { T("清空", color = Theme.P.destructive.value) } },
            dismissButton = { TextButton(onClick = { confirmClearLogs = false }) { T("取消") } },
            containerColor = Theme.P.background.value,
        )
    }
}
