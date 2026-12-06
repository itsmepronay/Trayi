# Trayi Development & Android Studio Handoff Guide

## 1. Opening in Android Studio

1. Clone this repository.
2. Open the root folder in **Android Studio** (Meerkat / Narwhal / Panda or newer with **JDK 25**, `gradle/gradle-daemon-jvm.properties`, and Android SDK 36).
3. Wait for Gradle sync to complete (`settings.gradle.kts`, `gradle/libs.versions.toml`, `app/build.gradle.kts`).
4. Select an Android emulator or physical Android device (API 24+) and run the `app` configuration.

## 2. Verification Commands

```bash
# Run JVM unit, Room persistence/migration, and Robolectric Compose UI tests (no emulator required)
./gradlew :app:testDebugUnitTest

# Assemble debug APK
./gradlew :app:assembleDebug

# Run Android Lint static analysis
./gradlew :app:lintDebug
```

> The repository includes the POSIX `./gradlew` script (used on Linux, macOS, WSL, Git Bash, and GitHub Actions CI). `gradlew.bat` is not currently committed; on Windows without WSL/Git Bash, run Gradle tasks directly from Android Studio.

## 2A. Developer Mode & Feature Rollout Policy

Every new experimental, mock, or diagnostic capability in Trayi must be implemented behind **Developer Mode**, verified during development, and promoted to `GENERAL_AVAILABILITY` only after passing acceptance criteria.

### Using Developer Mode in the App
- **Default state:** **OFF** (`false`) on fresh installs. Standard users see clean `"Trayi"` branding and only generally available (GA) providers.
- **How to toggle:** Open **Settings → Developer Mode** (*"Show experimental features, mock providers, and developer testing tools."*). Selection persists synchronously in `trayi_developer_preferences` across restarts.
- **Safe transitions:**
  - **OFF → ON:** Reveals local dev features without switching the active provider/model or making unsolicited network requests.
  - **ON → OFF:** Immediately hides dev UI and stops any active mock generation while preserving all conversation history, configured providers, models, and encrypted Keystore API keys. If a mock model was selected, Trayi **never** silently switches to a live/paid provider; instead it blocks sends cleanly and displays a **"Choose Model"** recovery banner.

### Inventory of Currently Gated Dev-Only Features
| `DeveloperFeature` | Default Status | What It Gates |
| --- | --- | --- |
| `DEVELOPMENT_MOCK_PROVIDER` | `DEVELOPMENT_ONLY` | `Development Mock (Local)` (`profile_dev_mock`), `Trayi Mock Fast` (`mock/trayi-fast`), `Trayi Mock Coder` (`mock/trayi-code`), and execution in `ProviderRegistry` / `TrayiViewModel`. |
| `MOCK_ERROR_TRIGGERS` | `DEVELOPMENT_ONLY` | `/error rate_limit` empty-state starter chip and `/error auth`, `/error rate_limit`, `/error billing`, `/error network`, `/error timeout`, `/error ollama`, `/error malformed` commands in `DevelopmentMockProvider`. |
| `DEV_DIAGNOSTIC_UI` | `DEVELOPMENT_ONLY` | `DEV MOCK` badges, `dev_mock_banner`, ` (Dev Preview)` title suffix, `mock/*` conversation pills, and internal milestone labels in Settings / Models. |

### Adding and Promoting a New Feature
1. **Register in [`FeaturePolicy.kt`](../app/src/main/java/com/onlinesimpletools/trayi/core/features/FeaturePolicy.kt):** Add a `DeveloperFeature` enum entry with `defaultStatus = FeatureReleaseStatus.EXPERIMENTAL`.
2. **Gate both UI and execution:** Check `uiState.isFeatureAvailable(DeveloperFeature.YOUR_FEATURE)` in Compose UI and `featurePolicy.isAvailable(DeveloperFeature.YOUR_FEATURE)` in `TrayiViewModel`, repositories, or providers.
3. **Test both states:** Add unit/Robolectric UI tests verifying hidden/blocked behavior when Developer Mode is **OFF**, functional behavior when **ON**, and safe ON → OFF transition behavior.
4. **Promote intentionally:** Only after acceptance criteria pass, update the feature's `defaultStatus` to `FeatureReleaseStatus.GENERAL_AVAILABILITY`.
5. **Release-build consideration:** Runtime feature gating prevents exposure and execution when OFF, but does not remove unreachable Kotlin bytecode from release APKs unless placed in `src/debug/` or stripped by R8.

