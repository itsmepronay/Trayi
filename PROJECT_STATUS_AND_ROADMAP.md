# Trayi — Project Status, Baseline Audit & Engineering Roadmap

**Last Updated:** 2026-12-07  
**Application ID:** `com.onlinesimpletools.trayi` (`namespace = "com.onlinesimpletools"`)  
**Version:** `versionCode = 1`, `versionName = "1.0"`  
**SDK Targets:** `minSdk = 24`, `targetSdk = 36`, `compileSdk = 36.1`  
**Repository Origin:** `https://github.com/itsmepronay/Trayi.git` (branch `main`, HEAD `8fc980e` + local uncommitted Phase 1 open-source readiness updates)

> This document is the single source of truth for Trayi's verified engineering status, baseline checks, confirmed risks, and phased roadmap toward a public GitHub release and eventual Google Play distribution.

---

## Verification Evidence Legend

| Tag | Meaning |
| --- | --- |
| **Verified in source** | Inspected directly in repository files, build scripts, schemas, or manifests. |
| **Verified by automated test** | Executed via JUnit 4 / MockWebServer / Room / Robolectric Compose UI test suites. |
| **Verified on emulator** | Inspected on `emulator-5554` (`720x1280`, API 36) via `studio_deploy` + `studio_ui_state`. |
| **Unverified live / hardware** | Not yet executed against real vendor APIs or physical Android hardware in the current state. |

---

## 1. Verified Current Architecture & Feature Inventory

