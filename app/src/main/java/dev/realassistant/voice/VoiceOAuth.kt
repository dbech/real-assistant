package dev.realassistant.voice

import dev.realassistant.mcp.OAuthLoopback
import dev.realassistant.mcp.OAuthPkce
import dev.realassistant.runtime.OAuthTokens
import dev.realassistant.runtime.SettingsStore
import java.io.Closeable
import java.io.IOException
import java.net.Proxy
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

/** Browser OAuth 2.0 + PKCE sign-in and serialized token refresh for Google (Gemini Live). */
internal object VoiceOAuth {
    private const val MAX_REPLY = 64L * 1024
    private const val REFRESH_BUFFER_MS = 60_000L

    private val googleAuthorize = "https://accounts.google.com/o/oauth2/v2/auth".toHttpUrl()
    private val googleToken = "https://oauth2.googleapis.com/token".toHttpUrl()
    private const val GOOGLE_SCOPE =
        "openid email https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/generative-language.retriever"

    private val googleRefreshLock = Mutex()

    class SignInDenied : IOException("Sign-in was cancelled or denied.")

    interface SignInFlow : Closeable {
        val authorizeUrl: String
        suspend fun complete(onTokens: suspend (OAuthTokens) -> Unit = {}): OAuthTokens
    }

    /**
     * Note: per Google's native/desktop OAuth guidance, any Desktop client secret shipped in
     * an installed client is treated as non-confidential. Still redact it from string representations.
     */
    data class Config(
        val authorizeEndpoint: HttpUrl,
        val tokenEndpoint: HttpUrl,
        val clientId: String,
        val clientSecret: String = "",
        val scope: String,
        val extraAuthorizeParams: Map<String, String> = emptyMap(),
        val providerName: String,
    ) {
        override fun toString() = "VoiceOAuth.Config(provider=$providerName, clientId=$clientId, secret=redacted)"
    }

    fun googleConfig(clientId: String, clientSecret: String = "") = Config(
        authorizeEndpoint = googleAuthorize,
        tokenEndpoint = googleToken,
        clientId = clientId.trim(),
        clientSecret = clientSecret.trim(),
        scope = GOOGLE_SCOPE,
        extraAuthorizeParams = mapOf("access_type" to "offline", "prompt" to "consent"),
        providerName = "Google",
    )

    private val defaultClient = Client(
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(20, TimeUnit.SECONDS)
            .build(),
    )

    fun beginSignIn(config: Config): SignInFlow = defaultClient.beginSignIn(config)

    suspend fun ensureFresh(
        config: Config,
        current: OAuthTokens,
        onRefreshed: suspend (OAuthTokens) -> Unit = {},
    ): OAuthTokens = defaultClient.ensureFresh(config, current, onRefreshed)

    /**
     * Serializes Google token refresh across model discovery and active voice sessions,
     * committing the rotated token only if the stored account has not been signed out or replaced.
     */
    suspend fun ensureFreshGoogle(store: SettingsStore): OAuthTokens = googleRefreshLock.withLock {
        val latest = withContext(Dispatchers.IO) { store.read() }
        val prior = latest.googleOAuth
            ?: throw IOException("Google account is signed out. Sign in again in settings.")
        val config = googleConfig(latest.effectiveGoogleClientId(), latest.effectiveGoogleClientSecret())
        defaultClient.ensureFresh(config, prior) { refreshed ->
            withContext(NonCancellable + Dispatchers.IO) {
                store.update { current ->
                    if (current.googleOAuth == prior) current.copy(googleOAuth = refreshed) else current
                }
            }
        }
    }

