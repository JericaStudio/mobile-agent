package com.jerica.agent.service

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
import com.jerica.agent.JericaApp
import com.jerica.agent.MainActivity
import com.jerica.agent.R
import com.jerica.agent.agent.AgentPhase
import com.jerica.agent.agent.AgentUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Keeps the process alive while the agent works across other apps and mirrors
 * the live phase into an ongoing notification with a "stop" action.
 */
class AgentForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collector: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = (application as? JericaApp)?.controller
        if (intent?.action == ACTION_STOP) {
            controller?.stop()
            if (controller?.live?.value?.running != true) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (controller == null || !controller.live.value.running) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val state = controller.live.value
        try {
            val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(state), type)
        } catch (t: Throwable) {
            // Some OEMs reject specialUse foreground services; the task can
            // still run while the app is in the foreground.
            stopSelf()
            return START_NOT_STICKY
        }
        if (collector?.isActive != true) {
            collector = scope.launch {
                controller.live.collectLatest { s ->
                    if (!s.running) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    } else {
                        val nm = getSystemService(NotificationManager::class.java)
                        if (nm != null) runCatching { nm.notify(NOTIFICATION_ID, buildNotification(s)) }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(CHANNEL_ID, "任务执行状态", NotificationManager.IMPORTANCE_LOW).apply {
                description = "显示 Jerica 正在执行的任务进度，并提供停止按钮"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(state: AgentUiState): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, AgentForegroundService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val confirm = state.pendingConfirm
        val question = state.pendingQuestion
        val title = when {
            confirm != null -> "等待确认：${confirm.actionSummary}"
            question != null -> "Jerica 在等你的回答"
            state.phase == AgentPhase.STOPPING -> "Jerica 正在停止…"
            else -> "Jerica 正在执行（步骤 ${state.step}/${state.maxSteps}）"
        }
        val text = when {
            confirm != null -> "敏感操作需要你的允许，请打开 Jerica 或在悬浮条中确认"
            question != null -> question.question
            state.phase == AgentPhase.STOPPING -> "正在停止任务"
            else -> state.headline.ifBlank { state.phase.label }
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .addAction(R.drawable.ic_notification, "停止任务", stopPending)
            .build()
    }

    override fun onDestroy() {
        collector?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "jerica_task"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.jerica.agent.action.STOP_TASK"

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, AgentForegroundService::class.java))
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, AgentForegroundService::class.java))
            }
        }
    }
}
