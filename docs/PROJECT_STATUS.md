# Trayi Project Status

## Milestone 1 — Project Foundation & UI (Complete)
- Native Android Kotlin + Jetpack Compose foundation, Trayi branding/icon/fonts, Light/Dark/System M3 theme, adaptive `NavigationBar`/`NavigationRail`, isolated Development Mock provider, domain contracts, and initial docs/tests.

## Milestone 2 — Secure Credentials & First Live Provider (Complete)
- `EncryptedCredentialVault` backed by `AndroidKeystoreAesGcmCipher` (AES-256-GCM, 12-byte random nonce per write) and atomic `FileVaultBackingStore` in `context.noBackupFilesDir`.
- Live HTTPS `OpenAiCompatibleProvider` with SSE streaming, JSON fallback, `/models` connection test, `Call.cancel()` cancellation, cross-host redirect blocking, and secret-safe error mapping.

## Milestone 3 — Local Persistence with Room SQLite (Complete)
- Room `2.7.0` + KSP `2.3.14` relational database (`TrayiDatabase` v1, exported `app/schemas/.../1.json`, `PRAGMA foreign_keys=ON;`, no `fallbackToDestructiveMigration()`).
- `RoomTrayiRepository` with `@Upsert` DAOs, cascade deletes, throttled streaming checkpoints, `NonCancellable` cancel flush, process-death recovery, non-duplicating manual retries, and zero-secret SQLite persistence.

## Milestone 4A — Native Google Gemini Provider (Complete)
- Implemented `GeminiProvider` (`POST /models/{model}:streamGenerateContent?alt=sse`, `GET /models?pageSize=100`, `x-goog-api-key` header-only auth, SSE + JSON fallback, thinking-part filtering, live discovery, and full security/UI tests).

## Milestone 4B — Native Anthropic Claude Provider (Complete)
- Implemented `AnthropicClaudeProvider` (`POST /v1/messages`, paginated `GET /v1/models`, exclusive `x-api-key` + `anthropic-version: 2023-06-01`, native Anthropic SSE lifecycle parser + JSON fallback, Refresh Models action, and full security/Room/UI tests).

## Milestone 4C — OpenRouter Integration (Complete)
- Implemented `OpenRouterProvider` (`POST /api/v1/chat/completions`, `GET /api/v1/models`, read-only `GET /api/v1/auth/key`, `Authorization: Bearer` + `X-OpenRouter-Title: Trayi`, optional user-configured `HTTP-Referer`, keepalive comment & mid-stream HTTP 200 error handling) plus shared `OpenAiStyleTransportSupport`.

## Milestone 5 — Native Ollama Provider Integration (Complete)

### Completed Work
- **Native Ollama Adapter (`OllamaProvider`):**
  - Implemented `com.onlinesimpletools.trayi.ai.providers.ollama.OllamaProvider` behind `ChatProvider` and registered it in `TrayiContainer` / `ProviderRegistry` (migrated to `com.onlinesimpletools` in commit `6799690`).
  - Connects to Ollama's native REST API (`https://docs.ollama.com/api`) defaulting to `http://127.0.0.1:11434`:
    - `POST /api/chat` with dedicated incremental **NDJSON** (`application/x-ndjson`) stream parsing across arbitrary chunk boundaries, CRLF/LF delimiters, blank lines, and EOF without trailing newline (never reusing SSE parsing).
    - `GET /api/tags` for lightweight, zero-generation-cost reachability checks (`testConnection`) and installed-model discovery (`discoverModels`) preserving exact `model:tag` identifiers and size/quantization/format metadata without fabricating vision, tool-calling, or context-window flags.
  - Requires **no API key** by default; attaches optional Keystore-encrypted `Authorization: Bearer <token>` only when configured for an authenticated HTTPS reverse proxy, zeroing `CharArray` credentials immediately after header construction.
  - Handles mid-stream NDJSON `{"error": ...}` frames, premature EOF (preserving partial text as `FAILED` / `INCOMPLETE`), HTTP `400`/`401`/`403`/`404` (missing model vs wrong path)/`408`/`429`/`5xx`, timeouts, offline hosts (`OllamaUnavailable`), and Android cleartext-policy `UnknownServiceException` with actionable setup guidance and secret redaction.
  - Propagates coroutine cancellation promptly to OkHttp `Call.cancel()` both while awaiting response headers and mid-stream.
