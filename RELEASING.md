# Releasing & Distributing Real Assistant

This guide covers building signed release APKs and distributing Real Assistant (`club.funnyhat.realassistant`) via **GitHub Releases**, **Obtainium**, **IzzyOnDroid**, and **official F-Droid**.

## 1. Release Keystore Setup (One-Time)

Generate a dedicated release signing keystore and store it securely outside the repository (password manager / encrypted backup). **Never commit `*.jks` or `*.keystore` files.**

```bash
keytool -genkeypair -v \
  -keystore real-assistant-release.jks \
  -alias real-assistant \
  -keyalg RSA -keysize 4096 -validity 10000
```

Provide signing credentials via environment variables (recommended for CI) or `local.properties` (gitignored):

```properties
RELEASE_STORE_FILE=C\:/path/to/real-assistant-release.jks
RELEASE_STORE_PASSWORD=...
RELEASE_KEY_ALIAS=real-assistant
RELEASE_KEY_PASSWORD=...
```

> **Important for public releases:** Do **not** set `GOOGLE_OAUTH_CLIENT_ID` or `GOOGLE_OAUTH_CLIENT_SECRET` when building public release APKs. Public builds use Gemini API keys directly (with a one-tap link to Google AI Studio).

## 2. Building Release APKs

### Signed Release APK (GitHub Releases / Obtainium / IzzyOnDroid)
1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Add release notes in `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`.
3. Tag the release commit and build from a **clean clone of that exact tag** (not a dirty working tree or git worktree) so reproducible builds match F-Droid cleanly:
   ```bash
   ./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease
   ```
4. The signed APK is written to `app/build/outputs/apk/release/app-release.apk` (with the app's `LICENSE`, `THIRD_PARTY_LICENSES.md`, and bundled fonts' `OFL-1.1` texts packaged under `assets/licenses/`).
5. Copy/rename it to the release filename first, then generate its SHA-256 checksum beside it so `sha256sum -c` verifies cleanly:
   ```bash
   cp app/build/outputs/apk/release/app-release.apk real-assistant-v0.2.0.apk
   sha256sum real-assistant-v0.2.0.apk > real-assistant-v0.2.0.apk.sha256
   ```

### Unsigned Release APK (F-Droid Buildserver)
When `RELEASE_STORE_*` variables are unset, `:app:assembleRelease` produces `app/build/outputs/apk/release/app-release-unsigned.apk` with `dependenciesInfo` disabled (`includeInApk = false`, `includeInBundle = false`) and `vcsInfo.include = false`, matching F-Droid's requirements.

## 3. GitHub Releases & Obtainium

1. Tag the release commit matching `versionName`, e.g. `v0.2.0`:
   ```bash
   git tag -a v0.2.0 -m "Release v0.2.0"
   git push origin v0.2.0
   ```
2. Create a GitHub Release on `dbech/real-assistant` for that tag, link the matching tagged source (`https://github.com/dbech/real-assistant/releases/tag/v0.2.0`) in the release notes (GitHub also attaches the tagged source archive automatically for AGPL §6 compliance), and upload:
   - `real-assistant-v0.2.0.apk`
   - `real-assistant-v0.2.0.apk.sha256`
3. **Obtainium users** can install and auto-update directly by adding:
   - App source URL: `https://github.com/dbech/real-assistant`

## 4. IzzyOnDroid

IzzyOnDroid tracks signed APKs directly from GitHub Releases and reads Fastlane metadata from `fastlane/metadata/android/en-US/`.

Before requesting inclusion in [IzzyOnDroid](https://apt.izzysoft.de/fdroid/):
- Ensure a tagged GitHub Release exists with a signed APK built without `dependenciesInfo` or proprietary blobs.
- Phone screenshots (`fastlane/metadata/android/en-US/images/phoneScreenshots/`), foldable/7-inch screenshots (`fastlane/metadata/android/en-US/images/sevenInchScreenshots/`), and the 512×512 icon (`fastlane/metadata/android/en-US/images/icon.png`) are committed and ready.
- Keep `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` updated for each release.

## 5. Official F-Droid (`fdroiddata`)

Official F-Droid builds APKs from source on its own buildserver using an `fdroiddata` recipe. Below is a starting metadata template (`metadata/club.funnyhat.realassistant.yml`):

```yaml
Categories:
  - System
  - Connectivity
License: AGPL-3.0-or-later
AntiFeatures:
  NonFreeNet:
    en-US: Connects to hosted third-party voice AI providers (Google Gemini Live, OpenAI Realtime, xAI Grok Voice) unless configured with a self-hosted custom wss:// endpoint, and links to Google AI Studio for Gemini API keys.
AuthorName: Daniel Bech
WebSite: https://real-assistant.funnyhat.club
SourceCode: https://github.com/dbech/real-assistant
IssueTracker: https://github.com/dbech/real-assistant/issues
Changelog: https://github.com/dbech/real-assistant/releases

AutoName: Real Assistant

RepoType: git
Repo: https://github.com/dbech/real-assistant.git

Builds:
  - versionName: 0.2.0
    versionCode: 2
    commit: v0.2.0
    subdir: app
    gradle:
      - yes

AutoUpdateMode: Version
UpdateCheckMode: Tags
CurrentVersion: 0.2.0
CurrentVersionCode: 2
```

> **Note on Reproducible Builds:** If you want F-Droid to distribute your exact GitHub Release signature (allowing seamless upgrades between GitHub/Obtainium/IzzyOnDroid and F-Droid), add both `AllowedAPKSigningKeys: <sha256-of-your-signing-cert>` and `Binaries: https://github.com/dbech/real-assistant/releases/download/v%v/real-assistant-v%v.apk` to the recipe, build the release APK from a clean clone of the tagged commit, and verify reproducibility with `fdroid build -v -l club.funnyhat.realassistant` before opening the merge request in `fdroiddata`.
