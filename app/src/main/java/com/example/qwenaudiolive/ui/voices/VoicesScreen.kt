package com.example.qwenaudiolive.ui.voices

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.qwenaudiolive.AppGraph
import com.example.qwenaudiolive.core.audio.RecordedVoice
import com.example.qwenaudiolive.core.audio.VoiceWavRecorder
import com.example.qwenaudiolive.core.audio.WavWriter
import com.example.qwenaudiolive.core.protocol.Region
import com.example.qwenaudiolive.core.protocol.Voices
import com.example.qwenaudiolive.core.session.LiveUiState
import com.example.qwenaudiolive.data.VoiceAudioSource
import com.example.qwenaudiolive.data.VoiceCloneApi
import com.example.qwenaudiolive.data.VoiceCreateOptions
import com.example.qwenaudiolive.data.VoiceRecord
import com.example.qwenaudiolive.data.VoiceStatus
import com.example.qwenaudiolive.design.IosFont
import com.example.qwenaudiolive.design.Mono
import com.example.qwenaudiolive.design.Theme
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun VoicesScreen(graph: AppGraph, live: LiveUiState, onCloneNew: () -> Unit) {
    val config by graph.settings.config.collectAsState()
    val cloned by graph.voices.records.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var notice by remember { mutableStateOf<String?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<VoiceRecord?>(null) }

    val effectiveRegion = if (live.active) live.region else config.region

    fun useVoice(id: String) {
        val hot = graph.live.switchVoice(id)
        notice = when {
            hot -> "正在切换音色到 ${Voices.display(id)}，等待服务端确认…"
            live.active -> "当前会话进行中不支持更换音色：已为下次连接保存 ${Voices.display(id)}；结束会话后重新连接生效"
            else -> "已选择 ${Voices.display(id)}；下次连接生效"
        }
    }

    fun refreshStatus(rec: VoiceRecord) {
        busyId = rec.id
        // App-scoped: leaving the tab must not cancel polling or leave a stale "查询中" note behind.
        graph.scope.launch {
            val key = graph.settings.apiKey.value
            if (key.isBlank()) {
                notice = "请先在配置中填写 API Key"
                busyId = null
                return@launch
            }
            val r = graph.voiceApi.poll(rec.region, key, rec.id, attempts = 30, intervalMs = 1000) { n, q ->
                graph.voices.upsert(rec.copy(status = q.status, updatedAt = System.currentTimeMillis(), note = "查询中（第 $n 次）"))
            }
            r.onSuccess { q ->
                graph.voices.upsert(rec.copy(status = q.status, updatedAt = System.currentTimeMillis(), note = if (q.status == VoiceStatus.DEPLOYING) "仍在处理中，请稍后再查" else null))
                notice = when (q.status) {
                    VoiceStatus.OK -> "音色 ${rec.prefix} 已就绪，可使用"
                    VoiceStatus.DEPLOYING -> "仍在处理中（DEPLOYING），稍后可再次查询"
                    VoiceStatus.UNDEPLOYED -> "音色未通过（UNDEPLOYED）"
                    VoiceStatus.ERROR -> "音色状态异常：${q.rawStatus ?: "未知"}"
                }
                Diag.info("voice", "voice.refresh_done", "音色 ${rec.id} 状态：${q.status.key}", data = com.example.qwenaudiolive.support.JsonValue.of("status" to q.status.key, "region" to rec.region.key))
            }.onFailure {
                // Clear the transient polling note on failure/cancellation so the card is never stuck.
                val cur = graph.voices.records.value.firstOrNull { it.id == rec.id }
                if (cur != null && cur.note?.startsWith("查询中") == true) graph.voices.upsert(cur.copy(note = null))
                notice = "查询失败：${it.message ?: "请求被取消"}"
            }
            busyId = null
        }
    }

    fun deleteVoice(rec: VoiceRecord) {
        busyId = rec.id
        graph.scope.launch {
            val key = graph.settings.apiKey.value
            if (key.isBlank()) {
                notice = "请先在配置中填写 API Key"
                busyId = null
                return@launch
            }
            graph.voiceApi.delete(rec.region, key, rec.id).onSuccess {
                graph.voices.remove(rec.id)
                notice = "已删除克隆音色 ${rec.prefix}（${rec.id.take(24)}…）"
                if (graph.settings.config.value.voice == rec.id) graph.settings.update { it.copy(voice = Voices.DEFAULT) }
                Diag.info("voice", "voice.deleted", "已删除克隆音色：${rec.id}", data = com.example.qwenaudiolive.support.JsonValue.of("region" to rec.region.key))
            }.onFailure {
                notice = "删除失败：${it.message}（本地记录保留，可重试）"
            }
            busyId = null
        }
    }

    Box(Modifier.fillMaxSize().background(Theme.Surface.grouped).statusBarsPadding()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 26.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item("top") {
                TopBar("音色", "12 个系统音色 · 克隆音色") {
                    QButton("克隆新音色", onCloneNew, icon = Icons.Rounded.Add, compact = true)
                }
            }
            notice?.let { n ->
                item("notice") {
                    Box(Modifier.padding(horizontal = 14.dp)) {
                        CardBox(color = Theme.P.card.value, padding = 10.dp) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                T(n, IosFont.caption, Theme.Text.primary, Modifier.weight(1f))
                                T("知道了", IosFont.caption.copy(fontWeight = FontWeight.SemiBold), Color(0xFF5B7FBF), Modifier.clickable(
                                    indication = null, interactionSource = remember { MutableInteractionSource() }) { notice = null })
                            }
                        }
                    }
                }
            }
            item("intro") {
                Box(Modifier.padding(horizontal = 14.dp)) {
                    CardBox {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Mic, null, tint = Color(0xFF4E9A8C), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(7.dp))
                            T("音色复刻工作台", IosFont.callout.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                        }
                        T("支持录音（16k WAV，10–20 秒最佳）、选择 WAV/MP3/M4A（≤10MB）或公网音频 URL；创建免费，目标模型固定 qwen-audio-4-live。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 5.dp))
                        T("音色与业务空间/地域绑定：需在同一地域创建和连接；当前地域为 ${effectiveRegion.label}。Live 无列表 API，voice_id 仅保存在本机。", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 3.dp))
                        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            QButton("克隆新音色", onCloneNew, compact = true, icon = Icons.Rounded.Add)
                        }
                    }
                }
            }
            item("cloned_head") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    T("我的克隆音色", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.secondary, Modifier.weight(1f))
                    T("${cloned.size} 个 · 仅本机记录", IosFont.caption2, Theme.Text.secondary)
                }
            }
            if (cloned.isEmpty()) {
                item("cloned_empty") {
                    Box(Modifier.padding(horizontal = 14.dp)) {
                        CardBox { T("还没有克隆音色。点击“克隆新音色”，录一段清晰人声，或粘贴官方示例音频 URL 体验 create → query → 使用/删除流程。", IosFont.footnote, Theme.Text.secondary) }
                    }
                }
            } else {
                items(cloned, key = { it.id }) { rec ->
                    Box(Modifier.padding(horizontal = 14.dp)) {
                        val sameRegion = rec.region == effectiveRegion
                        val using = if (live.active) live.voice == rec.id else config.voice == rec.id
                        val nextSelected = live.active && !using && config.voice == rec.id
                        CardBox {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                T("克隆 · ${rec.prefix}", IosFont.callout.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, Modifier.weight(1f))
                                val (c, label) = when (rec.status) {
                                    VoiceStatus.OK -> Color(0xFF3F8F72) to "可用 OK"
                                    VoiceStatus.DEPLOYING -> Color(0xFFAE7D53) to "处理中 DEPLOYING"
                                    VoiceStatus.UNDEPLOYED -> Color(0xFFA9605A) to "未通过 UNDEPLOYED"
                                    VoiceStatus.ERROR -> Color(0xFFA9605A) to "出错"
                                }
                                Pill(label, c)
                            }
                            T(rec.id, IosFont.caption.copy(fontFamily = Mono), Theme.Text.secondary, Modifier.padding(top = 4.dp), maxLines = 2)
                            T("${rec.region.label} · 更新 ${fmtVoiceTime(rec.updatedAt)}${rec.note?.let { " · $it" }.orEmpty()}", IosFont.caption2, Theme.Text.secondary, Modifier.padding(top = 3.dp))
                            if (!sameRegion) T("当前地域为 ${effectiveRegion.label}，此音色创建于 ${rec.region.label}，切换地域后才能使用。", IosFont.caption, Color(0xFF8A6100), Modifier.padding(top = 4.dp))
                            if (nextSelected) T("已保存为下次连接使用的音色；当前会话保持 ${Voices.display(live.voice)}。", IosFont.caption, Color(0xFFAE7D53), Modifier.padding(top = 2.dp))
                            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                QButton(if (using) "使用中" else "使用", { useVoice(rec.id) }, compact = true, enabled = rec.status == VoiceStatus.OK && sameRegion && !using && live.pendingVoice == null)
                                QButton(if (busyId == rec.id) "查询中…" else "查询状态", { refreshStatus(rec) }, compact = true, primary = false, icon = Icons.Rounded.Refresh, enabled = busyId == null)
                                QButton("删除", { pendingDelete = rec }, compact = true, primary = false, danger = false, icon = Icons.Rounded.Delete, enabled = busyId == null)
                            }
                            if (busyId == rec.id) {
                                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    androidx.compose.material3.CircularProgressIndicator(color = Theme.Text.primary, strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(6.dp))
                                    T("正在轮询 query_voice（每秒一次，最多 30 次）…", IosFont.caption, Theme.Text.secondary)
                                }
                            }
                        }
                    }
                }
            }
            item("system_head") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    T("系统音色", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.secondary, Modifier.weight(1f))
                    T("12 个（session.model=beta）", IosFont.caption2, Theme.Text.secondary)
                }
            }
            items(Voices.all, key = { it.id }) { v ->
                Box(Modifier.padding(horizontal = 14.dp)) {
                    val using = (if (live.active) live.voice else config.voice) == v.id
                    val nextSelected = live.active && !using && config.voice == v.id
                    CardBox(padding = 12.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    T(v.name, IosFont.callout.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                                    Spacer(Modifier.width(6.dp))
                                    T(v.id, IosFont.caption2.copy(fontFamily = Mono), Theme.Text.tertiary)
                                    if (using) { Spacer(Modifier.width(6.dp)); Pill("当前", Color(0xFF3F8F72)) }
                                    if (nextSelected) { Spacer(Modifier.width(6.dp)); Pill("下次", Color(0xFFAE7D53)) }
                                }
                                T(v.style, IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 2.dp))
                            }
                            QButton(if (using) "已选" else "使用", { useVoice(v.id) }, compact = true, primary = !using, enabled = !using && live.pendingVoice == null)
                        }
                    }
                }
            }
            item("disclaimer") {
                T("说明：音色复刻创建免费，会话按 qwen-audio-4-live 计费；克隆音色需与 Live 会话在同一业务空间与地域。每个账号最多 1000 个自定义音色（与音色设计共享）。", IosFont.caption2, Theme.Text.secondary, Modifier.padding(horizontal = 18.dp, vertical = 6.dp))
            }
        }
    }
    pendingDelete?.let { rec ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { T("删除克隆音色？") },
            text = { T("将从服务端删除 ${rec.id}（${rec.region.label}，前缀 ${rec.prefix}），并移除本机记录；使用该音色的会话将无法再连接。此操作不可撤销。", IosFont.footnote, Theme.Text.secondary) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    pendingDelete = null
                    deleteVoice(rec)
                }) { T("删除", color = Theme.P.destructive.value) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingDelete = null }) { T("取消") }
            },
            containerColor = Theme.P.background.value,
        )
    }
}

