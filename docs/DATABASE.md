# Trayi Local Database Architecture (Room SQLite)

## 1. Overview & Persistence Boundary

Trayi stores non-secret local user data in an on-device **Room SQLite** database (`trayi_local.db`, schema version `1`). All database operations run off the main thread on `Dispatchers.IO` behind the `TrayiRepository` contract (`RoomTrayiRepository`), while UI screens and `TrayiViewModel` observe reactive `Flow` streams.

**Strict Non-Secret Boundary:**
- **Room SQLite stores:** conversations, messages (with deterministic ordering, generation statuses, token usage, and redacted error metadata), non-secret provider profile configuration, discovered/seeded model catalog entries, and local app preferences (`themePreference`, selected provider/model).
- **Room SQLite NEVER stores:** raw API keys, bearer tokens, masked API key previews, encryption keys, or secret-bearing custom headers.
- **Credential pointer only:** `provider_profiles.credential_key_alias` stores an opaque alias string (for example, `vault_key_<profileId>`). At runtime, `TrayiViewModel` hydrates credential status and masked previews in memory from `EncryptedCredentialVault` (`context.noBackupFilesDir`), never writing previews or secrets back to SQLite.

## 2. Schema v1 (`app/schemas/com.example.trayi.data.local.database.TrayiDatabase/1.json`)

Foreign keys are enabled on every database open via `PRAGMA foreign_keys=ON;`. DAOs use Room `@Upsert` rather than `@Insert(onConflict = REPLACE)` so updating a parent row (`conversations` or `provider_profiles`) never deletes the parent or inadvertently fires `ON DELETE CASCADE` on child rows.

### Tables

| Table | Primary Key | Foreign Keys / Cascade | Indexes | Notes |
| --- | --- | --- | --- | --- |
| `conversations` | `id` (`TEXT`) | — | `updated_at_epoch_ms` | Ordered by `updated_at_epoch_ms DESC, created_at_epoch_ms DESC`. |
| `messages` | `id` (`TEXT`) | `conversation_id -> conversations(id)` (`ON DELETE CASCADE`) | `conversation_id`, `UNIQUE(conversation_id, sequence_number)` | Monotonic `sequence_number` guarantees deterministic ordering even when timestamps match. |
| `provider_profiles` | `id` (`TEXT`) | — | `provider_type` | Stores non-secret metadata + opaque `credential_key_alias` + validated non-secret `custom_headers_json`. |
| `model_catalog` | `(provider_profile_id, model_id)` | `provider_profile_id -> provider_profiles(id)` (`ON DELETE CASCADE`) | `provider_profile_id` | Persists seeded and adapter-discovered models per profile. |
| `app_settings` | `id` (`INTEGER`, singleton `1`) | — | — | Persists `theme_preference`, `selected_provider_profile_id`, and `selected_model_id`. |

## 3. Streaming Checkpoints, Cancellation & Process-Death Recovery

1. **Start of turn (`startStreamingTurn`):** Inside a single Room transaction, persists the conversation metadata, the user message (unless `isRetry = true`, which first removes any trailing non-completed assistant message so retries never duplicate prompts), and an empty `STREAMING` assistant placeholder.
2. **Throttled streaming checkpoints:** While live tokens arrive, `TrayiViewModel` overlays live partial text in memory for smooth UI rendering and writes `STREAMING` checkpoints to Room every **400 ms** or **256 characters** (`STREAM_CHECKPOINT_INTERVAL_MS` / `STREAM_CHECKPOINT_CHAR_THRESHOLD`), avoiding per-token SQLite write amplification while preserving progress.
3. **Finalization:**
   - **Completed:** Marked `COMPLETED` only after the stream finishes cleanly with non-blank output.
   - **Stopped (`CANCELLED`):** Uses `withContext(NonCancellable)` so partial output is reliably flushed as `CANCELLED` (or removed if blank), never `COMPLETED`.
   - **Failed (`FAILED`):** Preserves useful partial output marked `FAILED` (rendered as `INCOMPLETE`) along with redacted error metadata, or removes the placeholder if empty.
4. **Process-death recovery (`initialize()`):** On every app launch before surfacing conversations, `RoomTrayiRepository.initialize()` runs a startup transaction that:
   - Deletes abandoned empty `STREAMING` placeholders (`deleteEmptyStreamingMessages()`).
   - Transitions any abandoned non-empty `STREAMING` checkpoint to `FAILED` with retryable error code `ERR_INTERRUPTED_PROCESS_DEATH` (`markInterruptedStreamingMessagesAsFailed()`), ensuring interrupted responses are never mislabeled `COMPLETED`.

## 4. Schema Export & Explicit Migration Policy

- Room schema export is enabled (`exportSchema = true`) via KSP argument `room.schemaLocation = "$projectDir/schemas"`.
- **Destructive fallback is strictly forbidden:** `TrayiDatabase.create()` intentionally omits `fallbackToDestructiveMigration()` and `fallbackToDestructiveMigrationOnDowngrade()`. If a schema version mismatch occurs without a registered migration, Room fails fast with `IllegalStateException` rather than silently wiping user history.
- **Adding a future migration (e.g., v1 → v2):**
  1. Update entities and increment `version` in `TrayiDatabase`.
  2. Compile so KSP exports `2.json` alongside `1.json` in `app/schemas/.../TrayiDatabase/`.
  3. Add an explicit `MIGRATION_1_2` `Migration(1, 2)` object to `TrayiDatabaseMigrations` and append it to `ALL_MIGRATIONS`.
  4. Add a migration test in `TrayiDatabaseMigrationTest` verifying all v1 rows survive `1 -> 2` intact.

## 5. Automated Database Verification

Run all persistence, cascade, process-death recovery, vault-isolation, and migration tests via:

```bash
gradle :app:testDebugUnitTest
```

Relevant test suites:
- `RoomTrayiRepositoryTest` — CRUD, deterministic `sequence_number` ordering, file-backed DB close/reopen restart survival, `ON DELETE CASCADE`, `@Upsert` non-cascade update safety, process-death recovery, non-duplicating retries, FK rejection, shared credential alias detection, and raw SQLite table/file zero-secret audit.
- `TrayiDatabaseMigrationTest` — Exported `1.json` schema audit, raw v1 SQLite -> Room open check, explicit non-destructive `Migration(1, 2)` verification, and fail-fast verification confirming destructive fallback is disabled.
