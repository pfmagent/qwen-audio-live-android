// Structured, Chinese-readable diagnostics. The shape follows Alma's Log/LogStore
// (logcat + in-memory ring + append-only file + rotation + CrashLog), upgraded to
// one JSON object per line so an AI can replay a session with stable field names.
package com.example.qwenaudiolive.support

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log as ALog
import com.example.qwenaudiolive.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

enum class LogLevel(val key: String, val label: String, val rank: Int) {
    DEBUG("debug", "调试", 0),
    INFO("info", "信息", 1),
    WARN("warn", "警告", 2),
    ERROR("error", "错误", 3);

    companion object {
        fun of(raw: String?): LogLevel = entries.firstOrNull { it.key == raw } ?: INFO
    }
}

private val STANDARD_KEYS = setOf(
    "ts", "t", "seq", "level", "cat", "event", "msg", "trace", "conn", "sid", "dur_ms", "data", "err",
)
private val ID_KEYS = listOf(
    "event_id", "client_event_id", "delegation_id", "target_delegation_id",
    "call_id", "response_id", "request_event_id",
)

data class LogEntry(
    val at: Instant,
    val monoMs: Long,
    val level: LogLevel,
    val cat: String,
    val event: String,
    val msg: String,
    val trace: String? = null,
    val conn: String? = null,
    val sid: String? = null,
    val durMs: Long? = null,
    val ids: Map<String, String> = emptyMap(),
    val data: JsonValue? = null,
    val err: JsonValue? = null,
    /** Process-wide unique id assigned at write time; used as a stable list key. */
    val seq: Long = 0L,
) {
    fun toJson(): JsonValue {
        val m = LinkedHashMap<String, JsonValue>()
        m["ts"] = JsonValue.Str(Iso.format(at))
        m["t"] = JsonValue.Num(monoMs.toDouble())
        if (seq > 0) m["seq"] = JsonValue.Num(seq.toDouble())
        m["level"] = JsonValue.Str(level.key)
        m["cat"] = JsonValue.Str(cat)
        m["event"] = JsonValue.Str(event)
        m["msg"] = JsonValue.Str(Redactor.redactText(msg, 2000))
        trace?.takeIf { it.isNotEmpty() }?.let { m["trace"] = JsonValue.Str(it) }
        conn?.takeIf { it.isNotEmpty() }?.let { m["conn"] = JsonValue.Str(it) }
        sid?.takeIf { it.isNotEmpty() }?.let { m["sid"] = JsonValue.Str(it) }
        durMs?.let { m["dur_ms"] = JsonValue.Num(it.toDouble()) }
        for (k in ID_KEYS) ids[k]?.takeIf { it.isNotEmpty() }?.let { m[k] = JsonValue.Str(it) }
        data?.let { m["data"] = it }
        err?.let { m["err"] = it }
        return JsonValue.Obj(m)
    }

    fun toLine(): String = toJson().text

    /** Local-time clock for the log viewer; file timestamps stay ISO/UTC. */
    fun localStamp(): String = uiStamp.format(at)

    companion object {
        private val uiStamp: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())

        fun fromJson(v: JsonValue): LogEntry? {
            val ts = v["ts"]?.string ?: return null
            val at = Iso.parse(ts) ?: return null
            val ids = LinkedHashMap<String, String>()
            for (k in ID_KEYS) v[k]?.string?.let { ids[k] = it }
            return LogEntry(
                at = at,
                monoMs = v["t"]?.long ?: 0L,
                level = LogLevel.of(v["level"]?.string),
                cat = v["cat"]?.string ?: "app",
                event = v["event"]?.string ?: "unknown",
                msg = v["msg"]?.string ?: "",
                trace = v["trace"]?.string,
                conn = v["conn"]?.string,
                sid = v["sid"]?.string,
                durMs = v["dur_ms"]?.long,
                ids = ids,
                data = v["data"],
                err = v["err"],
                seq = v["seq"]?.long ?: 0L,
            )
        }

        fun parseLine(line: String): LogEntry? = JsonValue.parse(line)?.let { fromJson(it) }

        /** Compact human line used for copying; the JSON line stays the source of truth. */
        fun format(e: LogEntry): String {
            val id = if (e.trace.isNullOrEmpty()) "" else " [${e.trace}]"
            return "${uiStamp.withZone(ZoneId.systemDefault()).format(e.at)}$id ${e.level.label}/${e.cat} ${e.event}: ${e.msg}"
        }
    }
}

