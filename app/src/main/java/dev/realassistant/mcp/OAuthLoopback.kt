package dev.realassistant.mcp

import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Shared RFC 8252 loopback listener & PKCE primitives for browser OAuth flows. */
internal object OAuthPkce {
    private val random = SecureRandom()
    private val base64Url = Base64.getUrlEncoder().withoutPadding()

    fun nonce(bytes: Int): String =
        base64Url.encodeToString(ByteArray(bytes).also(random::nextBytes))

    fun s256Challenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return base64Url.encodeToString(digest)
    }
}

internal class OAuthLoopback(
    port: Int = 0,
    private val callbackPath: String = "/callback",
    private val returnUri: String = "realassistant://oauth-return",
) : Closeable {
    private val server = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
    private val activeClients = ConcurrentHashMap.newKeySet<Socket>()
    private val inFlight = AtomicInteger()
    @Volatile private var closed = false
    val redirectUri: String = "http://127.0.0.1:${server.localPort}$callbackPath"

    /**
     * Waits up to [waitTimeoutMs] for a matching browser callback, then runs [handle]
     * outside the wait timeout so an approval near the deadline cannot time out after
     * exchanging or saving credentials.
     */
    suspend fun awaitCallback(
        expectedState: String,
        waitTimeoutMs: Long = BROWSER_TIMEOUT_MS,
        handle: suspend (HttpUrl) -> Pair<Int, String>,
    ): Unit = withContext(Dispatchers.IO) {
        server.soTimeout = 500
        val claimed = AtomicBoolean(false)
        val matched = CompletableDeferred<Pair<Socket, HttpUrl>>()
        val (matchedSocket, callbackUrl) = try {
            withTimeout(waitTimeoutMs) {
                coroutineScope {
                    val acceptor = launch {
                        while (!matched.isCompleted && !closed) {
                            currentCoroutineContext().ensureActive()
                            val socket = try {
                                server.accept()
                            } catch (_: SocketTimeoutException) {
                                continue
                            } catch (e: SocketException) {
                                if (matched.isCompleted) break
                                currentCoroutineContext().ensureActive()
                                throw IOException("Sign-in listener closed.", e)
                            }
                            val tracked = synchronized(activeClients) {
                                if (closed || inFlight.get() >= MAX_CONCURRENT_CALLBACKS) false
                                else {
                                    inFlight.incrementAndGet()
                                    activeClients.add(socket)
                                    true
                                }
                            }
                            if (!tracked) {
                                runCatching { socket.close() }
                                continue
                            }
                            launch {
                                var handedOff = false
                                try {
                                    val target = readCallbackTarget(socket) ?: return@launch
                                    if (target.encodedPath != callbackPath) {
                                        writeHtml(socket, 404, "Not Found", "Not found.")
                                        return@launch
                                    }
                                    if (target.queryParameterValues("state").singleOrNull() != expectedState) {
                                        writeHtml(
                                            socket,
                                            400,
                                            "Bad Request",
                                            "This sign-in link has expired. Return to Real Assistant and try again.",
                                        )
                                        return@launch
                                    }
                                    if (!claimed.compareAndSet(false, true)) {
                                        writeHtml(
                                            socket,
                                            200,
                                            "OK",
                                            "Sign-in is already being processed. Return to Real Assistant.",
                                        )
                                        return@launch
                                    }
                                    handedOff = matched.complete(socket to target)
                                } finally {
                                    if (!handedOff) {
                                        runCatching { socket.close() }
                                        synchronized(activeClients) {
                                            activeClients.remove(socket)
                                            inFlight.decrementAndGet()
                                        }
                                    }
                                }
                            }
                        }
                    }
                    var resolved: Pair<Socket, HttpUrl>? = null
                    try {
                        resolved = matched.await()
                        resolved
                    } finally {
                        acceptor.cancel()
                        stopAccepting(keep = resolved?.first)
                        coroutineContext.cancelChildren()
                    }
                }
            }
        } catch (e: Throwable) {
            close()
            throw e
        }

        try {
            matchedSocket.use { client ->
                val (status, message) = handle(callbackUrl)
                val reason = if (status == 200) "OK" else "Bad Request"
                writeHtml(client, status, reason, message)
            }
        } finally {
            synchronized(activeClients) {
                activeClients.remove(matchedSocket)
                inFlight.decrementAndGet()
            }
            close()
        }
    }

    private fun stopAccepting(keep: Socket?) {
        closed = true
        runCatching { server.close() }
        val toClose = synchronized(activeClients) {
            activeClients.filter { it !== keep }.also { list -> activeClients.removeAll(list.toSet()) }
        }
        toClose.forEach { runCatching { it.close() } }
    }

    private fun readCallbackTarget(client: Socket): HttpUrl? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        return try {
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
            val requestLine = readLineBounded(client, reader, deadline) ?: return null
            var headers = 0
            while (headers < 64) {
                val header = readLineBounded(client, reader, deadline) ?: return null
                if (header.isEmpty()) break
                headers++
            }
            val parts = requestLine.split(' ')
            if (parts.size < 2 || parts[0] != "GET") {
                writeHtml(client, 405, "Method Not Allowed", "Unsupported sign-in callback.")
                return null
            }
            val target = if (parts[1].startsWith("/")) {
                "http://127.0.0.1:${server.localPort}${parts[1]}".toHttpUrlOrNull()
            } else {
                null
            }
            if (target == null) {
                writeHtml(client, 400, "Bad Request", "Malformed sign-in callback.")
                return null
            }
            target
        } catch (_: IOException) {
            null
        }
    }

    private fun readLineBounded(client: Socket, reader: BufferedReader, deadlineNanos: Long): String? {
        val out = StringBuilder()
        while (true) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
            if (remainingMs <= 0L) throw SocketTimeoutException("Callback read deadline exceeded.")
            client.soTimeout = remainingMs.coerceAtMost(5_000L).toInt()
            val ch = reader.read()
            if (ch == -1) return if (out.isEmpty()) null else out.toString()
            if (ch == '\n'.code) break
            if (ch != '\r'.code) {
                if (out.length >= MAX_CALLBACK_LINE) return null
                out.append(ch.toChar())
            }
        }
        return out.toString()
    }

    private fun writeHtml(socket: Socket, status: Int, reason: String, message: String) {
        val safe = message.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val body = """
            <!doctype html><html lang="en"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Real Assistant</title>
            <style>
            body{font-family:system-ui,sans-serif;background:#111;color:#f3f3f3;margin:0;padding:32px;display:grid;place-items:center;min-height:100vh;box-sizing:border-box}
            main{max-width:420px;text-align:center}
            a{display:inline-block;margin-top:20px;padding:12px 22px;border-radius:999px;background:#8ab4f8;color:#111;text-decoration:none;font-weight:600}
            </style></head><body><main><h2>Real Assistant</h2><p>$safe</p>
            <a href="$returnUri">Return to Real Assistant</a></main></body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.US_ASCII)
        runCatching {
            socket.getOutputStream().apply {
                write(headers)
                write(body)
                flush()
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
        val toClose = synchronized(activeClients) {
            activeClients.toList().also { activeClients.clear() }
        }
        toClose.forEach { runCatching { it.close() } }
    }

    companion object {
        private const val MAX_CALLBACK_LINE = 8 * 1024
        private const val MAX_CONCURRENT_CALLBACKS = 8
        // Leave ~30s of margin inside Android's 3-minute shortService limit for token exchange + save.
        const val BROWSER_TIMEOUT_MS = 150L * 1000
    }
}
