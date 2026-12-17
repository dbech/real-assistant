# Security Policy

## Reporting a Vulnerability

If you discover a security vulnerability in Real Assistant, please report it privately rather than opening a public GitHub issue:

- **Preferred:** Open a private security advisory at <https://github.com/dbech/real-assistant/security/advisories/new>
- **Email:** <real-assistant-security@funnyhat.club>

Please include:
- A clear description of the issue and affected component
- Steps to reproduce or proof-of-concept details
- Android version, device/ROM (e.g. Pixel / GrapheneOS), and app version

We aim to acknowledge reports within 72 hours and coordinate a fix before public disclosure.

## Supported Versions

Security fixes are provided for the latest released version on `main`.

## Security Model & Boundaries

Real Assistant is designed as a **bring-your-own-credentials, outbound-only** Android client:

- **Local credential & transcript protection:** API keys, OAuth tokens, paired T3 Code credentials, and optional conversation transcripts (never raw audio) are encrypted at rest using Android Keystore (`AES/GCM/NoPadding`) with `android:allowBackup="false"` and `android:usesCleartextTraffic="false"`.
- **Cloud voice provider trust boundary:** Real Assistant streams microphone audio, requested on-screen accessibility node summaries, and tool outputs directly to whichever third-party voice provider you configure (Google Gemini Live, OpenAI Realtime, xAI Grok Voice, or your custom `wss://` endpoint). No developer-operated relay server sits in between.
- **Screen Control safeguards:**
  - Disabled by default; requires explicit user activation of Android Accessibility.
  - Fails closed when the phone is locked, when a system dialog/shade/lockscreen is focused, or inside blocked packages.
  - Core OS security boundaries (`com.android.settings`, package installers, permission/credential controllers, system UI) are **always blocked** and cannot be allowlisted. Real Assistant itself (`club.funnyhat.realassistant`) is always blocked from screen reads and node actions (`device_screen_read` / `device_screen_act`), while standard system navigation global actions (`Back`, `Home`, etc.) remain available when Real Assistant is in the foreground.
  - Known password managers, authenticators, wallets, and banking apps are blocked by default, and users can block additional apps (or explicitly allow non-system apps) in Settings.
  - Password fields and Android `isAccessibilityDataSensitive` nodes (Android 14+) are skipped during reads and rejected during actions.
  - Sensitive or unlabeled clicks require explicit in-app user approval bound to the exact snapshot, node ID, window, and control label; coordinate-based blind taps are disallowed.
- **Prompt-injection boundary:** Screen snapshots and remote tool outputs are tagged as untrusted content, and destructive/sensitive screen taps require explicit user confirmation. However, large language models remain susceptible to indirect prompt injection from text displayed in untrusted apps, web pages, messages, or remote coding threads. Do not enable Screen Control on apps containing sensitive data you do not want exposed to your voice provider, and review all approvals carefully.
- **T3 Code remote boundary:** Permissions are enforced server-side by the T3 Code session tier granted during OAuth approval or pairing code exchange. Browser sign-in binds an ephemeral `127.0.0.1` loopback listener only for the duration of the OAuth handshake.
