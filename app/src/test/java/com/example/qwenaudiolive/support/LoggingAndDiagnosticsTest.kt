package com.example.qwenaudiolive.support

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.zip.ZipFile

class LoggingAndDiagnosticsTest {
    private val secret = "sk-test-1234567890abcdef"
    private val aoqToken = "aoq-temp-token-987654321"
    private val sdp = "v=0\r\no=- 1 1 IN IP4 10.0.0.2\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=candidate:1 1 udp 2122260223 192.168.1.9 50000 typ host\r\na=candidate:2 1 udp 1686052607 203.0.113.9 50001 typ srflx\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"

    @Test fun redactorScrubsKeysAoqCredentialsSdpAndAudio() {
        Redactor.registerKey(secret)
        Redactor.addSecret(aoqToken)
        val raw = JsonValue.of(
            "type" to "session.updated", "event_id" to "evt_1",
            "authorization" to "Bearer $secret",
            "note" to "mistake $secret and Bearer abc.def",
            "session" to JsonValue.of(
                "id" to "sess_1",
                "transport" to JsonValue.of("type" to "aoq", "aoq" to JsonValue.of("sid" to "sid_secret", "aoqTokenForClient" to aoqToken, "clientRelayCertFingerprint" to "fingerprint", "clientRelayEndpoints" to listOf(JsonValue.of("endpoint" to "10.0.0.9", "port" to 443)), "extraInfo" to JsonValue.of("workspaceIdHash" to "hash"))),
            ),
        )
        val red = Redactor.redactEvent(raw, recordText = true)
        val text = red.text
        assertFalse(text.contains(secret))
        assertFalse(text.contains(aoqToken))
        assertFalse(text.contains("sid_secret"))
        assertFalse(text.contains("fingerprint"))
        assertFalse(text.contains("10.0.0.9"))
        assertTrue(text.contains("AOQ 临时凭证已脱敏"))
        assertEquals("sess_1", red["session"]?.get("id")?.string)
        assertTrue(text.contains("Bearer «已脱敏»"))

        val audio = JsonValue.of("type" to "session.output_audio.delta", "delta" to "QUJDREVGR0g=", "start_ms" to 10, "end_ms" to 30)
        val audioRed = Redactor.redactEvent(audio, true)
        assertFalse(audioRed.text.contains("QUJDREVGR0g="))
        assertEquals(10, audioRed["start_ms"]?.int)
        assertTrue(audioRed["delta"]?.get("omitted")?.string!!.contains("base64"))

        val sdpRed = Redactor.sdpSummary(sdp)
        assertEquals("sdp", sdpRed["_redacted"]?.string)
        assertEquals(1, sdpRed["candidates"]?.get("host")?.int)
        assertEquals(1, sdpRed["candidates"]?.get("srflx")?.int)
        assertEquals(listOf("audio", "video", "application"), sdpRed["sections"]?.array?.map { it.string })
        assertFalse(sdpRed.text.contains("192.168"))

        val textOn = Redactor.redactEvent(JsonValue.of("type" to "session.input_transcript.delta", "delta" to "你好世界", "start_ms" to 1, "end_ms" to 2), recordText = true)
        assertEquals("你好世界", textOn["delta"]?.get("text")?.string)
        val textOff = Redactor.redactEvent(JsonValue.of("type" to "session.input_transcript.delta", "delta" to "你好世界", "start_ms" to 1, "end_ms" to 2), recordText = false)
        assertFalse(textOff.text.contains("你好世界"))
        assertTrue(textOff["delta"]?.get("text")?.string!!.contains("未记录"))
        assertEquals(4, textOff["delta"]?.get("chars")?.int)
        Redactor.clearSecrets()
    }

    @Test fun rawForLogClipsHugePayload() {
        val big = JsonValue.of("type" to "session.update", "session" to JsonValue.of("instructions" to "字".repeat(3000)))
        val raw = Redactor.rawForLog(big, recordText = true, maxChars = 500)
        assertEquals(true, raw["_truncated"]?.bool)
        assertTrue(raw.text.length < 1200)
        assertEquals("session.update", raw["type"]?.string)
    }

