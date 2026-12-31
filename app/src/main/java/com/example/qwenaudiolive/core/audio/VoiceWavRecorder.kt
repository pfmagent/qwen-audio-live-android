// 16 kHz mono PCM16 WAV recorder for voice-cloning reference audio. Keeps the
// PCM in memory (max 60 s ≈ 1.9 MB) and writes a WAV when stopped.
package com.example.qwenaudiolive.core.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.example.qwenaudiolive.support.Diag
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

data class RecordedVoice(val file: File, val bytes: ByteArray, val durationMs: Long)

class VoiceWavRecorder(private val context: Context) {
    @Volatile private var running = false
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private val pcm = ByteArrayOutputStream()
    private var samples = 0L
    private var onLevel: (Float) -> Unit = {}
    private var onElapsed: (Long) -> Unit = {}
    private var onError: (String) -> Unit = {}
    private val main = Handler(Looper.getMainLooper())

    val isRecording: Boolean get() = running
    val elapsedMs: Long get() = samples * 1000L / WavWriter.SAMPLE_RATE

    @SuppressLint("MissingPermission")
    fun start(onLevel: (Float) -> Unit, onElapsed: (Long) -> Unit, onError: (String) -> Unit) {
        if (running) return
        this.onLevel = onLevel
        this.onElapsed = onElapsed
        this.onError = onError
        pcm.reset()
        samples = 0
        val min = AudioRecord.getMinBufferSize(WavWriter.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) {
            onError("设备不支持 16 kHz 录音")
            return
        }
        val r = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                WavWriter.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(min, 1024 * 2 * 4),
            )
        } catch (t: Throwable) {
            onError("无法打开麦克风：${t.message ?: t.javaClass.simpleName}")
            return
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            onError("麦克风初始化失败（请检查录音权限）")
            return
        }
        record = r
        running = true
        try {
            r.startRecording()
        } catch (t: Throwable) {
            running = false
            r.release()
            record = null
            onError("开始录音失败：${t.message ?: t.javaClass.simpleName}")
            return
        }
        Diag.info("voice", "voice.record_start", "开始录制音色参考音频（16k 单声道 PCM16）")
        thread = Thread({
            val buf = ShortArray(512)
            var smoothed = 0f
            while (running) {
                val n = try {
                    r.read(buf, 0, buf.size)
                } catch (_: Throwable) {
                    -1
                }
                if (n < 0) break
                if (n == 0) continue
                val bytes = ByteArray(n * 2)
                var sum = 0.0
                for (i in 0 until n) {
                    val s = buf[i].toInt()
                    bytes[i * 2] = (s and 0xff).toByte()
                    bytes[i * 2 + 1] = ((s shr 8) and 0xff).toByte()
                    val v = s / 32768.0
                    sum += v * v
                }
                synchronized(pcm) { pcm.write(bytes); samples += n }
                val rms = sqrt(sum / n)
                val db = 20.0 * log10(max(rms, 1e-6))
                val level = ((db + 45.0) / 35.0).coerceIn(0.0, 1.0).toFloat()
                smoothed = smoothed * 0.6f + level * 0.4f
                val elapsed = samples * 1000L / WavWriter.SAMPLE_RATE
                main.post {
                    if (running) {
                        onLevel(smoothed)
                        onElapsed(elapsed)
                    }
                }
                if (samples >= WavWriter.SAMPLE_RATE.toLong() * 60L) {
                    // Hard stop at 60 s; the sheet sees elapsed == 60000 and finalizes.
                    main.post { if (running) onElapsed(60_000) }
                    break
                }
            }
        }, "qwen-voice-rec").apply { start() }
    }

    /** Stop and return the recording, or null when too short/empty. */
    fun stop(): RecordedVoice? {
        if (!running) return null
        running = false
        val r = record
        record = null
        runCatching { r?.stop() }
        runCatching { thread?.join(600) }
        thread = null
        runCatching { r?.release() }
        val bytes = synchronized(pcm) { pcm.toByteArray() }
        val ms = bytes.size / 2L * 1000L / WavWriter.SAMPLE_RATE
        if (bytes.size < 2 * WavWriter.SAMPLE_RATE) { // at least ~1 s to avoid empty files
            Diag.warn("voice", "voice.record_too_short", "录音过短（${ms} ms），已丢弃", data = com.example.qwenaudiolive.support.JsonValue.of("ms" to ms))
            return null
        }
        return try {
            val wav = WavWriter.pcm16ToWav(bytes)
            val dir = File(context.cacheDir, "voice-clone").apply { mkdirs() }
            val f = File(dir, "reference-${System.currentTimeMillis()}.wav")
            f.writeBytes(wav)
            Diag.info("voice", "voice.record_stop", "录制完成：${ms / 1000.0} 秒，WAV ${wav.size / 1024} KiB", data = com.example.qwenaudiolive.support.JsonValue.of("duration_ms" to ms, "bytes" to wav.size))
            RecordedVoice(f, wav, ms)
        } catch (t: Throwable) {
            Diag.error("voice", "voice.record_save_failed", "保存 WAV 失败：${t.message}", err = Diag.throwableError(t))
            null
        }
    }

    fun cancel() {
        if (!running) return
        running = false
        val r = record
        record = null
        runCatching { r?.stop() }
        runCatching { thread?.join(400) }
        thread = null
        runCatching { r?.release() }
        Diag.info("voice", "voice.record_cancel", "已取消录音")
    }
}
