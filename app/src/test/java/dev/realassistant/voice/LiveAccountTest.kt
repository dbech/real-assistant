package dev.realassistant.voice

import dev.realassistant.mcp.Tool
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit opt-in. Only synthetic audio and the sample project go to the real Gemini account. */
class LiveAccountTest {
    @Test fun modelRequestsProjectsAndSpeaks() {
        val keyPath = System.getenv("REAL_ASSISTANT_TEST_KEY_FILE").orEmpty()
        val pcmPath = System.getenv("REAL_ASSISTANT_TEST_PCM_FILE").orEmpty()
        assumeTrue(keyPath.isNotBlank() && pcmPath.isNotBlank())
        val provider = GeminiLive(File(keyPath).readText().trim())
        val audio = File(pcmPath).readBytes()
        val tool = Tool("t3_project_list", "List available T3 Code projects",
            JSONObject("""{"type":"object","properties":{},"additionalProperties":false}"""))
        runBlocking {
            withTimeout(35_000) {
                provider.connect(listOf(tool)).use { live ->
                    val capture = launch {
                        val pcm = audio + ByteArray(48_000)
                        for (offset in pcm.indices step 640) {
                            live.sendAudio(pcm.copyOfRange(offset, minOf(offset + 640, pcm.size)))
                            delay(20)
                        }
                    }
                    var requested = false
                    var spoken = false
                    try {
                        while (!spoken) {
                            when (val event = live.receive() ?: break) {
                                is VoiceEvent.Call -> {
                                    check(event.name == tool.name)
                                    requested = true
                                    live.reply(event, JSONObject("""{"projects":[{"id":"demo","name":"Sample"}]}"""))
                                }
                                is VoiceEvent.Audio -> if (requested && event.pcm24k.isNotEmpty()) spoken = true
                                else -> Unit
                            }
                        }
                        check(requested && spoken) { "No project lookup and spoken reply received." }
                    } finally {
                        capture.cancelAndJoin()
                    }
                }
            }
        }
    }
}
