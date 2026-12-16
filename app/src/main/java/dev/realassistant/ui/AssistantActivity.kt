package dev.realassistant.ui

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import dev.realassistant.runtime.SettingsStore
import dev.realassistant.runtime.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Entry point for Android's ACTION_ASSIST gesture / default digital assistant trigger.
 * Shares the same Floating Ink LiveSessionScreen & encrypted HistoryStore as MainActivity.
 */
class AssistantActivity : ComponentActivity() {
    private var themeMode by mutableStateOf(ThemeMode.SYSTEM)
    private var permissionDialog = false
    private var askedNotifications = false
    private var micPermanentlyDenied by mutableStateOf(false)

    private val notificationRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        permissionDialog = false
    }

    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionDialog = false
        if (granted) {
            micPermanentlyDenied = false
            maybeRequestNotifications()
            LiveSessionManager.start(this)
        } else {
            micPermanentlyDenied = !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            LiveSessionManager.setBlockedState(LivePhase.NEEDS_MIC, "Microphone access is required to talk.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            val isDark = resolveDarkTheme(themeMode)
            LaunchedEffect(isDark) {
                val style = if (isDark) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            LaunchedEffect(LiveSessionManager.isActive) {
                if (LiveSessionManager.isActive) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            AssistantTheme(themeMode = themeMode) {
                LiveSessionScreen(
                    phase = LiveSessionManager.phase,
                    status = LiveSessionManager.status,
                    statusSubtitle = LiveSessionManager.statusSubtitle,
                    muted = LiveSessionManager.muted,
                    speaking = LiveSessionManager.speaking,
                    audioEnergy = LiveSessionManager.audioEnergy,
                    elapsedSec = LiveSessionManager.elapsedSec,
                    modelLabel = LiveSessionManager.modelLabel,
                    seed = LiveSessionManager.seed,
                    items = LiveSessionManager.items,
                    pendingConfirmation = LiveSessionManager.pendingConfirmation,
                    onRespondConfirmation = { req, approved ->
                        if (approved && req.packageName != packageName) {
                            moveTaskToBack(true)
                        }
                        LiveSessionManager.respondToConfirmation(req, approved)
                    },
                    micPermanentlyDenied = micPermanentlyDenied,
                    onBack = {
                        startActivity(
                            Intent(this, MainActivity::class.java)
                                .putExtra("real_assistant_route", "home")
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        )
                        finish()
                    },
                    onToggleMute = LiveSessionManager::toggleMute,
                    onEnd = { LiveSessionManager.stop(this) },
                    onRetry = ::authorize,
                    onRequestMic = ::requestMicOrPermissions,
                    onOpenSettings = {
                        startActivity(
                            Intent(this, MainActivity::class.java)
                                .putExtra("real_assistant_route", "settings")
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        )
                        finish()
                    },
                )
            }
        }
        if (!LiveSessionManager.isActive) {
            authorize()
        } else {
            lifecycleScope.launch {
                val cfg = runCatching { withContext(Dispatchers.IO) { SettingsStore(this@AssistantActivity).read() } }.getOrNull()
                if (cfg != null) themeMode = cfg.themeMode
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!LiveSessionManager.isActive && !permissionDialog) authorize()
    }

    private fun requestMicOrPermissions() {
        if (micPermanentlyDenied) {
            startActivity(
                Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.fromParts("package", packageName, null)),
            )
        } else {
            permissionDialog = true
            microphone.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun authorize() {
        if (getSystemService(KeyguardManager::class.java)!!.isDeviceLocked) {
            LiveSessionManager.setBlockedState(LivePhase.LOCKED, "Unlock your phone to talk.")
            return
        }
        lifecycleScope.launch {
            val config = runCatching { withContext(Dispatchers.IO) { SettingsStore(this@AssistantActivity).read() } }
                .getOrNull()
            if (config == null) {
                LiveSessionManager.setBlockedState(LivePhase.ERROR, "Couldn’t open settings. Try again.")
                return@launch
            }
            themeMode = config.themeMode
            if (!config.isVoiceReady()) {
                LiveSessionManager.setBlockedState(LivePhase.NEEDS_SETUP, "Finish voice setup to start talking.")
                return@launch
            }
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                maybeRequestNotifications()
                LiveSessionManager.start(this@AssistantActivity)
            } else {
                permissionDialog = true
                microphone.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private fun maybeRequestNotifications() {
        if (
            !askedNotifications &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askedNotifications = true
            permissionDialog = true
            notificationRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onStop() {
        super.onStop()
        if (!permissionDialog && !isChangingConfigurations) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // Only finish the assist overlay when the user isn't jumping into MainActivity with an active session.
            if (!LiveSessionManager.isActive) finish()
        }
    }
}