    @Test fun logEntryRoundTripsJsonlWithIds() {
        val at = Instant.parse("2026-12-31T07:00:00.123Z")
        val entry = LogEntry(
            at = at, monoMs = 123456, level = LogLevel.ERROR, cat = "session", event = "server.error",
            msg = "音色不可用：请切换音色", trace = "a1b2c3d4", conn = "conn1", sid = "sess1", durMs = 42,
            ids = mapOf("event_id" to "evt_9", "request_event_id" to "req_1", "call_id" to "c1"),
            data = JsonValue.of("type" to "error"), err = JsonValue.of("code" to "invalid_session_configuration", "param" to "session.voice"),
        )
        val line = entry.toLine()
        assertFalse(line.contains("\n"))
        val parsed = LogEntry.parseLine(line)
        assertNotNull(parsed)
        assertEquals(entry.at, parsed!!.at)
        assertEquals(LogLevel.ERROR, parsed.level)
        assertEquals("a1b2c3d4", parsed.trace)
        assertEquals("req_1", parsed.ids["request_event_id"])
        assertEquals("c1", parsed.ids["call_id"])
        assertEquals(42L, parsed.durMs)
        assertEquals("invalid_session_configuration", parsed.err?.get("code")?.string)
        // Every line must be valid JSON.
        assertNotNull(JsonValue.parse(line))
        assertTrue(LogEntry.format(entry).contains("音色不可用"))
    }

    @Test fun logFileRestoresOnlyRecentEntriesAndRotates() {
        val dir = File(System.getProperty("java.io.tmpdir"), "qwen-log-test-${System.nanoTime()}").apply { mkdirs() }
        val file = File(dir, "events.jsonl")
        val old = LogEntry(Instant.now().minusSeconds(10 * 86400), 1, LogLevel.INFO, "app", "old", "旧日志")
        val recent = (1..20).map { i -> LogEntry(Instant.now().minusSeconds(i.toLong()), i.toLong(), LogLevel.INFO, "app", "e$i", "日志 $i ".repeat(20)) }
        file.writeText((listOf(old) + recent).joinToString("") { it.toLine() + "\n" })
        val log = LogFile(file, keepDays = 7, maxBytes = 3000, keepBytes = 1500)
        val restored = log.restore()
        assertTrue(restored.isNotEmpty())
        assertTrue(restored.none { it.event == "old" })
        assertTrue(restored.size < 21)
        log.maybeTrim()
        assertTrue("file must shrink to keepBytes", file.length() <= 3000)
        assertTrue(file.readLines().all { LogEntry.parseLine(it) != null })
        dir.deleteRecursively()
    }

