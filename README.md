# Trayi — Privacy-First, Multi-LLM BYOK Chatbot for Android

**Trayi** is an Android AI chatbot built with Kotlin and Jetpack Compose, designed around user control, local-first Room SQLite persistence, encrypted BYOK credential storage, and multi-provider connectivity—without requiring a Trayi account or mandatory Trayi backend.

## Current Capabilities (Milestone 6A Complete)

- **Native OpenAI Provider (Live HTTPS):** Connects directly to OpenAI's official Chat Completions API (`POST https://api.openai.com/v1/chat/completions`) and Models API (`GET https://api.openai.com/v1/models`) using Keystore-encrypted `Authorization: Bearer` credentials plus optional non-secret `OpenAI-Organization` and `OpenAI-Project` headers. Features live model discovery that filters out clearly non-chat endpoints (embeddings, image/video, audio/speech, realtime, moderation, legacy completions) without brittle allowlists, preserves cached models on refresh failure, sends `stream_options: {"include_usage": true}` for accurate streaming usage (never fabricating token counts), adapts reasoning-model parameters (`max_completion_tokens`, omitting unsupported `temperature`, `developer`/`user` system roles), and maps HTTP/mid-stream errors with active-key redaction.
- **Native Ollama Provider (Local / LAN / HTTPS Proxy):** Connects directly to Ollama's native REST & NDJSON API (`POST /api/chat` with `application/x-ndjson` streaming and `GET /api/tags` for installed-model discovery and reachability checks). Works without an API key by default, supports optional Keystore-encrypted Bearer tokens for authenticated HTTPS reverse proxies/tunnels, preserves exact Ollama model tags (e.g., `llama3.2:latest`), never makes unsolicited startup probes, and protects against public HTTP, cloud metadata IPs, obfuscated IP literals, and unsafe redirects.
- **Native OpenRouter Provider (Live HTTPS):** Connects directly to OpenRouter (`https://openrouter.ai/api/v1`) via `POST /api/v1/chat/completions` (SSE streaming + JSON fallback), `GET /api/v1/models` (live model discovery preserving exact OpenRouter IDs, context lengths, pricing summaries, and explicit vision/tool capability flags), and read-only `GET /api/v1/auth/key` key verification. Authenticates with `Authorization: Bearer`, sends `X-OpenRouter-Title: Trayi` by default (omitting `HTTP-Referer` unless user-configured), ignores `: OPENROUTER PROCESSING` keepalive comments, handles HTTP 200 mid-stream SSE errors, and preserves cached models when live refresh fails.
- **Native Anthropic Claude Provider (Live HTTPS):** Connects directly to Anthropic's official Messages API (`POST https://api.anthropic.com/v1/messages`) and Models API (`GET https://api.anthropic.com/v1/models` with cursor pagination) using `x-api-key` authentication exclusively (never paired with `Authorization: Bearer`) and `anthropic-version: 2023-06-01`. Features a native Anthropic SSE event parser (`message_start`, `content_block_start`, `content_block_delta`, `content_block_stop`, `message_delta`, `message_stop`, `ping`, `error`), non-streaming JSON fallback, prompt `Call.cancel()` cancellation, cached-model preservation on refresh failure, and secret-redacted error handling.
- **Native Google Gemini Provider (Live HTTPS):** Connects directly to Google's official Gemini REST API (`https://generativelanguage.googleapis.com/v1beta`) using `x-goog-api-key` header authentication (never `?key=` URL query parameters), SSE streaming (`:streamGenerateContent?alt=sse`), non-streaming JSON fallback, live `GET /models` catalog discovery, prompt `Call.cancel()` cancellation, and sanitized error handling.
- **Custom OpenAI-Compatible Provider (Live HTTPS):** Supports third-party OpenAI-compatible HTTPS endpoints (vLLM, LiteLLM, Groq, Mistral, DeepSeek, self-hosted gateways) with conservative request payloads, custom model IDs, masked API key entry, validated non-secret custom headers, connection testing (`GET /models` with fallback), SSE streaming (`POST /chat/completions`), structured cancellation, cross-host redirect protection, and user-friendly error mapping.
- **Local Room SQLite Persistence:** Conversations, ordered messages, token usage, non-secret provider profiles, model catalog entries, and theme/model preferences persist locally across app restarts with schema export (`1.json`), explicit non-destructive migration enforcement, foreign-key cascade deletes, throttled streaming checkpoints, and process-death recovery.
- **Android Keystore AES-256-GCM Credential Vault:** API keys and optional reverse-proxy tokens are encrypted with a non-exportable Android Keystore key using unique random 12-byte GCM nonces and persisted exclusively in `context.noBackupFilesDir`—never in Room SQLite, ordinary SharedPreferences, BuildConfig, or logs.
- **Centralized Developer Mode & Feature Rollout Gating:** Fresh installs launch cleanly as `"Trayi"` with **Developer Mode** defaulting to **OFF**, hiding `Development Mock (Local)`, `/error ...` triggers, and diagnostic labels/banners behind `DeveloperFeaturePolicy`. Toggling **Settings → Developer Mode** updates UI and execution gating reactively across restarts without altering Room migrations or deleting conversations/API keys.

## Quick Commands (Android Studio / CLI)

```bash
# Run JVM unit, OpenAI/Ollama/OpenRouter/Claude/Gemini/OpenAI-Compatible HTTP, Room persistence/migration, and Robolectric Compose UI tests
gradle :app:testDebugUnitTest

# Build Debug APK
gradle :app:assembleDebug

# Run Android Lint
gradle :app:lintDebug

# Build Release AAB (requires signing environment variables)
gradle :app:bundleRelease
```

## Documentation Index

- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) — Layered architecture and provider contracts
- [`docs/DATABASE.md`](docs/DATABASE.md) — Room SQLite schema v1, cascade rules, process-death recovery, and non-destructive migration strategy
- [`docs/SECURITY.md`](docs/SECURITY.md) — Android Keystore AES-GCM vault design, Room non-secret storage boundary, local-network Ollama cleartext & host classification policy, auth / redirect / header protection, and privacy policy outline
- [`docs/PROVIDER_GUIDE.md`](docs/PROVIDER_GUIDE.md) — OpenAI (Native), Ollama, OpenRouter, Anthropic Claude, Google Gemini, and Custom OpenAI-Compatible provider setup, network topologies, and billing distinctions
- [`docs/DEVELOPMENT_GUIDE.md`](docs/DEVELOPMENT_GUIDE.md) — Android Studio handoff, manual OpenAI / Ollama / cloud provider / restart-persistence testing guides, and release signing checklist
- [`docs/PROJECT_STATUS.md`](docs/PROJECT_STATUS.md) — Milestone tracker, verified test results, and next steps (Milestone 6B — Release Hardening)
