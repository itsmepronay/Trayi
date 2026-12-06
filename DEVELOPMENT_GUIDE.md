# Trayi Development Guide

This guide covers building, testing, and extending **Trayi** (`com.onlinesimpletools.trayi`) in Android Studio and via Gradle CLI. For deep-dive manual provider testing steps, see also [`docs/DEVELOPMENT_GUIDE.md`](docs/DEVELOPMENT_GUIDE.md) and [`docs/PROVIDER_GUIDE.md`](docs/PROVIDER_GUIDE.md).

---

## 1. Environment & Project Setup

- **Android Studio:** Panda / Meerkat / Narwhal or newer with **AGP 9.x** support (`agp = "9.5.3"`, `kotlin = "2.4.21"`).
- **JDK:** **JDK 25** (configured in `gradle/gradle-daemon-jvm.properties`; project bytecode target is Java 11).
- **Android SDK:** `compileSdk = 36` (minor API 1), `targetSdk = 36`, `minSdk = 24`.
- **Gradle Sync:** Open `<repository-root>` (the root folder containing `settings.gradle.kts`) in Android Studio and allow Gradle sync to download dependencies.

### Standard CLI Commands
The repository currently commits the POSIX Gradle wrapper (`./gradlew`). Run `./gradlew` on Linux, macOS, WSL, or Git Bash, or run tasks from Android Studio on Windows (`gradlew.bat` is not committed):

```bash
# Run all unit, MockWebServer, Room migration, and Robolectric Compose UI tests
./gradlew :app:testDebugUnitTest

# Run a single test class
./gradlew :app:testDebugUnitTest --tests com.onlinesimpletools.TrayiDatabaseMigrationTest

# Assemble debug APK
./gradlew :app:assembleDebug

# Run Android Lint checks
./gradlew :app:lintDebug
```

---

## 2. Package & Module Overview

All production code lives in `:app` under `app/src/main/java/com/onlinesimpletools/`:
- `MainActivity.kt` — Edge-to-edge host activity.
- `trayi/app/` — `TrayiApp` (adaptive `NavigationBar` / `NavigationRail`), `TrayiViewModel`, `TrayiUiState`.
- `trayi/ai/contracts/` — `ChatProvider`, `ProviderType`, `ProviderProfile`, `ModelInfo`, `ChatMessage`, `ProviderError`.
- `trayi/ai/registry/` — `ProviderRegistry` (resolves adapters and enforces `DeveloperFeaturePolicy`).
- `trayi/ai/providers/` — `openai/`, `gemini/`, `anthropic/`, `openrouter/`, `ollama/`, `openai_compatible/`, `mock/`.
- `trayi/attachments/` — Zero-permission SAF staging, MIME/magic-byte validation, ZIP/XXE-hardened document extraction, PDF/media processing, capability routing.
- `trayi/core/features/` — `DeveloperModePreferences` and `DeveloperFeaturePolicy` (`DEVELOPMENT_ONLY`, `EXPERIMENTAL`, `GENERAL_AVAILABILITY`).
- `trayi/core/security/` — `VaultCipher`, `AndroidKeystoreAesGcmCipher`, `EncryptedCredentialVault`, `EndpointValidator`.
- `trayi/data/` — Room v2 `TrayiDatabase`, DAOs, entities, `MIGRATION_1_2`, `RoomTrayiRepository`.
- `trayi/features/` — Compose feature screens (`chat/`, `conversations/`, `providers/`, `settings/`).
- `ui/` — Theme (`Color.kt`, `Theme.kt`, `Type.kt`), bundled Material Symbols (`TrayiIcons.kt`), shared components (`TrayiComponents.kt`).

---

## 3. Developer Mode & Feature Rollout Rules

1. **Default OFF:** Fresh installs launch with Developer Mode **OFF** (`false`), hiding `Development Mock (Local)`, `/error ...` triggers, and diagnostic labels.
2. **Gate New Features:** Register new experimental/mock features in [`FeaturePolicy.kt`](app/src/main/java/com/onlinesimpletools/trayi/core/features/FeaturePolicy.kt) and enforce `DeveloperFeaturePolicy` in **both** Compose UI and ViewModel/registry execution paths.
3. **Safe OFF Transition:** Disabling Developer Mode must never delete conversations or API keys and must never silently switch to a paid/live provider.
4. **Tests Required:** Verify both Developer Mode OFF and ON states in Robolectric/unit tests (`DeveloperModeAndFeaturePolicyTest.kt`).

---

## 4. Database & Schema Rules

- `TrayiDatabase` uses `exportSchema = true` (`ksp` outputs JSON to `app/schemas/`).
- **Never** enable `fallbackToDestructiveMigration()`.
- Whenever modifying entities or `SCHEMA_VERSION`, write an explicit `Migration(old, new)` in `TrayiDatabaseMigrations`, export the new schema JSON, and add non-destructive upgrade assertions in [`TrayiDatabaseMigrationTest.kt`](app/src/test/java/com/onlinesimpletools/TrayiDatabaseMigrationTest.kt).

---

## 5. Security & Secret Hygiene

- **Never** log API keys, auth headers, or raw prompt/attachment payloads (`0` `Log.*` calls in `app/src/main`).
- **Never** store API keys or masked previews in Room SQLite, `BuildConfig`, `strings.xml`, or Git. All secrets stay in `EncryptedCredentialVault` (`noBackupFilesDir`).
- **Never** commit `*.jks`, `*.keystore`, `debug.keystore`, `local.properties`, or `.env` files.
- Use `EndpointValidator` for every remote/local endpoint URL, redirect hop, and custom header.

---

## 6. Provider Testing Notes

- **Automated HTTP tests** use local `MockWebServer` / unit tests (no live keys or internet required).
- **Local Ollama testing:**
  - Android Emulator: `http://10.0.2.2:11434`
  - Physical device via USB: run `adb reverse tcp:11434 tcp:11434` and use `http://127.0.0.1:11434`
  - Physical device on LAN: use `http://<hostname>.local:11434` or an HTTPS reverse proxy (raw LAN IPv4 over HTTP is blocked by Android's `network_security_config.xml`).
