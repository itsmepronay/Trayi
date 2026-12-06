# Trayi Provider Integration Guide

## Billing & Subscription Distinction (Mandatory Disclosure)

Users supply their own API credentials and remain responsible for provider API billing, rate limits, and terms of service. Consumer web subscriptions (such as ChatGPT Plus/Pro, Claude Pro, or Google AI Pro / Google One AI plans) do **not** automatically include developer API access or API billing quota.

## Provider Implementation Matrix

| Provider | Code & Protocol Status | Automated Tests | Emulator UI | Live API / Physical Device QA |
| --- | --- | --- | --- | --- |
| Development Mock | **Active (`Developer Mode` only)** — Local simulated `Flow`; supports `/error ...` triggers | Verified (`DeveloperModeAndFeaturePolicyTest`) | Verified (`emulator-5554`, Dev Mode ON/OFF) | N/A (local mock only) |
| OpenAI-Compatible | **Active (Live HTTPS)** — `POST /chat/completions` (SSE + JSON fallback), bounded `GET /models` discovery, `Authorization: Bearer`, cross-host redirect checks | Verified via `MockWebServer` (`OpenAiCompatibleProviderTest`, `TrayiIntegrationTest`) | Card & selector verified | **Unverified live / physical device** |
| Google Gemini | **Active (Live HTTPS)** — `POST /models/{model}:streamGenerateContent?alt=sse` & `GET /models`, `x-goog-api-key` header (never `?key=`) | Verified via `MockWebServer` (`GeminiProviderTest`, `AttachmentProviderRoutingTest`) | Card verified | **Unverified live / physical device** |
| Anthropic Claude | **Active (Live HTTPS)** — `POST /v1/messages` (SSE + JSON fallback) & paginated `GET /v1/models`, `x-api-key` + `anthropic-version: 2023-06-01` | Verified via `MockWebServer` (`AnthropicClaudeProviderTest`, `AttachmentProviderRoutingTest`) | Card verified | **Unverified live / physical device** |
| OpenRouter | **Active (Live HTTPS)** — `POST /api/v1/chat/completions`, `GET /api/v1/models`, `GET /api/v1/auth/key`, `Authorization: Bearer` + `X-OpenRouter-Title: Trayi` | Verified via `MockWebServer` (`OpenRouterProviderTest`, `AttachmentProviderRoutingTest`) | Card verified | **Unverified live / physical device** |
| Ollama | **Active (Local / LAN / HTTPS Proxy)** — `POST /api/chat` (`application/x-ndjson`) & `GET /api/tags`, keyless by default (optional `Authorization: Bearer`) | Verified via `MockWebServer` (`OllamaProviderTest`, `AttachmentProviderRoutingTest`) | Card verified | **Unverified live / physical device** |
| OpenAI (Native) | **Active (Live HTTPS)** — `POST /v1/chat/completions` (`stream_options.include_usage`) & `GET /v1/models`, `Authorization: Bearer` + optional `OpenAI-Organization` / `OpenAI-Project`, reasoning adaptation | Verified via `MockWebServer` (`OpenAiProviderTest`, `AttachmentProviderRoutingTest`) | Card verified | **Unverified live / physical device** |

> For full manual device-testing procedures and sign-off status, see [`TESTING_CHECKLIST.md`](../TESTING_CHECKLIST.md).

## Attachment Capability Matrix (`AttachmentCapabilityResolver`)

