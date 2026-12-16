package dev.realassistant.voice

import dev.realassistant.runtime.VoiceGender
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class ModelCatalogTest {
    private fun catalog(inspect: (Request) -> Response) = ModelCatalog.Client(
        OkHttpClient.Builder().addInterceptor { inspect(it.request()) }.build(),
    )

    private fun Request.ok(json: String) = Response.Builder()
        .request(this).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body(json.toResponseBody()).build()

    @Test fun geminiDiscoveryPaginatesFiltersForBidiGenerateContentAndSupportsBearerAuth() = runBlocking {
        val seenTokens = mutableListOf<String?>()
        var seenAuth: String? = null
        var seenProject: String? = null
        val client = catalog { req ->
            seenAuth = req.header("Authorization")
            seenProject = req.header("x-goog-user-project")
            val token = req.url.queryParameter("pageToken")
            seenTokens.add(token)
            if (token == null) {
                req.ok(
                    """{"models":[
                        {"name":"models/gemini-2.5-pro","displayName":"Gemini 2.5 Pro","supportedGenerationMethods":["generateContent"]},
                        {"name":"models/gemini-3.5-live-translate","displayName":"Gemini 3.5 Live Translate Preview","supportedGenerationMethods":["bidiGenerateContent"]},
                        {"name":"models/gemini-3.5-transcribe-live","displayName":"Gemini 3.5 Transcribe Live","supportedGenerationMethods":["bidiGenerateContent"]},
                        {"name":"models/gemini-3.1-flash-live-preview","displayName":"Gemini 3.1 Flash Live","supportedGenerationMethods":["bidiGenerateContent"]}
                    ],"nextPageToken":"page-2"}""",
                )
            } else {
                req.ok(
                    """{"models":[
                        {"name":"models/gemini-4-live","displayName":"Gemini 4 Live","supportedGenerationMethods":["generateContent","bidiGenerateContent"]}
                    ]}""",
                )
            }
        }
        val models = client.discoverGeminiLive(bearerToken = "ya29.tok", userProject = "my-gcp-proj")
        assertEquals("Bearer ya29.tok", seenAuth)
        assertEquals("my-gcp-proj", seenProject)
        assertEquals(listOf(null, "page-2"), seenTokens)
        assertEquals(listOf("gemini-4-live", "gemini-3.1-flash-live-preview"), models.map { it.id })
        assertEquals("Gemini 4 Live", models.first().displayName)
    }

    @Test fun openAiDiscoveryFiltersForGaRealtimeModelsAndExcludesRetiredPreviews() = runBlocking {
        var seenAuth: String? = null
        val client = catalog { req ->
            seenAuth = req.header("Authorization")
            req.ok(
                """{"data":[
                    {"id":"gpt-5"},
                    {"id":"gpt-4o-realtime-preview-2024-12-17"},
                    {"id":"gpt-realtime-mini"},
                    {"id":"gpt-realtime"},
                    {"id":"gpt-4o-mini-transcribe-realtime"}
                ]}""",
            )
        }
        val models = client.discoverOpenAiRealtime("sk-test")
        assertEquals("Bearer sk-test", seenAuth)
        assertEquals(listOf("gpt-realtime", "gpt-realtime-mini"), models.map { it.id })
    }

    @Test fun xaiDiscoveryFiltersVoiceModelsAndFallsBackToDocumentedDefaults() = runBlocking {
        var seenAuth: String? = null
        val client = catalog { req ->
            seenAuth = req.header("Authorization")
            req.ok("""{"data":[{"id":"grok-4"},{"id":"grok-voice-3.0"},{"id":"grok-voice-latest"}]}""")
        }
        val models = client.discoverXaiVoice("xai-key")
        assertEquals("Bearer xai-key", seenAuth)
        assertEquals(listOf("grok-voice-latest", "grok-voice-3.0"), models.map { it.id })

        val fallbackClient = catalog { req -> req.ok("""{"data":[{"id":"grok-4"}]}""") }
        val defaults = fallbackClient.discoverXaiVoice("xai-key")
        assertEquals(listOf("grok-voice-latest", "grok-voice-3.0"), defaults.map { it.id })
    }

    @Test fun geminiVoiceDiscoveryParsesPrebuiltVoicesAndFallsBackGracefully() = runBlocking {
        var seenAuth: String? = null
        var seenProject: String? = null
        val seenTokens = mutableListOf<String?>()
        val client = catalog { req ->
            seenAuth = req.header("Authorization")
            seenProject = req.header("x-goog-user-project")
            assertEquals("prebuilt", req.url.queryParameter("type"))
            assertEquals("1000", req.url.queryParameter("page_size"))
            val token = req.url.queryParameter("page_token")
            seenTokens.add(token)
            if (token == null) {
                req.ok(
                    """{"voices":[
                        {"id":"en-us-advisor-2","display_name":"Authoritative Advisor 2","gender":"female"},
                        {"id":"es-es-advisor-8","display_name":"Authoritative Advisor 8","gender":"male"},
                        {"id":"Kore","display_name":"Kore","persona":"Firm","gender":"female"}
                    ],"next_page_token":"p2"}""",
                )
            } else {
                req.ok(
                    """{"voices":[
                        {"name":"voices/Aoede","displayName":"Aoede","gender":"Female"},
                        {"id":"Puck","display_name":"Puck","gender":"male"}
                    ]}""",
                )
            }
        }
        val voices = client.discoverGeminiVoices(bearerToken = "ya29.tok", userProject = "proj-1")
        assertEquals("Bearer ya29.tok", seenAuth)
        assertEquals("proj-1", seenProject)
        assertEquals(listOf(null, "p2"), seenTokens)
        assertEquals(listOf("Aoede", "Kore", "Puck"), voices.map { it.id })
        assertEquals("Firm", voices.first { it.id == "Kore" }.detail)
        // Gender is captured on VoiceOption.gender for filtering without leaking into detail.
        assertEquals("Breezy", voices.first { it.id == "Aoede" }.detail)
        assertEquals("Upbeat", voices.first { it.id == "Puck" }.detail)
        assertEquals(listOf("Puck"), ModelCatalog.filterVoices(voices, VoiceGender.MALE).map { it.id })
        assertEquals(listOf("Aoede", "Kore"), ModelCatalog.filterVoices(voices, VoiceGender.FEMALE).map { it.id })

        // HTTP failure falls back cleanly to the 30 official Gemini Live voices.
        val failing = catalog { req ->
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                .body("{}".toResponseBody()).build()
        }
        val fallback = failing.discoverGeminiVoices(apiKey = "test-key")
        assertEquals(ModelCatalog.GEMINI_DEFAULT_VOICES, fallback)
    }
}
