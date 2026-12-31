// One audio focus request for the whole call (Alma's VoicePlayback pattern,
// adapted to a long-lived duplex session).
package com.example.qwenaudiolive.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.example.qwenaudiolive.support.Diag

class CallAudioFocus(
    context: Context,
    private val trace: String?,
    private val onFocusLost: (String) -> Unit = {},
) {
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var request: AudioFocusRequest? = null
    private var previousMode: Int? = null
    private var previousSpeaker: Boolean? = null

    fun acquire(communicationMode: Boolean = true, speaker: Boolean = true) {
        val manager = am ?: return
        runCatching {
            if (communicationMode) {
                previousMode = manager.mode
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (speaker) {
                    @Suppress("DEPRECATION")
                    if (previousSpeaker == null) previousSpeaker = manager.isSpeakerphoneOn
                    @Suppress("DEPRECATION")
                    manager.isSpeakerphoneOn = true
                }
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { change ->
                    when (change) {
                        AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                            Diag.warn("audio", "audio.focus_lost", "音频焦点被其他应用占用（code=$change），对话可能被系统静音", trace = trace)
                            onFocusLost("音频焦点被其他应用占用")
                        }
                        AudioManager.AUDIOFOCUS_GAIN -> Diag.info("audio", "audio.focus_regained", "已重新获得音频焦点", trace = trace)
                    }
                }
                .build()
            request = req
            manager.requestAudioFocus(req)
        }.onFailure {
            Diag.warn("audio", "audio.focus_failed", "申请音频焦点失败：${it.message}", trace = trace)
        }
    }

    fun release() {
        val manager = am ?: return
        runCatching { request?.let { manager.abandonAudioFocusRequest(it) } }
        request = null
        runCatching {
            // Restore only what this call actually changed (RTC/AOQ never touched mode/speaker).
            previousMode?.let { manager.mode = it }
            previousSpeaker?.let {
                @Suppress("DEPRECATION")
                manager.isSpeakerphoneOn = it
            }
        }
        previousMode = null
        previousSpeaker = null
    }
}
