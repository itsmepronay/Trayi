# Trayi QA & Testing Matrix

This checklist clearly separates **automated verification** (JUnit / MockWebServer / Room / Robolectric), **emulator UI verification**, and **real-device + live-API QA**. Never mark a live provider or hardware test as passing unless it was actually executed.

---

## 1. Automated Test Baseline (Verified Local CI)

| Suite / Command | Scope | Current Status |
| --- | --- | --- |
| `./gradlew :app:testDebugUnitTest --rerun-tasks` | 23 test files, 179 tests: HTTP adapters (OpenAI, Gemini, Claude, OpenRouter, Ollama, OpenAI-Compatible), `EndpointValidator`, `EncryptedCredentialVault`, Room v1→v2 migration & cascade/zero-secret constraints, attachment pipeline & routing, Developer Mode policy, bottom nav alignment, `UiModernizationTest` | **PASS (179/179, 0 skipped)** *(Mocked HTTP / JVM cipher / Robolectric)* |
| `./gradlew :app:assembleDebug` | Debug APK compilation | **PASS** |
| `./gradlew :app:lintDebug` | Android static analysis | **PASS (0 errors)** |
| `./gradlew :app:assembleRelease` | Release packaging & signing | **FAIL** *(Blocked by missing keystore & R8 setup)* |

---

## 2. Live Provider & Device QA Matrix (`NOT RUN` on Physical Hardware)

> **Rule:** Automated `MockWebServer` tests do **not** satisfy live-API verification. Execute each row on a physical Android device (API 29–36) with real credentials / running Ollama server.

| Provider | Setup & Config | Model Refresh (`/models` or `/tags`) | Streaming Chat | Cancel (`Stop`) | Error Recovery & Key Redaction | Restart Persistence | Supported Attachments | Unsupported Attachment Rejection | Live Result |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| **OpenAI (Native)** | [ ] Key + org/project headers | [ ] `GET /v1/models` excludes non-chat | [ ] SSE + usage tokens | [ ] Marks `STOPPED` | [ ] Bad key / 429 safe banner | [ ] Thread + key survive kill | [ ] Image, PDF, WAV/MP3 (`gpt-4o*audio*`) | [ ] Video rejected cleanly | **NOT RUN** |
| **Google Gemini** | [ ] AI Studio `x-goog-api-key` | [ ] `GET /v1beta/models` | [ ] SSE + `usageMetadata` | [ ] Marks `STOPPED` | [ ] Bad key / Airplane mode keeps cache | [ ] Thread + key survive kill | [ ] Image, PDF, Audio, Video `inlineData` | [ ] >12 MB media rejected cleanly | **NOT RUN** |
| **Anthropic Claude** | [ ] Console `x-api-key` | [ ] Paginated `GET /v1/models` | [ ] Anthropic SSE + tokens | [ ] Marks `STOPPED` | [ ] Bad key / 429 safe banner | [ ] Thread + key survive kill | [ ] Image, Native PDF | [ ] Audio rejected cleanly | **NOT RUN** |
| **OpenRouter** | [ ] Key + optional `HTTP-Referer` | [ ] Full catalog + upstream/free filters | [ ] SSE + keepalive ignored | [ ] Marks `STOPPED` | [ ] 429 free-tier + key redacted | [ ] 300+ cached models & key survive | [ ] Image, PDF, WAV/MP3 (if flagged) | [ ] Text-only model blocks image | **NOT RUN** *(Post-fix)* |
| **Ollama (Local/LAN)** | [ ] `adb reverse` / `.local` / HTTPS proxy | [ ] `GET /api/tags` exact tags | [ ] NDJSON stream + eval counts | [ ] Marks `STOPPED` | [ ] Offline server keeps cache, no startup hang | [ ] Thread + tags survive kill | [ ] Vision model (`llava`/`gemma3`) image | [ ] Text model blocks image; raw LAN HTTP blocked by NSC | **NOT RUN** *(Post-attachments)* |
| **OpenAI-Compatible** | [ ] Custom HTTPS (e.g., Groq) | [ ] Lists all valid models (e.g., Groq 11) | [ ] SSE streaming | [ ] Marks `STOPPED` | [ ] 404 fallback / bad key safe msg | [ ] Multi-profile isolation survives | [ ] Extracted text (CSV/DOCX/code) | [ ] Vision blocked unless enabled | **NOT RUN** |
| **Development Mock** | [ ] Settings → Developer Mode ON | [ ] `mock/trayi-fast` & `trayi-code` | [ ] Simulated tokens | [ ] Marks `STOPPED` | [ ] `/error rate_limit` banner & retry | [ ] Hidden immediately when Dev Mode OFF | [ ] Mock attachment summary | [ ] Blocked when Dev Mode OFF | **Automated PASS / Live Device NOT RUN** |

---

## 3. Cross-Cutting Device, Accessibility & UX Checklist

### Navigation, Layout & Themes
- [ ] **Emulator UI Check (`emulator-5554`, `720x1280`):** Inspected `Chat`, `Conversations`, `Models` (`Providers` + `Select Model`), and `Settings` layouts via `studio_ui_state` *(verified layout bounds; physical hardware pending)*.
- [ ] Light theme, Dark theme, and System theme switching across all 4 tabs and modal sheets.
- [ ] Tablet / Landscape split-screen (`>= 600.dp`) verifies `NavigationRail` without clipping or double-insets.
- [ ] Accessibility font scale (`1.3x` / `1.6x`) verifies no overlapping text or clipped navigation labels.
- [ ] TalkBack screen-reader walkthrough across Chat bubbles, copy buttons, model selector, composer, and Provider cards.
- [ ] Software IME keyboard behavior: composer remains visible above keyboard on Chat; `ProviderConfigSheet` Save button remains reachable with keyboard open.

### Attachments, Storage & Lifecycle
- [ ] SAF picker (`OpenMultipleDocuments`) tested with real Android files: camera HEIC/JPEG, text PDF, scanned PDF, DOCX, XLSX, PPTX, CSV, Kotlin source, MP3/WAV, MP4.
- [ ] Executable disguise test: `.exe` / `.so` renamed to `.txt` or `.pdf` is rejected cleanly via magic bytes.
- [ ] Interrupted stream recovery: force-kill app mid-stream (>400 ms), relaunch, verify partial message is labeled `INCOMPLETE` and Retry works without duplicating user message.
- [ ] Secret-free export (`Settings → Export`) confirmed free of API keys; `Clear All` deletes conversations and attachment files on disk.
- [ ] **Database Inspector check:** Confirm `trayi_local.db` `provider_profiles` contains only `credential_key_alias` and never raw keys or masked previews.