private fun fmtVoiceTime(ms: Long): String =
    DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

private enum class CloneMode(val label: String) { RECORD("录音"), FILE("选择文件"), URL("音频 URL") }

@Composable
fun CloneSheet(graph: AppGraph, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val config by graph.settings.config.collectAsState()
    val apiKey by graph.settings.apiKey.collectAsState()
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(CloneMode.RECORD) }
    var prefix by remember { mutableStateOf("mylive") }
    var language by remember { mutableStateOf("zh") }
    var maxLen by remember { mutableStateOf(10.0) }
    var preprocess by remember { mutableStateOf(false) }
    var normalise by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf("https://dashscope.oss-cn-beijing.aliyuncs.com/samples/audio/cosyvoice/cosyvoice-zeroshot-sample.wav") }
    var recorded by remember { mutableStateOf<RecordedVoice?>(null) }
    var pickedBytes by remember { mutableStateOf<ByteArray?>(null) }
    var pickedMime by remember { mutableStateOf("audio/wav") }
    var pickedName by remember { mutableStateOf("") }
    var pickedDuration by remember { mutableStateOf<Long?>(null) }
    var pickedFile by remember { mutableStateOf<File?>(null) }
    var recording by remember { mutableStateOf(false) }
    var elapsedMs by remember { mutableStateOf(0L) }
    var level by remember { mutableStateOf(0f) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var created by remember { mutableStateOf<VoiceRecord?>(null) }
    var playing by remember { mutableStateOf(false) }
    val recorder = remember { VoiceWavRecorder(context) }
    val preview = remember { AudioPreview() }

    fun stopRecording() {
        if (!recording) return
        val r = recorder.stop()
        recording = false
        elapsedMs = 0
        level = 0f
        if (r == null) {
            error = "录音为空或过短（至少约 1 秒）；请重试"
        } else {
            recorded = r
            pickedBytes = null
            error = if (r.durationMs < 5000) "录音 ${r.durationMs / 1000.0} 秒，少于 5 秒连续语音可能无法通过审核" else null
        }
    }
    fun startRecording() {
        error = null
        recorded = null
        elapsedMs = 0
        recorder.start(
            onLevel = { level = it },
            onElapsed = { ms ->
                elapsedMs = ms
                if (ms >= 60_000 && recording) stopRecording()
            },
            onError = { msg -> error = msg; recording = false },
        )
        recording = recorder.isRecording
    }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startRecording() else error = "未授予录音权限，无法录制参考音频；可选择文件或 URL。"
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            error = null
            runCatching { loadPickedAudio(context, uri) }.onSuccess { loaded ->
                pickedBytes = loaded.bytes
                pickedMime = loaded.mime
                pickedName = loaded.name
                pickedDuration = loaded.durationMs
                pickedFile = loaded.file
                recorded = null
                error = loaded.error
            }.onFailure { error = "读取音频文件失败：${it.message}" }
        }
    }
    DisposableEffect(Unit) { onDispose { recorder.cancel(); preview.stop() } }

    QSheet("克隆新音色", onDismiss = {
        if (recording) recorder.cancel()
        preview.stop()
        onDismiss()
    }) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.92f).imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CardBox(color = Color(0xFFF1F7F5), edge = Color(0xFFCDE5DE), padding = 10.dp) {
                T("当前地域：${config.region.label}。参考音频需至少 5 秒连续清晰人声、无背景音乐/其他人声；建议 10–20 秒，最长 60 秒、≤10MB，WAV 16 位 / MP3 / M4A，采样率 ≥16 kHz。创建免费，但需与服务端同一业务空间。", IosFont.caption, Color(0xFF2E5C50))
            }
            if (apiKey.isBlank()) {
                CardBox(color = Color(0xFFFFF4D6), edge = Color(0xFFF0D9A8), padding = 10.dp) {
                    T("尚未填写 API Key；请先在“配置”中填写与 ${config.region.label} 匹配的 Key。", IosFont.caption, Color(0xFF6B4B00))
                }
            }
            if (created != null) {
                CardBox {
                    val r = created!!
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        T("音色创建结果", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, Modifier.weight(1f))
                        val (c, label) = when (r.status) {
                            VoiceStatus.OK -> Color(0xFF3F8F72) to "可用 OK"
                            VoiceStatus.DEPLOYING -> Color(0xFFAE7D53) to "处理中 DEPLOYING"
                            VoiceStatus.UNDEPLOYED -> Color(0xFFA9605A) to "未通过 UNDEPLOYED"
                            VoiceStatus.ERROR -> Color(0xFFA9605A) to "出错"
                        }
                        Pill(label, c)
                    }
                    T(r.id, IosFont.footnote.copy(fontFamily = Mono), Theme.Text.primary, Modifier.padding(top = 5.dp))
                    T("已保存到“我的克隆音色”（${r.region.label}）。${if (r.status == VoiceStatus.OK) "可在音色页点击“使用”。" else "可在音色页点击“查询状态”继续轮询。"}", IosFont.caption, Theme.Text.secondary, Modifier.padding(top = 4.dp))
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QButton("完成", onDismiss, compact = true)
                    }
                }
            }
            error?.let {
                CardBox(color = Color(0xFFFFF0EF), edge = Color(0xFFF0C4C0), padding = 10.dp) { T(it, IosFont.caption, Color(0xFF8A2E28)) }
            }
            SectionHeader("参考音频来源")
            SegmentedPicker(CloneMode.entries.map { it.name to it.label }, mode.name, {
                val next = CloneMode.valueOf(it)
                if (next != mode) {
                    // Switching source must release the microphone immediately; otherwise the
                    // recorder keeps capturing invisibly until the 60 s auto-stop clears picked data.
                    if (recording || recorder.isRecording) {
                        recorder.cancel()
                        recording = false
                        elapsedMs = 0
                        level = 0f
                    }
                    preview.stop(); playing = false
                    mode = next
                }
            })
            when (mode) {
                CloneMode.RECORD -> CardBox {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(56.dp).clip(RoundedCornerShape(50)).background(if (recording) Theme.P.destructive.value else Theme.P.primary.value)
                                .clickable(enabled = !busy, indication = null, interactionSource = remember { MutableInteractionSource() }) {
                                    if (recording) stopRecording() else {
                                        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                                        if (granted) startRecording() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(if (recording) Icons.Rounded.Stop else Icons.Rounded.Mic, if (recording) "停止录音" else "开始录音", tint = Theme.P.primaryForeground.value, modifier = Modifier.size(24.dp))
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            T(if (recording) "正在录音… ${"%.1f".format(Locale.US, elapsedMs / 1000.0)} 秒" else if (recorded != null) "已录制 ${"%.1f".format(Locale.US, recorded!!.durationMs / 1000.0)} 秒" else "点击开始录制", IosFont.callout.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                            T(if (recording) "建议 10–20 秒；60 秒自动停止" else "16 kHz 单声道 16 位 PCM → WAV", IosFont.caption, Theme.Text.secondary)
                            if (recording) {
                                Spacer(Modifier.height(5.dp))
                                Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(5.dp)).background(Theme.P.muted.value)) {
                                    Box(Modifier.fillMaxWidth(level.coerceIn(0f, 1f)).height(5.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xFF4E9A8C)))
                                }
                            }
                        }
                    }
                    val file = recorded?.file
                    if (file != null && !recording) {
                        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            QButton(if (playing) "停止试听" else "试听", {
                                if (playing) { preview.stop(); playing = false } else {
                                    playing = preview.play(file) { playing = false }
                                }
                            }, compact = true, primary = false, icon = if (playing) Icons.Rounded.Stop else Icons.Rounded.PlayArrow)
                            QButton("重新录制", { recorded = null; startRecording() }, compact = true, primary = false)
                        }
                    }
                }
                CloneMode.FILE -> CardBox {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.FolderOpen, null, tint = Theme.Text.secondary, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            T(if (pickedName.isBlank()) "选择 WAV / MP3 / M4A 文件" else pickedName, IosFont.callout.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary, maxLines = 2)
                            T(
                                if (pickedBytes == null) "≤10MB；建议 10–20 秒" else "${pickedBytes!!.size / 1024} KiB · ${pickedMime}${pickedDuration?.let { " · ${"%.1f".format(Locale.US, it / 1000.0)} 秒" }.orEmpty()}",
                                IosFont.caption, Theme.Text.secondary,
                            )
                        }
                        QButton("选择", { filePicker.launch(arrayOf("audio/*")) }, compact = true, primary = false, enabled = !busy)
                    }
                    val file = pickedFile
                    if (file != null) {
                        QButton(if (playing) "停止试听" else "试听", {
                            if (playing) { preview.stop(); playing = false } else playing = preview.play(file) { playing = false }
                        }, compact = true, primary = false, icon = if (playing) Icons.Rounded.Stop else Icons.Rounded.PlayArrow, modifier = Modifier.padding(top = 6.dp))
                    }
                }
                CloneMode.URL -> CardBox {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Link, null, tint = Theme.Text.secondary, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(7.dp))
                        T("公网 HTTPS 音频 URL（WAV / MP3 / M4A）", IosFont.callout.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                    }
                    Spacer(Modifier.height(6.dp))
                    QTextField(url, { url = it }, placeholder = "https://…/sample.wav", singleLine = false, minLines = 2, mono = true)
                    QButton("填入官方示例 URL", { url = "https://dashscope.oss-cn-beijing.aliyuncs.com/samples/audio/cosyvoice/cosyvoice-zeroshot-sample.wav" }, compact = true, primary = false, modifier = Modifier.padding(top = 6.dp))
                }
            }
            SectionHeader("参数")
            CardBox {
                T("音色前缀（prefix，1–10 位字母或数字）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                Spacer(Modifier.height(5.dp))
                QTextField(prefix, { v -> prefix = v.filter { it.isLetterOrDigit() }.take(10) }, placeholder = "mylive", singleLine = true, mono = true)
                val pe = com.example.qwenaudiolive.data.VoiceCloneApi.validatePrefix(prefix)
                if (pe != null) T(pe, IosFont.caption, Theme.P.destructive.value, Modifier.padding(top = 3.dp))
                T("最终 voice_id 形如 qwen-audio-4-live-{prefix}-{unique}", IosFont.caption2, Theme.Text.secondary, Modifier.padding(top = 3.dp))
                Spacer(Modifier.height(10.dp))
                T("语言提示（language_hints，单元素）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                Spacer(Modifier.height(5.dp))
                ChoiceChips(listOf("zh" to "中文 zh", "en" to "English", "ja" to "日本語", "ko" to "한국어"), language, { language = it })
                Spacer(Modifier.height(10.dp))
                T("最大参考音频长度：${maxLen.toInt()} 秒（3–30）", IosFont.footnote.copy(fontWeight = FontWeight.SemiBold), Theme.Text.primary)
                Slider(
                    value = maxLen.toFloat(), onValueChange = { maxLen = it.toDouble().coerceIn(3.0, 30.0) }, valueRange = 3f..30f, steps = 26,
                    colors = SliderDefaults.colors(thumbColor = Theme.P.primary.value, activeTrackColor = Theme.P.primary.value),
                )
                SettingSwitchRow("预处理（enable_preprocess）", "降噪/增强/归一化；录音质量好时可关闭", preprocess, { preprocess = it })
                SettingSwitchRow("音量归一化（enable_volume_normalization）", "按文档以字符串 \"true\"/\"false\" 发送", normalise, { normalise = it })
            }
            if (progress.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
                    androidx.compose.material3.CircularProgressIndicator(color = Theme.Text.primary, strokeWidth = 2.dp, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(8.dp))
                    T(progress, IosFont.caption, Theme.Text.secondary)
                }
            }
            val canSubmit = !busy && created == null && apiKey.isNotBlank() && com.example.qwenaudiolive.data.VoiceCloneApi.validatePrefix(prefix) == null && when (mode) {
                CloneMode.RECORD -> recorded != null && !recording
                CloneMode.FILE -> pickedBytes != null && !recording
                CloneMode.URL -> com.example.qwenaudiolive.data.VoiceCloneApi.validateUrl(url) == null
            }
            QButton(
                if (busy) "正在创建并查询…" else "创建音色（免费）",
                onClick = {
                    val source: VoiceAudioSource = when (mode) {
                        CloneMode.RECORD -> VoiceAudioSource.Bytes(recorded!!.bytes, "audio/wav")
                        CloneMode.FILE -> VoiceAudioSource.Bytes(pickedBytes!!, pickedMime)
                        CloneMode.URL -> VoiceAudioSource.Url(url.trim())
                    }
                    error = null
                    busy = true
                    created = null
                    progress = "正在调用 create_voice…"
                    // App-scoped: closing the sheet mid-request must not lose a created voice_id.
                    graph.scope.launch {
                        val region = config.region
                        val key = apiKey
                        val audioDuration = when (mode) {
                            CloneMode.RECORD -> recorded?.durationMs
                            CloneMode.FILE -> pickedDuration
                            CloneMode.URL -> null
                        }
                        if (audioDuration != null && audioDuration > 60_000) {
                            error = "音频时长 ${audioDuration / 1000} 秒，超过 60 秒上限"
                            busy = false; progress = ""
                            return@launch
                        }
                        val res = graph.voiceApi.create(region, key, prefix, source, VoiceCreateOptions(language, maxLen, preprocess, normalise))
                        res.onFailure {
                            error = it.message ?: "创建失败"
                            busy = false; progress = ""
                            return@launch
                        }
                        val id = res.getOrThrow().voiceId
                        var rec = VoiceRecord(id = id, prefix = prefix, region = region, status = VoiceStatus.DEPLOYING, createdAt = System.currentTimeMillis(), updatedAt = System.currentTimeMillis(), source = mode.label)
                        graph.voices.upsert(rec)
                        created = rec
                        progress = "已创建 $id，正在查询处理状态…"
                        val poll = graph.voiceApi.poll(region, key, id, attempts = 30, intervalMs = 1000) { n, q ->
                            progress = "query_voice 第 $n/30 次：${q.status.label}（${q.rawStatus ?: "?"}）"
                            rec = rec.copy(status = q.status, updatedAt = System.currentTimeMillis(), note = if (q.status == VoiceStatus.DEPLOYING) "查询中（第 $n 次）" else null)
                            graph.voices.upsert(rec)
                            created = rec
                        }
                        poll.onSuccess { q ->
                            rec = rec.copy(status = q.status, updatedAt = System.currentTimeMillis(), note = if (q.status == VoiceStatus.DEPLOYING) "30 次轮询后仍在处理中，可稍后继续查询" else null)
                            graph.voices.upsert(rec)
                            created = rec
                            if (q.status == VoiceStatus.UNDEPLOYED) error = "音色未通过审核（UNDEPLOYED），请更换更清晰的参考音频后重试。"
                            if (q.status == VoiceStatus.DEPLOYING) error = "30 秒内仍在处理中；已保存 voice_id，可在音色页点击“查询状态”继续。"
                        }.onFailure {
                            error = "查询状态失败：${it.message}"
                            rec = rec.copy(status = VoiceStatus.ERROR, updatedAt = System.currentTimeMillis(), note = it.message?.take(120))
                            graph.voices.upsert(rec)
                            created = rec
                        }
                        progress = ""
                        busy = false
                    }
                },
                enabled = canSubmit,
                modifier = Modifier.fillMaxWidth(),
            )
            T("创建后自动每秒 query_voice 一次、最多 30 次；OK 后可在“音色”页使用。创建免费，语音对话按 qwen-audio-4-live 计费。", IosFont.caption2, Theme.Text.secondary)
        }
    }
}