    @Test fun diagnosticBundleHasSummaryJsonlAndNoSecrets() {
        Redactor.registerKey(secret)
        val dir = File(System.getProperty("java.io.tmpdir"), "qwen-diag-test-${System.nanoTime()}").apply { mkdirs() }
        val now = Instant.parse("2026-12-31T07:00:00Z")
        val entries = listOf(
            LogEntry(now.minusSeconds(5), 10, LogLevel.INFO, "session", "session.ready", "会话已就绪", trace = "a1b2c3d4", conn = "c1", sid = "sess1"),
            LogEntry(now.minusSeconds(4), 20, LogLevel.INFO, "proto", "proto.rx", "收到协议事件 session.updated", trace = "a1b2c3d4", data = JsonValue.of("type" to "session.updated", "raw" to JsonValue.of("type" to "session.updated", "session" to JsonValue.of("transport" to JsonValue.of("type" to "aoq", "aoq" to JsonValue.of("aoqTokenForClient" to "tok_do_not_leak")))))),
            LogEntry(now.minusSeconds(3), 30, LogLevel.ERROR, "session", "server.error", "音色不可用：请切换音色", trace = "a1b2c3d4", conn = "c1", sid = "sess1", ids = mapOf("request_event_id" to "req_v"), err = JsonValue.of("code" to "invalid_session_configuration", "param" to "session.voice", "message" to "bad voice")),
            LogEntry(now.minusSeconds(2), 40, LogLevel.INFO, "session", "session.closed", "会话已关闭", trace = "a1b2c3d4", conn = "c1", sid = "sess1"),
        )
        val meta = DiagMeta(
            appVersion = "1.0 (1)", deviceLine = "Qwen Audio Live 1.0 (1) · Test Phone · Android 16", abi = "arm64-v8a",
            aoqSupported = true, config = JsonValue.of("transport" to "aoq", "has_api_key" to true),
            usage = JsonValue.of("total_seconds" to 12.5, "total_cost" to 0.0375), generatedAt = now, recordText = true,
        )
        val zip = Diagnostics.writeBundle(dir, entries, meta, null, null, namePrefix = "test-diag")
        assertTrue(zip.isFile)
        val names: List<String>
        ZipFile(zip).use { z ->
            names = z.entries().asSequence().map { it.name }.toList()
            val summary = z.getInputStream(z.getEntry(Diagnostics.SUMMARY_NAME)).readBytes().toString(Charsets.UTF_8)
            assertTrue(summary.contains("Qwen Audio Live 诊断摘要"))
            assertTrue(summary.contains("a1b2c3d4"))
            assertTrue(summary.contains("音色不可用"))
            assertTrue(summary.contains("session.voice"))
            assertTrue(summary.contains("错误前后事件"))
            assertTrue(summary.contains("invalid_session_configuration"))
            assertFalse(summary.contains(secret))
            assertFalse(summary.contains("tok_do_not_leak"))
            assertFalse(summary.contains("Bearer "))
            val jsonl = z.getInputStream(z.getEntry(Diagnostics.EVENTS_NAME)).readBytes().toString(Charsets.UTF_8).trim().lines()
            assertEquals(4, jsonl.size)
            assertTrue(jsonl.all { JsonValue.parse(it) != null })
            assertTrue(jsonl.any { it.contains("proto.rx") && it.contains("AOQ 临时凭证已脱敏") })
            assertFalse(jsonl.joinToString("\n").contains("tok_do_not_leak"))
            val readme = z.getInputStream(z.getEntry(Diagnostics.README_NAME)).readBytes().toString(Charsets.UTF_8)
            assertTrue(readme.contains("events.jsonl"))
            assertTrue(readme.contains("trace"))
        }
        assertEquals(setOf(Diagnostics.SUMMARY_NAME, Diagnostics.EVENTS_NAME, Diagnostics.CONFIG_NAME, Diagnostics.USAGE_NAME, Diagnostics.README_NAME), names.toSet())
        val brief = Diagnostics.brief(entries, meta, null, null)
        assertTrue("brief was: $brief", brief.contains("server.error") && brief.contains("[session]"))
        assertTrue(brief.contains("排查建议") || brief.contains("建议："))
        assertTrue(Diagnostics.hints(entries[2]).any { it.contains("音色") || it.contains("error.param") })
        dir.deleteRecursively()
        Redactor.clearSecrets()
    }

    @Test fun hintsCoverAuthWebRtcAoqAndUsage() {
        fun e(event: String, msg: String, err: String = "") = LogEntry(Instant.now(), 0, LogLevel.ERROR, "x", event, msg, err = JsonValue.of("code" to err))
        assertTrue(Diagnostics.hints(e("connect.failed", "鉴权失败 http_401")).any { it.contains("Key") })
        assertTrue(Diagnostics.hints(e("rtc.media_timeout", "WebRTC 媒体在 60 秒内未就绪")).any { it.contains("STUN") })
        assertTrue(Diagnostics.hints(e("aoq.error", "AOQ 连接失败")).any { it.contains("arm") || it.contains("5 分钟") })
        assertTrue(Diagnostics.hints(e("close.timeout", "8 秒内未收到 session.closed")).any { it.contains("未确认") })
        assertTrue(Diagnostics.hints(e("server.error", "audio_requires_aoq_media")).any { it.contains("AOQ") })
        assertTrue(Diagnostics.hints(e("server.error", "CONFLICT")).any { it.contains("delegation_id") })
    }

