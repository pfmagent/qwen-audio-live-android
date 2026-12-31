// Builds the diagnostic bundle an AI (or a human) can read without the app:
// summary.md in Chinese, events.jsonl, sanitized config/usage, crash report and
// a short reading guide. Pure JVM so the bundle is unit-tested.
package com.example.qwenaudiolive.support

import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class DiagMeta(
    val appVersion: String,
    val deviceLine: String,
    val abi: String,
    val aoqSupported: Boolean,
    val config: JsonValue? = null,
    val usage: JsonValue? = null,
    val crashText: String? = null,
    val generatedAt: Instant = Instant.now(),
    val recordText: Boolean = true,
)

object Diagnostics {
    private val fullStamp: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
    const val README_NAME = "README.txt"
    const val SUMMARY_NAME = "summary.md"
    const val EVENTS_NAME = "events.jsonl"
    const val CONFIG_NAME = "config.json"
    const val USAGE_NAME = "usage.json"
    const val CRASH_NAME = "last-crash.txt"

    fun hints(entry: LogEntry): List<String> {
        val hay = (entry.err?.text.orEmpty() + " " + entry.data?.text.orEmpty() + " " + entry.event + " " + entry.msg).lowercase()
        val out = ArrayList<String>()
        when {
            hay.contains("http_401") || hay.contains("http_403") || hay.contains("unauthorized") || hay.contains("invalid api key") ->
                out.add("鉴权失败：确认 API Key 与地域一致（北京/新加坡 Key 不可混用），并确认 Key 未被撤销。")
            hay.contains("invalid_session_configuration") ->
                out.add("会话配置被拒：检查 error.param（常见为 session.voice）与首次 session.update 字段；history/待机只能出现在首次配置。")
            hay.contains("invalid_event_state") ->
                out.add("事件时序错误：确认在 session.updated 之后才发送音频/文本/任务回传；关闭后不再发送。")
            hay.contains("audio_requires_aoq_media") ->
                out.add("AOQ 会话必须走 AOQ 媒体上行，不能通过 WebSocket 发送 session.input_audio.append。")
            hay.contains("conflict") ->
                out.add("委派回传冲突：核对使用的是本次操作自己的 delegation_id；进度用 thinking，追问用 instruction，最终结果用 commentary。")
            hay.contains("rtc.answer") || hay.contains("webrtc") && hay.contains("answer") ->
                out.add("WebRTC 信令问题：Offer 必须包含 audio/video/application 三段与 ICE candidate；检查服务端是否返回 transport.sdp。")
            hay.contains("rtc.media_timeout") || hay.contains("rtc.connection") ->
                out.add("WebRTC 媒体未连通：优先尝试 Wi-Fi 或配置 STUN；文档默认空 ICE 列表在部分运营商 NAT 下不可达。")
            hay.contains("aoq.") && (hay.contains("error") || hay.contains("timeout") || hay.contains("failed")) ->
                out.add("AOQ 问题：仅 arm 真机可用；核对 5 分钟内连接、Relay 地址/凭证映射与采样率（16k/24k 或 48k）；查看 aoq.connection / aoq.error。")
            hay.contains("session_updated_timeout") || hay.contains("等待 session.updated 超时") ->
                out.add("等待 session.updated 超时：检查网络/代理、URL 的 model 参数、会话配置是否被服务端拒绝（往前找 proto.rx error）。")
            hay.contains("close.timeout") || hay.contains("connection_lost") || hay.contains("close_timeout") ->
                out.add("未收到 session.closed：最终用量按最后快照标记为未确认；检查 ws.failure / ws.closed / close.* 事件。")
            hay.contains("rate") || hay.contains("429") || hay.contains("limit") ->
                out.add("限流或并发超限：4-live 默认 60 RPM、20 并发 WebSocket；确认没有残留连接。")
            hay.contains("content") && hay.contains("closed") ->
                out.add("内容安全关闭：服务端以 reason=content 结束会话，调整提示词或输入后重连。")
            hay.contains("mic") || hay.contains("audio.mic_fallback") ->
                out.add("麦克风不可用：检查 RECORD_AUDIO 权限与设备；WebSocket 会回退到合成静音帧（仅文字）。")
        }
        return out
    }

    /** Defense in depth: even if a caller handed over an unredacted entry, the bundle is scrubbed. */
    private fun sanitize(entries: List<LogEntry>, recordText: Boolean): List<LogEntry> = entries.map { e ->
        LogEntry.fromJson(Redactor.redactValue(e.toJson(), recordText)) ?: e.copy(
            msg = Redactor.redactText(e.msg, 2000),
            data = e.data?.let { Redactor.redactValue(it, recordText) },
            err = e.err?.let { Redactor.redactValue(it, recordText) },
        )
    }

