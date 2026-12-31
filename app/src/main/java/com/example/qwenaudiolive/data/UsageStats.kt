// Pure aggregation for the Usage tab: periods, metrics, shares and bar series.
package com.example.qwenaudiolive.data

import com.example.qwenaudiolive.core.protocol.TransportKind
import com.example.qwenaudiolive.core.protocol.Region
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

enum class UsagePeriod(val key: String, val label: String) {
    TODAY("today", "今日"),
    WEEK("week", "7 天"),
    MONTH("month", "30 天"),
    ALL("all", "全部");

    companion object {
        fun of(key: String?): UsagePeriod = entries.firstOrNull { it.key == key } ?: MONTH
    }
}

enum class UsageMetric(val key: String, val label: String) {
    COST("cost", "费用"),
    TIME("time", "时长"),
    TOKENS("tokens", "Token");

    companion object {
        fun of(key: String?): UsageMetric = entries.firstOrNull { it.key == key } ?: COST
    }
}

data class UsageShare(
    val id: String,
    val label: String,
    val sessions: Int = 0,
    val cost: Double = 0.0,
    val activeSeconds: Double = 0.0,
    val pausedSeconds: Double = 0.0,
    val tokens: Long = 0L,
) {
    val seconds: Double get() = activeSeconds + pausedSeconds
}

data class UsageBar(
    val id: String,
    val label: String,
    val sessions: Int = 0,
    val cost: Double = 0.0,
    val activeSeconds: Double = 0.0,
    val pausedSeconds: Double = 0.0,
    val tokens: Long = 0L,
) {
    val seconds: Double get() = activeSeconds + pausedSeconds
}

data class UsageSummary(
    val period: UsagePeriod,
    val sessions: Int,
    val activeSeconds: Double,
    val pausedSeconds: Double,
    val totalSeconds: Double,
    val backendInputTokens: Long,
    val backendOutputTokens: Long,
    val backendTotalTokens: Long,
    val sessionCost: Double,
    val backendCost: Double,
    val totalCost: Double,
    val bars: List<UsageBar>,
    val byTransport: List<UsageShare>,
    val byMode: List<UsageShare>,
    val byVoice: List<UsageShare>,
    val beijingFreeQuotaUsedSeconds: Double,
    val beijingFreeQuotaSeconds: Double = Pricing.FREE_QUOTA_BEIJING_SECONDS,
    val unconfirmedSeconds: Double,
) {
    val isEmpty: Boolean get() = sessions == 0

    fun metricValue(metric: UsageMetric): Double = when (metric) {
        UsageMetric.COST -> totalCost
        UsageMetric.TIME -> totalSeconds
        UsageMetric.TOKENS -> backendTotalTokens.toDouble()
    }

    companion object {
        val EMPTY = UsageSummary(
            period = UsagePeriod.MONTH, sessions = 0, activeSeconds = 0.0, pausedSeconds = 0.0,
            totalSeconds = 0.0, backendInputTokens = 0L, backendOutputTokens = 0L, backendTotalTokens = 0L,
            sessionCost = 0.0, backendCost = 0.0, totalCost = 0.0, bars = emptyList(),
            byTransport = emptyList(), byMode = emptyList(), byVoice = emptyList(),
            beijingFreeQuotaUsedSeconds = 0.0, unconfirmedSeconds = 0.0,
        )
    }
}

object UsageStats {
    private val dayId = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val dayShort = DateTimeFormatter.ofPattern("MM-dd")
    private val monthId = DateTimeFormatter.ofPattern("yyyy-MM")
    private val monthShort = DateTimeFormatter.ofPattern("yyyy-MM")

    fun barValue(bar: UsageBar, metric: UsageMetric): Double = when (metric) {
        UsageMetric.COST -> bar.cost
        UsageMetric.TIME -> bar.seconds
        UsageMetric.TOKENS -> bar.tokens.toDouble()
    }

