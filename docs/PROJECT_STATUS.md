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

### Completed Work
- **Shared OpenAI-Style Transport Support (`OpenAiStyleTransportSupport`):**
  - Extracted safe reusable request-building (`buildChatCompletionsRequestJson`), attachment validation (`validateNoUnsupportedAttachments`), manual same-host HTTPS redirect handling (`executeWithSafeRedirects`), bounded split-CRLF-safe SSE line & UTF-8 body reading, and active-key redaction helpers shared cleanly by `OpenAiCompatibleProvider` and `OpenRouterProvider`.
- **Native OpenRouter Adapter (`OpenRouterProvider`):**
  - Implemented `com.example.trayi.ai.providers.openrouter.OpenRouterProvider` behind `ChatProvider` and registered it in `TrayiContainer` / `ProviderRegistry`.
  - Connects to official OpenRouter REST endpoints defaulting to `https://openrouter.ai/api/v1`:
    - `POST /api/v1/chat/completions` (SSE streaming + non-streaming JSON fallback)
    - `GET /api/v1/models` (live model catalog discovery preserving exact OpenRouter IDs, context lengths, pricing summaries, and explicit `supportsVision` / `supportsToolCalling` flags from `architecture.input_modalities` and `supported_parameters`, bounded at 6 MB / 500 models)
    - `GET /api/v1/auth/key` (read-only Bearer key verification with zero generation charges)
  - Authenticates with `Authorization: Bearer <key>`, zeroes `CharArray` credentials immediately after header construction, sends `X-OpenRouter-Title: Trayi` by default, and omits `HTTP-Referer` unless explicitly configured by the user via validated non-secret custom headers.
  - Ignores OpenRouter SSE keepalive comments (`: OPENROUTER PROCESSING`), supports multiline `data:` records and arbitrary chunk splits, detects HTTP 200 mid-stream SSE errors (`error`, `choices[].error`, `error_type`, `choices[].finish_reason == "error"`), preserves partial text on mid-stream error or premature EOF as `FAILED` (**INCOMPLETE**), and propagates coroutine cancellation promptly to OkHttp `Call.cancel()`.
  - Normalizes OpenRouter HTTP and stream errors (`400`, `401`, `402` insufficient credits, `403`, `404`, `408`, `429` + `Retry-After`, `502`, `503`, timeouts, network failures) with `sk-or-v1-...` and per-request active-key redaction.
- **Security, ViewModel & UI Integration:**
  - Added explicit `sk-or-v1-...` token redaction to `EndpointValidator.redactSecretsInText()`.
  - Enabled `ProviderType.OPENROUTER.isLiveAdapterReady = true` while keeping `TrayiDatabase` schema at version `1`.
  - Guarded startup model-catalog refresh in `TrayiViewModel` so empty discovery results never overwrite valid cached Room models.
  - Added OpenRouter setup guidance, field hints, verified docs link (`https://openrouter.ai/docs/api-reference/overview`), and optional non-secret custom headers (`HTTP-Referer`, `X-OpenRouter-Title`) in `ProviderConfigSheet`.
- **Automated Tests:**
  - Added `OpenRouterProviderTest` covering request construction, auth & attribution headers, protected-header & attachment rejection, URL normalization, `GET /api/v1/models` parsing & bounds, `GET /api/v1/auth/key` connection tests, fragmented SSE + keepalive + multiline `data:` + non-streaming JSON fallback, mid-stream HTTP 200 errors & premature EOF, `Call.cancel()` propagation, HTTP/network error mapping & secret redaction, and safe redirects.
  - Extended `TrayiDomainAndSecurityTest`, `TrayiIntegrationTest`, `RoomTrayiRepositoryTest` (raw SQLite & `.db`/WAL zero-secret audit + cached OpenRouter model persistence across restart), and `ExampleRobolectricTest` (Compose UI verification for OpenRouter card, missing-key badge, Refresh Models button, and sanitized failure banner).

### Remaining Limitations
- **Next Provider Milestone:** Local-network **Ollama** (`OllamaProvider`) is scheduled next for **Milestone 5**. Native OpenAI remains a future milestone (OpenAI endpoints already work via OpenAI-Compatible or OpenRouter).
- **OpenRouter Multimodal, Tools & Routing Controls:** Text-only conversations are supported in Milestone 4C; image/file attachments, tool calling, OpenRouter provider-routing preferences, and collapsible reasoning display remain future enhancements.
- **On-Device Verification:** Live OpenRouter API streaming, real Android Keystore hardware-backed encryption, and force-stop restart checks must be executed manually in Android Studio on an emulator or physical Android device (no ADB/emulator exists in the cloud build container).

## Recommended Next Increment: Milestone 5 — Local-Network Ollama Provider
1. Implement native `OllamaProvider` (`POST /api/chat` NDJSON streaming, `GET /api/tags` model discovery, explicit LAN/loopback security warnings, optional Bearer/reverse-proxy auth, and strict public-HTTP rejection).
2. Keep `TrayiDatabase` v1 compatible and extend automated HTTP/NDJSON, security, Room, and Robolectric Compose UI tests.
