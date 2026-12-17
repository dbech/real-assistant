# Real Assistant

An open-source Android 13+ (API 33+) digital assistant for real-time voice conversations,
with optional control of existing T3 Code hosts and on-device Android apps. Hold Power on
an unlocked phone or tap **Talk now**. Voice starts independently of T3. The phone opens
outbound connections only. Projects, coding agents, code execution, approvals and thread
history stay on their hosts.

## Set up voice

1. Open Real Assistant and walk through the 3-step setup (or open **Settings**):
   - **Gemini Live** — enter a Gemini API key from [Google AI Studio](https://aistudio.google.com/apikey)
     (personal builds configured with a Google OAuth Desktop client ID in `local.properties`
     also support auto-refreshed `Authorization: Bearer` sign-in). Available live models are
     discovered automatically via `/v1beta/models` (`bidiGenerateContent`), and core prebuilt
     voices via `/v1beta/voices` with gender filtering and one-shot voice preview.
   - **OpenAI Realtime** — enter an OpenAI API key (`platform.openai.com`). Available
     GA realtime models (`gpt-realtime`, `gpt-realtime-mini`) are discovered
     automatically via `/v1/models`, with selectable voice and speech speed.
   - **xAI Grok Voice** — enter an xAI API key (`console.x.ai`) for `wss://api.x.ai/v1/realtime`
     with selectable Grok voices (`eve`, `ara`, `rex`, `sal`, `leo`).
   - **Custom** — connect to any Gemini Live compatible `wss://` endpoint with an
     optional key and model ID.
2. **Optional Google OAuth (personal builds only):** Public / F-Droid builds use Gemini
   API keys directly and do not ship a shared Google OAuth client ID (Google enforces a
   100-user cap, annual CASA audits for `cloud-platform`, and project-level billing on
   shared clients). For personal builds, configure `GOOGLE_OAUTH_CLIENT_ID`,
   `GOOGLE_OAUTH_CLIENT_SECRET` (optional), and `GOOGLE_OAUTH_PROJECT_ID` (optional) at
   build time via `local.properties` or environment variables. `local.properties` and
   built `*.apk` files are gitignored—never commit or distribute APKs built with personal
   OAuth credentials.
3. Grant microphone access and select **Default assistant**, then tap **Talk now** (or
   long-press Power). Wait for **Listening**; interrupt a reply anytime by speaking.
4. Active conversations run inside a foreground microphone service so you can switch
   apps or browse History/Settings mid-call. Tap **Mute** (in-app or in the ongoing
   notification) to stop hardware microphone capture immediately, or tap **End** to end
   the session and release both microphone and speaker. Any work already submitted to
   T3 continues on its host.

Gemini Live uses mono signed PCM16LE at 16 kHz in / 24 kHz out; OpenAI Realtime and
xAI Grok Voice use 24 kHz in / 24 kHz out. Hardware echo cancellation
(`USAGE_VOICE_COMMUNICATION` / `MODE_IN_COMMUNICATION`) is used during live calls.
Additional protocols implement [VoiceProvider](app/src/main/java/dev/realassistant/voice/VoiceSession.kt)
and are wired in [LiveSessionManager](app/src/main/java/dev/realassistant/ui/LiveSessionManager.kt).

## On-device Android control & history

- **Screen control (optional):** enable **Real Assistant Screen Control** in Android
  Accessibility settings to let the assistant list/launch apps, set timers/alarms,
  start navigation, and read or interact with visible controls on screen.
  - **F-Droid / sideloaded installs:** if Android greys out the Accessibility toggle,
    open **App info → ⋮ → Allow restricted settings** first, then return to Accessibility
    settings.
  - **Fail-closed protections & per-user app rules:** screen reads and actions fail closed
    while the phone is locked, when a system dialog/shade is focused, or inside blocked
    packages. Core OS security apps (Settings, package installers, permission/credential
    managers, SystemUI) and Real Assistant itself are **always blocked**. Known password
    managers, wallets, and banking apps are blocked by default, and you can block extra
    apps or explicitly allow non-system apps under **Settings → Android control → App access rules**.
    Sensitive or unlabeled taps require explicit in-app **Allow** confirmation bound to
    the target control's label.
- **Conversation history:** when enabled in **Settings**, encrypted transcripts and
  tool-call records (never audio) are stored locally using Android Keystore, with
  searchable replay and configurable retention (up to 200 recent conversations).

## Connect T3 Code

Skip this section for voice alone. Pair only hosts whose owners have authorized
the connection. You need a running T3 instance reachable over HTTPS.

1. On the host, open T3 Code **Settings → Sharing & access** and copy the MCP URL
   for an existing T3 Connect tunnel.
2. On the phone, choose **Add connection**. Paste the HTTPS MCP URL and tap
   **Sign in with T3** to open T3's approval screen in your browser and pick the
   permission tier natively (for example, **Full access** to message full-access
   threads). Real Assistant reads the environment's real name from
   `/.well-known/t3/environment` automatically (and lets you rename it anytime). You can
   also tap **Use a pairing code** to pair with a plain code (supervised) or prefixed
   approval code (`READ-`, `SUPERVISED-`, `EDITS-`, `AUTO-`, `FULL-`).
3. Try “List the projects on Desktop,” then “Start a thread in Example on Desktop
   and explain what the tests cover.” Follow up with “What did that thread find?”
4. Use **Reconnect** to refresh authorization in place, or **Remove** to forget a host
   and request revocation. If the host is offline, revoke the session under
   **Sharing & access** on the computer.

Real Assistant uses [T3's external client interface](https://github.com/pingdotgg/t3code/blob/main/docs/user/outside-agents.md)
over HTTPS with OAuth 2.0 and PKCE. Browser sign-in opens a temporary loopback-only
listener (`127.0.0.1`) during approval and closes it immediately afterward. Pairing
codes exchange the authorization code in memory with no listener. The app does not
enumerate account environments.

### Access boundaries

- Real Assistant passes T3 Code's MCP tools through 1-to-1 (`t3_environment_links`,
  `t3_environment_read`, `t3_project_*`, `t3_thread_*`, `orchestrator_capabilities`).
  Voice sessions never contact T3 on startup; each paired host's live `tools/list`
  catalogue is fetched lazily on first tool use and cached locally per host.
- When `t3_thread_list` or `t3_thread_search` is called without `environmentId`,
  `projectId`, or `cursor`, [RemoteThreads](app/src/main/java/dev/realassistant/mcp/RemoteThreads.kt)
  fans out in parallel across all paired hosts and their reachable linked environments,
  preferring direct paired routes over linked routes, and enriches `t3_thread_search`
  matches with live thread status.
- Access permissions are enforced server-side by the T3 Code session tier granted during
  OAuth approval or pairing code exchange. Phone-side machine pinning has been removed;
  upgrading an older installation retains existing paired credentials under T3 Code's
  server-side permissions and linked environment routing.
- Android Keystore protects stored voice keys, OAuth tokens, and paired T3 credentials.
  Review coding approvals on the host.
- Updating `club.funnyhat.realassistant` (signed with the same key) preserves encrypted
  settings. Clearing app data or uninstalling erases pairings—revoke the old host session
  separately in T3 Code. *(Note: moving from pre-release `dev.realassistant` debug builds
  to `club.funnyhat.realassistant` installs as a separate app on Android and requires
  one-time re-setup of voice credentials, T3 pairings, and Screen Control.)*

## Threat model & prompt-injection disclosure

Real Assistant has no developer-operated backend—your phone connects directly to the cloud
voice provider and any T3 Code hosts you configure. Understand these trust boundaries before
enabling Screen Control or T3 Code:

- **What your cloud voice provider sees:** during an active session, your chosen voice
  provider (Google Gemini, OpenAI, xAI, or your custom `wss://` endpoint) receives your
  live speech audio, any screen-read UI node summaries returned by `device_screen_read`,
  and any tool outputs returned by your paired T3 Code hosts. Only configure a voice
  provider you trust with that data.
- **Indirect prompt injection:** text displayed inside third-party apps, web pages,
  notifications, messages, or remote coding threads is untrusted input. Although Real
  Assistant marks screen snapshots as `untrustedScreenContent`, blocks OS settings/self/sensitive
  packages, rate-limits screen actions, and requires explicit in-app confirmation for
  sensitive or unlabeled taps, a malicious page or message could still attempt to steer
  the voice model into calling allowed tools or reading visible screen text.
  - Block any messaging, email, or work apps you do not want readable under
    **Settings → Android control → App access rules**.
  - Never approve a Screen Control confirmation prompt unless it matches what you asked for.
  - Pair T3 Code hosts at the lowest permission tier you need.

For vulnerability reporting and deeper security details, see [SECURITY.md](SECURITY.md).

## GrapheneOS power button

The [GrapheneOS 17 QPR2 configuration](https://github.com/GrapheneOS/platform_frameworks_base/blob/17-qpr2/core/res/res/values/config.xml)
hides the assistant power shortcut in Settings. Its [power button handler](https://github.com/GrapheneOS/platform_frameworks_base/blob/17-qpr2/services/core/java/com/android/server/policy/PhoneWindowManager.java)
still reads the global long-press setting. These settings are device-wide. The app
does not grant itself permission to change them.

For an authorized test phone with Real Assistant already selected, first record
both existing values. The commands below move the power menu to **Power + Volume Up**
and assign **long-press Power** to the default assistant. Verify the power menu
before changing long-press. Test the gesture with the phone unlocked.

```powershell
adb -d shell settings get global key_chord_power_volume_up
adb -d shell settings get global power_button_long_press
adb -d shell settings put global key_chord_power_volume_up 2
adb -d shell settings put global power_button_long_press 5
```

To undo each change, use `settings put global` with the previous value. If the
previous value was `null`, use `adb -d shell settings delete global NAME` with
the corresponding setting name. OS revisions may change this behavior.

## Build and verify

Use Android SDK platform 36 and JDK 21 or 25. Set `ANDROID_HOME` and put
the SDK platform tools on PATH.

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest :app:lintDebug
adb -d install -r app/build/outputs/apk/debug/app-debug.apk
adb -d install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -d shell am instrument -w club.funnyhat.realassistant.test/androidx.test.runner.AndroidJUnitRunner
adb -d uninstall club.funnyhat.realassistant.test
```

The JVM tests use simulated T3 and voice endpoints and verify pairing, 1-to-1 tool
pass-through, multi-environment fan-out and status enrichment, audio interruption, and
session resumption. The Android tests check the installed package.

The optional live Gemini test requires `REAL_ASSISTANT_TEST_KEY_FILE` and
`REAL_ASSISTANT_TEST_PCM_FILE`. Use raw 16 kHz mono PCM16LE asking to list
T3 projects and run `:app:testDebugUnitTest --tests '*LiveAccountTest' --rerun`.
It sends the recording and a fictional project to Gemini and uses API quota.

## Releases & Distribution

Release signing, GitHub Releases, Obtainium, IzzyOnDroid, and F-Droid (`fdroiddata`)
instructions are documented in [RELEASING.md](RELEASING.md). Store listing metadata lives
under `fastlane/metadata/android/en-US/`.

## License

Copyright © 2026 Daniel Bech.

Real Assistant is free software licensed under the **GNU Affero General Public License
v3.0 or later (`AGPL-3.0-or-later`)** — see [LICENSE](LICENSE). Any modified version you
distribute—or offer to users interacting remotely over a network (AGPL §13)—must make its
corresponding source available under the same license.

**Commercial dual-licensing:** If you want to distribute or integrate Real Assistant under
proprietary or non-AGPL commercial terms, contact <real-assistant@funnyhat.club> for a commercial license.
See [CONTRIBUTING.md](CONTRIBUTING.md) for contributor licensing terms and
[THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) for bundled font (`SIL OFL 1.1`) and
library attributions.