- **Hardened Local-Network Validation & Scoped Android Cleartext Config:**
  - Upgraded `EndpointValidator` with strict syntactic IPv4/IPv6 literal parsing (`classifyHost`), rejecting octal/hex/integer/shorthand IPv4 obfuscations, `0.0.0.0/8`, `::`, `169.254.169.254` (cloud metadata), and public HTTP for Ollama while fixing a pre-existing `fc`/`fd` hostname prefix misclassification bug (e.g., `fda.gov`).
  - Added narrowly scoped `app/src/main/res/xml/network_security_config.xml` keeping `<base-config cleartextTrafficPermitted="false" />` globally while permitting cleartext HTTP only for `localhost`, `127.0.0.1`, `::1`, `10.0.2.2`, and `*.local`.
- **ViewModel, Room & UI Integration:**
  - Prevented unsolicited startup network probes for `ProviderType.OLLAMA` in `TrayiViewModel` so launching Trayi away from the local network never hangs; live `/api/tags` discovery runs explicitly on **Test Connection** or **Refresh Models**, preserving cached Room models on offline failure.
  - Kept `TrayiDatabase` at schema version `1` during Milestone 5 (upgraded to `v2` via `MIGRATION_1_2` in the subsequent multi-format attachment update).
  - Updated `ModelsProvidersScreen` with `"Ollama Native"` pill labeling, emulator/device URL guidance, optional reverse-proxy Bearer token labeling (with unencrypted HTTP token warning), validated custom headers support, and official Ollama docs link (`https://docs.ollama.com/`).
- **Automated Tests:**
  - Added `OllamaProviderTest` (11 test suites covering `/api/chat` payload serialization, URL normalization, 2-byte chunked NDJSON & honest token usage, mid-stream errors & redaction, malformed/EOF/oversized limits, HTTP/cleartext/offline error mapping, header-wait & mid-stream `Call.cancel()`, `/api/tags` discovery & failure cases, `testConnection`, and safe redirects).
  - Extended `TrayiDomainAndSecurityTest`, `TrayiIntegrationTest`, `RoomTrayiRepositoryTest` (raw SQLite & `.db`/WAL zero-secret audit + cached Ollama model persistence across restart), and `ExampleRobolectricTest` (Compose UI verification for Ollama card, Refresh Models button, and sanitized offline failure banner).

### Remaining Limitations
- **On-Device & Live Server Verification:** Live Ollama streaming on a physical Android device or Android Emulator (`10.0.2.2`, `adb reverse`, `.local`, or HTTPS reverse proxy) and real Android Keystore hardware-backed encryption must be tested manually in Android Studio (no ADB/emulator or Ollama server exists in the cloud build container).
- **Arbitrary LAN IP Cleartext on Android 9+:** Because Android's `network_security_config.xml` cannot express CIDR ranges like `192.168.0.0/16` without weakening global cleartext protection, connecting to an arbitrary literal LAN IP over unencrypted HTTP is blocked by Android; use an HTTPS reverse proxy/Tailscale Serve, an mDNS `.local` hostname, or `adb reverse`.
- **Out-of-Scope Ollama Features:** Model pulling/downloading/deleting from Trayi, multimodal attachments, tool calling, on-device Android model inference, and DNS-pinning SSRF resolution remain outside Milestone 5.

## Milestone 6A — Native OpenAI Provider Implementation (Complete)

