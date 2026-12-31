package com.example.qwenaudiolive.core.session

import com.example.qwenaudiolive.core.delegation.DelegationTaskView
import com.example.qwenaudiolive.core.protocol.AppConfig
import com.example.qwenaudiolive.core.protocol.DelegationMode
import com.example.qwenaudiolive.core.protocol.Region
import com.example.qwenaudiolive.core.protocol.TransportKind
import com.example.qwenaudiolive.support.JsonValue

enum class LivePhase(val label: String) {
    IDLE("未连接"),
    CONNECTING("连接中"),
    CONFIGURING("配置会话"),
    NEGOTIATING("协商媒体"),
    LIVE("通话中"),
    PAUSED("待机中"),
    CLOSING("结束中"),
    CLOSED("已结束"),
    ERROR("出错"),
}

enum class MicState(val label: String) {
    IDLE("未采集"),
    ACTIVE("采集中"),
    MUTING("静音中…"),
    MUTED("已静音"),
    UNMUTING("恢复中…"),
    TEXT_ONLY("仅文字（静音帧）"),
    UNAVAILABLE("不可用"),
}

data class LiveError(
    val title: String,
    val message: String,
    val code: String? = null,
    val param: String? = null,
    val eventId: String? = null,
    val trace: String? = null,
    val recoverable: Boolean = false,
    val raw: JsonValue? = null,
)

data class ProtocolLogItem(
    val id: String,
    val at: Long,
    val dir: String, // TX / RX
    val type: String,
    val summary: String,
    val raw: JsonValue?,
    val source: String = "ws",
    val duplicate: Boolean = false,
)

data class SystemMark(
    val id: String,
    val at: Long,
    val text: String,
    val kind: String = "info", // info / standby / interrupt / error / success
)

data class AudioStats(
    val framesSent: Int = 0,
    val bytesSent: Long = 0,
    val framesPlayed: Int = 0,
    val bytesPlayed: Long = 0,
    val queueMs: Int = 0,
    val level: Float = 0f,
    val outputLevel: Float = 0f,
    val note: String = "",
)

enum class BackendTaskState(val label: String) {
    RUNNING("进行中"),
    COMPLETED("已完成"),
    FAILED("失败"),
    CANCELLED("已取消"),
}

data class BackendTaskView(
    val id: String,
    val title: String,
    val state: BackendTaskState = BackendTaskState.RUNNING,
    val text: String = "",
    val error: String? = null,
    val auto: Boolean = true,
    val updatedAt: Long,
    val note: String? = null,
)

data class ActualStandby(
    val idleTimeoutS: Int?,
    val vadThreshold: Double?,
    val enabled: Boolean,
    val autoEnabled: Boolean,
)

data class LiveUiState(
    val phase: LivePhase = LivePhase.IDLE,
    val phaseDetail: String = "",
    val trace: String? = null,
    val connId: String? = null,
    val sessionId: String? = null,
    val region: Region = Region.BEIJING,
    val transport: TransportKind = TransportKind.WEBSOCKET,
    val modelVariant: String = "beta",
    val voice: String = "",
    val delegation: DelegationMode = DelegationMode.NONE,
    val isDemo: Boolean = false,
    val muted: Boolean = false,
    val mutePending: Boolean = false,
    val mutePendingLabel: String = "",
    val standby: Boolean = false,
    val standbyActual: ActualStandby? = null,
    val micState: MicState = MicState.IDLE,
    val micLevel: Float = 0f,
    val playing: Boolean = false,
    val outputLevel: Float = 0f,
    val audioStats: AudioStats = AudioStats(),
    val historyContext: List<com.example.qwenaudiolive.core.protocol.HistoryMessage> = emptyList(),
    /** Session-start snapshot of declared front tools; quick prompts must not follow later settings edits. */
    val frontTools: Set<String> = emptySet(),
    /** Price snapshot fixed at session start so live estimates always match the eventual ledger record. */
    val sessionPricing: com.example.qwenaudiolive.data.PriceSnapshot? = null,
    val segments: List<TranscriptSegment> = emptyList(),
    val delegations: List<DelegationTaskView> = emptyList(),
    val backendTasks: List<BackendTaskView> = emptyList(),
    val toolCalls: List<ToolCallView> = emptyList(),
    val marks: List<SystemMark> = emptyList(),
    val protocolLog: List<ProtocolLogItem> = emptyList(),
    val usage: UsageNumbers = UsageNumbers(),
    val backendUsage: BackendTokenUsage = BackendTokenUsage(),
    val usageFinal: Boolean = false,
    val usageUnconfirmed: Boolean = false,
    val contextRatio: Double? = null,
    val firstOutputLatencyMs: Long? = null,
    val configLatencyMs: Long? = null,
    val error: LiveError? = null,
    val statusMessage: String = "",
    val appliedSession: JsonValue? = null,
    val pendingVoice: String? = null,
    val closeReason: String? = null,
    val lastRecordId: String? = null,
) {
    val active: Boolean get() = phase == LivePhase.CONNECTING || phase == LivePhase.CONFIGURING ||
        phase == LivePhase.NEGOTIATING || phase == LivePhase.LIVE || phase == LivePhase.PAUSED || phase == LivePhase.CLOSING
    val canText: Boolean get() = phase == LivePhase.LIVE || phase == LivePhase.PAUSED
    val canMute: Boolean get() = (phase == LivePhase.LIVE || phase == LivePhase.PAUSED) && micState != MicState.TEXT_ONLY && micState != MicState.UNAVAILABLE && micState != MicState.IDLE
    val statusLabel: String get() = when {
        phase == LivePhase.LIVE && muted -> "已静音"
        else -> phase.label
    }
}
