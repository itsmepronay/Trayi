# Trayi Local Database Architecture (Room SQLite)

## 1. Overview & Persistence Boundary

Trayi stores non-secret local user data in an on-device **Room SQLite** database (`trayi_local.db`, current schema version `2`). All database operations run off the main thread on `Dispatchers.IO` behind the `TrayiRepository` contract (`RoomTrayiRepository`), while UI screens and `TrayiViewModel` observe reactive `Flow` streams.

**Strict Non-Secret Boundary:**
- **Room SQLite stores:** conversations, messages (with deterministic ordering, generation statuses, token usage, and redacted error metadata), attachment metadata & bounded extracted text (`message_attachments`), non-secret provider profile configuration, discovered/seeded model catalog entries (including multimodal capability flags), and local app preferences (`themePreference`, selected provider/model).
- **Room SQLite NEVER stores:** raw API keys, bearer tokens, masked API key previews, encryption keys, secret-bearing custom headers, or raw binary attachment blobs (attachment files live separately in `context.noBackupFilesDir/trayi_attachments/`).
- **Credential pointer only:** `provider_profiles.credential_key_alias` stores an opaque alias string (for example, `vault_key_<profileId>`). At runtime, `TrayiViewModel` hydrates credential status and masked previews in memory from `EncryptedCredentialVault` (`context.noBackupFilesDir`), never writing previews or secrets back to SQLite.

## 2. Schema v2 (`app/schemas/com.onlinesimpletools.trayi.data.local.database.TrayiDatabase/2.json`)

*(Historical schema v1 remains archived at `app/schemas/com.example.trayi.data.local.database.TrayiDatabase/1.json` for `1 -> 2` migration tests.)*

Foreign keys are enabled on every database open via `PRAGMA foreign_keys=ON;`. DAOs use Room `@Upsert` rather than `@Insert(onConflict = REPLACE)` so updating a parent row (`conversations`, `messages`, or `provider_profiles`) never deletes the parent or inadvertently fires `ON DELETE CASCADE` on child rows.

### Tables

| Table | Primary Key | Foreign Keys / Cascade | Indexes | Notes |
| --- | --- | --- | --- | --- |
| `conversations` | `id` (`TEXT`) | — | `updated_at_epoch_ms` | Ordered by `updated_at_epoch_ms DESC, created_at_epoch_ms DESC`. |
| `messages` | `id` (`TEXT`) | `conversation_id -> conversations(id)` (`ON DELETE CASCADE`) | `conversation_id`, `UNIQUE(conversation_id, sequence_number)` | Monotonic `sequence_number` guarantees deterministic ordering even when timestamps match. |
| `message_attachments` | `id` (`TEXT`) | `message_id -> messages(id)` (`ON DELETE CASCADE`) | `message_id`, `conversation_id` | Stores sanitized file metadata, bounded extracted text, `managed_file_path` / `preview_file_path` / `derived_image_paths_json`, `page_count`, `duration_ms`, and `delivery_summary`. |
| `provider_profiles` | `id` (`TEXT`) | — | `provider_type` | Stores non-secret metadata + opaque `credential_key_alias` + validated non-secret `custom_headers_json`. |
| `model_catalog` | `(provider_profile_id, model_id)` | `provider_profile_id -> provider_profiles(id)` (`ON DELETE CASCADE`) | `provider_profile_id` | Persists seeded and adapter-discovered models per profile, including `supports_vision`, `supports_tool_calling`, `supports_pdf_input`, `supports_audio_input`, and `supports_video_input`. |
| `app_settings` | `id` (`INTEGER`, singleton `1`) | — | — | Persists `theme_preference`, `selected_provider_profile_id`, and `selected_model_id`. |

## 3. Streaming Checkpoints, Cancellation & Process-Death Recovery