### Completed Work
- **Native OpenAI Adapter (`OpenAiProvider`):**
  - Implemented `com.onlinesimpletools.trayi.ai.providers.openai.OpenAiProvider` behind `ChatProvider` and registered it in `TrayiContainer` / `ProviderRegistry`, setting `ProviderType.OPENAI.isLiveAdapterReady = true`.
  - Connects directly to OpenAI's official Chat Completions API (`POST https://api.openai.com/v1/chat/completions`) and Models API (`GET https://api.openai.com/v1/models`), normalizing base URLs cleanly without duplicating `/v1`, `/chat/completions`, or `/models`.
  - Reuses `OpenAiStyleTransportSupport` (extending `buildChatCompletionsRequestJson` with backward-compatible defaults for `includeStreamUsage`, `useMaxCompletionTokens`, `includeTemperature`, and `systemRole`) so `OpenAiCompatibleProvider` remains conservative and unchanged for third-party servers.
  - Retrieves API credentials exclusively via `EncryptedCredentialVault` (`Authorization: Bearer`, zeroing `CharArray` buffers immediately after header construction) and supports optional non-secret `OpenAI-Organization` and `OpenAI-Project` headers.
  - Filters clearly non-chat models during `GET /v1/models` discovery (embeddings, image/video, audio/speech, realtime, moderation, legacy completions) without brittle allowlists, preserves fine-tuned `ft:` chat models, sorts newest-first, merges the configured default, and preserves cached Room models on refresh failure without fabricating vision/tool/context-window flags.
  - Streams with `stream_options: {"include_usage": true}` to capture OpenAI's trailing usage-only SSE chunk (`choices: []`) without ever fabricating token counts, adapts reasoning-model parameters (`max_completion_tokens`, omitting unsupported `temperature`, `"developer"` role for `o1`/`o3`/`o4`/`gpt-5` reasoning models and `"user"` for `o1-mini`/`o1-preview`), handles SSE `refusal` fallback, non-streaming JSON fallback, mid-stream HTTP 200 errors, premature EOF (`INCOMPLETE`), unsupported attachment rejection, prompt `Call.cancel()` cancellation, safe same-host redirects, and active-key + pattern secret redaction.
- **Seed Profiles, Room & Models UI:**
  - Kept `TrayiDatabase` at schema version `1` during Milestone 6A (upgraded to `v2` via `MIGRATION_1_2` in the subsequent multi-format attachment update).
  - Eliminated confusing duplication between built-in profiles: native **OpenAI** uses `https://api.openai.com/v1` (`gpt-4.1-mini`), while **Custom OpenAI-Compatible (HTTPS)** is clearly dedicated to third-party OpenAI-compatible servers (starting with an empty custom URL).
  - Updated `ModelsProvidersScreen` with official OpenAI setup guidance (`https://platform.openai.com/api-keys`), explicit API-vs-ChatGPT-subscription billing disclosure, and optional `OpenAI-Organization` / `OpenAI-Project` header hints.
- **Automated Tests:**
  - Added `OpenAiProviderTest` covering URL normalization, `GET /v1/models` discovery/filtering/missing-key/failure handling, 2-byte chunked SSE + trailing usage + missing usage + JSON fallback, standard & reasoning-model parameter compatibility, HTTP `400`/`401`/`403`/`404`/`429` (rate limit vs `insufficient_quota`)/`503`/timeout mapping + active-key redaction, mid-stream SSE errors + premature EOF + oversized line caps, unsupported attachments, corrupted vault recovery, header-wait & mid-stream `Call.cancel()`, safe redirects, and `testConnection`.
  - Extended `TrayiDomainAndSecurityTest`, `TrayiIntegrationTest`, `RoomTrayiRepositoryTest` (raw SQLite & `.db`/WAL zero-secret audit + `OpenAI-Organization`/`OpenAI-Project` persistence + restart cached-model verification), `ExampleRobolectricTest` (Compose UI verification for OpenAI `LIVE READY` card, Refresh Models, and setup guidance), and `OpenAiCompatibleProviderTest` (regression guard ensuring `OpenAiCompatibleProvider` remains conservative).

