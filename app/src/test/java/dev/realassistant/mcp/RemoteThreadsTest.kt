package dev.realassistant.mcp

import dev.realassistant.runtime.Settings
import dev.realassistant.runtime.T3Host
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteThreadsTest {
    @get:Rule val server = MockWebServer()
    @get:Rule val tempDir = TemporaryFolder()

    private val host = T3Host("Desktop", "https://example.org/mcp", "private-session")

    private fun rpc(number: Int, result: String) = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody("""{"jsonrpc":"2.0","id":"ra-$number","result":$result}""")

    private fun result(number: Int, value: String) =
        server.enqueue(rpc(number, """{"structuredContent":$value}"""))

    private fun prepare() {
        server.enqueue(rpc(1, """{"protocolVersion":"2025-06-18"}""").setHeader("Mcp-Session-Id", "demo"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(
            rpc(
                2,
                """
                {"tools":[
                  {"name":"t3_environment_links","inputSchema":{"type":"object"}},
                  {"name":"t3_project_list","inputSchema":{"type":"object","properties":{"environmentId":{"type":"string"},"limit":{"type":"integer"}}}},
                  {"name":"t3_thread_organize","inputSchema":{"type":"object","properties":{
                    "environmentId":{"type":"string"},"threadId":{"type":"string"},"settled":{"type":"boolean"}}}},
                  {"name":"t3_thread_launch","inputSchema":{"type":"object","properties":{
                    "environmentId":{"type":"string"},"projectId":{"type":"string"},"title":{"type":"string"},
                    "message":{"type":"string"},"runtimeMode":{"type":"string"},"clientRequestId":{"type":"string"}}}},
                  {"name":"t3_thread_send","inputSchema":{"type":"object","properties":{
                    "environmentId":{"type":"string"},"threadId":{"type":"string"},"message":{"type":"string"},"clientRequestId":{"type":"string"}}}}
                ]}
                """.trimIndent(),
            ),
        )
    }

    @Test fun ordinaryConversationMakesZeroNetworkCallsAndUsesCachedTools() = runBlocking {
        RemoteThreads(Settings()).use { assertTrue(it.tools.isEmpty()) }

        val cacheFile = File(tempDir.root, "mcp_tools_cache.json")
        RemoteThreads(Settings(hosts = listOf(host)), cacheFile = cacheFile) {
            error("Unexpected T3 connection at startup")
        }.use { remote ->
            val declarations = remote.tools.joinToString()
            assertFalse(declarations.contains(host.token))
            assertFalse(declarations.contains(host.url))
            assertFalse(declarations.contains(host.name))
            assertTrue(remote.tools.any { it.name == "t3_environment_links" })
            assertTrue(remote.tools.any { it.name == "t3_thread_list" })
            assertTrue(remote.tools.any { it.name == "t3_thread_search" })
            assertTrue(remote.tools.any { it.name == "t3_thread_organize" })
        }
        assertEquals(0, server.requestCount)

        // First real tool call writes the live server catalogue to cacheFile.
        prepare()
        result(3, """{"projects":[{"id":"p1","title":"Demo"}]}""")
        server.enqueue(MockResponse())
        RemoteThreads(Settings(hosts = listOf(host)), cacheFile = cacheFile) { target ->
            McpClient(target.token, server.url("/mcp"))
        }.use { remote ->
            val res = remote.call("t3_project_list", JSONObject())
            assertFalse(res.optBoolean("isError"))
        }
        assertTrue(cacheFile.isFile)

        // Subsequent session reads the cached live tool list without touching the network.
        RemoteThreads(Settings(hosts = listOf(host)), cacheFile = cacheFile) {
            error("Unexpected T3 connection when loading cache")
        }.use { remote ->
            assertEquals(
                listOf("t3_environment_links", "t3_project_list", "t3_thread_organize", "t3_thread_launch", "t3_thread_send"),
                remote.tools.map { it.name },
            )
        }
    }

    @Test fun oneToOnePassThroughForwardsAllParamsAndRoutesLocalVsLinkedEnvironmentId() = runBlocking {
        prepare()
        result(
            3,
            """{"environmentId":"env-local","links":[
                {"environmentId":"env-agents","label":"t3-agents","status":"reachable"}
            ]}""",
        )
        result(4, """{"threadId":"thr-1","settled":true}""")
        result(5, """{"threadId":"thr-2","runId":"run-2"}""")
        server.enqueue(MockResponse())

        RemoteThreads(Settings(hosts = listOf(host))) { target ->
            McpClient(target.token, server.url("/mcp"))
        }.use { remote ->
            val links = remote.call("t3_environment_links", JSONObject())
            assertEquals("env-local", links.getString("environmentId"))

            // Local environmentId is stripped so the connected host executes locally; boolean param passes through 1-to-1.
            val org = remote.call(
                "t3_thread_organize",
                JSONObject().put("environmentId", "env-local").put("threadId", "thr-1").put("settled", true),
            )
            assertTrue(org.getBoolean("settled"))

            // Linked environmentId is forwarded unchanged, runtimeMode passes through, clientRequestId is auto-added.
            val launch = remote.callDetailed(
                "t3_thread_launch",
                JSONObject()
                    .put("environmentId", "env-agents")
                    .put("projectId", "proj-1")
                    .put("title", "Deploy")
                    .put("runtimeMode", "full-access"),
            )
            assertEquals("run-2", launch.response.getString("runId"))
            assertTrue(launch.appAddedArgs.getString("clientRequestId").isNotBlank())
        }

        val requests = List(6) { checkNotNull(server.takeRequest(1, TimeUnit.SECONDS)) }
        val ops = requests.drop(3).map { JSONObject(it.body.readUtf8()).getJSONObject("params") }
        assertEquals(listOf("t3_environment_links", "t3_thread_organize", "t3_thread_launch"), ops.map { it.getString("name") })

        val orgArgs = ops[1].getJSONObject("arguments")
        assertFalse(orgArgs.has("environmentId"))
        assertTrue(orgArgs.getBoolean("settled"))

        val launchArgs = ops[2].getJSONObject("arguments")
        assertEquals("env-agents", launchArgs.getString("environmentId"))
        assertEquals("full-access", launchArgs.getString("runtimeMode"))
        assertTrue(launchArgs.getString("clientRequestId").isNotBlank())
    }

    @Test fun revokedConnectionReturnsReconnectErrorWithoutFallingBack() = runBlocking {
        val second = T3Host("Second", "https://elsewhere.example/mcp", "different-token")
        server.enqueue(MockResponse().setResponseCode(401))
        RemoteThreads(Settings(hosts = listOf(host, second))) { target ->
            McpClient(target.token, server.url("/mcp"))
        }.use { remote ->
            val result = remote.call("t3_project_list", JSONObject().put("host", "Second"))
            assertTrue(result.getBoolean("isError"))
            assertTrue(result.getString("message").contains("Reconnect"))
            assertEquals("Bearer different-token", server.takeRequest().getHeader("Authorization"))
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun nullOptionalArgumentsAreStrippedBeforeForwardingToMcp() = runBlocking {
        prepare()
        result(3, """{"projects":[]}""")
        server.enqueue(MockResponse())
        RemoteThreads(Settings(hosts = listOf(host))) { target ->
            McpClient(target.token, server.url("/mcp"))
        }.use { remote ->
            val args = JSONObject().put("environmentId", JSONObject.NULL).put("limit", JSONObject.NULL)
            val reply = remote.call("t3_project_list", args)
            assertFalse(reply.optBoolean("isError"))
        }
        val requests = List(4) { checkNotNull(server.takeRequest(1, TimeUnit.SECONDS)) }
        val sentArgs = JSONObject(requests.last().body.readUtf8()).getJSONObject("params").getJSONObject("arguments")
        assertFalse(sentArgs.has("environmentId"))
        assertFalse(sentArgs.has("limit"))
    }

    @Test fun threadListWithoutEnvironmentIdFansOutInParallelWithRoundRobinAndStatus() = runBlocking {
        val desktopThreads = JSONArray().apply {
            for (i in 1..15) {
                put(
                    JSONObject()
                        .put("threadId", "thr-desk-$i")
                        .put("title", "Desktop task $i")
                        .put("status", if (i == 1) "running" else "idle")
                        .put("waitingForInput", i == 2)
                        .put("settled", false)
                        .put("updatedAt", "2026-12-16T12:00:00Z"),
                )
            }
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val raw = request.body.readUtf8()
                if (raw.isBlank()) return MockResponse()
                val req = JSONObject(raw)
                val id = req.optString("id")
                val method = req.optString("method")
                fun ok(result: String) = MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"jsonrpc":"2.0","id":"$id","result":$result}""")
                return when (method) {
                    "initialize" -> ok("""{"protocolVersion":"2025-06-18"}""").setHeader("Mcp-Session-Id", "demo")
                    "notifications/initialized" -> MockResponse().setResponseCode(202)
                    "tools/list" -> ok(
                        """
                        {"tools":[
                          {"name":"t3_environment_links","inputSchema":{"type":"object"}},
                          {"name":"t3_thread_list","inputSchema":{"type":"object","properties":{
                            "environmentId":{"type":"string"},"allProjects":{"type":"boolean"},
                            "statuses":{"type":"array"},"limit":{"type":"integer"}}}}
                        ]}
                        """.trimIndent(),
                    )
                    "tools/call" -> {
                        val params = req.getJSONObject("params")
                        val toolName = params.getString("name")
                        val args = params.optJSONObject("arguments") ?: JSONObject()
                        when (toolName) {
                            "t3_environment_links" -> ok(
                                """{"structuredContent":{"environmentId":"env-desk","links":[
                                    {"environmentId":"env-agents","label":"t3-agents","status":"reachable"},
                                    {"environmentId":"env-laptop","label":"thinkpad","status":"offline"}
                                ]}}""",
                            )
                            "t3_thread_list" -> {
                                assertTrue(args.getBoolean("allProjects"))
                                if (args.optString("environmentId") == "env-agents") {
                                    ok(
                                        """{"structuredContent":{"threads":[
                                            {"threadId":"thr-peer-1","title":"Agent build","status":"running","waitingForInput":true,"updatedAt":"2026-12-16T12:05:00Z"}
                                        ]}}""",
                                    )
                                } else {
                                    ok("""{"structuredContent":{"threads":$desktopThreads}}""")
                                }
                            }
                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        RemoteThreads(Settings(hosts = listOf(host))) { target ->
            McpClient(target.token, server.url("/mcp"))
        }.use { remote ->
            val res = remote.call(
                "t3_thread_list",
                JSONObject().put("statuses", JSONArray().put("running")).put("limit", 5),
            )
            assertFalse(res.optBoolean("isError"))
            val threads = res.getJSONArray("threads")
            assertEquals(5, threads.length())
            val byId = (0 until threads.length()).associate {
                val row = threads.getJSONObject(it)
                row.getString("threadId") to row
            }
            assertTrue("thr-peer-1" in byId)
            assertTrue("thr-desk-1" in byId)
            assertEquals("env-agents", byId.getValue("thr-peer-1").getString("environmentId"))
            assertEquals("t3-agents", byId.getValue("thr-peer-1").getString("environmentLabel"))
            assertEquals("running", byId.getValue("thr-peer-1").getString("status"))
            assertTrue(byId.getValue("thr-peer-1").getBoolean("waitingForInput"))
            assertEquals("env-desk", byId.getValue("thr-desk-1").getString("environmentId"))
            assertEquals("Desktop", byId.getValue("thr-desk-1").getString("environmentLabel"))

            val envs = res.getJSONArray("searchedEnvironments")
            assertEquals(3, envs.length())
            assertEquals("offline", envs.getJSONObject(2).getString("status"))
        }

        // Total failure returns isError=true instead of empty success.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(401)
        }
        RemoteThreads(Settings(hosts = listOf(host))) { target ->
            McpClient(target.token, server.url("/mcp"))
        }.use { remote ->
            val failed = remote.call("t3_thread_list", JSONObject())
            assertTrue(failed.getBoolean("isError"))
            assertEquals(1, failed.getJSONArray("searchedEnvironments").length())
        }
    }

    @Test fun threadSearchWithoutEnvironmentIdFansOutAndEnrichesWithLiveStatus() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val raw = request.body.readUtf8()
                if (raw.isBlank()) return MockResponse()
                val req = JSONObject(raw)
                val id = req.optString("id")
                val method = req.optString("method")
                fun ok(result: String) = MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"jsonrpc":"2.0","id":"$id","result":$result}""")
                return when (method) {
                    "initialize" -> ok("""{"protocolVersion":"2025-06-18"}""").setHeader("Mcp-Session-Id", "demo")
                    "notifications/initialized" -> MockResponse().setResponseCode(202)
                    "tools/list" -> ok(
                        """
                        {"tools":[
                          {"name":"t3_environment_links","inputSchema":{"type":"object"}},
                          {"name":"t3_thread_search","inputSchema":{"type":"object","properties":{"environmentId":{"type":"string"},"query":{"type":"string"},"limit":{"type":"integer"}}}},
                          {"name":"t3_thread_list","inputSchema":{"type":"object","properties":{"environmentId":{"type":"string"},"allProjects":{"type":"boolean"},"limit":{"type":"integer"}}}},
                          {"name":"t3_thread_read","inputSchema":{"type":"object","properties":{"environmentId":{"type":"string"},"threadId":{"type":"string"},"limit":{"type":"integer"},"runLimit":{"type":"integer"}}}}
                        ]}
                        """.trimIndent(),
                    )
                    "tools/call" -> {
                        val params = req.getJSONObject("params")
                        val toolName = params.getString("name")
                        val args = params.optJSONObject("arguments") ?: JSONObject()
                        val env = args.optString("environmentId")
                        when (toolName) {
                            "t3_environment_links" -> ok(
                                """{"structuredContent":{"environmentId":"env-desk","links":[
                                    {"environmentId":"env-agents","label":"t3-agents","status":"reachable"}
                                ]}}""",
                            )
                            "t3_thread_search" -> {
                                // Note: T3 Code's real t3_thread_search omits status fields!
                                if (env == "env-agents") {
                                    ok("""{"structuredContent":{"matches":[{"threadId":"thr-peer-old","projectId":"p2","title":"Old peer deploy","source":"title"}]}}""")
                                } else {
                                    ok("""{"structuredContent":{"matches":[{"threadId":"thr-desk-recent","projectId":"p1","title":"Recent desktop deploy","source":"title"}]}}""")
                                }
                            }
                            "t3_thread_list" -> {
                                if (env == "env-agents") {
                                    // Peer's older match is NOT in the recent list page -> must fall back to t3_thread_read!
                                    ok("""{"structuredContent":{"threads":[]}}""")
                                } else {
                                    ok(
                                        """{"structuredContent":{"threads":[
                                            {"threadId":"thr-desk-recent","status":"running","waitingForInput":false,"settled":false,"updatedAt":"2026-12-16T12:10:00Z"}
                                        ]}}""",
                                    )
                                }
                            }
                            "t3_thread_read" -> {
                                assertEquals("thr-peer-old", args.getString("threadId"))
                                assertEquals("env-agents", env)
                                assertEquals(1, args.getInt("limit"))
                                assertEquals(1, args.getInt("runLimit"))
                                ok(
                                    """{"structuredContent":{"thread":{
                                        "threadId":"thr-peer-old","status":"idle","settled":true,"pendingRequestCount":1,"updatedAt":"2026-12-15T09:00:00Z"
                                    }}}""",
                                )
                            }
                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        RemoteThreads(Settings(hosts = listOf(host))) { target ->
            McpClient(target.token, server.url("/mcp"))
        }.use { remote ->
            val res = remote.call("t3_thread_search", JSONObject().put("query", "deploy"))
            assertFalse(res.optBoolean("isError"))
            val matches = res.getJSONArray("matches")
            assertEquals(2, matches.length())
            val byId = (0 until matches.length()).associate {
                val row = matches.getJSONObject(it)
                row.getString("threadId") to row
            }

            val desk = byId.getValue("thr-desk-recent")
            assertEquals("running", desk.getString("status"))
            assertEquals("Desktop", desk.getString("environmentLabel"))
            assertEquals("env-desk", desk.getString("environmentId"))

            val peer = byId.getValue("thr-peer-old")
            assertEquals("idle", peer.getString("status"))
            assertTrue(peer.getBoolean("settled"))
            assertEquals(1, peer.getInt("pendingRequestCount"))
            assertEquals("t3-agents", peer.getString("environmentLabel"))
            assertEquals("env-agents", peer.getString("environmentId"))

            // Single-environment targeted search also enriches live status!
            val single = remote.call(
                "t3_thread_search",
                JSONObject().put("query", "deploy").put("environmentId", "env-agents"),
            )
            assertFalse(single.optBoolean("isError"))
            assertEquals("idle", single.getJSONArray("matches").getJSONObject(0).getString("status"))
        }
    }

    @Test fun directPairedHostOverridesExpiredLinkedRouteInFanOutAndFollowUp() = runBlocking {
        val hostB = T3Host("BuildBox", "https://build.example.org/mcp", "session-b")
        val callsToB = mutableListOf<JSONObject>()
        val serverB = MockWebServer()
        serverB.start()
        try {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val raw = request.body.readUtf8()
                    if (raw.isBlank()) return MockResponse()
                    val req = JSONObject(raw)
                    val id = req.optString("id")
                    fun ok(result: String) = MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"jsonrpc":"2.0","id":"$id","result":$result}""")
                    return when (req.optString("method")) {
                        "initialize" -> ok("""{"protocolVersion":"2025-06-18"}""").setHeader("Mcp-Session-Id", "sess-a")
                        "notifications/initialized" -> MockResponse().setResponseCode(202)
                        "tools/list" -> ok(
                            """{"tools":[
                              {"name":"t3_environment_links","inputSchema":{"type":"object"}},
                              {"name":"t3_thread_list","inputSchema":{"type":"object","properties":{"environmentId":{"type":"string"},"allProjects":{"type":"boolean"},"limit":{"type":"integer"}}}},
                              {"name":"t3_thread_read","inputSchema":{"type":"object","properties":{"environmentId":{"type":"string"},"threadId":{"type":"string"}}}}
                            ]}""",
                        )
                        "tools/call" -> {
                            val name = req.getJSONObject("params").getString("name")
                            when (name) {
                                // Host A believes Host B's link is expired!
                                "t3_environment_links" -> ok(
                                    """{"structuredContent":{"environmentId":"env-a","links":[
                                        {"environmentId":"env-b","label":"BuildBox","status":"expired"}
                                    ]}}""",
                                )
                                "t3_thread_list" -> ok("""{"structuredContent":{"threads":[{"threadId":"thr-a","title":"From A","status":"idle"}],"nextCursor":42}}""")
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            serverB.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val raw = request.body.readUtf8()
                    if (raw.isBlank()) return MockResponse()
                    val req = JSONObject(raw)
                    val id = req.optString("id")
                    fun ok(result: String) = MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"jsonrpc":"2.0","id":"$id","result":$result}""")
                    return when (req.optString("method")) {
                        "initialize" -> ok("""{"protocolVersion":"2025-06-18"}""").setHeader("Mcp-Session-Id", "sess-b")
                        "notifications/initialized" -> MockResponse().setResponseCode(202)
                        "tools/list" -> ok(
                            """{"tools":[
                              {"name":"t3_environment_links","inputSchema":{"type":"object"}},
                              {"name":"t3_thread_list","inputSchema":{"type":"object","properties":{"environmentId":{"type":"string"},"allProjects":{"type":"boolean"},"limit":{"type":"integer"}}}},
                              {"name":"t3_thread_read","inputSchema":{"type":"object","properties":{"environmentId":{"type":"string"},"threadId":{"type":"string"}}}}
                            ]}""",
                        )
                        "tools/call" -> {
                            val params = req.getJSONObject("params")
                            synchronized(callsToB) { callsToB.add(params) }
                            when (params.getString("name")) {
                                "t3_environment_links" -> ok("""{"structuredContent":{"environmentId":"env-b","links":[]}}""")
                                "t3_thread_list" -> ok("""{"structuredContent":{"threads":[{"threadId":"thr-b","title":"From B","status":"running"}]}}""")
                                "t3_thread_read" -> ok("""{"structuredContent":{"thread":{"threadId":"thr-b","status":"running"}}}""")
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            RemoteThreads(Settings(hosts = listOf(host, hostB))) { target ->
                val url = if (target == host) server.url("/mcp") else serverB.url("/mcp")
                McpClient(target.token, url)
            }.use { remote ->
                val list = remote.call("t3_thread_list", JSONObject())
                assertFalse(list.optBoolean("isError"))
                val ids = (0 until list.getJSONArray("threads").length()).map {
                    list.getJSONArray("threads").getJSONObject(it).getString("threadId")
                }.toSet()
                assertEquals(setOf("thr-a", "thr-b"), ids)
                val envs = list.getJSONArray("searchedEnvironments")
                assertEquals(2, envs.length())
                assertEquals(42, envs.getJSONObject(0).getInt("nextCursor"))

                // Follow-up targeting env-b must go directly to serverB with local environmentId stripped!
                val read = remote.call("t3_thread_read", JSONObject().put("environmentId", "env-b").put("threadId", "thr-b"))
                assertFalse(read.optBoolean("isError"))
                val readCall = callsToB.last { it.getString("name") == "t3_thread_read" }
                assertFalse(readCall.getJSONObject("arguments").has("environmentId"))
            }
        } finally {
            serverB.shutdown()
        }
    }

    @Test fun stalledStatusEnrichmentPreservesSuccessfulSearchMatches() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val raw = request.body.readUtf8()
                if (raw.isBlank()) return MockResponse()
                val req = JSONObject(raw)
                val id = req.optString("id")
                fun ok(result: String) = MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"jsonrpc":"2.0","id":"$id","result":$result}""")
                return when (req.optString("method")) {
                    "initialize" -> ok("""{"protocolVersion":"2025-06-18"}""").setHeader("Mcp-Session-Id", "demo")
                    "notifications/initialized" -> MockResponse().setResponseCode(202)
                    "tools/list" -> ok(
                        """{"tools":[
                          {"name":"t3_environment_links","inputSchema":{"type":"object"}},
                          {"name":"t3_thread_search","inputSchema":{"type":"object","properties":{"query":{"type":"string"},"limit":{"type":"integer"}}}},
                          {"name":"t3_thread_list","inputSchema":{"type":"object","properties":{"allProjects":{"type":"boolean"},"limit":{"type":"integer"}}}}
                        ]}""",
                    )
                    "tools/call" -> {
                        when (req.getJSONObject("params").getString("name")) {
                            "t3_environment_links" -> ok("""{"structuredContent":{"environmentId":"env-desk","links":[]}}""")
                            "t3_thread_search" -> ok("""{"structuredContent":{"matches":[{"threadId":"thr-1","title":"Fast search hit"}]}}""")
                            // Stall enrichment well beyond enrichTimeoutMs!
                            "t3_thread_list" -> ok("""{"structuredContent":{"threads":[]}}""").setBodyDelay(2, TimeUnit.SECONDS)
                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        RemoteThreads(Settings(hosts = listOf(host)), enrichTimeoutMs = 150L) { target ->
            McpClient(target.token, server.url("/mcp"))
        }.use { remote ->
            val res = remote.call("t3_thread_search", JSONObject().put("query", "fast"))
            assertFalse(res.optBoolean("isError"))
            val matches = res.getJSONArray("matches")
            assertEquals(1, matches.length())
            assertEquals("thr-1", matches.getJSONObject(0).getString("threadId"))
        }
    }

    @Test fun tracksAndClearsAuthRequiredEndpointsAcrossSingleAndMultiEnvCalls() = runBlocking {
        RemoteThreads.authRequiredEndpoints.clear()
        val endpointKey = host.endpoint.toString()
        try {
            // 1. Single-call SignInRequired records endpoint.
            server.enqueue(MockResponse().setResponseCode(401))
            RemoteThreads(Settings(hosts = listOf(host))) { target ->
                McpClient(target.token, server.url("/mcp"))
            }.use { remote ->
                val res = remote.call("t3_project_list", JSONObject())
                assertTrue(res.getBoolean("isError"))
                assertTrue(endpointKey in RemoteThreads.authRequiredEndpoints)
            }

            // 2. Subsequent successful RPC clears endpoint.
            prepare()
            result(3, """{"projects":[]}""")
            server.enqueue(MockResponse())
            RemoteThreads(Settings(hosts = listOf(host))) { target ->
                McpClient(target.token, server.url("/mcp"))
            }.use { remote ->
                val res = remote.call("t3_project_list", JSONObject())
                assertFalse(res.optBoolean("isError"))
                assertFalse(endpointKey in RemoteThreads.authRequiredEndpoints)
            }

            // 3. Multi-env thread list / discovery SignInRequired records endpoint.
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(401)
            }
            RemoteThreads(Settings(hosts = listOf(host))) { target ->
                McpClient(target.token, server.url("/mcp"))
            }.use { remote ->
                val res = remote.call("t3_thread_list", JSONObject())
                assertTrue(res.getBoolean("isError"))
                assertTrue(endpointKey in RemoteThreads.authRequiredEndpoints)
            }

            // 4. Multi-env thread search SignInRequired records endpoint after clearing.
            RemoteThreads.authRequiredEndpoints.clear()
            RemoteThreads(Settings(hosts = listOf(host))) { target ->
                McpClient(target.token, server.url("/mcp"))
            }.use { remote ->
                val res = remote.call("t3_thread_search", JSONObject().put("query", "deploy"))
                assertTrue(res.getBoolean("isError"))
                assertTrue(endpointKey in RemoteThreads.authRequiredEndpoints)
            }
        } finally {
            RemoteThreads.authRequiredEndpoints.clear()
        }
    }

    @Test fun perHostToolCacheMergesCataloguesAcrossPairedHosts() = runBlocking {
        val hostB = T3Host("Second", "https://second.example.org/mcp", "token-b")
        val cacheFile = File(tempDir.root, "mcp_tools_cache_multi.json")
        val serverB = MockWebServer()
        serverB.start()
        try {
            server.enqueue(rpc(1, """{"protocolVersion":"2025-06-18"}""").setHeader("Mcp-Session-Id", "sa"))
            server.enqueue(MockResponse().setResponseCode(202))
            server.enqueue(rpc(2, """{"tools":[{"name":"t3_alpha","inputSchema":{"type":"object"}}]}"""))
            server.enqueue(rpc(3, """{"structuredContent":{"ok":true}}"""))
            server.enqueue(MockResponse())

            serverB.enqueue(rpc(1, """{"protocolVersion":"2025-06-18"}""").setHeader("Mcp-Session-Id", "sb"))
            serverB.enqueue(MockResponse().setResponseCode(202))
            serverB.enqueue(rpc(2, """{"tools":[{"name":"t3_beta","inputSchema":{"type":"object"}}]}"""))
            serverB.enqueue(rpc(3, """{"structuredContent":{"ok":true}}"""))
            serverB.enqueue(MockResponse())

            val cfg = Settings(hosts = listOf(host, hostB))
            RemoteThreads(cfg, cacheFile = cacheFile) { target ->
                McpClient(target.token, if (target == host) server.url("/mcp") else serverB.url("/mcp"))
            }.use { remote ->
                assertFalse(remote.call("t3_alpha", JSONObject().put("host", "Desktop")).optBoolean("isError"))
                assertFalse(remote.call("t3_beta", JSONObject().put("host", "Second")).optBoolean("isError"))
            }

            // Next session loads BOTH hosts' tools from cache with zero network calls!
            RemoteThreads(cfg, cacheFile = cacheFile) {
                error("Unexpected network call when loading multi-host cache")
            }.use { remote ->
                assertEquals(setOf("t3_alpha", "t3_beta"), remote.tools.map { it.name }.toSet())
            }
        } finally {
            serverB.shutdown()
        }
    }
}
