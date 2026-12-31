// Transport-specific media for WebRTC and AOQ. The control WebSocket always
// carries protocol events; each implementation adds its own audio path and
// forwards media-path server events back into LiveController's dedupe.
package com.example.qwenaudiolive.core.transport

import com.example.qwenaudiolive.core.protocol.AppConfig
import com.example.qwenaudiolive.core.protocol.TransportKind
import com.example.qwenaudiolive.core.session.AudioStats
import com.example.qwenaudiolive.support.JsonValue

interface MediaTransport {
    val kind: TransportKind

    /**
     * Prepare the `session.transport` object for session.update. WebRTC
     * generates an Offer (and must wait for ICE gathering) here.
     */
    suspend fun prepare(config: AppConfig): JsonValue?

    /** Called on the first control-WS session.updated; apply Answer / AOQ credentials. */
    fun onSessionUpdated(session: JsonValue, onReady: () -> Unit, onError: (String) -> Unit)

    /** After the server confirms session.input_audio.muted/unmuted. */
    fun onMuteAck(muted: Boolean)

    /** A server `session.output_audio.interrupted` arrived. */
    fun onInterrupted()

    /** Stop microphone/uplink immediately, before session.close. */
    fun stopUplink()

    /** Full teardown, always off the main thread. */
    fun close()

    fun stats(): AudioStats = AudioStats(note = "媒体已连接")
}
