package com.example.qwenaudiolive.core

import com.example.qwenaudiolive.core.session.BackendTokenUsage
import com.example.qwenaudiolive.core.session.Speaker
import com.example.qwenaudiolive.core.session.TranscriptStore
import com.example.qwenaudiolive.core.session.UsageAccumulator
import com.example.qwenaudiolive.core.session.UsageNumbers
import com.example.qwenaudiolive.core.tools.Calculator
import com.example.qwenaudiolive.core.tools.DemoTools
import com.example.qwenaudiolive.core.tools.DeviceInfo
import com.example.qwenaudiolive.core.tools.ToolContext
import com.example.qwenaudiolive.support.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class TranscriptAndUsageTest {
    @Test fun sameSegmentAppendsAndGapStartsNewSegment() {
        val s = TranscriptStore(segmentGapMs = 1200)
        s.addDelta(Speaker.USER, "你好", 100, 300)
        s.addDelta(Speaker.USER, "呀", 280, 500)
        assertEquals(1, s.segments().size)
        assertEquals("你好呀", s.segments()[0].text)
        assertEquals(500, s.segments()[0].endMs)
        s.addDelta(Speaker.USER, "下一句", 1800, 1900)
        assertEquals(2, s.segments().size)
        s.addDelta(Speaker.ASSISTANT, "在的", 600, 900)
        assertEquals(listOf(Speaker.USER, Speaker.ASSISTANT, Speaker.USER), s.segments().map { it.speaker })
        assertEquals(3, s.segments().size)
    }

    @Test fun lateDeltaAttachesToEarlierSegmentByRange() {
        val s = TranscriptStore(1200)
        s.addDelta(Speaker.ASSISTANT, "第一段", 1000, 1500)
        s.addDelta(Speaker.ASSISTANT, "第二段", 4000, 4600)
        assertEquals(2, s.segments().size)
        // Late delta whose start_ms falls inside the earlier segment.
        s.addDelta(Speaker.ASSISTANT, "补", 1100, 1200)
        assertEquals(2, s.segments().size)
        assertEquals("第一段补", s.segments()[0].text)
        assertEquals("第二段", s.segments()[1].text)
        // A delta starting slightly before an existing segment but overlapping it.
        s.addDelta(Speaker.ASSISTANT, "前", 3900, 4100)
        assertEquals("第二段前", s.segments()[1].text)
    }

    @Test fun historyPairsKeepOrderForSeeding() {
        val s = TranscriptStore()
        s.addDelta(Speaker.USER, "查库存", 0, 100)
        s.addDelta(Speaker.ASSISTANT, "有 7 件", 200, 500)
        val h = s.history()
        assertEquals(listOf("user" to "查库存", "assistant" to "有 7 件"), h)
    }

    @Test fun usageSnapshotsReplaceAndClosedUsageIsAuthoritative() {
        val u = UsageAccumulator()
        u.onSessionCreated(JsonValue.of("session" to JsonValue.of("id" to "sess_1")))
        assertEquals("sess_1", u.sessionId)
        u.onUsageUpdated(JsonValue.of("usage" to JsonValue.of("seconds" to 5.0, "active_seconds" to 5.0, "paused_seconds" to 0.0), "context_window" to JsonValue.of("usage_ratio" to 0.1)))
        assertEquals(5.0, u.display().seconds, 0.0001)
        u.onUsageUpdated(JsonValue.of("usage" to JsonValue.of("seconds" to 12.5, "active_seconds" to 10.0, "paused_seconds" to 2.5), "context_window" to JsonValue.of("usage_ratio" to 0.2)))
        assertEquals("snapshots are cumulative, never summed", 12.5, u.display().seconds, 0.0001)
        assertEquals(10.0, u.display().activeSeconds, 0.0001)
        assertEquals(2.5, u.display().pausedSeconds, 0.0001)
        assertEquals(0.2, u.display().contextRatio!!, 0.0001)
        assertTrue(u.onClosed(JsonValue.of("reason" to "close_requested", "usage" to JsonValue.of("seconds" to 15.0, "active_seconds" to 12.0, "paused_seconds" to 3.0))))
        assertEquals(15.0, u.display().seconds, 0.0001)
        assertTrue(u.isFinal)
        assertEquals("close_requested", u.reason)
        // Late snapshots after close must be ignored.
        assertFalse(u.onUsageUpdated(JsonValue.of("usage" to JsonValue.of("seconds" to 99.0, "active_seconds" to 99.0, "paused_seconds" to 0.0))))
        assertEquals(15.0, u.display().seconds, 0.0001)
    }

    @Test fun closedWithoutUsageUsesLastSnapshotAndIsNotFinal() {
        val u = UsageAccumulator()
        u.onUsageUpdated(JsonValue.of("usage" to JsonValue.of("seconds" to 8.0, "active_seconds" to 8.0, "paused_seconds" to 0.0)))
        assertFalse(u.onClosed(JsonValue.of("reason" to "expired", "session" to JsonValue.of("id" to "s2"))))
        assertFalse(u.isFinal)
        assertEquals(8.0, u.display().seconds, 0.0001)
        assertEquals("expired", u.reason)
        assertTrue(u.isClosed)
    }

    @Test fun jsonNullAndEmptyUsageNeverClearSnapshotOrCountAsFinal() {
        val u = UsageAccumulator()
        assertTrue(u.onUsageUpdated(JsonValue.of("usage" to JsonValue.of("seconds" to 12.0, "active_seconds" to 12.0, "paused_seconds" to 0.0))))
        val before = u.snapshotCount
        assertFalse(u.onUsageUpdated(JsonValue.of("usage" to JsonValue.Null)))
        assertFalse(u.onUsageUpdated(JsonValue.of("usage" to JsonValue.of())))
        assertFalse(u.onUsageUpdated(JsonValue.of("usage" to JsonValue.of("seconds" to "12"))))
        assertEquals(before, u.snapshotCount)
        assertEquals(12.0, u.display().seconds, 0.0001)
        // session.closed with JSON null / {} usage falls back to the last snapshot (unconfirmed), never "0 s final".
        assertFalse(u.onClosed(JsonValue.of("reason" to "close_requested", "usage" to JsonValue.Null)))
        assertFalse(u.isFinal)
        assertEquals(12.0, u.display().seconds, 0.0001)
        val u2 = UsageAccumulator()
        u2.onUsageUpdated(JsonValue.of("usage" to JsonValue.of("seconds" to 7.0, "active_seconds" to 7.0, "paused_seconds" to 0.0)))
        assertFalse(u2.onClosed(JsonValue.of("reason" to "close_requested", "usage" to JsonValue.of())))
        assertFalse(u2.isFinal)
        assertEquals(7.0, u2.display().seconds, 0.0001)
    }

    @Test fun unconfirmedCloseKeepsLastSnapshotForProvisionalRecord() {
        val u = UsageAccumulator()
        u.onUsageUpdated(JsonValue.of("usage" to JsonValue.of("seconds" to 4.0, "active_seconds" to 3.0, "paused_seconds" to 1.0)))
        u.markUnconfirmed("connection_lost")
        assertTrue(u.isClosed)
        assertFalse(u.isFinal)
        assertEquals(4.0, u.display().seconds, 0.0001)
        assertEquals("connection_lost", u.reason)
        assertEquals(UsageNumbers(4.0, 3.0, 1.0, null), u.display())
    }

    @Test fun backendTokensSumUniqueResponseIdsAndReplaceRepeats() {
        val u = UsageAccumulator()
        val completed1 = JsonValue.of(
            "type" to "response.event", "delegation_id" to "d1",
            "event" to JsonValue.of("type" to "response.completed", "response" to JsonValue.of("id" to "resp_1", "usage" to JsonValue.of("input_tokens" to 28, "output_tokens" to 12, "total_tokens" to 40))),
        )
        val completed1Again = JsonValue.of(
            "type" to "response.event", "delegation_id" to "d1",
            "event" to JsonValue.of("type" to "response.completed", "response" to JsonValue.of("id" to "resp_1", "usage" to JsonValue.of("input_tokens" to 28, "output_tokens" to 12, "total_tokens" to 40))),
        )
        val round2 = JsonValue.of(
            "type" to "response.event", "delegation_id" to "d1",
            "event" to JsonValue.of("type" to "response.completed", "response" to JsonValue.of("id" to "resp_2", "usage" to JsonValue.of("input_tokens" to 52, "output_tokens" to 24, "total_tokens" to 76, "input_tokens_details" to JsonValue.of("cached_tokens" to 10)))),
        )
        assertTrue(u.onResponseEvent(completed1))
        assertTrue(u.onResponseEvent(completed1Again))
        assertTrue(u.onResponseEvent(round2))
        val b = u.backend()
        assertEquals(BackendTokenUsage(80, 36, 116, 2), b)
        assertFalse(u.onResponseEvent(JsonValue.of("type" to "session.updated")))
    }

    @Test fun calculatorHandlesArithmeticSafely() {
        assertEquals(4736.0, Calculator.eval("128 × 37")!!, 0.0001)
        assertEquals(4262.4, Calculator.eval("(128 * 37) * 0.9")!!, 0.0001)
        assertEquals(-2.5, Calculator.eval("-5 / 2")!!, 0.0001)
        assertEquals(14.0, Calculator.eval("2 + 3 * 4")!!, 0.0001)
        assertNull(Calculator.eval("1 / 0"))
        assertNull(Calculator.eval("2 ^ 3"))
        assertNull(Calculator.eval("alert(1)"))
        assertEquals("4736", Calculator.format(4736.0))
        assertEquals("4262.4", Calculator.format(4262.4))
        // Large magnitudes must not wrap through Long during rounding.
        val big = Calculator.eval("999999999999999 * 7")!!
        assertEquals(6999999999999993.0, big, 0.0)
        assertTrue(Calculator.format(big).startsWith("6999999999999993"))
        assertEquals("6999999999999993", Calculator.format(big))
    }

    @Test fun demoToolsReturnDeterministicStructuredResults() {
        val ctx = ToolContext(device = DeviceInfo("Acme", "Phone X", "16", 36, "arm64-v8a"), now = Instant.parse("2026-12-31T04:00:00Z"), zone = ZoneId.of("Asia/Shanghai"))
        val stock = DemoTools.execute(DemoTools.LOOKUP_STOCK, JsonValue.of("item" to "折叠伞", "color" to "黑色"), ctx)
        assertEquals(12, stock["stock"]?.int)
        val all = DemoTools.execute(DemoTools.LOOKUP_STOCK, JsonValue.of("item" to "雨伞"), ctx)
        assertEquals(10, all["stock"]?.int)
        val zero = DemoTools.execute(DemoTools.LOOKUP_STOCK, JsonValue.of("item" to "雨衣", "color" to "黄色"), ctx)
        assertEquals(0, zero["stock"]?.int)
        assertNotNull(DemoTools.execute(DemoTools.LOOKUP_STOCK, JsonValue.of("item" to "不存在"), ctx)["error"])
        assertNotNull(DemoTools.execute(DemoTools.LOOKUP_STOCK, JsonValue.of("color" to "黑色"), ctx)["error"])
        assertEquals("Acme", DemoTools.execute(DemoTools.GET_DEVICE_INFO, null, ctx)["manufacturer"]?.string)
        assertEquals("2026-12-31 12:00:00", DemoTools.execute(DemoTools.GET_CURRENT_TIME, null, ctx)["local"]?.string)
        assertEquals(4262.4, DemoTools.execute(DemoTools.CALCULATE, JsonValue.of("expression" to "(128*37)*0.9"), ctx)["result"]?.double!!, 0.0001)
        assertNotNull(DemoTools.execute("evil", JsonValue.of(), ctx)["error"])
        val list = DemoTools.frontSchemas(setOf(DemoTools.LOOKUP_STOCK, "unknown"))
        assertEquals(1, list.size)
        assertEquals("function", list[0]["type"]?.string)
        assertFalse(list[0]["parameters"]?.get("additionalProperties")?.bool!!)
    }
}
