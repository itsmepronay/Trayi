# Trayi — Privacy-First, Multi-LLM BYOK Chatbot for Android

**Trayi** (`com.onlinesimpletools.trayi`) is a native Android AI chat application built with Kotlin and Jetpack Compose Material 3. It is designed around user ownership, local-first Room SQLite persistence, Android Keystore AES-256-GCM credential protection, and direct Bring-Your-Own-Key (BYOK) multi-provider connectivity—without requiring a Trayi account or developer-operated backend.

---

## Core Capabilities

### 6 Live Provider Adapters + Developer Mode Mock
- **OpenAI (Native):** Direct HTTPS integration with `POST /v1/chat/completions` (`stream_options: {"include_usage": true}`, reasoning-model adaptation for `o1`/`o3`/`o4`/`gpt-5*`) and `GET /v1/models` chat discovery, supporting Keystore-encrypted Bearer keys and optional non-secret `OpenAI-Organization` / `OpenAI-Project` headers.
- **Google Gemini:** Native REST integration with `:streamGenerateContent?alt=sse` and `GET /v1beta/models` using exclusive `x-goog-api-key` header authentication (never `?key=` URL parameters), thinking-part filtering, and multimodal `inlineData` support (images, PDFs, audio, video).
- **Anthropic Claude:** Native Messages API (`POST /v1/messages`) and paginated `GET /v1/models` using exclusive `x-api-key` + `anthropic-version: 2023-06-01` headers, native Anthropic SSE event parsing, and multimodal image/PDF blocks.
- **OpenRouter:** Native `POST /api/v1/chat/completions`, full `GET /api/v1/models` catalog discovery (context lengths, pricing summaries, `input_modalities` / `supported_parameters` flags), read-only `GET /api/v1/auth/key` verification, `X-OpenRouter-Title: Trayi`, keepalive comment handling, and HTTP 200 mid-stream error detection.
- **Ollama (Local / LAN / HTTPS Proxy):** Native `POST /api/chat` (`application/x-ndjson`) streaming and `GET /api/tags` discovery without unsolicited startup probes. Keyless by default, with optional Bearer token support for authenticated HTTPS reverse proxies and strict local/LAN validation via scoped `network_security_config.xml`.
- **OpenAI-Compatible (Custom HTTPS):** Supports third-party HTTPS gateways (such as Groq, Together, Mistral, DeepSeek, LiteLLM, and vLLM) with bounded `/models` discovery (preserving all valid discovered models), validated non-secret custom headers, cross-host redirect blocking, and active-key redaction.
- **Development Mock (`Developer Mode`):** Local simulated streaming and `/error ...` testing commands strictly gated behind **Settings → Developer Mode** (defaults to **OFF** on fresh installs).

### Multi-Format Attachments (Zero-Permission SAF Pipeline)
- Uses Android's Storage Access Framework (`OpenMultipleDocuments`) with zero broad storage, camera, microphone, or location permissions.
- Validates files via magic bytes and container sniffing (rejecting disguised executables/libraries), protects archives against zip-slip, encrypted ZIPs, decompression bombs, and XXE (`SafeZipReader` / `SafeXmlParser`), isolates files in `noBackupFilesDir/trayi_attachments/`, and routes extracted text or multimodal payloads according to each provider/model's verified capabilities.

### Local Persistence & Security Posture
- **Room SQLite (Schema v2):** Persists conversations, ordered messages, attachment metadata, non-secret provider profiles, model catalogs, and theme/model preferences with `PRAGMA foreign_keys=ON;`, cascade deletes, explicit `MIGRATION_1_2` (destructive fallback disabled), throttled streaming checkpoints, `NonCancellable` cancel flushes, and startup interrupted-stream recovery.
- **Android Keystore Vault:** API keys and proxy tokens are encrypted with non-exportable 256-bit AES-GCM keys using unique 12-byte random nonces in `context.noBackupFilesDir`, never stored in Room SQLite, `SharedPreferences`, `BuildConfig`, or logs (`0` `Log.*` calls in `app/src/main/`).
- **Backup & Cleartext Hardening:** Declares `android:allowBackup="false"`, `android:usesCleartextTraffic="false"`, explicit `backup_rules.xml` / `data_extraction_rules.xml` exclusions, and `INTERNET` as the sole manifest permission.

---

## Verification & Current Status

