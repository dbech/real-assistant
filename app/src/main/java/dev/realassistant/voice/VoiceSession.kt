package dev.realassistant.voice

import android.content.Context
import android.util.Log
import dev.realassistant.BuildConfig
import dev.realassistant.mcp.Tool
import dev.realassistant.mcp.ToolCallOutcome
import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Implement this to add another model. Return only after the model accepts the setup. */
fun interface VoiceProvider {
    val inputSampleRateHz: Int get() = 16_000
    suspend fun connect(tools: List<Tool>): VoiceConnection
}

/** Audio is signed 16-bit little-endian mono PCM. Send methods may run concurrently. */
interface VoiceConnection : Closeable {
    fun sendAudio(pcm16k: ByteArray)
    fun sendTextTurn(text: String) {
        throw UnsupportedOperationException("Text turns are not supported.")
    }
    fun reply(call: VoiceEvent.Call, result: JSONObject)
    fun notifyInterrupted(playedMs: Int) {}
    fun notifyTurnPlaybackFinished() {}
    fun notifyInputMuted() {}
    suspend fun receive(): VoiceEvent? // null on normal session end
}

sealed interface VoiceEvent {
    data class Audio(val pcm24k: ByteArray) : VoiceEvent
    data class Transcript(val isUser: Boolean, val text: String) : VoiceEvent
    data class Call(val id: String, val name: String, val arguments: JSONObject) : VoiceEvent
    data class Cancel(val id: String) : VoiceEvent
    data object Interrupted : VoiceEvent
    data object TurnComplete : VoiceEvent
    data object Idle : VoiceEvent
}

