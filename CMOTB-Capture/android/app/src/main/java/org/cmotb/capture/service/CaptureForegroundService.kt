package org.cmotb.capture.service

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
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.cmotb.capture.MainActivity
import org.cmotb.capture.R
import org.cmotb.capture.appContainer
import org.cmotb.capture.core.Fmt
import org.cmotb.capture.streaming.CaptureUiState

/**
 * Foreground service (type dataSync) that keeps an active recording alive while the app is in the
 * background and exposes a "停止并保存" notification action. Recording itself is owned by
 * [org.cmotb.capture.streaming.CaptureEngine]; the service only mirrors state and never alters the
 * modality path.
 */
class CaptureForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val engine = appContainer.engine
        when (intent?.action) {
            ACTION_STOP_RECORDING -> engine.stopRecording()
            ACTION_DISCONNECT -> engine.disconnect()
        }
        startForegroundCompat(buildNotification(engine.state.value, "正在准备录像…"))
        if (collectJob == null) {
            collectJob = scope.launch {
                engine.state.collect { state ->
                    runCatching {
                        val manager = getSystemService(NotificationManager::class.java)
                        manager?.notify(NOTIFICATION_ID, buildNotification(state))
                    }
                    if (!state.recording.active) {
                        // Recording was stopped/finalized (or the service was started while idle).
                        delay(1400L)
                        if (!engine.state.value.recording.active) {
                            stopSelf()
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { if (appContainer.engine.state.value.recording.active) appContainer.engine.stopRecording() }
        collectJob?.cancel()
        scope.cancel()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        runCatching { ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type) }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, "录像前台服务", NotificationManager.IMPORTANCE_LOW).apply {
            description = "录像进行中时保持采集会话的常驻通知"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(state: CaptureUiState, overrideText: String? = null): Notification {
        val rec = state.recording
        val title = when {
            rec.waitingForIdr -> "CMOTB Capture · 等待 IDR 关键帧"
            rec.active -> "CMOTB Capture · 正在录像"
            else -> "CMOTB Capture · 保存中"
        }
        val text = overrideText ?: when {
            rec.waitingForIdr -> "等待下一个 IDR 关键帧… 已等待 ${Fmt.oneDecimal(rec.elapsedS)}s（超时将保存为 incomplete）"
            rec.active -> "${rec.sequenceId ?: "CM_??????"} · 已录 ${Fmt.clock(rec.elapsedS)} · ${rec.framesWritten} 帧"
            else -> "正在封装并写入元数据…"
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getForegroundService(
            this,
            1,
            Intent(this, CaptureForegroundService::class.java).setAction(ACTION_STOP_RECORDING),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val disconnectIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, CaptureForegroundService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text + "\n前台服务保持录像；模态切换未验证（当前设备不可用）。"))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "停止并保存", stopIntent)
            .addAction(0, "断开", disconnectIntent)
            .build()
    }

    companion object {
        const val ACTION_STOP_RECORDING = "org.cmotb.capture.action.STOP_RECORDING"
        const val ACTION_DISCONNECT = "org.cmotb.capture.action.DISCONNECT"
        private const val CHANNEL_ID = "cmotb_capture"
        private const val NOTIFICATION_ID = 4101

        /** Start (or refresh) the foreground service. Call when a recording becomes active. */
        fun start(context: Context) {
            val intent = Intent(context, CaptureForegroundService::class.java)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        /** Best-effort stop when the recording is no longer active. */
        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, CaptureForegroundService::class.java)) }
        }
    }
}