## 3. Manual Verification: Local Persistence Across App Restarts (Android Studio)

1. Launch **Trayi** on an Android emulator or physical device.
2. In **Chat**, create a new conversation and send two prompts (using a configured live provider, or enable **Settings → Developer Mode** first if testing locally with **Development Mock**).
3. Rename the conversation in the **Conversations** tab and verify its updated title appears at the top of the list.
4. In **Settings**, switch the theme (for example, to **Dark**).
5. In **Models**, tap **Add Provider**, save a custom **OpenAI-Compatible** profile with a custom base URL, model ID, non-secret custom header (e.g., `X-Team: mobile`), and an API key.
6. **Force-stop the app** (via Android Studio **Stop** button or Android App Info → **Force stop**) and relaunch Trayi:
   - Verify the **Dark** theme preference persisted immediately on launch.
   - Verify all conversations, renamed titles, and message histories survived in exact order.
   - Verify the custom provider profile, custom header, and vault-backed masked key status survived without re-entering the API key.
7. **Interrupted stream recovery check:** Start a long response, force-kill the app mid-stream (after >400 ms so a checkpoint has written), and relaunch:
   - Verify the partial assistant message is labeled `INCOMPLETE` (never `COMPLETED`) and offers retry without duplicating the user prompt.
8. **Database Inspector security check (Android Studio App Inspection):**
   - Open **App Inspection → Database Inspector** and inspect `trayi_local.db`.
   - Confirm `provider_profiles` contains only `credential_key_alias` and non-secret metadata—never your raw API key or masked preview.
9. **Deletion check:** Delete a conversation and confirm its messages disappear from `messages`; delete the custom provider profile and confirm its catalog rows and unshared vault credential are removed.

## 4. Manual Testing With Your Own API Key (Emulator or Physical Android Device)

1. Launch **Trayi** on an Android emulator (with internet access) or physical Android device.
2. Open the **Models** tab.
3. Locate **OpenAI-Compatible (Custom HTTPS)** (badged `LIVE READY`) and tap **Configure** (or tap **Add Provider** and choose `OpenAI-Compatible`).
4. Enter:
   - **Display name:** e.g., `My OpenAI-Compatible Gateway`
   - **Base URL:** your HTTPS base URL ending in `/v1` (for example, `https://api.openai.com/v1` or another HTTPS OpenAI-compatible provider URL)
   - **Default model ID:** a model supported by your account/gateway (for example, `gpt-4o-mini`)
   - **API key:** paste your own provider API key (masked by default; encrypted immediately into Android Keystore AES-256-GCM inside `noBackupFilesDir`)
5. Tap **Validate & Save Profile**.
6. Tap **Test Connection** on the saved card to verify live HTTPS reachability and authentication latency.
7. Tap **Use in Chat**, switch to the **Chat** tab, verify the header pill shows your configured model, and send a prompt.
8. Verify:
   - Assistant tokens stream progressively.
   - Tapping **Stop** mid-stream cancels the underlying HTTP call and labels the partial message `STOPPED`.
   - Tapping **Remove Key** deletes the persisted ciphertext from disk and updates the profile immediately.

## 4B. Manual Testing Anthropic Claude With Your Own API Key (Android Studio)

1. Generate an Anthropic API key in the **Anthropic Console** (`https://platform.claude.com/docs/en/manage-claude/api-keys`) under an account with API billing credits (separate from consumer Claude Pro/Max/Team/Enterprise subscriptions).
2. Launch **Trayi** on an Android emulator (with internet access) or physical Android device.
3. Open the **Models** tab and locate the built-in **Anthropic Claude** card (`LIVE READY`).
4. Tap **Configure**:
   - Confirm **Base URL** is `https://api.anthropic.com`.
   - Paste your Anthropic API key (`sk-ant-...`) into the masked **API Key** field.
   - Tap **Validate & Save Profile** (stored encrypted in Android Keystore AES-256-GCM inside `noBackupFilesDir`).