- **Platform & UI:** Single-module Android app (`:app`) using Kotlin (`2.4.21`), AGP (`9.5.3`), Jetpack Compose BOM (`2024.09.00`), Material 3, adaptive navigation (`TrayiBottomNavigationBar` on compact screens, `NavigationRail` at `>= 600.dp`), locally bundled Material Symbols Rounded icons (`TrayiIcons`, 52 vector drawables), Lotus adaptive/monochrome launcher icon (`res/mipmap-*`, `ic_launcher_monochrome`), and shared UI tokens/components (`TrayiComponents.kt`). *(Verified in source & on emulator)*
- **Six Live Provider Adapters + Development Mock:**
  1. **OpenAI Native (`OpenAiProvider`)** — `/v1/chat/completions`, `/v1/models` chat filtering, `Authorization: Bearer`, optional non-secret `OpenAI-Organization` / `OpenAI-Project` headers, streaming usage, reasoning-model parameter adaptation.
  2. **Google Gemini (`GeminiProvider`)** — `:streamGenerateContent?alt=sse`, `GET /v1beta/models`, `x-goog-api-key` header auth, multimodal `inlineData` (vision, PDF, audio, video).
  3. **Anthropic Claude (`AnthropicClaudeProvider`)** — `/v1/messages` SSE, `GET /v1/models` cursor pagination, `x-api-key` + `anthropic-version: 2023-06-01`, native image & PDF blocks.
  4. **OpenRouter (`OpenRouterProvider`)** — `/api/v1/chat/completions`, `/api/v1/models`, read-only `/api/v1/auth/key`, metadata/pricing/upstream parsing, `X-OpenRouter-Title`.
  5. **Ollama (`OllamaProvider`)** — `/api/chat` NDJSON streaming, `GET /api/tags` discovery, optional reverse-proxy Bearer token, strict local/LAN validation & scoped `network_security_config.xml`.
  6. **OpenAI-Compatible (`OpenAiCompatibleProvider`)** — HTTPS custom endpoints (e.g., Groq, Together, LiteLLM, vLLM), bounded `/models` discovery (preserving all valid discovered models such as Groq's 11 models), non-secret custom headers, active-key redaction.
  7. **Development Mock (`DevelopmentMockProvider`)** — In-process local simulation strictly gated behind Developer Mode.
- **Persistence (`TrayiDatabase` v2):** Room `2.7.0` + KSP `2.3.14` (`conversations`, `messages`, `message_attachments`, `provider_profiles`, `model_catalog`, `app_settings`), `PRAGMA foreign_keys=ON;`, `ON DELETE CASCADE`, explicit `MIGRATION_1_2` (no `fallbackToDestructiveMigration()`), exported schemas (`1.json`, `2.json`), streaming checkpoints, `NonCancellable` cancel flush, and startup interrupted-stream recovery. *(Verified in source & automated tests)*
- **Credential & Endpoint Security:** `EncryptedCredentialVault` + `AndroidKeystoreAesGcmCipher` (non-exportable 256-bit AES-GCM key, unique 12-byte IV, stored in `noBackupFilesDir`), zero secrets in SQLite/logs (`0` `Log.*` / `println` calls in `app/src/main`), `android:allowBackup="false"`, `android:usesCleartextTraffic="false"`, strict `EndpointValidator` host/IP/redirect/header rules, and secret-free JSON clipboard export. *(Verified in source & automated tests)*
- **Multi-Format Attachments (`attachments/`):** Zero-permission SAF picker, magic-byte/executable rejection, ZIP-bomb & XXE guards, PDF text + `PdfRenderer` fallback, OOXML/ODF/EPUB/OLE2/code/CSV/JSON/audio/video handling, bounded extraction, and staging cleanup. *(Verified in source & automated tests)*
- **Developer Mode & Feature Rollout (`core/features/`):** `DeveloperModePreferences` (`false` by default) + `DeveloperFeaturePolicy` gating `DEVELOPMENT_MOCK_PROVIDER`, `MOCK_ERROR_TRIGGERS`, and `DEV_DIAGNOSTIC_UI` across both UI and execution paths. *(Verified in source & automated tests)*

---

## 2. Historical Audit Reconciliation vs. Current Reality

| Historical Claim | Current Verified Truth | Evidence |
| --- | --- | --- |
| *"No Git repository exists"* | **False (outdated).** Git is initialized on `main` with remote `origin` (`https://github.com/itsmepronay/Trayi.git`) and 9 commits (`69bc5af` is ahead of `origin/main` by 1 commit). | `git status`, `git log -n 10 --oneline` |
| *"ExampleRobolectricTest fails due to Room/ViewModel teardown race"* | **Already fixed / passing.** `ExampleRobolectricTest.roomBackedTrayiApp_initializesAndRendersAllCoreDestinations` passes in `:app:testDebugUnitTest`. | `:app:testDebugUnitTest` (`179/179` pass) |
| *"Groq OpenAI-compatible returns 11 models but UI shows 1"* | **Already fixed in `69bc5af`.** Live `/models` parsing + profile association + UI `Models (11)` rendering are fixed and regression-tested. | `OpenAiCompatibleProviderTest`, `ProviderScopedModelPickerUiTest`, `TrayiIntegrationTest` |
| *"Room schema tests pass (5/5)"* | **Was broken after `com.example` → `com.onlinesimpletools` rename (`178/179`); NOW FIXED.** `TrayiDatabaseMigrationTest.loadExportedSchema` failed looking for `com.example.../2.json` instead of `com.onlinesimpletools.../2.json`. Fixed in Phase 1 (`P1-STAB-1`). | `TrayiDatabaseMigrationTest.kt` (`5/5` pass) |
| *"Release build fails due to missing upload keystore"* | **Still true.** `:app:assembleRelease` fails at `:app:validateSigningRelease` (`Keystore file not set for signing config release`), and `isMinifyEnabled = false` with empty `proguard-rules.pro`. | `:app:assembleRelease` |

---

## 3. Verified Baseline Results (Current Run: 2026-12-07)

| Check | Exact Command | Result | Details |
| --- | --- | --- | --- |
| **Unit & Compose UI Suite** | `./gradlew :app:testDebugUnitTest --rerun-tasks` | **PASS (`179/179`)** | 23 test files (`0` failed, `0` skipped) after fixing `P1-STAB-1`. |
| **Debug APK Build** | `./gradlew :app:assembleDebug` | **PASS** | Compiles cleanly with `0` errors. |
| **Android Lint** | `./gradlew :app:lintDebug` | **PASS** | `0` lint errors. |
| **Release Build** | `./gradlew :app:assembleRelease` | **FAIL (Expected)** | Fails at `:app:validateSigningRelease` (no release keystore / env vars configured). |
| **Emulator Smoke Check** | `studio_deploy` + `studio_ui_state` on `emulator-5554` | **PASS (UI Layout)** | Deployed & inspected `Chat`, `Conversations`, `Models` (`Providers` + `Select Model`), and `Settings` before final doc edits. |
| **Physical Device / Live API QA** | Manual matrix (`TESTING_CHECKLIST.md`) | **NOT RUN** | Requires physical device + live BYOK keys / Ollama host. |

---

## 4. Confirmed Defects & Risks

1. **[Resolved in P1-STAB-1] Room Schema v2 Path Mismatch:** `TrayiDatabaseMigrationTest` failed (`exportedSchemaV2Json_existsAndEnforcesAttachmentCascadeAndZeroSecretConstraints`) because `2.json` is exported under `com.onlinesimpletools.trayi.data.local.database.TrayiDatabase/` while `1.json` remains under `com.example.../`. Fixed with explicit current-package-first resolution + v1-only historical fallback.
2. **[Active — Phase 6 Blocker] Missing Release Signing & R8/Moshi Rules:** `isMinifyEnabled = false`, `proguard-rules.pro` lacks Moshi reflection/codegen keep rules, and `KEYSTORE_PATH` / `my-upload-key.jks` is not provisioned. Enabling R8 without `moshi-kotlin-codegen` or keep rules will break JSON parsing at runtime.
3. **[Active — Phase 2 Blocker] Live-API & Physical-Device Gap:** All 6 live adapters, hardware Android Keystore (`TEE`/`StrongBox`), SAF document picking across OEM Android versions, HEIC/PDF rasterization, and software-IME keyboard insets need physical-device validation.
4. **[Active — Phase 3] Unused Plugins & Template Dependencies:** `com.google.gms.google-services` and `secrets-gradle-plugin` remain enabled in `app/build.gradle.kts` without Firebase usage; unused catalog dependencies and template resources create lint noise.
5. **[Active — Phase 3/4] Clipboard Export & Volatile Drafts:** JSON export uses system clipboard without `ClipDescription.EXTRA_IS_SENSITIVE` (Android 13+) or SAF file save; unsent `composerText` / `stagedAttachments` do not survive OS process death.
6. **[Active — Phase 5] Open-Source Repo Polish:** Need root `LICENSE`, `CONTRIBUTING.md`, GitHub issue templates, updated root `README.md`, and final public-repo secret review (including reviewing scaffold files `metadata.json` / `public/`).

---

## 5. Phased Engineering Roadmap

### Phase 0 — Repository Safety
| ID | Task | Status | Risk | Files | Verification |
| --- | --- | --- | --- | --- | --- |
| `P0-1` | Audit Git state, branch, remote, `.gitignore`, and tracked files for secrets/keystores/local configs | **PASS** | Low | `.gitignore`, `git ls-files` | Verified zero `.jks`, `.keystore`, `.env`, `local.properties`, or APK/AAB files tracked; `origin/main` untouched. |
| `P0-2` | Review staged/unstaged diff & prepare clean commits (after user review) | **IN PROGRESS** | Low | Working tree | Verify `git diff` contains zero secrets before committing or pushing to `origin/main`. |

### Phase 1 — Stability
| ID | Task | Status | Risk | Files | Verification |
| --- | --- | --- | --- | --- | --- |
| `P1-STAB-1` | Fix `TrayiDatabaseMigrationTest` Room v2 exported schema lookup after package rename | **PASS** | Low | `app/src/test/java/com/onlinesimpletools/TrayiDatabaseMigrationTest.kt` | `:app:testDebugUnitTest --tests com.onlinesimpletools.TrayiDatabaseMigrationTest` (`5/5`), full `--rerun-tasks` (`179/179`). |
| `P1-STAB-2` | Verify historical teardown race (`ExampleRobolectricTest`), Groq 11-model discovery, and Developer Mode gating | **PASS** | Low | `ExampleRobolectricTest.kt`, `OpenAiCompatibleProviderTest.kt`, `DeveloperModeAndFeaturePolicyTest.kt` | Covered by `179/179` passing test suite; no regressions. |
| `P1-STAB-3` | Re-audit `TrayiViewModel` lifecycle/cancellation & model-refresh edge cases under rapid tab/model switches | **NOT STARTED** | Medium | `TrayiViewModel.kt`, `TrayiIntegrationTest.kt` | Add stress tests for concurrent `refreshProviderModels` + `selectModel` + `onCleared()`. |

### Phase 2 — Real-Device QA
| ID | Task | Status | Risk | Files | Verification |
| --- | --- | --- | --- | --- | --- |
| `P2-QA-1` | Define 6-provider & attachment QA matrix separating automated vs live-device tests | **PASS** | Low | `TESTING_CHECKLIST.md` | Matrix documented with exact pass/fail criteria. |
| `P2-QA-2` | Execute live physical-device QA across OpenAI, Gemini, Claude, OpenRouter, Ollama, and OpenAI-Compatible | **BLOCKED (needs device & live API keys)** | Medium | N/A (manual QA) | Record actual device/API pass results in `TESTING_CHECKLIST.md`. |

### Phase 3 — Security & Maintainability
| ID | Task | Status | Risk | Files | Verification |
| --- | --- | --- | --- | --- | --- |
| `P3-SEC-1` | Security audit of credential vault, logs, backups, permissions, NSC, attachment bounds, and Room | **IN PROGRESS** | Medium | `EndpointValidator.kt`, `EncryptedCredentialVault.kt`, `AndroidManifest.xml`, `docs/SECURITY.md` | Baseline verified (`0` `Log.*`, `allowBackup=false`, `usesCleartextTraffic=false`); log formal findings table. |
| `P3-SEC-2` | Enable R8 (`isMinifyEnabled = true`, `isShrinkResources = true`) + switch Moshi to `moshi-kotlin-codegen` & add ProGuard rules | **NOT STARTED** | High | `app/build.gradle.kts`, `app/proguard-rules.pro`, DTOs | Must test unsigned/signed release build & full JSON serialization under R8 on device. Rollback: revert `isMinifyEnabled` / rules. |
| `P3-MNT-1` | Remove unused `google-services` / `secrets` plugins, unused resources, dead `PendingMilestoneAdapter` / `Milestone 4A` helper, and minor lint warnings | **NOT STARTED** | Low | `app/build.gradle.kts`, `libs.versions.toml`, `AndroidManifest.xml`, `colors.xml`, `GeminiProvider.kt` | `:app:assembleDebug`, `:app:lintDebug`, `:app:testDebugUnitTest`. |

### Phase 4 — Everyday UX
| ID | Task | Status | Risk | Files | Verification |
| --- | --- | --- | --- | --- | --- |
| `P4-UX-1` | Audit onboarding, keyboard/IME behavior, TalkBack accessibility, and error recovery | **IN PROGRESS** | Low | `ChatScreen.kt`, `ModelsProvidersScreen.kt`, `SettingsScreen.kt` | UI modernization & touch targets (`>= 48.dp`) verified; physical keyboard + TalkBack check pending. |
| `P4-UX-2` | Add SAF `.json` file export, `ClipDescription.EXTRA_IS_SENSITIVE` clipboard flag (API 33+), and unsent-draft `SavedStateHandle` persistence | **NOT STARTED** | Medium | `SettingsScreen.kt`, `TrayiViewModel.kt`, `RoomTrayiRepository.kt` | Unit/UI tests for draft restoration & sensitive clipboard/SAF export. |

### Phase 5 — Open-Source Preparation
| ID | Task | Status | Risk | Files | Verification |
| --- | --- | --- | --- | --- | --- |
| `P5-OSS-1` | Add `LICENSE`, `THIRD_PARTY_NOTICES.md`, `CONTRIBUTING.md`, `SECURITY.md`, `CODE_OF_CONDUCT.md`, `.github/` templates & CI/secret-scan workflows, update docs, and audit scaffold files (`metadata.json`, `public/`) | **IN REVIEW (Phase 1 ready; Phase 2 cleanup deferred)** | Low | `README.md`, `LICENSE`, `LICENSES/`, `THIRD_PARTY_NOTICES.md`, `CONTRIBUTING.md`, `SECURITY.md`, `CODE_OF_CONDUCT.md`, `.github/`, `.gitleaks.toml`, `docs/*` | Verified `git diff --check`, YAML/TOML syntax, `:app:testDebugUnitTest`, `:app:lintDebug`, and `:app:assembleDebug`. `ic_launcher_lotus_art.png` recorded as owner-confirmed original artwork (with derived XMLs & generated legacy-density mipmap variants distinguished); unused `Neon_Lotus_Serenity_Icon_040dc17f.png` recorded separately as owner-confirmed AI-generated artwork (retention deferred to Phase 2). Remaining governance blockers: `LICENSE` copyright attribution, `SECURITY.md` PVR/contact, `CODE_OF_CONDUCT.md` enforcement contact, and mipmap/monochrome provenance/brand clarification. |

### Phase 6 — Release Readiness
| ID | Task | Status | Risk | Files | Verification |
| --- | --- | --- | --- | --- | --- |
| `P6-REL-1` | Document release signing & Google Play checklist | **PASS** | Low | `RELEASE_CHECKLIST.md` | Checklist created covering keystore, R8, Data safety, and testing tracks. |
| `P6-REL-2` | Provision external upload keystore (outside Git), build & verify signed release APK/AAB upgrade/migration on physical device | **BLOCKED (awaiting `P3-SEC-2` & keystore)** | High | External keystore + CI/env vars | `:app:bundleRelease` + Play Internal Testing install/upgrade test. |

### Phase 7 — Beta & Iteration
| ID | Task | Status | Risk | Files | Verification |
| --- | --- | --- | --- | --- | --- |
| `P7-BETA-1` | Establish beta feedback template & triage workflow prioritizing reliability, onboarding, and provider compatibility | **NOT STARTED** | Low | `.github/ISSUE_TEMPLATE/`, `RELEASE_CHECKLIST.md` | Deferred until internal/closed beta launch; no unapproved major features. |

---

## 6. Immediate Next-Action List
1. **Review & Commit Current Verified Work (`P0-2`):** Inspect `git diff`, confirm zero secrets, and commit the UI modernization + `P1-STAB-1` migration test fix (user approval before pushing to `origin/main`).
2. **Execute Real-Device QA (`P2-QA-2`):** Run `TESTING_CHECKLIST.md` on a physical Android phone across all 6 live providers, attachments, software keyboard, and TalkBack.
3. **Prepare Release Hardening (`P3-SEC-2` & `P3-MNT-1`):** Remove unused `google-services` plugin noise, enable `moshi-kotlin-codegen`, configure `proguard-rules.pro` for R8, and test `isMinifyEnabled = true` on a release build.
