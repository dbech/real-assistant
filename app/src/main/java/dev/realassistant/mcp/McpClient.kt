package dev.realassistant.mcp

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dev.realassistant.runtime.T3Host
import okhttp3.HttpUrl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.BufferedSource
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One outbound connection to a paired T3 host for the current voice conversation. */
internal class McpClient(
    private val token: String,
    private val endpoint: HttpUrl,
) : Closeable {
    constructor(host: T3Host) : this(host.token, host.endpoint)

    class SignInRequired : IOException("Reconnect T3 Code in Real Assistant settings.")

    private val http = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(65, TimeUnit.SECONDS)
        .build()
    private val handshake = Mutex()
    private val nextId = AtomicLong()
    private data class Catalogue(val sessionId: String, val tools: List<Tool>)
    private class SessionExpired : IOException("T3 MCP session expired.")

    private var catalogue: Catalogue? = null
    @Volatile private var session: String? = null
    @Volatile private var closed = false

    suspend fun tools(): List<Tool> = discover().tools

    private suspend fun discover(): Catalogue = handshake.withLock {
        check(!closed) { "MCP session closed." }
        catalogue?.let { return@withLock it }
        val init = rpc(
            "initialize",
            JSONObject()
                .put("protocolVersion", PROTOCOL)
                .put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "real-assistant").put("version", "1")),
        )
        val id = session
        if (init.optString("protocolVersion") != PROTOCOL || id.isNullOrBlank()) {
            throw IOException("T3 did not open a supported MCP session.")
        }
        rpc("notifications/initialized")
        val discovered = mutableListOf<Tool>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = rpc("tools/list", JSONObject().put("cursor", cursor))
            val tools = page.getJSONArray("tools")
            for (i in 0 until tools.length()) {
                VoiceTools.discover(tools.getJSONObject(i))?.let(discovered::add)
            }
            cursor = (page.opt("nextCursor") as? String)?.takeIf { it.isNotBlank() }
            if (cursor != null && (!cursors.add(cursor) || cursors.size > 32)) {
                throw IOException("Invalid T3 tool pagination.")
            }
        } while (cursor != null)
        if (discovered.isEmpty()) throw IOException("T3 advertises no compatible voice tools.")
        Catalogue(id, discovered.toList()).also { catalogue = it }
    }

    suspend fun call(name: String, arguments: JSONObject): JSONObject {
        val current = discover()
        return try {
            invoke(current, name, arguments)
        } catch (_: SessionExpired) {
            // T3 rejects unknown sessions with 404 before dispatch. Never retry ambiguous
            // failures such as a dropped reply after a thread has already been launched.
            handshake.withLock { if (catalogue === current) catalogue = null }
            invoke(discover(), name, arguments)
        }
    }

    private suspend fun invoke(current: Catalogue, name: String, arguments: JSONObject): JSONObject {
        val tool = current.tools.firstOrNull { it.name == name }
            ?: throw IllegalArgumentException("Unavailable T3 tool.")
        val args = VoiceTools.arguments(tool, arguments)
        val result = rpc("tools/call", JSONObject().put("name", name).put("arguments", args), current.sessionId)
        return VoiceTools.result(result)
    }

    private fun request(sessionId: String?) = Request.Builder()
        .url(endpoint)
        .header("Accept", "application/json, text/event-stream")
        .header("Authorization", "Bearer $token")
        .apply {
            sessionId?.let {
                header("Mcp-Session-Id", it)
                header("MCP-Protocol-Version", PROTOCOL)
            }
        }

    private suspend fun rpc(
        method: String,
        params: JSONObject? = null,
        sessionId: String? = if (method == "initialize") null else session,
    ): JSONObject =
        suspendCancellableCoroutine { continuation ->
            val id = if (method.startsWith("notifications/")) null else "ra-${nextId.incrementAndGet()}"
            val envelope = JSONObject().put("jsonrpc", "2.0").put("id", id)
                .put("method", method).put("params", params)
            val body = object : RequestBody() {
                private val bytes = envelope.toString().toByteArray()
                override fun contentType() = JSON
                override fun contentLength() = bytes.size.toLong()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
            }
            val call = http.newCall(request(sessionId).post(body).build())
            continuation.invokeOnCancellation { call.cancel() }
            synchronized(this) {
                check(!closed) { "MCP session closed." }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = try {
                            response.use {
                                if (it.code == 404 && sessionId != null) throw SessionExpired()
                                if (it.code == 401) throw SignInRequired()
                                if (!it.isSuccessful) throw IOException("T3 MCP HTTP ${it.code}.")
                                if (method == "initialize") session = it.header("Mcp-Session-Id")
                                if (id == null) JSONObject() else readResult(it, id)
                            }
                        } catch (error: IOException) {
                            continuation.resumeWithException(error)
                            return
                        } catch (_: JSONException) {
                            continuation.resumeWithException(IOException("Malformed T3 MCP response."))
                            return
                        }
                        continuation.resume(result)
                    }
                })
            }
        }

    private fun readResult(response: Response, id: String): JSONObject {
        val body = response.body ?: throw IOException("T3 sent no response.")
        val source = body.source()
        val messages = if (body.contentType()?.subtype == "event-stream") {
            events(source)
        } else {
            if (source.request(MAX_RESPONSE_BYTES + 1)) throw IOException("T3 response too large.")
            sequenceOf(JSONObject(source.readUtf8()))
        }
        val reply = messages.firstOrNull { it.optString("id") == id && !it.has("method") }
            ?: throw IOException("T3 did not acknowledge the request.")
        if (reply.has("error")) throw IOException("T3 RPC error ${reply.getJSONObject("error").getInt("code")}.")
        return reply.getJSONObject("result")
    }

    // Stop at the matching event even when the server leaves the stream open.
    private fun events(source: BufferedSource) = sequence {
        val data = StringBuilder()
        var remaining = MAX_RESPONSE_BYTES
        while (!source.exhausted()) {
            val end = source.indexOf('\n'.code.toByte(), 0, remaining)
            if (end < 0 && source.buffer.size >= remaining) throw IOException("T3 response too large.")
            remaining -= if (end < 0) source.buffer.size else end + 1
            val line = source.readUtf8Line() ?: break
            if (line.startsWith("data:")) data.appendLine(line.substring(5).trimStart())
            if (line.isEmpty() && data.isNotBlank()) {
                yield(JSONObject(data.toString()))
                data.clear()
            }
        }
        if (data.isNotBlank()) yield(JSONObject(data.toString()))
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        http.dispatcher.cancelAll()
        fun release() {
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
        if (session == null) return release()
        // Activity teardown can call close on the UI thread. DELETE is best effort.
        http.newCall(request(session).delete().build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = release()
            override fun onResponse(call: Call, response: Response) {
                response.close()
                release()
            }
        })
    }

    private companion object {
        const val PROTOCOL = "2025-06-18"
        const val MAX_RESPONSE_BYTES = 4L * 1024 * 1024
        val JSON = "application/json".toMediaType()
    }
}