    fun shareValue(share: UsageShare, metric: UsageMetric): Double = when (metric) {
        UsageMetric.COST -> share.cost
        UsageMetric.TIME -> share.seconds
        UsageMetric.TOKENS -> share.tokens.toDouble()
    }

    fun metricText(value: Double, metric: UsageMetric): String = when (metric) {
        UsageMetric.COST -> Pricing.money(value)
        UsageMetric.TIME -> Pricing.seconds(value)
        UsageMetric.TOKENS -> Pricing.tokens(value.toLong())
    }

    fun sorted(shares: List<UsageShare>, metric: UsageMetric): List<UsageShare> =
        shares.sortedWith(
            compareByDescending<UsageShare> { shareValue(it, metric) }
                .thenByDescending { it.cost }
                .thenBy { it.id }
        )

    fun filter(records: List<UsageRecord>, period: UsagePeriod, now: Instant, zone: ZoneId): List<UsageRecord> {
        val today = now.atZone(zone).toLocalDate()
        val from = when (period) {
            UsagePeriod.TODAY -> today
            UsagePeriod.WEEK -> today.minusDays(6)
            UsagePeriod.MONTH -> today.minusDays(29)
            UsagePeriod.ALL -> null
        }
        return records.filter { r ->
            val d = Instant.ofEpochMilli(r.endedAt).atZone(zone).toLocalDate()
            !d.isAfter(today) && (from == null || !d.isBefore(from))
        }
    }

    fun aggregate(records: List<UsageRecord>, period: UsagePeriod, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): UsageSummary {
        val picked = filter(records, period, now, zone)
        val active = picked.sumOf { it.activeSeconds }
        val paused = picked.sumOf { it.pausedSeconds }
        val total = picked.sumOf { it.totalSeconds }
        val tokensIn = picked.sumOf { it.backendInputTokens }
        val tokensOut = picked.sumOf { it.backendOutputTokens }
        val tokensTotal = picked.sumOf { it.backendTotalTokens }
        val sessionCost = picked.sumOf { it.sessionCost }
        val backendCost = picked.sumOf { it.backendCost }
        val beijing = records.filter { it.region == Region.BEIJING }.sumOf { it.totalSeconds }
        return UsageSummary(
            period = period,
            sessions = picked.size,
            activeSeconds = active,
            pausedSeconds = paused,
            totalSeconds = total,
            backendInputTokens = tokensIn,
            backendOutputTokens = tokensOut,
            backendTotalTokens = tokensTotal,
            sessionCost = sessionCost,
            backendCost = backendCost,
            totalCost = sessionCost + backendCost,
            bars = bars(picked, period, now, zone),
            byTransport = shares(picked, { it.transport.key }, { it.transport.label }),
            byMode = shares(picked, { it.delegation.key }, { it.delegation.label }),
            byVoice = shares(picked, { it.voice }, { com.example.qwenaudiolive.core.protocol.Voices.display(it.voice) }),
            beijingFreeQuotaUsedSeconds = beijing,
            unconfirmedSeconds = picked.filter { !it.confirmed }.sumOf { it.totalSeconds },
        )
    }

    private fun shares(
        records: List<UsageRecord>,
        id: (UsageRecord) -> String,
        label: (UsageRecord) -> String,
    ): List<UsageShare> {
        val map = LinkedHashMap<String, UsageShare>()
        for (r in records) {
            val k = id(r)
            val prev = map[k] ?: UsageShare(k, label(r))
            map[k] = prev.copy(
                sessions = prev.sessions + 1,
                cost = prev.cost + r.totalCost,
                activeSeconds = prev.activeSeconds + r.activeSeconds,
                pausedSeconds = prev.pausedSeconds + r.pausedSeconds,
                tokens = prev.tokens + r.backendTotalTokens,
            )
        }
        return map.values.toList()
    }

