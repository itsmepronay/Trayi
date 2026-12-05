# Trayi — Privacy-First, Multi-LLM BYOK Chatbot for Android

**Trayi** is an Android AI chatbot built with Kotlin and Jetpack Compose, designed around user control, local-first Room SQLite persistence, encrypted BYOK credential storage, and multi-provider connectivity—without requiring a Trayi account or mandatory Trayi backend.

## Current Capabilities (Milestone 4A Complete)

- **Native Google Gemini Provider (Live HTTPS):** Connects directly to Google's official Gemini REST API (`https://generativelanguage.googleapis.com/v1beta`) using `x-goog-api-key` header authentication (never `?key=` URL query parameters), SSE streaming (`:streamGenerateContent?alt=sse`), non-streaming JSON fallback, live `GET /models` catalog discovery, prompt `Call.cancel()` cancellation, and sanitized error handling.
- **Live OpenAI-Compatible Provider:** Supports configurable HTTPS endpoints, custom model IDs, masked API key entry, validated non-secret custom headers, connection testing (`GET /models` with fallback), SSE streaming (`POST /chat/completions`), structured cancellation, cross-host redirect protection, and user-friendly error mapping.
- **Local Room SQLite Persistence:** Conversations, ordered messages, token usage, non-secret provider profiles, model catalog entries, and theme/model preferences persist locally across app restarts with schema export (`1.json`), explicit non-destructive migration enforcement, foreign-key cascade deletes, throttled streaming checkpoints, and process-death recovery.
- **Android Keystore AES-256-GCM Credential Vault:** API keys are encrypted with a non-exportable Android Keystore key using unique random 12-byte GCM nonces and persisted exclusively in `context.noBackupFilesDir`—never in Room SQLite, ordinary SharedPreferences, BuildConfig, or logs.
- **Isolated Development Mock:** Remains available and clearly labeled (`DEV MOCK`) for offline UI testing without ever masquerading as live AI output.

## Quick Commands (Android Studio / CLI)

```bash
# Run JVM unit, Gemini/OpenAI HTTP, Room persistence/migration, and Robolectric Compose UI tests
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
- [`docs/SECURITY.md`](docs/SECURITY.md) — Android Keystore AES-GCM vault design, Room non-secret storage boundary, `x-goog-api-key` / redirect / header protection, and privacy policy outline
- [`docs/PROVIDER_GUIDE.md`](docs/PROVIDER_GUIDE.md) — Native Google Gemini & OpenAI-compatible provider setup, billing distinctions, and upcoming providers
- [`docs/DEVELOPMENT_GUIDE.md`](docs/DEVELOPMENT_GUIDE.md) — Android Studio handoff, manual restart-persistence & live-key testing guides, and release signing checklist
- [`docs/PROJECT_STATUS.md`](docs/PROJECT_STATUS.md) — Milestone tracker, verified test results, and next milestone plan
