package dev.realassistant.voice

import dev.realassistant.runtime.VoiceGender
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

data class DiscoveredModel(val id: String, val displayName: String)

data class VoiceOption(
    val id: String,
    val label: String,
    val detail: String = "",
    val gender: VoiceGender = VoiceGender.ALL,
)

data class LanguageOption(val code: String, val label: String)

/** Discovers live voice-capable models and prebuilt voices so users pick instead of typing. */
internal object ModelCatalog {
    private const val MAX_REPLY = 4L * 1024 * 1024
    private const val MAX_PAGES = 5
    private val CORE_GEMINI_VOICE_ID = Regex("^[A-Za-z]+$")
    private val geminiModelsUrl = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100".toHttpUrl()
    private val geminiVoicesUrl = "https://generativelanguage.googleapis.com/v1beta/voices?type=prebuilt&page_size=1000".toHttpUrl()
    private val openAiModelsUrl = "https://api.openai.com/v1/models".toHttpUrl()
    private val xaiModelsUrl = "https://api.x.ai/v1/models".toHttpUrl()

    val GEMINI_DEFAULT_VOICES: List<VoiceOption> = listOf(
        VoiceOption("Zephyr", "Zephyr", "Bright", VoiceGender.FEMALE),
        VoiceOption("Puck", "Puck", "Upbeat", VoiceGender.MALE),
        VoiceOption("Charon", "Charon", "Informative", VoiceGender.MALE),
        VoiceOption("Kore", "Kore", "Firm", VoiceGender.FEMALE),
        VoiceOption("Fenrir", "Fenrir", "Excitable", VoiceGender.MALE),
        VoiceOption("Leda", "Leda", "Youthful", VoiceGender.FEMALE),
        VoiceOption("Orus", "Orus", "Firm", VoiceGender.MALE),
        VoiceOption("Aoede", "Aoede", "Breezy", VoiceGender.FEMALE),
        VoiceOption("Callirrhoe", "Callirrhoe", "Easy-going", VoiceGender.FEMALE),
        VoiceOption("Autonoe", "Autonoe", "Bright", VoiceGender.FEMALE),
        VoiceOption("Enceladus", "Enceladus", "Breathy", VoiceGender.MALE),
        VoiceOption("Iapetus", "Iapetus", "Clear", VoiceGender.MALE),
        VoiceOption("Umbriel", "Umbriel", "Easy-going", VoiceGender.MALE),
        VoiceOption("Algieba", "Algieba", "Smooth", VoiceGender.MALE),
        VoiceOption("Despina", "Despina", "Smooth", VoiceGender.FEMALE),
        VoiceOption("Erinome", "Erinome", "Clear", VoiceGender.FEMALE),
        VoiceOption("Algenib", "Algenib", "Gravelly", VoiceGender.MALE),
        VoiceOption("Rasalgethi", "Rasalgethi", "Informative", VoiceGender.MALE),
        VoiceOption("Laomedeia", "Laomedeia", "Upbeat", VoiceGender.FEMALE),
        VoiceOption("Achernar", "Achernar", "Soft", VoiceGender.FEMALE),
        VoiceOption("Alnilam", "Alnilam", "Firm", VoiceGender.MALE),
        VoiceOption("Schedar", "Schedar", "Even", VoiceGender.MALE),
        VoiceOption("Gacrux", "Gacrux", "Mature", VoiceGender.FEMALE),
        VoiceOption("Pulcherrima", "Pulcherrima", "Forward", VoiceGender.FEMALE),
        VoiceOption("Achird", "Achird", "Friendly", VoiceGender.MALE),
        VoiceOption("Zubenelgenubi", "Zubenelgenubi", "Casual", VoiceGender.MALE),
        VoiceOption("Vindemiatrix", "Vindemiatrix", "Gentle", VoiceGender.FEMALE),
        VoiceOption("Sadachbia", "Sadachbia", "Lively", VoiceGender.MALE),
        VoiceOption("Sadaltager", "Sadaltager", "Knowledgeable", VoiceGender.MALE),
        VoiceOption("Sulafat", "Sulafat", "Warm", VoiceGender.FEMALE),
    )