- **Automated Test & Build Checks:** Verified locally with `./gradlew :app:testDebugUnitTest --rerun-tasks` (**179/179 passing** across 23 test files using `MockWebServer`, Room migration/persistence, security/attachment pipelines, and Robolectric Compose UI), `./gradlew :app:lintDebug` (0 errors), and `./gradlew :app:assembleDebug`.
- **Emulator UI Inspection:** All 4 primary destinations (`Chat`, `Conversations`, `Models`, `Settings`) were inspected on `emulator-5554` (API 36).
- **Pending Live / Hardware QA:** End-to-end streaming against real paid/vendor APIs, live Ollama hardware topologies, hardware-backed Keystore (`TEE`/`StrongBox`), physical-device TalkBack/IME checks, R8 minification, and release signing are documented in [`TESTING_CHECKLIST.md`](TESTING_CHECKLIST.md), [`RELEASE_CHECKLIST.md`](RELEASE_CHECKLIST.md), and [`PROJECT_STATUS_AND_ROADMAP.md`](PROJECT_STATUS_AND_ROADMAP.md).

---

## Prerequisites & Local Build Commands

- **Toolchain:** Android Studio (Meerkat / Narwhal / Panda or newer with AGP `9.5.3`, Kotlin `2.4.21`), **JDK 25** (configured in [`gradle/gradle-daemon-jvm.properties`](gradle/gradle-daemon-jvm.properties); bytecode target Java 11), and Android SDK `36` (`minSdk = 24`, `targetSdk = 36`, `compileSdk = 36.1`).
- **Gradle Wrapper:** The repository includes the POSIX [`gradlew`](gradlew) script (`gradlew.bat` is not currently committed). Run `./gradlew ...` from Linux, macOS, WSL, or Git Bash, or use Android Studio's Gradle runner on Windows.

```bash
# Run unit, MockWebServer HTTP, Room migration, and Robolectric Compose UI tests
./gradlew :app:testDebugUnitTest

# Run Android Lint checks
./gradlew :app:lintDebug

# Build the Debug APK
./gradlew :app:assembleDebug
```

> Release packaging (`:app:bundleRelease` / `:app:assembleRelease`) requires external signing environment variables (`KEYSTORE_PATH`, `STORE_PASSWORD`, `KEY_PASSWORD`) and is currently blocked until R8/Moshi rules and upload keystore provisioning are completed. See [`RELEASE_CHECKLIST.md`](RELEASE_CHECKLIST.md).

---

## Licensing, Notices & Third-Party Provider Terms

- **App Source Code:** Licensed under the [`Apache License 2.0`](LICENSE) (copyright attribution placeholder in [`LICENSE`](LICENSE) awaits maintainer confirmation).
- **Third-Party & Asset Notices:** See [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) and [`LICENSES/OFL-1.1.txt`](LICENSES/OFL-1.1.txt) for bundled SIL OFL 1.1 fonts, Apache-2.0 Material Symbols Rounded vector icons, and distinct provenance records for `ic_launcher_lotus_art.png` (owner-confirmed original artwork), derived/variant launcher assets, and `public/assets/aistudio/Neon_Lotus_Serenity_Icon_040dc17f.png` (unused owner-confirmed AI-generated artwork).
- **External AI Provider Terms & Billing:** Trayi's open-source license applies only to the Trayi client software. Users supply their own API keys or local servers and remain responsible for third-party provider Terms of Service, privacy policies, rate limits, and API billing (consumer subscriptions such as ChatGPT Plus/Pro, Claude Pro, or Google AI Pro do not automatically include API credits).

---

## Project & Community Documentation

- [`CONTRIBUTING.md`](CONTRIBUTING.md) — Setup, coding standards, testing rules, and pull request workflow
- [`SECURITY.md`](SECURITY.md) — Vulnerability disclosure posture and reporting status
- [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md) — Contributor Covenant v2.1
- [`DEVELOPMENT_GUIDE.md`](DEVELOPMENT_GUIDE.md) & [`docs/DEVELOPMENT_GUIDE.md`](docs/DEVELOPMENT_GUIDE.md) — Architecture layout and manual provider testing steps
- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) — Layered architecture and Developer Mode policy
- [`docs/DATABASE.md`](docs/DATABASE.md) — Room SQLite schema v2, migrations, and crash recovery
- [`docs/SECURITY.md`](docs/SECURITY.md) — Vault cryptography, network/redirect boundaries, and attachment guards
- [`docs/PROVIDER_GUIDE.md`](docs/PROVIDER_GUIDE.md) — Provider setup, capability routing, and verification status
- [`PROJECT_STATUS_AND_ROADMAP.md`](PROJECT_STATUS_AND_ROADMAP.md) & [`docs/PROJECT_STATUS.md`](docs/PROJECT_STATUS.md) — Verified status and roadmap
- [`TESTING_CHECKLIST.md`](TESTING_CHECKLIST.md) & [`RELEASE_CHECKLIST.md`](RELEASE_CHECKLIST.md) — QA matrix and Google Play checklist
- [`CHANGELOG.md`](CHANGELOG.md) — Recent change history
