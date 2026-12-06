# Trayi — Project Status Report, Technical Audit & Android Studio Transition Roadmap

**Audit Date:** 2026-12-06  
**Audited Repository:** Trayi Android Application (Kotlin + Jetpack Compose)  
**Application ID:** `com.onlinesimpletools.trayi` (`namespace = "com.example"`)  
**Version:** `versionCode = 1`, `versionName = "1.0"`  
**Audit Scope:** Read-only code, resource, database schema, Gradle/toolchain, security, and automated verification audit. Zero production, test, manifest, or build files were modified during this audit.

---

## Verification Evidence Legend

Throughout this report, every capability and milestone is explicitly tagged to avoid conflating source implementation with live validation:

| Tag | Meaning |
| --- | --- |
| **Implemented in source** | Verified directly in current repository source files, manifests, schemas, or resources. |
| **Covered by automated tests** | Exercised by passing JUnit 4 / Robolectric / Compose UI / MockWebServer / Room migration tests run during this audit. |
| **Verified on physical Android device** | Confirmed on real Android hardware. *(Note: No physical device or ADB is available in this audit container; prior physical-device claims are explicitly labeled as **historical user-reported**.)* |
| **Verified against live external API** | Confirmed end-to-end against a real vendor API endpoint with a real key. *(Not executed during this audit; prior checks are explicitly labeled as **historical user-reported**.)* |
| **Partially implemented** | Core path exists in source, but meaningful gaps, fallbacks, or missing polish remain. |
| **Planned / not implemented** | Not present in source code today. |

---

## 1. Executive Summary

Trayi is a privacy-first, local-first, Bring-Your-Own-Key (BYOK) multi-LLM Android client built in Kotlin and Jetpack Compose with zero server-side Trayi backend, zero analytics/telemetry, and zero broad storage permissions.

### Current Project Condition

- **Feature completeness is substantially ahead of repository documentation.** All six live provider adapters (OpenAI Native, Google Gemini, Anthropic Claude, OpenRouter, Ollama, and OpenAI-Compatible Custom HTTPS) plus Development Mock are implemented and registered in `TrayiContainer.kt`. In addition, Provider-Scoped Model Selection, Google Material Symbols Rounded icon modernization (52 bundled vector drawables), Comprehensive Multi-Format File Attachments (Room schema v2 with `MIGRATION_1_2`), the duplicate `"Preparing request…"` bug fix, the custom Lotus adaptive/legacy launcher icon, and the `com.onlinesimpletools.trayi` application ID migration are **all already present in the current codebase**.
- **Corrections to pre-audit assumptions:**
  1. The **duplicate `"Preparing request…"` bug** is **already fixed in source** (`ChatScreen.kt`, `TrayiViewModel.kt`) and covered by 4 regression tests (`ChatLoadingLifecycleRegressionTest`), though it has **not yet been re-verified on a physical device against live OpenRouter**.
  2. The **OpenRouter hundreds-of-models picker / cross-provider leakage issue** is **already fixed in source** (`ProviderScopedModelBrowser.kt`, `ModelCatalogFilter.kt`, `TrayiViewModel.kt`) and covered by 7 automated unit/UI tests.
  3. The **Lotus launcher icon and `com.onlinesimpletools.trayi` application ID migration** are **already implemented in source** (`app/build.gradle.kts`, `AndroidManifest.xml`, `res/mipmap-*`, `res/drawable-nodpi/ic_launcher_lotus_art.png`, `ic_launcher_monochrome.xml`), though not yet visually verified on a physical device.
- **Automated baseline revealed one real test failure and key transition blockers:**
  - **Debug APK (`:app:assembleDebug`):** **PASS** (0 errors, 0 main-source Kotlin warnings).
  - **Android Lint (`:app:lintDebug`):** **PASS** (0 errors, 55 warnings).
  - **Unit + Robolectric test suite (`:app:testDebugUnitTest --rerun-tasks`):** **159 / 160 passed, 1 FAILED.** `ExampleRobolectricTest.roomBackedTrayiApp_initializesAndRendersAllCoreDestinations` failed with `UncaughtExceptionsBeforeTest` caused by a Room SQLite connection-pool-closed race from an active `TrayiViewModel` Flow collector when a prior test closed its in-memory database.
  - **Release build (`:app:assembleRelease`):** Compiled Kotlin, KSP, DEX, resource optimization, and `:app:lintVitalRelease` succeeded, then **failed at `:app:packageRelease`** because `/app/applet/my-upload-key.jks` does not exist. In addition, `isMinifyEnabled = false` and `app/proguard-rules.pro` has no keep rules for reflection-based `moshi-kotlin`.
  - **No Git repository exists** (`git status` returns `fatal: not a git repository`).
  - **Documentation & UI copy lag behind code:** `README.md`, `docs/PROJECT_STATUS.md`, and other `docs/*.md` files stop at Milestone 6A (Room v1); `SettingsScreen.kt:206` still displays `"Trayi · Milestone 3 (Room SQLite & Keystore Vault)"`; `strings.xml:76` still displays `"Milestone 6A Active: ..."`.
  - **Live-API and physical-device QA gap:** None of the recent major changes (Attachments, Native OpenAI, Gemini, Anthropic, Provider-Scoped Picker, Duplicate-Loading fix, Lotus icon + `com.onlinesimpletools.trayi` install) have been verified on physical hardware or against live vendor APIs.

### Transition Readiness Verdict

**Conditionally ready to migrate to Android Studio immediately for active engineering and physical-device QA, but NOT ready for beta distribution or Play Store release** until Git is initialized, the `ExampleRobolectricTest` teardown race is fixed, physical-device + live-API QA is completed, R8/Moshi release hardening is implemented, and stale docs/UI milestone labels are cleaned up.

---

## 2. Verified Milestone Table