### Remaining Limitations
- **Live OpenAI API & Physical Device Verification:** Live calls against `api.openai.com` with a real user API key, hardware-backed Android Keystore encryption, and physical-device QA were not executed in this cloud build environment and must be verified manually on a physical Android device or emulator (see `docs/DEVELOPMENT_GUIDE.md` §4E).
- **Deferred OpenAI Features:** OpenAI Responses API (`/v1/responses`), multimodal attachments (images/files/audio), tool/function calling, structured output schemas, and collapsible reasoning summaries remain outside Milestone 6A.

## Centralized Developer Mode & Feature Rollout System (Complete)

### Completed Work
- **Centralized Policy & Persistence (`core/features/`):**
  - Added [`FeaturePolicy.kt`](../app/src/main/java/com/onlinesimpletools/trayi/core/features/FeaturePolicy.kt) defining `FeatureReleaseStatus` (`DEVELOPMENT_ONLY`, `EXPERIMENTAL`, `GENERAL_AVAILABILITY`), `DeveloperFeature` (`DEVELOPMENT_MOCK_PROVIDER`, `MOCK_ERROR_TRIGGERS`, `DEV_DIAGNOSTIC_UI`), and `DeveloperFeaturePolicy`.
  - Added [`DeveloperModePreferences.kt`](../app/src/main/java/com/onlinesimpletools/trayi/core/features/DeveloperModePreferences.kt) (`SharedPreferencesDeveloperModePreferences` backed by `trayi_developer_preferences`) with synchronous startup restore defaulting to `false` (OFF), requiring zero Room schema migrations (`TrayiDatabase` remains untouched).
- **UI & Execution Gating Across App Layers:**
  - Added **Developer Mode** switch under **Settings** using Trayi's M3 dark/teal design system and Material Symbols `Code` icon.
  - Defaulted fresh installs to clean `"Trayi"` branding and generally available defaults (`profile_openai_blueprint` / `gpt-4.1-mini`), hiding `Development Mock (Local)`, mock models (`mock/trayi-fast`, `mock/trayi-code`), `dev_mock_banner`, `DEV MOCK` badges, ` (Dev Preview)` titles, internal milestone notes, and `/error rate_limit` starter chips unless Developer Mode is enabled.
  - Enforced execution gating in `TrayiViewModel`, `ProviderRegistry.resolve(profile, policy)`, and `DevelopmentMockProvider` (`isErrorTriggersEnabled`).
  - Implemented safe ON → OFF transitions: stops active mock generation, preserves history and Keystore credentials, avoids silently switching to a paid/live provider, and displays a **"Choose Model"** recovery banner in Chat.
- **Automated Tests:**
  - Added `DeveloperModeAndFeaturePolicyTest` covering fresh-install defaults, restart persistence, mock/GA provider visibility, `FeatureReleaseStatus` separation invariant, execution & `/error` command blocking, safe ON ↔ OFF transitions, and preservation of chat history and API keys.

## UI/UX Modernization Pass (Complete)

### Completed Work
- **Shared Design Tokens & Components (`ui/components/TrayiComponents.kt`):** Added `TrayiSpacing`, `TrayiLotusEmblem` (incorporating `R.drawable.ic_launcher_monochrome` into the brand halo), `TrayiPageHeader`, `TrayiSectionHeader`, `TrayiStatusBadge` (sentence-case tones), `TrayiSurfaceCard`, `TrayiEmptyState`, and `TrayiDestructiveDialog`.
- **Chat, Markdown & Attachments Polish:** Refined `ChatTopHeader`, removed redundant visible `"You"` badges while keeping TalkBack semantics, upgraded `ChatComposer` into a focus-aware `24.dp` pill container, fixed `TrayiApp` nested `consumeWindowInsets(innerPadding)` and `NavigationRail` double-insets, and enhanced `MarkdownMessageContent` with clickable links (`LinkAnnotation.Url`), italic/strikethrough/horizontal rules, flexible tables, and full-height blockquotes.
- **Conversations, Models & Settings Restraint:** Cleaned up ALL-CAPS badges and stale milestone copy (`strings.xml`, `ProviderModels.kt`, `DevelopmentMockProvider.kt`), added collapsible BYOK vault & Privacy detail sections, separated `Configured providers` from `Developer testing` on Models, and separated destructive `Remove Key` / `Delete Profile` actions from routine controls.
- **Verification:** Added `UiModernizationTest` (Markdown, Models/Developer Mode separation, collapsible BYOK/Privacy disclosures, `w840dp-h1000dp` tablet `NavigationRail`, and `w320dp-h568dp` touch targets) and verified all 4 destinations on `emulator-5554`.

