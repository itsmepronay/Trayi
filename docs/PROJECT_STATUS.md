# Trayi Project Status

## Milestone 1 — Project Foundation & UI (Complete)
- Native Android Kotlin + Jetpack Compose foundation, Trayi branding/icon/fonts, Light/Dark/System M3 theme, adaptive `NavigationBar`/`NavigationRail`, isolated Development Mock provider, domain contracts, and initial docs/tests.

## Milestone 2 — Secure Credentials & First Live Provider (Complete)
- `EncryptedCredentialVault` backed by `AndroidKeystoreAesGcmCipher` (AES-256-GCM, 12-byte random nonce per write) and atomic `FileVaultBackingStore` in `context.noBackupFilesDir`.
- Live HTTPS `OpenAiCompatibleProvider` with SSE streaming, JSON fallback, `/models` connection test, `Call.cancel()` cancellation, cross-host redirect blocking, and secret-safe error mapping.

## Milestone 3 — Local Persistence with Room SQLite (Complete)
- Room `2.7.0` + KSP `2.3.14` relational database (`TrayiDatabase` v1, exported `app/schemas/.../1.json`, `PRAGMA foreign_keys=ON;`, no `fallbackToDestructiveMigration()`).
- `RoomTrayiRepository` with `@Upsert` DAOs, cascade deletes, throttled streaming checkpoints, `NonCancellable` cancel flush, process-death recovery, non-duplicating manual retries, and zero-secret SQLite persistence.

## Milestone 4A — Native Google Gemini Provider (Complete & Verified)

### Completed Work
- **Native Gemini REST/SSE Adapter (`GeminiProvider`):**
  - Implemented `com.example.trayi.ai.providers.gemini.GeminiProvider` conforming to `ChatProvider` and registered in `TrayiContainer` / `ProviderRegistry`.
  - Uses official Gemini REST endpoints: `POST {baseUrl}/models/{model}:streamGenerateContent?alt=sse` and `GET {baseUrl}/models?pageSize=100` (default base URL `https://generativelanguage.googleapis.com/v1beta`).
  - Authenticates exclusively via the `x-goog-api-key` HTTP header (never `?key=` in URL query parameters), wiping `CharArray` key material immediately after header construction.
  - Maps `MessageRole.SYSTEM` + `GenerationConfig.systemPrompt` -> `systemInstruction`, `USER` -> `"user"`, `ASSISTANT` -> `"model"`, and optional `generationConfig` (`temperature`, `maxOutputTokens`).
  - Implements W3C SSE streaming parser handling arbitrary chunk boundaries, multi-line `data:` events, internal `"thought": true` filtering, `usageMetadata`, `promptFeedback.blockReason`, safety `finishReason`, non-streaming JSON object/array fallbacks, explicit `UnsupportedCapability` rejection for attachments, prompt `Call.cancel()` cancellation, and manual same-host HTTPS redirect validation.
  - Normalizes Google API error envelopes (`400`, `401`, `402`, `403`, `404`, `429` rate-limit vs quota exhaustion, `5xx`, timeouts, network failures) with secret redaction including `[?&]key=...` and per-request exact-key scrubbing.
- **Repository, ViewModel & UI Integration:**
  - Enabled `ProviderType.GEMINI.isLiveAdapterReady = true` with zero Room schema breaking changes (`TrayiDatabase` remains v1).
  - Enhanced `TrayiViewModel` to preserve cached Room models if live `discoverModels()` fails offline, and automatically refresh discovered models into Room after a successful live `testProviderConnection()`.
  - Updated `ModelsProvidersScreen` with Gemini-specific setup hints (official URL, sample model IDs, Google AI Studio API key note, separate billing disclosure) and an explicit missing-key warning badge on live providers without a stored key.
- **Automated Tests & Documentation:**
  - Added `GeminiProviderTest` (10 comprehensive unit/HTTP tests covering request construction, header-only auth, arbitrary 2-byte chunk boundaries, multi-line SSE, `thought: true` skipping, JSON object/array fallback, attachment rejection, empty/malformed/safety-blocked responses, interrupted streams, in-flight cancellation with `call.isCanceled()`, error normalization + redaction, live model discovery, and cross-host/downgrade/same-host redirect checks).
  - Extended `TrayiDomainAndSecurityTest`, `TrayiIntegrationTest` (end-to-end Gemini configure -> test -> discover -> stream -> secret-free export), `RoomTrayiRepositoryTest` (Gemini vault + SQLite zero-secret file audit), and `ExampleRobolectricTest` (Compose UI missing-key & sanitized failure verification).

### Remaining Limitations
- **Remaining Providers:** Native Anthropic Claude, native OpenAI, OpenRouter, and local-network Ollama adapters remain scheduled for Milestones 4B–5.
- **Gemini Multimodal & Tools:** Text-only conversations are supported in Milestone 4A; image/file attachments, tool/function calling, and collapsible thinking-block display remain future enhancements.
- **On-Device Verification:** Real Android device/emulator live Gemini API streaming, hardware Android Keystore verification, and force-stop restart checks must be executed manually in Android Studio (no ADB/emulator is available in the cloud build container).

## Recommended Next Increment: Milestone 4B — Native Anthropic Claude Provider
1. Implement `AnthropicProvider` (`POST /v1/messages` with `x-api-key` and `anthropic-version` headers, native Anthropic SSE event parsing for `content_block_delta`, `message_delta`, `message_stop`, and `error` frames) behind `ChatProvider`.
2. Register `AnthropicProvider` in `ProviderRegistry` with full MockWebServer/HTTP unit tests, Room vault isolation tests, and UI tests while keeping `TrayiDatabase` v1 compatible.