| Milestone | Implemented Scope (Verified in Current Source) | Concrete Code / File Evidence | Automated Test Results (This Audit) | Device / Live API Verification | Status |
| --- | --- | --- | --- | --- | --- |
| **M1: Core Shell, Chat UX & Dev Mock** | 4-tab Material 3 dark/light adaptive shell (`Chat`, `Conversations`, `Models`, `Settings`), streaming chat with cancel/retry, Markdown rendering, `DevelopmentMockProvider`, edge-to-edge UI. | `TrayiApp.kt`, `MainActivity.kt`, `ChatScreen.kt`, `MarkdownMessageContent.kt`, `ConversationsScreen.kt`, `SettingsScreen.kt`, `DevelopmentMockProvider.kt` | `ExampleUnitTest` (1/1), `TrayiIntegrationTest` (11/11), `ExampleRobolectricTest` (7/8 — 1 teardown race failure) | Historical user-reported UI smoke only; not re-verified in this audit | **Implemented in source; automated suite has 1 teardown failure** |
| **M2: OpenAI-Compatible Live Adapter & Security Baseline** | Custom HTTPS OpenAI-compatible client, SSE streaming, `/v1/models` discovery, `EndpointValidator` (HTTPS enforcement, embedded-cred/SSRF rejection, redaction), shared `OpenAiStyleTransportSupport`. | `OpenAiCompatibleProvider.kt`, `OpenAiStyleTransportSupport.kt`, `EndpointValidator.kt`, `NetworkClients.kt` | `OpenAiCompatibleProviderTest` (10/10), `TrayiDomainAndSecurityTest` (9/9) | Not verified against a live third-party gateway in this audit | **Implemented in source; covered by automated tests** |
| **M3: Room SQLite Persistence & Android Keystore Vault** | Room DB (now v2), DAOs, entities, transactions, interrupted-stream recovery, `EncryptedCredentialVault` + `AndroidKeystoreAesGcmCipher` (AES-256-GCM), `allowBackup="false"`, secret-free JSON export to clipboard. | `TrayiDatabase.kt`, `TrayiEntities.kt`, `TrayiDaos.kt`, `RoomTrayiRepository.kt`, `EncryptedCredentialVault.kt`, `VaultCipher.kt`, `backup_rules.xml`, `data_extraction_rules.xml` | `RoomTrayiRepositoryTest` (14/14), `EncryptedCredentialVaultTest` (7/7), `TrayiDatabaseMigrationTest` (5/5) | Not re-verified on physical device in this audit (unit tests use JVM AES-GCM test cipher, not hardware StrongBox/TEE) | **Implemented in source; covered by automated tests (Keystore hardware path unverified on device)** |
| **M4A: Native Google Gemini Provider** | `GeminiProvider` using `generateContent` / `streamGenerateContent?alt=sse`, `GET /v1beta/models`, `x-goog-api-key` header, multimodal `inlineData` (images, PDF, audio, video). | `GeminiProvider.kt`, registered in `TrayiContainer.kt` | `GeminiProviderTest` (10/10), `AttachmentProviderRoutingTest` (7/7) | **Not verified** on device or against live Gemini API | **Implemented in source; covered by automated tests; live API unverified** |
| **M4B: Native Anthropic Claude Provider** | `AnthropicClaudeProvider` using `/v1/messages` SSE, `x-api-key` + `anthropic-version` headers, `GET /v1/models`, vision image blocks and native `document` PDF blocks. | `AnthropicClaudeProvider.kt`, registered in `TrayiContainer.kt` | `AnthropicClaudeProviderTest` (14/14), `AttachmentProviderRoutingTest` (7/7) | **Not verified** on device or against live Anthropic API | **Implemented in source; covered by automated tests; live API unverified** |
| **M4C: Native OpenRouter Provider** | `OpenRouterProvider` using `/api/v1/chat/completions` & `/api/v1/models`, `HTTP-Referer` / `X-Title` headers, rich model metadata parsing (pricing, context, modality, upstream slug), multimodal payloads. | `OpenRouterProvider.kt`, registered in `TrayiContainer.kt` | `OpenRouterProviderTest` (12/12), `AttachmentProviderRoutingTest` (7/7) | **Historical user-reported** live API test succeeded prior to attachment & loading-fix milestones; **not re-verified** post-changes | **Implemented in source; covered by automated tests; post-fix live API unverified** |
| **M5: Native Ollama Provider** | `OllamaProvider` using `/api/chat` NDJSON streaming & `/api/tags` discovery, optional API key, local/LAN/loopback/mDNS allowlist via `EndpointValidator` + `network_security_config.xml`, vision `images` array. | `OllamaProvider.kt`, `EndpointValidator.kt`, `network_security_config.xml`, registered in `TrayiContainer.kt` | `OllamaProviderTest` (11/11), `AttachmentProviderRoutingTest` (7/7) | **Historical user-reported** physical Android device verification succeeded (prior to attachments/icon migration); **not re-verified** post-changes | **Implemented in source; covered by automated tests; historical device test pre-dates recent milestones** |
| **M6A: Native OpenAI Provider** | Dedicated `OpenAiProvider` using official `/v1/chat/completions` + `GET /v1/models` with chat-model filtering, optional non-secret `OpenAI-Organization` and `OpenAI-Project` headers, vision/PDF/`input_audio` (WAV/MP3). | `OpenAiProvider.kt`, `TrayiContainer.kt`, `ModelsProvidersScreen.kt` | `OpenAiProviderTest` (11/11), `AttachmentProviderRoutingTest` (7/7) | **Not verified** on device or against live OpenAI API | **Implemented in source; covered by automated tests; live API unverified** |
| **Post-6A (A): Provider-Scoped Model Selection & Catalog UX** | Strict per-profile model isolation in Room/UI, provider selector separate from model picker, real-time search + metadata facets (OpenRouter upstream provider, Free/Paid, Vision/Tools/Context), automatic provider-scoped fallback. | `ProviderScopedModelBrowser.kt`, `ModelCatalogFilter.kt`, `TrayiViewModel.kt`, `ModelsProvidersScreen.kt` | `ProviderScopedModelSelectionTest` (5/5), `ProviderScopedModelPickerUiTest` (2/2) | **Not verified** on physical device | **Implemented in source; covered by automated tests** |
| **Post-6A (B): Material Symbols Icon Modernization** | Replaced improvised/inconsistent icons with 52 locally bundled Google Material Symbols Rounded vector drawables mapped through centralized `TrayiIcons` registry. | `TrayiIcons.kt`, `res/drawable/ic_ms_*_rounded*.xml` (52 files) | `TrayiIconsTest` (4/4) | **Not verified** on physical device | **Implemented in source; covered by automated tests** |
| **Post-6A (C): Comprehensive Multi-Format File Attachments** | Zero-permission SAF picker, magic-byte/container validator, ZIP-bomb/XXE guards, 11 attachment modules (images, PDF text/native/raster, DOCX/XLSX/PPTX/ODT/EPUB, legacy DOC/XLS/PPT, RTF/HTML/SVG/CSV/JSON/code, audio/video), Room v2 `message_attachments` + `MIGRATION_1_2`, `noBackupFilesDir` storage, all 6 providers + mock wired. | `attachments/*.kt` (11 files), `AttachmentUiComponents.kt`, `TrayiDatabase.kt` (v2), `app/schemas/.../2.json` | `AttachmentProcessingPipelineTest` (13/13), `AttachmentProviderRoutingTest` (7/7), `AttachmentPersistenceAndChatUiTest` (2/2), `TrayiDatabaseMigrationTest` (5/5) | **Not verified** on physical device or against live provider APIs | **Implemented in source; covered by automated tests; real-device SAF & live API unverified** |
| **Post-6A (D): Duplicate `"Preparing request…"` Loading Fix** | Guarded bottom preparing indicator when inline assistant bubble is already showing preparing state (`hasInlineAssistantPreparing`), unified `TrayiViewModel` send lifecycle with full-body `try/catch/finally` and `partial.isNotBlank()` transition. | `ChatScreen.kt`, `TrayiViewModel.kt` | `ChatLoadingLifecycleRegressionTest` (4/4) | **Not verified** on physical device or live OpenRouter | **Implemented in source; covered by automated tests; live verification pending** |
| **Post-6A (E): Lotus Launcher Icon & Application ID Migration** | Migrated `applicationId` to `com.onlinesimpletools.trayi` (preserving `namespace = "com.example"`), installed custom Lotus adaptive foreground/background/monochrome icons and 5 density pairs of legacy square/round PNGs. | `app/build.gradle.kts`, `AndroidManifest.xml`, `res/drawable-nodpi/ic_launcher_lotus_art.png`, `res/mipmap-anydpi-v26/*`, `res/mipmap-{mdpi..xxxhdpi}/*` | Verified via `:app:assembleDebug` + `:app:lintDebug` (0 errors; 5 `IconLauncherShape` warnings on legacy square PNGs) | **Not verified** on physical Android launcher / Play install | **Implemented in source; legacy square icon lint warning; physical-device install unverified** |
| **Future / Deferred: OpenAI Responses API, Tools, JSON Schema, Conversation Import, Release Hardening** | OpenAI `/v1/responses`, function/tool calling, structured JSON output, collapsible reasoning UI, conversation JSON import / SAF file export, R8 minification + Moshi codegen/ProGuard rules, upload keystore setup. | Not present in source | N/A | N/A | **Planned / not implemented** |

---

## 3. Current Architecture

The application follows a clean single-module (`:app`) **MVVM + Repository + Service Locator (`TrayiContainer`)** architecture across **49 main Kotlin files (~21,155 lines in core feature/provider/attachment packages)** and **20 unit/Robolectric test files**.

### 3.1 Module & Package Layout (`app/src/main/java/com/example/`)

- **`MainActivity.kt` & `trayi/app/`**
  - `MainActivity`: Enables `enableEdgeToEdge()`, hosts `TrayiApp`, and supplies `TrayiContainer` via `TrayiViewModel.Factory`.
  - `TrayiContainer`: Manual dependency-injection container wiring `TrayiDatabase`, `AttachmentStorageManager`, `AttachmentProcessingCoordinator`, `RoomTrayiRepository`, `EncryptedCredentialVault`, shared OkHttp clients, and `ProviderRegistry` with all 7 adapters.
  - `TrayiViewModel` (1,423 lines): Central state coordinator exposing `StateFlow<TrayiUiState>` across conversations, messages, streaming cancellation/retry, provider profiles, model discovery/selection, attachment staging/promotion, and settings.
  - `TrayiApp`: Adaptive Material 3 navigation shell (`NavigationBar` on Compact width, `NavigationRail` on Medium/Expanded width) switching across `Chat`, `Conversations`, `Models`, and `Settings`.
- **`trayi/ai/` (Provider Abstraction Layer)**
  - `contracts/`: `ChatProvider`, `ProviderType`, `ProviderProfile`, `ModelInfo`, `ModelCapabilities`, `ChatMessage`, `MessagePart`, `StreamEvent`, `ProviderError`.
  - `registry/ProviderRegistry.kt`: Maps `ProviderType` to registered `ChatProvider` implementations (with legacy `PendingMilestoneAdapter` fallback).
  - `providers/`: Seven dedicated implementations:
    - `openai/OpenAiProvider.kt` (1,390 lines)
    - `gemini/GeminiProvider.kt` (1,503 lines)
    - `anthropic/AnthropicClaudeProvider.kt` (1,666 lines)
    - `openrouter/OpenRouterProvider.kt` (1,442 lines)
    - `ollama/OllamaProvider.kt` (1,247 lines)
    - `openai_compatible/OpenAiCompatibleProvider.kt` (874 lines) + shared `OpenAiStyleTransportSupport.kt` (377 lines)
    - `mock/DevelopmentMockProvider.kt`
- **`trayi/attachments/` (11-file Attachment Subsystem)**
  - `AttachmentModels.kt`, `AttachmentStorageManager.kt`, `AttachmentValidatorAndMimeDetector.kt`, `SafeZipAndXmlSupport.kt`, `TextStructuredAttachmentProcessor.kt`, `OoxmlAndOdfAttachmentProcessor.kt`, `LegacyOfficeAttachmentProcessor.kt`, `PdfAttachmentProcessor.kt`, `ImageAndMediaAttachmentProcessor.kt`, `AttachmentProcessingCoordinator.kt`, `AttachmentCapabilityResolver.kt`.
- **`trayi/core/` (Security & Networking)**
  - `security/VaultCipher.kt`: `VaultCipher` interface + `AndroidKeystoreAesGcmCipher` (AES-256-GCM, 12-byte randomized IV, 128-bit auth tag).
  - `security/EncryptedCredentialVault.kt`: Stores encrypted Base64 IV+ciphertext in private SharedPreferences (`trayi_encrypted_credential_vault`), keyed by alias; never stores raw keys in SQLite.
  - `security/EndpointValidator.kt`: Validates remote HTTPS URLs, blocks embedded URL credentials (`user:pass@host`), blocks loopback/private/link-local SSRF targets for remote providers, allows controlled local/LAN targets for Ollama, strips/redacts secret patterns in errors, and enforces header/payload bounds.
  - `network/NetworkClients.kt`: Shared OkHttp client configuration with explicit connect/read/write timeouts and no secret-logging interceptors.
- **`trayi/data/` (Persistence Layer)**
  - `local/database/TrayiDatabase.kt`: Room v2 database with 5 entities (`conversations`, `messages`, `message_attachments`, `provider_profiles`, `model_catalog`, `app_settings` — 6 tables total), explicit `MIGRATION_1_2`, and exported JSON schemas (`app/schemas/.../1.json`, `2.json`). No `fallbackToDestructiveMigration()`.
  - `local/repositories/RoomTrayiRepository.kt`: Runs mutations on `Dispatchers.IO` inside `withTransaction`, recovers interrupted `STREAMING` messages on startup (`deleteEmptyStreamingMessages()` + `markInterruptedStreamingMessagesAsFailed()`), cascades conversation/message deletion to `AttachmentStorageManager`, and generates secret-free JSON export.