    fun summary(rawEntries: List<LogEntry>, meta: DiagMeta, from: Instant?, to: Instant?): String {
        val entries = sanitize(rawEntries, meta.recordText)
        val sb = StringBuilder()
        sb.appendLine("# Qwen Audio Live 诊断摘要")
        sb.appendLine()
        sb.appendLine("- 生成时间：${fullStamp.format(meta.generatedAt)}")
        sb.appendLine("- 时间范围：${from?.let { fullStamp.format(it) } ?: "最早"} → ${to?.let { fullStamp.format(it) } ?: "最新"}")
        sb.appendLine("- 日志条数：${entries.size}")
        sb.appendLine("- 记录对话文本：${if (meta.recordText) "是（仅本地；已截断并脱敏）" else "否（仅长度/哈希）"}")
        sb.appendLine()
        sb.appendLine("## 环境")
        sb.appendLine()
        sb.appendLine("- 应用：${meta.appVersion}")
        sb.appendLine("- 设备：${meta.deviceLine}")
        sb.appendLine("- ABI：${meta.abi}；AOQ 可用：${if (meta.aoqSupported) "是（arm）" else "否（仅支持 armeabi-v7a/arm64-v8a）"}")
        sb.appendLine("- 说明：日志中 API Key、Authorization、AOQ 临时凭证、SDP 全文与音频 base64 均已脱敏；字幕/工具文本按设置截断或省略。")
        sb.appendLine()
        meta.config?.let {
            sb.appendLine("## 当前配置快照（无密钥）")
            sb.appendLine()
            sb.appendLine("```json")
            sb.appendLine(it.prettyText)
            sb.appendLine("```")
            sb.appendLine()
        }
        meta.usage?.let {
            sb.appendLine("## 最近一条用量记录")
            sb.appendLine()
            sb.appendLine("```json")
            sb.appendLine(it.prettyText)
            sb.appendLine("```")
            sb.appendLine()
        }
        val traces = entries.mapNotNull { it.trace }.distinct()
        if (traces.isNotEmpty()) {
            sb.appendLine("## 诊断编号（trace）")
            sb.appendLine()
            sb.appendLine(traces.takeLast(20).joinToString("、") { "`$it`" } + if (traces.size > 20) " 等 ${traces.size} 个" else "")
            sb.appendLine()
        }
        val errors = entries.withIndex().filter { it.value.level == LogLevel.ERROR }
        sb.appendLine("## 错误与上下文")
        sb.appendLine()
        if (errors.isEmpty()) {
            sb.appendLine("未记录到 error 级事件。可重点查看 events.jsonl 中的 `proto.tx` / `proto.rx` 与 `session.*` 事件。")
            sb.appendLine()
        } else {
            val lastErrors = errors.takeLast(5)
            for ((idx, e) in lastErrors) {
                sb.appendLine("### ${fullStamp.format(e.at)} · ${e.event} · ${e.cat}${e.trace?.let { " · trace=$it" }.orEmpty()}")
                sb.appendLine()
                sb.appendLine("- 中文说明：${e.msg}")
                e.err?.let { sb.appendLine("- 错误字段：`${it.text.take(1200)}`") }
                sb.appendLine("- 原始 JSON：`${e.toLine().take(1800)}`")
                val hints = hints(e)
                if (hints.isNotEmpty()) {
                    sb.appendLine("- 排查建议：")
                    hints.forEach { sb.appendLine("  - $it") }
                }
                val lo = (idx - 20).coerceAtLeast(0)
                val hi = (idx + 20).coerceAtMost(entries.size - 1)
                sb.appendLine()
                sb.appendLine("<details><summary>错误前后事件（${lo + 1}–${hi + 1} / ${entries.size}）</summary>")
                sb.appendLine()
                sb.appendLine("```text")
                for (j in lo..hi) sb.appendLine(LogEntry.format(entries[j]).replace("```", "ʼʼʼ"))
                sb.appendLine("```")
                sb.appendLine("</details>")
                sb.appendLine()
            }
        }
        sb.appendLine("## 给 AI 的分析指引")
        sb.appendLine()
        sb.appendLine("1. 先按错误条目的 `trace` 过滤 `events.jsonl`，再按时间顺序读 `proto.tx` / `proto.rx` 还原协议交互。")
        sb.appendLine("2. `session.updated` 成功但无回复时，看 `proto.tx session.update` 与 `audio.start` / `rtc.ready` / `aoq.ready`。")
        sb.appendLine("3. 委派/工具问题看 `delegation.*`、`tool.*`、`response.event` 相关日志，并核对 delegation_id / call_id。")
        sb.appendLine("4. 计费问题看 `usage.snapshot` / `usage.final`，注意快照是累计值，最终值只来自 `session.closed.usage`。")
        sb.appendLine("5. 完整字段与事件编码表见仓库 `AGENTS.md` 与 `docs/logging.md`。")
        return sb.toString()
    }