| Provider | Extracted Text (Docs/Code/CSV/Text PDF) | Native Images (Vision Models) | Native PDF | Native Audio | Native Video / Visual Keyframes |
| --- | --- | --- | --- | --- | --- |
| **OpenAI (Native)** | Supported | Supported (vision models) | Supported (`file` payload, `<= 10 MB`) | WAV / MP3 (`input_audio`, audio models) | Video keyframes on vision models (native video unsupported) |
| **Google Gemini** | Supported | Supported (`inlineData`) | Supported (`inlineData`, `<= 10 MB`) | Supported (`inlineData`, `<= 12 MB`) | Native video (`inlineData`, `<= 12 MB`) or sampled keyframes |
| **Anthropic Claude** | Supported | Supported (image blocks) | Supported (`document` PDF block, `<= 10 MB`) | Unsupported (rejected cleanly) | Video keyframes on vision models (native video unsupported) |
| **OpenRouter** | Supported | Supported when `input_modalities` includes `"image"` | Supported when model `supportsPdfInput` (`<= 10 MB`) | WAV / MP3 when model `supportsAudioInput` | Video keyframes on vision models (native video unsupported) |
| **Ollama** | Supported | Supported on vision models (e.g., `llava`, `gemma3`) | Falls back to extracted text or rendered page images on vision models | Unsupported (rejected cleanly) | Video/scanned-PDF frames on vision models (native video unsupported) |
| **OpenAI-Compatible** | Supported | Supported only if model explicitly enables vision (`false` by default) | Falls back to extracted text or rendered page images if vision enabled | Unsupported unless model explicitly flags WAV/MP3 | Video keyframes if vision enabled (native video unsupported) |
| **Development Mock** | Simulated local inspection summary (Developer Mode ON only) | Simulated local inspection | Simulated local inspection | Simulated local inspection | Simulated local inspection |

## OpenAI Native Provider (Milestone 6A)