- **`trayi/features/` & `ui/` (Jetpack Compose UI)**
  - `features/chat/`: `ChatScreen.kt`, `AttachmentUiComponents.kt`, `MarkdownMessageContent.kt`.
  - `features/conversations/`: `ConversationsScreen.kt`.
  - `features/providers/`: `ModelsProvidersScreen.kt`, `ProviderScopedModelBrowser.kt`, `ModelCatalogFilter.kt`.
  - `features/settings/`: `SettingsScreen.kt`.
  - `ui/icons/TrayiIcons.kt` & `ui/theme/`: Material 3 theme (`#2DD4BF` teal accent on dark slate surfaces) and 52 Material Symbols Rounded drawables.

### 3.2 End-to-End Request & Attachment Data Flow

1. **Staging:** User selects 1–5 files via zero-permission Android SAF (`OpenMultipleDocuments`) -> `AttachmentProcessingCoordinator` streams into `noBackupFilesDir/trayi_attachments/staging/` (20 MB hard cap) -> `AttachmentValidatorAndMimeDetector` checks magic bytes/containers & rejects executables -> format-specific processor extracts bounded text, normalizes images (`<= 1600px`, `<= 4 MB`), renders PDF pages (`<= 4` via `PdfRenderer`), or samples video keyframes (`<= 4`).
2. **Pre-send Check:** `AttachmentCapabilityResolver.assessStagedAttachmentForModel` previews delivery badges (`Native Vision`, `Native PDF`, `Native Audio`, `Native Video`, `Video Frames`, `Extracted Text`, or blocking `Unsupported`).
3. **Send & Persistence:** `TrayiViewModel.sendMessage` promotes staged files to `noBackupFilesDir/trayi_attachments/conversations/<conversationId>/`, persists user message + `message_attachments` + assistant `STREAMING` placeholder atomically via `RoomTrayiRepository.startStreamingTurn`.
4. **Provider Resolution & Streaming:** Selected `ChatProvider` retrieves its credential from `EncryptedCredentialVault`, validates endpoint via `EndpointValidator`, resolves attachments via `AttachmentCapabilityResolver.resolveConversationMessages`, streams incremental tokens via `Flow<StreamEvent>` into UI state, and persists final status/usage/error via `RoomTrayiRepository.updateAssistantMessage` inside a guarded `try/catch/finally` block.

### 3.3 State Management & Process-Death Characteristics

- **Durable across restart/process death:** Conversations, messages, attachment metadata & promoted managed files, provider profiles, discovered model catalogs, active model per conversation, and theme preference (all in Room SQLite + `noBackupFilesDir` + encrypted vault).
- **Volatile (ViewModel memory only):** Active `composerText`, unstaged `stagedAttachments`, active navigation tab, and currently open `selectedConversationId` do **not** use `SavedStateHandle`. Stale staging files are cleaned on `ViewModel.onCleared()` (`clearAllStagingFiles()`) and via a 24-hour TTL sweep (`sweepStaleStagingFiles()`).

---

## 4. Provider Compatibility Matrix

| Provider | Adapter & Status | Transport & Auth | Model Discovery | Streaming & Usage | Attachment / Multimodal Support | Known Caveats / Deferred Gaps | Live / Device Verification |
| --- | --- | --- | --- | --- | --- | --- | --- |
| **OpenAI (Native)** | `OpenAiProvider` (Live-ready in source) | Official `https://api.openai.com/v1/chat/completions`, `Authorization: Bearer`, optional non-secret `OpenAI-Organization` & `OpenAI-Project` headers | `GET /v1/models` with chat-model filtering (excludes embeddings/TTS/Whisper/DALL-E/moderation) | SSE streaming (`stream_options.include_usage`), token usage parsed | Extracted text, Native Vision (`image_url` base64), Native PDF (`file_data` base64 `<= 10 MB`), Native Audio (`input_audio` WAV/MP3 on `gpt-4o*audio*` models), Video sampled keyframes (vision models) | **Deferred:** Responses API (`/v1/responses`), tool/function calling, structured JSON output schemas, reasoning summaries | Unit/MockWebServer only (**not live-verified**) |
| **OpenRouter** | `OpenRouterProvider` (Live-ready in source) | `https://openrouter.ai/api/v1/chat/completions`, `Authorization: Bearer`, `HTTP-Referer`, `X-Title` | `GET /api/v1/models` with rich metadata (upstream vendor slug, pricing, context length, modality capabilities) | SSE streaming, usage & error mapping | Extracted text, Native Vision, Native PDF, Native Audio (WAV/MP3 when model metadata flags audio), Video keyframes (vision models) | Capability accuracy depends on OpenRouter catalog `architecture.input_modalities` metadata; free-tier models frequently rate-limit (`429`) | **Historical** live chat verified prior to attachments & loading fix; **post-fix unverified** |
| **Anthropic Claude** | `AnthropicClaudeProvider` (Live-ready in source) | `https://api.anthropic.com/v1/messages`, `x-api-key`, `anthropic-version` | `GET /v1/models` | Anthropic SSE event stream (`content_block_delta`, `message_delta`), input/output token usage | Extracted text, Native Vision (`image` base64 block), Native PDF (`document` base64 block `<= 10 MB`), Video keyframes (vision models). **No native audio/video.** | Does not implement extended thinking blocks UI or tool use yet | Unit/MockWebServer only (**not live-verified**) |
| **Google Gemini** | `GeminiProvider` (Live-ready in source) | `https://generativelanguage.googleapis.com/v1beta/models/{id}:streamGenerateContent?alt=sse`, `x-goog-api-key` header | `GET /v1beta/models?pageSize=100` | SSE JSON chunks, `usageMetadata` parsed | Extracted text, Native Vision, Native PDF, **Native Audio** (MP3/WAV/M4A/AAC/OGG/FLAC/WebM `<= 12 MB`), **Native Video** (`<= 12 MB`) via `inlineData` | Uses inline Base64 `inlineData` (capped at `10–12 MB`); Gemini File API upload for larger media is not implemented. Dead private helper `validateSupportedMessageParts()` still references `"Milestone 4A"` | Unit/MockWebServer only (**not live-verified**) |
| **Ollama (Local / LAN)** | `OllamaProvider` (Live-ready in source) | `/api/chat` NDJSON streaming, optional Bearer key; allows loopback (`127.0.0.1`, `localhost`, `10.0.2.2`), `*.local`, or HTTPS reverse proxy | `GET /api/tags` | NDJSON streaming, `prompt_eval_count` / `eval_count` usage | Extracted text, Native Vision (`images` Base64 array on known vision families such as LLaVA/Qwen-VL/Llama-Vision/Gemma3), PDF via text extraction or vision page renders, Video via vision keyframes. **No native PDF/audio/video.** | **Android NSC limitation:** cleartext HTTP to raw LAN IPv4 (e.g., `http://192.168.1.50:11434`) is blocked by `network_security_config.xml` (requires `.local` mDNS, `adb reverse`, or HTTPS reverse proxy). Vision detection uses model-name heuristics | **Historical** physical device test passed prior to attachments/icon migration; **post-changes unverified** |
| **OpenAI-Compatible (Custom HTTPS)** | `OpenAiCompatibleProvider` (Live-ready in source) | User-supplied HTTPS base URL + `/chat/completions`, optional Bearer token + sanitized custom headers | `GET /models` (gracefully supports manual model ID fallback) | SSE streaming via `OpenAiStyleTransportSupport` | Conservative: Extracted text by default; vision/multimodal only if model flags `supportsVision` (defaults to `false`) | Intentionally conservative for third-party gateways (vLLM, LiteLLM, Groq, Together, LM Studio proxy) | Unit/MockWebServer only (**not live-verified**) |
| **Development Mock** | `DevelopmentMockProvider` (Always available) | Local in-process coroutine simulation (zero network I/O) | Static local preview models | Simulated streaming tokens & cancel support | Mock inspection summary for any staged attachment category | Clearly labeled as local simulation; cannot be deleted | Covered by Robolectric & unit tests |

---

## 5. Attachment Compatibility Matrix

All attachment ingestion uses Android's zero-permission SAF (`OpenMultipleDocuments`) with a global limit of **5 attachments per message**, **20 MB per file**, **60,000 extracted chars per file**, and **120,000 combined extracted chars per message**. Disallowed binaries (ELF, PE/EXE, Mach-O, DEX, Java `.class`, SQLite DBs) are rejected via magic-byte inspection even when renamed.

