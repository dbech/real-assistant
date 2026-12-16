package dev.realassistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal enum class VoicePreviewState { CONNECTING, PLAYING }

internal interface PreviewAudioSink : Closeable {
    fun start(onFocusLost: () -> Unit = {})
    suspend fun write(pcm24kMono16: ByteArray)
    suspend fun drain()
}

/**
 * Lightweight one-shot media-audio playback sink for Settings voice previews.
 * Uses USAGE_MEDIA + CONTENT_TYPE_SPEECH so it needs no mic permission and never enters call mode.
 */
internal class AndroidPreviewAudioSink(context: Context) : PreviewAudioSink {
    private val manager = checkNotNull(context.applicationContext.getSystemService(AudioManager::class.java))
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private var focus: AudioFocusRequest? = null
    private var track: AudioTrack? = null
    private var writtenFrames = 0L

    override fun start(onFocusLost: () -> Unit) {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener { change ->
                if (
                    change == AudioManager.AUDIOFOCUS_LOSS ||
                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    onFocusLost()
                }
            }
            .build()
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            throw IOException("Audio is in use. Try previewing again in a moment.")
        }
        focus = request
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setSampleRate(SAMPLE_RATE_HZ)
            .build()
        val bufferBytes = maxOf(
            9_600,
            AudioTrack.getMinBufferSize(format.sampleRate, format.channelMask, format.encoding),
        )
        val player = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferBytes)
            .build()
        track = player
        writtenFrames = 0L
        player.play()
    }

    override suspend fun write(pcm24kMono16: ByteArray) {
        val player = track ?: return
        var offset = 0
        while (offset < pcm24kMono16.size) {
            currentCoroutineContext().ensureActive()
            val count = player.write(
                pcm24kMono16,
                offset,
                pcm24kMono16.size - offset,
                AudioTrack.WRITE_NON_BLOCKING,
            )
            if (count < 0) throw IOException("Audio preview playback failed ($count).")
            if (count == 0) {
                delay(10)
            } else {
                offset += count
                writtenFrames += count / 2L
            }
        }
    }

    override suspend fun drain() {
        val player = track ?: return
        if (writtenFrames <= 0L) return
        var waitedMs = 0
        while (waitedMs < MAX_DRAIN_MS) {
            currentCoroutineContext().ensureActive()
            val head = player.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            if (head >= writtenFrames) break
            delay(25)
            waitedMs += 25
        }
    }

    override fun close() {
        track?.let { player ->
            runCatching { player.pause() }
            runCatching { player.flush() }
            runCatching { player.release() }
        }
        track = null
        focus?.let { req ->
            runCatching { manager.abandonAudioFocusRequest(req) }
        }
        focus = null
    }

    private companion object {
        const val SAMPLE_RATE_HZ = 24_000
        const val MAX_DRAIN_MS = 12_000
    }
}

/** Plays a single short spoken sample through the selected VoiceProvider without opening the mic or saving history. */
internal class VoicePreviewPlayer(
    private val sinkFactory: () -> PreviewAudioSink,
) {
    constructor(context: Context) : this({ AndroidPreviewAudioSink(context) })

    suspend fun play(
        provider: VoiceProvider,
        voiceLabel: String,
        onState: (VoicePreviewState) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        withTimeout(PREVIEW_TIMEOUT_MS) {
            val previewJob = currentCoroutineContext()[Job]
            onState(VoicePreviewState.CONNECTING)
            provider.connect(emptyList()).use { connection ->
                sinkFactory().use { sink ->
                    sink.start {
                        previewJob?.cancel(CancellationException("Audio focus lost."))
                    }
                    connection.sendTextTurn(previewPrompt(voiceLabel))
                    var gotAudio = false
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        when (val event = connection.receive()) {
                            null, VoiceEvent.Idle -> {
                                if (gotAudio) sink.drain()
                                break
                            }
                            is VoiceEvent.Audio -> {
                                if (!gotAudio) {
                                    gotAudio = true
                                    onState(VoicePreviewState.PLAYING)
                                }
                                sink.write(event.pcm24k)
                            }
                            VoiceEvent.TurnComplete -> {
                                if (gotAudio) sink.drain()
                                break
                            }
                            else -> Unit
                        }
                    }
                    if (!gotAudio) {
                        throw IOException("Voice preview returned no audio.")
                    }
                }
            }
        }
    }

    companion object {
        private const val PREVIEW_TIMEOUT_MS = 20_000L

        internal fun previewPrompt(voiceLabel: String): String {
            val cleaned = voiceLabel.trim()
            return if (cleaned.isNotEmpty() && !cleaned.equals("Default", ignoreCase = true)) {
                "Say only this short greeting naturally: Hi, I'm $cleaned, ready to help whenever you need me."
            } else {
                "Say only this short greeting naturally: Hi, I'm Real Assistant, ready to help whenever you need me."
            }
        }
    }
}
