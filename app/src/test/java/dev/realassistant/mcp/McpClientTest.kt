package dev.realassistant.mcp

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

class McpClientTest {
    @get:Rule val server = MockWebServer()

    private fun client() = McpClient("test.session", server.url("/mcp"))
    private fun response(id: Int, result: String) = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody("""{"jsonrpc":"2.0","id":"ra-$id","result":$result}""")

    private fun handshake(first: Int = 1) {
        server.enqueue(response(first, """{"protocolVersion":"2025-06-18"}""")
            .setHeader("Mcp-Session-Id", "session-$first"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(response(first + 1, """
            {"tools":[
              {"name":"t3_project_delete"},
              {"name":"t3_thread_launch","description":"Launch","inputSchema":{
                "type":"object","properties":{
                  "projectId":{"type":"string"},"title":{"type":"string"},"message":{"type":"string"},
                  "environmentId":{"type":"string"},"runtimeMode":{},"modelSelection":{}
                },"required":["title"]}}
            ],"nextCursor":"p2"}
        """.trimIndent()))
        server.enqueue(response(first + 2, """
            {"tools":[{"name":"t3_thread_read","inputSchema":{
              "type":"object","properties":{"threadId":{"type":"string"},"limit":{"type":"integer"}},
              "required":["threadId"]}}]}
        """.trimIndent()))
    }

    @Test fun expiredSessionIsReinitializedWithoutTheStaleHeader() = runBlocking {
        handshake()
        server.enqueue(MockResponse().setResponseCode(404))
        handshake(first = 5)
        server.enqueue(response(8, """{"structuredContent":{"threadId":"created"}}"""))
        server.enqueue(MockResponse())
        client().use { mcp ->
            val args = JSONObject("""{"projectId":"p","title":"Test","message":"Sample"}""")
            val result = mcp.call("t3_thread_launch", args)
            assertEquals("created", result.getString("threadId"))
        }
        val requests = List(10) { requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
        assertEquals("session-1", requests[4].getHeader("Mcp-Session-Id"))
        assertNull(requests[5].getHeader("Mcp-Session-Id"))
        assertEquals("session-5", requests[9].getHeader("Mcp-Session-Id"))
    }

    @Test fun ambiguousLaunchFailureIsNeverRetried() = runBlocking {
        handshake()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse())
        client().use { mcp ->
            val args = JSONObject("""{"projectId":"p","title":"Test","message":"Sample"}""")
            val failure = runCatching { mcp.call("t3_thread_launch", args) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun handshakeAndDiscoveryAreSharedAndAllAdvertisedRemoteToolsPassThrough() = runBlocking {
        handshake()
        server.enqueue(response(4, """{"structuredContent":{"threadId":"created"}}"""))
        server.enqueue(MockResponse().setResponseCode(202))
        client().use { mcp ->
            val catalogues = List(3) { async { mcp.tools() } }.awaitAll()
            assertTrue(catalogues.all { it === catalogues.first() })
            val tools = catalogues.first()
            assertEquals(listOf("t3_project_delete", "t3_thread_launch", "t3_thread_read"), tools.map { it.name })
            assertEquals(
                setOf("projectId", "title", "message", "environmentId", "runtimeMode", "modelSelection"),
                tools[1].schema.getJSONObject("properties").keys().asSequence().toSet(),
            )
            val args = JSONObject("""{"projectId":"p","title":"Test","message":"Build it","runtimeMode":"full-access"}""")
            val result = mcp.call("t3_thread_launch", args)
            assertEquals("created", result.getString("threadId"))
        }
        val requests = List(6) { requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
        requests.forEachIndexed { index, request ->
            assertEquals("/mcp", request.path)
            assertEquals("Bearer test.session", request.getHeader("Authorization"))
            assertEquals(if (index == 0) null else "session-1", request.getHeader("Mcp-Session-Id"))
            assertEquals(if (index == 0) null else "2025-06-18", request.getHeader("MCP-Protocol-Version"))
        }
        val messages = requests.dropLast(1).map { JSONObject(it.body.readUtf8()) }
        assertEquals(
            listOf("initialize", "notifications/initialized", "tools/list", "tools/list", "tools/call"),
            messages.map { it.getString("method") },
        )
        assertFalse(messages[1].has("id"))
        assertEquals("p2", messages[3].getJSONObject("params").getString("cursor"))
        val actual = messages[4].getJSONObject("params").getJSONObject("arguments")
        assertEquals("Build it", actual.getString("message"))
        assertEquals("full-access", actual.getString("runtimeMode"))
        assertEquals("DELETE", requests.last().method)
    }

    @Test fun unadvertisedToolsAreRejectedAndNullOptionalFieldsAreStripped() = runBlocking {
        handshake()
        server.enqueue(response(4, """{"structuredContent":{"items":[]}}"""))
        server.enqueue(MockResponse())
        client().use { mcp ->
            val args = JSONObject("""{"projectId":"p","title":"Test","message":"Sample"}""")
            mcp.tools()
            for (name in listOf("t3_thread_send", "tool_call")) {
                val failure = runCatching { mcp.call(name, args) }.exceptionOrNull()
                assertTrue(failure is IllegalArgumentException)
            }
            val readArgs = JSONObject().put("threadId", "t1").put("limit", JSONObject.NULL)
            mcp.call("t3_thread_read", readArgs)
            assertEquals(5, server.requestCount)
        }
        val requests = List(5) { requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
        val sent = JSONObject(requests.last().body.readUtf8()).getJSONObject("params").getJSONObject("arguments")
        assertEquals("t1", sent.getString("threadId"))
        assertEquals(6, sent.getInt("limit"))
    }

    @Test fun streamMatchesIdAndPreservesToolFailure() = runBlocking {
        handshake()
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody("""
            : heartbeat

            data: {"jsonrpc":"2.0","id":"other","result":{}}

            data: {"jsonrpc":"2.0","id":"ra-4","result":{"isError":true,
            data: "content":[{"type":"text","text":"{\"message\":\"Unknown thread\"}"}]}}

        """.trimIndent()))
        server.enqueue(MockResponse())
        client().use { mcp ->
            val error = mcp.call("t3_thread_read", JSONObject().put("threadId", "unknown"))
            assertTrue(error.getBoolean("isError"))
            assertEquals("Unknown thread", error.getString("message"))
        }
    }

    @Test fun cancellationStopsWaitingForNetwork() = runBlocking {
        handshake()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse())
        client().use { mcp ->
            mcp.tools()
            assertNull(withTimeoutOrNull(250) {
                mcp.call("t3_thread_read", JSONObject().put("threadId", "t"))
            })
        }
    }

    @Test fun httpErrorsDoNotFollowRedirectsOrEchoResponseBodies() {
        server.enqueue(MockResponse().setResponseCode(307)
            .setHeader("Location", server.url("/other")).setBody("private details"))
        val failure = assertThrows(IOException::class.java) { runBlocking { client().use { it.tools() } } }
        assertEquals("T3 MCP HTTP 307.", failure.message)
        assertEquals(1, server.requestCount)
    }
}