    val GEMINI_LANGUAGES: List<LanguageOption> = listOf(
        LanguageOption("", "Auto"),
        LanguageOption("en-AU", "English (Australia)"),
        LanguageOption("en-US", "English (US)"),
        LanguageOption("en-GB", "English (UK)"),
        LanguageOption("en-IN", "English (India)"),
        LanguageOption("es-ES", "Spanish (Spain)"),
        LanguageOption("es-US", "Spanish (US)"),
        LanguageOption("fr-FR", "French (France)"),
        LanguageOption("fr-CA", "French (Canada)"),
        LanguageOption("de-DE", "German"),
        LanguageOption("it-IT", "Italian"),
        LanguageOption("pt-BR", "Portuguese (Brazil)"),
        LanguageOption("ja-JP", "Japanese"),
        LanguageOption("ko-KR", "Korean"),
        LanguageOption("zh-CN", "Chinese (Mandarin)"),
        LanguageOption("nl-NL", "Dutch"),
        LanguageOption("pl-PL", "Polish"),
        LanguageOption("ru-RU", "Russian"),
        LanguageOption("tr-TR", "Turkish"),
        LanguageOption("hi-IN", "Hindi"),
        LanguageOption("ar-XA", "Arabic"),
        LanguageOption("id-ID", "Indonesian"),
        LanguageOption("vi-VN", "Vietnamese"),
        LanguageOption("th-TH", "Thai"),
    )

    val OPENAI_VOICES: List<VoiceOption> = listOf(
        VoiceOption("marin", "Marin", "Recommended", VoiceGender.FEMALE),
        VoiceOption("cedar", "Cedar", "Recommended", VoiceGender.MALE),
        VoiceOption("alloy", "Alloy", "", VoiceGender.ALL),
        VoiceOption("ash", "Ash", "", VoiceGender.MALE),
        VoiceOption("ballad", "Ballad", "", VoiceGender.MALE),
        VoiceOption("coral", "Coral", "", VoiceGender.FEMALE),
        VoiceOption("echo", "Echo", "", VoiceGender.MALE),
        VoiceOption("sage", "Sage", "", VoiceGender.FEMALE),
        VoiceOption("shimmer", "Shimmer", "", VoiceGender.FEMALE),
        VoiceOption("verse", "Verse", "", VoiceGender.MALE),
    )

    val OPENAI_SPEEDS: List<Pair<Float, String>> = listOf(
        0.5f to "0.5×",
        0.75f to "0.75×",
        0.9f to "0.9×",
        1.0f to "Normal (1.0×)",
        1.1f to "1.1×",
        1.25f to "1.25×",
        1.5f to "1.5×",
    )

    val XAI_VOICES: List<VoiceOption> = listOf(
        VoiceOption("eve", "Eve", "Energetic", VoiceGender.FEMALE),
        VoiceOption("ara", "Ara", "Warm", VoiceGender.FEMALE),
        VoiceOption("rex", "Rex", "Professional", VoiceGender.MALE),
        VoiceOption("sal", "Sal", "Balanced", VoiceGender.ALL),
        VoiceOption("leo", "Leo", "Authoritative", VoiceGender.MALE),
    )

    fun filterVoices(voices: List<VoiceOption>, gender: VoiceGender): List<VoiceOption> =
        if (gender == VoiceGender.ALL) voices
        else voices.filter { it.gender == gender }.ifEmpty { voices }

    private val defaultClient = Client(
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build(),
    )

    suspend fun discoverGeminiLive(
        apiKey: String = "",
        bearerToken: String = "",
        userProject: String = "",
    ): List<DiscoveredModel> = defaultClient.discoverGeminiLive(apiKey, bearerToken, userProject)

    suspend fun discoverGeminiVoices(
        apiKey: String = "",
        bearerToken: String = "",
        userProject: String = "",
    ): List<VoiceOption> = defaultClient.discoverGeminiVoices(apiKey, bearerToken, userProject)

    suspend fun discoverOpenAiRealtime(apiKey: String): List<DiscoveredModel> =
        defaultClient.discoverOpenAiRealtime(apiKey)

    suspend fun discoverXaiVoice(apiKey: String): List<DiscoveredModel> =
        defaultClient.discoverXaiVoice(apiKey)

