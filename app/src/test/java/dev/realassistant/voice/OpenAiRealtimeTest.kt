package dev.realassistant.voice

import dev.realassistant.mcp.Tool
import java.util.Base64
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
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class OpenAiRealtimeTest {
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private val received = Channel<JSONObject>(Channel.UNLIMITED)
    private lateinit var remote: WebSocket
    private var lastRequest: Request? = null

    private val tool = Tool(
        "t3_environment_links",
        "List T3 computers",
        JSONObject("""{"type":"object","properties":{},"additionalProperties":false}"""),
    )

    @Before
    fun start() {
        enqueueSocket()
        server.start()
    }

    private fun enqueueSocket() {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                remote = webSocket
                webSocket.send("""{"type":"session.created","session":{"id":"sess_1"}}""")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = JSONObject(text)
                received.trySend(msg)
                if (msg.optString("type") == "session.update") {
                    webSocket.send("""{"type":"session.updated"}""")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }))
    }

    @After
    fun stop() {
        server.shutdown()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun provider(model: String = OpenAiRealtime.DEFAULT_MODEL) = OpenAiRealtime(
        model = model,
        apiKey = "sk-realtime-test",
        baseEndpoint = OpenAiRealtime.DEFAULT_ENDPOINT,
        sockets = object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                lastRequest = request
                assertEquals("api.openai.com", request.url.host)
                assertEquals("Bearer sk-realtime-test", request.header("Authorization"))
                return client.newWebSocket(request.newBuilder().url(server.url("/realtime")).build(), listener)
            }
        },
    )

    @Test fun gaRealtimeStreamsAudioTruncatesOnBargeInAndBatchesParallelToolCalls(): Unit = runBlocking {
        withTimeout(10_000) {
            val prov = provider("gpt-realtime")
            assertEquals(24_000, prov.inputSampleRateHz)
            prov.connect(listOf(tool)).use { conn ->
                assertNull(lastRequest?.header("OpenAI-Beta"))
                val setup = received.receive()
                assertEquals("session.update", setup.getString("type"))
                assertEquals("realtime", setup.getJSONObject("session").getString("type"))

                conn.sendAudio(byteArrayOf(1, 2))
                val audioFrame = received.receive()
                assertEquals("input_audio_buffer.append", audioFrame.getString("type"))
                assertEquals("AQI=", audioFrame.getString("audio"))

                // 200 ms of 24 kHz mono PCM16LE = 9600 bytes
                val audio200ms = Base64.getEncoder().encodeToString(ByteArray(9600))
                remote.send("""{"type":"response.created","response":{"id":"resp_1"}}""")
                remote.send("""{"type":"response.output_audio.delta","item_id":"item_audio_1","content_index":0,"delta":"$audio200ms"}""")
                remote.send("""{"type":"response.output_audio_transcript.delta","delta":"Hello"}""")
                remote.send("""{"type":"input_audio_buffer.speech_started"}""")

                val ev1 = conn.receive() as VoiceEvent.Audio
                assertEquals(9600, ev1.pcm24k.size)
                assertEquals(VoiceEvent.Transcript(false, "Hello"), conn.receive())
                assertEquals(VoiceEvent.Interrupted, conn.receive())

                // Reporting barge-in truncates unheard server audio to played duration.
                conn.notifyInterrupted(playedMs = 120)
                val truncate = received.receive()
                assertEquals("conversation.item.truncate", truncate.getString("type"))
                assertEquals("item_audio_1", truncate.getString("item_id"))
                assertEquals(0, truncate.getInt("content_index"))
                assertEquals(120, truncate.getInt("audio_end_ms"))

                // Complete the interrupted response as cancelled; no tool should execute.
                remote.send("""{"type":"response.done","response":{"id":"resp_1","status":"cancelled"}}""")
                assertEquals(VoiceEvent.TurnComplete, conn.receive())

                // Next response completes with TWO parallel function calls.
                remote.send("""{"type":"response.created","response":{"id":"resp_2"}}""")
                remote.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","call_id":"call_1","name":"t3_environment_links","arguments":"{}"}}""")
                remote.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","call_id":"call_2","name":"t3_environment_links","arguments":"{}"}}""")
                remote.send("""{"type":"response.done","response":{"id":"resp_2","status":"completed"}}""")

                val call1 = conn.receive() as VoiceEvent.Call
                val call2 = conn.receive() as VoiceEvent.Call
                assertEquals("call_1", call1.id)
                assertEquals("call_2", call2.id)
                assertEquals(VoiceEvent.TurnComplete, conn.receive())

                // First reply sends function_call_output only; second triggers ONE response.create.
                conn.reply(call1, JSONObject().put("machines", listOf<Any>()))
                val out1 = received.receive()
                assertEquals("conversation.item.create", out1.getString("type"))
                assertEquals("call_1", out1.getJSONObject("item").getString("call_id"))
                assertTrue(received.tryReceive().isFailure)

                conn.reply(call2, JSONObject().put("machines", listOf<Any>()))
                val out2 = received.receive()
                assertEquals("conversation.item.create", out2.getString("type"))
                assertEquals("call_2", out2.getJSONObject("item").getString("call_id"))
                assertEquals("response.create", received.receive().getString("type"))
            }
        }
    }

    @Test fun cancelledResponsesAndMalformedArgumentsNeverDispatchToolCalls(): Unit = runBlocking {
        withTimeout(10_000) {
            provider("gpt-realtime").connect(listOf(tool)).use { conn ->
                received.receive() // session.update

                // Cancelled response with a function_call item must not dispatch.
                remote.send("""{"type":"response.created","response":{"id":"resp_cancelled"}}""")
                remote.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","call_id":"call_cancel","name":"t3_environment_links","arguments":"{}"}}""")
                remote.send("""{"type":"response.done","response":{"id":"resp_cancelled","status":"cancelled"}}""")
                assertEquals(VoiceEvent.TurnComplete, conn.receive())

                // Completed response with incomplete item or malformed JSON arguments must not dispatch.
                remote.send("""{"type":"response.created","response":{"id":"resp_bad"}}""")
                remote.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"incomplete","call_id":"call_inc","name":"t3_environment_links","arguments":"{}"}}""")
                remote.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","call_id":"call_malformed","name":"t3_environment_links","arguments":"{\"broken\":"}}""")
                remote.send("""{"type":"response.done","response":{"id":"resp_bad","status":"completed"}}""")
                assertEquals(VoiceEvent.TurnComplete, conn.receive())
            }
        }
    }

    @Test fun retiredPreviewModelIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            OpenAiRealtime("sk-realtime-test", "gpt-4o-realtime-preview")
        }
    }

    @Test fun xaiGrokVoiceUsesTopLevelSessionSchemaAndDeduplicatesCumulativeTranscripts(): Unit = runBlocking {
        withTimeout(10_000) {
            val prov = OpenAiRealtime(
                model = OpenAiRealtime.DEFAULT_XAI_MODEL,
                apiKey = "xai-test-key",
                baseEndpoint = OpenAiRealtime.XAI_ENDPOINT,
                sockets = object : WebSocket.Factory {
                    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                        lastRequest = request
                        assertEquals("api.x.ai", request.url.host)
                        assertEquals("Bearer xai-test-key", request.header("Authorization"))
                        assertEquals(OpenAiRealtime.DEFAULT_XAI_MODEL, request.url.queryParameter("model"))
                        return client.newWebSocket(request.newBuilder().url(server.url("/realtime")).build(), listener)
                    }
                },
                dialect = OpenAiRealtime.Dialect.XAI,
            )
            assertEquals(24_000, prov.inputSampleRateHz)
            prov.connect(listOf(tool)).use { conn ->
                val setup = received.receive()
                assertEquals("session.update", setup.getString("type"))
                val session = setup.getJSONObject("session")
                assertEquals("eve", session.getString("voice"))
                assertEquals("server_vad", session.getJSONObject("turn_detection").getString("type"))
                assertFalse(session.has("type"))

                // Only finalized user transcripts emit (avoids duplicating partial Grok hypotheses).
                remote.send("""{"type":"conversation.item.input_audio_transcription.updated","item_id":"u1","transcript":"Hey"}""")
                remote.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u1","transcript":"Hey Grok"}""")
                assertEquals(VoiceEvent.Transcript(true, "Hey Grok"), conn.receive())

                // xAI Grok Voice dispatches function calls via response.function_call_arguments.done (deduplicated with output_item.done).
                remote.send("""{"type":"response.created","response":{"id":"resp_xai"}}""")
                remote.send("""{"type":"response.function_call_arguments.done","call_id":"xai_call_1","name":"t3_environment_links","arguments":"{}"}""")
                remote.send("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","call_id":"xai_call_1","name":"t3_environment_links","arguments":"{}"}}""")
                remote.send("""{"type":"response.done","response":{"id":"resp_xai","status":"completed"}}""")
                val call = conn.receive() as VoiceEvent.Call
                assertEquals("xai_call_1", call.id)
                assertEquals("t3_environment_links", call.name)
                assertEquals(VoiceEvent.TurnComplete, conn.receive())
                conn.reply(call, JSONObject().put("machines", listOf<Any>()))
                assertEquals("conversation.item.create", received.receive().getString("type"))
                assertEquals("response.create", received.receive().getString("type"))
            }
        }
    }

    @Test fun customVoiceAndSpeedAreSentInSessionUpdateForOpenAiAndXai(): Unit = runBlocking {
        withTimeout(10_000) {
            val openAi = OpenAiRealtime(
                model = OpenAiRealtime.DEFAULT_MODEL,
                apiKey = "sk-test",
                baseEndpoint = OpenAiRealtime.DEFAULT_ENDPOINT,
                sockets = object : WebSocket.Factory {
                    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                        client.newWebSocket(request.newBuilder().url(server.url("/realtime")).build(), listener)
                },
                dialect = OpenAiRealtime.Dialect.OPENAI,
                voice = "cedar",
                speed = 1.25f,
            )
            openAi.connect(emptyList()).use {
                val setup = received.receive()
                val output = setup.getJSONObject("session").getJSONObject("audio").getJSONObject("output")
                assertEquals("cedar", output.getString("voice"))
                assertEquals(1.25, output.getDouble("speed"), 0.001)
            }

            enqueueSocket()
            val xai = OpenAiRealtime(
                model = OpenAiRealtime.DEFAULT_XAI_MODEL,
                apiKey = "xai-test",
                baseEndpoint = OpenAiRealtime.XAI_ENDPOINT,
                sockets = object : WebSocket.Factory {
                    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                        client.newWebSocket(request.newBuilder().url(server.url("/realtime")).build(), listener)
                },
                dialect = OpenAiRealtime.Dialect.XAI,
                voice = "Ara",
            )
            xai.connect(emptyList()).use {
                val setup = received.receive()
                assertEquals("ara", setup.getJSONObject("session").getString("voice"))
            }
        }
    }

    @Test fun normalFollowUpSpeechAfterTurnCompleteDoesNotInterruptOrTruncateAndActiveResponseErrorIsNonFatal(): Unit = runBlocking {
        withTimeout(10_000) {
            var interruptCount = 0
            var turnCompleteCount = 0
            val audio = object : VoiceAudio {
                override fun start(onFocusLost: () -> Unit) {}
                override suspend fun capture(send: (ByteArray) -> Unit) {
                    kotlinx.coroutines.awaitCancellation()
                }
                override fun enqueue(pcm: ByteArray) {}
                override suspend fun playback() {}
                override fun interrupt() {}
                override fun finishPlayback(): Boolean = false
                override fun close() {}
            }
            val session = VoiceSession(
                audio = audio,
                provider = provider(),
                tools = emptyList(),
                callTool = { _, _ -> JSONObject() },
                onStatus = {},
                onTranscript = { _, _ -> },
                onInterrupted = { interruptCount++ },
                onTurnComplete = { turnCompleteCount++ },
            )
            val job = launch { session.run() }
            received.receive() // session.update

            // Assistant speaks and completes its turn.
            remote.send("""{"type":"response.created"}""")
            remote.send("""{"type":"response.output_audio.delta","item_id":"item-1","content_index":0,"delta":"AQI="}""")
            remote.send("""{"type":"response.done","response":{"status":"completed"}}""")
            // Recoverable error should not terminate the session.
            remote.send("""{"type":"error","error":{"code":"conversation_already_has_active_response"}}""")
            // Normal user follow-up speech_started after playback already finished.
            remote.send("""{"type":"input_audio_buffer.speech_started"}""")
            // Close cleanly so VoiceSession finishes.
            remote.close(1000, "done")
            job.join()

            assertEquals(1, turnCompleteCount)
            assertEquals(0, interruptCount)
            assertTrue(received.tryReceive().isFailure) // No conversation.item.truncate sent!
        }
    }

    @Test fun toolContinuationRetriesAfterActiveResponseCollisionEvenWhenResponseCreatedArrivesFirst(): Unit = runBlocking {
        withTimeout(10_000) {
            provider().connect(listOf(tool)).use { conn ->
                received.receive() // session.update
                // Tool call completes in response 1.
                remote.send("""{"type":"response.created"}""")
                remote.send(
                    """{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","call_id":"call_1","name":"t3_environment_links","arguments":"{}"}}""",
                )
                remote.send("""{"type":"response.done","response":{"status":"completed"}}""")
                val call = conn.receive() as VoiceEvent.Call
                assertEquals(VoiceEvent.TurnComplete, conn.receive())

                // Client replies to tool and triggers continuation response.create(event_id).
                conn.reply(call, JSONObject().put("ok", true))
                assertEquals("conversation.item.create", received.receive().getString("type"))
                val firstCreate = received.receive()
                assertEquals("response.create", firstCreate.getString("type"))
                val contEventId = firstCreate.getString("event_id")
                assertTrue(contEventId.isNotBlank())

                // Server VAD started an automatic response first (FIFO order: response.created -> error -> response.done).
                remote.send("""{"type":"response.created"}""")
                remote.send("""{"type":"error","error":{"code":"conversation_already_has_active_response","event_id":"$contEventId"}}""")
                remote.send("""{"type":"response.done","response":{"status":"completed"}}""")
                assertEquals(VoiceEvent.TurnComplete, conn.receive())

                // Continuation must automatically retry after the colliding response completes.
                val retryCreate = received.receive()
                assertEquals("response.create", retryCreate.getString("type"))
                assertNotEquals(contEventId, retryCreate.getString("event_id"))
            }
        }
    }

    @Test fun responseDoneWithFailedStatusThrowsSanitizedError(): Unit = runBlocking {
        withTimeout(10_000) {
            provider().connect(emptyList()).use { conn ->
                received.receive() // session.update
                remote.send("""{"type":"response.created"}""")
                remote.send(
                    """{"type":"response.done","response":{"status":"failed","status_details":{"type":"failed","error":{"code":"rate_limit_exceeded","message":"secret detail"}}}}""",
                )
                val failure = runCatching { conn.receive() }.exceptionOrNull()
                assertNotNull(failure)
                assertTrue(failure!!.message.orEmpty().contains("rate limit", ignoreCase = true))
                assertFalse(failure.message.orEmpty().contains("secret detail"))
            }
        }
    }
}
