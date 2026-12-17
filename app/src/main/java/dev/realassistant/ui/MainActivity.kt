package dev.realassistant.ui

import android.Manifest
import android.app.Application
import android.app.role.RoleManager
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import dev.realassistant.device.AssistantAccessibilityService
import dev.realassistant.device.ScreenAppOverride
import dev.realassistant.device.ScreenSafety
import dev.realassistant.mcp.OAuthSignInService
import dev.realassistant.mcp.RemoteThreads
import dev.realassistant.mcp.T3Pairing
import dev.realassistant.runtime.ConversationRecord
import dev.realassistant.runtime.HistoryCodec
import dev.realassistant.runtime.HistoryStore
import dev.realassistant.runtime.Settings
import dev.realassistant.runtime.SettingsStore
import dev.realassistant.runtime.T3Host
import dev.realassistant.runtime.ThemeMode
import dev.realassistant.runtime.VoiceBackend
import dev.realassistant.runtime.VoiceGender
import dev.realassistant.voice.DiscoveredModel
import dev.realassistant.voice.ModelCatalog
import dev.realassistant.voice.VoiceOAuth
import dev.realassistant.voice.VoiceOption
import dev.realassistant.voice.VoicePreviewPlayer
import dev.realassistant.voice.VoicePreviewState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

internal data class InstalledAppEntry(
    val label: String,
    val packageName: String,
)

// Keep unsaved edits through folding or rotation, never in an Activity state bundle.
internal class PreferencesDraft(app: Application) : AndroidViewModel(app) {
    private val store = SettingsStore(app)
    private val historyStore = HistoryStore(app)
    private val writes = Mutex()

    var saved by mutableStateOf<Settings?>(null)
        private set
    var current by mutableStateOf(Settings())
    var error by mutableStateOf<String?>(null)
    var history by mutableStateOf<List<ConversationRecord>>(emptyList())
        private set
    var installedApps by mutableStateOf<List<InstalledAppEntry>>(emptyList())
        private set
    var installedAppsLoading by mutableStateOf(false)
        private set

    // Onboarding wizard
    var showOnboarding by mutableStateOf(false)
    var onboardingStep by mutableIntStateOf(0)

    // Voice OAuth & model discovery
    var voiceBusy by mutableStateOf(false)
        private set
    var voiceWaitingForBrowser by mutableStateOf(false)
        private set
    var voiceApprovalUrl by mutableStateOf<String?>(null)
        private set
    var voiceWarning by mutableStateOf<String?>(null)
    var discoveredModels by mutableStateOf<List<DiscoveredModel>>(emptyList())
        private set
    var modelsLoading by mutableStateOf(false)
        private set
    var modelsError by mutableStateOf<String?>(null)
        private set
    var discoveredGeminiVoices by mutableStateOf<List<VoiceOption>>(ModelCatalog.GEMINI_DEFAULT_VOICES)
        private set
    var voicesLoading by mutableStateOf(false)
        private set
    var voicePreviewState by mutableStateOf<VoicePreviewState?>(null)
        private set
    private var voiceAuthJob: Job? = null
    private var modelDiscoveryJob: Job? = null
    private var voiceDiscoveryJob: Job? = null
    private var voicePreviewJob: Job? = null
    private var modelDiscoveryToken = 0L
    private var voiceDiscoveryToken = 0L
    private var voicePreviewToken = 0L

    // T3 pairing
    var hostWarning by mutableStateOf<String?>(null)
    var addingHost by mutableStateOf(false)
    var pairUrl by mutableStateOf("")
    var pairUseCode by mutableStateOf(false)
    var hostBusy by mutableStateOf(false)
        private set
    var waitingForBrowser by mutableStateOf(false)
        private set
    var hostApprovalUrl by mutableStateOf<String?>(null)
        private set
    var reconnectingHost by mutableStateOf<T3Host?>(null)
        private set
    private var authJob: Job? = null

    init { load() }