    internal class Client(
        private val calls: Call.Factory,
        private val geminiUrl: HttpUrl = geminiModelsUrl,
        private val openAiUrl: HttpUrl = openAiModelsUrl,
        private val xaiUrl: HttpUrl = xaiModelsUrl,
        private val geminiVoicesEndpoint: HttpUrl = geminiVoicesUrl,
    ) {
        suspend fun discoverGeminiLive(
            apiKey: String = "",
            bearerToken: String = "",
            userProject: String = "",
        ): List<DiscoveredModel> {
            require(apiKey.isNotBlank() || bearerToken.isNotBlank()) { "Sign in or add a Gemini key first." }
            val found = mutableListOf<DiscoveredModel>()
            var pageToken: String? = null
            for (page in 0 until MAX_PAGES) {
                val url = if (pageToken.isNullOrBlank()) geminiUrl else {
                    geminiUrl.newBuilder().setQueryParameter("pageToken", pageToken).build()
                }
                val request = Request.Builder().url(url).apply {
                    if (bearerToken.isNotBlank()) {
                        header("Authorization", "Bearer $bearerToken")
                        if (userProject.isNotBlank()) header("x-goog-user-project", userProject.trim())
                    } else {
                        header("x-goog-api-key", apiKey.trim())
                    }
                }.build()
                val body = getJson(request)
                val rows = body.optJSONArray("models")
                if (rows != null) {
                    for (i in 0 until rows.length()) {
                        val item = rows.optJSONObject(i) ?: continue
                        val methods = item.optJSONArray("supportedGenerationMethods") ?: continue
                        val supportsLive = (0 until methods.length()).any {
                            methods.optString(it).equals("bidiGenerateContent", ignoreCase = true)
                        }
                        if (!supportsLive) continue
                        val id = item.optString("name").removePrefix("models/").trim()
                        if (id.isBlank()) continue
                        val label = item.optString("displayName").trim().ifBlank { id }
                        val combined = "$id $label".lowercase()
                        if ("translate" in combined || "transcribe" in combined) continue
                        found.add(DiscoveredModel(id, label))
                    }
                }
                pageToken = body.optString("nextPageToken").trim().takeIf { it.isNotBlank() }
                if (pageToken == null) break
            }
            return found.distinctBy { it.id }.sortedWith(
                compareByDescending<DiscoveredModel> { it.id == GeminiLive.DEFAULT_MODEL }
                    .thenByDescending { it.id.contains("live", ignoreCase = true) }
                    .thenBy { it.displayName.lowercase() },
            )
        }

        suspend fun discoverGeminiVoices(
            apiKey: String = "",
            bearerToken: String = "",
            userProject: String = "",
        ): List<VoiceOption> {
            if (apiKey.isBlank() && bearerToken.isBlank()) return GEMINI_DEFAULT_VOICES
            val defaultTones = GEMINI_DEFAULT_VOICES.associate { it.id.lowercase() to it.detail }
            val defaultGenders = GEMINI_DEFAULT_VOICES.associate { it.id.lowercase() to it.gender }
            val found = mutableListOf<VoiceOption>()
            var pageToken: String? = null
            for (page in 0 until MAX_PAGES) {
                val url = if (pageToken.isNullOrBlank()) geminiVoicesEndpoint else {
                    geminiVoicesEndpoint.newBuilder().setQueryParameter("page_token", pageToken).build()
                }
                val request = Request.Builder().url(url).apply {
                    if (bearerToken.isNotBlank()) {
                        header("Authorization", "Bearer $bearerToken")
                        if (userProject.isNotBlank()) header("x-goog-user-project", userProject.trim())
                    } else {
                        header("x-goog-api-key", apiKey.trim())
                    }
                }.build()
                val body = try {
                    getJson(request)
                } catch (_: IOException) {
                    return if (found.isNotEmpty()) {
                        found.distinctBy { it.id.lowercase() }.sortedBy { it.label.lowercase() }
                    } else {
                        GEMINI_DEFAULT_VOICES
                    }
                }
                val rows = body.optJSONArray("voices")
                if (rows != null) {
                    for (i in 0 until rows.length()) {
                        val item = rows.optJSONObject(i) ?: continue
                        val rawId = item.optString("id").trim()
                        val rawName = item.optString("name").removePrefix("voices/").trim()
                        val id = rawId.ifBlank { rawName }
                        // Keep core single-word Gemini Live prebuilt voices (Puck, Kore, Aoede, ...),
                        // filtering out locale-prefixed numbered Extended Voice Library TTS personas.
                        if (!CORE_GEMINI_VOICE_ID.matches(id)) continue
                        val display = item.optString("displayName")
                            .ifBlank { item.optString("display_name") }
                            .trim()
                        val label = display.takeIf { CORE_GEMINI_VOICE_ID.matches(it) } ?: id
                        val detail = listOfNotNull(
                            item.optString("persona").trim().takeIf { it.isNotBlank() },
                            defaultTones[id.lowercase()]?.takeIf { it.isNotBlank() },
                        ).firstOrNull().orEmpty()
                        val gender = when (item.optString("gender").trim().lowercase()) {
                            "male" -> VoiceGender.MALE
                            "female" -> VoiceGender.FEMALE
                            else -> defaultGenders[id.lowercase()] ?: VoiceGender.ALL
                        }
                        found.add(VoiceOption(id, label, detail, gender))
                    }
                }
                pageToken = body.optString("next_page_token")
                    .ifBlank { body.optString("nextPageToken") }
                    .trim()
                    .takeIf { it.isNotBlank() }
                if (pageToken == null) break
            }
            return if (found.isEmpty()) {
                GEMINI_DEFAULT_VOICES
            } else {
                found.distinctBy { it.id.lowercase() }.sortedBy { it.label.lowercase() }
            }
        }

        suspend fun discoverOpenAiRealtime(apiKey: String): List<DiscoveredModel> {
            require(apiKey.isNotBlank()) { "Add an OpenAI API key first." }
            val request = Request.Builder().url(openAiUrl)
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .build()
            val body = getJson(request)
            val rows = body.optJSONArray("data") ?: return emptyList()
            val found = mutableListOf<DiscoveredModel>()
            for (i in 0 until rows.length()) {
                val item = rows.optJSONObject(i) ?: continue
                val id = item.optString("id").trim()
                if (id.isBlank()) continue
                val lower = id.lowercase()
                if ("realtime" !in lower) continue
                // Exclude retired beta preview IDs and non-conversation transcription/TTS models.
                if ("preview" in lower || "transcribe" in lower || "tts" in lower) continue
                found.add(DiscoveredModel(id, id))
            }
            return found.distinctBy { it.id }.sortedWith(
                compareByDescending<DiscoveredModel> { it.id == OpenAiRealtime.DEFAULT_MODEL }
                    .thenBy { it.id.contains("mini", ignoreCase = true) }
                    .thenByDescending { it.id },
            )
        }

        suspend fun discoverXaiVoice(apiKey: String): List<DiscoveredModel> {
            require(apiKey.isNotBlank()) { "Add an xAI API key first." }
            val request = Request.Builder().url(xaiUrl)
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .build()
            val body = getJson(request)
            val rows = body.optJSONArray("data")
            val found = mutableListOf<DiscoveredModel>()
            if (rows != null) {
                for (i in 0 until rows.length()) {
                    val item = rows.optJSONObject(i) ?: continue
                    val id = item.optString("id").trim()
                    if (id.isBlank()) continue
                    val lower = id.lowercase()
                    if ("voice" !in lower && "realtime" !in lower) continue
                    found.add(DiscoveredModel(id, id))
                }
            }
            if (found.isEmpty()) {
                // xAI /v1/models may omit realtime voice aliases; surface the documented Grok Voice defaults.
                found.add(DiscoveredModel(OpenAiRealtime.DEFAULT_XAI_MODEL, "Grok Voice (latest)"))
                found.add(DiscoveredModel("grok-voice-3.0", "Grok Voice 3.0"))
            }
            return found.distinctBy { it.id }.sortedWith(
                compareByDescending<DiscoveredModel> { it.id == OpenAiRealtime.DEFAULT_XAI_MODEL }
                    .thenByDescending { it.id },
            )
        }

        private suspend fun getJson(request: Request): JSONObject = suspendCancellableCoroutine { cont ->
            val call = calls.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(IOException("Could not load available models."))
                }

                override fun onResponse(call: Call, response: Response) {
                    val parsed = try {
                        response.use {
                            if (!it.isSuccessful) null
                            else {
                                val source = it.body?.source() ?: throw IOException("Empty model list.")
                                if (source.request(MAX_REPLY + 1)) throw IOException("Model list too large.")
                                JSONObject(source.readUtf8())
                            }
                        }
                    } catch (_: Exception) {
                        cont.resumeWithException(IOException("Could not parse available models."))
                        return
                    }
                    if (parsed != null) cont.resume(parsed)
                    else cont.resumeWithException(IOException("Model discovery failed (HTTP ${response.code})."))
                }
            })
        }
    }
}
