// WebRTC transport for Qwen-Audio-Live: SDP Offer/Answer over the control
// WebSocket, audio over an RTP track, server events over the "oai-events"
// DataChannel (and the control WebSocket; LiveController dedupes by event_id).
// The Offer must carry audio sendrecv + video recvonly + application.
package com.example.qwenaudiolive.core.transport

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaRecorder
import com.example.qwenaudiolive.core.protocol.AppConfig
import com.example.qwenaudiolive.core.protocol.TransportKind
import com.example.qwenaudiolive.core.session.AudioStats
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.JsonValue
import com.example.qwenaudiolive.support.Platform
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object WebRtcEnv {
    val egl: EglBase by lazy { EglBase.create() }

    /** Close/dispose waits on WebRTC threads; never do it on the main thread. */
    val teardown: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "qwen-webrtc-teardown").apply { isDaemon = true } }
    }

    val factory: PeerConnectionFactory by lazy {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(Platform.context).createInitializationOptions()
        )
        val audio = JavaAudioDeviceModule.builder(Platform.context)
            .setUseStereoOutput(false)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .createAudioDeviceModule()
        PeerConnectionFactory.builder()
            .setAudioDeviceModule(audio)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
    }
}

class WebRtcMedia(
    private val trace: String,
    private val conn: String,
    private val emitRaw: (JsonValue, String) -> Unit,
    private val onStats: (AudioStats) -> Unit,
    private val onNote: (String) -> Unit,
) : MediaTransport {
    override val kind: TransportKind = TransportKind.WEBRTC

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val closed = AtomicBoolean(false)
    private val readyFired = AtomicBoolean(false)
    private var pc: PeerConnection? = null
    private var source: AudioSource? = null
    private var localTrack: AudioTrack? = null
    private var remoteTrack: AudioTrack? = null
    private var dataChannel: DataChannel? = null
    private var gatherWaiter: CancellableContinuation<Unit>? = null
    private val gatherLock = Any()
    @Volatile private var gatherDone = false
    private var readyCallback: (() -> Unit)? = null
    private var errorCallback: ((String) -> Unit)? = null
    private var answerApplied = false
    private var connected = false
    private var dataOpen = false
    private val candidateTypes = LinkedHashMap<String, Int>()
    private var mediaTimeout: Job? = null
    private var disconnectTimeout: Job? = null
    private val failureNotified = AtomicBoolean(false)
    private var note = "WebRTC 尚未连接"
    private var lastStats = AudioStats(note = note)

    /** Report a media failure at most once, whether it happens before or after ready. */
    private fun reportFailure(message: String) {
        if (closed.get()) return
        if (!failureNotified.compareAndSet(false, true)) return
        Diag.error("rtc", "rtc.failed", message, trace = trace, conn = conn)
        errorCallback?.invoke(message)
    }

    override suspend fun prepare(config: AppConfig): JsonValue? {
        val servers = config.stunServers.map { it.trim() }.filter { it.isNotEmpty() }.map { url ->
            runCatching { PeerConnection.IceServer.builder(listOf(url)).createIceServer() }.getOrNull()
        }.filterNotNull()
        val rtcConfig = PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            iceTransportsType = PeerConnection.IceTransportsType.ALL
        }
        val peer = try {
            WebRtcEnv.factory.createPeerConnection(rtcConfig, observer)
        } catch (t: Throwable) {
            throw IllegalStateException("无法创建 PeerConnection：${t.message ?: t.javaClass.simpleName}", t)
        }
        if (peer == null) throw IllegalStateException("无法创建 PeerConnection")
        pc = peer
        Diag.info("rtc", "rtc.prepare", "开始生成 WebRTC Offer（含 audio sendrecv + video recvonly + application DataChannel）", trace = trace, conn = conn, data = JsonValue.of("ice_servers" to servers.size))

        val audioSource = WebRtcEnv.factory.createAudioSource(MediaConstraints())
        val track = WebRtcEnv.factory.createAudioTrack("qwen-audio", audioSource)
        track.setEnabled(false)
        source = audioSource
        localTrack = track
        val audioInit = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
        val audioTransceiver = peer.addTransceiver(track, audioInit)
        peer.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
        )
        val dcInit = DataChannel.Init().apply { ordered = true }
        val localDc = peer.createDataChannel("oai-events", dcInit)
        dataChannel = localDc
        bindDataChannel(localDc)

        val offer = createOffer(peer)
        setDescription(peer, offer, remote = false)
        val gathered = withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine<Unit> { cont ->
                synchronized(gatherLock) {
                    if (gatherDone || peer.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) {
                        cont.resume(Unit)
                    } else {
                        gatherWaiter = cont
                    }
                }
            }
        }
        if (gathered == null) {
            Diag.error("rtc", "rtc.ice_timeout", "ICE gathering 15 秒未完成，终止协商", trace = trace, conn = conn, data = JsonValue.of("candidates" to JsonValue.wrap(candidateTypes)))
            throw IllegalStateException("ICE 候选收集超时（15 秒）；请检查网络或配置 STUN 服务器")
        }
        if (closed.get()) throw IllegalStateException("媒体已关闭，取消生成 Offer")
        val sdpRaw = peer.localDescription?.description ?: throw IllegalStateException("PeerConnection 没有本地 Offer SDP")
        val sdp = normalizeSdp(sdpRaw)
        val hasAudio = sdp.contains("m=audio")
        val hasVideo = sdp.contains("m=video")
        val hasApp = sdp.contains("m=application")
        val hasCandidate = Regex("^a=candidate:", RegexOption.MULTILINE).containsMatchIn(sdp)
        Diag.info("rtc", "rtc.offer", "WebRTC Offer 已生成：audio=$hasAudio video=$hasVideo application=$hasApp candidate=$hasCandidate", trace = trace, conn = conn, data = JsonValue.of("sdp" to sdp, "candidate_types" to JsonValue.wrap(candidateTypes)))
        if (!hasAudio || !hasVideo || !hasApp) throw IllegalStateException("Offer 缺少必需媒体段（audio/video/application）；服务端将不返回 Answer")
        if (!hasCandidate) throw IllegalStateException("Offer 缺少 ICE candidate；请检查网络或配置 STUN 服务器")
        return JsonValue.of("type" to "rtc", "sdp" to sdp)
    }

    override fun onSessionUpdated(session: JsonValue, onReady: () -> Unit, onError: (String) -> Unit) {
        readyCallback = onReady
        errorCallback = onError
        val transport = session["transport"]
        val type = transport?.get("type")?.string
        val answer = transport?.get("sdp")?.string
        if (type != null && type != "rtc") {
            onError("session.updated 的 transport.type=$type，不是 rtc")
            return
        }
        if (answer.isNullOrBlank()) {
            onError("session.updated 未返回 WebRTC Answer SDP（session.transport.sdp 为空）")
            return
        }
        val peer = pc ?: run { onError("PeerConnection 尚未创建"); return }
        val normalized = normalizeSdp(answer)
        Diag.info("rtc", "rtc.answer", "收到 WebRTC Answer，开始应用远端描述", trace = trace, conn = conn, data = JsonValue.of("sdp" to normalized))
        mediaTimeout?.cancel()
        mediaTimeout = scope.launch {
            delay(60_000)
            if (!readyFired.get() && !closed.get()) {
                Diag.error("rtc", "rtc.media_timeout", "WebRTC 媒体在 60 秒内未就绪", trace = trace, conn = conn, data = JsonValue.of("connected" to connected, "data_open" to dataOpen))
                reportFailure("WebRTC 媒体连接超时（60 秒）：请检查 NAT/STUN 或网络是否允许 UDP 媒体。")
            }
        }
        scope.launch {
            try {
                setDescription(peer, SessionDescription(SessionDescription.Type.ANSWER, normalized), remote = true)
                answerApplied = true
                Diag.info("rtc", "rtc.answer_applied", "Answer SDP 已应用，等待 PeerConnection 连接与 DataChannel 打开", trace = trace, conn = conn)
                maybeReady()
            } catch (t: Throwable) {
                Diag.error("rtc", "rtc.answer_failed", "应用 WebRTC Answer 失败：${t.message}", trace = trace, conn = conn, err = Diag.throwableError(t))
                onError("应用 WebRTC Answer 失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    override fun onMuteAck(muted: Boolean) {
        localTrack?.setEnabled(!muted)
        Diag.info("rtc", "rtc.mute_ack", if (muted) "RTC 本地音轨已禁用（仍保持连接）" else "RTC 本地音轨已启用", trace = trace, conn = conn)
    }

    override fun onInterrupted() {
        // Incoming RTP audio is played by WebRTC's audio device module; there is no app-side queue to flush.
        Diag.info("rtc", "rtc.interrupted", "收到打断通知；WebRTC 远端音频由媒体栈管理", trace = trace, conn = conn)
    }

    override fun stopUplink() {
        localTrack?.setEnabled(false)
        Diag.info("rtc", "rtc.uplink_stopped", "停止 RTC 本地上行音轨", trace = trace, conn = conn)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        mediaTimeout?.cancel()
        disconnectTimeout?.cancel(); disconnectTimeout = null
        // Wake a suspended prepare() so it cannot keep the controller coroutine alive for 15 s.
        synchronized(gatherLock) {
            gatherDone = true
            gatherWaiter?.let { if (it.isActive) it.resume(Unit) }
            gatherWaiter = null
        }
        scope.cancel()
        val peer = pc
        val track = localTrack
        val src = source
        val dc = dataChannel
        pc = null
        localTrack = null
        source = null
        dataChannel = null
        remoteTrack = null
        Diag.info("rtc", "rtc.close", "关闭 WebRTC 媒体连接（后台线程）", trace = trace, conn = conn)
        WebRtcEnv.teardown.execute {
            runCatching { track?.setEnabled(false) }
            runCatching { dc?.close() }
            runCatching { peer?.close() }
            runCatching { peer?.dispose() }
            runCatching { track?.dispose() }
            runCatching { src?.dispose() }
            runCatching { dataChannel = null }
        }
    }

    override fun stats(): AudioStats = lastStats.copy(note = note)

    // MARK: - Negotiation helpers

    private suspend fun createOffer(peer: PeerConnection): SessionDescription = suspendCancellableCoroutine { cont ->
        peer.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (!cont.isActive) return
                if (sdp != null) cont.resume(sdp) else cont.resumeWithException(IllegalStateException("createOffer 返回空 SDP"))
            }
            override fun onCreateFailure(error: String?) { if (cont.isActive) cont.resumeWithException(IllegalStateException(error ?: "createOffer 失败")) }
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {}
        }, MediaConstraints())
    }

    private suspend fun setDescription(peer: PeerConnection, sdp: SessionDescription, remote: Boolean) = suspendCancellableCoroutine<Unit> { cont ->
        val obs = object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onCreateFailure(p0: String?) {}
            override fun onSetSuccess() { if (cont.isActive) cont.resume(Unit) }
            override fun onSetFailure(error: String?) { if (cont.isActive) cont.resumeWithException(IllegalStateException(error ?: "set description 失败")) }
        }
        if (remote) peer.setRemoteDescription(obs, sdp) else peer.setLocalDescription(obs, sdp)
    }

    private fun normalizeSdp(sdp: String): String {
        val lf = sdp.replace("\r\n", "\n").replace('\r', '\n').trim()
        return lf.replace("\n", "\r\n") + "\r\n"
    }

    private fun bindDataChannel(channel: DataChannel) {
        val label = channel.label()
        Diag.info("rtc", "rtc.dc_bind", "绑定 WebRTC DataChannel：$label", trace = trace, conn = conn)
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                val state = channel.state()
                Diag.info("rtc", "rtc.dc_state", "DataChannel $label 状态：$state", trace = trace, conn = conn)
                if (state == DataChannel.State.OPEN) {
                    dataOpen = true
                    maybeReady()
                } else if (state == DataChannel.State.CLOSED || state == DataChannel.State.CLOSING) {
                    if (channel === dataChannel) dataOpen = false
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null || closed.get()) return
                val data = buffer.data ?: return
                val bytes = ByteArray(data.remaining())
                data.get(bytes)
                val json = runCatching { JsonValue.parse(bytes) }.getOrNull()
                if (json == null) {
                    Diag.warn("rtc", "rtc.dc_bad_message", "DataChannel 收到无法解析的消息（${bytes.size} 字节）", trace = trace, conn = conn)
                    return
                }
                emitRaw(json, "dc")
            }
        })
    }

    private fun maybeReady() {
        if (readyFired.get() || closed.get()) return
        val peer = pc ?: return
        val state = peer.connectionState()
        val open = dataOpen || dataChannel?.state() == DataChannel.State.OPEN
        if (answerApplied && state == PeerConnection.PeerConnectionState.CONNECTED && open) {
            if (readyFired.compareAndSet(false, true)) {
                mediaTimeout?.cancel(); mediaTimeout = null
                localTrack?.setEnabled(true)
                note = "WebRTC 媒体已连接（音频走 RTP，字幕/事件走控制 WS 与 DataChannel）"
                lastStats = AudioStats(note = note)
                runCatching { onStats(lastStats) }
                Diag.info("rtc", "rtc.ready", "WebRTC 媒体已就绪，本地音轨已启用", trace = trace, conn = conn, data = JsonValue.of("connection" to state.name, "data_open" to open, "remote_track" to (remoteTrack != null)))
                readyCallback?.invoke()
            }
        }
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
            Diag.debug("rtc", "rtc.ice_state", "ICE 状态：$newState", trace = trace, conn = conn)
            if (newState == PeerConnection.IceConnectionState.FAILED) reportFailure("ICE 连接失败：请检查网络/NAT，或配置 STUN 服务器后重连。")
        }
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {
            Diag.info("rtc", "rtc.ice_gathering", "ICE 收集状态：$newState（候选类型计数 $candidateTypes）", trace = trace, conn = conn, data = JsonValue.of("state" to newState?.name, "candidate_types" to JsonValue.wrap(candidateTypes)))
            if (newState == PeerConnection.IceGatheringState.COMPLETE) {
                synchronized(gatherLock) {
                    gatherDone = true
                    gatherWaiter?.let { if (it.isActive) it.resume(Unit) }
                    gatherWaiter = null
                }
            }
        }
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(channel: DataChannel) {
            Diag.info("rtc", "rtc.dc_remote", "服务端发起 DataChannel：${channel.label()}", trace = trace, conn = conn)
            bindDataChannel(channel)
        }
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
            (receiver?.track() as? AudioTrack)?.let { remoteTrack = it; Diag.info("rtc", "rtc.remote_track", "收到远端音频轨道，由 WebRTC ADM 自动播放", trace = trace, conn = conn) }
        }
        override fun onTrack(transceiver: RtpTransceiver?) {
            (transceiver?.receiver?.track() as? AudioTrack)?.let { remoteTrack = it; Diag.info("rtc", "rtc.remote_track", "收到远端音频轨道（onTrack），由 WebRTC ADM 自动播放", trace = trace, conn = conn) }
        }
        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
            val state = newState ?: return
            connected = state == PeerConnection.PeerConnectionState.CONNECTED
            Diag.info("rtc", "rtc.connection", "PeerConnection 状态：${state.name}", trace = trace, conn = conn, data = JsonValue.of("answer_applied" to answerApplied, "data_open" to dataOpen))
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> {
                    disconnectTimeout?.cancel(); disconnectTimeout = null
                    maybeReady()
                }
                PeerConnection.PeerConnectionState.DISCONNECTED -> if (readyFired.get() && !closed.get()) {
                    // Give the OS a short window to recover (e.g. Wi-Fi/cellular handover) before failing.
                    runCatching { pc?.restartIce() }
                    if (disconnectTimeout == null) {
                        disconnectTimeout = scope.launch {
                            delay(10_000)
                            if (!closed.get() && pc?.connectionState() != PeerConnection.PeerConnectionState.CONNECTED) {
                                reportFailure("WebRTC 媒体连接中断超过 10 秒，会话已结束。")
                            }
                        }
                    }
                }
                PeerConnection.PeerConnectionState.FAILED ->
                    reportFailure("WebRTC 连接失败（可能是 NAT/防火墙阻止 UDP 媒体；可尝试配置 STUN）")
                PeerConnection.PeerConnectionState.CLOSED ->
                    if (!closed.get()) reportFailure("WebRTC 媒体连接已关闭")
                else -> Unit
            }
        }
        override fun onIceCandidate(candidate: IceCandidate?) {
            val c = candidate ?: return
            val typ = c.sdp.split(" typ ").lastOrNull()?.split(" ")?.firstOrNull() ?: "unknown"
            candidateTypes[typ] = (candidateTypes[typ] ?: 0) + 1
        }
    }
}
