package com.example.qwenaudiolive.data

import com.example.qwenaudiolive.core.protocol.AppConfig
import com.example.qwenaudiolive.core.protocol.DelegationMode
import com.example.qwenaudiolive.core.protocol.Region
import com.example.qwenaudiolive.core.protocol.TransportKind
import com.example.qwenaudiolive.core.session.BackendTokenUsage
import com.example.qwenaudiolive.core.session.UsageNumbers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class PricingAndUsageTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun instant(y: Int, m: Int, d: Int, h: Int = 10, min: Int = 0): Long =
        LocalDateTime.of(y, m, d, h, min).atZone(zone).toInstant().toEpochMilli()

    private fun record(
        id: String, endedAt: Long, active: Double = 10.0, paused: Double = 2.0,
        transport: TransportKind = TransportKind.WEBSOCKET, region: Region = Region.BEIJING,
        delegation: DelegationMode = DelegationMode.NONE, voice: String = "zhixia",
        backendIn: Long = 0, backendOut: Long = 0, confirmed: Boolean = true,
    ): UsageRecord {
        val cfg = AppConfig(region = region, transport = transport, delegation = delegation, backendModel = if (delegation == DelegationMode.RESPONSES) "qwen4-max" else "", voice = voice)
        val snap = Pricing.snapshot(cfg, region)
        val backend = BackendTokenUsage(backendIn, backendOut, backendIn + backendOut, if (backendIn + backendOut > 0) 1 else 0)
        val cost = Pricing.cost(UsageNumbers(active + paused, active, paused), backend, snap)
        return UsageRecord(
            id = id, trace = "tr_$id", conn = "c_$id", sid = "s_$id", startedAt = endedAt - 30_000, endedAt = endedAt,
            region = region, transport = transport, modelVariant = "beta", voice = voice, delegation = delegation,
            backendModel = cfg.backendModel.takeIf { it.isNotBlank() }, closeReason = "close_requested",
            activeSeconds = active, pausedSeconds = paused, totalSeconds = active + paused,
            backendInputTokens = backendIn, backendOutputTokens = backendOut, backendTotalTokens = backendIn + backendOut,
            backendResponses = backend.responses, activeRate = snap.activeRatePerSec, pausedRate = snap.pausedRatePerSec,
            backendInputRate = snap.backendInputPerM, backendOutputRate = snap.backendOutputPerM, backendRated = snap.backendRated,
            sessionCost = cost.sessionCost, backendCost = cost.backendCost, totalCost = cost.totalCost, confirmed = confirmed,
        )
    }

    @Test fun sessionCostUsesActiveAndPausedRatesPerRegion() {
        val bj = Pricing.snapshot(AppConfig(region = Region.BEIJING), Region.BEIJING)
        assertEquals(10 * 0.003 + 4 * 0.0015, Pricing.sessionCost(10.0, 4.0, bj), 1e-9)
        val sg = Pricing.snapshot(AppConfig(region = Region.SINGAPORE), Region.SINGAPORE)
        assertEquals(10 * 0.004740 + 4 * 0.002370, Pricing.sessionCost(10.0, 4.0, sg), 1e-9)
    }

    @Test fun backendPresetsAndCustomRates() {
        val beijing = AppConfig(region = Region.BEIJING, delegation = DelegationMode.RESPONSES, backendModel = "qwen4-max")
        assertEquals(Triple(10.0, 30.0, true), Pricing.backendRates(beijing))
        val sg = AppConfig(region = Region.SINGAPORE, delegation = DelegationMode.RESPONSES, backendModel = "qwen4-max")
        assertEquals(Triple(10.938, 32.813, true), Pricing.backendRates(sg))
        val flash = AppConfig(region = Region.BEIJING, delegation = DelegationMode.RESPONSES, backendModel = "qwen3.8-flash")
        assertEquals(Triple(0.8, 2.7, true), Pricing.backendRates(flash))
        val flashSg = AppConfig(region = Region.SINGAPORE, delegation = DelegationMode.RESPONSES, backendModel = "qwen3.8-flash")
        assertEquals(Triple(1.094, 3.427, true), Pricing.backendRates(flashSg))
        // Settings display: model rates are independent of the current delegation mode.
        val noneMode = AppConfig(region = Region.BEIJING, delegation = DelegationMode.NONE, backendModel = "qwen4-max")
        assertEquals(Triple(0.0, 0.0, false), Pricing.backendRates(noneMode))
        val display = Pricing.modelRates(noneMode)
        assertTrue(display.rated && !display.custom)
        assertEquals(10.0, display.inputPerM, 1e-9)
        assertEquals(30.0, display.outputPerM, 1e-9)
        val unknown = AppConfig(region = Region.BEIJING, delegation = DelegationMode.RESPONSES, backendModel = "my-model")
        assertEquals(Triple(0.0, 0.0, false), Pricing.backendRates(unknown))
        val custom = unknown.copy(useCustomBackendRates = true, backendInputRate = 2.0, backendOutputRate = 8.0)
        assertEquals(Triple(2.0, 8.0, true), Pricing.backendRates(custom))
        val snap = Pricing.snapshot(beijing)
        val backend = BackendTokenUsage(1_000_000, 500_000, 1_500_000, 2)
        assertEquals(10.0 + 15.0, Pricing.backendCost(backend, snap), 1e-9)
        assertFalse(Pricing.snapshot(unknown).backendRated)
        assertEquals(0.0, Pricing.backendCost(backend, Pricing.snapshot(unknown)), 1e-9)
    }

    @Test fun formattingIsChineseAndReadable() {
        assertEquals("¥0", Pricing.money(0.0))
        assertEquals("¥0.0030", Pricing.money(0.003))
        assertEquals("¥1.23", Pricing.money(1.234))
        assertEquals("¥0.0030", Pricing.moneyExact(0.003))
        assertEquals("12 秒", Pricing.seconds(12.0))
        assertEquals("1 分 20 秒", Pricing.seconds(80.0))
        assertEquals("1 小时 1 分", Pricing.seconds(3660.0))
        assertEquals("950", Pricing.tokens(950))
        assertEquals("1.5K", Pricing.tokens(1500))
        assertEquals("2.50M", Pricing.tokens(2_500_000))
    }

    @Test fun aggregateFiltersPeriodsAndSplitsTotals() {
        val now = Instant.ofEpochMilli(instant(2026, 12, 31, 12))
        val records = listOf(
            record("today", instant(2026, 12, 31, 10), active = 10.0, paused = 2.0, backendIn = 100, backendOut = 50),
            record("yesterday", instant(2026, 12, 30, 11), active = 5.0, paused = 1.0, transport = TransportKind.WEBRTC, voice = "yunshu"),
            record("d10", instant(2026, 12, 21, 9), active = 20.0, paused = 0.0, delegation = DelegationMode.CLIENT, backendIn = 10, backendOut = 5),
            record("d100", instant(2026, 9, 22, 9), active = 30.0, paused = 5.0, delegation = DelegationMode.RESPONSES, backendIn = 1000, backendOut = 500, confirmed = false),
        )
        val today = UsageStats.aggregate(records, UsagePeriod.TODAY, now, zone)
        assertEquals(1, today.sessions)
        assertEquals(12.0, today.totalSeconds, 0.0001)
        assertEquals(24, today.bars.size)
        assertEquals(12.0, today.bars[10].activeSeconds + today.bars[10].pausedSeconds, 0.0001)
        assertEquals(10.0, today.activeSeconds, 0.0001)
        assertEquals(2.0, today.pausedSeconds, 0.0001)

        val week = UsageStats.aggregate(records, UsagePeriod.WEEK, now, zone)
        assertEquals(2, week.sessions)
        assertEquals(7, week.bars.size)
        assertEquals(18.0, week.totalSeconds, 0.0001)

        val month = UsageStats.aggregate(records, UsagePeriod.MONTH, now, zone)
        assertEquals(3, month.sessions)
        assertEquals(30, month.bars.size)
        assertEquals(0.0, month.unconfirmedSeconds, 0.0001)
        assertEquals(2, month.byTransport.size)
        assertEquals(2, month.byMode.size)

        val all = UsageStats.aggregate(records, UsagePeriod.ALL, now, zone)
        assertEquals(4, all.sessions)
        assertEquals(36_000.0, all.beijingFreeQuotaSeconds, 0.0)
        assertEquals(73.0, all.beijingFreeQuotaUsedSeconds, 0.0001)
        assertEquals(35.0, all.unconfirmedSeconds, 0.0001)
        // >92 days -> monthly bars from September to December.
        assertEquals(4, all.bars.size)
        assertTrue(all.bars.first().id.startsWith("2026-09"))

        val costSorted = UsageStats.sorted(all.byVoice, UsageMetric.COST)
        assertTrue(costSorted.first().cost >= costSorted.last().cost)
        val tokenSorted = UsageStats.sorted(all.byMode, UsageMetric.TOKENS)
        assertEquals("responses", tokenSorted.first().id)
        assertEquals(0.5f, UsageStats.fraction(5.0, 10.0), 0.0001f)
    }

    @Test fun usageRepositoryPersistsAndRecoversDraftAsUnconfirmed() {
        val dir = File(System.getProperty("java.io.tmpdir"), "qwen-usage-test-${System.nanoTime()}").apply { mkdirs() }
        val repo = UsageRepository(dir, clock = { instant(2026, 12, 31, 12) })
        val done = record("s_done", instant(2026, 12, 30, 10))
        repo.add(done)
        assertEquals(1, repo.snapshot().size)
        val draft = record("s_partial", instant(2026, 12, 31, 11), confirmed = false, active = 7.0, paused = 1.0)
        repo.saveDraft(draft)
        // Simulate process death: a fresh repository sees sessions + the draft.
        val recoveredRepo = UsageRepository(dir, clock = { instant(2026, 12, 31, 12, 5) })
        assertEquals(2, recoveredRepo.snapshot().size)
        val rec = recoveredRepo.snapshot().first { it.id == "s_partial" }
        assertFalse(rec.confirmed)
        assertEquals("未确认", rec.closeReasonLabel)
        // Recovery must not rewrite the session's end time to the relaunch time (day bucketing).
        assertEquals(instant(2026, 12, 31, 11), rec.endedAt)
        assertNotNull(recoveredRepo.recoveredDraft)
        assertFalse(File(dir, "draft.json").exists())
        // A final record with the same id replaces the provisional row and clears the draft.
        recoveredRepo.add(draft.copy(confirmed = true, closeReason = "close_requested", totalCost = 0.5, sessionCost = 0.5))
        assertEquals(2, recoveredRepo.snapshot().size)
        assertTrue(recoveredRepo.snapshot().first { it.id == "s_partial" }.confirmed)
        assertEquals(2, recoveredRepo.records.value.size)
        recoveredRepo.clearAll()
        assertTrue(recoveredRepo.snapshot().isEmpty())
        val third = UsageRepository(dir)
        assertTrue(third.snapshot().isEmpty())
        dir.deleteRecursively()
    }

    @Test fun recordJsonRoundTripPreservesNumbersButNotText() {
        val r = record("s1", instant(2026, 12, 31, 10), active = 12.0, paused = 3.0, delegation = DelegationMode.RESPONSES, backendIn = 200, backendOut = 50, transport = TransportKind.AOQ)
        val json = r.toJson()
        assertFalse(json.text.contains("你好"))
        val parsed = UsageRecord.fromJson(json)
        assertNotNull(parsed)
        assertEquals(r.id, parsed!!.id)
        assertEquals(r.activeSeconds, parsed.activeSeconds, 0.0001)
        assertEquals(r.backendTotalTokens, parsed.backendTotalTokens)
        assertEquals(r.totalCost, parsed.totalCost, 0.0001)
        assertEquals(TransportKind.AOQ, parsed.transport)
        assertEquals(DelegationMode.RESPONSES, parsed.delegation)
        assertEquals("close_requested", parsed.closeReason)
        assertEquals("正常结束", parsed.closeReasonLabel)
        assertEquals("未确认（未收到关闭回执）", UsageRecord.closeReasonLabel("close_timeout"))
        assertNull(UsageRecord.fromJson(json.merging(com.example.qwenaudiolive.support.JsonValue.of("id" to com.example.qwenaudiolive.support.JsonValue.Null))))
    }
}
