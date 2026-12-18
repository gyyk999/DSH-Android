package io.github.jackwener.dsh.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.jackwener.dsh.MainActivity
import io.github.jackwener.dsh.R
import io.github.jackwener.dsh.core.platform.Notifications

/**
 * Foreground service for the voice call: microphone type so continuous
 * listening keeps working while the user is in another app being controlled.
 * The call itself lives in VoiceCallController; this only keeps the process
 * (and mic access) alive and shows the ongoing-call notification with 挂断.
 */
class VoiceCallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HANGUP) {
            onHangup?.invoke()
            stopSelf()
            return START_NOT_STICKY
        }
        Notifications.createChannels(this)
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val hangup = PendingIntent.getService(this, 1,
            Intent(this, VoiceCallService::class.java).setAction(ACTION_HANGUP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, Notifications.CHANNEL_TASKS)
            .setSmallIcon(R.drawable.ic_stat_dsh)
            .setContentTitle("语音通话中")
            .setContentText("正在听你说话，说“停”可以打断")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "挂断", hangup)
            .build()
        runCatching {
            if (Build.VERSION.SDK_INT >= 30)
                startForeground(Notifications.ID_CALL, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(Notifications.ID_CALL, n)
        }.onFailure { Log.w(TAG, "startForeground refused", it); stopSelf() }
        return START_NOT_STICKY
    }

    companion object {
        private const val TAG = "VoiceCallService"
        private const val ACTION_HANGUP = "io.github.jackwener.dsh.VOICE_CALL_HANGUP"
        /** Set by the controller while a call is active (notification 挂断). */
        @Volatile var onHangup: (() -> Unit)? = null

        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, VoiceCallService::class.java)) }
                .onFailure { Log.w(TAG, "start refused", it) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, VoiceCallService::class.java)) }
        }
    }
}
