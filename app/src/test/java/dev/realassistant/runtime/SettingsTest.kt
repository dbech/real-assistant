package dev.realassistant.runtime

import dev.realassistant.device.ScreenAppOverride
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class SettingsTest {
    @Test fun blankNicknamesUseTheEndpointAndAvoidExistingNames() {
        val settings = Settings(hosts = listOf(
            T3Host("Studio", "https://old.example", "token"),
            T3Host("STUDIO 2", "https://another.example", "token"),
        ))
        val url = "https://t3.mcp.studio.example/mcp/"
        val (name, endpoint) = settings.pairingTarget("  ", url)
        assertEquals("studio 3", name)
        assertEquals("https://t3.mcp.studio.example/mcp", endpoint.toString())
        assertEquals("Office", settings.pairingTarget(" Office ", url).first)
        assertEquals("192.168.1.1", settings.pairingTarget("", "https://192.168.1.1").first)
        assertEquals("T3 Code", settings.pairingTarget("", "https://mcp").first)
        assertEquals("T3 Code", settings.pairingTarget("", "https://prod-0000000000000000.t3coderelay.com/mcp").first)
        val withRelay = settings.copy(hosts = settings.hosts + T3Host("T3 Code", "https://prod-1.t3coderelay.com/mcp", "token"))
        assertEquals("T3 Code 2", withRelay.pairingTarget("", "https://prod-2.t3coderelay.com/mcp").first)
        assertThrows(IllegalArgumentException::class.java) { settings.pairingTarget("studio", url) }
        assertThrows(IllegalArgumentException::class.java) { settings.pairingTarget("", "https://old.example/mcp") }
    }

    @Test fun previousBuildKeepsVoiceKeysButDiscardsAgentConfiguration() {
        val old = Settings(geminiKey = "voice-key").encode()
            .put("workspace", "project").put("agentEnv", "secret").put("agentModel", "provider/model")
        old.remove("hosts")
        val migrated = Settings.decode(old)
        assertTrue(migrated.hosts.isEmpty())
        assertEquals("voice-key", migrated.geminiKey)
        assertFalse(migrated.encode().toString().contains("agent"))
    }

    @Test fun pairedComputersHaveSeparateCredentialsAndValidatedDestinations() {
        val host = T3Host("Work", "https://work.example.org/mcp", "private-token")
        val settings = Settings(geminiKey = "voice-key", hosts = listOf(host))
        settings.validate()
        assertEquals(settings, Settings.decode(settings.encode()))
        assertFalse(settings.toString().contains("voice-key"))
        assertFalse(host.toString().contains("private-token"))
        for (name in listOf("", "a\nb", "a".repeat(81))) {
            assertThrows(IllegalArgumentException::class.java) { T3Host.validateName(name) }
        }
        for (extra in listOf(host.copy(name = "home", url = "https://WORK.example.org/"),
            host.copy(name = "work", url = "https://home.example.org/mcp"))) {
            assertThrows(IllegalArgumentException::class.java) { settings.copy(hosts = listOf(host, extra)).validate() }
        }
        for (url in listOf("http://host/mcp", "https://user:pass@host", "https://host/mcp?q=1", "https://host/#a",
            "https://host/not-mcp")) {
            assertThrows(IllegalArgumentException::class.java) { T3Host.parseEndpoint(url) }
        }
    }

    @Test fun rejectInsecureOrCredentialBearingEndpoints() {
        for (url in listOf("ws://example.org", "wss://user@example.org", "wss://example.org/?key=x", "wss://example.org/#x")) {
            assertThrows(IllegalArgumentException::class.java) { Settings(endpoint = url).validate() }
        }
    }

    @Test fun oauthTokensRoundTripAreRedactedAndLegacySettingsSkipOnboarding() {
        val google = OAuthTokens("g-access", "g-refresh", 1_700_000_000_000L, "alice@example.com")
        val settings = Settings(
            voiceBackend = VoiceBackend.OPENAI,
            googleOAuth = google,
            googleClientId = "cid.apps.googleusercontent.com",
            googleClientSecret = "g-client-secret",
            googleProjectId = "my-project",
            openAiKey = "sk-test",
            openAiModel = "gpt-realtime-mini",
            onboardingDone = true,
        )
        val decoded = Settings.decode(settings.encode())
        assertEquals(settings, decoded)
        assertTrue(decoded.isVoiceReady())
        assertFalse(settings.toString().contains("g-access"))
        assertFalse(settings.toString().contains("g-refresh"))
        assertFalse(settings.toString().contains("g-client-secret"))
        assertFalse(settings.toString().contains("sk-test"))
        assertFalse(google.toString().contains("g-access"))

        val legacy = Settings(geminiKey = "legacy-key", onboardingDone = false).encode()
        legacy.remove("onboardingDone")
        legacy.remove("voiceBackend")
        val migrated = Settings.decode(legacy)
        assertEquals(VoiceBackend.GEMINI, migrated.voiceBackend)
        assertTrue(migrated.onboardingDone)
        assertTrue(migrated.isVoiceReady())

        // Retired OpenAI preview model IDs normalize to gpt-realtime on decode and fail validation directly.
        val previewJson = settings.encode().put("openAiModel", "gpt-4o-realtime-preview")
        assertEquals("gpt-realtime", Settings.decode(previewJson).openAiModel)
        assertThrows(IllegalArgumentException::class.java) {
            settings.copy(openAiModel = "gpt-4o-realtime-preview").validate()
        }
    }

    @Test fun advertisedEnvironmentLabelsNeverBlockValidPairing() {
        val existing = Settings(hosts = listOf(T3Host("Desktop", "https://one.example/mcp", "tok")))
        // Duplicate advertised label deduplicates cleanly instead of throwing.
        assertEquals(
            "Desktop 2",
            existing.pairingTargetWithSuggestedLabel("Desktop", "https://two.example/mcp").first,
        )
        // Control characters fall back to hostname instead of aborting.
        assertEquals(
            "two",
            existing.pairingTargetWithSuggestedLabel("bad\nlabel", "https://two.example/mcp").first,
        )
        // Overlong advertised label truncates to 80 characters cleanly.
        val longName = existing.pairingTargetWithSuggestedLabel("a".repeat(120), "https://two.example/mcp").first
        assertEquals(80, longName.length)

        // Legacy invented "T3 Computer" name migrates to "T3 Code" on unrestricted installs.
        val legacyHostJson = Settings(hosts = listOf(T3Host("T3 Computer", "https://prod-1.t3coderelay.com/mcp", "tok"))).encode()
        assertEquals("T3 Code", Settings.decode(legacyHostJson).hosts.single().name)
    }

    @Test fun voicePreferencesRoundTripAndValidateBounds() {
        val settings = Settings(
            geminiKey = "k",
            geminiVoice = "Aoede",
            geminiLanguageCode = "en-AU",
            geminiAffectiveDialog = true,
            voiceGender = VoiceGender.MALE,
            openAiVoice = "cedar",
            openAiSpeed = 1.25f,
            xAiVoice = "Ara",
        )
        settings.validate()
        val decoded = Settings.decode(settings.encode())
        assertEquals(settings, decoded)

        assertThrows(IllegalArgumentException::class.java) {
            settings.copy(openAiSpeed = 2.0f).validate()
        }
        val outOfRange = settings.encode().put("openAiSpeed", 9.9)
        assertEquals(1.0f, Settings.decode(outOfRange).openAiSpeed, 0.001f)

        val chaffVoice = settings.encode().put("geminiVoice", "Authoritative Advisor 2")
        assertEquals("", Settings.decode(chaffVoice).geminiVoice)
    }

    @Test fun screenAppOverridesRoundTripNormalizeAndRespectAlwaysBlocked() {
        val updated = Settings()
            .withScreenAppOverride(" Com.Spotify.Music ", ScreenAppOverride.BLOCK)
            .withScreenAppOverride("com.example.wallet", ScreenAppOverride.ALLOW)
            .withScreenAppOverride("club.funnyhat.realassistant", ScreenAppOverride.ALLOW)
            .withScreenAppOverride("com.android.settings", ScreenAppOverride.ALLOW)
        assertEquals(setOf("com.spotify.music"), updated.screenBlockedPackages)
        assertEquals(setOf("com.example.wallet"), updated.screenAllowedPackages)

        val decoded = Settings.decode(updated.encode())
        assertEquals(updated.screenBlockedPackages, decoded.screenBlockedPackages)
        assertEquals(updated.screenAllowedPackages, decoded.screenAllowedPackages)

        // Switching an override keeps blocked and allowed mutually exclusive
        val flipped = updated.withScreenAppOverride("com.spotify.music", ScreenAppOverride.ALLOW)
        assertTrue(flipped.screenBlockedPackages.isEmpty())
        assertEquals(setOf("com.example.wallet", "com.spotify.music"), flipped.screenAllowedPackages)
        val reset = flipped.withScreenAppOverride("com.spotify.music", ScreenAppOverride.DEFAULT)
        assertEquals(setOf("com.example.wallet"), reset.screenAllowedPackages)

        // Corrupted JSON putting a package in both sets keeps blocked and drops always-blocked entries
        val conflicting = updated.encode()
            .put("screenBlockedPackages", JSONArray(listOf("com.example.app", "com.android.settings")))
            .put("screenAllowedPackages", JSONArray(listOf("com.example.app", "club.funnyhat.realassistant", "com.ok.app")))
        val sanitized = Settings.decode(conflicting)
        assertEquals(setOf("com.example.app"), sanitized.screenBlockedPackages)
        assertEquals(setOf("com.ok.app"), sanitized.screenAllowedPackages)
    }

    @Test fun googleOAuthClientChangeDetectsCredentialEditsButAllowsProjectIdUpdates() {
        val base = Settings(
            googleClientId = "cid-1.apps.googleusercontent.com",
            googleClientSecret = "sec-1",
            googleProjectId = "proj-1",
        )
        assertTrue(base.hasSameGoogleOAuthClientAs(base.copy(googleProjectId = "proj-2")))
        assertTrue(base.hasSameGoogleOAuthClientAs(base.copy(googleClientId = " cid-1.apps.googleusercontent.com ")))
        assertFalse(base.hasSameGoogleOAuthClientAs(base.copy(googleClientId = "cid-2.apps.googleusercontent.com")))
        assertFalse(base.hasSameGoogleOAuthClientAs(base.copy(googleClientSecret = "sec-2")))
    }
}