5. Tap **Test** on the **Anthropic Claude** card to verify `GET /v1/models` connectivity and latency, and confirm your account's live Claude models load into the selectable model chips.
6. Tap **Refresh Models** to verify live model refresh; then toggle Airplane Mode and tap **Refresh Models** again to confirm previously cached Claude models remain selectable while a sanitized error message is displayed.
7. Select a discovered Claude model, switch to **Chat** (confirming the `DEV MOCK` banner is gone), and send a multi-turn prompt:
   - Verify progressive SSE streaming and final token usage display.
   - Tap **Stop** mid-stream on a long prompt to verify cancellation marks the partial output `STOPPED`.
   - Force-stop and relaunch Trayi to confirm conversation history, cached Claude models, and encrypted key availability survive restart.
   - Open **App Inspection → Database Inspector** (`trayi_local.db`) and confirm `provider_profiles` never stores your raw API key or masked preview.

## 4C. Manual Testing OpenRouter With Your Own API Key (Android Studio)

1. Generate an OpenRouter API key (`sk-or-v1-...`) in your **OpenRouter** account (`https://openrouter.ai/keys`). OpenRouter usage is billed per model through your OpenRouter credits separately from consumer AI web subscriptions.
2. Launch **Trayi** on an Android emulator (with internet access) or physical Android device.
3. Open the **Models** tab and locate the built-in **OpenRouter** card (`LIVE READY`).
4. Tap **Configure**:
   - Confirm **Base URL** is `https://openrouter.ai/api/v1`.
   - Paste your OpenRouter API key (`sk-or-v1-...`) into the masked **API Key** field.
   - Optionally add `HTTP-Referer: https://your-site.example` in the **Optional custom headers** field (Trayi sends `X-OpenRouter-Title: Trayi` automatically and omits `HTTP-Referer` unless you configure it).
   - Tap **Validate & Save Profile** (stored encrypted via Android Keystore AES-256-GCM inside `noBackupFilesDir`).
5. Tap **Test Connection** on the **OpenRouter** card to verify your key via `GET /api/v1/auth/key` (zero generation cost) and populate live OpenRouter models via `GET /api/v1/models`.
6. Tap **Refresh Models**, then toggle Airplane Mode and tap **Refresh Models** again to verify previously cached OpenRouter models remain selectable while a sanitized error message is displayed.
7. Select a discovered OpenRouter model (e.g., `openrouter/auto` or a specific vendor/model ID), switch to **Chat** (confirming the `DEV MOCK` banner is gone), and send a multi-turn prompt:
   - Verify progressive SSE streaming and token usage display (when returned by the routed upstream provider).
   - Tap **Stop** mid-stream on a long prompt to verify cancellation marks partial output `STOPPED`.
   - Force-stop and relaunch Trayi to confirm conversation history, cached OpenRouter models, and encrypted key availability survive restart.
   - Open **App Inspection → Database Inspector** (`trayi_local.db`) and confirm `provider_profiles` never stores your raw API key or masked preview.

## 4D. Manual Testing Local Ollama Server (Android Studio)

1. **Install and start Ollama on your computer:**
   - Install Ollama from `https://ollama.com` and verify the server is running (`ollama serve` if not already running as a background service).
   - Pull at least one chat model on your computer (Trayi does not download models for you):
     ```bash
     ollama pull llama3.2
     ollama list
     ```
2. **Choose the right Ollama Base URL for your test device:**
   - **Android Emulator:** Inside the emulator, `127.0.0.1` is the emulator itself. Use **`http://10.0.2.2:11434`** to reach Ollama on your host computer.
   - **Physical Android phone via USB (`adb reverse` — easiest & safest):** Connect the phone over USB and run:
     ```bash
     adb reverse tcp:11434 tcp:11434
     ```
     Then keep **`http://127.0.0.1:11434`** in Trayi.
   - **Physical Android phone over trusted Wi-Fi LAN (`.local`):** Start Ollama with `OLLAMA_HOST=0.0.0.0:11434` on a private home network and enter **`http://<your-computer-name>.local:11434`** in Trayi.
   - **Remote / Shared Network (Recommended):** Expose Ollama behind an authenticated **HTTPS reverse proxy** (e.g., Tailscale Serve or Caddy/Nginx with Bearer auth), enter your **`https://...`** URL, and optionally store your Bearer token in Trayi's **Optional reverse-proxy Bearer token** field.
