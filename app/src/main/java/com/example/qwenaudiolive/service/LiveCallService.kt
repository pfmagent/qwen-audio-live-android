// Foreground service that keeps a live call alive with the screen off and
// exposes 静音 / 结束 actions (Alma's ReplyKeepAlive pattern, simplified).
package com.example.qwenaudiolive.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.qwenaudiolive.MainActivity
import com.example.qwenaudiolive.QwenLiveApp
import com.example.qwenaudiolive.R
import com.example.qwenaudiolive.support.Diag

class LiveCallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Diag.info("service", "service.stop_action", "通知栏结束通话")
                QwenLiveApp.graph.live.disconnect()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_MUTE -> {
                Diag.info("service", "service.mute_action", "通知栏切换静音")
                QwenLiveApp.graph.live.toggleMute()
                return START_STICKY
            }
            else -> {
                val state = QwenLiveApp.graph.live.state.value
                val text = when {
                    state.standby -> "待机中 · 说话即可唤醒"
                    state.muted -> "已静音 · 点击应用返回通话"
                    else -> "正在通话 · ${state.transport.label} · ${state.region.label}"
                }
                val n = buildNotification(state.muted, text)
                val types = if (Build.VERSION.SDK_INT >= 30) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else if (Build.VERSION.SDK_INT >= 29) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else 0
                runCatching { ServiceCompat.startForeground(this, NOTIF_ID, n, types) }.onFailure {
                    Diag.warn("service", "service.start_failed", "启动前台服务失败：${it.message}")
                }
                Diag.info("service", "service.start", "前台通话服务已启动")
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        val state = runCatching { QwenLiveApp.graph.live.state.value }.getOrNull()
        if (state != null && (state.phase == com.example.qwenaudiolive.core.session.LivePhase.LIVE || state.phase == com.example.qwenaudiolive.core.session.LivePhase.PAUSED)) {
            Diag.info("service", "service.destroy", "前台服务销毁时仍有活动会话，触发结束")
            runCatching { QwenLiveApp.graph.live.disconnect() }
        }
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

    private fun buildNotification(muted: Boolean, text: String): Notification {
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
