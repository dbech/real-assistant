package dev.realassistant.mcp

import java.io.IOException
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class T3PairingTest {
    private val origin = "https://assistant.invalid:9443"
    private val endpoint = "$origin/mcp".toHttpUrl()
    private val plain = "ABCD2345EFGH"
    private val session = "fixture.test"
    private val requests = mutableListOf<Request>()

    // Intercept every exchange in memory, including malformed and cancelled requests.
    private fun exchange(reply: (Call, Request) -> Response) = T3Pairing.Exchange(
        OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
            .addInterceptor {
                requests.add(it.request())
                reply(it.call(), it.request())
            }.build(),
    )

    private fun Request.bodyText() = Buffer().also { body!!.writeTo(it) }.readUtf8()

    private fun Request.response(data: String, status: Int = 200) = Response.Builder()
        .request(this).protocol(Protocol.HTTP_1_1).code(status).message("test")
        .body(data.toResponseBody()).build()

    private fun fixture(change: (String) -> String = { it }) = exchange { _, request ->
        when (request.url.encodedPath) {
            "/oauth/mcp/register" -> request.response("""{"client_id":"public-client"}""", 201)
            "/oauth/mcp/decision" -> {
                val auth = JSONObject(request.bodyText()).getJSONObject("authorization")
                val callback = auth.getString("redirect_uri").toHttpUrl().newBuilder()
                    .addQueryParameter("code", "authorization-code")
                    .addQueryParameter("state", auth.getString("state"))
                    .addQueryParameter("iss", origin)
                    .build()
                request.response(JSONObject().put("redirectTo", change(callback.toString())).toString())
            }
            "/oauth/mcp/token" -> request.response(
                """{"access_token":"$session","token_type":"Bearer","expires_in":2592000}""",
            )
            "/oauth/mcp/revoke" -> request.response("")
            "/.well-known/t3/environment" -> request.response("""{"environmentId":"env-1","label":"Desktop"}""")
            else -> request.response("Unexpected URL", 404)
        }
    }

    @Test fun pairingBindsPkceToTheHostThenRevokesWithAFormPost() = runBlocking {
        val client = fixture()
        val token = client.pair(endpoint, " abcd-2345 efgh ")
        assertEquals(session, token)
        client.revoke(endpoint, token)
        assertEquals(listOf("register", "decision", "token", "revoke"),
            requests.map { it.url.pathSegments.last() })
        requests.forEach {
            assertEquals("POST", it.method)
            assertEquals(endpoint.host, it.url.host)
            assertEquals(endpoint.port, it.url.port)
            assertTrue(it.url.isHttps && it.body!!.isOneShot())
            assertNull(it.url.query)
            assertNull(it.header("Authorization"))
        }
        val registration = JSONObject(requests[0].bodyText())
        assertFalse(registration.has("software_id"))
        val redirect = registration.getJSONArray("redirect_uris").getString(0)
        assertEquals("127.0.0.1", redirect.toHttpUrl().host)
        val decision = JSONObject(requests[1].bodyText())
        val approval = decision.getJSONObject("decision")
        assertEquals("pairing-code", approval.getString("_tag"))
        assertEquals("approval-required", approval.getString("access"))
        assertEquals(plain, approval.getString("code"))
        val auth = decision.getJSONObject("authorization")
        assertEquals("S256", auth.getString("code_challenge_method"))
        assertEquals("public-client", auth.getString("client_id"))
        assertEquals(endpoint.toString(), auth.getString("resource"))
        assertEquals(redirect, auth.getString("redirect_uri"))
        assertEquals("application/x-www-form-urlencoded", requests[2].body!!.contentType().toString())
        val form = endpoint.newBuilder().encodedQuery(requests[2].bodyText()).build()
        assertEquals("authorization_code", form.queryParameter("grant_type"))
        assertEquals("authorization-code", form.queryParameter("code"))
        assertEquals(redirect, form.queryParameter("redirect_uri"))
        assertEquals(endpoint.toString(), form.queryParameter("resource"))
        val verifier = requireNotNull(form.queryParameter("code_verifier"))
        assertEquals(43, verifier.length)
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(digest), auth.getString("code_challenge"))
        assertEquals("token=$session", requests[3].bodyText())

        client.pair(endpoint, plain)
        val next = JSONObject(requests[5].bodyText()).getJSONObject("authorization")
        assertNotEquals(auth.getString("state"), next.getString("state"))
        assertNotEquals(auth.getString("code_challenge"), next.getString("code_challenge"))
    }

    @Test fun appApprovalCodesUseOnlyTheSpecifiedLevel() = runBlocking {
        val client = fixture()
        for ((prefix, expected) in mapOf(
            "READ" to "read-only", "SUPERVISED" to "approval-required",
            "EDITS" to "auto-accept-edits", "AUTO" to "auto", "FULL" to "full-access",
        )) {
            val code = "$prefix-$plain"
            client.pair(endpoint, code.lowercase())
            val approval = JSONObject(requests[requests.size - 2].bodyText()).getJSONObject("decision")
            assertEquals(code, approval.getString("code"))
            assertEquals(expected, approval.getString("access"))
        }
    }

    @Test fun endpointAndCodeAreValidatedBeforeAnyRequest() = runBlocking {
        val client = fixture()
        for (bad in listOf("http://assistant.invalid/mcp", "$origin/api", "$origin/mcp?k=v",
            "$origin/mcp#fragment", "https://user:password@assistant.invalid/mcp")) {
            assertTrue(runCatching { client.pair(bad.toHttpUrl(), plain) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { client.revoke(bad.toHttpUrl(), session) }.exceptionOrNull() is IllegalArgumentException)
        }
        for (bad in listOf("", "UNKNOWN-$plain", "FULL-short", "https://assistant.invalid/pair#token=$plain")) {
            assertTrue(runCatching { client.pair(endpoint, bad) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun invalidDecisionsNeverReachTheTokenEndpoint() = runBlocking {
        val tamper: List<(String) -> String> = listOf(
            { it.replace("127.0.0.1", "other.invalid") },
            { it.replace("state=", "state=wrong") },
            { it.replace("iss=", "iss=wrong") },
            { "$it&code=duplicate" },
            { "$it&error=access_denied" },
        )
        for (change in tamper) {
            val failure = runCatching { fixture(change).pair(endpoint, plain) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertFalse(failure.toString().contains("authorization-code"))
        }
        assertEquals(tamper.size * 2, requests.size)
        assertFalse(requests.any { it.url.encodedPath.endsWith("/token") })
    }

    @Test fun errorsNeverContainCredentialsOrServerContent() = runBlocking {
        for (client in listOf(
            exchange { _, request -> request.response("rejected $plain", 400) },
            exchange { _, request -> request.response("malformed $plain") },
            exchange { _, _ -> throw IOException("transport $plain") },
        )) {
            val failure = runCatching { client.pair(endpoint, plain) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertFalse(failure!!.stackTraceToString().contains(plain))
        }
        assertEquals(3, requests.size)
    }

    @Test fun cancellationStopsTheInFlightCall() = runBlocking {
        val started = CompletableDeferred<Call>()
        val release = CountDownLatch(1)
        val client = exchange { call, request ->
            started.complete(call)
            release.await(5, TimeUnit.SECONDS)
            request.response("cancelled")
        }
        val job = async { client.pair(endpoint, plain) }
        try {
            val call = withTimeout(5_000) { started.await() }
            job.cancelAndJoin()
            assertTrue(call.isCanceled())
        } finally {
            release.countDown()
        }
    }

    @Test fun browserOAuthSignInExchangesPkceOverLoopbackAndIgnoresNoise(): Unit = runBlocking {
        val client = fixture()
        val http = OkHttpClient.Builder().followRedirects(false).build()
        try {
            client.beginBrowserSignIn(endpoint, timeoutMs = 10_000).use { flow ->
                val authorize = flow.authorizeUrl.toHttpUrl()
                assertEquals("/oauth/mcp/authorize", authorize.encodedPath)
                assertEquals("code", authorize.queryParameter("response_type"))
                assertEquals("public-client", authorize.queryParameter("client_id"))
                assertEquals("S256", authorize.queryParameter("code_challenge_method"))
                assertEquals(endpoint.toString(), authorize.queryParameter("resource"))
                val redirect = requireNotNull(authorize.queryParameter("redirect_uri")).toHttpUrl()
                assertEquals("127.0.0.1", redirect.host)
                assertEquals("/callback", redirect.encodedPath)
                val state = requireNotNull(authorize.queryParameter("state"))
                val challenge = requireNotNull(authorize.queryParameter("code_challenge"))

                var savedToken: String? = null
                val pending = async(Dispatchers.IO) { flow.complete { savedToken = it } }
                withContext(Dispatchers.IO) {
                    // Browser noise: an open idle preconnect, favicon, and stale state must not block or abort sign-in.
                    Socket("127.0.0.1", redirect.port).use { _ ->
                        http.newCall(Request.Builder().url(redirect.newBuilder().encodedPath("/favicon.ico").build()).build())
                            .execute().use { assertEquals(404, it.code) }
                        http.newCall(Request.Builder().url(redirect.newBuilder().addQueryParameter("state", "stale").build()).build())
                            .execute().use { assertEquals(400, it.code) }

                        val callbackUrl = redirect.newBuilder()
                            .addQueryParameter("code", "browser-code")
                            .addQueryParameter("state", state)
                            .addQueryParameter("iss", origin)
                            .build()
                        http.newCall(Request.Builder().url(callbackUrl).build()).execute().use { reply ->
                            assertEquals(200, reply.code)
                            val html = reply.body!!.string()
                            assertTrue(html.contains("realassistant://oauth-return"))
                            assertFalse(html.contains("browser-code"))
                        }
                    }
                }
                assertEquals(session, pending.await())
                assertEquals(session, savedToken)
                assertEquals(listOf("register", "token"), requests.map { it.url.pathSegments.last() })
                val form = endpoint.newBuilder().encodedQuery(requests[1].bodyText()).build()
                assertEquals("browser-code", form.queryParameter("code"))
                assertEquals(redirect.toString(), form.queryParameter("redirect_uri"))
                val verifier = requireNotNull(form.queryParameter("code_verifier"))
                val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
                assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(digest), challenge)
            }
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test fun browserOAuthSaveFailureRevokesIssuedSessionAndReportsErrorToBrowser(): Unit = runBlocking {
        val http = OkHttpClient.Builder().followRedirects(false).build()
        try {
            fixture().beginBrowserSignIn(endpoint, timeoutMs = 10_000).use { flow ->
                val authorize = flow.authorizeUrl.toHttpUrl()
                val redirect = requireNotNull(authorize.queryParameter("redirect_uri")).toHttpUrl()
                val state = requireNotNull(authorize.queryParameter("state"))
                val pending = async(Dispatchers.IO) {
                    runCatching { flow.complete { throw IOException("keystore locked") } }
                }
                withContext(Dispatchers.IO) {
                    val callbackUrl = redirect.newBuilder()
                        .addQueryParameter("code", "browser-code")
                        .addQueryParameter("state", state)
                        .addQueryParameter("iss", origin)
                        .build()
                    http.newCall(Request.Builder().url(callbackUrl).build()).execute().use { reply ->
                        assertEquals(400, reply.code)
                        assertTrue(reply.body!!.string().contains("Sign-in failed"))
                    }
                }
                assertTrue(pending.await().exceptionOrNull() is IOException)
                assertEquals(listOf("register", "token", "revoke"), requests.map { it.url.pathSegments.last() })
            }
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test fun browserOAuthDenialAndWrongIssuerNeverHitTokenEndpoint(): Unit = runBlocking {
        val http = OkHttpClient.Builder().followRedirects(false).build()
        try {
            // Denial case
            fixture().beginBrowserSignIn(endpoint, timeoutMs = 10_000).use { flow ->
                val authorize = flow.authorizeUrl.toHttpUrl()
                val redirect = requireNotNull(authorize.queryParameter("redirect_uri")).toHttpUrl()
                val state = requireNotNull(authorize.queryParameter("state"))
                val pending = async(Dispatchers.IO) { runCatching { flow.complete() } }
                withContext(Dispatchers.IO) {
                    val deniedUrl = redirect.newBuilder()
                        .addQueryParameter("error", "access_denied")
                        .addQueryParameter("state", state)
                        .build()
                    http.newCall(Request.Builder().url(deniedUrl).build()).execute().use { assertEquals(200, it.code) }
                }
                assertTrue(pending.await().exceptionOrNull() is T3Pairing.BrowserSignInDenied)
            }
            // Tampered issuer case
            fixture().beginBrowserSignIn(endpoint, timeoutMs = 10_000).use { flow ->
                val authorize = flow.authorizeUrl.toHttpUrl()
                val redirect = requireNotNull(authorize.queryParameter("redirect_uri")).toHttpUrl()
                val state = requireNotNull(authorize.queryParameter("state"))
                val pending = async(Dispatchers.IO) { runCatching { flow.complete() } }
                withContext(Dispatchers.IO) {
                    val badIss = redirect.newBuilder()
                        .addQueryParameter("code", "browser-code")
                        .addQueryParameter("state", state)
                        .addQueryParameter("iss", "https://wrong.invalid")
                        .build()
                    http.newCall(Request.Builder().url(badIss).build()).execute().use { assertEquals(400, it.code) }
                }
                assertTrue(pending.await().exceptionOrNull() is IOException)
            }
            assertFalse(requests.any { it.url.encodedPath.endsWith("/token") })
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test fun fetchesRealEnvironmentLabelFromWellKnownMetadata() = runBlocking {
        assertEquals("Desktop", fixture().fetchEnvironmentLabel(endpoint))
        val unlabeled = exchange { _, request -> request.response("""{"environmentId":"env-1"}""") }
        assertNull(unlabeled.fetchEnvironmentLabel(endpoint))
        val offline = exchange { _, _ -> throw IOException("unreachable") }
        assertNull(offline.fetchEnvironmentLabel(endpoint))
    }
}