/** Append-only JSONL file with 7-day / size-bounded rotation. Pure enough for JVM tests. */
class LogFile(
    val file: File,
    private val keepDays: Long = 7,
    private val maxBytes: Long = 16L * 1024 * 1024,
    private val keepBytes: Long = 8L * 1024 * 1024,
) {
    private fun readAll(): List<LogEntry> =
        runCatching { file.readLines() }.getOrDefault(emptyList()).mapNotNull { LogEntry.parseLine(it) }

    private fun keepTail(all: List<LogEntry>): List<LogEntry> {
        var bytes = 0L
        var i = all.size
        while (i > 0) {
            val n = all[i - 1].toLine().toByteArray(Charsets.UTF_8).size + 1L
            if (bytes + n > keepBytes) break
            bytes += n
            i--
        }
        return all.subList(i, all.size)
    }

    private fun rewrite(entries: List<LogEntry>) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(entries.joinToString("") { it.toLine() + "\n" })
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }

    /** Load the retained tail, rewriting the file when old lines were dropped. */
    fun restore(now: Instant = Instant.now()): List<LogEntry> {
        file.parentFile?.mkdirs()
        val all = readAll()
        val since = now.minus(Duration.ofDays(keepDays))
        val fresh = all.filter { !it.at.isBefore(since) }
        val kept = keepTail(fresh)
        if (kept.size != all.size || fresh.size != all.size) rewrite(kept)
        return kept
    }

    fun append(entry: LogEntry) {
        file.parentFile?.mkdirs()
        file.appendText(entry.toLine() + "\n")
    }

    fun maybeTrim() {
        if (file.length() <= maxBytes) return
        val kept = keepTail(readAll())
        rewrite(kept)
    }

    fun readRange(from: Instant?, to: Instant?): List<LogEntry> = readAll().filter { e ->
        (from == null || !e.at.isBefore(from)) && (to == null || !e.at.isAfter(to))
    }

    fun clear() {
        file.parentFile?.mkdirs()
        file.writeText("")
    }
}

/** Process-wide log store: ring buffer shown in-app + JSONL file that survives relaunch. */
object LogStore {
    private const val CAPACITY = 1000
    private val lock = Any()
    private val entries = ArrayDeque<LogEntry>()
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "qwen-log-io").apply { isDaemon = true } }
    private val appended = AtomicLong()
    @Volatile private var restored = false
    @Volatile var file: LogFile? = null
        private set

    fun init(context: Context) {
        if (file != null) return
        file = LogFile(File(File(context.filesDir, "diagnostics").apply { mkdirs() }, "events.jsonl"))
    }

    private fun ensureRestored() {
        if (restored) return
        synchronized(lock) {
            if (restored) return
            restored = true
            val f = file ?: return
            val kept = runCatching { f.restore() }.getOrDefault(emptyList())
            entries.addAll(kept.takeLast(CAPACITY))
            if (kept.isNotEmpty()) {
                val gap = Duration.between(kept.last().at, Instant.now()).seconds.coerceAtLeast(0)
                val marker = LogEntry(
                    at = Instant.now(), monoMs = SystemClock.elapsedRealtime(), level = LogLevel.INFO,
                    cat = "app", event = "app.relaunch", msg = "应用重新启动（距上条日志 $gap 秒）",
                )
                entries.addLast(marker)
                io.execute { runCatching { f.append(marker) } }
            }
        }
    }

    fun append(entry: LogEntry) {
        ensureRestored()
        synchronized(lock) {
            entries.addLast(entry)
            while (entries.size > CAPACITY) entries.removeFirst()
        }
        val f = file ?: return
        val line = entry.toLine()
        io.execute {
            runCatching {
                f.append(entry)
                if (appended.incrementAndGet() % 100L == 0L) f.maybeTrim()
            }
        }
    }

    fun snapshot(): List<LogEntry> {
        ensureRestored()
        return synchronized(lock) { entries.toList() }
    }

    fun clear() {
        synchronized(lock) { entries.clear() }
        val f = file ?: return
        io.execute { runCatching { f.clear() } }
    }

    /** Entries from disk for [from]..[to], queued behind pending appends. */
    fun range(from: Instant?, to: Instant?): List<LogEntry> {
        ensureRestored()
        val f = file ?: return snapshot().filter { e ->
            (from == null || !e.at.isBefore(from)) && (to == null || !e.at.isAfter(to))
        }
        val done = CompletableFuture<List<LogEntry>>()
        io.execute {
            done.complete(runCatching { f.readRange(from, to) }.getOrDefault(emptyList()))
        }
        return runCatching { done.get() }.getOrDefault(emptyList())
    }

    internal fun resetForTests(f: LogFile) {
        synchronized(lock) { entries.clear() }
        file = f
        restored = false
        appended.set(0)
    }
}

/** Uncaught exceptions survive process death and enter the next launch's log. */
object CrashLog {
    private var file: File? = null
    var last: String? = null
        private set

