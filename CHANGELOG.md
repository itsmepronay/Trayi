# Changelog

All notable changes to **Trayi** are documented in this file. Format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

---

## [Unreleased]

### Added
- Root open-source governance and licensing files: `LICENSE` (Apache-2.0), `LICENSES/OFL-1.1.txt`, `THIRD_PARTY_NOTICES.md`, `CONTRIBUTING.md`, `SECURITY.md`, and `CODE_OF_CONDUCT.md` (Contributor Covenant v2.1).
- GitHub repository templates and workflows: `.github/ISSUE_TEMPLATE/` (`bug_report.yml`, `feature_request.yml`, `provider_compatibility.yml`), `.github/PULL_REQUEST_TEMPLATE.md`, `.github/workflows/android-ci.yml`, `.github/workflows/secret-scan.yml`, and `.gitleaks.toml`.
- Shared UI design tokens and components in `TrayiComponents.kt` (`TrayiSpacing`, `TrayiLotusEmblem`, `TrayiPageHeader`, `TrayiSectionHeader`, `TrayiStatusBadge`, `TrayiSurfaceCard`, `TrayiEmptyState`, `TrayiDestructiveDialog`).
- Clickable Markdown `[label](https://...)` and bare `http(s)://...` links (`LinkAnnotation.Url`), italic/strikethrough/horizontal rules, flexible tables, and full-height blockquote accent bars in `MarkdownMessageContent.kt`.
- Collapsible `byok_vault_summary` security strip on Models and expandable `privacy_details_toggle` disclosures on Settings.
- `UiModernizationTest` covering Markdown formatting, Models/Developer Mode separation, collapsible disclosures, tablet `NavigationRail` (`w840dp`), and compact phone touch targets (`w320dp`).
- Root engineering docs: `DEVELOPMENT_GUIDE.md`, `RELEASE_CHECKLIST.md`, `TESTING_CHECKLIST.md`, and `CHANGELOG.md`.

### Changed
- Updated `README.md`, `DEVELOPMENT_GUIDE.md`, and `docs/*` (`DEVELOPMENT_GUIDE.md`, `PROVIDER_GUIDE.md`, `SECURITY.md`, `DATABASE.md`, `ARCHITECTURE.md`, `PROJECT_STATUS.md`) for Room v2, attachment routing, JDK 25 / POSIX `./gradlew`, honest live-QA boundaries, and local path removal.
- Modernized UI hierarchy across `ChatScreen`, `ConversationsScreen`, `ModelsProvidersScreen`, `ProviderScopedModelBrowser`, `SettingsScreen`, `AttachmentUiComponents`, and `TrayiApp` (removed redundant user `"You"` labels, ALL-CAPS badge noise, and stale milestone copy; separated `Configured providers` from `Developer testing` and destructive profile/key actions; upgraded `ChatComposer` pill container and `NavigationRail`/`WindowInsets` handling).
- Updated `PROJECT_STATUS_AND_ROADMAP.md` and `docs/PROJECT_STATUS.md` to reflect the verified current architecture and roadmap.

### Fixed
- **Phase 1 Stability (`P1-STAB-1`):** Fixed `TrayiDatabaseMigrationTest.loadExportedSchema` lookup so Room v2 schema (`com.onlinesimpletools.trayi.data.local.database.TrayiDatabase/2.json`) resolves after the `com.example` → `com.onlinesimpletools` package rename while preserving historical v1 (`1.json`) migration tests (`179/179` unit/Robolectric tests passing).

---

## [0.9.0-dev] — 2026-12-06 (Git Commits `0b2ab2f` .. `69bc5af`)

### Added
- Live `/models` discovery, bounded JSON parsing, active-key redaction, and 404/unconfigured fallbacks in `OpenAiCompatibleProvider` (resolving multi-model providers such as Groq listing 11 models) (`69bc5af`).
- Custom equal-width `TrayiBottomNavigationBar` with font-scale-aware wrapping and `BottomNavigationUiTest` (`69bc5af`).
- Centralized **Developer Mode** & `DeveloperFeaturePolicy` gating (`DEVELOPMENT_MOCK_PROVIDER`, `MOCK_ERROR_TRIGGERS`, `DEV_DIAGNOSTIC_UI`) and package migration to `com.onlinesimpletools.trayi` (`6799690`).
- Native **OpenAI** provider (`OpenAiProvider`), **Ollama** NDJSON provider (`OllamaProvider`), **Anthropic Claude** provider (`AnthropicClaudeProvider`), **OpenRouter** provider (`OpenRouterProvider`), **Google Gemini** provider (`GeminiProvider`), and **Custom OpenAI-Compatible** provider (`OpenAiCompatibleProvider`).
- Comprehensive multi-format SAF attachment pipeline (Room v2 `message_attachments` + `MIGRATION_1_2`, magic-byte validation, ZIP-bomb/XXE guards, PDF text + `PdfRenderer`, OOXML/ODF/EPUB/OLE2/code/audio/video).
- Provider-scoped model browser (`ProviderScopedModelBrowser`), Material Symbols Rounded icon registry (`TrayiIcons`), and Lotus adaptive/monochrome launcher icon.
- `EncryptedCredentialVault` backed by non-exportable Android Keystore AES-256-GCM keys in `noBackupFilesDir`.
