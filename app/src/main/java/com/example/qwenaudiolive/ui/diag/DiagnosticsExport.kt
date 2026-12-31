package com.example.qwenaudiolive.ui.diag

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.example.qwenaudiolive.AppGraph
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.DiagMeta
import com.example.qwenaudiolive.support.Diagnostics
import com.example.qwenaudiolive.support.JsonValue
import com.example.qwenaudiolive.support.LogEntry
import com.example.qwenaudiolive.support.Platform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

object DiagnosticsExport {
    data class Built(val file: File, val entries: List<LogEntry>, val summary: String)

    fun meta(context: Context, graph: AppGraph): DiagMeta {
        val crash = com.example.qwenaudiolive.support.CrashLog.current() ?: runCatching {
            File(File(context.filesDir, "diagnostics"), "last-crash.txt").takeIf { it.isFile }?.readText()
        }.getOrNull()
        val lastUsage = graph.usage.snapshot().lastOrNull()
        return DiagMeta(
            appVersion = Platform.versionString,
            deviceLine = Diag.deviceLine,
            abi = Platform.abis.joinToString("/"),
            aoqSupported = Platform.hasArmAbi,
            config = graph.settings.configForDiagnostics(),
            usage = lastUsage?.toJson(),
            crashText = crash,
            generatedAt = Instant.now(),
            recordText = Diag.recordText,
        )
    }

    suspend fun build(context: Context, graph: AppGraph, from: Instant?, to: Instant?): Built = withContext(Dispatchers.IO) {
        var entries = runCatching { Diag.range(from, to) }.getOrDefault(emptyList())
        if (entries.isEmpty() && from == null && to == null) entries = Diag.entries()
        val meta = meta(context, graph)
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        val file = Diagnostics.writeBundle(dir, entries, meta, from, to)
        Built(file, entries, Diagnostics.summary(entries, meta, from, to))
    }

    suspend fun brief(context: Context, graph: AppGraph, from: Instant?, to: Instant?): String = withContext(Dispatchers.IO) {
        var entries = runCatching { Diag.range(from, to) }.getOrDefault(emptyList())
        if (entries.isEmpty() && from == null && to == null) entries = Diag.entries()
        Diagnostics.brief(entries, meta(context, graph), from, to)
    }

    fun copyText(context: Context, label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    fun share(context: Context, file: File, subject: String = "Qwen Audio Live 诊断包", mime: String = "application/zip") {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { context.startActivity(Intent.createChooser(send, "分享诊断包").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    fun copySingle(context: Context, entry: LogEntry, recordText: Boolean) {
        val json = com.example.qwenaudiolive.support.Redactor.redactValue(entry.toJson(), recordText)
        copyText(context, "Qwen Audio Live 事件", json.prettyText)
    }

    fun adbHint(): String =
        "调试构建可在电脑上取日志（logcat -s 不支持通配符，用过滤代替）：\n" +
            "adb logcat -d | grep -E \"QwenLive\\.\"        # Git Bash\n" +
            "adb logcat -d | Select-String \"QwenLive\\.\"   # PowerShell\n" +
            "adb shell run-as com.example.qwenaudiolive cat files/diagnostics/events.jsonl\n" +
            "或在本页导出诊断包后交给 AI 分析。"
}
