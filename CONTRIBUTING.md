# Contributing to Real Assistant

Thanks for your interest in contributing to Real Assistant!

## License & Dual-Licensing Notice

Real Assistant is licensed under the **GNU Affero General Public License v3.0 or later (`AGPL-3.0-or-later`)** — see [LICENSE](LICENSE).

To allow the copyright holder (Daniel Bech) to continue offering commercial dual-licenses alongside the AGPLv3 open-source release:

> Contributions accepted into this upstream repository require the following grant: by submitting a pull request, patch, or other contribution, you agree that your contribution may be licensed under both the **GNU AGPLv3 (or later)** and any alternative commercial or proprietary license offered by the copyright holder, and that you have the legal authority to grant these rights.

If you cannot grant commercial dual-licensing rights and wish to contribute under `AGPL-3.0-or-later` only, please open an issue to discuss before submitting a pull request (strictly AGPL-only patches cannot be merged into the dual-licensed upstream tree).

## Development Setup

1. Install **JDK 21 or 25** and **Android SDK platform 36**.
2. Keep personal OAuth credentials and signing keystores in `local.properties` or environment variables (never commit them).
3. Run the verification suite before opening a PR:
   ```bash
   ./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
   ```