    fun eventsJsonl(rawEntries: List<LogEntry>, recordText: Boolean = true): String =
        sanitize(rawEntries, recordText).joinToString("") { it.toLine() + "\n" }

    fun readme(): String = """
        这是 Qwen Audio Live 示例应用导出的本地诊断包，供开发者或 AI 分析问题使用。

        文件说明：
        - summary.md     中文摘要：环境、配置快照、错误及前后各 20 条事件、排查建议。
        - events.jsonl   每行一个 JSON，字段见下；含完整脱敏事件序列。
        - config.json    当前配置（不含 API Key / AOQ 临时凭证）。
        - usage.json     最近一条用量记录（数值、费用估算，不含对话文本）。
        - last-crash.txt 上次未捕获异常报告（如有）。

        events.jsonl 字段：
        ts/t/seq/level/cat/event/msg/trace/conn/sid/dur_ms/data/err，以及可选的
        event_id/client_event_id/delegation_id/target_delegation_id/call_id/response_id/request_event_id。
        msg 为中文；event 为稳定英文编码；trace 是每次连接尝试的 8 位诊断编号。

        安全说明：
        - API Key、Authorization、AOQ token/sid/指纹/Relay 地址、SDP 全文、音频 base64 均不在此包中。
        - 若“记录对话文本”开启，字幕与工具参数会以截断形式出现；关闭后仅保留长度与哈希前缀。
        - 本包由用户主动导出，应用不会自动上传。

        常见排查：
        - 先找 level=error，按 trace 过滤。
        - 无回复：看 session.updated、audio.start / rtc.ready / aoq.ready、proto.rx。
        - 委派：看 delegation.created/update/get/cancel 与 append.receipt。
        - 用量：看 usage.snapshot（累计）与 usage.final/unconfirmed。
    """.trimIndent()

    /** Write the bundle into [dir] and return the zip file. No network, no Android APIs. */
    fun writeBundle(
        dir: File,
        entries: List<LogEntry>,
        meta: DiagMeta,
        from: Instant?,
        to: Instant?,
        namePrefix: String = "qwen-live-diag",
    ): File {
        dir.mkdirs()
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault()).format(meta.generatedAt)
        val out = File(dir, "$namePrefix-$stamp.zip")
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            put(SUMMARY_NAME, summary(entries, meta, from, to))
            put(EVENTS_NAME, eventsJsonl(entries, meta.recordText))
            meta.config?.let { put(CONFIG_NAME, it.prettyText) }
            meta.usage?.let { put(USAGE_NAME, it.prettyText) }
            meta.crashText?.takeIf { it.isNotBlank() }?.let { put(CRASH_NAME, Redactor.redactText(it, 20_000)) }
            put(README_NAME, readme())
        }
        return out
    }

    /** The error-context extract used by the "复制诊断摘要" button. */
    fun brief(rawEntries: List<LogEntry>, meta: DiagMeta, from: Instant?, to: Instant?): String {
        val entries = sanitize(rawEntries, meta.recordText)
        val lastErr = entries.lastOrNull { it.level == LogLevel.ERROR }
        val sb = StringBuilder()
        sb.appendLine("Qwen Audio Live 诊断摘要（${fullStamp.format(meta.generatedAt)}）")
        sb.appendLine(meta.deviceLine)
        sb.appendLine("日志 ${entries.size} 条；范围 ${from?.let { fullStamp.format(it) } ?: "最早"} → ${to?.let { fullStamp.format(it) } ?: "最新"}")
        if (lastErr == null) {
            sb.appendLine("最近没有 error 级日志。")
        } else {
            sb.appendLine("最近错误：${fullStamp.format(lastErr.at)} [${lastErr.cat}] ${lastErr.event} trace=${lastErr.trace ?: "-"}")
            sb.appendLine(lastErr.msg)
            hints(lastErr).forEach { sb.appendLine("建议：$it") }
        }
        sb.appendLine("涉及 trace：${entries.mapNotNull { it.trace }.distinct().takeLast(10).joinToString("、").ifEmpty { "无" }}")
        return sb.toString().trimEnd()
    }
}
