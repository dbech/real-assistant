package dev.realassistant.runtime

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.realassistant.BuildConfig
import dev.realassistant.device.AssistantAccessibilityService
import dev.realassistant.device.ScreenAppOverride
import dev.realassistant.device.ScreenAppPolicy
import dev.realassistant.device.ScreenSafety
import dev.realassistant.voice.GeminiLive
import dev.realassistant.voice.OpenAiRealtime
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_NAME_LENGTH = 80

enum class VoiceBackend { GEMINI, OPENAI, XAI, CUSTOM }

enum class VoiceGender { ALL, FEMALE, MALE }

enum class ThemeMode { SYSTEM, LIGHT, DARK }

data class OAuthTokens(
    val accessToken: String,
    val refreshToken: String = "",
    val expiresAtMs: Long = 0L,
    val accountLabel: String = "",
) {
    override fun toString() = "OAuthTokens(redacted)"
}

data class Settings(
    val geminiKey: String = "",
    val model: String = GeminiLive.DEFAULT_MODEL,
    val endpoint: String = "",
    val customKey: String = "",
    val hosts: List<T3Host> = emptyList(),
    val voiceBackend: VoiceBackend = if (endpoint.isNotBlank()) VoiceBackend.CUSTOM else VoiceBackend.GEMINI,
    val googleOAuth: OAuthTokens? = null,
    val googleClientId: String = "",
    val googleClientSecret: String = "",
    val googleProjectId: String = "",
    val openAiKey: String = "",
    val openAiModel: String = OpenAiRealtime.DEFAULT_MODEL,
    val openAiVoice: String = OpenAiRealtime.DEFAULT_OPENAI_VOICE,
    val openAiSpeed: Float = 1.0f,
    val xAiKey: String = "",
    val xAiModel: String = OpenAiRealtime.DEFAULT_XAI_MODEL,
    val xAiVoice: String = OpenAiRealtime.DEFAULT_XAI_VOICE,
    val geminiVoice: String = "",
    val geminiLanguageCode: String = "",
    val geminiAffectiveDialog: Boolean = false,
    val voiceGender: VoiceGender = VoiceGender.ALL,
    val onboardingDone: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val saveHistory: Boolean = true,
    val historyRetentionDays: Int? = 90,
    val screenBlockedPackages: Set<String> = emptySet(),
    val screenAllowedPackages: Set<String> = emptySet(),
) {
    override fun toString() = "Settings(backend=$voiceBackend, hostCount=${hosts.size})"

    fun screenAppPolicy(): ScreenAppPolicy = ScreenAppPolicy(
        blockedPackages = screenBlockedPackages,
        allowedPackages = screenAllowedPackages,
    )

    fun withScreenAppOverride(packageName: String, override: ScreenAppOverride): Settings {
        val normalized = ScreenSafety.normalizePackageName(packageName)
        if (normalized.isEmpty()) return this
        val nextBlocked = screenBlockedPackages - normalized
        val nextAllowed = screenAllowedPackages - normalized
        return when (override) {
            ScreenAppOverride.DEFAULT -> copy(
                screenBlockedPackages = nextBlocked,
                screenAllowedPackages = nextAllowed,
            )
            ScreenAppOverride.BLOCK -> copy(
                screenBlockedPackages = if (ScreenSafety.isAlwaysBlockedPackage(normalized)) nextBlocked else nextBlocked + normalized,
                screenAllowedPackages = nextAllowed,
            )
            ScreenAppOverride.ALLOW -> copy(
                screenBlockedPackages = nextBlocked,
                screenAllowedPackages = if (ScreenSafety.isAlwaysBlockedPackage(normalized)) nextAllowed else nextAllowed + normalized,
            )
        }
    }

    fun effectiveGoogleClientId(): String = googleClientId.trim().ifBlank { BuildConfig.GOOGLE_OAUTH_CLIENT_ID }
    fun effectiveGoogleClientSecret(): String = googleClientSecret.trim().ifBlank { BuildConfig.GOOGLE_OAUTH_CLIENT_SECRET }
    fun effectiveGoogleProjectId(): String = googleProjectId.trim().ifBlank { BuildConfig.GOOGLE_OAUTH_PROJECT_ID }

    fun hasSameGoogleOAuthClientAs(other: Settings): Boolean =
        effectiveGoogleClientId() == other.effectiveGoogleClientId() &&
            effectiveGoogleClientSecret() == other.effectiveGoogleClientSecret()

    fun isVoiceReady(): Boolean = when (voiceBackend) {
        VoiceBackend.GEMINI -> googleOAuth != null || geminiKey.isNotBlank()
        VoiceBackend.OPENAI -> openAiKey.isNotBlank()
        VoiceBackend.XAI -> xAiKey.isNotBlank()
        VoiceBackend.CUSTOM -> endpoint.isNotBlank()
    }

    fun validate() {
        when (voiceBackend) {
            VoiceBackend.GEMINI -> require(model.isNotBlank()) { "Choose a Gemini voice model." }
            VoiceBackend.OPENAI -> {
                require(openAiModel.isNotBlank()) { "Choose an OpenAI Realtime model." }
                require(!openAiModel.contains("preview", ignoreCase = true)) {
                    "Preview OpenAI Realtime models are retired. Choose gpt-realtime or gpt-realtime-mini."
                }
            }
            VoiceBackend.XAI -> require(xAiModel.isNotBlank()) { "Choose an xAI Grok Voice model." }
            VoiceBackend.CUSTOM -> {
                require(model.isNotBlank()) { "Enter a voice model ID." }
                require(endpoint.isNotBlank()) { "Enter a WebSocket URL." }
            }
        }
        if (endpoint.isNotBlank()) {
            val uri = runCatching { URI(endpoint) }.getOrNull()
            require(uri?.scheme == "wss" && uri.host != null && uri.userInfo == null && uri.fragment == null && uri.query == null) {
                "Use a wss:// endpoint without credentials, a query or URL fragment."
            }
        }
        require(openAiSpeed in 0.25f..1.5f) { "Choose an OpenAI speech speed between 0.25× and 1.5×." }
        require(hosts.distinctBy { it.name.lowercase() }.size == hosts.size) { "Choose a unique host name." }
        require(hosts.distinctBy { it.endpoint }.size == hosts.size) { "That host is already connected." }
    }

    internal fun pairingTarget(nickname: String, url: String): Pair<String, HttpUrl> {
        val endpoint = T3Host.parseEndpoint(url)
        val name = nickname.trim().ifEmpty { suggestedName(endpoint.host) }
        T3Host.validateName(name)
        require(hosts.none { it.endpoint == endpoint }) { "That host is already connected." }
        require(hosts.none { it.name.equals(name, ignoreCase = true) }) { "Choose a different host name." }
        return name to endpoint
    }

    /**
     * Resolves a new T3 host using an optional server-advertised label without ever letting
     * an invalid, overlong, or duplicate advertised label block an otherwise valid pairing.
     */
    internal fun pairingTargetWithSuggestedLabel(suggestedLabel: String?, url: String): Pair<String, HttpUrl> {
        val endpoint = T3Host.parseEndpoint(url)
        val candidate = suggestedLabel?.trim()?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
            ?.take(MAX_NAME_LENGTH)
        val name = if (candidate != null) uniqueName(candidate) else suggestedName(endpoint.host)
        T3Host.validateName(name)
        require(hosts.none { it.endpoint == endpoint }) { "That host is already connected." }
        return name to endpoint
    }

    private fun suggestedName(host: String): String {
        val normalized = host.lowercase()
        val base = when {
            normalized.endsWith(".t3coderelay.com") || normalized == "t3coderelay.com" -> "T3 Code"
            ':' in host || host.all { it.isDigit() || it == '.' } -> host
            else -> host.split('.').firstOrNull { it.isNotBlank() && it !in setOf("www", "mcp", "t3", "connect") }
                ?: "T3 Code"
        }
        return uniqueName(base)
    }

    private fun uniqueName(base: String): String {
        var candidate = base.take(MAX_NAME_LENGTH)
        var number = 2
        while (hosts.any { it.name.equals(candidate, ignoreCase = true) }) {
            val suffix = " ${number++}"
            candidate = base.take(MAX_NAME_LENGTH - suffix.length) + suffix
        }
        return candidate
    }

    internal fun encode(): JSONObject = JSONObject()
        .put("geminiKey", geminiKey)
        .put("model", model)
        .put("endpoint", endpoint)
        .put("customKey", customKey)
        .put("voiceBackend", voiceBackend.name)
        .put("googleOAuth", googleOAuth?.encode())
        .put("googleClientId", googleClientId)
        .put("googleClientSecret", googleClientSecret)
        .put("googleProjectId", googleProjectId)
        .put("openAiKey", openAiKey)
        .put("openAiModel", openAiModel)
        .put("openAiVoice", openAiVoice)
        .put("openAiSpeed", openAiSpeed.toDouble())
        .put("xAiKey", xAiKey)
        .put("xAiModel", xAiModel)
        .put("xAiVoice", xAiVoice)
        .put("geminiVoice", geminiVoice)
        .put("geminiLanguageCode", geminiLanguageCode)
        .put("geminiAffectiveDialog", geminiAffectiveDialog)
        .put("voiceGender", voiceGender.name)
        .put("onboardingDone", onboardingDone)
        .put("themeMode", themeMode.name)
        .put("saveHistory", saveHistory)
        .put("historyRetentionDays", historyRetentionDays ?: JSONObject.NULL)
        .put("screenBlockedPackages", JSONArray(screenBlockedPackages.sorted()))
        .put("screenAllowedPackages", JSONArray(screenAllowedPackages.sorted()))
        .put("hosts", JSONArray().apply {
            for (host in hosts) put(JSONObject().put("name", host.name)
                .put("url", host.endpoint.toString()).put("token", host.token))
        })

    companion object {
        private fun OAuthTokens.encode(): JSONObject = JSONObject()
            .put("accessToken", accessToken)
            .put("refreshToken", refreshToken)
            .put("expiresAtMs", expiresAtMs)
            .put("accountLabel", accountLabel)

        private fun decodeTokens(obj: JSONObject?): OAuthTokens? {
            if (obj == null) return null
            val access = obj.optString("accessToken")
            val refresh = obj.optString("refreshToken")
            if (access.isBlank() && refresh.isBlank()) return null
            return OAuthTokens(
                accessToken = access,
                refreshToken = refresh,
                expiresAtMs = obj.optLong("expiresAtMs", 0L),
                accountLabel = obj.optString("accountLabel"),
            )
        }

        // The first APK had voice keys plus local workspace and agent properties.
        // Keep just its voice configuration. Never reuse an agent key as a T3 credential.
        internal fun decode(json: JSONObject): Settings {
            val list = json.optJSONArray("hosts") ?: JSONArray()
            val geminiKey = json.optString("geminiKey")
            val endpoint = json.optString("endpoint")
            val backend = runCatching { VoiceBackend.valueOf(json.optString("voiceBackend")) }
                .getOrElse { if (endpoint.isNotBlank()) VoiceBackend.CUSTOM else VoiceBackend.GEMINI }
            val googleOAuth = decodeTokens(json.optJSONObject("googleOAuth"))
            val openAiKey = json.optString("openAiKey")
            val xAiKey = json.optString("xAiKey")
            val xAiModel = json.optString("xAiModel").trim().ifBlank { OpenAiRealtime.DEFAULT_XAI_MODEL }
            val rawOpenAiModel = json.optString("openAiModel").trim()
            val openAiModel = when {
                rawOpenAiModel.isBlank() -> OpenAiRealtime.DEFAULT_MODEL
                rawOpenAiModel.contains("preview", ignoreCase = true) -> OpenAiRealtime.DEFAULT_MODEL
                else -> rawOpenAiModel
            }
            val alreadyConfigured = geminiKey.isNotBlank() || googleOAuth != null ||
                openAiKey.isNotBlank() || xAiKey.isNotBlank() || endpoint.isNotBlank()
            val rawHosts = List(list.length()) { index ->
                val host = list.getJSONObject(index)
                val rawName = host.getString("name")
                val cleanedName = if (rawName.equals("T3 Computer", ignoreCase = true)) {
                    "T3 Code"
                } else if (rawName.startsWith("T3 Computer ", ignoreCase = true)) {
                    "T3 Code " + rawName.substring("T3 Computer ".length)
                } else {
                    rawName
                }
                T3Host(cleanedName, host.getString("url"), host.getString("token"))
            }
            val themeMode = runCatching { ThemeMode.valueOf(json.optString("themeMode")) }
                .getOrDefault(ThemeMode.SYSTEM)
            val saveHistory = json.optBoolean("saveHistory", true)
            val retentionDays = if (!json.has("historyRetentionDays")) {
                90
            } else if (json.isNull("historyRetentionDays")) {
                null
            } else {
                json.optInt("historyRetentionDays", 90).takeIf { it > 0 }
            }
            val screenBlockedPackages = decodePackageSet(json.optJSONArray("screenBlockedPackages"))
            val screenAllowedPackages = decodePackageSet(json.optJSONArray("screenAllowedPackages"))
                .filterNot { it in screenBlockedPackages || ScreenSafety.isAlwaysBlockedPackage(it) }
                .toSet()
            return Settings(
                geminiKey = geminiKey,
                model = json.optString("model").ifBlank { GeminiLive.DEFAULT_MODEL },
                endpoint = endpoint,
                customKey = json.optString("customKey"),
                hosts = rawHosts,
                voiceBackend = backend,
                googleOAuth = googleOAuth,
                googleClientId = json.optString("googleClientId"),
                googleClientSecret = json.optString("googleClientSecret"),
                googleProjectId = json.optString("googleProjectId"),
                openAiKey = openAiKey,
                openAiModel = openAiModel,
                openAiVoice = json.optString("openAiVoice").trim().ifBlank { OpenAiRealtime.DEFAULT_OPENAI_VOICE },
                openAiSpeed = json.optDouble("openAiSpeed", 1.0).toFloat()
                    .takeIf { it.isFinite() && it in 0.25f..1.5f } ?: 1.0f,
                xAiKey = xAiKey,
                xAiModel = xAiModel,
                xAiVoice = json.optString("xAiVoice").trim().ifBlank { OpenAiRealtime.DEFAULT_XAI_VOICE },
                geminiVoice = json.optString("geminiVoice").trim()
                    .takeIf { it.matches(Regex("^[A-Za-z]+$")) }.orEmpty(),
                geminiLanguageCode = json.optString("geminiLanguageCode").trim(),
                geminiAffectiveDialog = json.optBoolean("geminiAffectiveDialog", false),
                voiceGender = runCatching { VoiceGender.valueOf(json.optString("voiceGender")) }
                    .getOrDefault(VoiceGender.ALL),
                onboardingDone = json.optBoolean("onboardingDone", alreadyConfigured),
                themeMode = themeMode,
                saveHistory = saveHistory,
                historyRetentionDays = retentionDays,
                screenBlockedPackages = screenBlockedPackages,
                screenAllowedPackages = screenAllowedPackages,
            )
        }

        private fun decodePackageSet(array: JSONArray?): Set<String> {
            if (array == null) return emptySet()
            val out = LinkedHashSet<String>()
            for (i in 0 until array.length()) {
                val normalized = ScreenSafety.normalizePackageName(array.optString(i))
                if (normalized.isNotEmpty() && !ScreenSafety.isAlwaysBlockedPackage(normalized)) {
                    out.add(normalized)
                }
            }
            return out
        }
    }
}