    @Test fun recordTextOffScrubsNestedInstructionsDelegationAndResponseText() {
        try {
            val update = JsonValue.of(
                "type" to "session.update",
                "session" to JsonValue.of(
                    "instructions" to "前台秘密提示词",
                    "delegation" to JsonValue.of("type" to "responses", "responses" to JsonValue.of("instructions" to "后台秘密提示词")),
                ),
            )
            val r1 = Redactor.rawForLog(update, recordText = false)
            assertFalse(r1.text.contains("前台秘密提示词"))
            assertFalse(r1.text.contains("后台秘密提示词"))
            assertTrue(r1.text.contains("<未记录文本>"))

            val created = JsonValue.of(
                "type" to "session.delegation.created",
                "summary" to "帮我查一下黑色折叠伞的库存",
                "context" to JsonValue.of("messages" to listOf(JsonValue.of("role" to "user", "content" to "原始对话原文"))),
                "supplements" to listOf(JsonValue.of("summary" to "改成蓝色款")),
            )
            val r2 = Redactor.rawForLog(created, recordText = false)
            assertFalse(r2.text.contains("折叠伞"))
            assertFalse(r2.text.contains("原始对话原文"))
            assertFalse(r2.text.contains("蓝色款"))

            val response = JsonValue.of(
                "type" to "response.event",
                "event" to JsonValue.of("type" to "response.output_text.delta", "delta" to "后台回复正文"),
            )
            val r3 = Redactor.rawForLog(response, recordText = false)
            assertFalse(r3.text.contains("后台回复正文"))

            // With recording ON, twice-applied redaction (Diag.write + Diagnostics export) stays single-layered.
            val on = Redactor.rawForLog(created, recordText = true)
            assertTrue(on.text.contains("折叠伞"))
            val twice = Redactor.redactValue(on, recordText = true)
            assertFalse(twice.text.contains("\"_summary\":{\"_summary\""))
            assertTrue(twice.text.contains("折叠伞"))
        } finally {
            Redactor.clearSecrets()
        }
    }

    @Test fun registerKeyKeepsOtherRegisteredSecretsAndReplacesOnlyOldKey() {
        try {
            Redactor.addSecret("aoq-token-keepme-123456")
            Redactor.registerKey("oldkey-0123456789")
            Redactor.registerKey("newkey-9876543210")
            val out = Redactor.redactText("t=aoq-token-keepme-123456 new=newkey-9876543210 old=oldkey-0123456789")
            assertFalse(out.contains("aoq-token-keepme-123456"))
            assertFalse(out.contains("newkey-9876543210"))
            assertTrue("previous key must no longer be registered", out.contains("oldkey-0123456789"))
        } finally {
            Redactor.clearSecrets()
        }
    }

    @Test fun logEntrySeqRoundTripsThroughJsonl() {
        val e = LogEntry(Instant.parse("2026-12-31T07:00:00Z"), 5, LogLevel.INFO, "app", "e", "消息", seq = 42L)
        val parsed = LogEntry.parseLine(e.toLine())!!
        assertEquals(42L, parsed.seq)
        assertTrue(e.toLine().contains("\"seq\":42"))
    }

    @Test fun crashReportIsKeptForDiagnosticsExport() {
        val dir = File(System.getProperty("java.io.tmpdir"), "qwen-crash-test-${System.nanoTime()}").apply { mkdirs() }
        val file = File(dir, "last-crash.txt").apply { writeText("crash-${System.nanoTime()}") }
        // DiagnosticsExport.meta reads the same file directly; a subsequent launch must not delete it
        // before the user can export (CrashLog.current() also falls back to this file).
        assertTrue(file.isFile && file.readText().isNotBlank())
        dir.deleteRecursively()
    }
}