3. **Configure & test in Trayi:**
   - Open the **Models** tab, find **Local Ollama Server** (`LIVE READY`), tap **Configure**, enter the Base URL from step 2, leave the API key blank (unless using an authenticated HTTPS proxy), and tap **Validate & Save Profile**.
   - Tap **Test Connection** to verify `GET /api/tags` reachability and load your installed Ollama model tags (e.g., `llama3.2:latest`).
   - Stop Ollama temporarily and tap **Refresh Models** to verify Trayi surfaces an actionable offline message while preserving your previously cached Ollama models.
   - Restart Ollama, select an installed model, switch to **Chat** (confirming `DEV MOCK` is gone), and send a multi-turn prompt:
     - Verify progressive NDJSON streaming and real `prompt_eval_count` / `eval_count` token usage on completion.
     - Tap **Stop** mid-stream to verify OkHttp cancellation marks the partial output `STOPPED`.
     - Force-stop and relaunch Trayi to confirm conversation history and cached Ollama models persist in Room SQLite without hanging on startup if Ollama is offline.

## 4E. Manual Testing Native OpenAI With Your Own API Key (Physical Device / Emulator)

1. Generate an OpenAI API key (`sk-proj-...`) in the **OpenAI Platform** (`https://platform.openai.com/api-keys`) under an account with API billing credits enabled (OpenAI API billing is separate from consumer ChatGPT Plus/Team/Pro subscriptions).
2. Launch **Trayi** on a physical Android device or Android emulator with internet access.
3. Open the **Models** tab and locate the built-in **OpenAI** card (`LIVE READY`, distinct from **Custom OpenAI-Compatible (HTTPS)** for third-party servers).
4. Tap **Configure**:
   - Confirm **Base URL** is `https://api.openai.com/v1` and **Default model ID** is `gpt-4.1-mini` (or another OpenAI chat model enabled on your account).
   - Paste your OpenAI API key (`sk-proj-...`) into the masked **API Key** field.
   - Optionally add `OpenAI-Organization: org-...` and/or `OpenAI-Project: proj_...` in the **Optional custom headers** field if your account requires organization or project scoping.
   - Tap **Validate & Save Profile** (encrypted immediately with Android Keystore AES-256-GCM inside `noBackupFilesDir`, never stored in Room SQLite).
5. Tap **Test Connection** on the **OpenAI** card to verify your key and optional org/project headers via `GET /v1/models` (zero generation charges) and populate your account's chat-eligible OpenAI models into Room SQLite.
6. Tap **Refresh Models**, verify non-chat models (embeddings, `dall-e`, `whisper`, `tts`, `moderation`) are excluded, then toggle Airplane Mode and tap **Refresh Models** again to confirm previously cached OpenAI models remain selectable while a sanitized error message is shown.
7. Re-enable networking, select a discovered OpenAI model (test both a standard model like `gpt-4.1-mini` or `gpt-4o-mini` and, if available on your account, a reasoning model like `o4-mini` or `o3-mini`), switch to **Chat** (confirming the `DEV MOCK` banner is gone), and send a multi-turn prompt:
   - Verify progressive SSE streaming and accurate provider-reported prompt/completion/total token usage on completion.
   - Tap **Stop** mid-stream on a long prompt to verify OkHttp `Call.cancel()` marks the partial output `STOPPED`.
   - Force-stop and relaunch Trayi to confirm conversation history, cached OpenAI models, optional org/project headers, and encrypted key availability persist across restart.
   - Open **App Inspection → Database Inspector** (`trayi_local.db`) and confirm `provider_profiles` stores only `credential_key_alias` and non-secret metadata (such as `OpenAI-Organization`/`OpenAI-Project`), never your raw API key or masked preview.
   - Test **Remove Key** and confirm the ciphertext is erased and subsequent sends fail cleanly with a missing-key prompt.

## 5. Release Signing Checklist (Milestone 6B)

- Never commit `.jks` keystores, `STORE_PASSWORD`, `KEY_PASSWORD`, or `.env` secrets to Git.
- Provide `KEYSTORE_PATH`, `STORE_PASSWORD`, and `KEY_PASSWORD` via CI secrets or local environment variables when building `:app:bundleRelease` or `:app:assembleRelease`.
- Verify `android:allowBackup="false"`, `android:usesCleartextTraffic="false"`, scoped `network_security_config.xml`, and backup exclusion rules remain intact before Play Console upload.
- Test on a physical Android device across light/dark themes, split-screen, and TalkBack accessibility.