    /** Bar series: hourly for today, daily for 7/30 days, daily or monthly for all. */
    fun bars(records: List<UsageRecord>, period: UsagePeriod, now: Instant, zone: ZoneId): List<UsageBar> {
        if (records.isEmpty()) return emptyList()
        val today = now.atZone(zone).toLocalDate()
        return when (period) {
            UsagePeriod.TODAY -> hourly(records, today, zone)
            UsagePeriod.WEEK -> daily(records, today.minusDays(6), today, zone)
            UsagePeriod.MONTH -> daily(records, today.minusDays(29), today, zone)
            UsagePeriod.ALL -> {
                val first = records.minOf { Instant.ofEpochMilli(it.endedAt).atZone(zone).toLocalDate() }
                if (ChronoUnit.DAYS.between(first, today) > 92) monthly(records, first, today, zone)
                else daily(records, first, today, zone)
            }
        }
    }

    private fun hourly(records: List<UsageRecord>, day: LocalDate, zone: ZoneId): List<UsageBar> {
        val buckets = Array(24) { UsageBar(id = "%sT%02d".format(day.format(dayId), it), label = "%02d:00".format(it)) }
        val counts = IntArray(24)
        for (r in records) {
            val z = Instant.ofEpochMilli(r.endedAt).atZone(zone)
            if (z.toLocalDate() != day) continue
            val h = z.hour
            val b = buckets[h]
            buckets[h] = b.copy(
                cost = b.cost + r.totalCost,
                activeSeconds = b.activeSeconds + r.activeSeconds,
                pausedSeconds = b.pausedSeconds + r.pausedSeconds,
                tokens = b.tokens + r.backendTotalTokens,
            )
            counts[h]++
        }
        return buckets.mapIndexed { i, b -> b.copy(sessions = counts[i]) }
    }

    private fun daily(records: List<UsageRecord>, from: LocalDate, to: LocalDate, zone: ZoneId): List<UsageBar> {
        if (from.isAfter(to)) return emptyList()
        val days = generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }.take(400).toList()
        val map = LinkedHashMap<LocalDate, MutableAgg>()
        for (r in records) {
            val d = Instant.ofEpochMilli(r.endedAt).atZone(zone).toLocalDate()
            map.getOrPut(d) { MutableAgg() }.add(r)
        }
        return days.map { d ->
            val a = map[d] ?: MutableAgg()
            UsageBar(
                id = d.format(dayId), label = d.format(dayShort), sessions = a.sessions,
                cost = a.cost, activeSeconds = a.active, pausedSeconds = a.paused, tokens = a.tokens,
            )
        }
    }

    private fun monthly(records: List<UsageRecord>, from: LocalDate, to: LocalDate, zone: ZoneId): List<UsageBar> {
        val start = YearMonth.from(from)
        val end = YearMonth.from(to)
        val months = generateSequence(start) { it.plusMonths(1) }.takeWhile { !it.isAfter(end) }.take(400).toList()
        val map = LinkedHashMap<YearMonth, MutableAgg>()
        for (r in records) {
            val m = YearMonth.from(Instant.ofEpochMilli(r.endedAt).atZone(zone).toLocalDate())
            map.getOrPut(m) { MutableAgg() }.add(r)
        }
        return months.map { m ->
            val a = map[m] ?: MutableAgg()
            UsageBar(
                id = m.format(monthId), label = m.format(monthShort), sessions = a.sessions,
                cost = a.cost, activeSeconds = a.active, pausedSeconds = a.paused, tokens = a.tokens,
            )
        }
    }

    private class MutableAgg {
        var sessions = 0
        var cost = 0.0
        var active = 0.0
        var paused = 0.0
        var tokens = 0L
        fun add(r: UsageRecord) {
            sessions++
            cost += r.totalCost
            active += r.activeSeconds
            paused += r.pausedSeconds
            tokens += r.backendTotalTokens
        }
    }

    /** A share of the total, 0..1, for the breakdown bars. */
    fun fraction(value: Double, total: Double): Float = if (total <= 0.0) 0f else (value / total).toFloat().coerceIn(0f, 1f)

    fun shareTransportLabel(t: TransportKind): String = t.label
}