1. **Start of turn (`startStreamingTurn`):** Inside a single Room transaction, persists the conversation metadata, the user message (along with any attached `message_attachments` rows unless `isRetry = true`, which first removes any trailing non-completed assistant message so retries never duplicate prompts), and an empty `STREAMING` assistant placeholder.
2. **Throttled streaming checkpoints:** While live tokens arrive, `TrayiViewModel` overlays live partial text in memory for smooth UI rendering and writes `STREAMING` checkpoints to Room every **400 ms** or **256 characters** (`STREAM_CHECKPOINT_INTERVAL_MS` / `STREAM_CHECKPOINT_CHAR_THRESHOLD`), avoiding per-token SQLite write amplification while preserving progress.
3. **Finalization:**
   - **Completed:** Marked `COMPLETED` only after the stream finishes cleanly with non-blank output.
   - **Stopped (`CANCELLED`):** Uses `withContext(NonCancellable)` so partial output is reliably flushed as `CANCELLED` (or removed if blank), never `COMPLETED`.
   - **Failed (`FAILED`):** Preserves useful partial output marked `FAILED` (rendered as `INCOMPLETE`) along with redacted error metadata, or removes the placeholder if empty.
4. **Process-death recovery (`initialize()`):** On every app launch before surfacing conversations, `RoomTrayiRepository.initialize()` runs a startup transaction that:
   - Deletes abandoned empty `STREAMING` placeholders (`deleteEmptyStreamingMessages()`).
   - Transitions any abandoned non-empty `STREAMING` checkpoint to `FAILED` with retryable error code `ERR_INTERRUPTED_PROCESS_DEATH` (`markInterruptedStreamingMessagesAsFailed()`), ensuring interrupted responses are never mislabeled `COMPLETED`.
5. **Attachment disk cleanup on deletion:** Deleting a conversation, deleting a message, or calling `clearAllConversations()` cascades `message_attachments` rows in SQLite and invokes `AttachmentStorageManager` to remove managed files on disk inside `noBackupFilesDir/trayi_attachments/`.

## 4. Schema Export & Explicit Migration Policy

- Room schema export is enabled (`exportSchema = true`) via KSP argument `room.schemaLocation = "$projectDir/schemas"`.
- **Destructive fallback is strictly forbidden:** `TrayiDatabase.create()` intentionally omits `fallbackToDestructiveMigration()` and `fallbackToDestructiveMigrationOnDowngrade()`. If a schema version mismatch occurs without a registered migration, Room fails fast with `IllegalStateException` rather than silently wiping user history.
- **Registered Migration (`MIGRATION_1_2`):**
  - Adds `supports_pdf_input`, `supports_audio_input`, and `supports_video_input` (`INTEGER NOT NULL DEFAULT 0`) to `model_catalog`.
  - Creates `message_attachments` (`FOREIGN KEY(message_id) REFERENCES messages(id) ON DELETE CASCADE`) and indices on `message_id` and `conversation_id`.
- **Adding a future migration (e.g., v2 → v3):**
  1. Update entities and increment `SCHEMA_VERSION` in `TrayiDatabase`.
  2. Compile so KSP exports `3.json` alongside `2.json` in `app/schemas/com.onlinesimpletools.trayi.data.local.database.TrayiDatabase/`.
  3. Add an explicit `MIGRATION_2_3` `Migration(2, 3)` object to `TrayiDatabaseMigrations` and append it to `ALL_MIGRATIONS`.
  4. Add a non-destructive upgrade test in `TrayiDatabaseMigrationTest` verifying all existing rows survive `2 -> 3` intact.

## 5. Automated Database Verification

Run all persistence, cascade, process-death recovery, vault-isolation, and migration tests via:

```bash
./gradlew :app:testDebugUnitTest
```

Relevant test suites:
- `RoomTrayiRepositoryTest` — CRUD, deterministic `sequence_number` ordering, file-backed DB close/reopen restart survival, `ON DELETE CASCADE`, `@Upsert` non-cascade update safety, process-death recovery, non-duplicating retries, FK rejection, shared credential alias detection, attachment persistence/cleanup, and raw SQLite table/file zero-secret audit.
- `TrayiDatabaseMigrationTest` — Exported `1.json` / `2.json` schema audits, raw v1 SQLite -> Room v2 non-destructive `MIGRATION_1_2` verification, cascade attachment deletion check, and fail-fast verification confirming destructive fallback is disabled.