    fun install(context: Context) {
        val dir = File(context.filesDir, "diagnostics").apply { mkdirs() }
        val f = File(dir, "last-crash.txt")
        file = f
        marker = File(dir, ".last-crash-carried")
        last = runCatching { f.takeIf { it.exists() }?.readText() }.getOrNull()?.takeIf { it.isNotBlank() }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { f.writeText(report(thread, error)) }
            previous?.uncaughtException(thread, error)
        }
    }

    private var marker: File? = null

    /** Current crash report for diagnostics exports (kept until logs are cleared or a new crash overwrites it). */
    fun current(): String? = last ?: runCatching { file?.takeIf { it.isFile }?.readText() }.getOrNull()?.takeIf { it.isNotBlank() }

    /** Carry the previous run's crash into the structured log once; the file is kept for diagnostics. */
    fun carryIntoLog() {
        val text = last ?: return
        val hash = Redactor.hashPrefix(text)
        val carried = runCatching { marker?.takeIf { it.isFile }?.readText() }.getOrNull()
        if (carried != hash) {
            Diag.error(
                cat = "app", event = "crash.previous",
                msg = "上次运行发生未捕获异常，崩溃报告已带入诊断日志",
                data = JsonValue.of("excerpt" to Redactor.redactText(text, 2000), "chars" to text.length),
            )
            runCatching { marker?.writeText(hash) }
        }
    }

    fun clear() {
        last = null
        runCatching { file?.delete() }
        runCatching { marker?.delete() }
    }

    private fun report(thread: Thread, error: Throwable): String {
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        val device = runCatching { Diag.deviceLine }.getOrDefault("Qwen Audio Live ${BuildConfig.VERSION_NAME}")
        return "${Instant.now()} · $device · 线程 ${thread.name}\n${Redactor.redactText(trace, 16_000)}"
    }
}

/**
 * The single logging front door. Every entry is redacted before it reaches the
 * ring, the JSONL file, or logcat. `msg` is Chinese; `event` is a stable English
 * code documented in docs/logging.md and AGENTS.md.
 */
object Diag {
    @Volatile var recordText: Boolean = true
    @Volatile var minLevel: LogLevel = LogLevel.INFO
    @Volatile var logcatEnabled: Boolean = true
    @Volatile private var sink: ((LogEntry) -> Unit)? = null
    @Volatile private var testEntries: MutableList<LogEntry>? = null
    @Volatile private var ready: Boolean = false
    private val seq = AtomicLong(0)

    private fun monoNow(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }

    val deviceLine: String
        get() {
            val abi = Platform.abis.joinToString("/")
            return "Qwen Audio Live ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · $abi"
        }

    fun init(context: Context) {
        LogStore.init(context)
        ready = true
        logcatEnabled = true
        sink = null
    }

    /** JVM tests install a collector so transports can run without Android. */
    fun testInit(collector: (LogEntry) -> Unit, recordText: Boolean = true, minLevel: LogLevel = LogLevel.DEBUG) {
        val list = ArrayList<LogEntry>()
        testEntries = list
        sink = { e -> list.add(e); collector(e) }
        this.recordText = recordText
        this.minLevel = minLevel
        logcatEnabled = false
        ready = true
    }

    fun testShutdown() {
        sink = null
        testEntries = null
        logcatEnabled = true
        ready = false
        minLevel = LogLevel.INFO
    }

    fun newTrace(): String = "%08x".format((UUID.randomUUID().mostSignificantBits and 0xffffffffL))
    fun newConn(): String = UUID.randomUUID().toString().replace("-", "").take(16)
    fun nextSeq(): Long = seq.incrementAndGet()

    fun debug(cat: String, event: String, msg: String, trace: String? = null, conn: String? = null, sid: String? = null, durMs: Long? = null, ids: Map<String, String> = emptyMap(), data: JsonValue? = null) =
        write(LogLevel.DEBUG, cat, event, msg, trace, conn, sid, durMs, ids, data, null)

    fun info(cat: String, event: String, msg: String, trace: String? = null, conn: String? = null, sid: String? = null, durMs: Long? = null, ids: Map<String, String> = emptyMap(), data: JsonValue? = null, err: JsonValue? = null) =
        write(LogLevel.INFO, cat, event, msg, trace, conn, sid, durMs, ids, data, err)

    fun warn(cat: String, event: String, msg: String, trace: String? = null, conn: String? = null, sid: String? = null, durMs: Long? = null, ids: Map<String, String> = emptyMap(), data: JsonValue? = null, err: JsonValue? = null) =
        write(LogLevel.WARN, cat, event, msg, trace, conn, sid, durMs, ids, data, err)

