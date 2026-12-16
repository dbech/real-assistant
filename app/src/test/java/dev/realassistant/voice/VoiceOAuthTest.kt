package dev.realassistant.voice

import dev.realassistant.runtime.OAuthTokens
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class VoiceOAuthTest {
    private val requests = mutableListOf<Request>()

    private fun Request.bodyText() = Buffer().also { body!!.writeTo(it) }.readUtf8()

    private fun Request.jsonResponse(body: String, code: Int = 200) = Response.Builder()
        .request(this).protocol(Protocol.HTTP_1_1).code(code).message("test")
        .body(body.toResponseBody()).build()

    private fun fakeIdToken(email: String): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val header = enc.encodeToString("""{"alg":"RS256"}""".toByteArray())
        val payload = enc.encodeToString("""{"email":"$email"}""".toByteArray())
        return "$header.$payload.sig"
    }

    private fun client(nowMs: () -> Long = { 1_000_000L }, reply: (Request) -> Response) = VoiceOAuth.Client(
        OkHttpClient.Builder().followRedirects(false).addInterceptor {
            requests.add(it.request())
            reply(it.request())
        }.build(),
        nowMs = nowMs,
    )

    @Test fun googleSignInExchangesPkceRedactsConfigAndRefreshesExpiredTokens(): Unit = runBlocking {
        var now = 1_000_000L
        val oauth = client(nowMs = { now }) { req ->
            val form = "https://oauth2.googleapis.com/?${req.bodyText()}".toHttpUrl()
            when (form.queryParameter("grant_type")) {
                "authorization_code" -> req.jsonResponse(
                    """{"access_token":"ya29.initial","refresh_token":"1//refresh","expires_in":120,"id_token":"${fakeIdToken("daniel@example.com")}"}""",
                )
                "refresh_token" -> req.jsonResponse(
                    """{"access_token":"ya29.refreshed","expires_in":3600}""",
                )
                else -> req.jsonResponse("bad", 400)
            }
        }
        val config = VoiceOAuth.googleConfig("test-google-client.apps.googleusercontent.com", "desktop-secret")
        assertFalse(config.toString().contains("desktop-secret"))
        val http = OkHttpClient.Builder().followRedirects(false).build()
        try {
            val saved = mutableListOf<OAuthTokens>()
            oauth.beginSignIn(config, timeoutMs = 10_000).use { flow ->
                val auth = flow.authorizeUrl.toHttpUrl()
                assertEquals("accounts.google.com", auth.host)
                assertEquals("offline", auth.queryParameter("access_type"))
                assertEquals("consent", auth.queryParameter("prompt"))
                val requestedScopes = auth.queryParameter("scope").orEmpty().split(' ').toSet()
                assertTrue("https://www.googleapis.com/auth/cloud-platform" in requestedScopes)
                assertTrue("https://www.googleapis.com/auth/generative-language.retriever" in requestedScopes)
                val redirect = requireNotNull(auth.queryParameter("redirect_uri")).toHttpUrl()
                val state = requireNotNull(auth.queryParameter("state"))
                val challenge = requireNotNull(auth.queryParameter("code_challenge"))

                val pending = async(Dispatchers.IO) { flow.complete { saved.add(it) } }
                withContext(Dispatchers.IO) {
                    val cb = redirect.newBuilder()
                        .addQueryParameter("code", "google-code")
                        .addQueryParameter("state", state)
                        .build()
                    http.newCall(Request.Builder().url(cb).build()).execute().use { assertEquals(200, it.code) }
                }
                val tokens = pending.await()
                assertEquals("ya29.initial", tokens.accessToken)
                assertEquals("1//refresh", tokens.refreshToken)
                assertEquals("daniel@example.com", tokens.accountLabel)
                assertEquals(1, saved.size)

                val form = "https://oauth2.googleapis.com/?${requests[0].bodyText()}".toHttpUrl()
                val verifier = requireNotNull(form.queryParameter("code_verifier"))
                val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
                assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(digest), challenge)
                assertEquals("desktop-secret", form.queryParameter("client_secret"))

                // Still fresh: no network call
                val stillFresh = oauth.ensureFresh(config, tokens)
                assertEquals("ya29.initial", stillFresh.accessToken)
                assertEquals(1, requests.size)

                // Advance clock past refresh buffer: refreshes automatically and preserves refresh token + email
                now += 100_000L
                val refreshed = oauth.ensureFresh(config, tokens)
                assertEquals("ya29.refreshed", refreshed.accessToken)
                assertEquals("1//refresh", refreshed.refreshToken)
                assertEquals("daniel@example.com", refreshed.accountLabel)
                assertEquals(2, requests.size)
            }
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test fun googleDenialNeverHitsTokenEndpoint(): Unit = runBlocking {
        val oauth = client { req -> req.jsonResponse("unexpected", 500) }
        val config = VoiceOAuth.googleConfig("test-google-client.apps.googleusercontent.com")
        val http = OkHttpClient.Builder().followRedirects(false).build()
        try {
            oauth.beginSignIn(config, timeoutMs = 10_000).use { flow ->
                val auth = flow.authorizeUrl.toHttpUrl()
                val redirect = requireNotNull(auth.queryParameter("redirect_uri")).toHttpUrl()
                val state = requireNotNull(auth.queryParameter("state"))

                val pending = async(Dispatchers.IO) { runCatching { flow.complete() } }
                withContext(Dispatchers.IO) {
                    val denied = redirect.newBuilder()
                        .addQueryParameter("error", "access_denied")
                        .addQueryParameter("state", state)
                        .build()
                    http.newCall(Request.Builder().url(denied).build()).execute().use { assertEquals(200, it.code) }
                }
                assertTrue(pending.await().exceptionOrNull() is VoiceOAuth.SignInDenied)
                assertTrue(requests.isEmpty())
            }
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test fun tokenExchangeSurfacesOAuthErrorDescription(): Unit = runBlocking {
        val oauth = client { req ->
            req.jsonResponse("""{"error":"invalid_grant","error_description":"Code was already redeemed."}""", 400)
        }
        val config = VoiceOAuth.googleConfig("test-google-client.apps.googleusercontent.com", "desktop-secret")
        val http = OkHttpClient.Builder().followRedirects(false).build()
        try {
            oauth.beginSignIn(config, timeoutMs = 10_000).use { flow ->
                val auth = flow.authorizeUrl.toHttpUrl()
                val redirect = requireNotNull(auth.queryParameter("redirect_uri")).toHttpUrl()
                val state = requireNotNull(auth.queryParameter("state"))

                val pending = async(Dispatchers.IO) { runCatching { flow.complete() } }
                withContext(Dispatchers.IO) {
                    val cb = redirect.newBuilder()
                        .addQueryParameter("code", "used-code")
                        .addQueryParameter("state", state)
                        .build()
                    http.newCall(Request.Builder().url(cb).build()).execute().use { assertEquals(400, it.code) }
                }
                val err = pending.await().exceptionOrNull()?.message.orEmpty()
                assertTrue(err.contains("HTTP 400"))
                assertTrue(err.contains("invalid_grant"))
                assertTrue(err.contains("Code was already redeemed."))
            }
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }
}