/** A paired credential and its one immutable HTTPS destination. */
data class T3Host(val name: String, val url: String, val token: String) {
    val endpoint = parseEndpoint(url)
    init {
        validateName(name)
        require(token.isNotBlank() && token.all { it.code in 33..126 }) { "Invalid T3 session." }
    }

    override fun toString() = "T3Host(redacted)"

    companion object {
        fun validateName(name: String) {
            require(name.isNotBlank() && name.length <= MAX_NAME_LENGTH && name.none { it.isISOControl() }) {
                "Enter a name up to 80 characters."
            }
        }

        fun parseEndpoint(url: String): HttpUrl {
            val parsed = url.trim().toHttpUrlOrNull()
            require(parsed != null && parsed.isHttps && parsed.username.isEmpty() && parsed.password.isEmpty() &&
                parsed.query == null && parsed.fragment == null && parsed.encodedPath in setOf("/", "/mcp", "/mcp/")) {
                "Use the HTTPS MCP URL from T3 Code → Sharing & access."
            }
            return parsed.newBuilder().encodedPath("/mcp").build()
        }
    }
}

// One encrypted record. Keys and T3 sessions never enter Android saved state.
class SettingsStore(context: Context) {
    private val preferences = context.getSharedPreferences("assistant", Context.MODE_PRIVATE)
    private fun key(): SecretKey = synchronized(SettingsStore::class.java) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey("assistant", null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("assistant", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    fun save(settings: Settings) = synchronized(SettingsStore::class.java) {
        saveLocked(settings)
    }

    fun read(): Settings = synchronized(SettingsStore::class.java) {
        readLocked()
    }

    /** Atomically reads the latest persisted settings, transforms them, and persists if changed. */
    fun update(transform: (Settings) -> Settings): Settings = synchronized(SettingsStore::class.java) {
        val latest = readLocked()
        val next = transform(latest)
        if (next != latest) saveLocked(next)
        next
    }

    private fun saveLocked(settings: Settings) {
        settings.validate()
        val json = settings.encode()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == 12)
        val record = cipher.iv + cipher.doFinal(json.toString().toByteArray())
        check(preferences.edit().putString("record", java.util.Base64.getEncoder().encodeToString(record)).commit()) {
            "Could not save settings."
        }
        AssistantAccessibilityService.updateAppPolicy(settings.screenAppPolicy())
    }

    private fun readLocked(): Settings {
        val record = preferences.getString("record", null) ?: return Settings().also {
            AssistantAccessibilityService.updateAppPolicy(it.screenAppPolicy())
        }
        val bytes = java.util.Base64.getDecoder().decode(record)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        val json = JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
        return Settings.decode(json).also {
            AssistantAccessibilityService.updateAppPolicy(it.screenAppPolicy())
        }
    }
}