/** One foreground invocation. Cancelling run() also cancels the mic, playback and pending tools. */
class VoiceSession internal constructor(
    private val audio: VoiceAudio,
    private val provider: VoiceProvider,
    private val tools: List<Tool>,
    private val callTool: suspend (String, JSONObject) -> JSONObject,
    private val onStatus: (String) -> Unit,
    private val onTranscript: (isUser: Boolean, text: String) -> Unit,
    private val onMicLevel: (Float) -> Unit = {},
    private val onSpeakerLevel: (Float) -> Unit = {},
    private val isMuted: () -> Boolean = { false },
    private val callToolDetailed: (suspend (String, JSONObject) -> ToolCallOutcome)? = null,
    private val onToolStarted: (callId: String, name: String, arguments: JSONObject) -> Unit = { _, _, _ -> },
    private val onToolFinished: (
        callId: String,
        name: String,
        arguments: JSONObject,
        appAddedArgs: JSONObject,
        result: JSONObject,
        durationMs: Long,
        isError: Boolean,
    ) -> Unit = { _, _, _, _, _, _, _ -> },
    private val onToolCancelled: (callId: String, name: String, durationMs: Long) -> Unit = { _, _, _ -> },
    private val onInterrupted: () -> Unit = {},
    private val onTurnComplete: () -> Unit = {},
) {
    private val activeConnection = AtomicReference<VoiceConnection?>(null)

    constructor(
        context: Context,
        provider: VoiceProvider,
        tools: List<Tool>,
        callTool: suspend (String, JSONObject) -> JSONObject,
        onStatus: (String) -> Unit,
        onTranscript: (isUser: Boolean, text: String) -> Unit,
        onMicLevel: (Float) -> Unit = {},
        onSpeakerLevel: (Float) -> Unit = {},
        isMuted: () -> Boolean = { false },
        callToolDetailed: (suspend (String, JSONObject) -> ToolCallOutcome)? = null,
        onToolStarted: (callId: String, name: String, arguments: JSONObject) -> Unit = { _, _, _ -> },
        onToolFinished: (
            callId: String,
            name: String,
            arguments: JSONObject,
            appAddedArgs: JSONObject,
            result: JSONObject,
            durationMs: Long,
            isError: Boolean,
        ) -> Unit = { _, _, _, _, _, _, _ -> },
        onToolCancelled: (callId: String, name: String, durationMs: Long) -> Unit = { _, _, _ -> },
        onInterrupted: () -> Unit = {},
        onTurnComplete: () -> Unit = {},
    ) : this(
        AndroidVoiceAudio(context.applicationContext, provider.inputSampleRateHz),
        provider,
        tools,
        callTool,
        onStatus,
        onTranscript,
        onMicLevel,
        onSpeakerLevel,
        isMuted,
        callToolDetailed,
        onToolStarted,
        onToolFinished,
        onToolCancelled,
        onInterrupted,
        onTurnComplete,
    )

    enum class EndReason { ENDED, IDLE }

    /** Stops/restarts hardware microphone capture so Android drops the mic indicator while muted. */
    fun setMuted(muted: Boolean) {
        audio.setMuted(muted)
        if (muted) {
            onMicLevel(0f)
            runCatching { activeConnection.get()?.notifyInputMuted() }
        }
    }

    suspend fun run(): EndReason {
        onStatus("Connecting")
        return provider.connect(tools).use { connection ->
            activeConnection.set(connection)
            try {
                audio.use { conversation(connection) }
            } finally {
                activeConnection.compareAndSet(connection, null)
            }
        }
    }

    private suspend fun conversation(connection: VoiceConnection): EndReason = coroutineScope {
        val session = this
        val initiallyMuted = isMuted()
        if (initiallyMuted) audio.setMuted(true)
        withContext(Dispatchers.IO) {
            audio.start { session.cancel("Audio focus lost") }
        }
        if (!initiallyMuted && isMuted()) audio.setMuted(true)
        var lastMicLog = 0L
        var peakSinceLog = 0f
        val captureJob = launch(Dispatchers.IO) {
            audio.capture { pcm ->
                if (isMuted()) {
                    onMicLevel(0f)
                    return@capture
                }
                val level = rmsLevel(pcm)
                if (level > peakSinceLog) peakSinceLog = level
                onMicLevel(level)
                val now = System.currentTimeMillis()
                if (now - lastMicLog >= 3_000L) {
                    lastMicLog = now
                    log("mic peak=${"%.3f".format(peakSinceLog)}")
                    peakSinceLog = 0f
                }
                connection.sendAudio(pcm)
            }
        }
        val playbackJob = launch(Dispatchers.IO) { audio.playback() }

        // Keep completed IDs for the duration of this connection. Replaying a call must
        // never launch a second thread or submit a turn twice.
        val calls = mutableMapOf<String, Job>()
        var drainJob: Job? = null
        var speaking = false
        var outcome = EndReason.ENDED
        onStatus("Listening")
        log("session listening tools=${tools.size}")
        try {
            while (true) {
                ensureActive()
                when (val event = connection.receive() ?: break) {
                    is VoiceEvent.Audio -> {
                        val wasDraining = drainJob?.isActive == true
                        drainJob?.cancel()
                        drainJob = null
                        if (!speaking || wasDraining) {
                            log("event=Audio start")
                            audio.resetPlayedAudio()
                            onStatus("Speaking")
                        }
                        speaking = true
                        onSpeakerLevel(rmsLevel(event.pcm24k))
                        audio.enqueue(event.pcm24k)
                    }
                    is VoiceEvent.Transcript -> onTranscript(event.isUser, event.text)
                    VoiceEvent.Interrupted -> {
                        val wasSpeaking = speaking || audio.hasAudibleOutput()
                        drainJob?.cancel()
                        drainJob = null
                        val playedMs = if (wasSpeaking) audio.playedAudioMs() else 0
                        audio.interrupt()
                        if (wasSpeaking) {
                            log("event=Interrupted")
                            connection.notifyInterrupted(playedMs)
                            speaking = false
                            onSpeakerLevel(0f)
                            onInterrupted()
                            onStatus("Listening")
                        }
                    }
                    VoiceEvent.TurnComplete -> {
                        log("event=TurnComplete")
                        drainJob?.cancel()
                        drainJob = null
                        if (!audio.hasAudibleOutput()) {
                            audio.resetPlayedAudio()
                            connection.notifyTurnPlaybackFinished()
                            speaking = false
                            onSpeakerLevel(0f)
                            onTurnComplete()
                            onStatus("Listening")
                        } else {
                            // Keep speaking/cut-in state active while buffered PCM drains from AudioTrack.
                            drainJob = launch {
                                while (audio.hasAudibleOutput()) {
                                    kotlinx.coroutines.delay(50)
                                }
                                if (speaking) {
                                    audio.resetPlayedAudio()
                                    connection.notifyTurnPlaybackFinished()
                                    speaking = false
                                    onSpeakerLevel(0f)
                                    onTurnComplete()
                                    onStatus("Listening")
                                }
                            }
                        }
                    }
                    VoiceEvent.Idle -> {
                        log("event=Idle")
                        outcome = EndReason.IDLE
                        break
                    }
                    is VoiceEvent.Cancel -> {
                        log("event=Cancel id=${event.id}")
                        calls[event.id]?.cancel()
                    }
                    is VoiceEvent.Call -> if (event.id !in calls) {
                        log("event=Call name=${event.name}")
                        calls[event.id] = launch {
                            val startedAt = System.currentTimeMillis()
                            onToolStarted(event.id, event.name, event.arguments)
                            try {
                                val detailed = execute(event)
                                ensureActive()
                                val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
                                val isErr = detailed.response.optBoolean("isError")
                                log("reply name=${event.name} isError=$isErr")
                                onToolFinished(
                                    event.id,
                                    event.name,
                                    event.arguments,
                                    detailed.appAddedArgs,
                                    detailed.response,
                                    durationMs,
                                    isErr,
                                )
                                connection.reply(event, detailed.response)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
                                onToolCancelled(event.id, event.name, durationMs)
                                throw e
                            }
                        }
                    }
                }
            }
            captureJob.cancel()
            calls.values.forEach { it.cancel() }
            if (audio.finishPlayback()) playbackJob.join()
            outcome
        } finally {
            onSpeakerLevel(0f)
            coroutineContext.cancelChildren()
        }
    }

    private suspend fun execute(call: VoiceEvent.Call): ToolCallOutcome {
        fun failure(message: String) = ToolCallOutcome(
            JSONObject().put("isError", true).put("message", message),
        )
        if (tools.none { it.name == call.name }) return failure("Tool unavailable in this session.")
        onStatus(friendlyToolStatus(call.name))
        return try {
            val outcome = withTimeoutOrNull(90_000) {
                callToolDetailed?.invoke(call.name, call.arguments)
                    ?: ToolCallOutcome(callTool(call.name, call.arguments))
            } ?: return failure("T3 timed out. Check the thread before retrying.")
            // A single thread read can exceed the model's context and stall microphone upload.
            if (withContext(Dispatchers.Default) { outcome.response.toString().length > 96_000 }) {
                ToolCallOutcome(
                    JSONObject().put("isError", true)
                        .put("message", "T3 returned too much data. Read a smaller page. Do not repeat writes."),
                    outcome.appAddedArgs,
                )
            } else outcome
        } catch (_: Exception) {
            // Don't leak credentials, server logs or workspace paths from a transport exception.
            currentCoroutineContext().ensureActive()
            failure("T3 could not confirm the request. Check its state before retrying.")
        }
    }

    private fun rmsLevel(pcm16le: ByteArray): Float {
        if (pcm16le.size < 2) return 0f
        var sum = 0.0
        var i = 0
        while (i + 1 < pcm16le.size) {
            val sample = (pcm16le[i].toInt() and 0xFF) or (pcm16le[i + 1].toInt() shl 8)
            val signed = sample.toShort().toDouble() / 32768.0
            sum += signed * signed
            i += 2
        }
        val rms = kotlin.math.sqrt(sum / (pcm16le.size / 2))
        return (rms * 4.0).toFloat().coerceIn(0f, 1f)
    }

    private fun friendlyToolStatus(name: String): String = when (name) {
        "t3_environment_links", "t3_environment_read", "t3_machine_list" -> "Checking T3 environments"
        "t3_project_list", "t3_project_read" -> "Checking T3 projects"
        "t3_project_create", "t3_project_update", "t3_project_delete", "t3_project_clone" -> "Updating T3 project"
        "t3_thread_list", "t3_thread_search" -> "Finding your thread"
        "t3_thread_read" -> "Reading thread"
        "t3_thread_launch" -> "Starting a thread"
        "t3_thread_send" -> "Sending message"
        "t3_thread_wait" -> "Waiting for T3"
        "t3_thread_interrupt" -> "Stopping thread"
        "t3_thread_organize", "t3_thread_update", "t3_thread_configure", "t3_thread_transfer" -> "Updating thread"
        "orchestrator_capabilities" -> "Checking providers"
        "device_app_list" -> "Finding app"
        "device_app_launch" -> "Opening app"
        "device_timer_set" -> "Setting timer"
        "device_alarm_set" -> "Setting alarm"
        "device_media_control" -> "Controlling media"
        "device_navigate" -> "Starting navigation"
        "device_screen_read" -> "Reading screen"
        "device_screen_act" -> "Interacting with app"
        "device_screen_global" -> "Navigating Android"
        else -> "Running tool"
    }

    private fun log(message: String) {
        if (BuildConfig.DEBUG) runCatching { Log.d("RealAssistant", message) }
    }
}
