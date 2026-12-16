package dev.realassistant.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.Closeable

internal interface VoiceAudio : Closeable {
    fun start(onFocusLost: () -> Unit)
    suspend fun capture(send: (ByteArray) -> Unit)
    suspend fun playback()
    fun enqueue(pcm: ByteArray)
    fun interrupt()
    fun playedAudioMs(): Int = 0
    fun hasAudibleOutput(): Boolean = false
    fun resetPlayedAudio() {}
    fun finishPlayback(): Boolean = false
    fun setMuted(muted: Boolean) {}
}

internal class AndroidVoiceAudio(
    private val context: Context,
    private val inputSampleRateHz: Int = 16_000,
) : VoiceAudio {
    private val manager = checkNotNull(context.getSystemService(AudioManager::class.java))
    // Use USAGE_VOICE_COMMUNICATION + MODE_IN_COMMUNICATION so Android's hardware AEC
    // receives the AudioTrack playback reference and stops the mic hearing/interrupting itself.
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private var focus: AudioFocusRequest? = null
    private var modeRequested = false
    private var communicationDeviceSet = false
    private var deviceCallback: AudioDeviceCallback? = null
    @Volatile private var closed = false
    @Volatile internal var focusPaused = false
    @Volatile private var userMuted = false
    private val micLock = Any()
    private var muteEpoch = 0L
    private var mic: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var speaker: AudioTrack? = null

    private data class Chunk(val turn: Long, val pcm: ByteArray)
    private val queue = Channel<Chunk>(capacity = Channel.UNLIMITED)
    private var queuedBytes = 0
    private var turn = 0L
    private var turnStartHeadFrames = 0L
    private var bytesWrittenThisTurn = 0L

    private companion object {
        // ~5.5 minutes of 24 kHz mono PCM16LE; Gemini Live streams faster than real-time.
        const val MAX_QUEUED_BYTES = 16 * 1024 * 1024
    }

    override fun start(onFocusLost: () -> Unit) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Microphone permission is required.")
        }
        focusPaused = false
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> Unit
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        focusPaused = true
                        synchronized(this) { runCatching { speaker?.pause() } }
                    }
                    AudioManager.AUDIOFOCUS_GAIN,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE -> {
                        focusPaused = false
                        synchronized(this) { runCatching { speaker?.play() } }
                    }
                    AudioManager.AUDIOFOCUS_LOSS -> onFocusLost()
                }
            }
            .build()
        check(manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            "Audio is in use. Try again when it is available."
        }
        focus = request
        closed = false
        runCatching {
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            modeRequested = true
            updateCommunicationRoute()
            val callback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                    updateCommunicationRoute()
                }
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                    updateCommunicationRoute()
                }
            }
            deviceCallback = callback
            manager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        }
        val input = format(inputSampleRateHz, AudioFormat.CHANNEL_IN_MONO)
        val minInputBytes = (inputSampleRateHz * 2) / 10 // 100 ms floor
        val recorder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(input)
            .setBufferSizeInBytes(maxOf(minInputBytes, AudioRecord.getMinBufferSize(
                input.sampleRate, input.channelMask, input.encoding,
            )))
            .build()
        synchronized(this) {
            mic = recorder
        }
        // VOICE_COMMUNICATION + MODE_IN_COMMUNICATION engages hardware AEC; explicitly attach
        // AcousticEchoCanceler and NoiseSuppressor when exposed by the platform HAL.
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
            }
        }
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
            }
        }

        val output = format(24_000, AudioFormat.CHANNEL_OUT_MONO)
        val player = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(output)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(4_800, AudioTrack.getMinBufferSize(
                output.sampleRate, output.channelMask, output.encoding,
            )))
            .build()
        speaker = player
        player.play()
        synchronized(micLock) {
            if (!userMuted && !closed) {
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.startRecording()
                }
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    "Could not start the microphone."
                }
            }
        }
    }

    override fun setMuted(muted: Boolean) {
        synchronized(micLock) {
            if (muted == userMuted) return
            muteEpoch++
            if (muted) {
                userMuted = true
                runCatching { mic?.stop() }
            } else {
                val recorder = mic
                if (recorder != null && !closed) {
                    val restarted = runCatching {
                        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                            recorder.startRecording()
                        }
                        recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
                    }.getOrDefault(false)
                    if (!restarted) {
                        userMuted = true
                        return
                    }
                }
                userMuted = false
            }
        }
    }

    @Synchronized
    private fun updateCommunicationRoute() {
        if (closed || !modeRequested) return
        runCatching {
            val devices = manager.availableCommunicationDevices
            val headset = devices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            val builtInSpeaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            val currentId = manager.communicationDevice?.id
            val desired = headset ?: builtInSpeaker ?: return
            if (currentId == desired.id) {
                communicationDeviceSet = true
                return
            }
            if (manager.setCommunicationDevice(desired)) {
                communicationDeviceSet = true
            } else if (headset != null && builtInSpeaker != null && currentId != builtInSpeaker.id) {
                if (manager.setCommunicationDevice(builtInSpeaker)) {
                    communicationDeviceSet = true
                }
            }
        }
    }

    private fun format(rate: Int, channels: Int) = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setChannelMask(channels)
        .setSampleRate(rate)
        .build()

    override suspend fun capture(send: (ByteArray) -> Unit) {
        val recorder = checkNotNull(mic)
        val frame = ByteArray((inputSampleRateHz * 2) / 50) // 20 ms mono PCM16LE
        var offset = 0
        var lastEpoch = -1L
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = synchronized(micLock) {
                if (userMuted || focusPaused || closed) {
                    offset = 0
                    lastEpoch = muteEpoch
                    return@synchronized Int.MIN_VALUE
                }
                if (lastEpoch != muteEpoch) {
                    offset = 0
                    lastEpoch = muteEpoch
                }
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    offset = 0
                    return@synchronized Int.MIN_VALUE
                }
                recorder.read(frame, offset, frame.size - offset, AudioRecord.READ_NON_BLOCKING)
            }
            if (count == Int.MIN_VALUE) {
                delay(20)
                continue
            }
            check(count >= 0) { "Microphone failed ($count)." }
            offset += count
            if (offset == frame.size) {
                send(frame.copyOf())
                offset = 0
            } else {
                delay(5)
            }
        }
    }

    @Synchronized
    override fun enqueue(pcm: ByteArray) {
        check(queuedBytes + pcm.size <= MAX_QUEUED_BYTES && queue.trySend(Chunk(turn, pcm)).isSuccess) {
            "Audio playback fell behind."
        }
        queuedBytes += pcm.size
    }

    override suspend fun playback() {
        val player = checkNotNull(speaker)
        for ((generation, bytes) in queue) {
            synchronized(this) {
                if (generation == turn) queuedBytes = maxOf(0, queuedBytes - bytes.size)
            }
            var offset = 0
            while (offset < bytes.size) {
                currentCoroutineContext().ensureActive()
                if (closed) return
                if (focusPaused) {
                    delay(20)
                    continue
                }
                // Serialize only a non-blocking write with interruption and teardown. A partially
                // played chunk from a previous turn must never survive the flush.
                val count = synchronized(this) {
                    if (closed || speaker !== player || generation != turn) null
                    else player.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_NON_BLOCKING).also { written ->
                        if (written > 0) bytesWrittenThisTurn += written
                    }
                } ?: break
                check(count >= 0) { "Speaker failed ($count)." }
                offset += count
                if (count == 0) delay(5)
            }
        }
    }

    @Synchronized
    override fun playedAudioMs(): Int {
        val player = speaker ?: return 0
        val headFrames = player.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val playedFrames = (headFrames - turnStartHeadFrames).coerceAtLeast(0L)
        val writtenFrames = bytesWrittenThisTurn / 2L
        val boundedFrames = minOf(playedFrames, writtenFrames)
        return ((boundedFrames * 1000L) / 24_000L).toInt()
    }

    @Synchronized
    override fun hasAudibleOutput(): Boolean {
        if (queuedBytes > 0) return true
        val player = speaker ?: return false
        val headFrames = player.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val playedFrames = (headFrames - turnStartHeadFrames).coerceAtLeast(0L)
        val writtenFrames = bytesWrittenThisTurn / 2L
        return writtenFrames > playedFrames + 1200L // >50 ms still buffered in AudioTrack
    }

    @Synchronized
    override fun resetPlayedAudio() {
        bytesWrittenThisTurn = 0L
        turnStartHeadFrames = speaker?.let { it.playbackHeadPosition.toLong() and 0xFFFFFFFFL } ?: 0L
    }

    @Synchronized
    override fun interrupt() {
        turn++
        queuedBytes = 0
        bytesWrittenThisTurn = 0L
        while (queue.tryReceive().isSuccess) { /* discard unplayed chunks */ }
        speaker?.run {
            pause()
            flush()
            play()
            turnStartHeadFrames = playbackHeadPosition.toLong() and 0xFFFFFFFFL
        }
    }

    @Synchronized
    override fun finishPlayback(): Boolean {
        if (focusPaused) {
            queuedBytes = 0
            queue.cancel()
            return false
        }
        queue.close()
        return true
    }

    override fun close() {
        closed = true
        focusPaused = false
        synchronized(this) {
            queuedBytes = 0
            queue.cancel()
        }
        synchronized(micLock) {
            userMuted = false
            muteEpoch++
            runCatching { mic?.stop() }
            runCatching { echoCanceler?.release() }
            runCatching { noiseSuppressor?.release() }
            runCatching { mic?.release() }
            mic = null
            echoCanceler = null
            noiseSuppressor = null
        }
        deviceCallback?.let { cb ->
            runCatching { manager.unregisterAudioDeviceCallback(cb) }
            deviceCallback = null
        }
        val trackToRelease = synchronized(this) {
            val t = speaker
            speaker = null
            t
        }
        runCatching { trackToRelease?.pause() }
        runCatching { trackToRelease?.flush() }
        runCatching { trackToRelease?.release() }
        synchronized(this) {
            if (communicationDeviceSet) {
                runCatching { manager.clearCommunicationDevice() }
                communicationDeviceSet = false
            }
            if (modeRequested) {
                // Release this process's MODE_IN_COMMUNICATION request cleanly without
                // holding communication mode if another VoIP app also owned it at startup.
                runCatching { manager.mode = AudioManager.MODE_NORMAL }
                modeRequested = false
            }
        }
        focus?.let { manager.abandonAudioFocusRequest(it) }
        focus = null
    }
}
