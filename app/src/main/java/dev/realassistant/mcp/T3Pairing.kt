package dev.realassistant.mcp

import java.io.Closeable
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject

/** T3's OAuth 2.0 + PKCE pairing flows: native browser approval (RFC 8252 loopback)
 * and one-time pairing codes. */
internal object T3Pairing {
    private const val CALLBACK = "http://127.0.0.1/real-assistant"
    private const val MAX_REPLY = 64L * 1024
    private val json = "application/json".toMediaType()
    private val plain = Regex("[2-9A-HJ-NP-Z]{12}")
    private val bearer = Regex("[A-Za-z0-9._~+/-]+=*")
    private val exchange = Exchange(
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(20, TimeUnit.SECONDS)
            .build(),
    )

    class BrowserSignInDenied : IOException("Sign-in was cancelled or denied in T3.")

    suspend fun pair(endpoint: HttpUrl, code: String): String = exchange.pair(endpoint, code)
    suspend fun beginBrowserSignIn(endpoint: HttpUrl): BrowserSignIn = exchange.beginBrowserSignIn(endpoint)
    suspend fun fetchEnvironmentLabel(endpoint: HttpUrl): String? = exchange.fetchEnvironmentLabel(endpoint)
    suspend fun revoke(endpoint: HttpUrl, token: String) = exchange.revoke(endpoint, token)

    internal interface BrowserSignIn : Closeable {
        val authorizeUrl: String
        suspend fun complete(onToken: suspend (String) -> Unit = {}): String
    }

    private fun decision(input: String): JSONObject {
        val typed = input.trim().uppercase()
        val compact = typed.filterNot { it == '-' || it.isWhitespace() }
        val code = if (plain.matches(compact)) compact else typed
        require(plain.matches(code.substringAfter('-'))) { "Enter a one-time T3 pairing code." }
        // T3 binds prefixed app approvals to exactly one level. A plain code
        // always requests supervision. Never retry at a broader level.
        val access = when (code.substringBefore('-', "")) {
            "READ" -> "read-only"
            "", "SUPERVISED" -> "approval-required"
            "EDITS" -> "auto-accept-edits"
            "AUTO" -> "auto"
            "FULL" -> "full-access"
            else -> throw IllegalArgumentException("Unknown T3 approval code type.")
        }
        return JSONObject().put("_tag", "pairing-code").put("access", access).put("code", code)
    }

    private fun JSONObject.field(name: String) =
        (opt(name) as? String)?.takeIf { it.isNotBlank() } ?: invalidReply()

    private fun invalidReply(): Nothing = throw IOException("Unexpected T3 sign-in response.")

    internal class Exchange(private val calls: Call.Factory) {
        suspend fun fetchEnvironmentLabel(endpoint: HttpUrl): String? {
            validateEndpoint(endpoint)
            val url = endpoint.newBuilder().encodedPath("/.well-known/t3/environment").build()
            val request = Request.Builder().url(url).get().build()
            return runCatching {
                val reply = executeJson(request, expectBody = true)
                (reply.opt("label") as? String)?.trim()?.takeIf { it.isNotBlank() }
                    ?: (reply.opt("name") as? String)?.trim()?.takeIf { it.isNotBlank() }
            }.getOrNull()
        }

        suspend fun pair(endpoint: HttpUrl, code: String): String {
            val approval = decision(code)
            val clientId = register(endpoint, CALLBACK)
            val verifier = OAuthPkce.nonce(32)
            val state = OAuthPkce.nonce(16)
            val challenge = OAuthPkce.s256Challenge(verifier)
            val authorization = JSONObject()
                .put("response_type", "code")
                .put("client_id", clientId)
                .put("redirect_uri", CALLBACK)
                .put("code_challenge", challenge)
                .put("code_challenge_method", "S256")
                .put("state", state)
                .put("resource", endpoint.toString())
            val payload = JSONObject().put("authorization", authorization).put("decision", approval)
            val callback = post(endpoint, "decision", payload.toString().toRequestBody(json))
                .field("redirectTo").toHttpUrlOrNull() ?: invalidReply()
            val grant = extractGrant(callback, CALLBACK, endpoint, state)
            return exchangeCode(endpoint, grant, CALLBACK, clientId, verifier)
        }