    fun error(cat: String, event: String, msg: String, trace: String? = null, conn: String? = null, sid: String? = null, durMs: Long? = null, ids: Map<String, String> = emptyMap(), data: JsonValue? = null, err: JsonValue? = null) =
        write(LogLevel.ERROR, cat, event, msg, trace, conn, sid, durMs, ids, data, err)

    /** Protocol TX: one line per non-audio client event, raw JSON redacted and capped. */
    fun protocolOut(event: JsonValue, trace: String?, conn: String?, sid: String? = null) {
        if (event["type"]?.string == "session.input_audio.append") return
        val type = event["type"]?.string ?: "?"
        val ids = idsOf(event)
        info(
            cat = "proto", event = "proto.tx", msg = "发送协议事件 $type",
            trace = trace, conn = conn, sid = sid, ids = ids,
            data = JsonValue.of("type" to type, "raw" to Redactor.rawForLog(event, recordText)),
        )
    }

    /** Protocol RX: one line per non-audio server event; audio deltas are counted by the player. */
    fun protocolIn(event: JsonValue, trace: String?, conn: String?, sid: String? = null) {
        if (event["type"]?.string == "session.output_audio.delta") return
        val type = event["type"]?.string ?: "?"
        val ids = idsOf(event)
        info(
            cat = "proto", event = "proto.rx", msg = "收到协议事件 $type",
            trace = trace, conn = conn, sid = sid, ids = ids,
            data = JsonValue.of("type" to type, "raw" to Redactor.rawForLog(event, recordText)),
        )
    }

    fun idsOf(event: JsonValue): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (k in ID_KEYS) event[k]?.string?.let { if (it.isNotEmpty()) out[k] = it }
        // Server error carries the offending client request id inside error{}.
        event["error"]?.get("event_id")?.string?.let { if (it.isNotEmpty()) out["request_event_id"] = it }
        return out
    }

    /** Server error payload -> structured `err` field. */
    fun serverError(event: JsonValue): JsonValue {
        val e = event["error"] ?: return JsonValue.of("message" to "未知服务端错误")
        val m = LinkedHashMap<String, JsonValue>()
        e["type"]?.string?.let { m["type"] = JsonValue.Str(it) }
        e["code"]?.string?.let { m["code"] = JsonValue.Str(it) }
        e["param"]?.string?.let { m["param"] = JsonValue.Str(it) }
        e["message"]?.string?.let { m["message"] = JsonValue.Str(Redactor.redactText(it, 1000)) }
        e["event_id"]?.string?.let { m["request_event_id"] = JsonValue.Str(it) }
        return JsonValue.Obj(m)
    }

    fun throwableError(t: Throwable, code: String? = null): JsonValue {
        val trace = StringWriter().also { t.printStackTrace(PrintWriter(it)) }.toString()
        return JsonValue.of(
            "code" to (code ?: t.javaClass.simpleName),
            "message" to Redactor.redactText(t.message ?: t.javaClass.simpleName, 1000),
            "stack" to Redactor.redactText(trace, 4000),
        )
    }

    fun entries(): List<LogEntry> = synchronized(this) {
        testEntries?.toList() ?: LogStore.snapshot()
    }

    fun range(from: Instant?, to: Instant?): List<LogEntry> = LogStore.range(from, to)

    fun clear() {
        testEntries?.clear()
        runCatching { LogStore.clear() }
        runCatching { CrashLog.clear() }
    }

    private fun write(
        level: LogLevel, cat: String, event: String, msg: String,
        trace: String?, conn: String?, sid: String?, durMs: Long?, ids: Map<String, String>,
        data: JsonValue?, err: JsonValue?,
    ) {
        if (!ready || level.rank < minLevel.rank) return
        val entry = LogEntry(
            at = Instant.now(),
            monoMs = monoNow(),
            seq = nextSeq(),
            level = level,
            cat = cat,
            event = event,
            msg = Redactor.redactText(msg, 2000),
            trace = trace,
            conn = conn,
            sid = sid,
            durMs = durMs,
            ids = ids,
            data = data?.let { Redactor.redactValue(it, recordText) },
            err = err?.let { Redactor.redactValue(it, recordText) },
        )
        val s = sink
        if (s != null) {
            s(entry)
            return
        }
        if (logcatEnabled) {
            val tag = "QwenLive.$cat"
            val line = entry.msg
            runCatching {
                when (level) {
                    LogLevel.DEBUG -> ALog.d(tag, line)
                    LogLevel.INFO -> ALog.i(tag, line)
                    LogLevel.WARN -> ALog.w(tag, line)
                    LogLevel.ERROR -> ALog.e(tag, line)
                }
            }
        }
        LogStore.append(entry)
    }
}
