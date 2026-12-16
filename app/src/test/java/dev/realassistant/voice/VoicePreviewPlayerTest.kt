package dev.realassistant.voice

import java.io.IOException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VoicePreviewPlayerTest {
    private val server = MockWebServer()
    private val client = OkHttpClient()

    @Before
    fun start() {
        server.start()
    }

    @After
    fun stop() {
        server.shutdown()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private class FakeSink : PreviewAudioSink {
        var started = false
        var drained = false
        var closed = false
        val chunks = mutableListOf<ByteArray>()

        override fun start(onFocusLost: () -> Unit) { started = true }
        override suspend fun write(pcm24kMono16: ByteArray) { chunks.add(pcm24kMono16) }
        override suspend fun drain() { drained = true }
        override fun close() { closed = true }
    }

    @Test fun geminiLivePreviewSendsClientContentStreamsAudioAndDrains() = runBlocking {
        withTimeout(10_000) {
            val received = Channel<JSONObject>(Channel.UNLIMITED)
            server.enqueue(
                MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val msg = JSONObject(text)
                        received.trySend(msg)
                        when {
                            msg.has("setup") -> webSocket.send("""{"setupComplete":{}}""")
                            msg.has("clientContent") -> {
                                webSocket.send(
                                    """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AwQ="}}]}}}""",
                                )
                                webSocket.send("""{"serverContent":{"turnComplete":true}}""")
                            }
                        }
                    }
                }),
            )

            val provider = GeminiLive(
                apiKey = "test-key",
                model = GeminiLive.DEFAULT_MODEL,
                endpoint = GeminiLive.DEFAULT_ENDPOINT,
                sockets = object : WebSocket.Factory {
                    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                        client.newWebSocket(request.newBuilder().url(server.url("/live")).build(), listener)
                },
                voiceName = "Aoede",
            )
            val sink = FakeSink()
            val states = mutableListOf<VoicePreviewState>()
            VoicePreviewPlayer { sink }.play(provider, "Aoede") { states.add(it) }

            val setup = received.receive().getJSONObject("setup")
            assertEquals(
                "Aoede",
                setup.getJSONObject("generationConfig")
                    .getJSONObject("speechConfig")
                    .getJSONObject("voiceConfig")
                    .getJSONObject("prebuiltVoiceConfig")
                    .getString("voiceName"),
            )
            val turn = received.receive().getJSONObject("clientContent")
            assertTrue(turn.getBoolean("turnComplete"))
            assertTrue(turn.getJSONArray("turns").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text").contains("Aoede"))
            assertEquals(listOf(VoicePreviewState.CONNECTING, VoicePreviewState.PLAYING), states)
            assertTrue(sink.started)
            assertTrue(sink.drained)
            assertTrue(sink.closed)
            assertEquals(1, sink.chunks.size)
            assertArrayEquals(byteArrayOf(3, 4), sink.chunks.first())
        }
    }

    @Test fun openAiPreviewSendsInputTextAndResponseCreateAndStreamsAudio() = runBlocking {
        withTimeout(10_000) {
            val received = Channel<JSONObject>(Channel.UNLIMITED)
            server.enqueue(
                MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"session.created","session":{"id":"s1"}}""")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val msg = JSONObject(text)
                        received.trySend(msg)
                        when (msg.optString("type")) {
                            "session.update" -> webSocket.send("""{"type":"session.updated"}""")
                            "response.create" -> {
                                webSocket.send("""{"type":"response.created","response":{"id":"r1"}}""")
                                webSocket.send("""{"type":"response.output_audio.delta","item_id":"i1","content_index":0,"delta":"BQY="}""")
                                webSocket.send("""{"type":"response.done","response":{"id":"r1","status":"completed"}}""")
                            }
                        }
                    }
                }),
            )

            val provider = OpenAiRealtime(
                model = OpenAiRealtime.DEFAULT_MODEL,
                apiKey = "sk-test",
                baseEndpoint = OpenAiRealtime.DEFAULT_ENDPOINT,
                sockets = object : WebSocket.Factory {
                    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                        client.newWebSocket(request.newBuilder().url(server.url("/realtime")).build(), listener)
                },
                dialect = OpenAiRealtime.Dialect.OPENAI,
                voice = "cedar",
            )
            val sink = FakeSink()
            VoicePreviewPlayer { sink }.play(provider, "Cedar")

            assertEquals("session.update", received.receive().getString("type"))
            val itemCreate = received.receive()
            assertEquals("conversation.item.create", itemCreate.getString("type"))
            assertEquals("response.create", received.receive().getString("type"))
            assertTrue(sink.drained)
            assertTrue(sink.closed)
            assertArrayEquals(byteArrayOf(5, 6), sink.chunks.single())
        }
    }

    @Test fun previewWithoutAudioFailsImmediatelyOnTurnCompleteAndDrainsOnNormalClose() = runBlocking {
        // Audio-free TurnComplete fails immediately without waiting for timeout.
        val emptySink = FakeSink()
        val emptyProvider = VoiceProvider {
            object : VoiceConnection {
                override fun sendAudio(pcm16k: ByteArray) = Unit
                override fun sendTextTurn(text: String) = Unit
                override fun reply(call: VoiceEvent.Call, result: JSONObject) = Unit
                override suspend fun receive(): VoiceEvent = VoiceEvent.TurnComplete
                override fun close() = Unit
            }
        }
        val err = runCatching { VoicePreviewPlayer { emptySink }.play(emptyProvider, "Default") }.exceptionOrNull()
        assertTrue(err is IOException)
        assertTrue(emptySink.closed)

        // Normal close after audio drains buffered PCM cleanly.
        val closeSink = FakeSink()
        val closeProvider = VoiceProvider {
            object : VoiceConnection {
                var emitted = false
                override fun sendAudio(pcm16k: ByteArray) = Unit
                override fun sendTextTurn(text: String) = Unit
                override fun reply(call: VoiceEvent.Call, result: JSONObject) = Unit
                override suspend fun receive(): VoiceEvent? {
                    if (!emitted) {
                        emitted = true
                        return VoiceEvent.Audio(byteArrayOf(1, 2))
                    }
                    return null
                }
                override fun close() = Unit
            }
        }
        VoicePreviewPlayer { closeSink }.play(closeProvider, "Default")
        assertTrue(closeSink.drained)
        assertTrue(closeSink.closed)
    }
}
