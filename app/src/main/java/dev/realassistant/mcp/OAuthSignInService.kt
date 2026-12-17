package dev.realassistant.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import dev.realassistant.R
import java.util.concurrent.atomic.AtomicInteger

/**
 * Transient Android shortService active only while the browser is open for OAuth sign-in.
 * Keeps Android 15+ from freezing the process before the browser hits 127.0.0.1.
 */
internal class OAuthSignInService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager != null && manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Browser sign-in",
                NotificationManager.IMPORTANCE_LOW,
            )
            manager.createNotificationChannel(channel)
        }
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_wave)
            .setContentTitle("Signing in")
            .setContentText("Waiting for browser approval")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        stopSelf(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf(startId)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "oauth_signin"
        private const val NOTIFICATION_ID = 1001
        private val activeFlows = AtomicInteger(0)

        fun start(context: Context) {
            activeFlows.incrementAndGet()
            runCatching {
                context.startForegroundService(Intent(context, OAuthSignInService::class.java))
            }
        }

        fun stop(context: Context) {
            val remaining = activeFlows.updateAndGet { if (it > 0) it - 1 else 0 }
            if (remaining == 0) {
                runCatching {
                    context.stopService(Intent(context, OAuthSignInService::class.java))
                }
            }
        }
    }
}
