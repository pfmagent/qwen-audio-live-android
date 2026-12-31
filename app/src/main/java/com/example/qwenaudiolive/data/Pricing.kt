// List-price estimates. Rates are snapshotted onto every closed record so old
// statistics stay reproducible when settings or published prices change.
package com.example.qwenaudiolive.data

import com.example.qwenaudiolive.core.protocol.AppConfig
import com.example.qwenaudiolive.core.protocol.DelegationMode
import com.example.qwenaudiolive.core.protocol.Region
import com.example.qwenaudiolive.core.session.BackendTokenUsage
import com.example.qwenaudiolive.core.session.UsageNumbers
import com.example.qwenaudiolive.support.JsonValue
import java.util.Locale
import kotlin.math.abs

data class PriceSnapshot(
    val activeRatePerSec: Double,
    val pausedRatePerSec: Double,
    val backendInputPerM: Double,
    val backendOutputPerM: Double,
    val backendRated: Boolean,
    val currency: String = "CNY",
    val source: String = "qwen-audio-live-pricing@2026-12-31",
)

object Pricing {
    const val FREE_QUOTA_BEIJING_SECONDS = 36_000.0
    const val PRICE_DATE = "2026-12-31"

    fun snapshot(config: AppConfig, region: Region = config.region): PriceSnapshot {
        val active = region.activeRatePerSec
        val paused = region.pausedRatePerSec
        val (input, output, rated) = backendRates(config, region)
        return PriceSnapshot(active, paused, input, output, rated)
    }

    data class BackendRate(val inputPerM: Double, val outputPerM: Double, val rated: Boolean, val custom: Boolean)

    /** Model-level rate lookup independent of the current delegation mode (used by Settings display). */
    fun modelRates(config: AppConfig, region: Region = config.region): BackendRate {
        if (config.useCustomBackendRates) {
            val i = config.backendInputRate
            val o = config.backendOutputRate
            if (i != null && o != null && i >= 0 && o >= 0) return BackendRate(i, o, true, true)
        }
        val built = region.builtInBackendRates[config.backendModel.trim().lowercase(Locale.ROOT)]
            ?: return BackendRate(0.0, 0.0, false, false)
        return BackendRate(built.first, built.second, true, false)
    }

    /** Backend token rates in CNY per million tokens. Unknown/custom models default to 0 = unpriced. */
    fun backendRates(config: AppConfig, region: Region = config.region): Triple<Double, Double, Boolean> {
        if (config.delegation != DelegationMode.RESPONSES) return Triple(0.0, 0.0, false)
        val r = modelRates(config, region)
        return Triple(r.inputPerM, r.outputPerM, r.rated)
    }

    fun sessionCost(activeSeconds: Double, pausedSeconds: Double, snapshot: PriceSnapshot): Double {
        val a = activeSeconds.coerceAtLeast(0.0)
        val p = pausedSeconds.coerceAtLeast(0.0)
        return a * snapshot.activeRatePerSec + p * snapshot.pausedRatePerSec
    }

    fun backendCost(usage: BackendTokenUsage, snapshot: PriceSnapshot): Double {
        if (!snapshot.backendRated) return 0.0
        return usage.inputTokens / 1_000_000.0 * snapshot.backendInputPerM +
            usage.outputTokens / 1_000_000.0 * snapshot.backendOutputPerM
    }

    data class CostBreakdown(
        val sessionCost: Double,
        val backendCost: Double,
        val totalCost: Double,
        val rated: Boolean,
    )

    fun cost(usage: UsageNumbers, backend: BackendTokenUsage, snapshot: PriceSnapshot): CostBreakdown {
        val s = sessionCost(usage.activeSeconds, usage.pausedSeconds, snapshot)
        val b = backendCost(backend, snapshot)
        return CostBreakdown(s, b, s + b, snapshot.backendRated || backend.totalTokens == 0L)
    }

    fun money(cny: Double): String {
        if (cny.isNaN() || cny <= 0.0) return "¥0"
        return when {
            cny < 0.0001 -> "<¥0.0001"
            cny < 1.0 -> "¥" + String.format(Locale.US, "%.4f", cny)
            else -> "¥" + String.format(Locale.US, "%.2f", cny)
        }
    }

    fun moneyExact(cny: Double): String = "¥" + String.format(Locale.US, "%.4f", cny.coerceAtLeast(0.0))

    fun seconds(n: Double): String {
        val s = n.coerceAtLeast(0.0)
        return when {
            s < 60 -> if (abs(s - s.toLong()) < 0.05) "${s.toLong()} 秒" else String.format(Locale.US, "%.1f 秒", s)
            s < 3600 -> {
                val m = (s / 60).toInt()
                val r = (s - m * 60).toInt()
                if (r == 0) "$m 分" else "$m 分 $r 秒"
            }
            else -> {
                val h = (s / 3600).toInt()
                val m = ((s - h * 3600) / 60).toInt()
                "$h 小时 $m 分"
            }
        }
    }

    fun tokens(n: Long): String = when {
        n >= 1_000_000 -> String.format(Locale.US, "%.2fM", n / 1_000_000.0)
        n >= 1_000 -> String.format(Locale.US, "%.1fK", n / 1_000.0)
        else -> n.toString()
    }

    fun ratesJson(snapshot: PriceSnapshot): JsonValue = JsonValue.of(
        "active_per_sec" to snapshot.activeRatePerSec,
        "paused_per_sec" to snapshot.pausedRatePerSec,
        "backend_input_per_m" to snapshot.backendInputPerM,
        "backend_output_per_m" to snapshot.backendOutputPerM,
        "backend_rated" to snapshot.backendRated,
        "currency" to snapshot.currency,
        "source" to snapshot.source,
    )
}
