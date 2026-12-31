// Demo tools used by both front-stage function calling and Responses backend
// tools. Everything here is deterministic and JVM-testable; device details and
// the clock are injected.
package com.example.qwenaudiolive.core.tools

import com.example.qwenaudiolive.support.JsonValue
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

data class DeviceInfo(
    val manufacturer: String = "Demo",
    val model: String = "Android Phone",
    val release: String = "16",
    val sdk: Int = 36,
    val abi: String = "arm64-v8a",
)

data class ToolContext(
    val device: DeviceInfo = DeviceInfo(),
    val now: Instant = Instant.now(),
    val zone: ZoneId = ZoneId.systemDefault(),
)

data class DemoTool(
    val name: String,
    val description: String,
    val parameters: JsonValue,
    val front: Boolean = true,
    val backend: Boolean = true,
)

data class StockItem(val item: String, val color: String, val count: Int, val store: String = "示例门店")

object DemoTools {
    const val LOOKUP_STOCK = "lookup_stock"
    const val GET_DEVICE_INFO = "get_device_info"
    const val GET_CURRENT_TIME = "get_current_time"
    const val CALCULATE = "calculate"

    val catalog: List<StockItem> = listOf(
        StockItem("雨伞", "黑色", 7),
        StockItem("雨伞", "白色", 3),
        StockItem("折叠伞", "黑色", 12),
        StockItem("折叠伞", "蓝色", 4),
        StockItem("水杯", "白色", 23),
        StockItem("背包", "灰色", 6),
        StockItem("雨衣", "黄色", 0),
    )

    private fun schemaObject(required: List<String>, props: Map<String, Any?>): JsonValue = JsonValue.of(
        "type" to "object",
        "properties" to props,
        "required" to required,
        "additionalProperties" to false,
    )

    private fun strProp(description: String) = JsonValue.of("type" to "string", "description" to description)

    private fun boolProp(description: String) = JsonValue.of("type" to "boolean", "description" to description)

    val all: List<DemoTool> = listOf(
        DemoTool(
            name = LOOKUP_STOCK,
            description = "查询示例门店中指定商品（可按颜色筛选）的库存数量。仅用于演示，不代表真实库存。",
            parameters = schemaObject(
                required = listOf("item"),
                props = mapOf(
                    "item" to strProp("商品名称，例如 雨伞、折叠伞、水杯、背包、雨衣"),
                    "color" to strProp("颜色筛选，例如 黑色、白色、蓝色、灰色、黄色；不填则返回该商品全部颜色"),
                    "include_zero" to boolProp("是否包含库存为 0 的颜色，默认 false"),
                ),
            ),
            front = true,
            backend = true,
        ),
        DemoTool(
            name = GET_DEVICE_INFO,
            description = "读取当前手机厂商、型号、Android 版本与 ABI，用于演示本地设备信息查询。",
            parameters = schemaObject(required = emptyList(), props = emptyMap()),
            front = true,
            backend = false,
        ),
        DemoTool(
            name = GET_CURRENT_TIME,
            description = "读取手机当前日期、时间与时区。",
            parameters = schemaObject(
                required = emptyList(),
                props = mapOf("timezone" to strProp("IANA 时区，例如 Asia/Shanghai；不填使用手机当前时区")),
            ),
            front = true,
            backend = false,
        ),
        DemoTool(
            name = CALCULATE,
            description = "精确计算四则运算表达式（支持 + - * / 与括号），用于演示后台或前台计算工具。",
            parameters = schemaObject(
                required = listOf("expression"),
                props = mapOf("expression" to strProp("四则运算表达式，例如 (128 * 37) * 0.9")),
            ),
            front = true,
            backend = true,
        ),
    )

    private val byName: Map<String, DemoTool> = all.associateBy { it.name }

    fun spec(name: String): DemoTool? = byName[name]

