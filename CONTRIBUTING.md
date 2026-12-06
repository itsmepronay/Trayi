# Contributing to Trayi

Thank you for your interest in contributing to **Trayi**, a privacy-first, BYOK (Bring Your Own Key) multi-provider AI chat client for Android.

By participating in this repository, you agree to abide by the [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md), and any contribution you intentionally submit for inclusion in Trayi will be licensed under the [`Apache License 2.0`](LICENSE) unless explicitly stated otherwise.

---

## 1. Development Environment & Build Prerequisites

- **Android Studio:** Meerkat / Narwhal / Panda or newer with Android Gradle Plugin **9.x** (`agp = "9.5.3"`, `kotlin = "2.4.21"`).
- **JDK Toolchain:** **JDK 25** (configured via [`gradle/gradle-daemon-jvm.properties`](gradle/gradle-daemon-jvm.properties) with `toolchainVersion=25`; bytecode targets Java 11).
- **Android SDK:** `compileSdk = 36` (minor API `1`), `targetSdk = 36`, `minSdk = 24`.
- **Gradle Wrapper Note:** The repository commits the POSIX wrapper script [`gradlew`](gradlew). `gradlew.bat` is **not** currently committed in the repository root.
  - On **Linux / macOS / WSL / Git Bash** (and CI): run `./gradlew ...` from the repository root.
  - On **Windows without Git Bash/WSL**: open the project in Android Studio to sync/run Gradle tasks, or run Gradle via Android Studio's Gradle tool window.

---

## 2. Local Verification Commands

Run these checks locally before opening a pull request:

```bash
# 1. Run all JVM unit, MockWebServer HTTP, Room migration, and Robolectric Compose UI tests
./gradlew :app:testDebugUnitTest

# 2. Run Android Lint static analysis
./gradlew :app:lintDebug

# 3. Assemble the Debug APK
./gradlew :app:assembleDebug
```

> **Note on `:app:assembleRelease`:** Release builds currently require local signing environment variables (`KEYSTORE_PATH`, `STORE_PASSWORD`, `KEY_PASSWORD`) or a keystore configured outside Git. Never commit `.jks`, `.keystore`, `local.properties`, or `.env` files.

---

## 3. Coding, Architecture & Security Standards

### Secret & Credential Hygiene (Strict)
- **Never commit real API keys, tokens, keystores, `.env`, or `local.properties`.**
- Use clearly synthetic fake credentials in unit tests (e.g., `MockWebServer` fixtures in `app/src/test/`).
- **Never** log API keys, `Authorization` / `x-api-key` / `x-goog-api-key` headers, or raw prompt/attachment contents. Keep `0` `Log.*` / `println` calls in `app/src/main/`.
- Keep all credentials strictly inside `EncryptedCredentialVault` (`context.noBackupFilesDir`); never store keys or masked previews in Room SQLite, `SharedPreferences`, or `BuildConfig`.
- Validate every remote/local URL, redirect hop, and custom header through [`EndpointValidator`](app/src/main/java/com/onlinesimpletools/trayi/core/security/EndpointValidator.kt).

### Provider & Attachment Architecture
- Keep vendor HTTP/JSON logic inside `app/src/main/java/com/onlinesimpletools/trayi/ai/providers/...` behind `ChatProvider`, never in Compose UI or ViewModel.
- Preserve existing non-destructive cancellation (`Call.cancel()`, `CANCELLED` vs `FAILED`) and never auto-retry ambiguous/potentially billable failures.
- Enforce `AttachmentLimits`, magic-byte/executable validation, `SafeZipReader`, and `SafeXmlParser` guards when touching attachments.

### Room Database & Migrations
- `TrayiDatabase` enforces `exportSchema = true` and forbids `fallbackToDestructiveMigration()`.
- Any schema change must increment `SCHEMA_VERSION`, export the updated schema JSON to `app/schemas/`, add an explicit `Migration(old, new)` in `TrayiDatabaseMigrations`, and add non-destructive upgrade assertions to [`TrayiDatabaseMigrationTest.kt`](app/src/test/java/com/onlinesimpletools/TrayiDatabaseMigrationTest.kt).

### Developer Mode Policy
- Register new experimental or development-only capabilities in [`FeaturePolicy.kt`](app/src/main/java/com/onlinesimpletools/trayi/core/features/FeaturePolicy.kt) and enforce `DeveloperFeaturePolicy` in **both** Compose UI and ViewModel/registry execution paths.
- Keep `Developer Mode` defaulting to `false` (OFF) on fresh installs, and verify both OFF and ON states in tests.

### Documentation Sync
- Update relevant documentation (`README.md`, `docs/*`, `DEVELOPMENT_GUIDE.md`, `TESTING_CHECKLIST.md`, `CHANGELOG.md`) in the same PR when changing user-facing behavior, provider capabilities, security boundaries, or database schemas.
- Be honest about verification status: clearly distinguish automated `MockWebServer`/Robolectric tests from live-API physical-device QA.

---

## 4. Pull Request Process

1. Fork the repository and create a focused branch from `main`.
2. Make minimal, well-scoped changes with matching unit/integration/UI regression tests.
3. Verify `./gradlew :app:testDebugUnitTest`, `./gradlew :app:lintDebug`, and `./gradlew :app:assembleDebug` pass without new warnings or regressions.
4. Confirm `git diff` contains zero secrets, keystores, build artifacts, or developer-specific machine paths.
5. Complete the checklist in [`.github/PULL_REQUEST_TEMPLATE.md`](.github/PULL_REQUEST_TEMPLATE.md).