### Official API Endpoints, Authentication & Optional Organization / Project Headers
- **Default Base URL:** `https://api.openai.com/v1` (normalizes `https://api.openai.com`, `/v1`, `/v1/chat/completions`, or `/v1/models` cleanly without duplicating segments)
- **Streaming Chat Endpoint:** `POST {baseUrl}/chat/completions` (default: `https://api.openai.com/v1/chat/completions`) using OpenAI's official Chat Completions API with `stream: true` and `stream_options: {"include_usage": true}`
- **Model Discovery & Connection Test Endpoint:** `GET {baseUrl}/models` (default: `https://api.openai.com/v1/models`) — read-only check that verifies API key + optional organization/project access with zero generation charges and returns chat-eligible models available to the user's account
- **Authentication:** `Authorization: Bearer <user API key>` retrieved exclusively from `EncryptedCredentialVault` (zeroing `CharArray` credentials immediately after header construction)
- **Optional Non-Secret Routing Headers:** Supports optional `OpenAI-Organization` (e.g., `org-...`) and `OpenAI-Project` (e.g., `proj_...`) headers entered in the non-secret custom headers field. Because these are routing/scoping identifiers rather than secrets, they are validated and stored cleanly alongside other non-secret profile metadata (never leaking API keys).
- **Official Documentation References:**
  - [OpenAI API Keys](https://platform.openai.com/api-keys)
  - [OpenAI Chat Completions API](https://platform.openai.com/docs/api-reference/chat)
  - [OpenAI Models API (`GET /v1/models`)](https://platform.openai.com/docs/api-reference/models/list)

### Obtaining a User API Key & Billing Distinction
1. Create an OpenAI API key (`sk-proj-...`) in the **OpenAI Platform** (`https://platform.openai.com/api-keys`) with API billing credits enabled. **OpenAI API usage is billed separately from consumer ChatGPT Plus, Team, or Pro web subscriptions.**
2. In Trayi, open **Models**, locate the **OpenAI** card (`LIVE READY`), tap **Configure**, and paste your OpenAI API key into the masked **API Key** field. Optionally add `OpenAI-Organization: org-...` or `OpenAI-Project: proj_...` in the non-secret custom headers field.
3. Tap **Validate & Save Profile** (your API key is encrypted immediately with Android Keystore AES-256-GCM into `noBackupFilesDir`, never stored in Room SQLite).
4. Tap **Test Connection** to verify your key (and optional org/project headers) via `GET /v1/models` and load your account's chat-eligible models into Room SQLite, or tap **Refresh Models** at any time. If live discovery fails offline or during a transient outage, previously cached OpenAI models remain selectable and a sanitized error message is displayed.

### Model Discovery, Reasoning-Model Compatibility & Error Handling
- **Non-Brittle Model Discovery:** Calls `GET /v1/models` and excludes models that are clearly non-chat endpoints (embeddings, `dall-e` / `gpt-image` / `chatgpt-image`, `sora`, `whisper` / `tts` / `transcribe` / `audio-preview`, `realtime`, `moderation`, legacy `babbage` / `davinci` / `-instruct` completions) while preserving current, future, and fine-tuned (`ft:...`) chat models sorted newest-first. Because `GET /v1/models` does not return context window sizes or multimodal/tool flags, Trayi does not fabricate those capabilities.
- **Reasoning-Model Parameter Adaptation:** Uses `max_completion_tokens` when `maxOutputTokens` is configured (supported by both modern GPT and reasoning models). For reasoning model families (`o1*`, `o3*`, `o4*`, and `gpt-5*` excluding `gpt-5-chat*`), omits unsupported `temperature` and maps system prompts to OpenAI's `"developer"` role (or `"user"` for legacy `o1-mini` / `o1-preview` models), while keeping `"system"` and optional `temperature` for standard GPT chat models.
- **Accurate Streaming Usage & Fallback:** Requests `stream_options: {"include_usage": true}` and reads OpenAI's trailing usage-only SSE chunk (`choices: []` with `usage`), keeping `TokenUsage` null whenever omitted (never fabricating counts). Also supports non-streaming `application/json` fallback, SSE `refusal` text fallback, mid-stream HTTP 200 error payloads, premature EOF recovery (`INCOMPLETE`), and prompt `Call.cancel()` cancellation.
- **Normalized Errors:** Maps HTTP `400`, `401`, `402`, `403`, `404` (`model_not_found`), `408`, `429` (distinguishing `rate_limit_exceeded` + `Retry-After` from `insufficient_quota` -> `InsufficientCredits`), `504`, `5xx`, timeouts, and network failures with both pattern-based and active-key redaction.

### Supported Features & Current Limitations
- **Supported:** Multi-turn text chat over official `POST /v1/chat/completions`, system/developer prompts, reasoning-model parameter compatibility, live `GET /v1/models` chat discovery with offline cached-model preservation, SSE streaming with accurate provider-reported token usage, non-streaming JSON fallback, optional `OpenAI-Organization` and `OpenAI-Project` headers, attachment routing (extracted text, vision images, native PDF, WAV/MP3 `input_audio` on audio models, video keyframes on vision models; bounded up to `18 MB` multimodal payloads), prompt `Call.cancel()` cancellation, and Keystore-encrypted credential storage.
- **Not Yet Implemented:** OpenAI Responses API (`/v1/responses`), native binary video uploads (`ProviderError.UnsupportedCapability` is thrown cleanly), tool/function calling, structured output schemas, and collapsible reasoning summaries.

## OpenRouter Native Provider (Milestone 4C)

### Official API Endpoints, Authentication & Optional Attribution Headers
- **Default Base URL:** `https://openrouter.ai/api/v1` (normalizes `https://openrouter.ai`, `/api/v1`, or `/api/v1/chat/completions` cleanly without duplicating segments)
- **Streaming Chat Endpoint:** `POST {baseUrl}/chat/completions` (default: `https://openrouter.ai/api/v1/chat/completions`)
- **Model Discovery Endpoint:** `GET {baseUrl}/models` (default: `https://openrouter.ai/api/v1/models`)
- **Connection / Key Verification Endpoint:** `GET {baseUrl}/auth/key` (default: `https://openrouter.ai/api/v1/auth/key`) — read-only key validation that verifies the user's Bearer key with zero generation charges (unlike `GET /api/v1/models`, which is publicly readable).
- **Authentication:** `Authorization: Bearer <user API key>` HTTP request header (`sk-or-v1-...` keys), zeroing `CharArray` credentials immediately after header construction.
- **Attribution Headers:** Sends `X-OpenRouter-Title: Trayi` by default. Intentionally omits `HTTP-Referer` unless explicitly provided by the user via validated non-secret custom headers (Trayi never fabricates an unowned URL).
- **Official Documentation References:**
  - [OpenRouter API Overview & Headers](https://openrouter.ai/docs/api-reference/overview)
  - [OpenRouter Chat Completion (`POST /api/v1/chat/completions`)](https://openrouter.ai/docs/api-reference/chat-completion)
  - [OpenRouter List Models (`GET /api/v1/models`)](https://openrouter.ai/docs/api-reference/list-models)
  - [OpenRouter Streaming (SSE)](https://openrouter.ai/docs/api-reference/streaming)
  - [OpenRouter Errors & Debugging](https://openrouter.ai/docs/api-reference/errors-and-debugging)

### Obtaining a User API Key & Billing Distinction
1. Create an API key in your **OpenRouter** account (`https://openrouter.ai/keys`). OpenRouter usage and per-model pricing are billed through your OpenRouter account credits (some `:free` models may still have rate limits or account conditions), separately from consumer AI web subscriptions such as ChatGPT Plus, Claude Pro, or Google AI plans.
2. In Trayi, open **Models**, locate the **OpenRouter** card (`LIVE READY`), tap **Configure**, and paste your OpenRouter API key (`sk-or-v1-...`) into the masked **API Key** field. Optionally add `HTTP-Referer: https://your-site.example` in the non-secret custom headers field.
3. Tap **Validate & Save Profile** (key is encrypted immediately via Android Keystore AES-256-GCM into `noBackupFilesDir`, never stored in Room SQLite).
4. Tap **Test Connection** to verify your key via `GET /api/v1/auth/key` and refresh live models via `GET /api/v1/models`, or tap **Refresh Models** at any time. If live model discovery fails offline or during an upstream outage, previously cached Room models remain selectable and a sanitized message is shown.

### Model Discovery, Streaming & Error Handling
- **Live Model Catalog:** Preserves exact OpenRouter model IDs (e.g., `anthropic/claude-3.5-sonnet`, `openai/gpt-4o-mini`, `openrouter/auto`), maps `name`, `context_length` (falling back to `top_provider.context_length`), formats prompt/completion per-million-token pricing into the model description when present, and sets `supportsVision = true` only when `architecture.input_modalities` includes `"image"` and `supportsToolCalling = true` only when `supported_parameters` includes `"tools"`.
- **SSE Streaming & Mid-Stream Errors:** Parses OpenAI-style SSE streams across arbitrary chunk boundaries and multiline `data:` frames, ignores OpenRouter keepalive comments (such as `: OPENROUTER PROCESSING`), handles `data: [DONE]` and non-streaming JSON fallback, keeps `TokenUsage` null when OpenRouter omits usage (never fabricating token counts), and detects HTTP 200 mid-stream error payloads (`error`, `choices[].error`, `error_type` / `metadata.error_type`, and `choices[].finish_reason == "error"`).
- **Cancellation, Incomplete Output & Retry Safety:** Tapping **Stop** or switching conversations cancels the coroutine and calls OkHttp `Call.cancel()`, flushing any partial text as `CANCELLED`. Premature EOF or mid-stream errors preserve partial text as `FAILED` (**INCOMPLETE**) and never auto-retry potentially billable requests.
- **Normalized Errors:** Handles HTTP `400`, `401`, `402` (insufficient OpenRouter credits), `403`, `404` (unsupported/unavailable model or route), `408` (timeout), `429` (rate limit + `Retry-After`), `502` (upstream provider error), `503` (no eligible provider available), timeouts, and network failures with full secret redaction.

### Supported Features & Current Limitations
- **Supported:** Multi-turn text chat, system prompts, exact OpenRouter model routing, SSE streaming with keepalive comment handling, mid-stream HTTP 200 error handling, non-streaming JSON fallback, provider-returned token usage display, live `GET /api/v1/models` discovery, offline cached-model preservation, read-only `GET /api/v1/auth/key` verification, attachment routing driven by OpenRouter model capability metadata (extracted text, vision images, native PDF, WAV/MP3 audio, video keyframes), encrypted Keystore vault credentials, and optional validated non-secret attribution headers (`HTTP-Referer`, `X-OpenRouter-Title`).
- **Not Yet Implemented:** Native binary video uploads (`ProviderError.UnsupportedCapability`), tool/function calling, provider-routing preference UI (`provider.order` / `provider.allow_fallbacks`), and reasoning/thinking collapsible display.

## Anthropic Claude Native Provider (Milestone 4B)

### Official API Endpoints, Authentication & Versioning
- **Default Base URL:** `https://api.anthropic.com` (also normalizes `https://api.anthropic.com/v1` cleanly without duplicating `/v1`)
- **Streaming Chat Endpoint:** `POST {baseUrl}/v1/messages`
- **Model Discovery & Connection Test Endpoint:** `GET {baseUrl}/v1/models` (paginated with `limit=100` and `after_id=<last_id>`, capped safely with cursor-loop protection)
- **Authentication:** `x-api-key: <user API key>` HTTP request header exclusively. Trayi **never** sends both `x-api-key` and `Authorization: Bearer` in the same request.
- **Version Header:** `anthropic-version: 2023-06-01` (stable documented version supporting `max_tokens`, top-level `system`, `temperature`, native SSE streaming, and `GET /v1/models`). Trayi does not send experimental `anthropic-beta` headers.
- **Official Documentation References:**
  - [Anthropic API Overview & Versioning](https://platform.claude.com/docs/en/api/overview)
  - [Messages API (`POST /v1/messages`)](https://platform.claude.com/docs/en/api/messages)
  - [Streaming Messages (SSE)](https://platform.claude.com/docs/en/build-with-claude/streaming)
  - [Models API (`GET /v1/models`)](https://platform.claude.com/docs/en/api/models/list)
  - [Managing API Keys](https://platform.claude.com/docs/en/manage-claude/api-keys)

### Obtaining a User API Key & Billing Distinction
1. Create an API key in the **Anthropic Console** (see [Managing API Keys](https://platform.claude.com/docs/en/manage-claude/api-keys)) with API billing credits enabled. **Anthropic API usage is billed separately from consumer Claude Pro, Max, Team, or Enterprise web subscriptions.**
2. In Trayi, open **Models**, locate the **Anthropic Claude** card, tap **Configure**, and paste your API key into the masked **API Key** field.
3. Tap **Save** (encrypted immediately with Android Keystore AES-256-GCM into `noBackupFilesDir`, never stored in Room SQLite).
4. Tap **Test** to verify HTTPS reachability and automatically populate your account's live Claude models from `GET /v1/models` into Room SQLite, or tap **Refresh Models** at any time. If a live refresh fails offline or during a transient outage, previously cached Claude models remain selectable and a sanitized error is shown.

### Request Mapping, Streaming & Error Handling
- **System Prompt & Roles:** `GenerationConfig.systemPrompt` and `MessageRole.SYSTEM` messages map to Anthropic's top-level `system` field. `MessageRole.USER` maps to `"user"` and completed `MessageRole.ASSISTANT` messages map to `"assistant"`. Consecutive same-role turns are merged with `\n\n` without discarding content, and if conversation history starts with an assistant turn a neutral `[Prior conversation context]` user anchor is prepended to satisfy Anthropic's alternating-turn requirement.
- **Required `max_tokens` & Optional `temperature`:** Every request includes `max_tokens` (using `GenerationConfig.maxOutputTokens` when set, otherwise defaulting to `4096`, clamped `1..64000`). Optional `temperature` is sent only when configured and clamped to `0.0..1.0`.
- **Native Anthropic SSE Parser & Fallback:** Parses `message_start` (input/output usage), `content_block_start`, `content_block_delta` (emitting only visible `text_delta` content; ignoring `thinking_delta`, `signature_delta`, `input_json_delta`, and unknown future event types), `content_block_stop`, `message_delta` (`stop_reason` and cumulative `output_tokens`), `message_stop` (required valid terminal event), `ping`, and mid-stream `error` events across arbitrary chunk boundaries. Also supports non-streaming `application/json` responses as a fallback.
- **Cancellation, Incomplete Output & Retry Safety:** Tapping **Stop** or switching conversations cancels the coroutine and calls OkHttp `Call.cancel()`, flushing any partial text to Room SQLite as `CANCELLED`. Premature EOF before `message_stop` or mid-stream network/server errors preserve partial text as `FAILED` (**INCOMPLETE**) and never auto-retry potentially billable requests.
- **Normalized Errors:** Handles HTTP `400` (`invalid_request_error`, credit balance, invalid model), `401` (`authentication_error`), `402` (`billing_error`), `403` (`permission_error`), `404` (`not_found_error`), `413` (`request_too_large`), `429` (`rate_limit_error` + `Retry-After`), `500` (`api_error`), `529` (`overloaded_error`), timeouts, and network failures with full secret redaction.

### Supported Features & Current Limitations
- **Supported:** Multi-turn text chat, top-level system prompts, native SSE streaming, non-streaming JSON fallback, input/output/total token usage display, paginated live `GET /v1/models` discovery, offline cached-model preservation, custom model IDs, attachment routing (extracted text, native images, native PDF blocks, video keyframes on vision models), encrypted Keystore vault credentials, and validated non-secret custom headers.
- **Not Yet Implemented:** Native audio/video file uploads (`ProviderError.UnsupportedCapability`), tool/function calling, prompt caching controls, batch APIs, and collapsible extended-thinking display.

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

### Supported Features & Current Limitations
- **Supported:** Text multi-turn chat, system prompts, streaming SSE responses, non-streaming JSON fallback, token usage display, live `GET /models` discovery (filtering `generateContent`-capable `gemini*` models), custom model IDs, full multimodal `inlineData` attachment routing (images, native PDF, audio, video, plus extracted text), encrypted vault credential management, and non-secret custom headers.
- **Not Yet Implemented:** Gemini File API resumable uploads beyond the `10 MB` PDF / `12 MB` media / `18 MB` payload limits, tool/function calling, structured output schemas, and dedicated collapsible thought-summary rendering.

## OpenAI-Compatible API Assumptions & Limitations (Milestone 2)

- **Endpoint paths:** Appends `/chat/completions` for chat requests and `/models` for connection tests (avoiding duplication if already present).
- **Streaming & fallback:** Sends `stream: true` and `Accept: text/event-stream, application/json`. Handles incremental SSE `data: {...}` frames, `[DONE]` termination, and non-streaming `application/json` responses if a compatible gateway ignores `stream: true`.
- **Minimal compatible schema:** Sends only `model`, `stream`, `messages`, and optional `temperature`/`max_tokens` when set—avoiding vendor-specific optional fields (such as `stream_options`) that cause 400 errors on some OpenAI-compatible gateways.
- **Connection testing:** Probes `GET <baseUrl>/models`. If a compatible gateway returns `404` or `405` because `/models` is unimplemented, Trayi reports the HTTPS host as reachable and advises sending a test chat message.
- **No automatic retries on ambiguous failures:** Network drops, timeouts, or 5xx errors preserve any partial streamed text marked **INCOMPLETE** and surface a manual **Retry** button to prevent accidental duplicate API charges.

## Ollama Native Provider (Milestone 5)

### Official API Endpoints & Protocol
- **Default Base URL:** `http://127.0.0.1:11434` (normalizes trailing `/api`, `/api/chat`, `/api/tags`, or `/api/version` without mangling custom reverse-proxy path prefixes such as `https://host.example.com/ollama`).
- **Streaming Chat Endpoint:** `POST {apiRoot}/api/chat` using Ollama's native `application/x-ndjson` stream (dedicated NDJSON parser—not SSE). Sends `model`, `stream: true`, `messages`, and `options` (`temperature`, `num_predict`) only when configured.
- **Model Discovery & Connection Test Endpoint:** `GET {apiRoot}/api/tags` — lightweight, read-only check that verifies Ollama reachability with zero generation cost and lists installed local models preserving exact tags (e.g., `llama3.2:latest`, `qwen2.5-coder:7b-instruct-q4_K_M`) alongside parameter size, quantization, format, and disk size metadata.
- **Authentication:** Local Ollama does **not** require an API key. If you put Ollama behind an authenticated HTTPS reverse proxy (e.g., Nginx, Caddy, Cloudflare Access, Tailscale Serve), you can optionally store a Bearer token in Trayi's Keystore-encrypted vault (`Authorization: Bearer <token>`). Avoid sending Bearer tokens over unencrypted `http://`.
- **Official Documentation Reference:** [Ollama API Documentation](https://docs.ollama.com/api)

### Android Network Topologies (Why `localhost` Differs on Android)
Trayi does **not** bundle on-device Android model weights; it connects to an Ollama server running on your computer or another reachable host.
1. **Android Emulator (`http://10.0.2.2:11434`):** Inside the Android Emulator, `127.0.0.1` / `localhost` refers to the emulator itself—not your host PC. Use `http://10.0.2.2:11434` to reach Ollama running on your development machine (permitted by Trayi's scoped `network_security_config.xml`).
2. **Physical Android Device via USB (`http://127.0.0.1:11434` + `adb reverse`):** Run `adb reverse tcp:11434 tcp:11434` while connected via USB; Trayi can then connect directly to `http://127.0.0.1:11434` without exposing Ollama on your Wi-Fi LAN.
3. **Physical Android Device over Wi-Fi / LAN (`http://<host>.local:11434`):** Start Ollama bound to your LAN interface (`OLLAMA_HOST=0.0.0.0:11434` on a trusted private network) and connect via your computer's mDNS `.local` hostname (permitted by `network_security_config.xml`).
   - **Android Cleartext Limitation for Arbitrary LAN IPs:** Android 9+ blocks cleartext HTTP globally unless listed in `network_security_config.xml`, and Android's XML format does not support CIDR subnets like `192.168.0.0/16`. To preserve global cleartext protection, Trayi only permits cleartext HTTP for `localhost`, `127.0.0.1`, `::1`, `10.0.2.2`, and `*.local`. For arbitrary LAN IP addresses or remote access, use an **HTTPS reverse proxy / Tailscale Serve** (recommended), a `.local` hostname, or `adb reverse`.
4. **Remote / Tailnet / Reverse Proxy (`https://...` — Recommended):** Terminate TLS in front of Ollama with authentication (e.g., Tailscale Serve, WireGuard + Caddy/Nginx) and configure the `https://` URL plus optional Bearer token in Trayi. **Never expose an unauthenticated Ollama port to the public internet.**

### Startup Behavior, Streaming & Current Limitations
- **Zero Unsolicited Startup Network Probes:** Because Ollama requires no API key, Trayi deliberately does not probe Ollama automatically during app startup (avoiding 20-second hangs when your phone is away from home). Tap **Test Connection** or **Refresh Models** when connected to load installed models via `GET /api/tags`. If refresh fails offline, previously cached Room models remain selectable.
- **No Fabricated Capabilities or Usage:** `GET /api/tags` does not return verified vision, tool-calling, or context-window limits, so Trayi sets `supportsVision = false`, `supportsToolCalling = false`, and `contextWindowTokens = null` unless explicitly known (`isKnownVisionModel`). Token usage is populated only from real `prompt_eval_count` / `eval_count` fields on the final `done: true` NDJSON frame.
- **Attachments & Deferred Scope:** Extracted text attachments are supported across all Ollama models, and base64 images (including scanned-PDF page renders and video keyframes) are supported on vision-capable Ollama models; native PDF, audio, and video payloads are rejected cleanly (`ProviderError.UnsupportedCapability`). Model pulling/downloading/deleting from Trayi, tool calling, and on-device Android model execution remain unimplemented.
