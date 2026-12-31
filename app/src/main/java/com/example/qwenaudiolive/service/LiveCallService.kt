// Foreground service that keeps a live call alive with the screen off and
// exposes 静音 / 结束 actions (Alma's ReplyKeepAlive pattern, simplified).
// Its notification and lifetime follow the app-scoped LiveController state, so
// sessions that end on another tab or from a socket failure never leave a stale
// "正在通话" notification behind.
package com.example.qwenaudiolive.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.qwenaudiolive.MainActivity
import com.example.qwenaudiolive.QwenLiveApp
import com.example.qwenaudiolive.R
import com.example.qwenaudiolive.core.session.LivePhase
import com.example.qwenaudiolive.core.session.LiveUiState
import com.example.qwenaudiolive.support.Diag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

class LiveCallService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var foregroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        scope.launch {
            try {
                QwenLiveApp.graph.live.state.collect { st -> onState(st) }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Normal shutdown (onDestroy cancels the scope).
            } catch (t: Throwable) {
                Diag.warn("service", "service.observe_failed", "监听会话状态失败：${t.message}")
            }
        }
    }

    private fun onState(st: LiveUiState) {
        if (!st.active) {
            if (foregroundStarted) {
                Diag.info("service", "service.stop", "会话已结束，停止前台通话服务")
                foregroundStarted = false
            }
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return
        }
        if (foregroundStarted) {
            val nm = getSystemService(NotificationManager::class.java)
            runCatching { nm?.notify(NOTIF_ID, buildNotification(st)) }
        } else {
            // Service may have been started just before the controller flipped to active.
            val started = startInForeground(st)
            if (!started) return
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Diag.info("service", "service.stop_action", "通知栏结束通话")
                QwenLiveApp.graph.live.disconnect()
                if (QwenLiveApp.graph.live.state.value.phase == LivePhase.CLOSED || QwenLiveApp.graph.live.state.value.phase == LivePhase.ERROR) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_MUTE -> {
                Diag.info("service", "service.mute_action", "通知栏切换静音")
                QwenLiveApp.graph.live.toggleMute()
                return START_NOT_STICKY
            }
            else -> {
                val state = runCatching { QwenLiveApp.graph.live.state.value }.getOrNull()
                if (intent == null || state == null || !state.active) {
                    // START_NOT_STICKY: a null-intent restart (or a stale start request) must never
                    // fake an ongoing call in a fresh process.
                    Diag.info("service", "service.stale_start", "忽略无效或已结束会话的前台服务启动")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startInForeground(state)
                return START_NOT_STICKY
            }
        }
    }

    private fun startInForeground(state: LiveUiState): Boolean {
        if (foregroundStarted) {
            runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(state)) }
            return true
        }
        val n = buildNotification(state)
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        // Android 14+ requires RECORD_AUDIO to be granted for a microphone FGS; text-only
        // WebSocket sessions (permission denied) must only claim MEDIA_PLAYBACK.
        val useMicType = micGranted && !state.isDemo && state.transport != com.example.qwenaudiolive.core.protocol.TransportKind.DEMO
        val types = when {
            Build.VERSION.SDK_INT >= 30 -> {
                val mic = if (useMicType) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
                mic or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
            Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            else -> 0
        }
        return try {
            ServiceCompat.startForeground(this, NOTIF_ID, n, types)
            foregroundStarted = true
            Diag.info("service", "service.start", "前台通话服务已启动（mic_type=$useMicType）", data = com.example.qwenaudiolive.support.JsonValue.of("mic_type" to useMicType, "fgs_types" to types))
            true
        } catch (t: Throwable) {
            Diag.error("service", "service.start_failed", "启动前台服务失败：${t.message ?: t.javaClass.simpleName}", err = Diag.throwableError(t))
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            false
        }
    }

    override fun onDestroy() {
        val state = runCatching { QwenLiveApp.graph.live.state.value }.getOrNull()
        if (state != null && (state.phase == LivePhase.LIVE || state.phase == LivePhase.PAUSED)) {
            Diag.info("service", "service.destroy", "前台服务销毁时仍有活动会话，触发结束")
            runCatching { QwenLiveApp.graph.live.disconnect() }
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) != null) return
        val ch = NotificationChannel(CHANNEL, "实时语音通话", NotificationManager.IMPORTANCE_LOW).apply {
            description = "保持 Qwen Audio Live 会话在后台运行"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun statusText(state: LiveUiState): String = when {
        state.phase == LivePhase.CLOSING -> "正在结束会话…"
        state.standby -> "待机中 · 说话即可唤醒"
        state.muted -> "已静音 · 点击应用返回通话"
        state.phase == LivePhase.LIVE -> "正在通话 · ${state.transport.label} · ${state.region.label}"
        else -> "正在连接 · ${state.transport.label} · ${state.region.label}"
    }

    private fun buildNotification(state: LiveUiState): Notification {
        val text = statusText(state)
        val muted = state.muted
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val mute = PendingIntent.getService(this, 1, Intent(this, LiveCallService::class.java).setAction(ACTION_MUTE), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2, Intent(this, LiveCallService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_wave)
            .setContentTitle("Qwen Audio Live")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .addAction(0, if (muted) "恢复麦克风" else "静音", mute)
            .addAction(0, "结束通话", stop)
            .build()
    }

    companion object {
        const val ACTION_START = "com.example.qwenaudiolive.action.START"
        const val ACTION_STOP = "com.example.qwenaudiolive.action.STOP"
        const val ACTION_MUTE = "com.example.qwenaudiolive.action.MUTE"
        private const val CHANNEL = "qwen_live_call"
        private const val NOTIF_ID = 4101

        fun start(context: Context) {
            runCatching {
                val i = Intent(context, LiveCallService::class.java).setAction(ACTION_START)
                context.startForegroundService(i)
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, LiveCallService::class.java)) }
        }
    }
}