| Format Group | Supported Extensions / MIME Types | Processing Method (Verified in Source) | Provider / Model Restrictions | Real-World Parsing & Device Limitations |
| --- | --- | --- | --- | --- |
| **Raster Images** | JPEG/JPG, PNG, WebP, GIF, BMP, TIFF, HEIC/HEIF (`image/*`) | `ImageAndMediaAttachmentProcessor`: decodes/normalizes via Android `BitmapFactory` (caps at `1600px` max dimension, `<= 4 MB` normalized JPEG/PNG/WebP/GIF) + generates thumbnail preview. | Requires model with `supportsVision = true` across OpenAI, OpenRouter, Anthropic, Gemini, Ollama (vision models), or flagged OpenAI-Compatible. Blocked cleanly on text-only models. | EXIF orientation rotation handling and HEIC/TIFF decoding depend on Android platform codecs (`BitmapFactory` / `ImageDecoder` on API 28+); not yet tested on physical Android devices with camera HEIC photos. |
| **Vector Graphics** | SVG (`image/svg+xml`) | Classified as `DOCUMENT`; XML-safe text extraction (`TextStructuredAttachmentProcessor`) strips binary risk and forwards structured markup/text. | Works on **all** text and multimodal models (delivered as `Extracted Text`). | Very large/complex minified SVGs may hit the 60k character truncation cap; not rendered as raster pixels for visual layout inspection. |
| **PDF** | `.pdf` (`application/pdf`) | `PdfAttachmentProcessor`: (1) Native Base64 PDF if provider & model support it and `<= 10 MB`; (2) Pure-Kotlin PDF text extractor (up to 40 pages) for Flate/uncompressed content streams; (3) Fallback `PdfRenderer` page rasterization (up to 4 pages) for scanned PDFs on vision models. | Native PDF: OpenAI, Anthropic, Gemini, OpenRouter (`<= 10 MB`). Extracted text: all models. Scanned PDF page images: vision models only. Text-only model + scanned PDF = blocked cleanly. | **Confirmed parser limitation:** Pure-Kotlin text extractor does **not** implement full CMap / `ToUnicode` font tables, CIDFont multi-byte encodings, LZW/JBIG2/CCITT filters, or multi-column table layout reconstruction. Encrypted/password-protected PDFs fail extraction cleanly. `PdfRenderer` raster fallback is Android-framework-dependent and untested on physical devices. |
| **Modern Office & eBooks (ZIP/XML)** | `.docx`, `.xlsx`, `.pptx`, `.odt`, `.epub` | `OoxmlAndOdfAttachmentProcessor` + `SafeZipAndXmlSupport`: hardened ZIP reader (`<= 250` entries, `<= 8 MB`/entry, `<= 20 MB` total uncompressed, `<= 100x` ratio ZIP-bomb guard, XXE-disabled XML parser). Spreadsheets bounded to 10 sheets × 300 rows × 40 cols. | Works on **all** models as `Extracted Text`. | Embedded images/charts inside DOCX/PPTX/XLSX are not extracted as vision frames; Excel formulas without cached values may appear empty; DRM-protected EPUBs cannot be read. |
| **Legacy Binary Office (OLE2)** | `.doc`, `.xls`, `.ppt` | `LegacyOfficeAttachmentProcessor`: pure-Kotlin Compound File Binary Format (OLE2/CFB) reader extracting bounded text runs, BIFF8 Shared String Table (SST) cells, and PowerPoint text atoms. | Works on **all** models as `Extracted Text`. | **Confirmed parser limitation:** Heuristic pure-Kotlin OLE2 extraction (no Apache POI); complex Word piece tables/footnotes/track-changes, Excel formula evaluation/numeric-only cell formatting, password-encrypted Office 97–2003 files, and embedded OLE objects are not fully reconstructed. |
| **Structured Data, Markup & Code** | `.txt`, `.md`, `.rtf`, `.html`/`.htm`, `.xml`, `.csv`, `.tsv`, `.json`, `.jsonl`/`.ndjson`, 50+ code/config extensions (`.kt`, `.java`, `.py`, `.ts`, `.sql`, `.yaml`, `.toml`, `.log`, `Dockerfile`, etc.) | `TextStructuredAttachmentProcessor`: UTF-8/BOM decoding, RTF control-word stripping, HTML tag/script/style stripping, CSV/TSV tabular previewing, JSON/JSONL formatting, bounded to 60k chars/file. | Works on **all** models as `Extracted Text`. | Non-UTF-8 legacy encodings (e.g., Shift-JIS, Windows-1252) may exhibit replacement characters; minified single-line files truncate at 60k chars with explicit truncation note. |
| **Audio** | `.mp3`, `.wav`, `.m4a`, `.aac`, `.ogg`/`.oga`/`.opus`, `.flac`, `.amr` | `ImageAndMediaAttachmentProcessor`: validates header + duration (`<= 15 min`) + size (`<= 12 MB`), passes Base64 `NativeAudio`. | **Gemini:** MP3, WAV, M4A, AAC, OGG, FLAC, WebM (`<= 12 MB`). **OpenAI / OpenRouter:** WAV and MP3 only on audio-capable models (`gpt-4o*audio*`). **Anthropic / Ollama / others:** blocked cleanly with guidance. | No on-device speech-to-text transcription fallback for models without native audio support. Files > 12 MB or > 15 min are rejected. |
| **Video** | `.mp4`, `.m4v`, `.webm`, `.mkv`, `.mov`, `.3gp`, `.avi` | `ImageAndMediaAttachmentProcessor`: validates container + duration (`<= 15 min`); **Gemini** receives `NativeVideo` (`<= 12 MB`); other vision models receive up to **4 evenly spaced visual keyframes** via `MediaMetadataRetriever` + container metadata (no audio track). | **Gemini:** Native Video (`<= 12 MB`). **OpenAI / Anthropic / OpenRouter / Ollama Vision:** 4 sampled visual frames only (explicitly disclosed to user & model). **Text-only models:** blocked cleanly. | Keyframe extraction uses Android `MediaMetadataRetriever` (untested on physical devices across OEM hardware decoders); audio track is omitted in keyframe mode; files > 12 MB cannot use Gemini inline native video. |

---

## 6. Automated Verification Baseline

All verification commands were executed freshly against the unmodified repository on **2026-12-06** (`OpenJDK 21.0.13.1`, `Gradle 9.3.1`, `AGP 9.1.1`, `compileSdk 36.1`).

### 6.1 Summary Table

| Check | Exact Command | Result | Key Metrics / Notes |
| --- | --- | --- | --- |
| **Debug APK Build** | `gradle :app:assembleDebug --console=plain` | **PASS** | 0 errors, 0 main-source Kotlin compiler warnings. |
| **Unit + Robolectric Test Suite** | `JAVA_TOOL_OPTIONS="-Drobolectric.offline=true -Drobolectric.dependency.dir=/home/appuser/.m2/repository/org/robolectric/android-all-instrumented/16-robolectric-13921718-i7" gradle :app:testDebugUnitTest --rerun-tasks --console=plain` | **FAIL (159/160 passed, 1 failed, 0 skipped)** | 20 test classes executed; 1 failure in `ExampleRobolectricTest` (Room teardown race); 19 Kotlin test-source warnings (`!!` in `AttachmentProcessingPipelineTest.kt`). |
| **Android Lint** | `:app:lintDebug` (via `lint_applet`) | **PASS** | **0 errors, 55 warnings** (see breakdown below). |
| **Release Build Attempt** | `gradle :app:assembleRelease --console=plain` | **FAIL at `:app:packageRelease`** | Kotlin compile, KSP, DEX, resource optimization, and `:app:lintVitalRelease` **all passed**; failed solely because `/app/applet/my-upload-key.jks` does not exist. |
| **Git Status** | `git status --short --branch` | **N/A (Not a Git repo)** | Exited with `fatal: not a git repository`. |
| **Instrumented Tests (`androidTest`)** | Not runnable in container (no emulator/ADB) | **Not Run** | Only template `ExampleInstrumentedTest.kt` exists. |

### 6.2 Per-Class Automated Test Breakdown (160 Tests Across 20 Suites)

| Test Suite (`com.example.*`) | Tests | Passed | Failed | Skipped | Focus Area |
| --- | ---: | ---: | ---: | ---: | --- |
| `AnthropicClaudeProviderTest` | 14 | 14 | 0 | 0 | Claude SSE streaming, auth/version headers, models, errors |
| `AttachmentPersistenceAndChatUiTest` | 2 | 2 | 0 | 0 | Room v2 attachment persistence + Chat UI rendering (Robolectric) |
| `AttachmentProcessingPipelineTest` | 13 | 13 | 0 | 0 | Magic bytes, executables, ZIP-bomb/XXE, PDF/OOXML/OLE2/CSV/text extraction |
| `AttachmentProviderRoutingTest` | 7 | 7 | 0 | 0 | Capability resolver + multimodal wire payloads across all 6 providers |
| `ChatLoadingLifecycleRegressionTest` | 4 | 4 | 0 | 0 | Duplicate `"Preparing request…"` prevention & error/cancel cleanup (Robolectric) |
| `EncryptedCredentialVaultTest` | 7 | 7 | 0 | 0 | AES-GCM round-trip, tamper detection, alias delete/rotation |
| `ExampleRobolectricTest` | 8 | 7 | **1** | 0 | App shell, Models screen provider cards, Room init (**1 teardown race failure**) |
| `ExampleUnitTest` | 1 | 1 | 0 | 0 | Baseline JUnit check |
| `GeminiProviderTest` | 10 | 10 | 0 | 0 | Gemini SSE streaming, `x-goog-api-key`, model discovery, errors |
| `OllamaProviderTest` | 11 | 11 | 0 | 0 | Ollama NDJSON streaming, `/api/tags`, local/LAN validation, errors |
| `OpenAiCompatibleProviderTest` | 10 | 10 | 0 | 0 | Custom HTTPS OpenAI-style transport, custom headers, errors |
| `OpenAiProviderTest` | 11 | 11 | 0 | 0 | Native OpenAI chat, org/project headers, chat-model filter, errors |
| `OpenRouterProviderTest` | 12 | 12 | 0 | 0 | OpenRouter streaming, metadata/pricing/capabilities parsing, errors |
| `ProviderScopedModelPickerUiTest` | 2 | 2 | 0 | 0 | Provider-isolated model picker & search/filter UI (Robolectric) |
| `ProviderScopedModelSelectionTest` | 5 | 5 | 0 | 0 | Per-profile model isolation & OpenRouter facet filtering |
| `RoomTrayiRepositoryTest` | 14 | 14 | 0 | 0 | Room CRUD, transactions, interrupted-stream recovery, secret-free export |
| `TrayiDatabaseMigrationTest` | 5 | 5 | 0 | 0 | Room v1 -> v2 `MIGRATION_1_2` schema & data preservation |
| `TrayiDomainAndSecurityTest` | 9 | 9 | 0 | 0 | `EndpointValidator`, HTTPS/SSRF/credential-in-URL/secret redaction |
| `TrayiIconsTest` | 4 | 4 | 0 | 0 | Material Symbols vector drawable registry integrity (Robolectric) |
| `TrayiIntegrationTest` | 11 | 11 | 0 | 0 | End-to-end ViewModel chat streaming, cancel, retry, model switch |
| **Total** | **160** | **159** | **1** | **0** | **99.38% pass rate; 1 deterministic teardown race in `ExampleRobolectricTest`** |

### 6.3 Android Lint Breakdown (0 Errors, 55 Warnings)

