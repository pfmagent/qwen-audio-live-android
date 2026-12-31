// WebSocket transport audio: 16 kHz mono PCM16LE uplink in 20 ms / 640 B frames
// and a 24 kHz mono PCM16LE streaming AudioTrack downlink. A synthetic zero
// clock keeps the server's media timeline moving for text-only sessions.
package com.example.qwenaudiolive.core.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import com.example.qwenaudiolive.core.protocol.AudioCodec
import com.example.qwenaudiolive.core.session.AudioStats
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.Platform
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class WsAudio(
    private val conn: String,
    private val allowSilence: Boolean,
    private val trace: String,
    private val sendBase64: (String) -> Boolean,
    private val onStats: (AudioStats) -> Unit,
    private val onPlaying: (Boolean) -> Unit,
    private val onNote: (String) -> Unit,
    private val onError: (String) -> Unit,
    /** Debug builds only: stream a raw 16 kHz mono PCM16LE file as the microphone (emulator without audio). */
    private val debugPcm: java.io.File? = null,
) {
    @Volatile private var running = false
    @Volatile private var mutedAck = false
    @Volatile private var uplinkRunning = false
    @Volatile private var playerRunning = false
    @Volatile private var note = ""
    @Volatile private var micAvailable = false
    private var debugBytes: ByteArray? = null
    private var debugOffset = 0

    private var record: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var noise: NoiseSuppressor? = null
    private var uplinkThread: Thread? = null
    private var playerThread: Thread? = null
    private var track: AudioTrack? = null
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val queueBytes = AtomicInteger(0)
    private val flushRequested = AtomicBoolean(false)
    private val baseT = System.nanoTime()

    private val framesSent = AtomicInteger(0)
    private val bytesSent = java.util.concurrent.atomic.AtomicLong(0)
    private val framesPlayed = AtomicInteger(0)
    private val bytesPlayed = java.util.concurrent.atomic.AtomicLong(0)
    private var micLevel = 0f
    private var outLevel = 0f
    private var lastStatsMs = 0L
    private var lastDiagMs = 0L
    private var playing = false
    private var writtenFrames = 0L
    private var lastPlaybackSeen = 0L

    val usingSilence: Boolean get() = !micAvailable && debugBytes == null
    val currentNote: String get() = note

    fun start() {
        if (running) return
        running = true
        initPlayer()
        initUplink()
        playerThread = Thread({ playerLoop() }, "qwen-audio-player").apply { start() }
        uplinkThread = Thread({ uplinkLoop() }, "qwen-audio-mic").apply { start() }
        Diag.info("audio", "audio.start", "WebSocket 音频已启动（${if (debugBytes != null) "调试 PCM 回放" else if (micAvailable) "16k 麦克风" else "合成静音帧"} → 24k 播放）", trace = trace, conn = conn, data = com.example.qwenaudiolive.support.JsonValue.of("silence" to (debugBytes == null && !micAvailable), "debug_pcm" to (debugBytes != null), "uplink_rate" to 16000, "downlink_rate" to 24000))
    }

    /** Called only after the server confirms session.input_audio.muted/unmuted. */
    fun onMuteAck(muted: Boolean) {
        mutedAck = muted
        Diag.info("audio", "audio.mute_ack", if (muted) "服务端已确认静音，停止上行音频（继续排空麦克风）" else "服务端已确认恢复，重新开始上行音频", trace = trace, conn = conn)
    }

    /** Stop microphone/upload only; keep the player alive briefly for final audio. */
    fun stopUplink() {
        uplinkRunning = false
        // Unblock AudioRecord.read before joining so stop() cannot race the reader thread.
        runCatching { record?.stop() }
        val t = uplinkThread
        uplinkThread = null
        runCatching { t?.join(500) }
        runCatching { record?.release() }
        record = null
        runCatching { aec?.release() }
        runCatching { noise?.release() }
        aec = null
        noise = null
    }

    fun stop() {
        if (!running && track == null) return
        running = false
        stopUplink()
        playerRunning = false
        queue.clear()
        queueBytes.set(0)
        val t = playerThread
        playerThread = null
        runCatching { t?.join(600) }
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.stop() }
        runCatching { track?.release() }
        track = null
        setPlaying(false)
        Diag.info("audio", "audio.stop", "WebSocket 音频已停止", trace = trace, conn = conn, data = com.example.qwenaudiolive.support.JsonValue.of("frames_sent" to framesSent.get(), "bytes_sent" to bytesSent.get(), "frames_played" to framesPlayed.get(), "bytes_played" to bytesPlayed.get()))
    }

    /** Server said the reply was interrupted: drop buffered audio immediately. */
    fun interrupt() {
        flushRequested.set(true)
        queue.clear()
        queueBytes.set(0)
        Diag.info("audio", "audio.interrupted", "收到 session.output_audio.interrupted，清空本地播放缓冲", trace = trace, conn = conn, data = com.example.qwenaudiolive.support.JsonValue.of("queue_ms" to queueMs()))
    }

    /**
     * Enqueue a 24 kHz PCM chunk. The service streams all-zero placeholder
     * chunks continuously from session start (observed live, rms=0); they keep
     * the media timeline alive but must not make the UI look like the
     * assistant is speaking. Returns true when audible PCM was enqueued.
     */
    fun enqueueBase64(delta: String): Boolean {
        if (!playerRunning) return false
        val bytes = AudioCodec.decode(delta) ?: return false
        if (bytes.isEmpty()) return false
        if (isSilent(bytes)) return false
        val even = if (bytes.size % 2 == 0) bytes else bytes.copyOf(bytes.size - 1)
        if (queueBytes.get() + even.size > MAX_QUEUE_BYTES) {
            Diag.warn("audio", "audio.queue_full", "播放队列超过 ${MAX_QUEUE_BYTES / 48000} 秒，丢弃新到达的音频块", trace = trace, conn = conn)
            return false
        }
        queueBytes.addAndGet(even.size)
        queue.offer(even)
        return true
    }

    /**
     * Below this RMS (about -50 dBFS) a chunk is treated as the service's
     * placeholder/prewarm silence rather than speech. Live probes showed long
     * runs of exact-zero chunks and occasional tiny prewarm blips before the
     * first real reply; neither should make the UI claim "speaking" or set the
     * first-reply latency.
     */
    private fun isSilent(bytes: ByteArray): Boolean {
        val n = bytes.size / 2
        if (n <= 0) return true
        var sum = 0.0
        for (i in 0 until n) {
            val lo = bytes[i * 2].toInt() and 0xff
            val hi = bytes[i * 2 + 1].toInt()
            val v = ((hi shl 8) or lo).toShort() / 32768.0
            sum += v * v
        }
        val rms = kotlin.math.sqrt(sum / n)
        return rms < 0.003
    }

    /** 24 kHz mono PCM16 stats for the Lab, summarized rather than per-frame. */
    fun snapshotStats(): AudioStats = AudioStats(
        framesSent = framesSent.get(),
        bytesSent = bytesSent.get(),
        framesPlayed = framesPlayed.get(),
        bytesPlayed = bytesPlayed.get(),
        queueMs = queueMs(),
        level = micLevel,
        outputLevel = outLevel,
        note = note,
    )

    // MARK: - Uplink

    @SuppressLint("MissingPermission")
    private fun initUplink() {
        uplinkRunning = true
        val dbg = debugPcm
        if (dbg != null && dbg.isFile) {
            runCatching {
                val all = dbg.readBytes()
                val cap = AudioCodec.INPUT_RATE * 2 * 60
                debugBytes = if (all.size > cap) all.copyOf(cap) else all
                debugOffset = 0
                micAvailable = false
                note = "调试：回放 16 kHz PCM 文件（${(debugBytes!!.size / 32000.0)} 秒）"
                onNote(note)
                Diag.info("audio", "audio.debug_pcm", note, trace = trace, conn = conn, data = com.example.qwenaudiolive.support.JsonValue.of("bytes" to debugBytes!!.size, "file" to dbg.name))
            }
            if (debugBytes != null) return
        }
        if (!allowSilence) {
            try {
                val min = AudioRecord.getMinBufferSize(AudioCodec.INPUT_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (min > 0) {
                    val r = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        AudioCodec.INPUT_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        max(min, AudioCodec.INPUT_FRAME_BYTES * 8),
                    )
                    if (r.state == AudioRecord.STATE_INITIALIZED) {
                        record = r
                        micAvailable = true
                        runCatching { AcousticEchoCanceler.isAvailable().takeIf { it }?.let { aec = AcousticEchoCanceler.create(r.audioSessionId)?.apply { enabled = true } } }
                        runCatching { NoiseSuppressor.isAvailable().takeIf { it }?.let { noise = NoiseSuppressor.create(r.audioSessionId)?.apply { enabled = true } } }
                        r.startRecording()
                        note = "16k PCM 麦克风采集"
                    } else {
                        r.release()
                    }
                }
            } catch (t: Throwable) {
                note = "麦克风不可用，已切换为合成静音帧：${t.message ?: t.javaClass.simpleName}"
                onNote(note)
                Diag.warn("audio", "audio.mic_fallback", note, trace = trace, conn = conn, err = Diag.throwableError(t))
            }
        } else {
            note = "仅文字模式：发送 20ms 合成静音帧以推进媒体时间线"
        }
        if (!micAvailable) Diag.info("audio", "audio.silence_clock", "上行使用合成静音帧（20ms / 640B）", trace = trace, conn = conn)
    }

    private fun uplinkLoop() {
        val shorts = ShortArray(AudioCodec.INPUT_FRAME_SAMPLES)
        val bytes = ByteArray(AudioCodec.INPUT_FRAME_BYTES)
        var nextTick = System.nanoTime()
        val dbgBytes = debugBytes
        while (running && uplinkRunning) {
            if (dbgBytes != null) {
                // Debug replay: pace 640-byte frames at 20 ms, then continue with silence.
                nextTick += TimeUnit.MILLISECONDS.toNanos(AudioCodec.FRAME_MS.toLong())
                val wait = nextTick - System.nanoTime()
                if (wait > 0) runCatching { Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt()) } else if (wait < -100_000_000) nextTick = System.nanoTime()
                if (debugOffset < dbgBytes.size) {
                    val n = minOf(AudioCodec.INPUT_FRAME_BYTES, dbgBytes.size - debugOffset)
                    java.lang.System.arraycopy(dbgBytes, debugOffset, bytes, 0, n)
                    for (i in n until bytes.size) { bytes[i] = 0 }
                    debugOffset += n
                    micLevel = if (n > 0) smooth(micLevel, levelOfBytes(bytes)) else 0f
                } else {
                    for (i in bytes.indices) bytes[i] = 0
                    micLevel = 0f
                }
                if (!mutedAck && sendBase64(Base64.getEncoder().encodeToString(bytes))) {
                    framesSent.incrementAndGet()
                    bytesSent.addAndGet(bytes.size.toLong())
                }
                publishStatsThrottled()
                continue
            }
            val rec = record
            val frame: ByteArray? = if (rec != null) {
                val n = try {
                    rec.read(shorts, 0, shorts.size)
                } catch (_: Throwable) {
                    -1
                }
                if (n < 0) {
                    // stopUplink() unblocks AudioRecord.read() by stopping the recorder; that is a
                    // normal shutdown, not a microphone failure.
                    if (!running || !uplinkRunning) break
                    note = "麦克风读取失败，已切换为合成静音帧"
                    runCatching { rec.stop() }
                    runCatching { rec.release() }
                    record = null
                    micAvailable = false
                    onNote(note)
                    continue
                }
                if (n > 0) {
                    for (i in 0 until n) {
                        val s = shorts[i].toInt()
                        bytes[i * 2] = (s and 0xff).toByte()
                        bytes[i * 2 + 1] = ((s shr 8) and 0xff).toByte()
                    }
                    for (i in n until shorts.size) {
                        bytes[i * 2] = 0; bytes[i * 2 + 1] = 0
                    }
                    micLevel = smooth(micLevel, levelOf(shorts, n))
                    bytes
                } else {
                    // no frame; pace briefly
                    runCatching { Thread.sleep(5) }
                    null
                }
            } else {
                // Silence clock paced at exactly 20 ms per 640-byte frame.
                nextTick += TimeUnit.MILLISECONDS.toNanos(AudioCodec.FRAME_MS.toLong())
                val wait = nextTick - System.nanoTime()
                if (wait > 0) runCatching { Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt()) } else if (wait < -100_000_000) nextTick = System.nanoTime()
                micLevel = 0f
                bytes
            }
            if (frame != null && !mutedAck) {
                val b64 = Base64.getEncoder().encodeToString(frame)
                if (sendBase64(b64)) {
                    framesSent.incrementAndGet()
                    bytesSent.addAndGet(frame.size.toLong())
                }
            } else if (mutedAck) {
                micLevel = 0f
            }
            publishStatsThrottled()
        }
    }

    // MARK: - Downlink

    private fun initPlayer() {
        playerRunning = true
        try {
            val min = AudioTrack.getMinBufferSize(AudioCodec.OUTPUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val buf = max(min * 2, AudioCodec.OUTPUT_RATE * 2 * 100 / 1000) // at least ~100 ms
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(AudioCodec.OUTPUT_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val t = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(buf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (t.state != AudioTrack.STATE_INITIALIZED) {
                t.release()
                throw IllegalStateException("AudioTrack 初始化失败")
            }
            track = t
            t.play()
        } catch (t: Throwable) {
            note = "播放器初始化失败：${t.message ?: t.javaClass.simpleName}"
            onError(note)
            Diag.error("audio", "audio.player_init_failed", note, trace = trace, conn = conn, err = Diag.throwableError(t))
            playerRunning = false
        }
    }

    private fun playerLoop() {
        val t = track ?: return
        while (playerRunning) {
            if (flushRequested.getAndSet(false)) {
                runCatching { t.pause() }
                runCatching { t.flush() }
                writtenFrames = 0L
                lastPlaybackSeen = 0L
                runCatching { t.play() }
                setPlaying(false)
            }
            val chunk = try {
                queue.poll(20, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            }
            if (chunk != null) {
                val n = queueBytes.addAndGet(-chunk.size)
                if (n < 0) queueBytes.set(0)
                val written = try {
                    t.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                } catch (_: Throwable) {
                    -1
                }
                if (written > 0) {
                    writtenFrames += written / 2
                    framesPlayed.incrementAndGet()
                    bytesPlayed.addAndGet(written.toLong())
                    outLevel = smooth(outLevel, levelOfBytes(chunk))
                    if (!playing) setPlaying(true)
                } else if (written < 0) {
                    note = "音频播放写入失败"
                    onError(note)
                }
            } else {
                outLevel = outLevel * 0.7f
            }
            updatePlaybackState(t)
            publishStatsThrottled()
        }
    }

    private fun updatePlaybackState(t: AudioTrack) {
        val head = runCatching { t.playbackHeadPosition.toLong() and 0xffffffffL }.getOrDefault(lastPlaybackSeen)
        if (head < lastPlaybackSeen) {
            // Head reset after a flush/underrun restart: rebase so we do not stay "playing" forever.
            writtenFrames = 0L
        }
        lastPlaybackSeen = head
        val remaining = (writtenFrames - head).coerceAtLeast(0L)
        val nowPlaying = remaining > 0L || !queue.isEmpty()
        if (nowPlaying != playing) setPlaying(nowPlaying)
        if (!nowPlaying && writtenFrames != 0L) writtenFrames = 0L
    }

    private fun setPlaying(v: Boolean) {
        if (playing == v) return
        playing = v
        runCatching { onPlaying(v) }
    }

    private fun queueMs(): Int {
        val q = queueBytes.get().coerceAtLeast(0) / 48 // 24 kHz * 2 bytes = 48 B/ms
        val head = runCatching { (track?.playbackHeadPosition?.toLong() ?: 0L) and 0xffffffffL }.getOrDefault(0L)
        val bufferedFrames = (writtenFrames - head).coerceAtLeast(0L)
        return (q + bufferedFrames * 1000L / AudioCodec.OUTPUT_RATE).toInt()
    }

    private fun publishStatsThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastStatsMs < 250 && now - lastDiagMs < 5000) return
        lastStatsMs = now
        val stats = snapshotStats()
        runCatching { onStats(stats) }
        if (now - lastDiagMs >= 5000) {
            lastDiagMs = now
            Diag.debug("audio", "audio.stats", "音频统计：上行 ${stats.framesSent} 帧 / ${stats.bytesSent} B，下行 ${stats.framesPlayed} 块 / ${stats.bytesPlayed} B，缓冲 ${stats.queueMs} ms", trace = trace, conn = conn, data = com.example.qwenaudiolive.support.JsonValue.of("frames_sent" to stats.framesSent, "bytes_sent" to stats.bytesSent, "frames_played" to stats.framesPlayed, "bytes_played" to stats.bytesPlayed, "queue_ms" to stats.queueMs, "mic_level" to stats.level.toDouble(), "out_level" to stats.outputLevel.toDouble(), "note" to stats.note))
        }
    }

    private fun levelOf(samples: ShortArray, n: Int): Float {
        if (n <= 0) return 0f
        var sum = 0.0
        for (i in 0 until n) {
            val v = samples[i].toDouble() / 32768.0
            sum += v * v
        }
        val rms = sqrt(sum / n)
        val db = 20.0 * log10(max(rms, 1e-6))
        return ((db + 45.0) / 35.0).coerceIn(0.0, 1.0).toFloat()
    }

    private fun levelOfBytes(bytes: ByteArray): Float {
        val n = bytes.size / 2
        if (n <= 0) return 0f
        var sum = 0.0
        for (i in 0 until n) {
            val lo = bytes[i * 2].toInt() and 0xff
            val hi = bytes[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
            sum += s * s
        }
        val rms = sqrt(sum / n)
        val db = 20.0 * log10(max(rms, 1e-6))
        return ((db + 45.0) / 35.0).coerceIn(0.0, 1.0).toFloat()
    }

    private fun smooth(prev: Float, next: Float): Float = prev * 0.6f + next * 0.4f

    companion object {
        private const val MAX_QUEUE_BYTES = 24_000 * 2 * 20 // 20 seconds
    }
}
