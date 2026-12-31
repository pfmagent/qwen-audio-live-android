// The app-scoped live session controller: transport lifecycle, protocol event
// routing, delegation/tools, audio, usage and diagnostics. Every state change
// happens on the injected main dispatcher; callbacks from sockets/audio/tools
// are posted there.
package com.example.qwenaudiolive.core.session

import android.os.Build
import com.example.qwenaudiolive.core.audio.CallAudioFocus
import com.example.qwenaudiolive.core.audio.WsAudio
import com.example.qwenaudiolive.core.delegation.DemoClientTaskRunner
import com.example.qwenaudiolive.core.protocol.AppConfig
import com.example.qwenaudiolive.core.protocol.DelegationMode
import com.example.qwenaudiolive.core.protocol.Endpoints
import com.example.qwenaudiolive.core.protocol.EventIds
import com.example.qwenaudiolive.core.protocol.Outbound
import com.example.qwenaudiolive.core.protocol.SessionUpdateBuilder
import com.example.qwenaudiolive.core.protocol.TransportKind
import com.example.qwenaudiolive.core.protocol.Voices
import com.example.qwenaudiolive.core.tools.DemoTools
import com.example.qwenaudiolive.core.tools.DeviceInfo
import com.example.qwenaudiolive.core.tools.ToolContext
import com.example.qwenaudiolive.core.transport.AoqMedia
import com.example.qwenaudiolive.core.transport.ControlSocket
import com.example.qwenaudiolive.core.transport.DemoServer
import com.example.qwenaudiolive.core.transport.MediaTransport
import com.example.qwenaudiolive.core.transport.WebRtcMedia
import com.example.qwenaudiolive.data.Pricing
import com.example.qwenaudiolive.data.SettingsStore
import com.example.qwenaudiolive.data.UsageRecord
import com.example.qwenaudiolive.data.UsageRepository
import com.example.qwenaudiolive.support.Diag
import com.example.qwenaudiolive.support.JsonValue
import com.example.qwenaudiolive.support.Platform
import com.example.qwenaudiolive.support.Redactor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.Response
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class LiveController(
    private val settings: SettingsStore,
    private val usageRepo: UsageRepository,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val _state = MutableStateFlow(LiveUiState())
    val state: StateFlow<LiveUiState> = _state

    @Volatile private var config: AppConfig = AppConfig()
    private var apiKey: String = ""
    private var trace: String = ""
    private var conn: String = ""
    @Volatile private var socket: ControlSocket? = null
    @Volatile private var wsAudio: WsAudio? = null
    @Volatile private var media: MediaTransport? = null
    @Volatile private var demo: DemoServer? = null
    private var audioFocus: CallAudioFocus? = null
    private var transcript = TranscriptStore()
    private val usage = UsageAccumulator()
    private var runner: DemoClientTaskRunner? = null
    private var tools: ToolRouter? = null

    private val seenEventIds = object : LinkedHashMap<String, Boolean>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 2048
    }
    private val pendingRequests = LinkedHashMap<String, PendingReq>()
    private val countedToolCalls = HashSet<String>()
    private var configTimeout: Job? = null
    private var closeTimeout: Job? = null
    private var voiceTimeout: Job? = null
    private var proactiveTimeout: Job? = null
    private var closeEventId: String? = null
    private var closeRetried = false
    private var configured = false
    @Volatile private var mediaReady = false
    @Volatile private var finalized = false
    @Volatile private var closing = false
    private var startedAtWall = 0L
    private var startedAtMono = 0L
    private var updatedAtMono = 0L
    @Volatile private var readyAtMono = 0L
    @Volatile private var firstOutputMono: Long? = null
    @Volatile private var firstOutputLatencyMs: Long? = null
    private var lastUsageDraftMono = 0L
    private val protocolSeq = java.util.concurrent.atomic.AtomicLong(0)
    private var audioSeq = 0L
    private var pendingMute: PendingMute? = null
    private var pendingVoice: PendingVoice? = null
    private var proactiveActive = false
    @Volatile private var serverSessionId: String? = null
    private var lastError: LiveError? = null
    private var allowSilence = false
    private var serviceStarted = false
    private var counters = Counters()
    private var lastDraftSave = 0L
    @Volatile private var aoqMirrorNoted = false

    private data class PendingReq(val type: String, val at: Long)
    private data class PendingMute(val eventId: String, val targetMuted: Boolean)
    private data class PendingVoice(val voice: String, val eventId: String)
    private data class Counters(
        var delegations: Int = 0,
        var frontToolCalls: Int = 0,
        var backendToolCalls: Int = 0,
        var errors: Int = 0,
    )

    private fun mono(): Long = System.nanoTime() / 1_000_000L

    private fun post(block: () -> Unit) {
        scope.launch { block() }
    }

    // MARK: - Public actions

    fun connect(micGranted: Boolean) {
        if (_state.value.active) {
            Diag.warn("session", "connect.busy", "已有会话进行中，忽略重复连接")
            return
        }
        val cfg = settings.config.value
        val key = settings.apiKey.value.trim()
        val endpointError = Endpoints.validateOverride(cfg.endpointOverride)
        val validation = SessionUpdateBuilder.validate(
            cfg, key.isNotBlank(), Platform.hasArmAbi, endpointError == null, Platform.abis.joinToString("/"),
        )
        if (cfg.transport == TransportKind.WEBSOCKET) {
            // WebSocket can fall back to synthetic silence when no microphone is available.
        } else if (cfg.transport != TransportKind.DEMO && !micGranted) {
            showPreflightError("需要麦克风权限", "${cfg.transport.label} 传输需要麦克风音频；请在系统设置中允许录音权限，或改用 WebSocket 的仅文字模式。", "mic_permission")
            return
        }
        if (!validation.ok) {
            showPreflightError("连接前检查未通过", validation.errors.joinToString("\n"), "config_invalid")
            return
        }
        if (validation.warnings.isNotEmpty()) Diag.warn("config", "config.warnings", "配置提醒：${validation.warnings.joinToString("；")}")
        startSession(cfg, key, micGranted)
    }

    private fun showPreflightError(title: String, message: String, code: String) {
        Diag.error("session", "connect.preflight_failed", "$title：$message", err = JsonValue.of("code" to code))
        _state.update { it.copy(error = LiveError(title, message, code = code, trace = it.trace, recoverable = true), statusMessage = title) }
    }

    private fun startSession(cfg: AppConfig, key: String, micGranted: Boolean) {
        config = cfg
        apiKey = key
        trace = Diag.newTrace()
        conn = Diag.newConn()
        allowSilence = cfg.transport == TransportKind.WEBSOCKET && !micGranted
        resetForConnection()
        startedAtWall = System.currentTimeMillis()
        startedAtMono = mono()
        _state.value = LiveUiState(
            phase = LivePhase.CONNECTING,
            phaseDetail = if (cfg.transport == TransportKind.DEMO) "准备离线演示" else "正在建立连接",
            trace = trace, connId = conn, region = cfg.region, transport = cfg.transport,
            modelVariant = cfg.modelVariant, voice = cfg.voice, delegation = cfg.delegation,
            isDemo = cfg.transport == TransportKind.DEMO, historyContext = cfg.history,
            micState = if (cfg.transport == TransportKind.DEMO) MicState.TEXT_ONLY else if (allowSilence) MicState.TEXT_ONLY else MicState.IDLE,
            statusMessage = "正在连接…",
        )
        Diag.info("session", "connect.start", "开始连接 · ${cfg.transport.label} · ${cfg.region.label} · ${cfg.delegation.label}", trace = trace, conn = conn, data = SessionUpdateBuilder.summary(cfg).merging(JsonValue.of("allow_silence" to allowSilence, "mic_granted" to micGranted)))
        transcript = TranscriptStore()
        usage.reset()
        counters = Counters()
        if (cfg.delegation == DelegationMode.CLIENT) {
            runner = DemoClientTaskRunner(
                parentScope = scope,
                send = { ev -> sendEventOnMain(ev) },
                onState = { list -> _state.update { it.copy(delegations = list.takeLast(50)) } },
                trace = trace,
            )
        }
        tools = ToolRouter(
            parentScope = scope,
            send = { ev -> post { sendEventOnMain(ev) } },
            onCall = { view -> post { onToolCall(view) } },
            toolContext = { toolContext() },
            trace = trace,
            allowedBackendTools = { config.backendTools },
        )
        when (cfg.transport) {
            TransportKind.DEMO -> startDemo()
            else -> startSocket(cfg)
        }
    }

    private fun resetForConnection() {
        configured = false
        mediaReady = false
        finalized = false
        closing = false
        closeEventId = null
        closeRetried = false
        updatedAtMono = 0
        readyAtMono = 0
        firstOutputMono = null
        firstOutputLatencyMs = null
        pendingMute = null
        pendingVoice = null
        proactiveActive = false
        serverSessionId = null
        lastError = null
        proactiveTimeout?.cancel(); proactiveTimeout = null
        configTimeout?.cancel(); configTimeout = null
        closeTimeout?.cancel(); closeTimeout = null
        voiceTimeout?.cancel(); voiceTimeout = null
        seenEventIds.clear()
        pendingRequests.clear()
        countedToolCalls.clear()
        audioSeq = 0
        lastUsageDraftMono = 0
        lastError = null
        aoqMirrorNoted = false
    }

    private fun toolContext(): ToolContext {
        val abi = runCatching { Build.SUPPORTED_ABIS.joinToString("/") }.getOrDefault("unknown")
        return ToolContext(
            device = DeviceInfo(
                manufacturer = runCatching { Build.MANUFACTURER }.getOrDefault("Android"),
                model = runCatching { Build.MODEL }.getOrDefault("Android"),
                release = runCatching { Build.VERSION.RELEASE }.getOrDefault("?"),
                sdk = runCatching { Build.VERSION.SDK_INT }.getOrDefault(0),
                abi = abi,
            ),
        )
    }

    private fun startSocket(cfg: AppConfig) {
        val url = runCatching { Endpoints.liveWsUrl(cfg) }.getOrElse {
            failPreflight("服务地址无效", it.message ?: "无法生成 WebSocket 地址", "endpoint")
            return
        }
        val socket = ControlSocket(
            url = url, apiKey = apiKey, trace = trace, conn = conn,
            onOpen = { post { onSocketOpen() } },
            onMessage = { json -> onSocketMessage(json) },
            onClosed = { code, reason -> post { onSocketClosed(code, reason) } },
            onFailure = { t, response -> post { onSocketFailure(t, response) } },
        )
        this.socket = socket
        socket.connect()
    }

    private fun failPreflight(title: String, message: String, code: String) {
        stopAllMedia()
        Diag.error("session", "connect.failed_preflight", "$title：$message", trace = trace, conn = conn, err = JsonValue.of("code" to code))
        _state.update { it.copy(phase = LivePhase.ERROR, error = LiveError(title, message, code = code, trace = trace, recoverable = true), statusMessage = message) }
    }

    private fun onSocketOpen() {
        if (closing || finalized) return
        if (configured) return
        // WebRTC generates its Offer before session.update; AOQ just adds its flag.
        val cfg = config
        scope.launch {
            try {
                val extra: JsonValue? = when (cfg.transport) {
                    TransportKind.WEBSOCKET -> null
                    TransportKind.WEBRTC -> {
                        val m = WebRtcMedia(
                            trace = trace, conn = conn,
                            emitRaw = { ev, src -> onExternalEvent(ev, src) },
                            onStats = { st -> _state.update { it.copy(audioStats = st, outputLevel = st.outputLevel) } },
                            onNote = { text -> onMediaNote(text) },
                        )
                        media = m
                        m.prepare(cfg)
                    }
                    TransportKind.AOQ -> {
                        val m = AoqMedia(
                            trace = trace, conn = conn,
                            emitRaw = { ev, src -> onExternalEvent(ev, src) },
                            onStats = { st -> _state.update { it.copy(audioStats = st, outputLevel = st.outputLevel) } },
                            onNote = { text -> onMediaNote(text) },
                        )
                        media = m
                        m.prepare(cfg)
                    }
                    TransportKind.DEMO -> null
                }
                if (closing || finalized) return@launch
                _state.update { it.copy(phase = LivePhase.CONFIGURING, phaseDetail = "正在发送会话配置", statusMessage = "正在配置会话…") }
                val event = Outbound.sessionUpdate(cfg, extra)
                pendingRequests[event["event_id"]?.string.orEmpty()] = PendingReq("session.update", mono())
                if (!sendEventOnMain(event)) {
                    failSession("无法发送会话配置", "WebSocket 未就绪，session.update 发送失败。", "send_failed")
                    return@launch
                }
                configTimeout = scope.launch {
                    delay(20_000)
                    if (!configured && !closing && !finalized) {
                        Diag.error("session", "session.updated.timeout", "等待 session.updated 超时（20 秒）", trace = trace, conn = conn)
                        failSession("配置超时", "20 秒内未收到 session.updated。请检查网络、API Key、地域与 model 配置。", "session_updated_timeout")
                    }
                }
            } catch (t: Throwable) {
                if (!finalized && !closing) {
                    Diag.error("session", "connect.prepare_failed", "准备传输/媒体失败：${t.message ?: t.javaClass.simpleName}", trace = trace, conn = conn, err = Diag.throwableError(t))
                    failSession("初始化失败", t.message ?: t.javaClass.simpleName, "prepare_failed")
                }
            }
        }
    }

    private fun onSocketMessage(json: JsonValue) {
        // Audio deltas are handled immediately to keep playback latency low.
        if (json["type"]?.string == "session.output_audio.delta") {
            handleAudioDelta(json, "ws")
            return
        }
        if (json["type"]?.string == "session.output_audio.interrupted") {
            handleInterrupted(json, "ws")
            return
        }
        post { receiveOnMain(json, "ws") }
    }

    private fun onExternalEvent(json: JsonValue, source: String) {
        if (json["type"]?.string == "session.output_audio.delta") {
            handleAudioDelta(json, source)
            return
        }
        if (json["type"]?.string == "session.output_audio.interrupted") {
            handleInterrupted(json, source)
            return
        }
        post { receiveOnMain(json, source) }
    }

    private fun handleAudioDelta(json: JsonValue, source: String) {
        if (finalized) return
        val type = json["type"]?.string
        if (type != "session.output_audio.delta") return
        if (source == "ws" && config.transport == TransportKind.WEBSOCKET) {
            val delta = json["delta"]?.string ?: return
            val audible = wsAudio?.enqueueBase64(delta) == true
            if (audible && firstOutputMono == null) {
                firstOutputMono = mono()
                firstOutputLatencyMs = (firstOutputMono!! - readyAtMono).coerceAtLeast(0)
                val lat = firstOutputLatencyMs ?: 0
                _state.update { it.copy(firstOutputLatencyMs = lat) }
                Diag.info("session", "first_output", "收到首段可听回复音频（延迟 ${lat}ms）", trace = trace, conn = conn, durMs = lat, data = JsonValue.of("source" to "audio"))
            }
        } else if (config.transport == TransportKind.AOQ) {
            // ws_audio=true mirror: counted for diagnostics only; AOQ SDK plays the media track.
            if (!aoqMirrorNoted) {
                aoqMirrorNoted = true
                _state.update { st -> st.copy(audioStats = st.audioStats.copy(note = "收到 WebSocket 下行音频副本（未重复播放）")) }
            }
        }
    }

    private fun handleInterrupted(json: JsonValue, source: String) {
        if (finalized) return
        val eventId = json["event_id"]?.string
        if (eventId != null && !acceptEventId(eventId)) return
        Diag.protocolIn(json, trace, conn, serverSessionId)
        addProtocol("RX", json, source)
        Diag.info("session", "session.audio.interrupted", "服务端通知回复被打断，已清空本地播放缓冲", trace = trace, conn = conn, sid = serverSessionId)
        when (config.transport) {
            TransportKind.WEBSOCKET -> wsAudio?.interrupt()
            TransportKind.DEMO -> _state.update { it.copy(playing = false) }
            else -> media?.onInterrupted()
        }
        _state.update { it.copy(playing = false, outputLevel = 0f) }
        addMark("回复被打断，已清空本地缓冲", "interrupt")
    }

    private fun onSocketClosed(code: Int, reason: String) {
        if (finalized) return
        Diag.warn("ws", "ws.closed_unexpected", "控制连接关闭：$code ${reason.take(80)}", trace = trace, conn = conn)
        if (closing) {
            // We already asked to close; without session.closed the final usage is unconfirmed.
            if (!usage.isClosed) finalizeSession(confirmed = false, reason = "connection_lost")
            return
        }
        if (usage.isClosed) return
        val msg = "与控制服务的连接已断开（code=$code）。最终用量可能未收到，已用最后一次快照估算。"
        lastError = LiveError("连接中断", msg, code = "connection_lost", trace = trace, recoverable = false)
        _state.update { it.copy(phase = LivePhase.CLOSED, error = lastError, statusMessage = "连接中断") }
        finalizeSession(confirmed = false, reason = "connection_lost")
    }

    private fun onSocketFailure(t: Throwable, response: Response?) {
        if (finalized) return
        if (closing) {
            if (!usage.isClosed) finalizeSession(confirmed = false, reason = "connection_lost")
            return
        }
        val code = response?.code
        val err = if (code != null) ErrorMapper.fromHttpHandshake(code, response.message, trace) else ErrorMapper.fromException(t, trace)
        lastError = err
        Diag.error("session", "connect.failed", "${err.title}：${err.message}", trace = trace, conn = conn, err = JsonValue.of("code" to err.code, "http" to (code ?: 0), "throwable" to Diag.throwableError(t)))
        counters.errors++
        stopAllMedia()
        _state.update { it.copy(phase = LivePhase.ERROR, error = err, statusMessage = err.title, micState = MicState.IDLE) }
        finalizeSession(confirmed = false, reason = "connection_failed", error = err)
    }

    // MARK: - Demo

    private fun startDemo() {
        val server = DemoServer(
            scope = scope,
            config = config,
            trace = trace, conn = conn,
            emit = { ev -> post { receiveOnMain(ev, "demo") } },
            onStats = { st -> _state.update { it.copy(audioStats = st, micLevel = st.level, outputLevel = st.outputLevel) } },
            onPlaying = { p -> _state.update { it.copy(playing = p) } },
            onNote = { text -> onMediaNote(text) },
        )
        demo = server
        pendingRequests["session.update"] = PendingReq("session.update", mono())
        val event = Outbound.sessionUpdate(config, null)
        if (!sendEventOnMain(event)) {
            failSession("演示启动失败", "无法启动离线演示。", "demo_failed")
            return
        }
        configTimeout = scope.launch {
            delay(20_000)
            if (!configured && !closing && !finalized) failSession("演示超时", "离线演示未在 20 秒内就绪。", "demo_timeout")
        }
    }

    // MARK: - Outbound

    private fun sendEventOnMain(event: JsonValue): Boolean {
        val type = event["type"]?.string ?: return false
        if (finalized) return false
        if (closing && type != "session.close" && type != "session.input_audio.mute" && type != "session.input_audio.unmute") {
            Diag.debug("session", "send.blocked_closing", "关闭流程中阻止发送 $type", trace = trace, conn = conn)
            return false
        }
        val id = event["event_id"]?.string
        Diag.protocolOut(event, trace, conn, serverSessionId)
        addProtocol("TX", event, "local")
        if (demo != null) {
            if (id != null) pendingRequests[id] = PendingReq(type, mono())
            demo?.onClientEvent(event)
            return true
        }
        val s = socket ?: run {
            Diag.warn("session", "send.no_socket", "连接尚未建立，无法发送 $type", trace = trace, conn = conn)
            return false
        }
        if (id != null) pendingRequests[id] = PendingReq(type, mono())
        return s.send(event)
    }

    private fun sendFromAnyThread(event: JsonValue) {
        post { sendEventOnMain(event) }
    }

    private fun sendAudioFrame(base64: String): Boolean {
        if (config.transport != TransportKind.WEBSOCKET) return false
        val s = socket ?: return false
        val event = Outbound.inputAudioAppend(base64, EventIds.audio(conn, ++audioSeq))
        return s.send(event)
    }

    fun sendText(text: String) {
        val t = text.trim()
        if (t.isEmpty() || !_state.value.canText) return
        transcript.addLocalText(Speaker.USER, t)
        _state.update { it.copy(segments = transcript.segments()) }
        addMark("已发送文字消息", "info")
        if (_state.value.standby) addMark("待机中已发送文字，唤醒后由服务端处理", "standby")
        val ok = sendEventOnMain(Outbound.itemCreateText(t))
        if (!ok) addMark("文字消息发送失败", "error")
        Diag.info("session", "text.sent", "已发送用户文字消息（${t.length} 字，无单独回执）", trace = trace, conn = conn, sid = serverSessionId)
    }

    fun sendCommentaryText(text: String) {
        val t = text.trim()
        if (t.isEmpty() || !_state.value.canText) return
        transcript.addLocalText(Speaker.USER, t)
        _state.update { it.copy(segments = transcript.segments()) }
        val event = Outbound.commentaryAppend(null, t)
        if (sendEventOnMain(event)) {
            addMark("已通过 commentary.append 发送用户文本", "info")
            Diag.info("session", "text.commentary_sent", "已通过 session.commentary.append 发送用户文本", trace = trace, conn = conn, sid = serverSessionId)
        }
    }

    fun toggleMute() {
        val st = _state.value
        if (!st.canMute || pendingMute != null) return
        val target = !st.muted
        val event = if (target) Outbound.inputMute() else Outbound.inputUnmute()
        val id = event["event_id"]?.string.orEmpty()
        pendingMute = PendingMute(id, target)
        _state.update { it.copy(mutePending = true, mutePendingLabel = if (target) "静音中…" else "恢复中…", micState = if (target) MicState.MUTING else MicState.UNMUTING) }
        Diag.info("session", "audio.mute_request", if (target) "请求静音，等待服务端确认" else "请求恢复麦克风，等待服务端确认", trace = trace, conn = conn, ids = mapOf("event_id" to id))
        if (!sendEventOnMain(event)) {
            pendingMute = null
            _state.update { it.copy(mutePending = false, micState = if (target) MicState.ACTIVE else MicState.MUTED) }
            addMark("静音请求发送失败", "error")
        }
    }

    fun switchVoice(voiceId: String) {
        val v = voiceId.trim()
        if (v.isEmpty()) return
        if (!_state.value.active || _state.value.phase == LivePhase.CLOSING) {
            settings.update { it.copy(voice = v) }
            _state.update { it.copy(voice = v) }
            return
        }
        if (pendingVoice != null) return
        val event = Outbound.voiceUpdate(v)
        val id = event["event_id"]?.string.orEmpty()
        pendingVoice = PendingVoice(v, id)
        _state.update { it.copy(pendingVoice = v, statusMessage = "正在切换音色到 ${Voices.display(v)}…") }
        addMark("正在切换音色到 ${Voices.display(v)}，等待 session.updated 确认", "info")
        Diag.info("session", "voice.switch_request", "请求切换音色：$v（仅发送 session.voice）", trace = trace, conn = conn, ids = mapOf("event_id" to id))
        if (!sendEventOnMain(event)) {
            pendingVoice = null
            _state.update { it.copy(pendingVoice = null, statusMessage = "音色切换发送失败") }
            addMark("音色切换发送失败", "error")
            return
        }
        voiceTimeout?.cancel()
        voiceTimeout = scope.launch {
            delay(10_000)
            if (pendingVoice?.eventId == id && !finalized) {
                pendingVoice = null
                _state.update { it.copy(pendingVoice = null, statusMessage = "音色切换超时", error = LiveError("音色切换超时", "10 秒内未收到 session.updated 确认；当前音色保持为 ${it.voice}。", code = "voice_timeout", trace = trace, recoverable = true)) }
                addMark("音色切换超时，保持原音色", "error")
                Diag.warn("session", "voice.switch_timeout", "等待音色切换确认超时", trace = trace, conn = conn, ids = mapOf("event_id" to id))
            }
        }
    }

    fun startBackendTask(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        if (!_state.value.canText) return
        if (config.delegation != DelegationMode.RESPONSES) {
            addMark("独立后台任务需要 Responses 模式；当前为 ${config.delegation.label}", "error")
            return
        }
        val item = Outbound.responseItemCreateText(t)
        val create = Outbound.responseCreate()
        if (!sendEventOnMain(item)) {
            addMark("后台任务输入发送失败", "error")
            return
        }
        proactiveActive = true
        addMark("已启动独立后台任务，等待 response.event", "info")
        Diag.info("session", "backend.proactive_start", "已发送 response.item.create + response.create 启动独立后台任务", trace = trace, conn = conn, sid = serverSessionId, data = JsonValue.of("chars" to t.length))
        if (!sendEventOnMain(create)) {
            proactiveActive = false
            addMark("后台任务 response.create 发送失败", "error")
        }
        proactiveTimeout?.cancel()
        proactiveTimeout = scope.launch {
            delay(90_000)
            if (proactiveActive && !finalized) {
                proactiveActive = false
                Diag.warn("session", "backend.proactive_timeout", "独立后台任务 90 秒未完成，停止主动任务关联", trace = trace, conn = conn)
            }
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    fun clearProtocolLog() = _state.update { it.copy(protocolLog = emptyList()) }

    /**
     * Return the UI to a clean landing state after a closed session (used by
     * tests and the "new session" path). Never touches an active connection.
     */
    fun resetToIdle() {
        if (_state.value.active) return
        val cfg = settings.config.value
        config = cfg
        resetForConnection()
        finalized = false
        closing = false
        transcript = TranscriptStore()
        usage.reset()
        counters = Counters()
        stopAllMedia()
        val s = socket
        socket = null
        runCatching { s?.cancel() }
        _state.value = LiveUiState(
            phase = LivePhase.IDLE,
            region = cfg.region, transport = cfg.transport, modelVariant = cfg.modelVariant,
            voice = cfg.voice, delegation = cfg.delegation, isDemo = cfg.transport == TransportKind.DEMO,
            historyContext = cfg.history, micState = if (cfg.transport == TransportKind.DEMO) MicState.TEXT_ONLY else MicState.IDLE,
        )
    }

    // MARK: - Disconnect / close

    fun disconnect() {
        if (finalized) return
        val st = _state.value
        if (!st.active) return
        if (closing) return
        closing = true
        Diag.info("session", "close.start", "开始关闭会话（${st.phase.label}）", trace = trace, conn = conn, sid = serverSessionId)
        _state.update { it.copy(phase = LivePhase.CLOSING, phaseDetail = "正在结束会话并等待最终用量", statusMessage = "正在结束会话…", mutePending = false) }
        pendingMute = null
        stopUplinkOnly()
        if (st.phase == LivePhase.CONNECTING || st.phase == LivePhase.CONFIGURING || st.phase == LivePhase.NEGOTIATING) {
            // Not configured yet: no reliable close receipt, just tear down.
            forceClose("local_force")
            return
        }
        val event = Outbound.sessionClose()
        closeEventId = event["event_id"]?.string
        if (!sendEventOnMain(event)) {
            forceClose("local_force")
            return
        }
        closeTimeout?.cancel()
        closeTimeout = scope.launch {
            delay(8_000)
            if (!finalized) {
                Diag.warn("session", "close.timeout", "8 秒内未收到 session.closed，使用最后用量快照落账（未确认）", trace = trace, conn = conn, sid = serverSessionId)
                addMark("未收到 session.closed，最终用量按最后快照估算", "error")
                finalizeSession(confirmed = false, reason = "close_timeout")
            }
        }
    }

    private fun stopUplinkOnly() {
        when (config.transport) {
            TransportKind.WEBSOCKET -> wsAudio?.stopUplink()
            TransportKind.DEMO -> demo?.stopAudio()
            else -> media?.stopUplink()
        }
        _state.update { it.copy(micState = MicState.IDLE, micLevel = 0f) }
    }

    private fun forceClose(reason: String) {
        Diag.info("session", "close.force", "执行本地强制关闭（reason=$reason）", trace = trace, conn = conn)
        finalizeSession(confirmed = false, reason = reason)
    }

    private fun failSession(title: String, message: String, code: String) {
        if (finalized) return
        val err = LiveError(title, message, code = code, trace = trace, recoverable = false)
        lastError = err
        counters.errors++
        Diag.error("session", "session.failed", "$title：$message", trace = trace, conn = conn, sid = serverSessionId, err = JsonValue.of("code" to code))
        _state.update { it.copy(phase = LivePhase.ERROR, error = err, statusMessage = title) }
        closing = true
        stopUplinkOnly()
        socket?.close()
        finalizeSession(confirmed = false, reason = code)
    }

    // MARK: - Inbound routing

    @Synchronized
    private fun acceptEventId(eventId: String): Boolean {
        if (eventId.isEmpty()) return true
        if (seenEventIds.containsKey(eventId)) {
            Diag.debug("proto", "proto.duplicate", "忽略重复的服务端事件 event_id=$eventId", trace = trace, conn = conn, ids = mapOf("event_id" to eventId))
            return false
        }
        seenEventIds[eventId] = true
        return true
    }

    private fun receiveOnMain(event: JsonValue, source: String) {
        if (finalized && event["type"]?.string != "session.closed") return
        val type = event["type"]?.string ?: return
        if (type == "session.closed" && config.transport != TransportKind.DEMO && source != "ws") {
            Diag.debug("session", "close.ignored_media_path", "忽略媒体通道上的 session.closed（只信控制 WebSocket）", trace = trace, conn = conn)
            return
        }
        val eventId = event["event_id"]?.string
        val duplicate = eventId != null && !acceptEventId(eventId)
        if (duplicate) return
        Diag.protocolIn(event, trace, conn, serverSessionId)
        addProtocol("RX", event, source, duplicate = false)
        try {
            handleEvent(event, source)
        } catch (t: Throwable) {
            counters.errors++
            Diag.error("session", "event.handle_failed", "处理服务端事件 $type 时发生异常：${t.message}", trace = trace, conn = conn, err = Diag.throwableError(t), data = JsonValue.of("event_type" to type))
            addMark("处理 $type 时发生内部错误，详见诊断日志", "error")
            _state.update { it.copy(error = LiveError("内部处理错误", "处理服务端事件 $type 时出错，已记录诊断日志（诊断编号 ${trace}）。", code = "handle_exception", trace = trace, recoverable = true)) }
        }
    }

    private fun handleEvent(event: JsonValue, source: String) {
        when (event["type"]?.string) {
            "session.created" -> onSessionCreated(event)
            "session.updated" -> onSessionUpdated(event, source)
            "session.paused" -> onPaused(event)
            "session.resumed" -> onResumed(event)
            "session.input_audio.muted" -> onMuteAck(event, true)
            "session.input_audio.unmuted" -> onMuteAck(event, false)
            "session.input_transcript.delta" -> onTranscript(event, Speaker.USER)
            "session.output_transcript.delta" -> onTranscript(event, Speaker.ASSISTANT)
            "session.usage.updated" -> onUsageUpdated(event)
            "session.closed" -> onClosed(event)
            "error" -> onServerError(event)
            "session.delegation.created", "session.delegation.update", "session.delegation.get", "session.delegation.cancel" -> onDelegation(event)
            "session.thinking.appended", "session.instructions.appended", "session.commentary.appended" -> onAppendReceipt(event)
            "session.event" -> onSessionEvent(event)
            "response.event" -> onResponseEvent(event)
            else -> {
                Diag.warn("proto", "proto.unknown", "收到未处理的服务端事件：${event["type"]?.string}", trace = trace, conn = conn)
            }
        }
    }

    private fun onSessionCreated(event: JsonValue) {
        val s = event["session"]
        s?.get("id")?.string?.takeIf { it.isNotBlank() }?.let { serverSessionId = it; usage.onSessionCreated(event); _state.update { st -> st.copy(sessionId = it) } }
        Diag.info("session", "session.created", "服务端已创建会话${serverSessionId?.let { "：$it" }.orEmpty()}", trace = trace, conn = conn, sid = serverSessionId, data = JsonValue.of("model" to s?.get("model")?.string, "voice" to s?.get("voice")?.string))
    }

    private fun onSessionUpdated(event: JsonValue, source: String) {
        val s = event["session"] ?: return
        s["id"]?.string?.takeIf { it.isNotBlank() }?.let { serverSessionId = it; _state.update { st -> st.copy(sessionId = it) } }
        usage.onUpdated(event)
        val returnedVoice = s["voice"]?.string
        val pendingV = pendingVoice
        if (!configured) {
            configured = true
            configTimeout?.cancel(); configTimeout = null
            updatedAtMono = mono()
            val cfgLatency = (updatedAtMono - startedAtMono).coerceAtLeast(0)
            val idle = s["idle_timeout_s"]?.int
            val wake = s["wake_policy"]
            val standbyEnabled = idle != null && wake != null
            val auto = standbyEnabled && !config.standbyEnabled
            val actual = ActualStandby(idleTimeoutS = idle, vadThreshold = wake?.get("vad_threshold")?.double, enabled = standbyEnabled, autoEnabled = auto)
            val voice = returnedVoice ?: config.voice
            val agentSession = s
            _state.update {
                it.copy(
                    sessionId = serverSessionId ?: it.sessionId, voice = voice,
                    standbyActual = actual, configLatencyMs = cfgLatency,
                    appliedSession = agentSession,
                    statusMessage = if (config.transport == TransportKind.WEBSOCKET || config.transport == TransportKind.DEMO) "会话已配置，正在启动音频…" else "会话已配置，正在建立媒体连接…",
                )
            }
            if (config.standbyEnabled && !standbyEnabled) {
                addMark("已请求待机，但服务端未启用", "error")
                Diag.warn("session", "standby.not_enabled", "请求了待机但 session.updated 未同时返回 idle_timeout_s 与 wake_policy", trace = trace, conn = conn)
            } else if (standbyEnabled) {
                addMark("待机已启用：空闲 ${idle} 秒，阈值 ${wake?.get("vad_threshold")?.double ?: 0.5}${if (auto) "（服务端自动补齐）" else ""}", "standby")
            }
            Diag.info("session", "session.updated", "会话配置已生效：voice=$voice，待机=${if (standbyEnabled) "${idle}s${if (auto) "（服务端自动）" else ""}" else "关闭"}", trace = trace, conn = conn, sid = serverSessionId, durMs = cfgLatency, data = JsonValue.of("delegation" to s["delegation"]?.get("type")?.string, "model" to s["model"]?.string, "transport" to s["transport"]?.get("type")?.string, "idle_timeout_s" to idle, "wake_enabled" to (wake != null), "source" to source))
            if (config.transport == TransportKind.WEBSOCKET || config.transport == TransportKind.DEMO) {
                markReady()
            } else {
                _state.update { it.copy(phase = LivePhase.NEGOTIATING, phaseDetail = if (config.transport == TransportKind.WEBRTC) "正在建立 WebRTC 媒体连接" else "正在建立 AOQ 媒体连接", statusMessage = "正在协商媒体连接…") }
                val m = media
                if (m == null) {
                    failSession("媒体未初始化", "缺少媒体实现，无法继续。", "media_missing")
                    return
                }
                m.onSessionUpdated(s, onReady = { post { markReady() } }, onError = { msg -> post { failSession("媒体连接失败", msg, "media_failed") } })
            }
        } else {
            // Later updates: voice-only switch (or partial RTC/AOQ updates).
            if (pendingV != null) {
                if (returnedVoice == pendingV.voice) {
                    pendingVoice = null
                    voiceTimeout?.cancel(); voiceTimeout = null
                    settings.update { it.copy(voice = pendingV.voice) }
                    _state.update { it.copy(voice = pendingV.voice, pendingVoice = null, statusMessage = "音色已切换为 ${Voices.display(pendingV.voice)}") }
                    addMark("音色已切换为 ${Voices.display(pendingV.voice)}", "success")
                    Diag.info("session", "voice.switch_ok", "音色切换已确认：${pendingV.voice}", trace = trace, conn = conn, sid = serverSessionId, ids = mapOf("event_id" to pendingV.eventId))
                } else if (returnedVoice != null) {
                    pendingVoice = null
                    voiceTimeout?.cancel(); voiceTimeout = null
                    _state.update { it.copy(voice = returnedVoice, pendingVoice = null, statusMessage = "音色切换未生效，服务端保持 ${Voices.display(returnedVoice)}") }
                    addMark("服务端保持音色 ${Voices.display(returnedVoice)}，切换未生效", "error")
                    Diag.warn("session", "voice.switch_mismatch", "音色切换请求 ${pendingV.voice}，服务端返回 ${returnedVoice}", trace = trace, conn = conn)
                } else {
                    _state.update { it.copy(statusMessage = "正在等待音色确认…") }
                }
            } else if (returnedVoice != null && returnedVoice != _state.value.voice) {
                _state.update { it.copy(voice = returnedVoice) }
            }
            if (s["wake_policy"] != null || s["idle_timeout_s"] != null) {
                val idle = s["idle_timeout_s"]?.int
                val wake = s["wake_policy"]
                if (idle != null && wake != null) _state.update { it.copy(standbyActual = ActualStandby(idle, wake["vad_threshold"]?.double, true, false)) }
            }
            Diag.info("session", "session.updated.partial", "收到后续 session.updated（音色/部分配置）", trace = trace, conn = conn, sid = serverSessionId, data = JsonValue.of("voice" to returnedVoice, "pending_voice" to pendingV?.voice))
        }
    }

    private fun markReady() {
        if (finalized || closing) return
        if (mediaReady) return
        mediaReady = true
        readyAtMono = mono()
        val cfg = config
        audioFocus = CallAudioFocus(Platform.context, trace) { text -> post { addMark(text, "error"); _state.update { it.copy(statusMessage = text) } } }
        audioFocus?.acquire(communicationMode = cfg.transport == TransportKind.WEBSOCKET, speaker = cfg.transport == TransportKind.WEBSOCKET)
        when (cfg.transport) {
            TransportKind.WEBSOCKET -> {
                val debugPcm = if (com.example.qwenaudiolive.BuildConfig.DEBUG) {
                    java.io.File(Platform.context.filesDir, "debug-uplink.pcm").takeIf { it.isFile }
                } else null
                val a = WsAudio(
                    conn = conn, allowSilence = allowSilence, trace = trace,
                    sendBase64 = { b64 -> sendAudioFrame(b64) },
                    onStats = { st -> _state.update { it.copy(audioStats = st, micLevel = st.level, outputLevel = st.outputLevel) } },
                    onPlaying = { p -> _state.update { it.copy(playing = p) } },
                    onNote = { text -> onMediaNote(text) },
                    onError = { text -> onMediaError(text) },
                    debugPcm = debugPcm,
                )
                wsAudio = a
                a.start()
                _state.update { it.copy(phase = LivePhase.LIVE, statusMessage = if (a.usingSilence) "已连接：仅文字模式（发送静音帧）" else "已连接，正在通话", micState = if (a.usingSilence) MicState.TEXT_ONLY else MicState.ACTIVE) }
            }
            TransportKind.WEBRTC, TransportKind.AOQ -> {
                _state.update { it.copy(phase = LivePhase.LIVE, statusMessage = "媒体连接已就绪，正在通话", micState = MicState.ACTIVE) }
            }
            TransportKind.DEMO -> {
                _state.update { it.copy(phase = LivePhase.LIVE, statusMessage = "离线演示已就绪（模拟事件，无真实语音）", micState = MicState.TEXT_ONLY) }
                demo?.startAudio()
            }
        }
        addMark("会话已就绪，可以开始说话或发送文字", "success")
        Diag.info("session", "session.ready", "会话已就绪：${cfg.transport.label}，准备耗时 ${readyAtMono - startedAtMono} ms", trace = trace, conn = conn, sid = serverSessionId, durMs = readyAtMono - startedAtMono, data = JsonValue.of("transport" to cfg.transport.key, "mic_state" to _state.value.micState.label, "allow_silence" to allowSilence))
    }

    private fun onPaused(event: JsonValue) {
        if (finalized) return
        val st = _state.value
        if (st.phase != LivePhase.LIVE) return
        _state.update { it.copy(phase = LivePhase.PAUSED, standby = true, statusMessage = "待机中：继续上行音频，说话即可唤醒") }
        addMark("服务端进入待机：继续发送麦克风音频，说话唤醒", "standby")
        Diag.info("session", "session.paused", "进入待机，连接保持，上行音频继续", trace = trace, conn = conn, sid = serverSessionId, data = JsonValue.of("muted" to st.muted))
        if (st.muted) addMark("当前已静音，语音唤醒可能不可用；请先恢复麦克风", "error")
    }

    private fun onResumed(event: JsonValue) {
        val st = _state.value
        _state.update { it.copy(phase = LivePhase.LIVE, standby = false, statusMessage = "已从待机唤醒") }
        addMark("检测到语音，已从待机恢复", "success")
        Diag.info("session", "session.resumed", "已从待机恢复；被延迟的回执会按受理顺序补发", trace = trace, conn = conn, sid = serverSessionId)
    }

    private fun onMuteAck(event: JsonValue, muted: Boolean) {
        val clientId = event["client_event_id"]?.string
        val p = pendingMute
        if (p == null || p.targetMuted != muted) {
            // Acknowledgment for an operation we no longer track: do not flip UI on stale receipts.
            Diag.debug("session", "audio.mute_stale_ack", "收到无匹配请求的 ${event["type"]?.string}，忽略", trace = trace, conn = conn, ids = mapOf("client_event_id" to clientId.orEmpty()))
            return
        }
        if (clientId != null && clientId != p.eventId) {
            Diag.debug("session", "audio.mute_mismatch", "静音回执 client_event_id 不匹配：$clientId", trace = trace, conn = conn)
            return
        }
        pendingMute = null
        when (config.transport) {
            TransportKind.WEBSOCKET -> wsAudio?.onMuteAck(muted)
            TransportKind.DEMO -> demo?.setMuted(muted)
            else -> media?.onMuteAck(muted)
        }
        val nextMic = if (muted) MicState.MUTED else if (allowSilence && config.transport == TransportKind.WEBSOCKET) MicState.TEXT_ONLY else MicState.ACTIVE
        _state.update { it.copy(muted = muted, mutePending = false, mutePendingLabel = "", micState = nextMic, statusMessage = if (muted) "已静音（连接保持，计费继续）" else "麦克风已恢复") }
        if (muted) addMark(if (_state.value.standby) "已静音；待机中静音会阻断语音唤醒" else "已静音，连接与计费继续", "info")
        else addMark("麦克风已恢复", "success")
        Diag.info("session", "audio.mute_ack", if (muted) "服务端确认静音" else "服务端确认恢复麦克风", trace = trace, conn = conn, sid = serverSessionId, ids = mapOf("client_event_id" to (clientId ?: p.eventId)))
    }

    private fun onTranscript(event: JsonValue, speaker: Speaker) {
        val delta = event["delta"]?.string ?: return
        val start = event["start_ms"]?.long ?: 0L
        val end = event["end_ms"]?.long ?: start
        val seg = transcript.addDelta(speaker, delta, start, end)
        if (speaker == Speaker.ASSISTANT && firstOutputMono == null) {
            firstOutputMono = mono()
            firstOutputLatencyMs = (firstOutputMono!! - readyAtMono).coerceAtLeast(0)
            Diag.info("session", "first_output", "收到首段助手字幕（延迟 ${firstOutputLatencyMs}ms）", trace = trace, conn = conn, durMs = firstOutputLatencyMs, data = JsonValue.of("source" to "transcript", "start_ms" to start))
        }
        _state.update { it.copy(segments = transcript.segments(), firstOutputLatencyMs = firstOutputLatencyMs ?: it.firstOutputLatencyMs) }
        Diag.debug("session", "transcript.delta", "${if (speaker == Speaker.USER) "用户" else "助手"}字幕增量 ${delta.length} 字（start=${start}ms）", trace = trace, conn = conn, ids = mapOf("event_id" to event["event_id"]?.string.orEmpty()), data = JsonValue.of("speaker" to speaker.key, "start_ms" to start, "end_ms" to end, "revision" to seg.revision))
    }

    private fun onUsageUpdated(event: JsonValue) {
        val accepted = usage.onUsageUpdated(event)
        if (!accepted) return
        val u = usage.display()
        val backend = usage.backend()
        _state.update { it.copy(usage = u, backendUsage = backend, contextRatio = u.contextRatio, usageFinal = false) }
        Diag.info("usage", "usage.snapshot", "用量快照（累计，不累加）：活跃 ${fmt(u.activeSeconds)}s / 待机 ${fmt(u.pausedSeconds)}s / 总 ${fmt(u.totalSeconds)}s；后台 Token ${backend.totalTokens}", trace = trace, conn = conn, sid = serverSessionId, data = u.toJson().merging(JsonValue.of("backend" to backend.toJson(), "snapshots" to usage.snapshotCount)))
        saveDraftIfNeeded(force = false)
    }

    private fun saveDraftIfNeeded(force: Boolean) {
        if (config.transport == TransportKind.DEMO || finalized) return
        val now = mono()
        if (!force && now - lastDraftSave < 4_000) return
        lastDraftSave = now
        val rec = buildRecord(confirmed = false, reason = null)
        if (rec == null) return
        scope.launch(ioDispatcher) { runCatching { usageRepo.saveDraft(rec) } }
    }

    private fun onClosed(event: JsonValue) {
        if (finalized) return
        closeTimeout?.cancel(); closeTimeout = null
        val hadUsage = event["usage"] != null
        usage.onClosed(event)
        serverSessionId = usage.sessionId ?: serverSessionId
        val reason = event["reason"]?.string ?: "unknown"
        val u = usage.display()
        Diag.info("session", "session.closed", "会话已关闭：reason=$reason，最终活跃 ${fmt(u.activeSeconds)}s / 待机 ${fmt(u.pausedSeconds)}s / 总 ${fmt(u.totalSeconds)}s${if (!hadUsage) "（未携带 usage，使用最后快照）" else ""}", trace = trace, conn = conn, sid = serverSessionId, data = JsonValue.of("reason" to reason, "had_usage" to hadUsage, "usage" to u.toJson(), "backend" to usage.backend().toJson()))
        if (reason != "close_requested") {
            val msg = ErrorMapper.fromCloseReason(reason)
            if (msg != null && lastError == null) {
                lastError = LiveError(
                    title = when (reason) { "content" -> "内容安全关闭"; "expired" -> "会话超时关闭"; "remote_hangup" -> "服务端挂断"; "error" -> "服务端错误关闭"; "connection_lost" -> "连接中断"; else -> "会话关闭" },
                    message = msg, code = reason, trace = trace, recoverable = false, raw = event,
                )
            }
        }
        finalizeSession(confirmed = hadUsage, reason = reason, closedEvent = event)
    }

    private fun onServerError(event: JsonValue) {
        val err = ErrorMapper.fromServer(event, trace)
        counters.errors++
        val reqId = err.eventId
        Diag.error("session", "server.error", "${err.title}：${err.message}", trace = trace, conn = conn, sid = serverSessionId, durMs = null, ids = reqId?.let { mapOf("request_event_id" to it) } ?: emptyMap(), err = Diag.serverError(event), data = JsonValue.of("raw_error" to Redactor.redactEvent(event, Diag.recordText)))
        if (reqId != null && reqId == closeEventId && !closeRetried) {
            closeRetried = true
            Diag.warn("session", "close.retry", "session.close 被拒（$reqId），用同一 event_id 重试一次", trace = trace, conn = conn)
            addMark("关闭请求被拒绝，正在重试关闭", "error")
            pendingRequests.remove(reqId)
            sendEventOnMain(Outbound.sessionClose(reqId))
            return
        }
        if (reqId != null && pendingMute?.eventId == reqId) {
            val wasTarget = pendingMute?.targetMuted == true
            pendingMute = null
            _state.update { it.copy(mutePending = false, mutePendingLabel = "", micState = if (wasTarget) MicState.ACTIVE else MicState.MUTED) }
            addMark("静音切换被服务端拒绝，UI 已回滚", "error")
        }
        if (reqId != null && pendingVoice?.eventId == reqId) {
            pendingVoice = null
            voiceTimeout?.cancel(); voiceTimeout = null
            _state.update { it.copy(pendingVoice = null, statusMessage = "音色切换被拒绝") }
            addMark("音色切换被拒绝，保持原音色", "error")
        }
        pendingRequests.remove(reqId)
        lastError = err
        _state.update { it.copy(error = err, statusMessage = err.title) }
        addMark("${err.title}（${err.code ?: "error"}）", "error")
        if (!err.recoverable) {
            // Fatal errors are normally followed by session.closed(reason=error); keep a safety timeout
            // so a missing close receipt still yields usage and releases the socket.
            closing = true
            stopUplinkOnly()
            if (closeTimeout == null) {
                closeTimeout = scope.launch {
                    delay(8_000)
                    if (!finalized) finalizeSession(confirmed = false, reason = "error_timeout")
                }
            }
        }
    }

    private fun onDelegation(event: JsonValue) {
        when (config.delegation) {
            DelegationMode.CLIENT -> {
                if (event["type"]?.string == "session.delegation.created") {
                    counters.delegations++
                    addMark("收到 Client 委派任务（本地演示任务开始执行）", "info")
                }
                runner?.onEvent(event)
            }
            DelegationMode.RESPONSES -> {
                when (event["type"]?.string) {
                    "session.delegation.created" -> {
                        counters.delegations++
                        val id = event["delegation_id"]?.string.orEmpty()
                        val summary = event["summary"]?.string.orEmpty().ifBlank { "后台委派任务" }
                        ensureBackendTask(id, auto = true, title = summary, note = "服务端已创建委派")
                        addMark("后台委派已创建：$summary", "info")
                        Diag.info("delegation", "delegation.responses_created", "Responses 自动委派已创建：$summary", trace = trace, conn = conn, sid = serverSessionId, ids = mapOf("delegation_id" to id))
                    }
                    else -> {
                        val id = event["delegation_id"]?.string.orEmpty()
                        val target = event["target_delegation_id"]?.string ?: event["target_delegation_ids"]?.array?.joinToString(",") { it.string.orEmpty() }.orEmpty()
                        addMark("服务端处理委派操作：${event["type"]?.string}（$id → $target）", "info")
                        Diag.info("delegation", "delegation.responses_event", "Responses 委派操作由服务端处理，不向服务端回包", trace = trace, conn = conn, sid = serverSessionId, ids = mapOf("delegation_id" to id, "target_delegation_id" to target))
                    }
                }
            }
            DelegationMode.NONE -> Diag.debug("delegation", "delegation.ignored_none", "none 模式收到委派事件，忽略", trace = trace, conn = conn)
        }
    }

    private fun onAppendReceipt(event: JsonValue) {
        val cid = event["client_event_id"]?.string
        val type = event["type"]?.string.orEmpty()
        val req = cid?.let { pendingRequests.remove(it) }
        val dur = req?.let { (mono() - it.at).coerceAtLeast(0) }
        Diag.info("delegation", "append.receipt", "收到追加回执 $type（仅表示已受理，不代表已播报）", trace = trace, conn = conn, sid = serverSessionId, durMs = dur, ids = mapOf("client_event_id" to cid.orEmpty(), "event_id" to event["event_id"]?.string.orEmpty()), data = JsonValue.of("start_ms" to event["start_ms"]?.long, "end_ms" to event["end_ms"]?.long, "request_type" to req?.type))
        if (cid != null && req != null) addMark("服务端已受理 ${req.type} 回传（不代表已播报）", "success")
    }

    private fun onSessionEvent(event: JsonValue) {
        tools?.onSessionEvent(event)
    }

    private fun onToolCall(view: ToolCallView) {
        if (!countedToolCalls.add(view.id)) {
            // Update the existing row in place.
            _state.update { st -> st.copy(toolCalls = st.toolCalls.map { if (it.id == view.id) view else it }) }
            return
        }
        if (view.source == "front") counters.frontToolCalls++ else if (view.status != ToolCallStatus.IGNORED) counters.backendToolCalls++
        _state.update { st ->
            val next = (st.toolCalls + view).takeLast(100)
            st.copy(toolCalls = next)
        }
        if (view.source == "front") addMark("前台函数 ${view.name}（${view.status.label}）", "info")
        else addMark("后台函数 ${view.name}（${view.status.label}）", "info")
    }

    private fun responseIdOf(outer: JsonValue, inner: JsonValue): String {
        inner["response"]?.get("id")?.string?.takeIf { it.isNotBlank() }?.let { return it }
        inner["response_id"]?.string?.takeIf { it.isNotBlank() }?.let { return it }
        outer["delegation_id"]?.string?.takeIf { it.isNotBlank() }?.let { return it }
        outer["client_event_id"]?.string?.takeIf { it.isNotBlank() }?.let { return it }
        return "anon_${outer["event_id"]?.string ?: "doc"}"
    }

    private fun onResponseEvent(outer: JsonValue) {
        val inner = outer["event"] ?: return
        val type = inner["type"]?.string.orEmpty()
        val response = inner["response"]
        val responseId = responseIdOf(outer, inner)
        val delegationId = outer["delegation_id"]?.string?.takeIf { it.isNotBlank() }
        val auto = delegationId != null
        val taskId = delegationId ?: responseId
        val tokenRecorded = usage.onResponseEvent(outer)
        if (tokenRecorded) {
            val backend = usage.backend()
            _state.update { it.copy(backendUsage = backend) }
            saveDraftIfNeeded(force = false)
        }
        tools?.onResponseEvent(outer, proactiveActive)
        when (type) {
            "response.output_text.delta" -> {
                val delta = inner["delta"]?.string.orEmpty()
                ensureBackendTask(taskId, auto, if (auto) "后台委派任务" else "独立后台任务")
                appendBackendText(taskId, delta)
            }
            "response.output_item.done" -> {
                val item = inner["item"]
                if (item?.get("type")?.string == "function_call") {
                    ensureBackendTask(taskId, auto, if (auto) "后台委派任务" else "独立后台任务")
                    val name = item["name"]?.string.orEmpty()
                    if (name == "request_user_input") {
                        updateBackendTask(taskId) { it.copy(note = "后台正在等待用户补充信息（平台处理）") }
                        addMark("后台请求用户补充信息（request_user_input 由平台处理）", "info")
                    } else {
                        updateBackendTask(taskId) { it.copy(note = "后台调用工具：$name") }
                    }
                }
            }
            "task.updated" -> {
                val status = inner["task_status"]?.string.orEmpty()
                ensureBackendTask(taskId, auto, if (auto) "后台委派任务" else "独立后台任务")
                if (status == "completed") {
                    updateBackendTask(taskId) { it.copy(state = BackendTaskState.COMPLETED, note = "任务已完成（task.updated）", updatedAt = System.currentTimeMillis()) }
                    if (!auto) proactiveActive = false
                    addMark("后台任务已完成", "success")
                    Diag.info("session", "backend.task_completed", "后台任务完成（task.updated completed）", trace = trace, conn = conn, sid = serverSessionId, ids = mapOf("delegation_id" to (delegationId ?: ""), "response_id" to responseId))
                } else {
                    updateBackendTask(taskId) { it.copy(note = "任务状态：${status.ifBlank { "未知" }}") }
                }
            }
            "response.completed" -> {
                ensureBackendTask(taskId, auto, if (auto) "后台委派任务" else "独立后台任务")
                val output = response?.get("output")?.array.orEmpty()
                val hasCalls = output.any { it["type"]?.string == "function_call" }
                if (auto) {
                    updateBackendTask(taskId) { it.copy(note = if (hasCalls) "一轮推理结束，正在处理工具结果" else "一轮推理结束，等待 task.updated") }
                } else if (hasCalls) {
                    updateBackendTask(taskId) { it.copy(note = "工具结果已提交，等待下一轮推理") }
                } else {
                    updateBackendTask(taskId) { it.copy(state = BackendTaskState.COMPLETED, note = "独立后台任务完成（response.completed）", updatedAt = System.currentTimeMillis()) }
                    proactiveActive = false
                    proactiveTimeout?.cancel(); proactiveTimeout = null
                    addMark("独立后台任务已完成", "success")
                }
                Diag.info("session", "backend.response_completed", "后台一轮推理结束（auto=$auto, calls=$hasCalls）", trace = trace, conn = conn, sid = serverSessionId, ids = mapOf("delegation_id" to (delegationId ?: ""), "response_id" to responseId))
            }
            "response.failed" -> {
                ensureBackendTask(taskId, auto, if (auto) "后台委派任务" else "独立后台任务")
                val errObj = response?.get("error")
                val msg = errObj?.get("message")?.string ?: errObj?.string ?: "后台响应失败"
                updateBackendTask(taskId) { it.copy(state = BackendTaskState.FAILED, error = msg, note = "response.failed", updatedAt = System.currentTimeMillis()) }
                if (!auto) proactiveActive = false
                addMark("后台任务失败：$msg", "error")
                Diag.warn("session", "backend.failed", "后台响应失败：$msg", trace = trace, conn = conn, sid = serverSessionId, ids = mapOf("delegation_id" to (delegationId ?: ""), "response_id" to responseId), err = errObj)
            }
            "response.incomplete" -> {
                ensureBackendTask(taskId, auto, if (auto) "后台委派任务" else "独立后台任务")
                updateBackendTask(taskId) { it.copy(state = BackendTaskState.FAILED, error = "响应提前结束", note = "response.incomplete", updatedAt = System.currentTimeMillis()) }
                if (!auto) proactiveActive = false
                addMark("后台响应提前结束（incomplete）", "error")
                Diag.warn("session", "backend.incomplete", "后台响应提前结束（response.incomplete）", trace = trace, conn = conn, sid = serverSessionId, ids = mapOf("delegation_id" to (delegationId ?: ""), "response_id" to responseId))
            }
            else -> Diag.debug("session", "backend.unknown_event", "未单独处理的 response.event 内层事件：$type", trace = trace, conn = conn)
        }
    }

    private fun ensureBackendTask(id: String, auto: Boolean, title: String, note: String? = null) {
        if (id.isBlank()) return
        _state.update { st ->
            if (st.backendTasks.any { it.id == id }) return@update st
            val task = BackendTaskView(id = id, title = title, auto = auto, note = note, updatedAt = System.currentTimeMillis())
            st.copy(backendTasks = (st.backendTasks + task).takeLast(50))
        }
    }

    private fun appendBackendText(id: String, delta: String) {
        if (delta.isEmpty()) return
        var ensured = false
        _state.update { st ->
            val idx = st.backendTasks.indexOfFirst { it.id == id }
            if (idx < 0) {
                ensured = true
                val task = BackendTaskView(id = id, title = "后台任务", text = delta.takeLast(4000), updatedAt = System.currentTimeMillis())
                st.copy(backendTasks = (st.backendTasks + task).takeLast(50))
            } else {
                val list = st.backendTasks.toMutableList()
                val old = list[idx]
                list[idx] = old.copy(text = (old.text + delta).takeLast(4000), note = null, updatedAt = System.currentTimeMillis())
                st.copy(backendTasks = list)
            }
        }
        if (ensured) Diag.debug("session", "backend.task_created", "从 response.event 创建后台任务卡片", trace = trace, conn = conn, ids = mapOf("response_id" to id))
    }

    private fun updateBackendTask(id: String, transform: (BackendTaskView) -> BackendTaskView) {
        _state.update { st ->
            val idx = st.backendTasks.indexOfFirst { it.id == id }
            if (idx < 0) st else {
                val list = st.backendTasks.toMutableList()
                list[idx] = transform(list[idx])
                st.copy(backendTasks = list)
            }
        }
    }

    private fun onMediaNote(text: String) {
        addMark(text, "info")
        _state.update { it.copy(statusMessage = text) }
    }

    private fun onMediaError(text: String) {
        Diag.error("media", "media.error", text, trace = trace, conn = conn)
        addMark(text, "error")
        _state.update { it.copy(error = LiveError("媒体错误", text, code = "media_error", trace = trace, recoverable = false), statusMessage = text) }
    }

    // MARK: - Helpers

    private fun addProtocol(dir: String, event: JsonValue, source: String, duplicate: Boolean = false) {
        val type = event["type"]?.string ?: return
        if (type == "session.output_audio.delta" || type == "session.input_audio.append") return
        val raw = Redactor.redactEvent(event, Diag.recordText)
        val summary = when (dir) {
            "TX" -> "发送 $type"
            else -> "收到 $type" + when {
                event["error"]?.get("code")?.string != null -> "：${event["error"]?.get("code")?.string}"
                event["reason"]?.string != null -> "（${event["reason"]?.string}）"
                else -> ""
            }
        }
        val item = ProtocolLogItem(
            id = "p${protocolSeq.incrementAndGet()}", at = System.currentTimeMillis(), dir = dir, type = type,
            summary = summary, raw = raw, source = source, duplicate = duplicate,
        )
        _state.update { it.copy(protocolLog = (it.protocolLog + item).takeLast(300)) }
    }

    private fun addMark(text: String, kind: String) {
        val mark = SystemMark(id = "m${System.nanoTime()}", at = System.currentTimeMillis(), text = text, kind = kind)
        _state.update { it.copy(marks = (it.marks + mark).takeLast(100)) }
    }

    private fun fmt(v: Double): String = if (v == Math.rint(v)) v.toLong().toString() else "%.1f".format(v)

    // MARK: - Finalize & usage record

    private fun buildRecord(confirmed: Boolean, reason: String?): UsageRecord? {
        val u = usage.finalNumbers ?: usage.latestSnapshot
        val backend = usage.backend()
        if (!u.hasAny && backend.totalTokens == 0L && serverSessionId == null) return null
        val cfg = config
        val snap = Pricing.snapshot(cfg, cfg.region)
        val sessionCost = Pricing.sessionCost(u.activeSeconds, u.pausedSeconds, snap)
        val backendCost = Pricing.backendCost(backend, snap)
        val now = System.currentTimeMillis()
        return UsageRecord(
            id = conn.ifEmpty { UUID.randomUUID().toString().replace("-", "").take(16) },
            trace = trace, conn = conn, sid = serverSessionId,
            startedAt = startedAtWall.coerceAtLeast(1L), endedAt = if (finalized || confirmed || reason != null) now else now,
            region = cfg.region, transport = cfg.transport, modelVariant = cfg.modelVariant,
            voice = _state.value.voice.ifBlank { cfg.voice }, delegation = cfg.delegation,
            backendModel = cfg.backendModel.takeIf { cfg.delegation == DelegationMode.RESPONSES },
            closeReason = reason, activeSeconds = u.activeSeconds, pausedSeconds = u.pausedSeconds,
            totalSeconds = u.totalSeconds,
            backendInputTokens = backend.inputTokens, backendOutputTokens = backend.outputTokens,
            backendTotalTokens = backend.totalTokens, backendResponses = backend.responses,
            activeRate = snap.activeRatePerSec, pausedRate = snap.pausedRatePerSec,
            backendInputRate = snap.backendInputPerM, backendOutputRate = snap.backendOutputPerM,
            backendRated = snap.backendRated,
            sessionCost = sessionCost, backendCost = backendCost, totalCost = sessionCost + backendCost,
            confirmed = confirmed, firstAudioLatencyMs = firstOutputLatencyMs, configLatencyMs = _state.value.configLatencyMs,
            delegations = counters.delegations, frontToolCalls = counters.frontToolCalls,
            backendToolCalls = counters.backendToolCalls, errors = counters.errors,
            bytesSent = (socket?.bytesSent?.get() ?: 0L), bytesReceived = (socket?.bytesReceived?.get() ?: 0L),
            networkNote = when (cfg.transport) {
                TransportKind.WEBSOCKET -> "WebSocket 控制+音频字节"
                TransportKind.WEBRTC -> "控制 WebSocket 字节（媒体 RTP 未计入）"
                TransportKind.AOQ -> "控制 WebSocket 字节（AOQ 媒体见 onStats）"
                TransportKind.DEMO -> "离线演示"
            },
        )
    }

    private fun finalizeSession(confirmed: Boolean, reason: String?, error: LiveError? = null, closedEvent: JsonValue? = null) {
        if (finalized) return
        finalized = true
        closing = true
        configTimeout?.cancel(); configTimeout = null
        closeTimeout?.cancel(); closeTimeout = null
        voiceTimeout?.cancel(); voiceTimeout = null
        proactiveTimeout?.cancel(); proactiveTimeout = null
        if (!confirmed) usage.markUnconfirmed(reason)
        val base = buildRecord(confirmed, reason) ?: UsageRecord(
            id = conn.ifEmpty { UUID.randomUUID().toString().take(16) }, trace = trace, conn = conn, sid = serverSessionId,
            startedAt = startedAtWall.coerceAtLeast(1L), endedAt = System.currentTimeMillis(),
            region = config.region, transport = config.transport, modelVariant = config.modelVariant,
            voice = _state.value.voice.ifBlank { config.voice }, delegation = config.delegation,
            backendModel = config.backendModel.takeIf { config.delegation == DelegationMode.RESPONSES },
            closeReason = reason, activeSeconds = 0.0, pausedSeconds = 0.0, totalSeconds = 0.0,
            backendInputTokens = 0, backendOutputTokens = 0, backendTotalTokens = 0, backendResponses = 0,
            activeRate = config.region.activeRatePerSec, pausedRate = config.region.pausedRatePerSec,
            backendInputRate = 0.0, backendOutputRate = 0.0, backendRated = false,
            sessionCost = 0.0, backendCost = 0.0, totalCost = 0.0, confirmed = confirmed,
        )
        val u = usage.display()
        val confirmedWithUsage = confirmed && usage.isFinal
        val shouldPersist = config.transport != TransportKind.DEMO && (configured || u.hasAny || base.backendTotalTokens > 0L)
        if (shouldPersist) {
            Diag.info("usage", if (confirmedWithUsage) "usage.final" else "usage.unconfirmed",
                if (confirmedWithUsage) "最终用量已确认：活跃 ${fmt(u.activeSeconds)}s / 待机 ${fmt(u.pausedSeconds)}s / 总 ${fmt(u.totalSeconds)}s，后台 Token ${base.backendTotalTokens}，估算 ${Pricing.money(base.totalCost)}"
                else "未收到最终 session.closed，使用最后快照落账（未确认）：总 ${fmt(u.totalSeconds)}s，估算 ${Pricing.money(base.totalCost)}",
                trace = trace, conn = conn, sid = serverSessionId, data = base.toJson().merging(JsonValue.of("persisted" to true, "reason" to (reason ?: ""), "final_usage" to usage.isFinal)))
            scope.launch(ioDispatcher) {
                runCatching {
                    usageRepo.add(base.copy(confirmed = confirmedWithUsage))
                    usageRepo.clearDraft()
                }.onFailure {
                    Diag.error("usage", "usage.persist_failed", "保存用量记录失败：${it.message}", trace = trace, conn = conn, err = Diag.throwableError(it))
                }
            }
        } else {
            runCatching { usageRepo.clearDraft() }
            if (configured) Diag.info("usage", "usage.none", "会话已结束但未产生任何用量数据，未写入账本", trace = trace, conn = conn, sid = serverSessionId, data = JsonValue.of("reason" to (reason ?: "")))
        }
        // Close user-facing state before tearing down audio.
        val closeReason = reason
        val finalError = error ?: _state.value.error ?: lastError
        val finalPhase = if (finalError != null) LivePhase.CLOSED else LivePhase.CLOSED
        _state.update { st ->
            st.copy(
                phase = finalPhase,
                phaseDetail = if (confirmed) "会话已正常结束" else "会话结束（用量未确认）",
                statusMessage = if (confirmed) "会话已结束" else "会话结束，最终用量未确认",
                micState = MicState.IDLE, micLevel = 0f, playing = false, outputLevel = 0f,
                mutePending = false, standby = false, closeReason = closeReason,
                usage = u, backendUsage = usage.backend(), usageFinal = confirmedWithUsage,
                usageUnconfirmed = !confirmedWithUsage, error = finalError, lastRecordId = if (shouldPersist) base.id else null,
                pendingVoice = null,
            )
        }
        cleanupAfterClose()
    }

    private fun cleanupAfterClose() {
        runCatching { wsAudio?.stop() }
        wsAudio = null
        runCatching { media?.close() }
        media = null
        runCatching { audioFocus?.release() }
        audioFocus = null
        runCatching { runner?.close() }
        runner = null
        runCatching { tools?.close() }
        tools = null
        runCatching { demo?.close() }
        demo = null
        val s = socket
        socket = null
        runCatching { s?.close() }
        postDelayedStopSocket(s)
    }

    private fun postDelayedStopSocket(s: ControlSocket?) {
        if (s == null) return
        scope.launch {
            delay(300)
            runCatching { s.cancel() }
        }
    }

    private fun stopAllMedia() {
        runCatching { wsAudio?.stop() }
        wsAudio = null
        runCatching { media?.close() }
        media = null
        runCatching { audioFocus?.release() }
        audioFocus = null
        runCatching { demo?.close() }
        demo = null
        runCatching { runner?.close() }
        runner = null
        runCatching { tools?.close() }
        tools = null
    }
}