- `GradleDependency` (**23 warnings**): Newer minor/patch versions available in `gradle/libs.versions.toml` (including several unused template entries like CameraX, Location, Firebase BOM, Credentials).
- `UnusedResources` (**11 warnings**): 7 template colors in `res/values/colors.xml` (`purple_200..white`) and 4 unused strings in `res/values/strings.xml` (`app_tagline`, `chat_copied_snackbar`, `models_catalog_section`, `models_picker_provider_label`).
- `NewerVersionAvailable` (**9 warnings**): Newer Maven Central versions for Kotlin Compose plugin, Coroutines, OkHttp, Robolectric, and unused Retrofit.
- `IconLauncherShape` (**5 warnings**): Full-bleed square legacy launcher PNGs in `mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png` (adaptive icons in `mipmap-anydpi-v26` are unaffected).
- `UseKtx` (**4 warnings**): `Bitmap.createScaledBitmap` / `Bitmap.createBitmap` calls in `ImageAndMediaAttachmentProcessor.kt` (lines 73, 161, 293) and `PdfAttachmentProcessor.kt` (line 107).
- `AndroidGradlePluginVersion` (**2 warnings**): Newer Gradle (`9.9.3` vs `9.3.1`) and AGP (`9.5.3` vs `9.1.1`) available.
- `RedundantLabel` (**1 warning**): `AndroidManifest.xml:22` repeats `android:label="@string/app_name"` already set on `<application>`.

---

## 7. Known Bugs and Limitations

### 7.1 Status of Specific Historical Issues Cited Before This Audit

1. **Duplicate `"Preparing request…"` Loading Indicator — FIXED IN SOURCE (Live Verification Pending):**
   - **Verified source fix:** `ChatScreen.kt` (lines 251–271) computes `hasInlineAssistantPreparing` (`activeConversation.messages.lastOrNull()` is an `ASSISTANT` message in `STREAMING` status with blank content) and suppresses the secondary bottom `StreamingStatusBar` whenever the inline assistant bubble is already rendering `"Preparing request…"`. `TrayiViewModel.kt` wraps the full send/attachment-resolution/stream body in `try/catch/finally` and transitions `LoadingPhase.PREPARING_REQUEST` -> `LoadingPhase.STREAMING_RESPONSE` only once non-blank content arrives (`partial.isNotBlank()`).
   - **Automated coverage:** 4 Robolectric Compose UI tests in `ChatLoadingLifecycleRegressionTest` pass.
   - **Remaining gap:** Not yet confirmed on a physical device against live OpenRouter (`openrouter/free`) with a real file attachment.

2. **OpenRouter Hundreds-of-Models Overflow & Cross-Provider Leakage — FIXED IN SOURCE (Device Verification Pending):**
   - **Verified source fix:** `ProviderScopedModelBrowser.kt` (lines 115–117) filters `uiState.models` strictly by `model.providerProfileId == selectedProfile.id`. `ModelCatalogFilter.kt` provides real-time search plus OpenRouter metadata-driven facets (upstream vendor chips, Free/Paid, Vision, Tools, Context tier). `RoomTrayiRepository.replaceModelsForProfile` stamps every persisted model with its owning `providerProfileId` and `providerType`.
   - **Automated coverage:** `ProviderScopedModelSelectionTest` (5/5) and `ProviderScopedModelPickerUiTest` (2/2) pass.
   - **Remaining gap:** Not yet ergonomically tested on a physical phone screen with 300+ live OpenRouter models loaded.

### 7.2 Confirmed Active Bugs & Behavioral Limitations

1. **Active Automated Test Failure — Room Connection Pool Teardown Race (`ExampleRobolectricTest`):**
   - `ExampleRobolectricTest.roomBackedTrayiApp_initializesAndRendersAllCoreDestinations` fails with `kotlinx.coroutines.test.UncaughtExceptionsBeforeTest` caused by `IllegalStateException: Cannot perform this operation because the connection pool has been closed` in `TrayiViewModel$4` (`observeModelCatalog`).
   - **Root cause:** An earlier test in `ExampleRobolectricTest` closes an in-memory `TrayiDatabase` while a `TrayiViewModel` coroutine (`viewModelScope`) is still observing Room `Flow`s during `replaceModelsForProfile`, throwing an uncaught exception on the Robolectric main thread that contaminates the next test's `TestScope`.
2. **Stale User-Facing Milestone Strings in UI:**
   - `SettingsScreen.kt:206` displays hardcoded `"Trayi · Milestone 3 (Room SQLite & Keystore Vault)"` in the About section.
   - `res/values/strings.xml:76` (`models_milestone_notice`) still displays internal milestone copy `"Milestone 6A Active: ..."`.
3. **Volatile Composer Draft & Staged Attachments Across OS Process Death:**
   - `TrayiViewModel` holds `composerText` and `stagedAttachments` in memory without `SavedStateHandle`. If Android reclaims the backgrounded process (e.g., while switching apps to pick a file on low-RAM devices), unstaged draft text and chips are lost (saved conversations remain safe in Room).
4. **Ollama Raw LAN IP Cleartext Restriction:**
   - `network_security_config.xml` intentionally restricts cleartext HTTP to `localhost`, `*.localhost`, `127.0.0.1`, `::1`, `10.0.2.2`, and `*.local`. Entering a raw LAN IP such as `http://192.168.1.50:11434` fails at the Android network-security layer unless routed through mDNS (`.local`), `adb reverse`, or an HTTPS reverse proxy.
5. **Custom Document Parser Fidelity Bounds:**
   - Pure-Kotlin PDF and OLE2 (`.doc`/`.xls`/`.ppt`) extractors intentionally avoid heavy native/Apache-POI dependencies; complex CID-encoded PDFs, password-protected files, Excel formulas without cached values, and complex legacy Word formatting degrade to partial text, rendered pages (PDF + vision), or clear error messages.
6. **No Conversation Import or File-Save Export:**
   - `SettingsScreen.kt` currently supports copying secret-free JSON export to the Android clipboard only — no SAF file export (`CreateDocument`) and no JSON import/restore.
7. **Unused Build Plugin Noise:**
   - `com.google.gms.google-services` (`4.5.0`) is applied in `app/build.gradle.kts` despite zero Firebase usage, emitting `"File google-services.json is missing"` on every build.

---

## 8. Security, Privacy, and Data-Integrity Assessment

### 8.1 Verified Strong Controls (Confirmed in Source)

