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
  - Implemented `com.example.trayi.ai.providers.ollama.OllamaProvider` behind `ChatProvider` and registered it in `TrayiContainer` / `ProviderRegistry`.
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
  - Kept `TrayiDatabase` at schema version `1` with zero schema changes required.
  - Updated `ModelsProvidersScreen` with `"Ollama Native"` pill labeling, emulator/device URL guidance, optional reverse-proxy Bearer token labeling (with unencrypted HTTP token warning), validated custom headers support, and official Ollama docs link (`https://docs.ollama.com/`).
- **Automated Tests:**
  - Added `OllamaProviderTest` (11 test suites covering `/api/chat` payload serialization, URL normalization, 2-byte chunked NDJSON & honest token usage, mid-stream errors & redaction, malformed/EOF/oversized limits, HTTP/cleartext/offline error mapping, header-wait & mid-stream `Call.cancel()`, `/api/tags` discovery & failure cases, `testConnection`, and safe redirects).
  - Extended `TrayiDomainAndSecurityTest`, `TrayiIntegrationTest`, `RoomTrayiRepositoryTest` (raw SQLite & `.db`/WAL zero-secret audit + cached Ollama model persistence across restart), and `ExampleRobolectricTest` (Compose UI verification for Ollama card, Refresh Models button, and sanitized offline failure banner).

### Remaining Limitations
- **On-Device & Live Server Verification:** Live Ollama streaming on a physical Android device or Android Emulator (`10.0.2.2`, `adb reverse`, `.local`, or HTTPS reverse proxy) and real Android Keystore hardware-backed encryption must be tested manually in Android Studio (no ADB/emulator or Ollama server exists in the cloud build container).
- **Arbitrary LAN IP Cleartext on Android 9+:** Because Android's `network_security_config.xml` cannot express CIDR ranges like `192.168.0.0/16` without weakening global cleartext protection, connecting to an arbitrary literal LAN IP over unencrypted HTTP is blocked by Android; use an HTTPS reverse proxy/Tailscale Serve, an mDNS `.local` hostname, or `adb reverse`.
- **Out-of-Scope Ollama Features:** Model pulling/downloading/deleting from Trayi, multimodal attachments, tool calling, on-device Android model inference, and DNS-pinning SSRF resolution remain outside Milestone 5.

## Recommended Next Increment: Milestone 6 — Release Hardening & Polish
1. Final accessibility, multi-window/tablet, and physical-device QA pass across all 5 live providers (Ollama, OpenRouter, Claude, Gemini, OpenAI-Compatible).
2. Signed release AAB verification and Google Play pre-launch checklist.