private data class LoadedAudio(val bytes: ByteArray, val mime: String, val name: String, val durationMs: Long?, val file: File?, val error: String?)

private suspend fun loadPickedAudio(context: Context, uri: Uri): LoadedAudio = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    var name = "audio"
    runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) name = c.getString(0) ?: name }
    }
    val bytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IllegalStateException("无法读取文件")
    var mime = resolver.getType(uri).orEmpty()
    if (mime.isBlank() || mime == "application/octet-stream") {
        mime = when (name.substringAfterLast('.', "").lowercase()) {
            "wav" -> "audio/wav"
            "mp3" -> "audio/mpeg"
            "m4a", "mp4" -> "audio/mp4"
            else -> "audio/wav"
        }
    }
    val err = VoiceCloneApi.validateBytes(bytes, mime)
    var duration: Long? = null
    if (mime.contains("wav")) {
        WavWriter.inspect(bytes)?.let { duration = it.durationMs }
    }
    if (duration == null) {
        val r = MediaMetadataRetriever()
        duration = runCatching {
            r.setDataSource(context, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        }.getOrNull()
        runCatching { r.release() }
    }
    val dir = File(context.cacheDir, "voice-clone").apply { mkdirs() }
    val f = File(dir, "picked-${System.currentTimeMillis()}.${name.substringAfterLast('.', "audio")}")
    runCatching { f.writeBytes(bytes) }
    var error = err
    if (error == null && duration != null && duration!! > 60_000) error = "音频时长 ${duration / 1000} 秒，超过 60 秒上限"
    if (error == null && duration != null && duration!! < 5000) error = "音频仅 ${duration / 1000.0} 秒，少于 5 秒连续语音可能无法通过审核"
    LoadedAudio(bytes, mime, name, duration, f, error)
}

private class AudioPreview {
    private var player: MediaPlayer? = null

    fun play(file: File, onDone: () -> Unit): Boolean {
        stop()
        return try {
            val p = MediaPlayer()
            p.setDataSource(file.absolutePath)
            p.setOnCompletionListener { runCatching { it.release() }; if (player === it) player = null; onDone() }
            p.setOnErrorListener { mp, _, _ -> runCatching { mp.release() }; if (player === mp) player = null; onDone(); true }
            p.prepare()
            p.start()
            player = p
            true
        } catch (t: Throwable) {
            runCatching { player?.release() }
            player = null
            false
        }
    }

    fun stop() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
    }
}