- **Credential isolation:** Raw API keys are encrypted via `AndroidKeystoreAesGcmCipher` (256-bit non-exportable AES key, 12-byte Keystore-generated GCM IV, 128-bit auth tag) and stored exclusively in private SharedPreferences (`trayi_encrypted_credential_vault`). Zero raw keys are persisted in Room SQLite, conversation exports, or logs (`0` `Log.*` and `0` `println` calls across `app/src/main/`).
- **Backup & extraction hardening:** `AndroidManifest.xml` enforces `android:allowBackup="false"`, `backup_rules.xml` and `data_extraction_rules.xml` exclude `database`, `sharedpref`, and `file` domains from both cloud backup and device-to-device transfer, and attachments are stored under `context.noBackupFilesDir`.
- **Network & SSRF hygiene:** Global `android:usesCleartextTraffic="false"` and `<base-config cleartextTrafficPermitted="false" />`, `EndpointValidator` rejects HTTP for remote providers, blocks embedded URL credentials (`user:pass@host`), blocks loopback/private/link-local/metadata IPs for remote providers, enforces header sanitization, and redacts API key patterns from surfaced error strings.
- **Minimal permission footprint:** Only `android.permission.INTERNET` is declared in `AndroidManifest.xml`. File selection uses zero-permission Android SAF (`OpenMultipleDocuments`).
- **Attachment safety:** Magic-byte sniffing blocks executable/native formats (ELF, PE, Mach-O, DEX, Java `.class`, SQLite) regardless of filename; ZIP decompression enforces entry count (`250`), per-entry (`8 MB`), total (`20 MB`), and compression-ratio (`100x`) limits; XML parsers disable DTDs/external entities (XXE defense); filenames strip path-traversal segments (`..`, `/`, `\`).
- **Database integrity:** Explicit Room `MIGRATION_1_2` (no `fallbackToDestructiveMigration()`), foreign-key `ON DELETE CASCADE` for messages/attachments/models, transactional multi-step writes, and startup recovery marking interrupted `STREAMING` messages as `FAILED`.

### 8.2 Confirmed Findings (Verified Gaps in Current Repository)

1. **Release binary lacks R8 minification/obfuscation and ProGuard keep rules (`app/build.gradle.kts`, `app/proguard-rules.pro`):** `isMinifyEnabled = false` in `release`, and `app/proguard-rules.pro` contains zero custom keep rules. Enabling R8 without either switching to `moshi-kotlin-codegen` or adding Moshi/Kotlin-reflect keep rules **will cause runtime JSON serialization failures** in release builds.
2. **Hardware Android Keystore path is untested on physical devices:** All 7 `EncryptedCredentialVaultTest` tests exercise an injected JVM AES-GCM test cipher. Real-device Keystore edge cases (OEM keystore quirks, lockscreen/biometric changes, `KeyPermanentlyInvalidatedException` recovery UX) have not been tested on hardware.
3. **Clipboard export exposes full conversation history to clipboard observers (`SettingsScreen.kt:155`):** Exporting conversations copies the entire JSON payload to the Android system clipboard without `ClipDescription.EXTRA_IS_SENSITIVE` (Android 13+) or a direct SAF file-save option.
4. **Unused third-party Gradle plugins remain active (`app/build.gradle.kts`):** `com.google.gms.google-services` and `com.google.android.libraries.mapsplatform.secrets-gradle-plugin` are applied unnecessarily, increasing build surface area and plugin maintenance risk.

### 8.3 Potential Risks (Architecture / Threat-Model Considerations — Not Confirmed Exploits)

1. **Prompt injection via untrusted attachment text:** `AttachmentCapabilityResolver.formatAttachedTextBlock` wraps extracted file text in `[Attached file: ...]` / `[End of attached file: ...]` delimiters, which is good hygiene, but adversarial instructions embedded inside an untrusted PDF/DOCX/HTML file could still influence model behavior (inherent LLM risk; mitigated only partially by delimiter framing and absence of automated tool execution today — becomes higher risk if tool/function calling is added later).
2. **Heuristic secret redaction is non-exhaustive:** `EndpointValidator.redactSecretsInText` targets common key prefixes/patterns (`sk-`, Bearer tokens, etc.), so non-standard third-party custom gateway tokens or arbitrary sensitive content inside user-attached files will not be automatically redacted before transmission to external providers.
3. **Local SQLite database and managed attachment files are not app-level encrypted:** Room SQLite (`trayi_local.db`) and promoted files in `noBackupFilesDir/trayi_attachments/` rely on Android's file-based encryption (FBE) and app-sandbox isolation rather than SQLCipher/application-layer encryption. This is standard for local-first Android apps, but rooted devices or ADB backup-bypass tooling on unlocked devices could read conversation/attachment files.
4. **Base64 in-memory spikes on low-RAM devices:** `AttachmentCapabilityResolver.encodeFileBase64` reads up to `10–12 MB` native PDF/audio/video files into a `ByteArray` and converts them to Base64 strings (~133% size) before serializing the HTTP JSON body; attaching multiple large binary files simultaneously on a 3–4 GB RAM device risks GC pressure or `OutOfMemoryError`.

---

## 9. Pending Branding and Configuration Changes

**Direct Repository Verification Result:** Both the **Lotus launcher icon** and the **`com.onlinesimpletools.trayi` application ID migration** requested prior to this audit are **ALREADY IMPLEMENTED in the repository** — they are no longer pending code work, though minor polish and physical-device verification remain.

| Item | Verified Current Repository State | Evidence | Remaining Polish / Verification |
| --- | --- | --- | --- |
| **Application ID (`com.onlinesimpletools.trayi`)** | **Implemented in source** (`namespace = "com.example"` preserved; 0 stale `com.aistudio.*` references in `app/src` or Gradle) | `app/build.gradle.kts:16` (`applicationId = "com.onlinesimpletools.trayi"`), `BuildConfig.APPLICATION_ID` | Verify clean install side-by-side / fresh install on physical Android device and check Google Play Console package name reservation. |
| **App Name (`Trayi`)** | **Implemented in source** | `app/src/main/res/values/strings.xml` (`Trayi`), `settings.gradle.kts` (`rootProject.name = "Trayi"`), `metadata.json` (`"name": "Trayi"`) | Complete. |
| **Lotus Adaptive Launcher Icon** | **Implemented in source** | `res/mipmap-anydpi-v26/ic_launcher.xml` & `ic_launcher_round.xml`, `res/drawable/ic_launcher_foreground.xml` -> `res/drawable-nodpi/ic_launcher_lotus_art.png`, `res/drawable/ic_launcher_background.xml`, `res/drawable/ic_launcher_monochrome.xml` (Android 13+ themed icon) | Visually verify on physical Android launcher across circle, squircle, rounded-square, and Material You monochrome themed-icon modes. |
| **Legacy Density Launcher PNGs** | **Implemented in source (with 5 Lint warnings)** | `res/mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png` & `ic_launcher_round.png` | `:app:lintDebug` flags 5 `IconLauncherShape` warnings because the legacy square PNGs fill every pixel to the edge (affects API 24–25 launchers). Add subtle rounded-corner transparency margin if strict zero-lint-warning cleanliness is desired. |
| **Stale UI Branding / Version Metadata** | **Pending cleanup** | `SettingsScreen.kt:206` (`"Trayi · Milestone 3..."`), `strings.xml:76` (`"Milestone 6A Active:..."`), `app/build.gradle.kts` (`versionCode = 1`, `versionName = "1.0"`) | Replace internal milestone strings with real `BuildConfig.VERSION_NAME` and user-facing product copy before beta. |
| **Release Upload Keystore** | **Pending local Android Studio setup** | `app/build.gradle.kts` references `KEYSTORE_PATH` / `../my-upload-key.jks` (file absent) | Generate/configure real upload keystore outside Git (never commit `.jks` or passwords). |

---

## 10. Technical Debt and Incomplete Functionality (Sorted by Impact)

1. **[Critical] No Git Version Control Baseline:** Workspace is not a Git repository; no commit history, branch protection, or rollback safety exists prior to Android Studio migration.
2. **[High] Flaky/Failing Room Teardown Race in `ExampleRobolectricTest`:** Uncancelled `TrayiViewModel` Flow collectors race with `TrayiDatabase.close()`, failing `:app:testDebugUnitTest --rerun-tasks` (159/160).
3. **[High] Release Hardening Missing (R8 + Moshi Reflection + Signing):** `isMinifyEnabled = false`, `app/proguard-rules.pro` is empty, and Moshi uses `moshi-kotlin` reflection instead of KSP `moshi-kotlin-codegen` (currently commented out in `app/build.gradle.kts`). Enabling R8 without migrating Moshi or adding keep rules will break JSON parsing in release APKs/AABs.
4. **[High] Zero Physical-Device & Live-API Verification for Recent Milestones:** Native OpenAI, Gemini, Anthropic, Attachments (SAF, `PdfRenderer`, `MediaMetadataRetriever`, HEIC images), Provider-Scoped Picker, Duplicate-Loading Fix, Hardware Keystore, and Lotus Icon + `com.onlinesimpletools.trayi` have not been tested on real Android hardware.
5. **[Medium] Severe Documentation & In-App Copy Drift:** `README.md` and `docs/*.md` stop at Milestone 6A (Room v1); `SettingsScreen.kt:206` displays `"Milestone 3"`; `strings.xml:76` displays `"Milestone 6A Active"`.
6. **[Medium] Monolithic Source Files Exceeding Maintainability Threshold:** 17 files exceed 500 lines, led by `AnthropicClaudeProvider.kt` (1,666), `GeminiProvider.kt` (1,503), `OpenRouterProvider.kt` (1,442), `TrayiViewModel.kt` (1,423), `OpenAiProvider.kt` (1,390), `ModelsProvidersScreen.kt` (1,293), `OllamaProvider.kt` (1,247), and `ChatScreen.kt` (965). Splitting `TrayiViewModel` into focused use-cases/delegates and sharing common provider HTTP/SSE helpers will significantly improve maintainability.
7. **[Medium] Unused Gradle Plugins & Version Catalog Clutter:** `com.google.gms.google-services` (`4.5.0`) and `secrets-gradle-plugin` (`2.0.1`) remain applied despite zero usage; `gradle/libs.versions.toml` retains ~15 unused dependency entries (CameraX, Location, Firebase, Credentials, Retrofit) that inflate lint noise (32 of the 55 warnings).
8. **[Medium] Dead Legacy Fallback Code & Test Compiler Warnings:** `PendingMilestoneAdapter` (`ProviderRegistry.kt`), `ProviderError.AdapterNotYetEnabled`, `"BLUEPRINT"` badge fallback (`ModelsProvidersScreen.kt:447`), and unused `GeminiProvider.validateSupportedMessageParts()` (`GeminiProvider.kt:1334`, still referencing `"Milestone 4A"`). Plus 19 unnecessary `!!` compiler warnings in `AttachmentProcessingPipelineTest.kt`.
9. **[Low–Medium] Missing Process-Death Draft Preservation & Conversation Import:** `composerText` and `stagedAttachments` are not persisted via `SavedStateHandle`; Settings only exports JSON to clipboard (no SAF file save, no `EXTRA_IS_SENSITIVE` clipboard flag, and no JSON import).
10. **[Low] Minor Lint Cleanup:** `AndroidManifest.xml:22` `RedundantLabel`, 11 `UnusedResources`, 4 `UseKtx` bitmap calls, and 5 legacy square `IconLauncherShape` warnings.

---

## 11. Prioritized Next-Phase Roadmap

### P0 — Critical Blockers (Fix Immediately Upon / Before Transition)

#### P0-1: Fix `ExampleRobolectricTest` Room Connection-Pool Teardown Race
- **Priority:** P0
- **Rationale:** The full unit/Robolectric test suite currently fails (`159/160`) on a clean `--rerun-tasks` run, breaking CI trustworthiness and masking real regressions.
- **Dependencies:** None.
- **Relevant files/modules:** `app/src/test/java/com/example/ExampleRobolectricTest.kt`, `app/src/main/java/com/example/trayi/app/TrayiViewModel.kt`, `app/src/main/java/com/example/trayi/data/local/repositories/RoomTrayiRepository.kt`.
- **Definition of done:** All Compose/Robolectric tests deterministically clear/cancel `TrayiViewModel` (and await coroutine shutdown) before closing in-memory `TrayiDatabase` instances; no `UncaughtExceptionsBeforeTest` or `SQLiteConnectionPool` closed exceptions appear in test stderr.
- **Required automated/manual verification:** Run `gradle :app:testDebugUnitTest --rerun-tasks` 3 consecutive times with 100% pass rate (`160/160`, 0 failures) and verify clean stderr in `TEST-com.example.ExampleRobolectricTest.xml`.

#### P0-2: Initialize Git Repository & Establish Clean Transition Baseline
- **Priority:** P0
- **Rationale:** There is currently no `.git` history; moving to Android Studio without version control risks losing work during refactoring, dependency upgrades, or release-signing setup.
- **Dependencies:** Verify `.gitignore` excludes `local.properties`, `*.jks`, `*.keystore`, `.env`, `build/`, `.gradle/`, `.idea/` user files.
- **Relevant files/modules:** `.gitignore`, repository root.
- **Definition of done:** Git initialized on `main`, initial baseline commit created with verified `.gitignore`, remote repository connected and pushed, and a clean tag (e.g., `v0.9-aistudio-handoff`) applied.
- **Required automated/manual verification:** `git status` clean; `git log -n 1` shows baseline commit; `git check-ignore -v my-upload-key.jks .env local.properties` confirms secrets/local configs are ignored.

### P1 — Must Complete Before / Immediately After Android Studio Transition

#### P1-1: Execute Physical-Device & Live-API QA Matrix
- **Priority:** P1
- **Rationale:** Six live providers, multi-format attachments, hardware Android Keystore, provider-scoped picker, duplicate-loading fix, and Lotus icon/`com.onlinesimpletools.trayi` have not been verified on physical hardware post-implementation.
- **Dependencies:** Android Studio setup, physical Android test device (API 29–36), personal BYOK keys (OpenAI, Gemini, Anthropic, OpenRouter) + local Ollama host.
- **Relevant files/modules:** All `ai/providers/*`, `attachments/*`, `core/security/VaultCipher.kt`, `features/chat/*`, `features/providers/*`, `res/mipmap-*`.
- **Definition of done:** Every item in the Section 12.8 physical-device QA checklist executed and recorded (pass/fail + bug tickets for any real-world vendor/OEM defects).
- **Required automated/manual verification:** Manual physical-device runbook across all 6 live providers, SAF file picker (HEIC/JPEG, text PDF, scanned PDF, DOCX/XLSX/PPTX, CSV/code, MP3/WAV, MP4), streaming cancel/retry, app kill & cold restart, and launcher icon visual check.

#### P1-2: Remove Stale Milestone UI Copy & Reconcile Documentation
- **Priority:** P1
- **Rationale:** End users should never see `"Milestone 3"` in Settings or `"Milestone 6A Active"` in Models, and developers in Android Studio need accurate docs reflecting Room v2, attachments, and current providers.
- **Dependencies:** None.
- **Relevant files/modules:** `app/src/main/java/com/example/trayi/features/settings/SettingsScreen.kt`, `app/src/main/res/values/strings.xml`, `README.md`, `docs/PROJECT_STATUS.md`, `docs/ARCHITECTURE.md`, `docs/DATABASE.md`, `docs/PROVIDER_GUIDE.md`, `docs/SECURITY.md`.
- **Definition of done:** Settings About card displays `BuildConfig.VERSION_NAME` and accurate product summary; Models notice removes internal milestone labels; all `docs/*.md` reflect Room v2, 6 live providers, attachments, and `com.onlinesimpletools.trayi`.
- **Required automated/manual verification:** `gradle :app:assembleDebug` + Robolectric UI test verifying Settings About text and Models header.

#### P1-3: Remove Unused Build Plugins, Dead Code & Test Warnings
- **Priority:** P1
- **Rationale:** Eliminates misleading `"google-services.json is missing"` build errors/logs, cuts lint warnings sharply, and removes dead `Milestone 4A` / `PendingMilestoneAdapter` confusion.
- **Dependencies:** P0-2 (Git baseline).
- **Relevant files/modules:** `build.gradle.kts`, `app/build.gradle.kts`, `gradle/libs.versions.toml`, `app/src/main/AndroidManifest.xml`, `app/src/main/res/values/colors.xml`, `app/src/main/res/values/strings.xml`, `GeminiProvider.kt`, `ProviderRegistry.kt`, `AttachmentProcessingPipelineTest.kt`.
- **Definition of done:** `google-services` and unused `secrets-gradle-plugin` removed (unless needed later), dead `validateSupportedMessageParts()` removed, 19 `!!` test warnings fixed, `RedundantLabel` and unused template resources cleaned up.
- **Required automated/manual verification:** `gradle :app:assembleDebug :app:testDebugUnitTest :app:lintDebug` passes with 0 errors, 0 Kotlin compiler warnings in main & test sources, and no missing `google-services.json` message.

### P2 — Required Before Closed Beta / Play Store Release

#### P2-1: Release Build Hardening (R8 Minification, Moshi Codegen/ProGuard, Upload Keystore)
- **Priority:** P2
- **Rationale:** Release builds currently fail without a keystore, ship unminified bytecode (`isMinifyEnabled = false`), and will crash on Moshi reflection once R8 is enabled.
- **Dependencies:** P0-2, P1-1.
- **Relevant files/modules:** `app/build.gradle.kts`, `app/proguard-rules.pro`, `gradle/libs.versions.toml`, Moshi DTO/serialization classes.
- **Definition of done:** Upload keystore provisioned securely outside Git; `isMinifyEnabled = true` and `isShrinkResources = true` enabled for `release`; Moshi migrated to `moshi-kotlin-codegen` or explicit tested ProGuard/R8 keep rules added for Moshi, OkHttp, Room, and Coroutines; signed release APK & AAB build cleanly.
- **Required automated/manual verification:** `gradle :app:assembleRelease :app:bundleRelease` succeeds; install signed release APK on physical device and verify live chat streaming, model discovery, Room persistence, Keystore vault, and attachments under R8.

#### P2-2: SAF File Export, Clipboard Sensitivity Flag & Secret-Free Conversation Import
- **Priority:** P2
- **Rationale:** Clipboard-only export is insecure for large chat logs (no `EXTRA_IS_SENSITIVE`) and offers no local backup/restore path when `allowBackup="false"`.
- **Dependencies:** None.
- **Relevant files/modules:** `SettingsScreen.kt`, `TrayiViewModel.kt`, `RoomTrayiRepository.kt`, `ConversationRepository.kt` (`DefaultSeedData`).
- **Definition of done:** Users can export secret-free JSON to a `.json` file via SAF `CreateDocument`, copy-to-clipboard marks `ClipDescription.EXTRA_IS_SENSITIVE` on API 33+, and users can import valid Trayi JSON exports with strict schema validation and zero credential ingestion.
- **Required automated/manual verification:** Unit tests for export/import round-trip & malformed-JSON rejection + physical-device SAF export/import test.

#### P2-3: Process-Death Draft Preservation & Large Attachment Memory Guard
- **Priority:** P2
- **Rationale:** Protects in-progress prompts when Android kills the backgrounded app during SAF file picking, and prevents OOM spikes when Base64-encoding large multimodal files on mid/low-RAM devices.
- **Dependencies:** None.
- **Relevant files/modules:** `TrayiViewModel.kt`, `AttachmentCapabilityResolver.kt`, `OpenAiStyleTransportSupport.kt`, provider request builders.
- **Definition of done:** `composerText` and active `selectedConversationId` survive process death via `SavedStateHandle`; cumulative binary attachment budget per message is enforced cleanly before Base64 encoding to cap peak heap usage.
- **Required automated/manual verification:** Unit tests for combined binary budget cap + manual "Don't keep activities" / process-death test in Android Studio.

#### P2-4: Modularize Oversized Files & Polish Legacy Launcher Icon Margins
- **Priority:** P2
- **Rationale:** Splitting 1,200–1,600-line classes reduces regression risk and speeds up Android Studio development; adding transparent safe-zone padding to legacy square `mipmap-*/ic_launcher.png` resolves all 5 `IconLauncherShape` lint warnings.
- **Dependencies:** P0-2.
- **Relevant files/modules:** `TrayiViewModel.kt`, `ai/providers/*/*.kt`, `ModelsProvidersScreen.kt`, `res/mipmap-{mdpi..xxxhdpi}/ic_launcher.png`.
- **Definition of done:** `TrayiViewModel` delegates provider management, attachment staging, and streaming execution to cohesive collaborators; shared SSE/error utilities reduce duplication across provider adapters; `:app:lintDebug` has 0 `IconLauncherShape` and 0 `UseKtx` warnings.
- **Required automated/manual verification:** Full `testDebugUnitTest` + `lintDebug` green.

### P3 — Future Product Enhancements (Post-Beta)

#### P3-1: OpenAI Responses API (`/v1/responses`), Reasoning Summaries & Structured Outputs
- **Priority:** P3
- **Rationale:** Aligns native OpenAI with newer reasoning models (`o3`/`o4`/`gpt-5` families) and enables collapsible reasoning blocks across OpenAI, Anthropic extended thinking, and DeepSeek/OpenRouter reasoning models.
- **Dependencies:** P1-1, P2-1.
- **Relevant files/modules:** `OpenAiProvider.kt`, `ChatMessage` / `TrayiEntities.kt` (Room v3 migration if persisting reasoning blocks), `ChatScreen.kt`.
- **Definition of done:** Opt-in Responses API support with backward-compatible Chat Completions fallback, Room v3 migration with schema test, and collapsible reasoning UI.
- **Required automated/manual verification:** MockWebServer tests + Room v2->v3 migration test + live OpenAI verification.

#### P3-2: Custom System Prompts, Per-Conversation Parameters & Conversation Search
- **Priority:** P3
- **Rationale:** High-value power-user BYOK features (temperature, max tokens, reusable system prompt personas, full-text local Room FTS search across conversations).
- **Dependencies:** P2-4.
- **Relevant files/modules:** `TrayiDatabase.kt` (Room migration), `ConversationsScreen.kt`, `ChatScreen.kt`, `TrayiViewModel.kt`.
- **Definition of done:** Per-conversation system prompt & sampling controls persisted in Room and passed cleanly to all 6 providers; local search filters conversations by title and message content.
- **Required automated/manual verification:** Room migration & DAO query tests + Compose UI tests.

#### P3-3: Improved Ollama LAN Discovery & Gemini File API for Large Media
- **Priority:** P3
- **Rationale:** Improves local-inference ergonomics (mDNS/NSD auto-discovery for `*.local` Ollama hosts) and lifts the 12 MB inline limit for Gemini audio/video via resumable File API uploads.
- **Dependencies:** P1-1.
- **Relevant files/modules:** `OllamaProvider.kt`, `ModelsProvidersScreen.kt`, `GeminiProvider.kt`.
- **Definition of done:** Optional local NSD discovery helper for Ollama `.local` services; Gemini supports optional File API upload with explicit size/privacy disclosure.
- **Required automated/manual verification:** Unit tests + physical-device LAN Ollama & live Gemini tests.

---

## 12. Android Studio Migration Plan

### 12.1 Exporting & Importing the Project
1. Export the workspace from Google AI Studio (ZIP or Git push) into a clean local directory (e.g., `~/AndroidStudioProjects/Trayi`).
2. Delete any stale `.gradle/`, `build/`, and `app/build/` directories before opening in Android Studio so caches rebuild cleanly for your host OS.
3. Open the root directory in Android Studio via **File -> Open** (select the folder containing `settings.gradle.kts`).

### 12.2 Required SDK, JDK & Gradle Compatibility
| Tool / Setting | Current Verified Project Value | Android Studio Requirement |
| --- | --- | --- |
| **Gradle Wrapper** | `9.3.1` (`gradle/wrapper/gradle-wrapper.properties`) | Requires **Android Studio Panda / 2025.3+ (or latest Canary/Stable supporting AGP 9.1.1 & Gradle 9.3.1)**. Older Android Studio builds will fail to sync AGP `9.1.1`! |
| **Android Gradle Plugin (AGP)** | `9.1.1` (`gradle/libs.versions.toml`) | Built-in Kotlin support enabled; do **not** downgrade AGP without testing Compose/KSP alignment. |
| **Kotlin Compose Plugin / KSP** | Kotlin `2.4.21`, KSP `2.3.14` | Keep KSP and Kotlin versions strictly aligned. |
| **JDK (Gradle Daemon)** | **JDK 21** (verified on OpenJDK `21.0.13.1`) | Set **Settings -> Build, Execution, Deployment -> Build Tools -> Gradle -> Gradle JDK** to **JDK 21**. |
| **Android SDK Platforms** | `compileSdk = 36.1`, `targetSdk = 36`, `minSdk = 24` | Install **Android SDK Platform 36 (API 36 / 36.1)** and **Build-Tools 36.x** via SDK Manager. |

### 12.3 Establishing the Git Baseline
```bash
git init -b main
git status                       # Confirm build/, .gradle/, local.properties, *.jks, .env are ignored
git add .
git commit -m "chore: initial Android Studio handoff baseline (post-M6A + attachments + branding)"
git tag v0.9-aistudio-handoff
```
Connect your private GitHub/GitLab remote and push both `main` and the tag before making any edits.

### 12.4 Local Environment & Secrets Configuration
- **SDK location:** Let Android Studio auto-generate `local.properties` (`sdk.dir=...`). Confirm `local.properties` remains in `.gitignore`.
- **No build-time AI API keys required:** Trayi is BYOK — users enter OpenAI, Gemini, Anthropic, OpenRouter, or custom keys at runtime inside the app's **Models** screen (encrypted in Android Keystore). Do **not** put personal LLM keys into `.env` or `BuildConfig`.
- **Upload keystore (release builds only):** Generate a local upload keystore outside the repo (or store path in environment variables / `~/.gradle/gradle.properties`) and pass:
  - `KEYSTORE_PATH=/secure/path/to/trayi-upload-key.jks`
  - `KEYSTORE_ALIAS=...`
  - `STORE_PASSWORD=...`
  - `KEY_PASSWORD=...`
- **Debug keystore:** `app/build.gradle.kts` references `../debug.keystore` via `signingConfigs.debugConfig` (for AI Studio container consistency). In Android Studio, either keep the existing `debug.keystore` locally (ignored from Git) or update `debug` buildType to use Android Studio's default debug keystore once off AI Studio.

### 12.5 First-Sync Build & Test Verification in Android Studio
Run these commands from the Android Studio terminal (`./gradlew` on macOS/Linux or `gradlew.bat` on Windows):
```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
./gradlew :app:lintDebug
```
*(Note: Outside the offline AI Studio container, Robolectric downloads its Android SDK jar automatically on first run without needing `JAVA_TOOL_OPTIONS` offline flags.)*

### 12.6 Physical-Device QA Runbook (Execute Before Any Beta Release)
1. **Install & Branding:** Install debug APK (`com.onlinesimpletools.trayi`) on a physical Android phone. Verify Lotus adaptive icon, monochrome themed icon (Android 13+), splash/edge-to-edge insets, dark/light/system theme toggle.
2. **Hardware Keystore Vault:** Save API keys for OpenAI, Gemini, Anthropic, OpenRouter; force-close app; reopen; verify keys remain active and never appear in Logcat or secret-free JSON export.
3. **Provider Live-API Smoke (all 6):**
   - **OpenAI:** Validate key -> Discover models -> verify only OpenAI models show -> stream response -> cancel mid-stream -> retry.
   - **OpenRouter:** Validate key -> Discover 300+ models -> test search + Free/Vision/Vendor chips -> send text + attachment to `openrouter/free` -> confirm **single** `"Preparing request…"` indicator (no duplicate!).
   - **Anthropic Claude:** Validate key -> Discover models -> stream text + image + native PDF.
   - **Google Gemini:** Validate key -> Discover models -> stream text + image + native PDF + MP3/WAV audio + short MP4 video.
   - **Ollama:** Connect via `adb reverse tcp:11434 tcp:11434` (`http://127.0.0.1:11434`) and/or `.local` mDNS / HTTPS proxy -> discover local models -> stream text + image (if vision model installed).
   - **OpenAI-Compatible:** Validate HTTPS endpoint + custom header -> stream response.
4. **Multi-Format SAF Attachments:** Pick JPEG/PNG/HEIC, text PDF, scanned PDF, DOCX, XLSX, PPTX, CSV, JSON, Kotlin source file, MP3/WAV, MP4, and a renamed executable/corrupt file. Verify rejection messaging, preview chips, compatibility badges, send persistence, app kill/relaunch restoration, and conversation deletion file cleanup.
5. **Process Death & Rotation:** Enable Developer Options -> *Don't keep activities* (or `adb shell am kill com.onlinesimpletools.trayi`), rotate device / unfold emulator, and verify layout responsiveness and Room state recovery.

### 12.7 Release Packaging Workflow
1. Complete **P2-1** (enable R8 `isMinifyEnabled = true`, add Moshi codegen/ProGuard rules, configure upload keystore).
2. Increment `versionCode` and `versionName` in `app/build.gradle.kts`.
3. Build signed AAB: `./gradlew :app:bundleRelease` (output: `app/build/outputs/bundle/release/app-release.aab`).
4. Test the R8-minified release APK on a physical device before uploading to Google Play Console Internal Testing track.

---

## 13. Acceptance Criteria for Upcoming Milestones

### Milestone A: Transition Stabilization (P0 + P1)
- [ ] Git repository initialized with clean `main` branch, verified `.gitignore`, and pushed remote backup.
- [ ] `./gradlew :app:testDebugUnitTest --rerun-tasks` passes **100%** (0 failures, 0 skipped) across 3 consecutive runs, with zero Room connection-pool teardown errors.
- [ ] `./gradlew :app:assembleDebug` and `./gradlew :app:lintDebug` pass with **0 errors**, **0 Kotlin compiler warnings** (main and test), and no missing `google-services.json` warning.
- [ ] Settings About screen and Models screen contain zero internal milestone references (`Milestone 3`, `Milestone 6A`), and `README.md` / `docs/*.md` accurately reflect Room v2, attachments, 6 live providers, and `com.onlinesimpletools.trayi`.
- [ ] Physical-device QA runbook completed across all 6 live providers, SAF attachments, hardware Keystore, and duplicate-loading check, with all discovered P0/P1 defects resolved.

### Milestone B: Closed Beta Release Candidate (P2)
- [ ] `isMinifyEnabled = true` and `isShrinkResources = true` enabled for `release`, with Moshi codegen or verified R8 keep rules.
- [ ] `./gradlew :app:assembleRelease` and `./gradlew :app:bundleRelease` succeed using a securely stored upload keystore outside Git.
- [ ] Signed R8-minified release APK verified on physical Android hardware (live streaming, Keystore encryption/decryption, Room v1->v2 upgrade & fresh install, and multi-format attachments).
- [ ] SAF file export + validated secret-free JSON import implemented and covered by automated unit tests; clipboard export sets `EXTRA_IS_SENSITIVE` on API 33+.
- [ ] `TrayiViewModel` preserves `composerText` and active conversation across OS process death via `SavedStateHandle`, and large-attachment cumulative binary payload caps prevent OOM.
- [ ] Legacy launcher icon warnings (`IconLauncherShape`) and `UseKtx` warnings resolved (0 actionable app-code lint warnings).

### Milestone C: Power-User & Next-Gen Provider Features (P3)
- [ ] OpenAI Responses API & collapsible reasoning summaries implemented with backward compatibility and Room migration test (if schema increments to v3).
- [ ] Per-conversation system prompts, sampling parameters, and local conversation search implemented with automated tests.
- [ ] Ollama `.local` discovery helper and/or Gemini File API for >12 MB media verified on physical hardware.

---

## 14. Final Transition Recommendation

### Ready Now (No Blockers to Moving the Project Folder to Android Studio)
- Core architecture (MVVM + Room v2 + Android Keystore AES-GCM vault + `EndpointValidator` + 11-module attachment subsystem + 6 live provider adapters + Material Symbols + Lotus icon + `com.onlinesimpletools.trayi`) is clean, well-structured, compiles cleanly (`:app:assembleDebug` PASS), and has strong automated test breadth (**159 passing tests** across 20 suites).
- **Proceed with moving active development to Android Studio now** — Android Studio gives you Git tooling, physical-device USB/ADB debugging, real Keystore hardware testing, and real SAF/OEM codec testing that cannot be done inside Google AI Studio's cloud container.

### Fix First (Immediate First Week in Android Studio)
1. Initialize Git & push baseline (**P0-2**).
2. Fix the `ExampleRobolectricTest` Room teardown race so `:app:testDebugUnitTest --rerun-tasks` is 100% green (**P0-1**).
3. Run the physical-device & live-API QA checklist across OpenRouter (confirming the duplicate `"Preparing request…"` fix), OpenAI, Gemini, Anthropic, Ollama, and multi-format attachments (**P1-1**).
4. Clean up stale UI milestone strings (`SettingsScreen.kt:206`, `strings.xml:76`), outdated docs, unused `google-services` plugin, and the 19 test-file `!!` warnings (**P1-2**, **P1-3**).

### Safely Deferrable Until Pre-Beta / Post-Beta
- R8 minification + Moshi codegen/ProGuard rules + Play Store upload keystore (**P2-1** — required before closed beta / Play upload, not needed for initial debug QA).
- SAF file export & JSON conversation import (**P2-2**), `SavedStateHandle` draft restoration (**P2-3**), monolithic file refactoring & legacy square icon lint polish (**P2-4**).
- OpenAI Responses API, tool/function calling, reasoning summaries, system prompt presets, and Gemini File API (**P3**).
