# Trayi Release Readiness & Google Play Checklist

Do **not** submit or publish a release without explicit project-owner approval and verified green checks on every blocking item below.

---

## 1. Upload Keystore & Signing Security (Blocking)
- [ ] Generate a dedicated upload keystore (`my-upload-key.jks`, RSA 2048+ or EC, key alias `upload`) **outside** the Git working tree (or in an ignored path verified with `git check-ignore`).
- [ ] Back up the upload keystore and passwords in an encrypted password manager / hardware backup; never commit keystores, `.env`, or passwords to Git.
- [ ] Supply `KEYSTORE_PATH`, `STORE_PASSWORD`, and `KEY_PASSWORD` via local environment variables or CI secret store.
- [ ] Verify `Play App Signing` enrollment plan for `com.onlinesimpletools.trayi`.

## 2. Release Build & R8 Minification (Blocking)
- [ ] Enable `moshi-kotlin-codegen` (KSP) or add explicit, verified Moshi/OkHttp/Room/Coroutines keep rules in `app/proguard-rules.pro`.
- [ ] Enable `isMinifyEnabled = true` and `isShrinkResources = true` in `app/build.gradle.kts` `release` buildType.
- [ ] Remove unused build plugins (`com.google.gms.google-services`, unused `secrets` config if not needed) and verify zero missing-config build warnings.
- [ ] Run `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease :app:bundleRelease` cleanly.
- [ ] Increment `versionCode` and `versionName` cleanly before each Play upload.

## 3. Manifest, Privacy & Security Verification (Blocking)
- [ ] Confirm `android:allowBackup="false"` and `android:usesCleartextTraffic="false"` in `app/src/main/AndroidManifest.xml`.
- [ ] Confirm `backup_rules.xml` and `data_extraction_rules.xml` exclude databases, shared prefs, and `noBackupFilesDir` attachments/vault.
- [ ] Confirm `network_security_config.xml` restricts cleartext strictly to `localhost`, `127.0.0.1`, `::1`, `10.0.2.2`, and `*.local`.
- [ ] Confirm only `android.permission.INTERNET` is declared (zero storage, camera, microphone, or location permissions).
- [ ] Confirm **Developer Mode** defaults to `false` (OFF) on fresh install and no dev-mock badges or internal milestone labels appear in release UI.
- [ ] Confirm zero `Log.*` / `println` secret leaks in `app/src/main/`.

## 4. On-Device Signed Release Verification (Blocking)
- [ ] Install the **signed release** APK/AAB (`bundletool` / Play Internal Testing) on a physical Android device (not just debug).
- [ ] Verify fresh install AND in-place upgrade over the previous `versionCode` (Room `MIGRATION_1_2` preserves conversations, profiles, and Keystore keys).
- [ ] Under R8 minification, verify at least one live chat stream, model discovery/refresh, attachment upload, conversation delete, and restart persistence.
- [ ] Verify Lotus adaptive icon, round icon, and Android 13+ monochrome themed icon on the device launcher.

## 5. Google Play Console Declarations & Store Listing
- [ ] **Privacy Policy URL:** Publish an accessible privacy policy accurately describing local-first on-device storage, Keystore-encrypted BYOK credentials, zero developer-side servers/analytics, and direct transmission of prompts/attachments to the user's chosen AI provider.
- [ ] **Data Safety Form:**
  - Confirm Trayi developer collects/shares **zero** user data on developer servers.
  - Disclose user-initiated transmission to user-configured third-party AI APIs (prompts/attachments sent directly by the user's device to the provider chosen by the user).
- [ ] **Store Listing Assets:**
  - App icon (512×512 PNG), feature graphic (1024×500), phone & tablet screenshots (light/dark/chat/models/attachments), concise BYOK disclaimer explaining users supply their own API keys or local Ollama server.
- [ ] **App Content Declarations:** Target audience / age rating, Advertising ID (`NO` — no ads), Government apps (`NO`), Financial/Health (`NO`), AI-generated content guidelines compliance.
- [ ] **Testing Track Rollout:** Ship first to **Internal Testing**, then **Closed Testing** (gathering beta feedback using `TESTING_CHECKLIST.md`) before promoting to Production.