    /** JSON Schema declarations sent in session.tools. Unknown names are skipped. */
    fun frontSchemas(names: Collection<String>): List<JsonValue> = names.mapNotNull { byName[it]?.takeIf { t -> t.front } }
        .map { declaration(it) }

    fun backendSchemas(names: Collection<String>): List<JsonValue> = names.mapNotNull { byName[it]?.takeIf { t -> t.backend } }
        .map { declaration(it) }

    private fun declaration(t: DemoTool): JsonValue = JsonValue.of(
        "type" to "function",
        "name" to t.name,
        "description" to t.description,
        "parameters" to t.parameters,
    )

    fun lookupStock(item: String, color: String? = null, includeZero: Boolean = false): JsonValue {
        val wanted = item.trim().lowercase(Locale.ROOT)
        val matchItem = catalog.filter { it.item.lowercase(Locale.ROOT) == wanted || it.item.contains(item.trim()) || item.contains(it.item) }
        if (matchItem.isEmpty()) {
            return JsonValue.of(
                "error" to "未找到商品",
                "item" to item,
                "available_items" to catalog.map { it.item }.distinct(),
            )
        }
        val byColor = if (color.isNullOrBlank()) matchItem else matchItem.filter { it.color == color.trim() || it.color.contains(color.trim()) || color.contains(it.color) }
        val rows = byColor.filter { includeZero || it.count > 0 }
        if (rows.isEmpty()) {
            return JsonValue.of(
                "error" to if (byColor.isEmpty()) "该颜色没有库存记录" else "该颜色已售罄",
                "item" to matchItem.first().item,
                "color" to (color ?: ""),
                "stock" to 0,
                "colors" to matchItem.associate { it.color to it.count },
            )
        }
        val total = rows.sumOf { it.count }
        return JsonValue.of(
            "item" to rows.first().item,
            "store" to rows.first().store,
            "color" to if (color.isNullOrBlank()) "全部" else color,
            "stock" to total,
            "details" to rows.map { JsonValue.of("color" to it.color, "stock" to it.count) },
            "note" to "本地演示数据，非真实库存",
        )
    }

