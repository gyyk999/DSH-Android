package io.github.jackwener.dsh.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import io.github.jackwener.dsh.core.platform.Notifications

/**
 * Foreground service for the voice call: microphone type so continuous
 * listening keeps working while the user is in another app being controlled.
 * The call itself lives in VoiceCallController; this only keeps the process
 * (and mic access) alive. Its notification is the call island (promoted
 * ongoing, see Notifications.callIslandNotification): the controller re-posts
 * the same slot as the call state / speaking wave changes, and stopping the
 * service on hangup removes the island.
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
        val sessionId = intent?.getStringExtra(EXTRA_SESSION)
        val startedAt = intent?.getLongExtra(EXTRA_STARTED_AT, System.currentTimeMillis())
            ?: System.currentTimeMillis()
        val n = Notifications.callIslandNotification(this, sessionId,
            "正在听你说话，说“停”可以打断", "通话中", startedAt, null, hangupIntent(this))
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
        private const val EXTRA_SESSION = "session"
        private const val EXTRA_STARTED_AT = "startedAt"
        /** Set by the controller while a call is active (notification 挂断). */
        @Volatile var onHangup: (() -> Unit)? = null

        /** The island's 挂断 action (expanded card only); shared by the service and controller updates. */
        fun hangupIntent(context: Context): PendingIntent = PendingIntent.getService(context, 1,
            Intent(context, VoiceCallService::class.java).setAction(ACTION_HANGUP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        fun start(context: Context, sessionId: String?, startedAt: Long) {
            val intent = Intent(context, VoiceCallService::class.java)
                .putExtra(EXTRA_SESSION, sessionId).putExtra(EXTRA_STARTED_AT, startedAt)
            runCatching { context.startForegroundService(intent) }
                .onFailure { Log.w(TAG, "start refused", it) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, VoiceCallService::class.java)) }
        }
    }
}
