# Trayi Development & Android Studio Handoff Guide

## 1. Opening in Android Studio

1. Export or clone this project directory.
2. Open the root folder in **Android Studio** (Meerkat / Narwhal or newer with JDK 17+ and Android SDK 36).
3. Wait for Gradle sync to complete (`settings.gradle.kts`, `gradle/libs.versions.toml`, `app/build.gradle.kts`).
4. Select an Android emulator or physical Android device (API 24+) and run the `app` configuration.

## 2. Verification Commands

```bash
# Run JVM unit, Room persistence/migration, and Robolectric Compose UI tests (no emulator required)
gradle :app:testDebugUnitTest

# Assemble debug APK
gradle :app:assembleDebug

# Run Android Lint static analysis
gradle :app:lintDebug
```

> In Android Studio terminals that include the Gradle wrapper, you may substitute `./gradlew` if you generate one locally; this cloud build container uses `gradle` directly.

## 3. Manual Verification: Local Persistence Across App Restarts (Android Studio)

1. Launch **Trayi** on an Android emulator or physical device.
2. In **Chat**, create a new conversation and send two prompts (using **Development Mock** or a configured live **OpenAI-Compatible** profile).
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
7. Tap **Use in Chat**, switch to the **Chat** tab, verify the header pill shows your configured model (and that the `DEV MOCK` banner disappears), and send a prompt.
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

## 5. Release Signing Checklist (Milestone 6)

- Never commit `.jks` keystores, `STORE_PASSWORD`, `KEY_PASSWORD`, or `.env` secrets to Git.
- Provide `KEYSTORE_PATH`, `STORE_PASSWORD`, and `KEY_PASSWORD` via CI secrets or local environment variables when building `:app:bundleRelease` or `:app:assembleRelease`.
- Verify `android:allowBackup="false"` and backup exclusion rules remain intact before Play Console upload.
- Test on a physical Android device across light/dark themes, split-screen, and TalkBack accessibility.
