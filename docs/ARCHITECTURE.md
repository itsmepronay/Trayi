# Trayi Architecture

## 1. Platform Adaptation Notice

This repository was initialized in Google AI Studio's **native Android Gradle workspace** (AGP 9.1.1, Kotlin 2.4.21, Jetpack Compose Material 3). Because no Flutter SDK exists in this container to analyze or compile Dart code, Milestone 1 is built as a genuine, verifiable **native Android Kotlin + Jetpack Compose** application.

| Requested Stack Concept | Native Android Implementation in Trayi | Milestone |
| --- | --- | --- |
| Flutter UI + Material 3 | Jetpack Compose Material 3 (`TrayiTheme`, `TrayiTypography`) | M1 |
| Riverpod State Management | `ViewModel` + `StateFlow` (`TrayiViewModel`, `TrayiUiState`) | M1 |
| GoRouter Navigation | Navigation Compose (`TrayiApp`, adaptive `NavigationBar`/`NavigationRail`) | M1 |
| `flutter_secure_storage` | `CredentialVault` contract -> Android Keystore / Encrypted storage | M1 contract / M2 impl |
| Drift (SQLite) | `TrayiRepository` contract -> Local Room SQLite with migrations | M1 contract / M3 impl |
| Dio Streaming HTTP | `ChatProvider` contract -> OkHttp SSE / NDJSON streaming adapters | M1 contract / M2–M5 impl |

## 2. Package Structure

```text
app/src/main/java/com/onlinesimpletools/
├── MainActivity.kt                    # Edge-to-edge activity entry point
├── ui/
│   ├── icons/                         # TrayiIcons Material Symbols wrapper
│   └── theme/                         # Color tokens, bundled local fonts, M3 theme
└── trayi/
    ├── ai/
    │   ├── contracts/                 # ProviderModels.kt, ChatProvider.kt, CredentialVault
    │   ├── providers/                 # OpenAI, Anthropic, Gemini, OpenRouter, Ollama, OpenAI-Compatible, mock/
    │   └── registry/                  # ProviderRegistry (policy-enforced resolution & PendingMilestoneAdapter)
    ├── app/                           # TrayiApp.kt (adaptive nav), TrayiViewModel.kt
    ├── attachments/                   # AttachmentStorageManager, Coordinator, CapabilityResolver
    ├── core/
    │   ├── features/                  # FeaturePolicy.kt (rollout gating), DeveloperModePreferences.kt
    │   └── security/                  # EndpointValidator (HTTPS, private-IP, redaction), Keystore AES-GCM
    ├── data/
    │   ├── local/                     # TrayiDatabase (Room v2), DAOs, Entities, RoomTrayiRepository
    │   └── repository/                # TrayiRepository & DefaultSeedData
    ├── di/                            # TrayiContainer (manual constructor injection)
    └── features/
        ├── chat/                      # ChatScreen.kt, MarkdownMessageContent.kt
        ├── conversations/             # ConversationsScreen.kt (history & search)
        ├── providers/                 # ModelsProvidersScreen.kt, ProviderScopedModelBrowser.kt
        └── settings/                  # SettingsScreen.kt (theme, Developer Mode, privacy, export, clear)
```

## 3. Core Architectural Invariants

1. **Zero Vendor Logic in UI:** Composables never construct HTTP requests or parse vendor JSON. Every call flows through `TrayiViewModel` -> `ProviderRegistry` -> `ChatProvider`.
2. **Explicit Generation State Machine:** `Idle`, `Submitting`, `Streaming`, `Completed`, `Cancelled`, and `Failed`. Rapid taps are ignored while `Submitting` or `Streaming`.
3. **Cancellation vs. Failure Separation:** Stopping a stream cancels the active coroutine cleanly and marks the assistant message as `CANCELLED` rather than `FAILED` or `COMPLETED`.
4. **History Preservation on Model Switch:** Switching providers or models updates `activeProviderProfileId` and `activeModelId` without discarding prior conversation messages.
5. **No Mandatory Trayi Backend:** All ordinary BYOK requests flow directly from device to user-configured provider endpoints. Optional future cloud sync/monetization remains strictly outside core chat interfaces.

## 4. Centralized Developer Mode & Feature Rollout System

1. **Single Policy Source of Truth (`core/features/FeaturePolicy.kt`):**
   - `FeatureReleaseStatus` defines three explicit lifecycle stages: `DEVELOPMENT_ONLY`, `EXPERIMENTAL`, and `GENERAL_AVAILABILITY`.
   - `DeveloperFeature` registers gated capabilities (`DEVELOPMENT_MOCK_PROVIDER`, `MOCK_ERROR_TRIGGERS`, `DEV_DIAGNOSTIC_UI`).
   - `DeveloperFeaturePolicy` computes runtime `FeatureAvailability`. Turning **Developer Mode** ON grants access to `DEVELOPMENT_ONLY` and `EXPERIMENTAL` features **without** promoting their `FeatureReleaseStatus` to `GENERAL_AVAILABILITY`.
2. **Persistent Preferences (`core/features/DeveloperModePreferences.kt`):**
   - `SharedPreferencesDeveloperModePreferences` (`trayi_developer_preferences`) restores the toggle synchronously on startup with a safe default of `false` (OFF), requiring zero Room schema migrations and never deleting conversations, provider profiles, models, or Keystore credentials when toggled.
3. **Defense-in-Depth Gating (UI + Execution):**
   - `TrayiViewModel` separates internal hydrated state (`allHydratedProfiles`, `allPersistedModels`) from policy-filtered UI state (`providerProfiles`, `availableModels`) and blocks disallowed sends, selections, tests, and model refreshes.
   - `ProviderRegistry.resolve(profile, policy)` returns a blocking `BlockedDevelopmentFeatureAdapter` if a disallowed development provider is invoked directly, and `DevelopmentMockProvider` checks `isErrorTriggersEnabled` before interpreting `/error ...` commands.
   - Note: Runtime feature gating controls UI visibility and runtime execution, whereas physically excluding unreleased Kotlin code from release APKs requires debug source sets (`src/debug/`) or R8 stripping.