    /**
     * Execute a declared tool. Invalid arguments, unknown tools, and arithmetic
     * errors come back as `{ "error": ... }` so the model can recover instead of
     * crashing the session.
     */
    fun execute(name: String, arguments: JsonValue?, ctx: ToolContext): JsonValue {
        val args = when (arguments) {
            null, JsonValue.Null -> JsonValue.Obj(emptyMap())
            is JsonValue.Obj -> arguments
            is JsonValue.Str -> JsonValue.parse(arguments.value) as? JsonValue.Obj
                ?: return err("arguments_invalid_json", "函数参数不是合法的 JSON 对象")
            else -> return err("arguments_invalid", "函数参数必须是 JSON 对象")
        }
        val spec = byName[name] ?: return err("unknown_tool", "未声明的工具：$name")
        return try {
            when (name) {
                LOOKUP_STOCK -> {
                    val item = args["item"]?.string?.trim().orEmpty()
                    if (item.isEmpty()) return err("missing_argument", "缺少必填参数 item")
                    val color = args["color"]?.string?.trim()?.takeIf { it.isNotEmpty() }
                    lookupStock(item, color, args["include_zero"]?.bool == true)
                }
                GET_DEVICE_INFO -> JsonValue.of(
                    "manufacturer" to ctx.device.manufacturer,
                    "model" to ctx.device.model,
                    "android" to ctx.device.release,
                    "sdk" to ctx.device.sdk,
                    "abi" to ctx.device.abi,
                    "note" to "本地演示设备信息",
                )
                GET_CURRENT_TIME -> {
                    val tz = args["timezone"]?.string?.trim()?.takeIf { it.isNotEmpty() }
                        ?.let { runCatching { ZoneId.of(it) }.getOrNull() }
                        ?: ctx.zone
                    val zoned = ctx.now.atZone(tz)
                    JsonValue.of(
                        "iso" to DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(zoned),
                        "local" to DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").format(zoned),
                        "timezone" to tz.id,
                    )
                }
                CALCULATE -> {
                    val expr = args["expression"]?.string?.trim().orEmpty()
                    if (expr.isEmpty()) return err("missing_argument", "缺少必填参数 expression")
                    val value = Calculator.eval(expr)
                        ?: return err("invalid_expression", "无法计算表达式：$expr")
                    val clean = Calculator.round(value)
                    JsonValue.of(
                        "expression" to expr,
                        "result" to clean,
                        "formatted" to Calculator.format(clean),
                    )
                }
                else -> err("unknown_tool", "工具未实现：$name")
            }
        } catch (t: Throwable) {
            err("tool_failed", "${spec.name} 执行失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun err(code: String, message: String) = JsonValue.of("error" to message, "code" to code)
}

/** Small recursive-descent arithmetic evaluator; no eval, no identifiers. */
object Calculator {
    fun eval(raw: String): Double? {
        val s = normalize(raw)
        if (s.isEmpty() || s.length > 200) return null
        val p = Parser(s)
        val v = p.expr() ?: return null
        p.skipWs()
        if (!p.atEnd()) return null
        if (v.isNaN() || v.isInfinite()) return null
        return v
    }

    private const val SAFE_ROUND_LIMIT = 1e12

    fun round(v: Double): Double {
        // v * 1e6 overflows Long above ~9.2e12; leave large magnitudes unrounded instead of wrapping.
        if (abs(v) >= SAFE_ROUND_LIMIT) return v
        return (v * 1_000_000.0).roundToLong() / 1_000_000.0
    }

    fun format(v: Double): String {
        if (abs(v) >= SAFE_ROUND_LIMIT) {
            return runCatching { java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString() }
                .getOrElse { String.format(Locale.US, "%.6g", v) }
        }
        val rounded = round(v)
        return if (abs(rounded - rounded.roundToLong()) < 1e-9) rounded.roundToLong().toString()
        else String.format(Locale.US, "%.6f", rounded).trimEnd('0').trimEnd('.')
    }

    private fun normalize(s: String): String = s
        .replace('×', '*').replace('✕', '*').replace('x', '*').replace('X', '*')
        .replace('÷', '/').replace('（', '(').replace('）', ')')
        .replace('＋', '+').replace('－', '-').replace('，', ',')
        .replace(",", "").replace(" ", "").replace("\u00a0", "")

    private class Parser(private val s: String) {
        private var i = 0
        fun atEnd() = i >= s.length
        fun skipWs() { while (i < s.length && s[i].isWhitespace()) i++ }

        fun expr(): Double? {
            var v = term() ?: return null
            while (true) {
                skipWs()
                if (i >= s.length) return v
                when (s[i]) {
                    '+' -> { i++; v += term() ?: return null }
                    '-' -> { i++; v -= term() ?: return null }
                    else -> return v
                }
            }
        }

        private fun term(): Double? {
            var v = factor() ?: return null
            while (true) {
                skipWs()
                if (i >= s.length) return v
                when (s[i]) {
                    '*' -> { i++; v *= factor() ?: return null }
                    '/' -> {
                        i++
                        val d = factor() ?: return null
                        if (d == 0.0) return null
                        v /= d
                    }
                    else -> return v
                }
            }
        }

        private fun factor(): Double? {
            skipWs()
            if (i >= s.length) return null
            if (s[i] == '+') { i++; return factor() }
            if (s[i] == '-') { i++; return factor()?.let { -it } }
            if (s[i] == '(') {
                i++
                val v = expr() ?: return null
                skipWs()
                if (i >= s.length || s[i] != ')') return null
                i++
                return v
            }
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            if (start == i) return null
            return s.substring(start, i).toDoubleOrNull()
        }
    }
}
