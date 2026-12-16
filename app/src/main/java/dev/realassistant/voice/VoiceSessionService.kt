package dev.realassistant.voice

import android.app.ForegroundServiceStartNotAllowedException
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import dev.realassistant.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Microphone foreground service that keeps a live voice session alive when the user switches apps
 * or the assistant launches and controls another app.
 */
class VoiceSessionService : Service() {
    @Volatile
    private var inForeground = false

    override fun onCreate() {
        super.onCreate()
        runningInstance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_MUTE -> {
                val handler = onSetMuted
                if (handler != null) {
                    handler.invoke(true)
                } else if (!active) {
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
            ACTION_UNMUTE -> {
                val locked = getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true
                if (!locked) {
                    val handler = onSetMuted
                    if (handler != null) {
                        handler.invoke(false)
                    } else if (!active) {
                        stopSelf(startId)
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                val (canStopNow, waiter) = synchronized(startLock) {
                    active = false
                    pendingApprovalSummary = null
                    if (runningInstance === this) runningInstance = null
                    val cur = startWaiter
                    startWaiter = null
                    cur?.outcome = false
                    (pendingForegroundStarts == 0) to cur
                }
                waiter?.deferred?.complete(false)
                onStopSession?.invoke()
                if (canStopNow) {
                    if (inForeground) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        inForeground = false
                    }
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                val status = intent.getStringExtra(EXTRA_STATUS)?.takeIf { it.isNotBlank() } ?: latestStatus
                val muted = intent.getBooleanExtra(EXTRA_MUTED, latestMuted)
                if (active && inForeground) {
                    updateNotification(status, muted, pendingApprovalSummary, alert = false)
                }
                return START_NOT_STICKY
            }
        }

        val status = if (active) {
            latestStatus
        } else {
            intent?.getStringExtra(EXTRA_STATUS)?.takeIf { it.isNotBlank() } ?: "Listening"
        }
        val muted = if (active) {
            latestMuted
        } else {
            intent?.getBooleanExtra(EXTRA_MUTED, false) ?: false
        }

        ensureChannel()
        val approval = pendingApprovalSummary
        if (approval != null) ensureApprovalChannel()
        val notification = buildNotification(status, muted, approval, alert = false)
        val started = try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
            true
        } catch (_: ForegroundServiceStartNotAllowedException) {
            false
        } catch (_: SecurityException) {
            false
        }

        val (ok, waiter) = synchronized(startLock) {
            if (intent?.action == ACTION_START) {
                pendingForegroundStarts = (pendingForegroundStarts - 1).coerceAtLeast(0)
            }
            val cancelledBeforeStart = intent?.action == ACTION_START && !active
            val succeeded = started && !cancelledBeforeStart
            if (succeeded) {
                inForeground = true
                runningInstance = this
            } else {
                inForeground = false
                if (!started) active = false
                if (runningInstance === this) runningInstance = null
            }
            val cur = startWaiter
            startWaiter = null
            cur?.outcome = succeeded
            succeeded to cur
        }
        waiter?.deferred?.complete(ok)
        if (!ok) {
            if (started) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val waiter = synchronized(startLock) {
            active = false
            pendingApprovalSummary = null
            if (runningInstance === this) runningInstance = null
            val cur = startWaiter
            startWaiter = null
            cur?.outcome = false
            cur
        }
        waiter?.deferred?.complete(false)
        onStopSession?.invoke()
        if (inForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
        stopSelf(startId)
    }

    override fun onDestroy() {
        val (shouldNotifyStop, waiter) = synchronized(startLock) {
            val isCurrent = runningInstance === this
            val wasActive = active
            if (isCurrent) {
                runningInstance = null
                active = false
                pendingApprovalSummary = null
            }
            val cur = if (isCurrent) {
                val w = startWaiter
                startWaiter = null
                w?.outcome = false
                w
            } else {
                null
            }
            (isCurrent && wasActive) to cur
        }
        inForeground = false
        waiter?.deferred?.complete(false)
        if (shouldNotifyStop) {
            onStopSession?.invoke()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun updateNotification(
        status: String,
        muted: Boolean,
        approvalSummary: String? = pendingApprovalSummary,
        alert: Boolean = false,
    ) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(manager)
        if (approvalSummary != null) ensureApprovalChannel(manager)
        runCatching {
            manager.notify(NOTIFICATION_ID, buildNotification(status, muted, approvalSummary, alert))
        }
    }

    private fun ensureChannel(
        manager: NotificationManager? = getSystemService(NotificationManager::class.java),
    ) {
        if (manager == null || manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Voice assistant",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun ensureApprovalChannel(
        manager: NotificationManager? = getSystemService(NotificationManager::class.java),
    ) {
        if (manager == null || manager.getNotificationChannel(APPROVAL_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            APPROVAL_CHANNEL_ID,
            "Screen action approvals",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            setShowBadge(true)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(
        status: String,
        muted: Boolean,
        approvalSummary: String? = null,
        alert: Boolean = false,
    ): Notification {
        val openIntent = (packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent().setClassName(packageName, MAIN_ACTIVITY_CLASS))
            .apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
            }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val muteIntent = Intent(this, VoiceSessionService::class.java)
            .setAction(if (muted) ACTION_UNMUTE else ACTION_MUTE)
        val mutePendingIntent = PendingIntent.getService(
            this,
            if (muted) REQUEST_UNMUTE else REQUEST_MUTE,
            muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val muteAction = Notification.Action.Builder(
            null,
            if (muted) "Unmute" else "Mute",
            mutePendingIntent,
        )
            .setAuthenticationRequired(muted)
            .build()

        val stopIntent = Intent(this, VoiceSessionService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQUEST_STOP,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopAction = Notification.Action.Builder(
            null,
            "End",
            stopPendingIntent,
        ).build()

        if (approvalSummary != null) {
            val reviewIntent = Intent()
                .setClassName(packageName, MAIN_ACTIVITY_CLASS)
                .putExtra(EXTRA_ROUTE, ROUTE_LIVE)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
            val reviewPendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_REVIEW,
                reviewIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val reviewAction = Notification.Action.Builder(
                null,
                "Review request",
                reviewPendingIntent,
            ).build()

            val publicPlaceholder = Notification.Builder(this, APPROVAL_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_wave)
                .setContentTitle("Real Assistant")
                .setContentText("Unlock to review a screen action request.")
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build()

            return Notification.Builder(this, APPROVAL_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_wave)
                .setContentTitle("Approval needed")
                .setContentText(approvalSummary)
                .setStyle(Notification.BigTextStyle().bigText(approvalSummary))
                .setContentIntent(reviewPendingIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(!alert)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(publicPlaceholder)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(reviewAction)
                .addAction(muteAction)
                .addAction(stopAction)
                .build()
        }

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_wave)
            .setContentTitle("Real Assistant")
            .setContentText(status)
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(muteAction)
            .addAction(stopAction)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "voice_session"
        const val APPROVAL_CHANNEL_ID = "voice_session_approval"
        const val ACTION_MUTE = "dev.realassistant.voice.ACTION_MUTE"
        const val ACTION_UNMUTE = "dev.realassistant.voice.ACTION_UNMUTE"
        const val ACTION_STOP = "dev.realassistant.voice.ACTION_STOP"
        const val EXTRA_ROUTE = "real_assistant_route"
        const val ROUTE_LIVE = "live"

        private const val ACTION_START = "dev.realassistant.voice.ACTION_START"
        private const val ACTION_UPDATE = "dev.realassistant.voice.ACTION_UPDATE"
        private const val EXTRA_STATUS = "status"
        private const val EXTRA_MUTED = "muted"
        private const val NOTIFICATION_ID = 1002
        private const val REQUEST_OPEN = 1
        private const val REQUEST_MUTE = 2
        private const val REQUEST_STOP = 3
        private const val REQUEST_REVIEW = 4
        private const val REQUEST_UNMUTE = 5
        private const val MAIN_ACTIVITY_CLASS = "dev.realassistant.ui.MainActivity"

        @Volatile
        var onSetMuted: ((Boolean) -> Unit)? = null

        @Volatile
        var onStopSession: (() -> Unit)? = null

        @Volatile
        private var runningInstance: VoiceSessionService? = null

        @Volatile
        private var active = false

        @Volatile
        private var latestStatus = "Listening"

        @Volatile
        private var latestMuted = false

        @Volatile
        private var pendingApprovalSummary: String? = null

        private class StartRequest(
            val deferred: CompletableDeferred<Boolean> = CompletableDeferred(),
            var outcome: Boolean? = null,
        )

        private val startLock = Any()
        private var startWaiter: StartRequest? = null
        private var pendingForegroundStarts = 0

        suspend fun startAndAwaitForeground(
            context: Context,
            status: String = "Listening",
            muted: Boolean = false,
            timeoutMs: Long = 5_000L,
        ): Boolean {
            val cleanStatus = status.ifBlank { "Listening" }
            val request = StartRequest()
            val appContext = context.applicationContext
            val intent = Intent(appContext, VoiceSessionService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_STATUS, cleanStatus)
                .putExtra(EXTRA_MUTED, muted)
            val existingForeground: VoiceSessionService?
            val previousWaiter: StartRequest?
            var startFailed = false
            synchronized(startLock) {
                active = true
                latestStatus = cleanStatus
                latestMuted = muted
                pendingApprovalSummary = null
                val existing = runningInstance
                if (existing != null && existing.inForeground) {
                    existingForeground = existing
                    previousWaiter = null
                } else {
                    existingForeground = null
                    previousWaiter = startWaiter
                    previousWaiter?.outcome = false
                    startWaiter = request
                    pendingForegroundStarts++
                    try {
                        appContext.startForegroundService(intent)
                    } catch (_: ForegroundServiceStartNotAllowedException) {
                        startFailed = true
                    } catch (_: IllegalStateException) {
                        startFailed = true
                    } catch (_: SecurityException) {
                        startFailed = true
                    }
                    if (startFailed) {
                        pendingForegroundStarts = (pendingForegroundStarts - 1).coerceAtLeast(0)
                        active = false
                        if (startWaiter === request) startWaiter = null
                        request.outcome = false
                    }
                }
            }
            previousWaiter?.deferred?.complete(false)
            if (existingForeground != null) {
                existingForeground.updateNotification(cleanStatus, muted, approvalSummary = null, alert = false)
                return true
            }
            if (startFailed) {
                request.deferred.complete(false)
                return false
            }
            return withTimeoutOrNull(timeoutMs) { request.deferred.await() } ?: run {
                val succeeded = synchronized(startLock) {
                    if (startWaiter === request) {
                        startWaiter = null
                        active = false
                        request.outcome = false
                        false
                    } else {
                        request.outcome == true
                    }
                }
                request.deferred.complete(succeeded)
                succeeded
            }
        }

        fun update(context: Context, status: String, muted: Boolean) {
            val cleanStatus = status.ifBlank { "Listening" }
            latestStatus = cleanStatus
            latestMuted = muted
            if (!active) return
            val existing = runningInstance
            if (existing != null && existing.inForeground) {
                existing.updateNotification(cleanStatus, muted, pendingApprovalSummary, alert = false)
            }
        }

        fun notifyApprovalNeeded(context: Context, summary: String) {
            val cleanSummary = summary.trim().ifBlank { "Review screen action request" }
            pendingApprovalSummary = cleanSummary
            if (!active) return
            val existing = runningInstance
            if (existing != null && existing.inForeground) {
                existing.updateNotification(latestStatus, latestMuted, cleanSummary, alert = true)
            }
        }

        fun clearApprovalNeeded(context: Context) {
            pendingApprovalSummary = null
            if (!active) return
            val existing = runningInstance
            if (existing != null && existing.inForeground) {
                existing.updateNotification(latestStatus, latestMuted, approvalSummary = null, alert = false)
            }
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext
            val waiter = synchronized(startLock) {
                active = false
                pendingApprovalSummary = null
                runningInstance = null
                val cur = startWaiter
                startWaiter = null
                cur?.outcome = false
                if (pendingForegroundStarts == 0) {
                    runCatching {
                        appContext.stopService(Intent(appContext, VoiceSessionService::class.java))
                    }
                }
                cur
            }
            waiter?.deferred?.complete(false)
        }
    }
}