    fun load() {
        error = null
        viewModelScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) { store.read() }
                current = loaded
                saved = loaded
                showOnboarding = !loaded.onboardingDone && !loaded.isVoiceReady()
                history = withContext(Dispatchers.IO) { historyStore.list(loaded.historyRetentionDays) }
                if (loaded.isVoiceReady()) refreshModels()
                refreshGenericHostLabels(loaded.hosts)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Couldn’t open settings. Please retry."
            }
        }
    }

    // Atomically read-modify-write against the latest persisted record so concurrent
    // token refreshes (e.g. from AssistantActivity) or host edits are never overwritten.
    private suspend fun update(transform: (Settings) -> Settings): Settings = writes.withLock {
        val next = withContext(NonCancellable + Dispatchers.IO) {
            store.update(transform)
        }
        saved = next
        current = current.copy(
            hosts = next.hosts,
            googleOAuth = next.googleOAuth,
            onboardingDone = next.onboardingDone,
            screenBlockedPackages = next.screenBlockedPackages,
            screenAllowedPackages = next.screenAllowedPackages,
        )
        next
    }

    suspend fun saveVoice(markOnboardingDone: Boolean = false) {
        val draft = current.copy(
            googleClientId = current.googleClientId.trim(),
            googleClientSecret = current.googleClientSecret.trim(),
            googleProjectId = current.googleProjectId.trim(),
        )
        val savedNext = update { base ->
            val keepGoogleTokens = draft.hasSameGoogleOAuthClientAs(base)
            val nextTokens = if (keepGoogleTokens) base.googleOAuth else null
            val next = draft.copy(
                hosts = base.hosts,
                googleOAuth = nextTokens,
            )
            next.copy(onboardingDone = base.onboardingDone || markOnboardingDone || next.isVoiceReady())
        }
        current = current.copy(
            googleClientId = savedNext.googleClientId,
            googleClientSecret = savedNext.googleClientSecret,
            googleProjectId = savedNext.googleProjectId,
        )
        if (current.isVoiceReady()) refreshModels()
    }

    fun finishOnboarding(onSaved: () -> Unit = {}) {
        error = null
        viewModelScope.launch {
            try {
                update { base -> base.copy(onboardingDone = true) }
                showOnboarding = false
                onSaved()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Couldn’t save your settings. Please retry."
            }
        }
    }

    fun reopenOnboarding() {
        onboardingStep = 0
        showOnboarding = true
    }

    fun reloadHistory() {
        val persisted = saved ?: return
        val retain = persisted.historyRetentionDays
        viewModelScope.launch {
            history = withContext(Dispatchers.IO) { historyStore.list(retain) }
        }
    }

    fun deleteHistoryRecord(record: ConversationRecord) {
        viewModelScope.launch {
            try {
                history = withContext(Dispatchers.IO) { historyStore.delete(record.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Couldn’t delete that conversation."
            }
        }
    }

    fun restoreHistoryRecord(record: ConversationRecord) {
        val persisted = saved ?: return
        val retain = persisted.historyRetentionDays
        viewModelScope.launch {
            try {
                history = withContext(Dispatchers.IO) { historyStore.save(record, retain) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Couldn’t restore that conversation."
            }
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { historyStore.clear() }
                history = emptyList()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Couldn’t clear conversation history."
            }
        }
    }

    fun selectThemeMode(mode: ThemeMode) {
        current = current.copy(themeMode = mode)
        viewModelScope.launch {
            runCatching { update { it.copy(themeMode = mode) } }
        }
    }

    fun toggleThemeQuick(currentlyDark: Boolean) {
        selectThemeMode(if (currentlyDark) ThemeMode.LIGHT else ThemeMode.DARK)
    }

    fun setSaveHistory(enabled: Boolean) {
        current = current.copy(saveHistory = enabled)
        viewModelScope.launch {
            runCatching { update { it.copy(saveHistory = enabled) } }
        }
    }

    fun loadInstalledApps() {
        if (installedAppsLoading) return
        installedAppsLoading = true
        val app = getApplication<Application>()
        viewModelScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    val pm = app.packageManager
                    val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    val resolved = runCatching {
                        pm.queryIntentActivities(
                            launcherIntent,
                            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()),
                        )
                    }.getOrDefault(emptyList())
                    val byPkg = LinkedHashMap<String, InstalledAppEntry>()
                    for (info in resolved) {
                        val rawPkg = info.activityInfo?.packageName?.trim().orEmpty()
                        val pkg = ScreenSafety.normalizePackageName(rawPkg)
                        if (pkg.isEmpty() || pkg == ScreenSafety.normalizePackageName(app.packageName)) continue
                        if (ScreenSafety.isAlwaysBlockedPackage(pkg)) continue
                        if (pkg in byPkg) continue
                        val label = runCatching { info.loadLabel(pm)?.toString()?.trim() }.getOrNull()
                            ?.takeIf { it.isNotEmpty() } ?: rawPkg
                        byPkg[pkg] = InstalledAppEntry(label = label, packageName = pkg)
                    }
                    byPkg.values.sortedWith(
                        compareBy<InstalledAppEntry> { it.label.lowercase() }
                            .thenBy { it.packageName },
                    )
                }
                installedApps = loaded
            } finally {
                installedAppsLoading = false
            }
        }
    }

    fun setScreenAppOverride(packageName: String, override: ScreenAppOverride) {
        current = current.withScreenAppOverride(packageName, override)
        viewModelScope.launch {
            try {
                update { it.withScreenAppOverride(packageName, override) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                current = saved ?: current
                error = "Couldn’t update Screen Control app rules."
            }
        }
    }

    fun clearScreenAppOverrides() {
        current = current.copy(screenBlockedPackages = emptySet(), screenAllowedPackages = emptySet())
        viewModelScope.launch {
            try {
                update { it.copy(screenBlockedPackages = emptySet(), screenAllowedPackages = emptySet()) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                current = saved ?: current
                error = "Couldn’t reset Screen Control app rules."
            }
        }
    }

    fun countConversationsPrunedBy(days: Int?): Int =
        (history.size - HistoryCodec.prune(history, days).size).coerceAtLeast(0)

    fun setHistoryRetention(days: Int?) {
        error = null
        viewModelScope.launch {
            try {
                update { it.copy(historyRetentionDays = days) }
                current = current.copy(historyRetentionDays = days)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                current = saved ?: current
                error = "Couldn’t update history retention."
                return@launch
            }
            history = withContext(Dispatchers.IO) { historyStore.list(days) }
        }
    }

    fun selectBackend(backend: VoiceBackend) {
        if (current.voiceBackend == backend) return
        stopVoicePreview()
        voiceWarning = null
        modelsError = null
        discoveredModels = emptyList()
        current = current.copy(voiceBackend = backend)
        // Only auto-persist backend when persisted credentials already satisfy it; never persist
        // a backend backed solely by an unsaved draft key.
        val persistedReady = (saved ?: current).copy(voiceBackend = backend).isVoiceReady()
        if (persistedReady) {
            persistVoiceField { it.copy(voiceBackend = backend) }
        }
        if (current.isVoiceReady()) {
            refreshModels()
        }
    }

    fun saveApiKey(backend: VoiceBackend, rawKey: String) {
        val cleaned = rawKey.trim()
        if (cleaned.isBlank()) {
            removeApiKey(backend)
            return
        }
        stopVoicePreview()
        voiceWarning = null
        current = when (backend) {
            VoiceBackend.GEMINI -> current.copy(geminiKey = cleaned, googleOAuth = null)
            VoiceBackend.OPENAI -> current.copy(openAiKey = cleaned)
            VoiceBackend.XAI -> current.copy(xAiKey = cleaned)
            VoiceBackend.CUSTOM -> current.copy(customKey = cleaned)
        }.let { updated ->
            if (updated.copy(voiceBackend = backend).isVoiceReady()) updated.copy(voiceBackend = backend) else updated
        }
        viewModelScope.launch {
            try {
                update { base ->
                    val withKey = when (backend) {
                        VoiceBackend.GEMINI -> base.copy(geminiKey = cleaned, googleOAuth = null)
                        VoiceBackend.OPENAI -> base.copy(openAiKey = cleaned)
                        VoiceBackend.XAI -> base.copy(xAiKey = cleaned)
                        VoiceBackend.CUSTOM -> base.copy(customKey = cleaned)
                    }
                    val next = if (withKey.copy(voiceBackend = backend).isVoiceReady()) {
                        withKey.copy(voiceBackend = backend)
                    } else {
                        withKey
                    }
                    next.copy(onboardingDone = base.onboardingDone || next.isVoiceReady())
                }
                refreshModels()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                voiceWarning = "Couldn’t save API key. Tap Save to retry."
            }
        }
    }

    fun removeApiKey(backend: VoiceBackend) {
        stopVoicePreview()
        voiceWarning = null
        current = when (backend) {
            VoiceBackend.GEMINI -> current.copy(geminiKey = "")
            VoiceBackend.OPENAI -> current.copy(openAiKey = "")
            VoiceBackend.XAI -> current.copy(xAiKey = "")
            VoiceBackend.CUSTOM -> current.copy(customKey = "")
        }
        if (!current.isVoiceReady()) {
            discoveredModels = emptyList()
            modelsError = null
        }
        viewModelScope.launch {
            try {
                update { base ->
                    when (backend) {
                        VoiceBackend.GEMINI -> base.copy(geminiKey = "")
                        VoiceBackend.OPENAI -> base.copy(openAiKey = "")
                        VoiceBackend.XAI -> base.copy(xAiKey = "")
                        VoiceBackend.CUSTOM -> base.copy(customKey = "")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                voiceWarning = "Couldn’t remove API key. Tap Save to retry."
            }
        }
    }

    fun discardUnsaved() {
        stopVoicePreview()
        // Wait for any in-flight autosave (e.g. tapping Done right before Back) so saved is current.
        viewModelScope.launch {
            writes.withLock {
                val persisted = saved
                if (persisted != null) {
                    val backendChanged = current.voiceBackend != persisted.voiceBackend
                    current = persisted
                    if (backendChanged) {
                        discoveredModels = emptyList()
                        modelsError = null
                        if (persisted.isVoiceReady()) refreshModels()
                    }
                }
                error = null
                voiceWarning = null
            }
        }
    }

    fun selectModel(modelId: String) {
        stopVoicePreview()
        val backend = current.voiceBackend
        current = when (backend) {
            VoiceBackend.OPENAI -> current.copy(openAiModel = modelId)
            VoiceBackend.XAI -> current.copy(xAiModel = modelId)
            VoiceBackend.GEMINI, VoiceBackend.CUSTOM -> current.copy(model = modelId)
        }
        // Persist only the chosen model field so unrelated unsaved draft edits aren't committed implicitly.
        if (saved != null) {
            viewModelScope.launch {
                runCatching {
                    update { base ->
                        when (backend) {
                            VoiceBackend.OPENAI -> base.copy(openAiModel = modelId)
                            VoiceBackend.XAI -> base.copy(xAiModel = modelId)
                            VoiceBackend.GEMINI, VoiceBackend.CUSTOM -> base.copy(model = modelId)
                        }
                    }
                }
            }
        }
    }

    fun selectGeminiVoice(voice: String) {
        stopVoicePreview()
        val cleaned = voice.trim()
        current = current.copy(geminiVoice = cleaned)
        persistVoiceField { it.copy(geminiVoice = cleaned) }
    }

    fun selectGeminiLanguage(code: String) {
        stopVoicePreview()
        val cleaned = code.trim()
        current = current.copy(geminiLanguageCode = cleaned)
        persistVoiceField { it.copy(geminiLanguageCode = cleaned) }
    }

    fun setGeminiAffectiveDialog(enabled: Boolean) {
        stopVoicePreview()
        current = current.copy(geminiAffectiveDialog = enabled)
        persistVoiceField { it.copy(geminiAffectiveDialog = enabled) }
    }

    fun selectOpenAiVoice(voice: String) {
        stopVoicePreview()
        val cleaned = voice.trim()
        current = current.copy(openAiVoice = cleaned)
        persistVoiceField { it.copy(openAiVoice = cleaned) }
    }

    fun selectOpenAiSpeed(speed: Float) {
        stopVoicePreview()
        val clamped = speed.coerceIn(0.25f, 1.5f)
        current = current.copy(openAiSpeed = clamped)
        persistVoiceField { it.copy(openAiSpeed = clamped) }
    }

    fun selectXaiVoice(voice: String) {
        stopVoicePreview()
        val cleaned = voice.trim()
        current = current.copy(xAiVoice = cleaned)
        persistVoiceField { it.copy(xAiVoice = cleaned) }
    }

    fun selectVoiceGender(gender: VoiceGender) {
        stopVoicePreview()
        val cfg = current
        val backend = cfg.voiceBackend
        val allVoices = when (backend) {
            VoiceBackend.GEMINI -> discoveredGeminiVoices.ifEmpty { ModelCatalog.GEMINI_DEFAULT_VOICES }
            VoiceBackend.CUSTOM -> ModelCatalog.GEMINI_DEFAULT_VOICES
            VoiceBackend.OPENAI -> ModelCatalog.OPENAI_VOICES
            VoiceBackend.XAI -> ModelCatalog.XAI_VOICES
        }
        val filtered = ModelCatalog.filterVoices(allVoices, gender)
        val activeVoice = when (backend) {
            VoiceBackend.GEMINI, VoiceBackend.CUSTOM -> cfg.geminiVoice
            VoiceBackend.OPENAI -> cfg.openAiVoice
            VoiceBackend.XAI -> cfg.xAiVoice
        }
        val needsSwitch = gender != VoiceGender.ALL &&
            (activeVoice.isBlank() || filtered.none { it.id.equals(activeVoice, ignoreCase = true) })
        val nextVoice = if (needsSwitch) filtered.firstOrNull()?.id else null

        current = when {
            nextVoice == null -> cfg.copy(voiceGender = gender)
            backend == VoiceBackend.OPENAI -> cfg.copy(voiceGender = gender, openAiVoice = nextVoice)
            backend == VoiceBackend.XAI -> cfg.copy(voiceGender = gender, xAiVoice = nextVoice)
            else -> cfg.copy(voiceGender = gender, geminiVoice = nextVoice)
        }
        persistVoiceField { base ->
            when {
                nextVoice == null -> base.copy(voiceGender = gender)
                backend == VoiceBackend.OPENAI -> base.copy(voiceGender = gender, openAiVoice = nextVoice)
                backend == VoiceBackend.XAI -> base.copy(voiceGender = gender, xAiVoice = nextVoice)
                else -> base.copy(voiceGender = gender, geminiVoice = nextVoice)
            }
        }
    }

    fun toggleVoicePreview(voiceLabel: String) {
        if (voicePreviewJob?.isActive == true) {
            stopVoicePreview()
            return
        }
        if (LiveSessionManager.isActive) {
            voiceWarning = "End the active call to preview a voice."
            return
        }
        val snapshot = current
        if (!snapshot.isVoiceReady()) return
        voiceWarning = null
        val myToken = ++voicePreviewToken
        val app = getApplication<Application>()
        voicePreviewJob = viewModelScope.launch {
            voicePreviewState = VoicePreviewState.CONNECTING
            try {
                val provider = LiveSessionManager.buildProvider(snapshot, store)
                VoicePreviewPlayer(app).play(provider, voiceLabel) { state ->
                    viewModelScope.launch {
                        if (voicePreviewToken == myToken) voicePreviewState = state
                    }
                }
            } catch (_: TimeoutCancellationException) {
                if (voicePreviewToken == myToken) voiceWarning = "Voice preview timed out."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (voicePreviewToken == myToken) {
                    voiceWarning = e.message?.take(200) ?: "Could not preview voice."
                }
            } finally {
                if (voicePreviewToken == myToken) {
                    voicePreviewState = null
                    voicePreviewJob = null
                }
            }
        }
    }

    fun stopVoicePreview() {
        voicePreviewToken++
        voicePreviewJob?.cancel()
        voicePreviewJob = null
        voicePreviewState = null
    }

    override fun onCleared() {
        stopVoicePreview()
        super.onCleared()
    }

    private fun persistVoiceField(transform: (Settings) -> Settings) {
        if (saved == null) return
        voiceWarning = null
        viewModelScope.launch {
            try {
                update(transform)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                voiceWarning = "Couldn’t save voice setting. Tap Save to retry."
            }
        }
    }

    fun cancelVoiceAuth() {
        voiceAuthJob?.cancel()
        voiceAuthJob = null
    }

    fun signInGoogle(openBrowser: (String) -> Unit) {
        if (voiceBusy) return
        val clientId = current.effectiveGoogleClientId()
        if (clientId.isBlank()) {
            voiceWarning = "Enter a Google OAuth Client ID (from Google Cloud Console → Desktop app) to use Google sign-in."
            return
        }
        val config = VoiceOAuth.googleConfig(clientId, current.effectiveGoogleClientSecret())
        val clientIdInput = current.googleClientId.trim()
        val clientSecretInput = current.googleClientSecret.trim()
        val projectIdInput = current.googleProjectId.trim()
        startVoiceOAuth(config, openBrowser) { tokens ->
            update { base ->
                base.copy(
                    voiceBackend = VoiceBackend.GEMINI,
                    googleOAuth = tokens,
                    googleClientId = clientIdInput,
                    googleClientSecret = clientSecretInput,
                    googleProjectId = projectIdInput,
                    onboardingDone = base.onboardingDone || true,
                )
            }
            current = current.copy(
                voiceBackend = VoiceBackend.GEMINI,
                googleOAuth = tokens,
                googleClientId = clientIdInput,
                googleClientSecret = clientSecretInput,
                googleProjectId = projectIdInput,
            )
        }
    }

    private fun startVoiceOAuth(
        config: VoiceOAuth.Config,
        openBrowser: (String) -> Unit,
        persist: suspend (dev.realassistant.runtime.OAuthTokens) -> Unit,
    ) {
        voiceBusy = true
        voiceWarning = null
        voiceAuthJob = viewModelScope.launch {
            val app = getApplication<Application>()
            var serviceStarted = false
            try {
                VoiceOAuth.beginSignIn(config).use { flow ->
                    OAuthSignInService.start(app)
                    serviceStarted = true
                    voiceApprovalUrl = flow.authorizeUrl
                    try {
                        openBrowser(flow.authorizeUrl)
                    } catch (_: Exception) {
                        voiceWarning = "Could not open a browser for ${config.providerName} sign-in."
                        return@launch
                    }
                    voiceWaitingForBrowser = true
                    flow.complete { tokens -> persist(tokens) }
                }
                refreshModels()
            } catch (_: TimeoutCancellationException) {
                voiceWarning = "${config.providerName} sign-in timed out. Please try again."
            } catch (e: CancellationException) {
                throw e
            } catch (e: VoiceOAuth.SignInDenied) {
                voiceWarning = e.message
            } catch (e: Exception) {
                voiceWarning = e.message ?: "${config.providerName} sign-in failed."
            } finally {
                if (serviceStarted) OAuthSignInService.stop(app)
                voiceWaitingForBrowser = false
                voiceApprovalUrl = null
                voiceBusy = false
                voiceAuthJob = null
            }
        }
    }

    fun signOutGoogle() {
        stopVoicePreview()
        viewModelScope.launch {
            runCatching {
                update { it.copy(googleOAuth = null) }
                current = current.copy(googleOAuth = null)
                if (current.geminiKey.isBlank()) discoveredModels = emptyList()
            }
        }
    }

    fun refreshModels() {
        val snapshot = current
        if (snapshot.voiceBackend == VoiceBackend.CUSTOM || !snapshot.isVoiceReady()) {
            discoveredModels = emptyList()
            modelsError = null
            return
        }
        modelDiscoveryJob?.cancel()
        val myToken = ++modelDiscoveryToken
        modelDiscoveryJob = viewModelScope.launch {
            modelsLoading = true
            modelsError = null
            try {
                val found = when (snapshot.voiceBackend) {
                    VoiceBackend.GEMINI -> {
                        if (snapshot.googleOAuth != null) {
                            val fresh = VoiceOAuth.ensureFreshGoogle(store)
                            val latest = withContext(Dispatchers.IO) { store.read() }
                            saved = latest
                            current = current.copy(googleOAuth = latest.googleOAuth)
                            ModelCatalog.discoverGeminiLive(
                                bearerToken = fresh.accessToken,
                                userProject = snapshot.effectiveGoogleProjectId(),
                            )
                        } else {
                            ModelCatalog.discoverGeminiLive(apiKey = snapshot.geminiKey)
                        }
                    }
                    VoiceBackend.OPENAI -> ModelCatalog.discoverOpenAiRealtime(snapshot.openAiKey)
                    VoiceBackend.XAI -> ModelCatalog.discoverXaiVoice(snapshot.xAiKey)
                    VoiceBackend.CUSTOM -> emptyList()
                }
                if (myToken != modelDiscoveryToken || current.voiceBackend != snapshot.voiceBackend) return@launch
                discoveredModels = found
                if (snapshot.voiceBackend == VoiceBackend.GEMINI) refreshGeminiVoices()
                // Never overwrite a non-blank manual model ID or implicitly save unrelated draft edits.
                if (found.isNotEmpty()) {
                    val activeId = when (snapshot.voiceBackend) {
                        VoiceBackend.OPENAI -> current.openAiModel
                        VoiceBackend.XAI -> current.xAiModel
                        VoiceBackend.GEMINI, VoiceBackend.CUSTOM -> current.model
                    }
                    if (activeId.isBlank()) {
                        val picked = found.first().id
                        current = when (snapshot.voiceBackend) {
                            VoiceBackend.OPENAI -> current.copy(openAiModel = picked)
                            VoiceBackend.XAI -> current.copy(xAiModel = picked)
                            VoiceBackend.GEMINI, VoiceBackend.CUSTOM -> current.copy(model = picked)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (myToken == modelDiscoveryToken && current.voiceBackend == snapshot.voiceBackend) {
                    modelsError = e.message ?: "Couldn’t load available models."
                }
            } finally {
                if (myToken == modelDiscoveryToken) modelsLoading = false
            }
        }
    }

    fun refreshGeminiVoices() {
        val snapshot = current
        voiceDiscoveryJob?.cancel()
        val myToken = ++voiceDiscoveryToken
        if (snapshot.voiceBackend != VoiceBackend.GEMINI || !snapshot.isVoiceReady()) {
            voicesLoading = false
            discoveredGeminiVoices = ModelCatalog.GEMINI_DEFAULT_VOICES
            return
        }
        val expectedCreds = Triple(
            snapshot.geminiKey,
            snapshot.googleOAuth?.accountLabel,
            snapshot.effectiveGoogleProjectId(),
        )
        voiceDiscoveryJob = viewModelScope.launch {
            voicesLoading = true
            try {
                val found = if (snapshot.googleOAuth != null) {
                    val fresh = VoiceOAuth.ensureFreshGoogle(store)
                    ModelCatalog.discoverGeminiVoices(
                        bearerToken = fresh.accessToken,
                        userProject = snapshot.effectiveGoogleProjectId(),
                    )
                } else {
                    ModelCatalog.discoverGeminiVoices(apiKey = snapshot.geminiKey)
                }
                val liveCreds = Triple(
                    current.geminiKey,
                    current.googleOAuth?.accountLabel,
                    current.effectiveGoogleProjectId(),
                )
                if (
                    voiceDiscoveryToken == myToken &&
                    current.voiceBackend == VoiceBackend.GEMINI &&
                    liveCreds == expectedCreds &&
                    found.isNotEmpty()
                ) {
                    discoveredGeminiVoices = found
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fall back silently to the built-in official Gemini Live prebuilt voice list.
            } finally {
                if (voiceDiscoveryToken == myToken) voicesLoading = false
            }
        }
    }

    private fun refreshGenericHostLabels(hosts: List<T3Host>) {
        val generic = hosts.filter { it.name == "T3 Code" || it.name.startsWith("T3 Code ") }
        if (generic.isEmpty()) return
        viewModelScope.launch {
            for (host in generic) {
                val label = runCatching { T3Pairing.fetchEnvironmentLabel(host.endpoint) }.getOrNull()
                    ?.trim()?.takeIf { it.isNotBlank() && !it.equals(host.name, ignoreCase = true) }
                    ?: continue
                runCatching {
                    update { cfg ->
                        val currentHost = cfg.hosts.firstOrNull { it.endpoint == host.endpoint } ?: return@update cfg
                        if (currentHost.name != host.name) return@update cfg
                        val others = cfg.hosts.filter { it.endpoint != host.endpoint }
                        val resolved = cfg.copy(hosts = others)
                            .pairingTargetWithSuggestedLabel(label, host.endpoint.toString()).first
                        cfg.copy(hosts = cfg.hosts.map {
                            if (it.endpoint == host.endpoint) it.copy(name = resolved) else it
                        })
                    }
                }
            }
        }
    }

    // --- T3 host management ---

    fun openPairForm() {
        pairUrl = ""
        pairUseCode = false
        hostWarning = null
        addingHost = true
    }

    fun closePairForm() {
        addingHost = false
        pairUseCode = false
        hostWarning = null
    }

    private fun validateNewHostUrl(url: String): HttpUrl? {
        hostWarning = null
        return try {
            saved?.pairingTarget("", url)?.second
        } catch (e: IllegalArgumentException) {
            hostWarning = e.message ?: "Check the T3 connection link."
            null
        }
    }

    fun cancelAuth() {
        authJob?.cancel()
        authJob = null
    }

    fun signInWithBrowser(url: String, openBrowser: (String) -> Unit) {
        if (hostBusy) return
        val endpoint = validateNewHostUrl(url) ?: return
        hostBusy = true
        hostWarning = null
        authJob = viewModelScope.launch {
            var saveFailed = false
            var serviceStarted = false
            val app = getApplication<Application>()
            try {
                val discoveredLabel = T3Pairing.fetchEnvironmentLabel(endpoint)
                T3Pairing.beginBrowserSignIn(endpoint).use { flow ->
                    OAuthSignInService.start(app)
                    serviceStarted = true
                    hostApprovalUrl = flow.authorizeUrl
                    try {
                        openBrowser(flow.authorizeUrl)
                    } catch (_: Exception) {
                        hostWarning = "Could not open a browser for T3 sign-in."
                        return@launch
                    }
                    waitingForBrowser = true
                    flow.complete { token ->
                        try {
                            update { base ->
                                val resolvedName = base.pairingTargetWithSuggestedLabel(
                                    discoveredLabel,
                                    endpoint.toString(),
                                ).first
                                base.copy(hosts = base.hosts + T3Host(resolvedName, endpoint.toString(), token))
                            }
                            closePairForm()
                        } catch (e: Exception) {
                            saveFailed = true
                            throw e
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                hostWarning = "Browser sign-in timed out. Please try again."
            } catch (e: CancellationException) {
                throw e
            } catch (_: T3Pairing.BrowserSignInDenied) {
                hostWarning = "Access wasn’t granted in T3."
            } catch (e: Exception) {
                hostWarning = if (saveFailed) {
                    "Couldn’t save this connection. Please try again."
                } else {
                    e.message ?: "Sign-in failed. Check that T3 Connect is online and try again."
                }
            } finally {
                if (serviceStarted) OAuthSignInService.stop(app)
                waitingForBrowser = false
                hostApprovalUrl = null
                hostBusy = false
                authJob = null
            }
        }
    }

    fun reconnectHost(host: T3Host, openBrowser: (String) -> Unit) {
        if (hostBusy) return
        hostBusy = true
        reconnectingHost = host
        hostWarning = null
        authJob = viewModelScope.launch {
            var saveFailed = false
            var serviceStarted = false
            val app = getApplication<Application>()
            try {
                T3Pairing.beginBrowserSignIn(host.endpoint).use { flow ->
                    OAuthSignInService.start(app)
                    serviceStarted = true
                    hostApprovalUrl = flow.authorizeUrl
                    try {
                        openBrowser(flow.authorizeUrl)
                    } catch (_: Exception) {
                        hostWarning = "Could not open a browser for T3 sign-in."
                        return@launch
                    }
                    waitingForBrowser = true
                    flow.complete { token ->
                        val replacement = host.copy(token = token)
                        try {
                            update { cfg ->
                                cfg.copy(hosts = cfg.hosts.map { if (it.endpoint == host.endpoint) replacement else it })
                            }
                            RemoteThreads.clearAuthRequiredEndpoint(host.endpoint.toString())
                        } catch (e: Exception) {
                            saveFailed = true
                            throw e
                        }
                        val guidance = revoke(host)
                        if (guidance.isNotEmpty()) {
                            hostWarning = "Reconnected to ${host.name}, but the previous session is still active. $guidance"
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                hostWarning = "Reconnect timed out. Please try again."
            } catch (e: CancellationException) {
                throw e
            } catch (_: T3Pairing.BrowserSignInDenied) {
                hostWarning = "Access wasn’t granted in T3."
            } catch (e: Exception) {
                hostWarning = if (saveFailed) {
                    "Couldn’t save the renewed connection. Please try again."
                } else {
                    e.message ?: "Reconnect failed. Check that T3 Connect is online."
                }
            } finally {
                if (serviceStarted) OAuthSignInService.stop(app)
                waitingForBrowser = false
                hostApprovalUrl = null
                reconnectingHost = null
                hostBusy = false
                authJob = null
            }
        }
    }

    fun renameHost(host: T3Host, newName: String) {
        if (hostBusy) return
        val trimmed = newName.trim()
        try {
            T3Host.validateName(trimmed)
            val others = saved?.hosts.orEmpty().filter { it.endpoint != host.endpoint }
            require(others.none { it.name.equals(trimmed, ignoreCase = true) }) { "That name is already used." }
        } catch (e: IllegalArgumentException) {
            hostWarning = e.message ?: "Choose a valid name."
            return
        }
        hostWarning = null
        viewModelScope.launch {
            runCatching {
                update { cfg ->
                    cfg.copy(hosts = cfg.hosts.map { if (it.endpoint == host.endpoint) it.copy(name = trimmed) else it })
                }
            }.onFailure { hostWarning = "Couldn’t rename that connection." }
        }
    }

    fun pair(url: String, code: String) {
        if (hostBusy) return
        val endpoint = validateNewHostUrl(url) ?: return
        if (code.isBlank()) {
            hostWarning = "Enter a one-time pairing code."
            return
        }
        hostBusy = true
        authJob = viewModelScope.launch {
            try {
                val discoveredLabel = T3Pairing.fetchEnvironmentLabel(endpoint)
                val token = T3Pairing.pair(endpoint, code.trim())
                withContext(NonCancellable) {
                    var fallbackHost: T3Host? = null
                    try {
                        update { base ->
                            val resolvedName = base.pairingTargetWithSuggestedLabel(
                                discoveredLabel,
                                endpoint.toString(),
                            ).first
                            val host = T3Host(resolvedName, endpoint.toString(), token)
                            fallbackHost = host
                            base.copy(hosts = base.hosts + host)
                        }
                        closePairForm()
                    } catch (_: Exception) {
                        val toRevoke = fallbackHost ?: T3Host("T3", endpoint.toString(), token)
                        hostWarning = "Couldn’t save this connection. " + revoke(toRevoke)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                hostWarning = e.message ?: "Check the pairing code."
            } catch (e: Exception) {
                hostWarning = e.message ?: "Pairing failed. Check that T3 Connect is online and try a fresh code."
            } finally {
                hostBusy = false
                authJob = null
            }
        }
    }

    fun disconnect(host: T3Host) {
        if (hostBusy) return
        hostBusy = true
        hostWarning = null
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    update { it.copy(hosts = it.hosts - host) }
                    RemoteThreads.clearAuthRequiredEndpoint(host.endpoint.toString())
                    val guidance = revoke(host)
                    if (guidance.isNotEmpty()) hostWarning = "Removed from this phone. $guidance"
                }
            } catch (_: Exception) {
                hostWarning = "Couldn’t remove the connection. Please retry."
            } finally {
                hostBusy = false
            }
        }
    }

    private suspend fun revoke(host: T3Host): String = try {
        T3Pairing.revoke(host.endpoint, host.token)
        ""
    } catch (_: Exception) {
        "Revoke this session on ${host.name} in T3 Code → Sharing & access."
    }
}

private enum class MainRoute { HOME, LIVE, REPLAY, SETTINGS }

class MainActivity : ComponentActivity() {
    private val draft by viewModels<PreferencesDraft>()
    private val roles by lazy { getSystemService(RoleManager::class.java)!! }
    private var saving by mutableStateOf(false)
    private var isAssistant by mutableStateOf(false)
    private var screenControlEnabled by mutableStateOf(false)
    private var hasMic by mutableStateOf(false)
    private var micPermanentlyDenied by mutableStateOf(false)
    private var route by mutableStateOf(MainRoute.HOME)
    private var selectedReplay by mutableStateOf<ConversationRecord?>(null)
    private var pendingUndoRecord by mutableStateOf<ConversationRecord?>(null)
    private var startLiveAfterMic by mutableStateOf(false)
    private var askedNotifications by mutableStateOf(false)

    private val notificationRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val micRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasMic = granted
        if (granted) {
            micPermanentlyDenied = false
            if (startLiveAfterMic) {
                startLiveAfterMic = false
                launchLiveSession()
            }
        } else {
            micPermanentlyDenied = !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            if (startLiveAfterMic) {
                startLiveAfterMic = false
                LiveSessionManager.setBlockedState(LivePhase.NEEDS_MIC, "Microphone access is required to talk.")
                route = MainRoute.LIVE
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val restoredRoute = savedInstanceState?.getString(STATE_ROUTE)
            ?.let { runCatching { MainRoute.valueOf(it) }.getOrNull() }
        if (restoredRoute != null) {
            route = restoredRoute
        } else {
            applyRouteFromIntent(intent)
        }
        setContent {
            val isDark = resolveDarkTheme(draft.current.themeMode)
            LaunchedEffect(isDark) {
                val style = if (isDark) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            LaunchedEffect(LiveSessionManager.historyVersion) {
                draft.reloadHistory()
            }
            LaunchedEffect(LiveSessionManager.isActive) {
                if (LiveSessionManager.isActive) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            AssistantTheme(themeMode = draft.current.themeMode) {
                val openBrowser: (String) -> Unit = { url ->
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
                val showOnboardingWizard = draft.saved != null && draft.showOnboarding && route == MainRoute.HOME
                BackHandler(enabled = route != MainRoute.HOME && !showOnboardingWizard) {
                    val wasSettings = route == MainRoute.SETTINGS
                    route = MainRoute.HOME
                    if (wasSettings) draft.discardUnsaved()
                }
                if (showOnboardingWizard) {
                    SetupWizard(
                        draft = draft,
                        saving = saving,
                        hasMic = hasMic,
                        isAssistant = isAssistant,
                        saveVoice = { onSaved -> applySettings(talk = false, onSaved = onSaved) },
                        requestMic = { micRequest.launch(Manifest.permission.RECORD_AUDIO) },
                        chooseAssistant = ::chooseAssistant,
                        openBrowser = openBrowser,
                        startTalking = {
                            applySettings(talk = true, markOnboardingDone = true) {
                                draft.showOnboarding = false
                            }
                        },
                    )
                } else {
                    val foldable = rememberFoldableState()
                    val activeModel = when (draft.current.voiceBackend) {
                        VoiceBackend.OPENAI -> draft.current.openAiModel
                        VoiceBackend.XAI -> draft.current.xAiModel
                        VoiceBackend.GEMINI, VoiceBackend.CUSTOM -> draft.current.model
                    }
                    when (route) {
                        MainRoute.HOME -> HomeHistoryScreen(
                            records = draft.history,
                            voiceReady = draft.current.isVoiceReady(),
                            modelLabel = activeModel,
                            liveActive = LiveSessionManager.isActive,
                            selectedReplay = selectedReplay,
                            pendingUndoRecord = pendingUndoRecord,
                            onConsumePendingUndo = { pendingUndoRecord = null },
                            onStartOrResumeLive = {
                                if (LiveSessionManager.isActive) {
                                    route = MainRoute.LIVE
                                } else if (!draft.current.isVoiceReady()) {
                                    draft.reopenOnboarding()
                                } else {
                                    launchLiveSession()
                                }
                            },
                            onOpenSettings = { route = MainRoute.SETTINGS },
                            onToggleThemeQuick = { draft.toggleThemeQuick(isDark) },
                            onOpenReplay = { rec ->
                                selectedReplay = rec
                                if (foldable.posture == Posture.ONE_PANE) {
                                    route = MainRoute.REPLAY
                                }
                            },
                            onDeleteRecord = { rec ->
                                draft.deleteHistoryRecord(rec)
                                if (selectedReplay?.id == rec.id) selectedReplay = null
                            },
                            onRestoreRecord = { rec -> draft.restoreHistoryRecord(rec) },
                        )
                        MainRoute.LIVE -> LiveSessionScreen(
                            phase = LiveSessionManager.phase,
                            status = LiveSessionManager.status,
                            statusSubtitle = LiveSessionManager.statusSubtitle,
                            muted = LiveSessionManager.muted,
                            speaking = LiveSessionManager.speaking,
                            audioEnergy = LiveSessionManager.audioEnergy,
                            elapsedSec = LiveSessionManager.elapsedSec,
                            modelLabel = LiveSessionManager.modelLabel.ifBlank { activeModel },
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
                            onBack = { route = MainRoute.HOME },
                            onToggleMute = LiveSessionManager::toggleMute,
                            onEnd = { LiveSessionManager.stop(this@MainActivity) },
                            onRetry = ::launchLiveSession,
                            onRequestMic = ::requestMicOrPermissions,
                            onOpenSettings = { route = MainRoute.SETTINGS },
                        )
                        MainRoute.REPLAY -> {
                            val rec = selectedReplay
                            if (rec == null) {
                                route = MainRoute.HOME
                            } else {
                                ReplayScreen(
                                    record = rec,
                                    onBack = { route = MainRoute.HOME },
                                    onDelete = {
                                        draft.deleteHistoryRecord(rec)
                                        selectedReplay = null
                                        pendingUndoRecord = rec
                                        route = MainRoute.HOME
                                    },
                                )
                            }
                        }
                        MainRoute.SETTINGS -> SettingsScreen(
                            draft = draft,
                            saving = saving,
                            save = { applySettings(talk = false) },
                            onBack = {
                                route = MainRoute.HOME
                                draft.discardUnsaved()
                            },
                            isAssistant = isAssistant,
                            chooseAssistant = ::chooseAssistant,
                            screenControlEnabled = screenControlEnabled,
                            openAccessibilitySettings = ::openAccessibilitySettings,
                            openBrowser = openBrowser,
                            historyCount = draft.history.size,
                            onClearHistory = {
                                draft.clearHistory()
                                selectedReplay = null
                                message("History cleared.")
                            },
                        )
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_ROUTE, route.name)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyRouteFromIntent(intent)
    }

    private fun applyRouteFromIntent(intent: Intent?) {
        val requested = intent?.getStringExtra(EXTRA_ROUTE) ?: return
        intent.removeExtra(EXTRA_ROUTE)
        val target = when (requested) {
            "settings" -> MainRoute.SETTINGS
            "live" -> MainRoute.LIVE
            "home" -> MainRoute.HOME
            else -> return
        }
        if (route == MainRoute.SETTINGS && target != MainRoute.SETTINGS) {
            draft.discardUnsaved()
        }
        route = target
        draft.showOnboarding = false
    }

    override fun onResume() {
        super.onResume()
        isAssistant = roles.isRoleHeld(RoleManager.ROLE_ASSISTANT)
        screenControlEnabled = AssistantAccessibilityService.isRunning
        hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        draft.reloadHistory()
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Exception) {
            message("Open Android Settings → Accessibility → Real Assistant Screen Control.")
        }
    }

    private fun launchLiveSession() {
        route = MainRoute.LIVE
        if (getSystemService(KeyguardManager::class.java)!!.isDeviceLocked) {
            LiveSessionManager.setBlockedState(LivePhase.LOCKED, "Unlock your phone to talk.")
            return
        }
        if (!draft.current.isVoiceReady()) {
            LiveSessionManager.setBlockedState(LivePhase.NEEDS_SETUP, "Finish voice setup to start talking.")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            startLiveAfterMic = true
            micRequest.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (
            !askedNotifications &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askedNotifications = true
            notificationRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        LiveSessionManager.start(this)
    }

    private fun requestMicOrPermissions() {
        if (micPermanentlyDenied) {
            startActivity(
                Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.fromParts("package", packageName, null)),
            )
        } else {
            startLiveAfterMic = true
            micRequest.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun chooseAssistant() {
        // ROLE_ASSISTANT has requestable="false" on Android 15+, so createRequestRoleIntent
        // silently closes without showing a picker. Open Android's Digital assistant / Default apps settings directly.
        for (action in listOf(AndroidSettings.ACTION_VOICE_INPUT_SETTINGS, AndroidSettings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) {
            try {
                startActivity(Intent(action))
                return
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        message("Choose Real Assistant under Android Settings → Apps → Default apps.")
    }

    private fun applySettings(
        talk: Boolean,
        markOnboardingDone: Boolean = false,
        onSaved: (() -> Unit)? = null,
    ) {
        if (saving) return
        draft.error = null
        try {
            val settings = draft.current
            require(!talk || settings.isVoiceReady()) { "Finish voice setup before talking." }
            settings.validate()
        } catch (e: IllegalArgumentException) {
            draft.error = e.message ?: "Check your settings."
            return
        }
        saving = true
        lifecycleScope.launch {
            try {
                draft.saveVoice(markOnboardingDone = markOnboardingDone)
                onSaved?.invoke()
                if (talk) launchLiveSession()
                else if (onSaved == null) message("Saved.")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                draft.error = "Couldn’t save your settings. Please retry."
            } finally {
                saving = false
            }
        }
    }

    private fun message(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    companion object {
        const val EXTRA_ROUTE = "real_assistant_route"
        private const val STATE_ROUTE = "real_assistant_saved_route"
    }
}
