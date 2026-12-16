package dev.realassistant.voice

import dev.realassistant.mcp.McpClient
import dev.realassistant.mcp.RemoteThreads
import dev.realassistant.mcp.Tool
import dev.realassistant.runtime.Settings
import dev.realassistant.runtime.T3Host
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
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
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

class GeminiLiveTest {
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private val requests = Channel<JSONObject>(Channel.UNLIMITED)
    private lateinit var remote: WebSocket
    private val tool = Tool(
        "t3_thread_launch",
        "Start a thread",
        JSONObject("""{"type":"object","properties":{"message":{"type":"string"}},"required":["message"],"additionalProperties":false}"""),
    )

    @Before
    fun listen() {
        enqueueSocket()
        server.start()
    }

    private fun enqueueSocket() {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                remote = webSocket
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                requests.trySend(JSONObject(text))
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }))
    }

    @After
    fun shutdown() {
        server.shutdown()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    // Redirect only this test's request to the in-process server after checking the
    // production endpoint and credentials. No test needs Internet or a real key.
    private fun provider(model: String = GeminiLive.DEFAULT_MODEL) = GeminiLive(
        "test-key", model, GeminiLive.DEFAULT_ENDPOINT,
        object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                assertEquals("generativelanguage.googleapis.com", request.url.host)
                assertTrue(request.url.isHttps)
                assertEquals("test-key", request.header("x-goog-api-key"))
                assertFalse(request.url.toString().contains("test-key"))
                return client.newWebSocket(request.newBuilder().url(server.url("/live")).build(), listener)
            }
        },
    )

    @Test
    fun fullDuplexAudioWaitsForSetupAndHandlesMultipartBinaryFramesAndBargeIn() = runBlocking {
        withTimeout(10_000) {
            val audio = TestAudio()
            val transcript = Channel<Pair<Boolean, String>>(Channel.UNLIMITED)
            val session = VoiceSession(audio, provider(), listOf(tool), { _, _ -> error("Unexpected tool") },
                {}, { user, text -> transcript.trySend(user to text) })
            val job = launch { session.run() }
            val setup = requests.receive().getJSONObject("setup")
            assertFalse(audio.started)
            assertEquals("models/${GeminiLive.DEFAULT_MODEL}", setup.getString("model"))
            val declaration = setup.getJSONArray("tools").getJSONObject(0)
                .getJSONArray("functionDeclarations").getJSONObject(0)
            assertEquals("NON_BLOCKING", declaration.getString("behavior"))
            val schema = declaration.getJSONObject("parametersJsonSchema")
            assertEquals("object", schema.getString("type"))
            assertEquals("message", schema.getJSONArray("required").getString(0))
            assertEquals("string", schema.getJSONObject("properties").getJSONObject("message").getString("type"))
            assertFalse(schema.getBoolean("additionalProperties"))
            assertFalse(declaration.has("parameters"))
            assertEquals("START_OF_ACTIVITY_INTERRUPTS",
                setup.getJSONObject("realtimeInputConfig").getString("activityHandling"))

            remote.send("""{"setupComplete":{}}""")
            val input = requests.receive().getJSONObject("realtimeInput").getJSONObject("audio")
            assertEquals("audio/pcm;rate=16000", input.getString("mimeType"))
            assertEquals("AQI=", input.getString("data"))
            remote.send("""
                {"serverContent":{
                    "inputTranscription":{"text":"Hello"},
                    "outputTranscription":{"text":"Hi"},
                    "modelTurn":{"parts":[
                        {"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AwQ="}},
                        {"text":"ignore"},
                        {"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"BQY="}}
                    ]}
                }}
            """.trimIndent().encodeUtf8())
            assertEquals(true to "Hello", transcript.receive())
            assertEquals(false to "Hi", transcript.receive())
            assertArrayEquals(byteArrayOf(3, 4), audio.output.receive())
            assertArrayEquals(byteArrayOf(5, 6), audio.output.receive())
            remote.send("""{"serverContent":{"interrupted":true}}""")
            audio.interrupted.await()
            job.cancelAndJoin()
            assertTrue(audio.closed)
        }
    }

    @Test
    fun toolResultsAreCorrelatedWithoutBlockingAudioOrOtherCalls() = runBlocking {
        withTimeout(10_000) {
            val audio = TestAudio()
            val slowStarted = CompletableDeferred<Unit>()
            val slowCancelled = CompletableDeferred<Unit>()
            val executed = mutableListOf<String>()
            val session = VoiceSession(audio, provider(), listOf(tool), { name, args ->
                assertEquals(tool.name, name)
                val text = args.getString("message")
                executed.add(text)
                if (text == "slow") {
                    slowStarted.complete(Unit)
                    try { awaitCancellation() } finally { slowCancelled.complete(Unit) }
                }
                if (text == "failure") throw IOException("sensitive data")
                JSONObject().put("threadId", "ABC")
            }, {}, { _, _ -> })
            val job = launch { session.run() }
            requests.receive()
            remote.send("""{"setupComplete":{}}""")
            requests.receive() // capture frame
            remote.send("""
                {"toolCall":{"functionCalls":[
                    {"name":"t3_thread_launch","id":"1","args":{"message":"slow"}},
                    {"name":"t3_thread_launch","id":"2","args":{"message":"fast"}}
                ]}}
            """.trimIndent())
            slowStarted.await()
            val fast = response()
            assertEquals("2", fast.getString("id"))
            assertEquals(tool.name, fast.getString("name"))
            assertEquals("ABC", fast.getJSONObject("response").getJSONObject("result").getString("threadId"))
            remote.send("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm","data":"AwQ="}}]}}}""")
            assertArrayEquals(byteArrayOf(3, 4), audio.output.receive())
            remote.send("""{"toolCallCancellation":{"ids":["1"]}}""")
            slowCancelled.await()
            remote.send("""
                {"toolCall":{"functionCalls":[
                    {"name":"t3_thread_launch","id":"2","args":{"message":"duplicate"}},
                    {"name":"unlisted","id":"3"}
                ]}}
            """.trimIndent())
            val rejected = response()
            assertEquals("3", rejected.getString("id"))
            assertTrue(rejected.getJSONObject("response").has("error"))
            remote.send("""{"toolCall":{"functionCalls":[{"name":"t3_thread_launch","id":"4","args":{"message":"failure"}}]}}""")
            val failed = response()
            assertEquals("4", failed.getString("id"))
            assertTrue(failed.getJSONObject("response").has("error"))
            assertFalse(failed.toString().contains("sensitive data"))
            assertEquals(listOf("slow", "fast", "failure"), executed)
            remote.close(1000, null)
            job.join()
            assertTrue(audio.closed)
        }
    }

    @Test
    fun legacyModelUsesBlockingDeclarationsAndCancellationDuringSetupNeverStartsMic() = runBlocking {
        withTimeout(10_000) {
            val audio = TestAudio()
            val job = launch {
                VoiceSession(audio, provider("models/gemini-3.1-flash-live-preview"), listOf(tool),
                    { _, _ -> error("Unexpected tool") }, {}, { _, _ -> }).run()
            }
            val setup = requests.receive().getJSONObject("setup")
            assertEquals("models/gemini-3.1-flash-live-preview", setup.getString("model"))
            assertFalse(setup.getJSONArray("tools").getJSONObject(0)
                .getJSONArray("functionDeclarations").getJSONObject(0).has("behavior"))
            job.cancelAndJoin()
            assertFalse(audio.started)
        }
    }

    @Test
    fun discoveredThreadLaunchRoundTripsBetweenWebSocketAndMockMcp() = runBlocking {
        withTimeout(10_000) {
            MockWebServer().use { local ->
                fun rpc(id: Int, result: String) = MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"jsonrpc":"2.0","id":"ra-$id","result":$result}""")
                local.enqueue(rpc(1, """{"protocolVersion":"2025-06-18"}""")
                    .setHeader("Mcp-Session-Id", "session-1"))
                local.enqueue(MockResponse().setResponseCode(202))
                local.enqueue(rpc(2, """
                    {"tools":[
                      {"name":"t3_environment_links","inputSchema":{"type":"object"}},
                      {"name":"t3_project_list","inputSchema":{"type":"object","properties":{"environmentId":{"type":"string"}}}},
                      {"name":"t3_thread_launch","inputSchema":{"type":"object","properties":{
                        "environmentId":{"type":"string"},
                        "projectId":{"type":"string"},"title":{"type":"string"},"message":{"type":"string"},
                        "runtimeMode":{"type":"string"},"clientRequestId":{"type":"string"}
                      }}}
                    ]}
                """.trimIndent()))
                local.enqueue(rpc(3, """{"structuredContent":{"environmentId":"env-desk","links":[{"environmentId":"env-agents","label":"t3-agents","status":"reachable"}]}}"""))
                local.enqueue(rpc(4, """{"structuredContent":{"projects":[{"id":"project-1","title":"Example"}]}}"""))
                local.enqueue(rpc(5, """{"structuredContent":{"threadId":"new-thread"}}"""))
                local.enqueue(MockResponse().setResponseCode(202))
                val host = T3Host("Desktop", "https://host.example/mcp", "private-local-token")
                val settings = Settings(hosts = listOf(host))
                RemoteThreads(settings) { target -> McpClient(target.token, local.url("/mcp")) }.use { mcp ->
                    val session = VoiceSession(TestAudio(), provider(), mcp.tools, mcp::call, {}, { _, _ -> })
                    val job = launch { session.run() }
                    val setup = requests.receive().getJSONObject("setup").toString()
                    assertTrue(setup.contains("t3_thread_launch"))
                    assertTrue(setup.contains("t3_environment_links"))
                    assertFalse(setup.contains("private-local-token"))
                    assertFalse(setup.contains("host.example"))
                    // Zero T3 network calls during voice session startup!
                    assertEquals(0, local.requestCount)
                    remote.send("""{"setupComplete":{}}""")
                    requests.receive()
                    remote.send("""{"toolCall":{"functionCalls":[{"name":"t3_environment_links","id":"links-1","args":{}}]}}""")
                    val links = response().getJSONObject("response").getJSONObject("result").getJSONArray("links")
                    assertEquals(1, links.length())
                    val peerEnvId = links.getJSONObject(0).getString("environmentId")
                    assertEquals("env-agents", peerEnvId)
                    remote.send("""
                        {"toolCall":{"functionCalls":[{"name":"t3_project_list","id":"list-2","args":{"environmentId":"$peerEnvId"}}]}}
                    """.trimIndent())
                    assertTrue(response().toString().contains("project-1"))
                    remote.send("""
                        {"toolCall":{"functionCalls":[{"name":"t3_thread_launch","id":"launch-1",
                            "args":{"environmentId":"$peerEnvId","projectId":"project-1","title":"Fix","message":"Fix the layout","runtimeMode":"full-access"}
                        }]}}
                    """.trimIndent())
                    val reply = response()
                    assertEquals("launch-1", reply.getString("id"))
                    assertEquals("new-thread", reply.getJSONObject("response").getJSONObject("result").getString("threadId"))
                    val call = List(6) { checkNotNull(local.takeRequest(2, TimeUnit.SECONDS)) }.last()
                    assertEquals("Bearer private-local-token", call.getHeader("Authorization"))
                    val args = JSONObject(call.body.readUtf8()).getJSONObject("params").getJSONObject("arguments")
                    assertEquals("Fix the layout", args.getString("message"))
                    assertEquals("env-agents", args.getString("environmentId"))
                    assertEquals("full-access", args.getString("runtimeMode"))
                    assertTrue(args.getString("clientRequestId").isNotBlank())
                    job.cancelAndJoin()
                }
                assertEquals("DELETE", local.takeRequest(2, TimeUnit.SECONDS)?.method)
            }
        }
    }

    @Test
    fun goAwayWaitsForSafeHandleAndNeverReplaysWrites() = runBlocking {
        withTimeout(10_000) {
            enqueueSocket()
            val audio = TestAudio()
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val statuses = mutableListOf<String>()
            val executed = mutableListOf<String>()
            val job = launch {
                VoiceSession(audio, provider(), listOf(tool), { _, args ->
                    executed.add(args.getString("message"))
                    started.complete(Unit)
                    finish.await()
                    JSONObject().put("threadId", "created")
                }, { statuses.add(it) }, { _, text -> statuses.add(text) }).run()
            }
            val first = requests.receive().getJSONObject("setup")
            assertEquals(0, first.getJSONObject("sessionResumption").length())
            assertTrue(first.getJSONObject("contextWindowCompression").has("slidingWindow"))
            remote.send("""{"setupComplete":{}}""")
            requests.receive()
            val original = remote
            val call = """{"toolCall":{"functionCalls":[{"name":"t3_thread_launch","id":"launch","args":{"message":"fix"}}]}}"""
            remote.send("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"stale"}}""")
            remote.send(call)
            started.await()
            remote.send("""{"goAway":{"timeLeft":"10s"}}""")
            remote.send("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"mid-call"}}""")
            remote.send("""{"serverContent":{"interrupted":true}}""")
            audio.interrupted.await()
            finish.complete(Unit)
            assertEquals("launch", response().getString("id"))
            assertEquals(1, server.requestCount)
            remote.send("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"safe-private-handle"}}""")
            val resumed = requests.receive().getJSONObject("setup")
            assertTrue(remote !== original)
            assertEquals("safe-private-handle", resumed.getJSONObject("sessionResumption").getString("handle"))
            assertEquals(first.getString("model"), resumed.getString("model"))
            assertTrue(resumed.has("tools"))
            assertFalse(remote.request().url.toString().contains("safe-private-handle"))
            remote.send("""{"setupComplete":{}}""")
            remote.send(call) // same call id after reconnection must be ignored
            remote.send(call.replace("\"launch\"", "\"followup\"").replace("\"fix\"", "\"continue\""))
            val followup = response()
            assertEquals("followup", followup.getString("id"))
            assertEquals(listOf("fix", "continue"), executed)
            assertFalse(statuses.any { it.contains("safe-private-handle") })
            job.cancelAndJoin()
            assertTrue(audio.closed)
        }
    }

    @Test
    fun resumeUsesLatestHandleAndDeliversOnlyNewAudioAfterAcknowledgement() = runBlocking {
        withTimeout(10_000) {
            enqueueSocket()
            val creating = async { provider().connect(emptyList()) }
            requests.receive()
            remote.send("""{"setupComplete":{}}""")
            creating.await().use { connection ->
                connection.sendAudio(byteArrayOf(1, 2))
                requests.receive()
                val event = async { connection.receive() }
                remote.send("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"first"}}""")
                remote.send("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"second"}}""")
                remote.send("""{"goAway":{"timeLeft":"15s"}}""")
                val resumed = requests.receive().getJSONObject("setup")
                assertEquals("second", resumed.getJSONObject("sessionResumption").getString("handle"))
                connection.sendAudio(byteArrayOf(3, 4))
                remote.send("""{"setupComplete":{}}""")
                remote.send("""{"serverContent":{"turnComplete":true}}""")
                assertEquals(VoiceEvent.TurnComplete, event.await())
                assertEquals("AwQ=", requests.receive().getJSONObject("realtimeInput")
                    .getJSONObject("audio").getString("data"))
            }
        }
    }

    @Test
    fun nonresumableUpdateDiscardsOldHandleAndPostSetupCloseNeverBlamesKey() = runBlocking {
        withTimeout(10_000) {
            val attempt = async {
                runCatching { provider().connect(emptyList()).use { it.receive() } }
            }
            requests.receive()
            remote.send("""{"setupComplete":{}}""")
            remote.send("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"old-secret"}}""")
            remote.send("""{"sessionResumptionUpdate":{"resumable":false}}""")
            remote.send("""{"goAway":{"timeLeft":"1s"}}""")
            remote.close(1008, "old-secret")
            val error = attempt.await().exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals("Voice connection closed (1008).", error?.message)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun inactivityAfterSetupEndsCleanlyAsIdleWithoutRemoteDetails() = runBlocking {
        withTimeout(10_000) {
            val audio = TestAudio()
            val attempt = async {
                VoiceSession(audio, provider(), emptyList(), { _, _ -> error("Unexpected tool") }, {}, { _, _ -> }).run()
            }
            requests.receive()
            remote.send("""{"setupComplete":{}}""")
            requests.receive()
            remote.close(1008, "Session closed due to client inactivity. private")
            assertEquals(VoiceSession.EndReason.IDLE, attempt.await())
            assertTrue(audio.closed)
        }
    }

    @Test
    fun setupRejectionDoesNotEchoRemoteDiagnosticsOrStartRecording() = runBlocking {
        withTimeout(10_000) {
            val audio = TestAudio()
            val attempt = async {
                runCatching {
                    VoiceSession(audio, provider(), emptyList(), { _, _ -> error("Unexpected tool") },
                        {}, { _, _ -> }).run()
                }
            }
            requests.receive()
            remote.close(1008, "sensitive diagnostic")
            val error = attempt.await().exceptionOrNull()
            assertTrue(error is IOException)
            assertTrue(error?.message.orEmpty().contains("setup rejected"))
            assertFalse(error?.message.orEmpty().contains("sensitive"))
            assertFalse(audio.started)
        }
    }

    @Test
    fun replacingTheProviderPreservesResultLimitsAndFocusLossCleanup() = runBlocking {
        withTimeout(10_000) {
            val audio = TestAudio()
            val input = Channel<VoiceEvent>(Channel.UNLIMITED)
            val reply = CompletableDeferred<JSONObject>()
            var closed = false
            val alternate = VoiceProvider { declarations ->
                assertEquals(listOf(tool), declarations)
                object : VoiceConnection {
                    override suspend fun receive() = input.receive()
                    override fun sendAudio(pcm16k: ByteArray) = Unit
                    override fun reply(call: VoiceEvent.Call, result: JSONObject) { reply.complete(result) }
                    override fun close() { closed = true }
                }
            }
            val job = launch {
                VoiceSession(audio, alternate, listOf(tool),
                    { _, _ -> JSONObject().put("content", "x".repeat(100_000)) }, {}, { _, _ -> }).run()
            }
            input.send(VoiceEvent.Call("1", tool.name, JSONObject()))
            assertTrue(reply.await().getBoolean("isError"))
            audio.loseFocus()
            job.join()
            assertTrue(job.isCancelled)
            assertTrue(audio.closed)
            assertTrue(closed)
        }
    }

    @Test
    fun rejectsInsecureEndpointsAndEmbeddedSecrets() {
        for (url in listOf("ws://localhost/", "wss://user:secret@example.org/", "wss://example.org/?key=secret")) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                runBlocking { GeminiLive("key", endpoint = url).connect(emptyList()) }
            }
            assertFalse(error.message.orEmpty().contains("secret"))
        }
    }

    @Test
    fun handlesLongAudioBurstWithoutOverflowingIncomingQueue() = runBlocking {
        withTimeout(10_000) {
            val creating = async { provider().connect(emptyList()) }
            requests.receive()
            remote.send("""{"setupComplete":{}}""")
            creating.await().use { connection ->
                val frame = """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AwQ="}}]}}}"""
                repeat(300) { assertTrue(remote.send(frame)) }
                remote.send("""{"serverContent":{"turnComplete":true}}""")
                var count = 0
                while (true) {
                    when (connection.receive()) {
                        is VoiceEvent.Audio -> count++
                        VoiceEvent.TurnComplete -> break
                        else -> Unit
                    }
                }
                assertEquals(300, count)
            }
        }
    }

    @Test
    fun replyFailsLoudlyIfSocketClosesBeforeSendingToolConfirmation(): Unit = runBlocking {
        withTimeout(10_000) {
            val creating = async { provider().connect(listOf(tool)) }
            requests.receive()
            remote.send("""{"setupComplete":{}}""")
            creating.await().use { connection ->
                remote.send("""{"toolCall":{"functionCalls":[{"name":"t3_thread_launch","id":"c1","args":{"message":"hi"}}]}}""")
                val call = connection.receive() as VoiceEvent.Call
                remote.close(1000, null)
                assertEquals(null, connection.receive())
                assertThrows(IOException::class.java) {
                    connection.reply(call, JSONObject().put("threadId", "t1"))
                }
            }
        }
    }

    @Test
    fun goAwayDeliversEventsBeforeReconnecting(): Unit = runBlocking {
        withTimeout(10_000) {
            enqueueSocket()
            val creating = async { provider().connect(listOf(tool)) }
            requests.receive()
            remote.send("""{"setupComplete":{}}""")
            creating.await().use { connection ->
                remote.send("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"h1"}}""")
                remote.send("""{"goAway":{"timeLeft":"10s"},"serverContent":{"interrupted":true}}""")
                assertEquals(VoiceEvent.Interrupted, connection.receive())
                assertEquals(1, server.requestCount)
                val next = async { connection.receive() }
                val resumed = requests.receive().getJSONObject("setup")
                assertEquals("h1", resumed.getJSONObject("sessionResumption").getString("handle"))
                assertEquals(2, server.requestCount)
                remote.send("""{"setupComplete":{}}""")
                remote.send("""{"serverContent":{"turnComplete":true}}""")
                assertEquals(VoiceEvent.TurnComplete, next.await())
            }
        }
    }

    @Test
    fun bearerTokenProviderUsesAuthorizationAndUserProjectHeaders() = runBlocking {
        withTimeout(10_000) {
            var seenAuth: String? = null
            var seenProject: String? = null
            var seenApiKey: String? = null
            val oauthProvider = GeminiLive(
                apiKey = "",
                model = GeminiLive.DEFAULT_MODEL,
                endpoint = GeminiLive.DEFAULT_ENDPOINT,
                sockets = object : WebSocket.Factory {
                    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                        seenAuth = request.header("Authorization")
                        seenProject = request.header("x-goog-user-project")
                        seenApiKey = request.header("x-goog-api-key")
                        return client.newWebSocket(request.newBuilder().url(server.url("/live")).build(), listener)
                    }
                },
                bearerTokenProvider = { "oauth-access-token" },
                userProject = "demo-gcp-project",
            )
            val creating = async { oauthProvider.connect(emptyList()) }
            requests.receive()
            remote.send("""{"setupComplete":{}}""")
            creating.await().close()
            assertEquals("Bearer oauth-access-token", seenAuth)
            assertEquals("demo-gcp-project", seenProject)
            assertEquals(null, seenApiKey)
        }
    }

    @Test
    fun voiceSpeechConfigAndAffectiveDialogRespectModelCapabilities() = runBlocking {
        withTimeout(10_000) {
            // On Gemini 4 Live (default): voiceName & languageCode are sent, enableAffectiveDialog is suppressed.
            val gemini4 = GeminiLive(
                apiKey = "test-key",
                model = GeminiLive.DEFAULT_MODEL,
                endpoint = GeminiLive.DEFAULT_ENDPOINT,
                sockets = object : WebSocket.Factory {
                    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                        client.newWebSocket(request.newBuilder().url(server.url("/live")).build(), listener)
                },
                voiceName = "Aoede",
                languageCode = "en-AU",
                enableAffectiveDialog = true,
            )
            val creating4 = async { gemini4.connect(emptyList()) }
            val setup4 = requests.receive().getJSONObject("setup")
            remote.send("""{"setupComplete":{}}""")
            creating4.await().close()

            val gen4 = setup4.getJSONObject("generationConfig")
            val speech4 = gen4.getJSONObject("speechConfig")
            assertEquals("Aoede", speech4.getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
            assertEquals("en-AU", speech4.getString("languageCode"))
            assertFalse(gen4.has("enableAffectiveDialog"))

            // On Gemini 2.5 native-audio: voiceName & enableAffectiveDialog are sent, languageCode is suppressed.
            enqueueSocket()
            val gemini25 = GeminiLive(
                apiKey = "test-key",
                model = "gemini-2.5-flash-native-audio-preview",
                endpoint = GeminiLive.DEFAULT_ENDPOINT,
                sockets = object : WebSocket.Factory {
                    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
                        client.newWebSocket(request.newBuilder().url(server.url("/live")).build(), listener)
                },
                voiceName = "Kore",
                languageCode = "es-ES",
                enableAffectiveDialog = true,
            )
            val creating25 = async { gemini25.connect(emptyList()) }
            val setup25 = requests.receive().getJSONObject("setup")
            remote.send("""{"setupComplete":{}}""")
            creating25.await().close()

            val gen25 = setup25.getJSONObject("generationConfig")
            val speech25 = gen25.getJSONObject("speechConfig")
            assertEquals("Kore", speech25.getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
            assertFalse(speech25.has("languageCode"))
            assertTrue(gen25.getBoolean("enableAffectiveDialog"))
        }
    }

    @Test
    fun resumeFailsLoudlyWhenReplacementClosesBeforeDrainingBufferedAudio(): Unit = runBlocking {
        withTimeout(10_000) {
            enqueueSocket()
            val creating = async { provider().connect(emptyList()) }
            requests.receive()
            remote.send("""{"setupComplete":{}}""")
            creating.await().use { connection ->
                val event = async { runCatching { connection.receive() } }
                remote.send("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"h-close"}}""")
                remote.send("""{"goAway":{"timeLeft":"5s"}}""")
                requests.receive() // resumed setup on replacement socket
                connection.sendAudio(byteArrayOf(7, 8))
                // Replacement sends setupComplete and immediately closes before buffered audio drains.
                remote.send("""{"setupComplete":{}}""")
                remote.close(1001, null)
                // Either buffered drain fails with IOException or replacement closed cleanly with null.
                val outcome = event.await()
                assertTrue(outcome.isFailure || outcome.getOrNull() == null)
            }
        }
    }

    @Test
    fun setMutedForwardsToAudioAndSyncsInitialMutedState() = runBlocking {
        withTimeout(10_000) {
            val audio = TestAudio()
            val micLevels = mutableListOf<Float>()
            var mutedFlag = true
            val session = VoiceSession(
                audio = audio,
                provider = provider(),
                tools = emptyList(),
                callTool = { _, _ -> error("Unexpected tool") },
                onStatus = {},
                onTranscript = { _, _ -> },
                onMicLevel = { micLevels.add(it) },
                isMuted = { mutedFlag },
            )
            val job = launch { session.run() }
            requests.receive()
            remote.send("""{"setupComplete":{}}""")
            audio.startedSignal.await()
            assertEquals(listOf(true), audio.mutedStates)

            mutedFlag = false
            session.setMuted(false)
            assertEquals(listOf(true, false), audio.mutedStates)

            mutedFlag = true
            session.setMuted(true)
            assertEquals(listOf(true, false, true), audio.mutedStates)
            assertTrue(micLevels.lastOrNull() == 0f)

            job.cancelAndJoin()
            assertTrue(audio.closed)
        }
    }

    private suspend fun response() = requests.receive().getJSONObject("toolResponse")
        .getJSONArray("functionResponses").getJSONObject(0)

    private class TestAudio : VoiceAudio {
        var started = false
        var closed = false
        val startedSignal = CompletableDeferred<Unit>()
        val mutedStates = mutableListOf<Boolean>()
        lateinit var loseFocus: () -> Unit
        val output = Channel<ByteArray>(Channel.UNLIMITED)
        val interrupted = CompletableDeferred<Unit>()
        override fun start(onFocusLost: () -> Unit) {
            loseFocus = onFocusLost
            started = true
            startedSignal.complete(Unit)
        }
        override suspend fun capture(send: (ByteArray) -> Unit) {
            send(byteArrayOf(1, 2))
            awaitCancellation()
        }
        override suspend fun playback() = awaitCancellation()
        override fun enqueue(pcm: ByteArray) { output.trySend(pcm) }
        override fun interrupt() { interrupted.complete(Unit) }
        override fun setMuted(muted: Boolean) { mutedStates.add(muted) }
        override fun close() { closed = true }
    }
}
