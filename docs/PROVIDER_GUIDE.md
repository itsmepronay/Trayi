# Trayi Provider Integration Guide

## Billing & Subscription Distinction (Mandatory Disclosure)

Users supply their own API credentials and remain responsible for provider API billing, rate limits, and terms of service. Consumer web subscriptions (such as ChatGPT Plus/Pro, Claude Pro, or Google AI Pro / Google One AI plans) do **not** automatically include developer API access or API billing quota.

## Provider Implementation Matrix

| Provider | Status | Protocol / Auth | Notes |
| --- | --- | --- | --- |
| Development Mock | **M1 (Active)** | Local simulated `Flow` | Clearly badged as `DEV MOCK`; supports `/error ...` triggers |
| OpenAI-Compatible | **M2 (Active — Live HTTPS)** | `POST /chat/completions` (SSE + JSON fallback), `Authorization: Bearer` | Validates HTTPS, custom headers, cross-host redirects; optional keyless mode |
| Google Gemini | **M4A (Active — Live HTTPS)** | Native REST `POST /models/{model}:streamGenerateContent?alt=sse` & `GET /models`, `x-goog-api-key` header | Official Gemini API; never uses `?key=` URL query params; live model discovery + curated fallback |
| Anthropic Claude | Planned (M4B) | Native Messages API (`x-api-key`, `anthropic-version`) | Native Anthropic SSE event parser (recommended next provider) |
| OpenAI (Native) | Planned (M4C) | Official OpenAI API (`Bearer`) | Native catalog discovery & capabilities |
| OpenRouter | Planned (M4D) | OpenRouter `/api/v1` (`Bearer`) | Provider-returned usage metadata only |
| Ollama | Planned (M5) | Ollama `/api/chat` & `/api/tags` (NDJSON stream) | Connects to reachable computer/host; not on-device Android inference |

## Google Gemini Native Provider (Milestone 4A)

### Official API Endpoints & Authentication
- **Default Base URL:** `https://generativelanguage.googleapis.com/v1beta`
- **Streaming Chat Endpoint:** `POST {baseUrl}/models/{model}:streamGenerateContent?alt=sse`
- **Model Discovery & Connection Test Endpoint:** `GET {baseUrl}/models?pageSize=100`
- **Authentication:** `x-goog-api-key: <user API key>` HTTP request header exclusively. Trayi intentionally avoids `?key=` URL query parameters so API keys never appear in URLs, redirect targets, or diagnostic strings.
- **Official Documentation References:**
  - [Gemini API Documentation](https://ai.google.dev/gemini-api/docs)
  - [Gemini API Reference (REST)](https://ai.google.dev/api)
  - [Generating Content (`streamGenerateContent`)](https://ai.google.dev/api/generate-content)
  - [Models (`models.list`)](https://ai.google.dev/api/models)
  - [Using Gemini API Keys (`x-goog-api-key`)](https://ai.google.dev/gemini-api/docs/api-key)

### Obtaining a User API Key
1. Sign in to [Google AI Studio](https://aistudio.google.com/apikey) and generate a Gemini API key under a Google Cloud / AI Studio API project.
2. In Trayi, open **Models**, locate the **Google Gemini** card, tap **Configure**, and paste your API key into the masked **API Key** field.
3. Tap **Save** (the key is encrypted immediately with Android Keystore AES-256-GCM and stored in `noBackupFilesDir`, never in Room SQLite).
4. Tap **Test** to verify HTTPS connectivity and automatically refresh available `generateContent` Gemini models into your local Room catalog.

### Request Mapping, Streaming & Error Handling
- **Roles & System Instructions:** `MessageRole.SYSTEM` messages and `GenerationConfig.systemPrompt` combine into Gemini's native `systemInstruction.parts[].text`. `MessageRole.USER` maps to `"user"` and `MessageRole.ASSISTANT` maps to `"model"`.
- **Generation Parameters:** Sends optional `generationConfig.temperature` and `generationConfig.maxOutputTokens` only when configured.
- **Streaming & Fallback:** Parses W3C SSE frames (`data: {...}` across arbitrary chunk boundaries and multi-line events), skips internal thinking parts (`"thought": true`) so only user-facing text streams into chat, extracts `usageMetadata` and `finishReason`, surfaces `promptFeedback.blockReason` / safety stops clearly, and supports non-streaming JSON object or JSON array fallback responses if an endpoint ignores `alt=sse`.
- **Cancellation & Manual Retry:** Stopping generation or switching conversations cancels the coroutine and calls OkHttp `Call.cancel()`, flushing any partial text to Room SQLite as `CANCELLED`. Mid-stream network/server failures preserve partial text as `FAILED` (**INCOMPLETE**) and never auto-retry billable requests.

### Supported Features & Current Limitations (Milestone 4A)
- **Supported:** Text multi-turn chat, system prompts, streaming SSE responses, non-streaming JSON fallback, token usage display, live `GET /models` discovery (filtering `generateContent`-capable `gemini*` models), custom model IDs, encrypted vault credential management, and non-secret custom headers.
- **Not Yet Implemented:** Multimodal image/file/audio attachments (`MessagePart.AttachmentRef` is rejected explicitly with `UnsupportedCapability` rather than silently dropped), tool/function calling, structured output schemas, and dedicated collapsible thought-summary rendering.

## OpenAI-Compatible API Assumptions & Limitations (Milestone 2)

- **Endpoint paths:** Appends `/chat/completions` for chat requests and `/models` for connection tests (avoiding duplication if already present).
- **Streaming & fallback:** Sends `stream: true` and `Accept: text/event-stream, application/json`. Handles incremental SSE `data: {...}` frames, `[DONE]` termination, and non-streaming `application/json` responses if a compatible gateway ignores `stream: true`.
- **Minimal compatible schema:** Sends only `model`, `stream`, `messages`, and optional `temperature`/`max_tokens` when set—avoiding vendor-specific optional fields (such as `stream_options`) that cause 400 errors on some OpenAI-compatible gateways.
- **Connection testing:** Probes `GET <baseUrl>/models`. If a compatible gateway returns `404` or `405` because `/models` is unimplemented, Trayi reports the HTTPS host as reachable and advises sending a test chat message.
- **No automatic retries on ambiguous failures:** Network drops, timeouts, or 5xx errors preserve any partial streamed text marked **INCOMPLETE** and surface a manual **Retry** button to prevent accidental duplicate API charges.

## Ollama on Android: Network Topologies (Scheduled for Milestone 5)

1. **Same Android device (`127.0.0.1`):** Only works if an Ollama server runs locally on the device (Trayi MVP does not embed on-device inference).
2. **Computer on Local Wi-Fi / LAN (`http://192.168.1.x:11434`):** Permitted under the explicit `OLLAMA` profile with an unencrypted-LAN warning.
3. **Remote Server:** Must use HTTPS behind authentication or an encrypted tunnel (WireGuard/Tailscale/reverse proxy). Never expose an unauthenticated Ollama port publicly.