## Open-Source Readiness — Phase 1 (In Review) & Deferred Phase 2

### Completed in Phase 1 (Governance, Licensing, CI & Documentation)
- Added root [`LICENSE`](../LICENSE) (Apache License 2.0, with standard copyright placeholder preserved for maintainer confirmation), [`LICENSES/OFL-1.1.txt`](../LICENSES/OFL-1.1.txt), and [`THIRD_PARTY_NOTICES.md`](../THIRD_PARTY_NOTICES.md) (verified SIL OFL 1.1 fonts & Apache-2.0 Material Symbols Rounded; `app/src/main/res/drawable-nodpi/ic_launcher_lotus_art.png` recorded as owner-confirmed original artwork; derived launcher XMLs and generated legacy-density mipmap variants distinguished separately; `public/assets/aistudio/Neon_Lotus_Serenity_Icon_040dc17f.png` recorded separately as unused owner-confirmed AI-generated artwork).
- Added root [`CONTRIBUTING.md`](../CONTRIBUTING.md), [`SECURITY.md`](../SECURITY.md), [`CODE_OF_CONDUCT.md`](../CODE_OF_CONDUCT.md), GitHub issue/PR templates (`.github/ISSUE_TEMPLATE/`, `.github/PULL_REQUEST_TEMPLATE.md`), Android CI workflow (`.github/workflows/android-ci.yml`), and redacted Gitleaks secret-scan workflow (`.github/workflows/secret-scan.yml` + `.gitleaks.toml`).
- Synchronized root and `docs/` documentation (`README.md`, `DEVELOPMENT_GUIDE.md`, `docs/DEVELOPMENT_GUIDE.md`, `docs/PROVIDER_GUIDE.md`, `docs/SECURITY.md`, `docs/DATABASE.md`, `docs/ARCHITECTURE.md`, `docs/PROJECT_STATUS.md`) with current Room v2, attachment routing, JDK 25 / `./gradlew`, and honest QA status, removing the developer-specific Windows path from `DEVELOPMENT_GUIDE.md`.

### Deferred to Phase 2 (Code, Build, Assets & Release Hardening)
1. **Release Hardening & Signing:** Configure external upload keystore handling, enable R8 (`isMinifyEnabled = true`, `isShrinkResources = true`), configure `moshi-kotlin-codegen` / `proguard-rules.pro`, and verify signed release APK/AAB behavior on physical devices.
2. **Build & Repo Scaffold Cleanup:** Remove unused `com.google.gms.google-services` and `secrets-gradle-plugin` plugins, `.env.example`, `metadata.json` AI Studio scaffold, unused catalog dependencies/resources, and dead `PendingMilestoneAdapter` code; add `gradlew.bat` if Windows CLI support is desired.
3. **Maintainer Governance & Asset Decisions:** Confirm copyright attribution (`[yyyy] [name of copyright owner]`) in `LICENSE`, enable GitHub Private Vulnerability Reporting and/or a security contact in `SECURITY.md`, add a verified enforcement contact in `CODE_OF_CONDUCT.md`, decide whether to retain or remove unused AI-generated `Neon_Lotus_Serenity_Icon_040dc17f.png` (and clarify licensing/brand terms if kept), and confirm export lineage/brand licensing of `ic_launcher_monochrome.xml` and generated `mipmap-*` PNG variants.
4. **Live Physical-Device QA & UX Hardening:** Execute `TESTING_CHECKLIST.md` across all 6 live providers and hardware Keystore, and address clipboard `EXTRA_IS_SENSITIVE` / SAF `.json` export and draft persistence.
