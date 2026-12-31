package com.example.qwenaudiolive.core.audio

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Minimal WAV writer/reader for 16-bit PCM voice-clone recordings (16 kHz mono). */
object WavWriter {
    const val SAMPLE_RATE = 16_000
    const val CHANNELS = 1
    const val BITS = 16

    fun pcm16ToWav(pcm: ByteArray, sampleRate: Int = SAMPLE_RATE, channels: Int = CHANNELS): ByteArray {
        val dataLen = pcm.size
        val byteRate = sampleRate * channels * BITS / 8
        val blockAlign = channels * BITS / 8
        val out = ByteArrayOutputStream(44 + dataLen)
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(intLe(36 + dataLen))
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        out.write(intLe(16))
        out.write(shortLe(1)) // PCM
        out.write(shortLe(channels))
        out.write(intLe(sampleRate))
        out.write(intLe(byteRate))
        out.write(shortLe(blockAlign))
        out.write(shortLe(BITS))
        out.write("data".toByteArray(Charsets.US_ASCII))
        out.write(intLe(dataLen))
        out.write(pcm)
        return out.toByteArray()
    }

    private fun intLe(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
    private fun shortLe(v: Int): ByteArray = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()

    data class WavInfo(val sampleRate: Int, val channels: Int, val bits: Int, val dataBytes: Long, val durationMs: Long)

    /** Parse a RIFF/WAVE PCM header; null when the bytes are not a supported WAV. */
    fun inspect(bytes: ByteArray): WavInfo? {
        if (bytes.size < 44) return null
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" || String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null
        var pos = 12
        var sampleRate = 0
        var channels = 0
        var bits = 0
        var dataBytes = 0L
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = b.getInt(pos + 4).toLong() and 0xffffffffL
            val body = pos + 8
            if (id == "fmt " && body + 16 <= bytes.size) {
                val fmt = ByteBuffer.wrap(bytes, body, 16).order(ByteOrder.LITTLE_ENDIAN)
                val format = fmt.short.toInt() and 0xffff
                channels = fmt.short.toInt() and 0xffff
                sampleRate = fmt.int
                fmt.int // byte rate
                fmt.short // block align
                bits = fmt.short.toInt() and 0xffff
                if (format != 1) return null
            } else if (id == "data") {
                dataBytes = minOf(size, (bytes.size - body).toLong())
                break
            }
            val next = body + size + (size and 1L)
            if (next <= pos || next > bytes.size) break
            pos = next.toInt()
        }
        if (sampleRate <= 0 || channels <= 0 || bits != 16) return null
        val bytesPerSec = sampleRate.toLong() * channels * 2L
        return WavInfo(sampleRate, channels, bits, dataBytes, if (bytesPerSec > 0) dataBytes * 1000L / bytesPerSec else 0L)
    }
}
