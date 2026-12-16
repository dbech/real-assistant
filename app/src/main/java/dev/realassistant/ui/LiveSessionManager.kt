package dev.realassistant.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.realassistant.device.ConfirmationOutcome
import dev.realassistant.device.DeviceTools
import dev.realassistant.device.ScreenConfirmationRequest
import dev.realassistant.mcp.RemoteThreads
import dev.realassistant.mcp.ToolCallOutcome
import dev.realassistant.runtime.ConversationRecord
import dev.realassistant.runtime.HistoryStore
import dev.realassistant.runtime.Settings
import dev.realassistant.runtime.SettingsStore
import dev.realassistant.runtime.TimelineItem
import dev.realassistant.runtime.ToolCallStatus
import dev.realassistant.runtime.ToolPresentation
import dev.realassistant.runtime.VoiceBackend
import dev.realassistant.voice.GeminiLive
import dev.realassistant.voice.OpenAiRealtime
import dev.realassistant.voice.VoiceOAuth
import dev.realassistant.voice.VoiceProvider
import dev.realassistant.voice.VoiceSession
import dev.realassistant.voice.VoiceSessionService
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class LivePhase { IDLE, ACTIVE, ENDED, NEEDS_SETUP, NEEDS_MIC, LOCKED, ERROR }

/**
 * App-scoped live voice session coordinator so the user can leave the Live screen to browse
 * History or Settings while a conversation keeps running, and so both MainActivity and
 * AssistantActivity (Android ASSIST trigger) share the same Floating Ink session & history store.
 */
object LiveSessionManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var sessionJob: Job? = null
    private var clockJob: Job? = null
    private var activeVoiceSession: VoiceSession? = null
    private var lastAppContext: Context? = null
    private var runToken = 0L
    private var confirmationDeferred: CompletableDeferred<ConfirmationOutcome>? = null

    var pendingConfirmation by mutableStateOf<ScreenConfirmationRequest?>(null)
        private set

    var phase by mutableStateOf(LivePhase.IDLE)
        private set
    var status by mutableStateOf("Listening")
        private set
    var statusSubtitle by mutableStateOf("Just talk")
        private set
    var muted by mutableStateOf(false)
        private set
    var speaking by mutableStateOf(false)
        private set
    var audioEnergy by mutableFloatStateOf(0f)
        private set
    var elapsedSec by mutableIntStateOf(0)
        private set
    var modelLabel by mutableStateOf("")
        private set
    var seed by mutableFloatStateOf(0.42f)
        private set
    var recordId by mutableStateOf("")
        private set
    var startedAtMs by mutableStateOf(0L)
        private set
    var historyVersion by mutableIntStateOf(0)
        private set
    var t3AuthVersion by mutableIntStateOf(0)
        private set

    init {
        RemoteThreads.onAuthStateChanged = {
            scope.launch { t3AuthVersion++ }
        }
    }

    val items = mutableStateListOf<TimelineItem>()

    val isActive: Boolean get() = phase == LivePhase.ACTIVE

    fun setBlockedState(nextPhase: LivePhase, message: String) {
        phase = nextPhase
        status = message
        statusSubtitle = ""
    }

    fun toggleMute() {
        setMuteState(!muted)
    }

    fun setMuteState(targetMuted: Boolean) {
        if (muted == targetMuted) return
        muted = targetMuted
        activeVoiceSession?.setMuted(muted)
        if (muted) {
            status = if (speaking) "Speaking" else "Muted"
            statusSubtitle = if (speaking) "Unmute to interrupt" else "Tap Mute to resume"
            audioEnergy = 0f
        } else if (phase == LivePhase.ACTIVE) {
            status = if (speaking) "Speaking" else "Listening"
            statusSubtitle = if (speaking) "Just talk to interrupt" else "Just talk"
        }
        lastAppContext?.let { ctx ->
            if (phase == LivePhase.ACTIVE) VoiceSessionService.update(ctx, status, muted)
        }
    }

    fun respondToConfirmation(request: ScreenConfirmationRequest, approved: Boolean) {
        if (pendingConfirmation !== request) return
        val deferred = confirmationDeferred
        confirmationDeferred = null
        pendingConfirmation = null
        lastAppContext?.let { VoiceSessionService.clearApprovalNeeded(it) }
        deferred?.complete(if (approved) ConfirmationOutcome.APPROVED else ConfirmationOutcome.DENIED)
    }

    private fun cancelPendingConfirmation() {
        val deferred = confirmationDeferred
        confirmationDeferred = null
        pendingConfirmation = null
        lastAppContext?.let { VoiceSessionService.clearApprovalNeeded(it) }
        deferred?.complete(ConfirmationOutcome.DENIED)
    }

    private suspend fun requestScreenConfirmation(request: ScreenConfirmationRequest): ConfirmationOutcome =
        withContext(Dispatchers.Main.immediate) {
            confirmationDeferred?.complete(ConfirmationOutcome.DENIED)
            val deferred = CompletableDeferred<ConfirmationOutcome>()
            confirmationDeferred = deferred
            pendingConfirmation = request
            lastAppContext?.let { ctx ->
                VoiceSessionService.notifyApprovalNeeded(
                    ctx,
                    "${request.action.replace('_', ' ')} \"${request.label}\" in ${request.packageName}",
                )
            }
            try {
                withTimeoutOrNull(45_000L) { deferred.await() } ?: ConfirmationOutcome.TIMED_OUT
            } finally {
                if (confirmationDeferred === deferred) {
                    confirmationDeferred = null
                    pendingConfirmation = null
                    lastAppContext?.let { VoiceSessionService.clearApprovalNeeded(it) }
                }
            }
        }

    fun start(context: Context) {
        val appContext = context.applicationContext
        lastAppContext = appContext
        val previous = sessionJob
        val token = ++runToken
        cancelPendingConfirmation()
        previous?.cancel()
        clockJob?.cancel()
        activeVoiceSession = null

        muted = false
        speaking = false
        audioEnergy = 0f
        elapsedSec = 0
        recordId = UUID.randomUUID().toString()
        startedAtMs = System.currentTimeMillis()
        seed = ((startedAtMs % 997L).toFloat() / 997f) * 3.0f + 0.17f
        items.clear()
        phase = LivePhase.ACTIVE
        status = "Connecting"
        statusSubtitle = "Opening voice link"

        VoiceSessionService.onSetMuted = { targetMuted -> scope.launch { setMuteState(targetMuted) } }
        VoiceSessionService.onStopSession = { scope.launch { stop(appContext) } }

        clockJob = scope.launch {
            while (isActive && runToken == token && phase == LivePhase.ACTIVE) {
                delay(1_000L)
                if (runToken == token && phase == LivePhase.ACTIVE) elapsedSec++
            }
        }

        sessionJob = scope.launch {
            previous?.join()
            if (runToken != token) return@launch
            try {
                val store = SettingsStore(appContext)
                val loaded = withContext(Dispatchers.IO) { store.read() }
                if (!loaded.isVoiceReady()) {
                    if (runToken == token) {
                        phase = LivePhase.NEEDS_SETUP
                        status = "Finish voice setup to start talking."
                        statusSubtitle = ""
                    }
                    return@launch
                }
                val promoted = VoiceSessionService.startAndAwaitForeground(appContext, status, muted)
                if (!promoted) {
                    if (runToken == token) {
                        phase = LivePhase.ERROR
                        status = "Couldn’t start microphone service."
                        statusSubtitle = "Open Real Assistant and tap Talk again"
                    }
                    return@launch
                }
                if (runToken != token) return@launch
                modelLabel = when (loaded.voiceBackend) {
                    VoiceBackend.OPENAI -> loaded.openAiModel
                    VoiceBackend.XAI -> loaded.xAiModel
                    VoiceBackend.GEMINI, VoiceBackend.CUSTOM -> loaded.model
                }
                val provider = buildProvider(loaded, store)
                val mcpCache = java.io.File(appContext.filesDir, "mcp_tools_cache.json")
                val outcome = RemoteThreads(loaded, cacheFile = mcpCache).use { remote ->
                    DeviceTools(appContext, ::requestScreenConfirmation).use { deviceTools ->
                        val allTools = remote.tools + deviceTools.tools
                        val callDetailed: suspend (String, org.json.JSONObject) -> ToolCallOutcome = { name, args ->
                            if (name.startsWith("device_")) deviceTools.callDetailed(name, args)
                            else remote.callDetailed(name, args)
                        }
                        val voice = VoiceSession(
                            context = appContext,
                            provider = provider,
                            tools = allTools,
                            callTool = { name, args -> callDetailed(name, args).response },
                            callToolDetailed = callDetailed,
                            isMuted = { muted },
                            onStatus = { nextStatus ->
                                scope.launch {
                                    if (runToken != token) return@launch
                                    speaking = nextStatus == "Speaking"
                                    if (muted && nextStatus == "Listening") {
                                        status = "Muted"
                                        statusSubtitle = "Tap Mute to resume"
                                    } else {
                                        status = nextStatus
                                        statusSubtitle = when (nextStatus) {
                                            "Listening" -> "Just talk"
                                            "Speaking" -> if (muted) "Unmute to interrupt" else "Just talk to interrupt"
                                            "Connecting" -> "Opening voice link"
                                            else -> "Running tool"
                                        }
                                    }
                                    VoiceSessionService.update(appContext, status, muted)
                                }
                            },
                            onTranscript = { isUser, text ->
                                scope.launch {
                                    if (runToken != token || text.isEmpty()) return@launch
                                    appendTranscript(isUser, text)
                                }
                            },
                            onMicLevel = { level ->
                                scope.launch {
                                    if (runToken != token) return@launch
                                    if (!speaking) audioEnergy = audioEnergy * 0.62f + level * 0.38f
                                }
                            },
                            onSpeakerLevel = { level ->
                                scope.launch {
                                    if (runToken != token) return@launch
                                    if (speaking) audioEnergy = audioEnergy * 0.55f + level * 0.45f
                                }
                            },
                            onToolStarted = { callId, name, args ->
                                scope.launch {
                                    if (runToken != token) return@launch
                                    val title = ToolPresentation.friendlyTitle(name, args, ToolCallStatus.RUNNING)
                                    status = title
                                    statusSubtitle = name
                                    VoiceSessionService.update(appContext, title, muted)
                                    items.add(
                                        TimelineItem.ToolExecution(
                                            callId = callId,
                                            name = name,
                                            title = title,
                                            isWrite = ToolPresentation.isWriteTool(name),
                                            modelArgsJson = args.toString(),
                                            status = ToolCallStatus.RUNNING,
                                        ),
                                    )
                                }
                            },
                            onToolFinished = { callId, name, args, appAdded, result, durationMs, isError ->
                                scope.launch {
                                    if (runToken != token) return@launch
                                    val nextStatus = if (isError) ToolCallStatus.FAILED else ToolCallStatus.SUCCEEDED
                                    val title = ToolPresentation.friendlyTitle(name, args, nextStatus)
                                    val errMsg = if (isError) result.optString("message").ifBlank { "Tool failed." } else null
                                    val idx = items.indexOfLast { it is TimelineItem.ToolExecution && it.callId == callId }
                                    val updated = TimelineItem.ToolExecution(
                                        id = if (idx >= 0) items[idx].id else UUID.randomUUID().toString(),
                                        timestampMs = if (idx >= 0) items[idx].timestampMs else System.currentTimeMillis(),
                                        callId = callId,
                                        name = name,
                                        title = title,
                                        isWrite = ToolPresentation.isWriteTool(name),
                                        modelArgsJson = args.toString(),
                                        appAddedArgsJson = appAdded.toString(),
                                        status = nextStatus,
                                        durationMs = durationMs,
                                        resultJson = result.toString(),
                                        errorMessage = errMsg,
                                    )
                                    if (idx >= 0) items[idx] = updated else items.add(updated)
                                }
                            },
                            onToolCancelled = { callId, name, durationMs ->
                                scope.launch {
                                    if (runToken != token) return@launch
                                    val idx = items.indexOfLast { it is TimelineItem.ToolExecution && it.callId == callId }
                                    if (idx >= 0) {
                                        val prev = items[idx] as TimelineItem.ToolExecution
                                        items[idx] = prev.copy(
                                            status = ToolCallStatus.CANCELLED,
                                            durationMs = durationMs,
                                            errorMessage = "Cancelled",
                                        )
                                    }
                                }
                            },
                            onInterrupted = {
                                scope.launch {
                                    if (runToken != token) return@launch
                                    speaking = false
                                    val lastIdx = items.lastIndex
                                    if (lastIdx >= 0 && items[lastIdx] is TimelineItem.AssistantSpeech) {
                                        val speech = items[lastIdx] as TimelineItem.AssistantSpeech
                                        items[lastIdx] = speech.copy(interrupted = true)
                                    }
                                    if (items.lastOrNull() !is TimelineItem.Interruption) {
                                        items.add(TimelineItem.Interruption(elapsedSec = elapsedSec))
                                    }
                                }
                            },
                            onTurnComplete = {
                                scope.launch {
                                    if (runToken != token) return@launch
                                    speaking = false
                                    audioEnergy = 0f
                                }
                            },
                        )
                        activeVoiceSession = voice
                        if (muted) voice.setMuted(true)
                        voice.run()
                    }
                }
                if (runToken == token) {
                    status = if (outcome == VoiceSession.EndReason.IDLE) "Ended after inactivity" else "Session ended"
                    statusSubtitle = ""
                    phase = LivePhase.ENDED
                }
            } catch (_: CancellationException) {
                ensureActive()
                if (runToken == token) {
                    status = "Session ended"
                    statusSubtitle = ""
                    phase = LivePhase.ENDED
                }
            } catch (error: Exception) {
                if (runToken == token) {
                    status = error.message?.take(240) ?: "Voice session failed."
                    statusSubtitle = "Tap Try again to retry"
                    phase = LivePhase.ERROR
                }
            } finally {
                if (runToken == token) {
                    cancelPendingConfirmation()
                    VoiceSessionService.clearApprovalNeeded(appContext)
                    activeVoiceSession = null
                    clockJob?.cancel()
                    speaking = false
                    audioEnergy = 0f
                    VoiceSessionService.stop(appContext)
                    if (phase == LivePhase.ACTIVE) phase = LivePhase.ENDED
                    val snapshot = buildRecordSnapshot()
                    if (snapshot != null) {
                        val saved = persistSnapshot(appContext, snapshot)
                        if (saved && runToken == token && phase == LivePhase.ENDED) {
                            statusSubtitle = "Saved to History"
                        }
                    }
                }
            }
        }
    }

    fun stop(context: Context) {
        val appContext = context.applicationContext
        val wasActive = phase == LivePhase.ACTIVE
        val snapshot = buildRecordSnapshot()
        val stopToken = ++runToken
        cancelPendingConfirmation()
        VoiceSessionService.clearApprovalNeeded(appContext)
        // Retain sessionJob reference so an immediate restart joins full audio teardown before starting.
        sessionJob?.cancel()
        clockJob?.cancel()
        clockJob = null
        activeVoiceSession = null
        speaking = false
        audioEnergy = 0f
        VoiceSessionService.stop(appContext)
        if (wasActive || snapshot != null) {
            status = "Session ended"
            statusSubtitle = ""
            phase = LivePhase.ENDED
            if (snapshot != null) {
                scope.launch {
                    val saved = persistSnapshot(appContext, snapshot)
                    if (saved && runToken == stopToken && phase == LivePhase.ENDED) {
                        statusSubtitle = "Saved to History"
                    }
                }
            }
        }
    }

    private fun buildRecordSnapshot(): ConversationRecord? {
        val snapshot = items.toList()
        if (snapshot.isEmpty()) return null
        return ConversationRecord(
            id = recordId.ifBlank { UUID.randomUUID().toString() },
            startedAtMs = startedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            durationSec = elapsedSec,
            title = ToolPresentation.deriveConversationTitle(snapshot),
            modelLabel = modelLabel,
            seed = seed,
            items = snapshot,
        )
    }

    private suspend fun persistSnapshot(
        appContext: Context,
        record: ConversationRecord,
    ): Boolean {
        val cfg = withContext(NonCancellable + Dispatchers.IO) {
            runCatching { SettingsStore(appContext).read() }.getOrNull()
        }
        if (cfg == null || !cfg.saveHistory) return false
        val saved = withContext(NonCancellable + Dispatchers.IO) {
            runCatching { HistoryStore(appContext).save(record, cfg.historyRetentionDays) }.isSuccess
        }
        if (saved) historyVersion++
        return saved
    }

    private fun appendTranscript(isUser: Boolean, text: String) {
        val last = items.lastOrNull()
        if (isUser) {
            if (last is TimelineItem.UserSpeech) {
                items[items.lastIndex] = last.copy(text = last.text + text)
            } else if (text.isNotBlank()) {
                items.add(TimelineItem.UserSpeech(text = text))
            }
        } else {
            if (last is TimelineItem.AssistantSpeech && !last.interrupted) {
                items[items.lastIndex] = last.copy(text = last.text + text)
            } else if (text.isNotBlank()) {
                items.add(TimelineItem.AssistantSpeech(text = text))
            }
        }
    }

    internal fun buildProvider(config: Settings, store: SettingsStore): VoiceProvider = when (config.voiceBackend) {
        VoiceBackend.GEMINI -> {
            if (config.googleOAuth != null) {
                GeminiLive(
                    model = config.model,
                    userProject = config.effectiveGoogleProjectId(),
                    voiceName = config.geminiVoice,
                    languageCode = config.geminiLanguageCode,
                    enableAffectiveDialog = config.geminiAffectiveDialog,
                ) {
                    VoiceOAuth.ensureFreshGoogle(store).accessToken
                }
            } else {
                GeminiLive(
                    apiKey = config.geminiKey,
                    model = config.model,
                    voiceName = config.geminiVoice,
                    languageCode = config.geminiLanguageCode,
                    enableAffectiveDialog = config.geminiAffectiveDialog,
                )
            }
        }
        VoiceBackend.OPENAI -> OpenAiRealtime(
            apiKey = config.openAiKey,
            model = config.openAiModel,
            voice = config.openAiVoice,
            speed = config.openAiSpeed,
        )
        VoiceBackend.XAI -> OpenAiRealtime.xai(
            apiKey = config.xAiKey,
            model = config.xAiModel,
            voice = config.xAiVoice,
        )
        VoiceBackend.CUSTOM -> GeminiLive(
            apiKey = config.customKey,
            model = config.model,
            endpoint = config.endpoint,
            voiceName = config.geminiVoice,
            languageCode = config.geminiLanguageCode,
            enableAffectiveDialog = config.geminiAffectiveDialog,
        )
    }
}