    internal class Client(
        private val calls: Call.Factory,
        private val nowMs: () -> Long = System::currentTimeMillis,
    ) {
        fun beginSignIn(
            config: Config,
            timeoutMs: Long = OAuthLoopback.BROWSER_TIMEOUT_MS,
        ): SignInFlow {
            require(config.clientId.isNotBlank()) { "Add a ${config.providerName} OAuth client ID first." }
            val loopback = OAuthLoopback()
            try {
                val redirectUri = loopback.redirectUri
                val verifier = OAuthPkce.nonce(32)
                val state = OAuthPkce.nonce(16)
                val urlBuilder = config.authorizeEndpoint.newBuilder()
                    .addQueryParameter("response_type", "code")
                    .addQueryParameter("client_id", config.clientId)
                    .addQueryParameter("redirect_uri", redirectUri)
                    .addQueryParameter("scope", config.scope)
                    .addQueryParameter("code_challenge", OAuthPkce.s256Challenge(verifier))
                    .addQueryParameter("code_challenge_method", "S256")
                    .addQueryParameter("state", state)
                for ((k, v) in config.extraAuthorizeParams) urlBuilder.addQueryParameter(k, v)
                val authUrl = urlBuilder.build().toString()
                return object : SignInFlow {
                    override val authorizeUrl = authUrl

                    override suspend fun complete(onTokens: suspend (OAuthTokens) -> Unit): OAuthTokens = try {
                        var issued: OAuthTokens? = null
                        var failure: Throwable? = null
                        loopback.awaitCallback(state, waitTimeoutMs = timeoutMs) { callback ->
                            try {
                                if ("error" in callback.queryParameterNames) throw SignInDenied()
                                val code = callback.queryParameterValues("code").singleOrNull()
                                    ?.takeIf { it.isNotBlank() }
                                    ?: throw IOException("Missing authorization code.")
                                withContext(NonCancellable) {
                                    val tokens = exchangeCode(config, code, redirectUri, verifier)
                                    onTokens(tokens)
                                    issued = tokens
                                }
                                200 to "Signed in with ${config.providerName}. You can return to Real Assistant."
                            } catch (e: SignInDenied) {
                                failure = e
                                200 to "Sign-in cancelled. You can return to Real Assistant."
                            } catch (e: Throwable) {
                                failure = e
                                400 to "Sign-in failed. Return to Real Assistant and try again."
                            }
                        }
                        failure?.let { throw it }
                        issued ?: throw IOException("Sign-in did not complete.")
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

        suspend fun ensureFresh(
            config: Config,
            current: OAuthTokens,
            onRefreshed: suspend (OAuthTokens) -> Unit = {},
        ): OAuthTokens {
            if (current.accessToken.isNotBlank() && current.expiresAtMs > nowMs() + REFRESH_BUFFER_MS) {
                return current
            }
            if (current.refreshToken.isBlank()) {
                throw IOException("${config.providerName} session expired. Sign in again in settings.")
            }
            require(config.clientId.isNotBlank()) { "Add a ${config.providerName} OAuth client ID in settings." }
            val form = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", current.refreshToken)
                .add("client_id", config.clientId)
                .apply { if (config.clientSecret.isNotBlank()) add("client_secret", config.clientSecret) }
                .build()
            return withContext(NonCancellable) {
                val json = postForm(config.tokenEndpoint, form)
                val refreshed = parseTokens(json, fallbackRefresh = current.refreshToken, fallbackLabel = current.accountLabel)
                onRefreshed(refreshed)
                refreshed
            }
        }

        private suspend fun exchangeCode(
            config: Config,
            code: String,
            redirectUri: String,
            verifier: String,
        ): OAuthTokens {
            val form = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("redirect_uri", redirectUri)
                .add("client_id", config.clientId)
                .add("code_verifier", verifier)
                .apply { if (config.clientSecret.isNotBlank()) add("client_secret", config.clientSecret) }
                .build()
            return parseTokens(postForm(config.tokenEndpoint, form))
        }

        private fun parseTokens(
            json: JSONObject,
            fallbackRefresh: String = "",
            fallbackLabel: String = "",
        ): OAuthTokens {
            val access = json.optString("access_token").trim()
            if (access.isBlank()) throw IOException("OAuth token response missing access_token.")
            val refresh = json.optString("refresh_token").trim().ifBlank { fallbackRefresh }
            val expiresInSec = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
            // Display-only hint decoded from the token response; not treated as a verified identity assertion.
            val label = extractDisplayHintFromIdToken(json.optString("id_token")).ifBlank { fallbackLabel }
            return OAuthTokens(
                accessToken = access,
                refreshToken = refresh,
                expiresAtMs = nowMs() + expiresInSec * 1000L,
                accountLabel = label,
            )
        }

        private fun extractDisplayHintFromIdToken(idToken: String): String {
            val parts = idToken.split('.')
            if (parts.size < 2) return ""
            return runCatching {
                val payload = String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8)
                val claims = JSONObject(payload)
                claims.optString("email").ifBlank { claims.optString("name") }.trim()
            }.getOrDefault("")
        }

        private suspend fun postForm(url: HttpUrl, body: FormBody): JSONObject {
            val request = Request.Builder().url(url).post(body).build()
            return suspendCancellableCoroutine { cont ->
                val call = calls.newCall(request)
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        cont.resumeWithException(IOException("Could not reach sign-in server."))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        var errorDetail = ""
                        val parsed = try {
                            response.use {
                                val source = it.body?.source()
                                if (!it.isSuccessful) {
                                    errorDetail = parseOAuthErrorDetail(source)
                                    null
                                } else {
                                    if (source == null) throw IOException("Empty token response.")
                                    if (source.request(MAX_REPLY + 1)) throw IOException("Token response too large.")
                                    JSONObject(source.readUtf8())
                                }
                            }
                        } catch (_: Exception) {
                            cont.resumeWithException(IOException("Invalid sign-in token response."))
                            return
                        }
                        if (parsed != null) cont.resume(parsed)
                        else {
                            val suffix = if (errorDetail.isNotEmpty()) ": $errorDetail" else ""
                            cont.resumeWithException(IOException("Sign-in token exchange failed (HTTP ${response.code}$suffix)."))
                        }
                    }
                })
            }
        }

        private fun parseOAuthErrorDetail(source: okio.BufferedSource?): String {
            if (source == null) return ""
            return runCatching {
                source.request(4096L)
                val raw = source.buffer.clone().readUtf8(minOf(source.buffer.size, 4096L))
                val json = JSONObject(raw)
                val err = json.optString("error").replace(Regex("[\\r\\n\\t]+"), " ").trim()
                val desc = json.optString("error_description").replace(Regex("[\\r\\n\\t]+"), " ").trim()
                listOf(err, desc).filter { it.isNotEmpty() }.joinToString(" — ").take(180)
            }.getOrDefault("")
        }
    }
}
