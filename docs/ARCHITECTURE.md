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
app/src/main/java/com/example/
├── MainActivity.kt                    # Edge-to-edge activity entry point
├── ui/theme/                          # Color tokens, bundled local fonts, M3 theme
└── trayi/
    ├── ai/
    │   ├── contracts/                 # ProviderModels.kt, ChatProvider.kt, CredentialVault
    │   ├── providers/mock/            # Isolated DevelopmentMockProvider (M1 only)
    │   └── registry/                  # ProviderRegistry & PendingMilestoneAdapter
    ├── app/                           # TrayiApp.kt (adaptive nav), TrayiViewModel.kt
    ├── core/security/                 # EndpointValidator (HTTPS, private-IP, redaction)
    ├── data/repository/               # TrayiRepository & InMemoryTrayiRepository (M1)
    ├── di/                            # TrayiContainer (manual constructor injection)
    └── features/
        ├── chat/                      # ChatScreen.kt, MarkdownMessageContent.kt
        ├── conversations/             # ConversationsScreen.kt (history & search)
        ├── providers/                 # ModelsProvidersScreen.kt (BYOK & model catalog)
        └── settings/                  # SettingsScreen.kt (theme, privacy, export, clear)
```

## 3. Core Architectural Invariants

1. **Zero Vendor Logic in UI:** Composables never construct HTTP requests or parse vendor JSON. Every call flows through `TrayiViewModel` -> `ProviderRegistry` -> `ChatProvider`.
2. **Explicit Generation State Machine:** `Idle`, `Submitting`, `Streaming`, `Completed`, `Cancelled`, and `Failed`. Rapid taps are ignored while `Submitting` or `Streaming`.
3. **Cancellation vs. Failure Separation:** Stopping a stream cancels the active coroutine cleanly and marks the assistant message as `CANCELLED` rather than `FAILED` or `COMPLETED`.
4. **History Preservation on Model Switch:** Switching providers or models updates `activeProviderProfileId` and `activeModelId` without discarding prior conversation messages.
5. **No Mandatory Trayi Backend:** All ordinary BYOK requests flow directly from device to user-configured provider endpoints. Optional future cloud sync/monetization remains strictly outside core chat interfaces.
