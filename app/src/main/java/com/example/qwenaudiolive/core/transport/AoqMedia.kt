// AOQ transport for Qwen-Audio-Live: control WebSocket first (session.update
// with transport.aoq), temporary credentials in session.updated, then the AOQ
// Client SDK connects within 5 minutes. Credentials never enter logs; the
// native SDK only ships armeabi-v7a/arm64-v8a, so this path is gated on arm.
package com.example.qwenaudiolive.core.transport

import com.alibaba.aoq.clientsdk.AoqClientEngine
import com.alibaba.aoq.clientsdk.AoqClientListener
import com.example.qwenaudiolive.core.protocol.AppConfig
import com.example.qwenaudiolive.core.protocol.TransportKind
import com.example.qwenaudiolive.core.session.AudioStats
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.JsonValue
import com.example.qwenaudiolive.support.Platform
import com.example.qwenaudiolive.support.Redactor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class AoqMedia(
    private val trace: String,
    private val conn: String,
    private val emitRaw: (JsonValue, String) -> Unit,
    private val onStats: (AudioStats) -> Unit,
    private val onNote: (String) -> Unit,
) : MediaTransport {
    override val kind: TransportKind = TransportKind.AOQ

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val closed = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val readyFired = AtomicBoolean(false)
    private val lastStatsAt = AtomicLong(0)
    private var config: AppConfig? = null
    private var engine: AoqClientEngine? = null
    private var readyCallback: (() -> Unit)? = null
    private var errorCallback: ((String) -> Unit)? = null
    private var timeoutJob: Job? = null
    private var failJob: Job? = null
    private var note = "AOQ 尚未连接"
    private var lastStats = AudioStats(note = note)
    private var everConnected = false

    override suspend fun prepare(config: AppConfig): JsonValue? {
        this.config = config
        return JsonValue.of("type" to "aoq", "aoq" to JsonValue.of("ws_audio" to config.aoqWsAudio))
    }

    override fun onSessionUpdated(session: JsonValue, onReady: () -> Unit, onError: (String) -> Unit) {
        readyCallback = onReady
        errorCallback = onError
        val cfg = config ?: AppConfig()
        val creds = AoqMapping.parse(session)
        if (creds == null) {
            onError("session.updated 未返回完整的 AOQ 临时连接信息（session.transport.aoq：sid / token / Relay 地址）")
            return
        }
        AoqMapping.registerSecrets(creds)
        Diag.info("aoq", "aoq.credentials", "收到 AOQ 临时连接信息（凭证已脱敏）：${creds.relayEndpoints.size} 个 Relay 地址", trace = trace, conn = conn, data = creds.summary().merging(JsonValue.of("codec" to cfg.aoqCodec, "uplink_rate" to cfg.aoqUplinkRate, "downlink_rate" to cfg.aoqDownlinkRate, "ws_audio" to cfg.aoqWsAudio)))
        if (!Platform.hasArmAbi) {
            onError("AOQ SDK 原生库仅支持 armeabi-v7a/arm64-v8a；当前设备 ABI 为 ${Platform.abis.joinToString("/")}，无法使用 AOQ。")
            return
        }
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(30_000)
            if (!connected.get() && !closed.get()) {
                Diag.error("aoq", "aoq.connect_timeout", "AOQ 在 30 秒内未连接成功", trace = trace, conn = conn)
                onError("AOQ 连接超时（30 秒）：请检查网络，或改用 WebSocket / WebRTC。")
            }
        }
        scope.launch(Dispatchers.IO) {
            try {
                startEngine(cfg, creds)
            } catch (t: Throwable) {
                if (!closed.get()) {
                    Diag.error("aoq", "aoq.start_failed", "启动 AOQ 失败：${t.message ?: t.javaClass.simpleName}", trace = trace, conn = conn, err = Diag.throwableError(t))
                    onError("启动 AOQ 失败：${t.message ?: t.javaClass.simpleName}")
                }
            }
        }
    }

    private fun startEngine(cfg: AppConfig, creds: AoqCredentials) {
        val createConfig = AoqClientEngine.AoqCreateConfig().apply {
            workDir = Platform.context.filesDir.absolutePath
        }
        val eng = AoqClientEngine.createEngine(Platform.context, createConfig, listener)
        engine = eng
        if (closed.get()) {
            // close() raced the engine creation; never leave a captured microphone behind.
            runCatching { AoqClientEngine.destroy() }
            return
        }
        val codec = if (cfg.aoqCodec == "pcm") AoqClientEngine.AoqEncoderType.AoqEncoderTypeAudioPCM else AoqClientEngine.AoqEncoderType.AoqEncoderTypeAudioOpus
        val enc = AoqClientEngine.AoqAudioCodecConfig().apply {
            trackType = AoqClientEngine.AoqTrackType.AoqTrackTypeAudio
            codecType = codec
            sampleRate = cfg.aoqUplinkRate
            channel = 1
            bitrate = 32000
        }
        val dec = AoqClientEngine.AoqAudioCodecConfig().apply {
            trackType = AoqClientEngine.AoqTrackType.AoqTrackTypeAudio
            codecType = codec
            sampleRate = cfg.aoqDownlinkRate
            channel = 1
        }
        checkCode("setAudioEncoderConfig", eng.setAudioEncoderConfig(enc))
        checkCode("setAudioDecoderConfig", eng.setAudioDecoderConfig(dec))

        val capture = AoqClientEngine.AoqAudioCaptureConfig().apply { channel = 1; isVoipMode = true }
        checkCode("startAudioCapture", eng.startAudioCapture(capture))
        val playback = AoqClientEngine.AoqAudioPlaybackConfig().apply {
            channel = 1; isVoipMode = true; isDefaultSpeaker = true
        }
        checkCode("startAudioPlayer", eng.startAudioPlayer(playback))
        checkCode("enableSendMediaStream(audio,false)", eng.enableSendMediaStream(AoqClientEngine.AoqTrackType.AoqTrackTypeAudio, false))

        val connectConfig = AoqClientEngine.AoqConnectConfig().apply {
            this.token = creds.token
            this.sid = creds.sid
            certFingerprint = creds.certFingerprint
            this.workspaceIdHash = creds.workspaceIdHash
            relayEndpoints = creds.relayEndpoints.map { e ->
                AoqClientEngine.AoqRelayEndpoint().apply {
                    routeIndex = e.routeIndex
                    endpoint = e.endpoint
                    port = e.port
                    tcpPort = 0
                }
            }
            publishTracks = listOf(track(AoqClientEngine.AoqTrackType.AoqTrackTypeAudio), track(AoqClientEngine.AoqTrackType.AoqTrackTypeData))
            subscribeTracks = listOf(track(AoqClientEngine.AoqTrackType.AoqTrackTypeAudio), track(AoqClientEngine.AoqTrackType.AoqTrackTypeData))
        }
        Diag.info("aoq", "aoq.connect", "开始连接 AOQ Relay（${connectConfig.relayEndpoints.size} 个地址，上行 ${cfg.aoqUplinkRate}Hz / 下行 ${cfg.aoqDownlinkRate}Hz，编码 ${cfg.aoqCodec}）", trace = trace, conn = conn)
        if (closed.get()) return
        checkCode("connect", eng.connect(connectConfig))
    }

    private fun track(type: AoqClientEngine.AoqTrackType): AoqClientEngine.AoqTrackParam =
        AoqClientEngine.AoqTrackParam().apply { trackType = type }

    private fun checkCode(op: String, code: Int) {
        if (code != 0) throw IllegalStateException("$op 返回错误码 $code（${aoqErrorText(code)}）")
    }

    private fun aoqErrorText(code: Int): String = when (code) {
        1 -> "参数无效"
        2 -> "状态无效"
        3 -> "不支持的能力或轨道"
        121 -> "录音权限或音频设备失败"
        125 -> "播放设备被占用"
        128 -> "听筒模式需要 VoIP 模式"
        else -> "未知错误"
    }

    private val listener = object : AoqClientListener() {
        override fun onConnectionStatusChange(status: AoqClientEngine.AoqConnectionStatus) {
            if (closed.get()) return
            Diag.info("aoq", "aoq.connection", "AOQ 连接状态：$status", trace = trace, conn = conn, data = JsonValue.of("status" to status?.name))
            when (status) {
                AoqClientEngine.AoqConnectionStatus.AoqConnectionStatusConnected -> {
                    connected.set(true)
                    everConnected = true
                    timeoutJob?.cancel(); timeoutJob = null
                    failJob?.cancel(); failJob = null
                    val eng = engine
                    val c = runCatching { eng?.enableSendMediaStream(AoqClientEngine.AoqTrackType.AoqTrackTypeAudio, true) }.getOrNull()
                    note = "AOQ 媒体已连接（音频走 AOQ 轨道，字幕/事件走控制 WS 与数据轨）"
                    lastStats = lastStats.copy(note = note)
                    runCatching { onStats(lastStats) }
                    if (readyFired.compareAndSet(false, true)) {
                        Diag.info("aoq", "aoq.ready", "AOQ 已连接并开启上行音频（enableSendMediaStream=$c）", trace = trace, conn = conn)
                        readyCallback?.invoke()
                    }
                }
                AoqClientEngine.AoqConnectionStatus.AoqConnectionStatusFailed -> {
                    Diag.warn("aoq", "aoq.failed_status", "AOQ 状态 Failed（SDK 可能自动迁移，等待恢复）", trace = trace, conn = conn)
                    if (everConnected && failJob == null && !closed.get()) {
                        failJob = scope.launch {
                            delay(8_000)
                            if (!closed.get() && !connected.get()) errorCallback?.invoke("AOQ 连接失败且未自动恢复：请检查网络或切换传输。")
                        }
                    }
                }
                AoqClientEngine.AoqConnectionStatus.AoqConnectionStatusDisconnected -> {
                    if (everConnected && !closed.get() && readyFired.get()) {
                        errorCallback?.invoke("AOQ 连接已断开。")
                    }
                }
                else -> Unit
            }
        }

        override fun onError(code: Int, message: String?) {
            if (closed.get()) return
            val text = "AOQ 错误 $code（${aoqErrorText(code)}）：${message.orEmpty().take(200)}"
            Diag.error("aoq", "aoq.error", text, trace = trace, conn = conn, data = JsonValue.of("code" to code, "aoq_message" to message.orEmpty().take(500)))
            errorCallback?.invoke(text)
        }

        override fun onWarning(code: Int, message: String?) {
            Diag.warn("aoq", "aoq.warning", "AOQ 警告 $code：${message.orEmpty().take(200)}", trace = trace, conn = conn)
        }

        override fun onStats(stats: AoqClientEngine.AoqStats) {
            if (stats == null || closed.get()) return
            val net = stats.networkStats
            val publish = stats.audioPublishStats?.firstOrNull()
            val subscribe = stats.audioSubscribeStats?.firstOrNull()
            val text = if (net != null) "AOQ 网络：↑${net.sendBitrate / 1000} kbps ↓${net.recvBitrate / 1000} kbps，丢包 ${net.loss}%，RTT ${net.rtt} ms" else "AOQ 媒体统计已上报"
            note = text
            lastStats = AudioStats(
                framesSent = lastStats.framesSent,
                bytesSent = net?.sendBytes ?: publish?.bytes ?: lastStats.bytesSent,
                framesPlayed = lastStats.framesPlayed,
                bytesPlayed = net?.recvBytes ?: subscribe?.bytes ?: lastStats.bytesPlayed,
                queueMs = 0,
                level = lastStats.level,
                outputLevel = lastStats.outputLevel,
                note = text,
            )
            val now = System.currentTimeMillis()
            if (now - lastStatsAt.get() >= 400) {
                lastStatsAt.set(now)
                runCatching { onStats(lastStats) }
            }
            if (now % 5000 < 450) Diag.debug("aoq", "aoq.stats", text, trace = trace, conn = conn, data = JsonValue.of("send_bitrate" to (net?.sendBitrate ?: 0), "recv_bitrate" to (net?.recvBitrate ?: 0), "send_bytes" to (net?.sendBytes ?: 0), "recv_bytes" to (net?.recvBytes ?: 0), "loss" to (net?.loss ?: 0), "rtt" to (net?.rtt ?: 0), "publish_bitrate" to (publish?.bitrate ?: 0), "subscribe_bitrate" to (subscribe?.bitrate ?: 0)))
        }

        override fun onAudioDeviceRouteChanged(routeType: Int) {
            Diag.info("aoq", "aoq.route", "AOQ 音频路由变化：$routeType", trace = trace, conn = conn)
        }

        override fun onAudioDeviceInterrupted(interrupt: Boolean) {
            Diag.warn("aoq", "aoq.audio_interrupted", "AOQ 音频设备被系统中断：$interrupt", trace = trace, conn = conn)
            if (interrupt) onNote("AOQ 音频设备被系统中断（来电或其他应用占用）")
        }

        override fun onAudioDeviceFocusChanged(focus: Int) {
            Diag.debug("aoq", "aoq.focus", "AOQ 音频焦点变化：$focus", trace = trace, conn = conn)
        }

        override fun onLocalAudioVolumeIndication(volume: AoqClientEngine.AoqAudioVolume) {
            val v = volume?.volume ?: return
            val level = (v / 100f).coerceIn(0f, 1f)
            lastStats = lastStats.copy(level = level)
            val now = System.currentTimeMillis()
            if (now - lastStatsAt.get() >= 150) {
                lastStatsAt.set(now)
                runCatching { onStats(lastStats) }
            }
        }

        override fun onDataMsg(msg: AoqClientEngine.AoqDataMsg) {
            if (closed.get() || msg?.data == null) return
            val bytes = msg.data.copyOf()
            val text = String(bytes, StandardCharsets.UTF_8).trim()
            if (text.isEmpty()) return
            val whole = runCatching { JsonValue.parse(text) }.getOrNull()
            if (whole != null) {
                emitRaw(whole, "aoq")
                return
            }
            // Some relay batches arrive as newline-delimited JSON.
            for (line in text.lines()) {
                val t = line.trim()
                if (t.isEmpty()) continue
                val json = runCatching { JsonValue.parse(t) }.getOrNull()
                if (json != null) emitRaw(json, "aoq") else Diag.warn("aoq", "aoq.data_bad_json", "AOQ 数据轨收到无法解析的消息（${t.length} 字符）", trace = trace, conn = conn)
            }
        }
    }

    override fun onMuteAck(muted: Boolean) {
        val eng = engine ?: return
        runCatching {
            if (muted) {
                eng.enableSendMediaStream(AoqClientEngine.AoqTrackType.AoqTrackTypeAudio, false)
                eng.muteAudioCapture(true)
            } else {
                eng.muteAudioCapture(false)
                eng.enableSendMediaStream(AoqClientEngine.AoqTrackType.AoqTrackTypeAudio, true)
            }
        }.onFailure { Diag.warn("aoq", "aoq.mute_failed", "AOQ 静音/恢复调用失败：${it.message}", trace = trace, conn = conn) }
        Diag.info("aoq", "aoq.mute_ack", if (muted) "AOQ 已停止上行发送并静音采集" else "AOQ 已恢复采集与上行发送", trace = trace, conn = conn)
    }

    override fun onInterrupted() {
        val r = runCatching { engine?.interruptAudioPlayer(AoqClientEngine.AoqTrackType.AoqTrackTypeAudio, 80) }.getOrNull()
        Diag.info("aoq", "aoq.interrupted", "收到打断通知，调用 interruptAudioPlayer(fadeMs=80)，返回 $r", trace = trace, conn = conn)
    }

    override fun stopUplink() {
        runCatching { engine?.enableSendMediaStream(AoqClientEngine.AoqTrackType.AoqTrackTypeAudio, false) }
        runCatching { engine?.muteAudioCapture(true) }
        Diag.info("aoq", "aoq.uplink_stopped", "停止 AOQ 上行发送", trace = trace, conn = conn)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        timeoutJob?.cancel(); timeoutJob = null
        failJob?.cancel(); failJob = null
        scope.cancel()
        val eng = engine
        engine = null
        Diag.info("aoq", "aoq.close", "释放 AOQ 引擎（后台线程）", trace = trace, conn = conn)
        WebRtcEnv.teardown.execute {
            runCatching { eng?.stopAudioCapture() }
            runCatching { eng?.stopAudioPlayer() }
            runCatching { eng?.disconnect() }
            runCatching { AoqClientEngine.destroy() }
        }
    }

    override fun stats(): AudioStats = lastStats.copy(note = note)
}