        suspend fun beginBrowserSignIn(
            endpoint: HttpUrl,
            timeoutMs: Long = OAuthLoopback.BROWSER_TIMEOUT_MS,
        ): BrowserSignIn {
            validateEndpoint(endpoint)
            val loopback = OAuthLoopback()
            try {
                val redirectUri = loopback.redirectUri
                val clientId = register(endpoint, redirectUri)
                val verifier = OAuthPkce.nonce(32)
                val state = OAuthPkce.nonce(16)
                val authorize = endpoint.newBuilder()
                    .encodedPath("/oauth/mcp/authorize")
                    .addQueryParameter("response_type", "code")
                    .addQueryParameter("client_id", clientId)
                    .addQueryParameter("redirect_uri", redirectUri)
                    .addQueryParameter("code_challenge", OAuthPkce.s256Challenge(verifier))
                    .addQueryParameter("code_challenge_method", "S256")
                    .addQueryParameter("state", state)
                    .addQueryParameter("resource", endpoint.toString())
                    .build()
                    .toString()
                return object : BrowserSignIn {
                    override val authorizeUrl = authorize

                    override suspend fun complete(onToken: suspend (String) -> Unit): String = try {
                        var token: String? = null
                        var failure: Throwable? = null
                        loopback.awaitCallback(state, waitTimeoutMs = timeoutMs) { callback ->
                            try {
                                if ("error" in callback.queryParameterNames) {
                                    throw BrowserSignInDenied()
                                }
                                val grant = extractGrant(callback, redirectUri, endpoint, state)
                                // Once we exchange the code, finish saving or revoking non-cancellably
                                // so cancellation cannot orphan an issued T3 session.
                                withContext(NonCancellable) {
                                    val issued = exchangeCode(endpoint, grant, redirectUri, clientId, verifier)
                                    try {
                                        onToken(issued)
                                        token = issued
                                    } catch (saveError: Throwable) {
                                        runCatching { revoke(endpoint, issued) }
                                        throw saveError
                                    }
                                }
                                200 to "Connected to Real Assistant. You can switch back to the app."
                            } catch (e: BrowserSignInDenied) {
                                failure = e
                                200 to "Sign-in was cancelled. You can return to Real Assistant."
                            } catch (e: Throwable) {
                                failure = e
                                400 to "Sign-in failed. Return to Real Assistant and try again."
                            }
                        }
                        failure?.let { throw it }
                        token ?: invalidReply()
                    } finally {
                        loopback.close()
                    }

                    override fun close() = loopback.close()
                }
            } catch (e: Throwable) {
                loopback.close()
                throw e
            }
        }

        private suspend fun register(endpoint: HttpUrl, redirectUri: String): String {
            val registration = JSONObject()
                .put("client_name", "Real Assistant")
                .put("redirect_uris", JSONArray().put(redirectUri))
                .put("token_endpoint_auth_method", "none")
            return post(endpoint, "register", registration.toString().toRequestBody(json)).field("client_id")
        }

        private fun extractGrant(callback: HttpUrl, expectedRedirect: String, endpoint: HttpUrl, state: String): String {
            val issuer = endpoint.toString().removeSuffix("/mcp")
            if (callback.newBuilder().query(null).build().toString() != expectedRedirect ||
                callback.queryParameterValues("state").singleOrNull() != state ||
                callback.queryParameterValues("iss").singleOrNull() != issuer ||
                "error" in callback.queryParameterNames
            ) invalidReply()
            return callback.queryParameterValues("code").singleOrNull()
                ?.takeIf { it.isNotBlank() } ?: invalidReply()
        }

        private suspend fun exchangeCode(
            endpoint: HttpUrl,
            grant: String,
            redirectUri: String,
            clientId: String,
            verifier: String,
        ): String {
            val token = post(endpoint, "token", FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", grant)
                .add("redirect_uri", redirectUri)
                .add("client_id", clientId)
                .add("code_verifier", verifier)
                .add("resource", endpoint.toString())
                .build())
            if (!token.field("token_type").equals("Bearer", ignoreCase = true) ||
                token.optLong("expires_in", 0L) <= 0L
            ) invalidReply()
            return token.field("access_token").takeIf(bearer::matches) ?: invalidReply()
        }

        suspend fun revoke(endpoint: HttpUrl, token: String) {
            require(bearer.matches(token)) { "Invalid T3 session." }
            post(endpoint, "revoke", FormBody.Builder().add("token", token).build())
        }

        private fun validateEndpoint(endpoint: HttpUrl) {
            require(endpoint.isHttps && endpoint.encodedPath == "/mcp" &&
                endpoint.username.isEmpty() && endpoint.password.isEmpty() &&
                endpoint.query == null && endpoint.fragment == null
            ) { "Use the HTTPS MCP URL from T3 Sharing & access." }
        }

        private suspend fun post(endpoint: HttpUrl, step: String, body: RequestBody): JSONObject {
            validateEndpoint(endpoint)
            val url = endpoint.newBuilder().encodedPath("/oauth/mcp/$step").build()
            val oneShot = object : RequestBody() {
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
            }
            return executeJson(Request.Builder().url(url).post(oneShot).build(), expectBody = step != "revoke", step = step)
        }

        private suspend fun executeJson(request: Request, expectBody: Boolean, step: String = "request"): JSONObject =
            suspendCancellableCoroutine { continuation ->
                val call = calls.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeWithException(IOException("Could not reach T3 for sign-in."))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        // Transport and parser errors may echo private headers, URLs or response bodies.
                        val result = try {
                            response.use {
                                if (!it.isSuccessful) null
                                else if (!expectBody) JSONObject()
                                else {
                                    val source = it.body?.source() ?: invalidReply()
                                    if (source.request(MAX_REPLY + 1)) invalidReply()
                                    JSONObject(source.readUtf8())
                                }
                            }
                        } catch (_: Exception) {
                            continuation.resumeWithException(IOException("Invalid T3 sign-in response."))
                            return
                        }
                        if (result != null) continuation.resume(result)
                        else continuation.resumeWithException(IOException(
                            if (step == "decision" && response.code == 400)
                                "Pairing was refused. Check the code or request a new one."
                            else "T3 $step failed (HTTP ${response.code}).",
                        ))
                    }
                })
            }
    }
}
