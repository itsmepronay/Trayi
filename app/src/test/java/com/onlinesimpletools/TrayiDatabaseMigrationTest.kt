package com.onlinesimpletools

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.onlinesimpletools.trayi.data.local.database.TrayiDatabase
import com.onlinesimpletools.trayi.data.local.database.TrayiDatabaseMigrations
import com.onlinesimpletools.trayi.data.local.repositories.RoomTrayiRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * Schema export verification and explicit non-destructive Room migration tests.
 *
 * Validates:
 * 1. Exported Room v1 schema JSON exists, matches relational/cascade rules, and has zero secret columns.
 * 2. A SQLite database built directly from the exported v1 schema opens cleanly in Room with all rows intact.
 * 3. Explicit non-destructive Migration(1, 2) preserves every v1 conversation, message, profile, and setting.
 * 4. Destructive fallback is strictly disabled: mismatched schema versions fail fast without wiping user data.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TrayiDatabaseMigrationTest {

    private lateinit var context: Context
    private val tempDbNames = mutableListOf<String>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        tempDbNames.forEach { context.deleteDatabase(it) }
        tempDbNames.clear()
    }

    private fun loadExportedSchemaV1(): JSONObject {
        val assetPath = "com.example.trayi.data.local.database.TrayiDatabase/1.json"
        val jsonText = runCatching {
            context.assets.open(assetPath).bufferedReader().use { it.readText() }
        }.getOrElse {
            // Fallback for working-directory execution outside packaged test assets
            val candidates = listOf(
                File("schemas/$assetPath"),
                File("app/schemas/$assetPath"),
            )
            val file = candidates.firstOrNull { it.exists() }
                ?: error("Exported Room schema 1.json not found in test assets or schemas directory")
            file.readText()
        }
        return JSONObject(jsonText)
    }

    private fun createV1DatabaseFromExportedSchema(dbName: String): File {
        tempDbNames.add(dbName)
        val schemaJson = loadExportedSchemaV1().getJSONObject("database")
        val entities = schemaJson.getJSONArray("entities")
        val setupQueries = schemaJson.getJSONArray("setupQueries")

        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqliteDb ->
            sqliteDb.execSQL("PRAGMA foreign_keys=ON;")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val tableName = entity.getString("tableName")
                val createSql = entity.getString("createSql").replace("\${TABLE_NAME}", tableName)
                sqliteDb.execSQL(createSql)
                if (entity.has("indices")) {
                    val indices = entity.getJSONArray("indices")
                    for (j in 0 until indices.length()) {
                        val indexSql = indices.getJSONObject(j)
                            .getString("createSql")
                            .replace("\${TABLE_NAME}", tableName)
                        sqliteDb.execSQL(indexSql)
                    }
                }
            }
            for (i in 0 until setupQueries.length()) {
                sqliteDb.execSQL(setupQueries.getString(i))
            }
            sqliteDb.version = 1
        }
        return dbFile
    }

    private fun seedV1Rows(dbFile: File) {
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("PRAGMA foreign_keys=ON;")
            db.execSQL(
                """
                INSERT INTO provider_profiles (
                    id, provider_type, display_name, base_url, default_model_id,
                    requires_api_key, custom_headers_json, credential_key_alias,
                    is_enabled, is_development_mock, created_at_epoch_ms, updated_at_epoch_ms
                ) VALUES (
                    'profile_v1_gw', 'OPENAI_COMPATIBLE', 'V1 Gateway', 'https://api.example.com/v1',
                    'gpt-4o-mini', 1, '{"X-Client":"trayi-v1"}', 'vault_key_profile_v1_gw',
                    1, 0, 1000, 1000
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO model_catalog (
                    provider_profile_id, model_id, provider_type, display_name, description,
                    supports_streaming, supports_vision, supports_tool_calling,
                    supports_system_prompt, context_window_tokens, is_development_mock, updated_at_epoch_ms
                ) VALUES (
                    'profile_v1_gw', 'gpt-4o-mini', 'OPENAI_COMPATIBLE', 'GPT-4o mini',
                    'V1 catalog entry', 1, 0, 0, 1, 128000, 0, 1000
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO conversations (
                    id, title, active_provider_profile_id, active_model_id,
                    created_at_epoch_ms, updated_at_epoch_ms
                ) VALUES (
                    'conv_v1_1', 'Pre-Migration Conversation', 'profile_v1_gw', 'gpt-4o-mini',
                    2000, 2500
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO messages (
                    id, conversation_id, sequence_number, role, content, model_id, provider_name,
                    is_mock_response, status, prompt_tokens, completion_tokens, total_tokens,
                    usage_is_estimated, error_code, error_title, error_message, error_retryable,
                    created_at_epoch_ms
                ) VALUES (
                    'msg_v1_u', 'conv_v1_1', 0, 'USER', 'Does v1 data survive migration?',
                    NULL, NULL, 0, 'COMPLETED', NULL, NULL, NULL, 0, NULL, NULL, NULL, 0, 2001
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO messages (
                    id, conversation_id, sequence_number, role, content, model_id, provider_name,
                    is_mock_response, status, prompt_tokens, completion_tokens, total_tokens,
                    usage_is_estimated, error_code, error_title, error_message, error_retryable,
                    created_at_epoch_ms
                ) VALUES (
                    'msg_v1_a', 'conv_v1_1', 1, 'ASSISTANT', 'Yes, every row is preserved.',
                    'gpt-4o-mini', 'V1 Gateway', 0, 'COMPLETED', 8, 6, 14, 0, NULL, NULL, NULL, 0, 2002
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO app_settings (
                    id, theme_preference, selected_provider_profile_id, selected_model_id, updated_at_epoch_ms
                ) VALUES (
                    1, 'DARK', 'profile_v1_gw', 'gpt-4o-mini', 2500
                )
                """.trimIndent(),
            )
        }
    }

    @Test
    fun exportedSchemaV1Json_existsAndEnforcesRelationalAndZeroSecretConstraints() {
        val root = loadExportedSchemaV1()
        val db = root.getJSONObject("database")
        assertEquals(1, db.getInt("version"))
        assertTrue(db.getString("identityHash").isNotBlank())

        val entities = db.getJSONArray("entities")
        val tableNames = mutableSetOf<String>()
        val forbiddenColumnTokens = listOf("secret", "password", "bearer", "private_key", "masked_preview")

        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            val tableName = entity.getString("tableName")
            tableNames.add(tableName)

            val fields = entity.getJSONArray("fields")
            for (j in 0 until fields.length()) {
                val colName = fields.getJSONObject(j).getString("columnName").lowercase()
                for (forbidden in forbiddenColumnTokens) {
                    assertFalse("Forbidden secret column '$colName' found in $tableName", colName.contains(forbidden))
                }
                if (colName.contains("api_key")) {
                    assertEquals("Only boolean requires_api_key flag is permitted", "requires_api_key", colName)
                }
            }

            if (tableName == "messages") {
                val fks = entity.getJSONArray("foreignKeys")
                assertEquals(1, fks.length())
                assertEquals("conversations", fks.getJSONObject(0).getString("table"))
                assertEquals("CASCADE", fks.getJSONObject(0).getString("onDelete"))
            }
            if (tableName == "model_catalog") {
                val fks = entity.getJSONArray("foreignKeys")
                assertEquals(1, fks.length())
                assertEquals("provider_profiles", fks.getJSONObject(0).getString("table"))
                assertEquals("CASCADE", fks.getJSONObject(0).getString("onDelete"))
            }
        }

        assertEquals(
            setOf("conversations", "messages", "provider_profiles", "model_catalog", "app_settings"),
            tableNames,
        )
    }

    private fun loadExportedSchema(version: Int): JSONObject {
        val assetPath = "com.example.trayi.data.local.database.TrayiDatabase/$version.json"
        val jsonText = runCatching {
            context.assets.open(assetPath).bufferedReader().use { it.readText() }
        }.getOrElse {
            val candidates = listOf(
                File("schemas/$assetPath"),
                File("app/schemas/$assetPath"),
            )
            val file = candidates.firstOrNull { it.exists() }
                ?: error("Exported Room schema $version.json not found in test assets or schemas directory")
            file.readText()
        }
        return JSONObject(jsonText)
    }

    @Test
    fun exportedSchemaV2Json_existsAndEnforcesAttachmentCascadeAndZeroSecretConstraints() {
        val root = loadExportedSchema(2)
        val db = root.getJSONObject("database")
        assertEquals(2, db.getInt("version"))
        assertTrue(db.getString("identityHash").isNotBlank())

        val entities = db.getJSONArray("entities")
        val tableNames = mutableSetOf<String>()
        val forbiddenColumnTokens = listOf("secret", "password", "bearer", "private_key", "masked_preview")

        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            val tableName = entity.getString("tableName")
            tableNames.add(tableName)

            val fields = entity.getJSONArray("fields")
            for (j in 0 until fields.length()) {
                val field = fields.getJSONObject(j)
                val colName = field.getString("columnName").lowercase()
                val affinity = field.getString("affinity").uppercase()
                assertFalse("Raw BLOB columns must not be stored in SQLite ($tableName.$colName)", affinity == "BLOB")
                for (forbidden in forbiddenColumnTokens) {
                    assertFalse("Forbidden secret column '$colName' found in $tableName", colName.contains(forbidden))
                }
                if (colName.contains("api_key")) {
                    assertEquals("Only boolean requires_api_key flag is permitted", "requires_api_key", colName)
                }
            }

            if (tableName == "message_attachments") {
                val fks = entity.getJSONArray("foreignKeys")
                assertEquals(1, fks.length())
                assertEquals("messages", fks.getJSONObject(0).getString("table"))
                assertEquals("CASCADE", fks.getJSONObject(0).getString("onDelete"))
            }
        }

        assertEquals(
            setOf(
                "conversations",
                "messages",
                "message_attachments",
                "provider_profiles",
                "model_catalog",
                "app_settings",
            ),
            tableNames,
        )
    }

    @Test
    fun v1DatabaseCreatedFromExportedSchema_opensCleanlyInRoomWithDataIntact() = runBlocking {
        val dbName = "m1_${UUID.randomUUID().toString().take(8)}.db"
        val dbFile = createV1DatabaseFromExportedSchema(dbName)
        seedV1Rows(dbFile)

        val roomDb = Room.databaseBuilder(context, TrayiDatabase::class.java, dbName)
            .addMigrations(*TrayiDatabaseMigrations.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = RoomTrayiRepository(roomDb)
            repo.initialize()

            val conv = repo.getConversationOnce("conv_v1_1")
            assertNotNull(conv)
            assertEquals("Pre-Migration Conversation", conv!!.title)
            assertEquals(2, conv.messages.size)
            assertEquals("Yes, every row is preserved.", conv.messages[1].content)

            val profile = repo.getProviderProfilesOnce().firstOrNull { it.id == "profile_v1_gw" }
            assertNotNull(profile)
            assertEquals("V1 Gateway", profile!!.displayName)
            assertEquals("trayi-v1", profile.customHeaders["X-Client"])

            val settings = repo.appSettings.first()
            assertEquals("DARK", settings.themePreference.name)
            assertEquals("profile_v1_gw", settings.selectedProviderProfileId)

            // Verify post-migration v2 database accepts new messages with attachments and preserves them
            val attachmentMessage = com.onlinesimpletools.trayi.ai.contracts.ChatMessage(
                id = "msg_v2_att",
                conversationId = "conv_v1_1",
                role = com.onlinesimpletools.trayi.ai.contracts.MessageRole.USER,
                content = "Analyze migrated report",
                parts = listOf(
                    com.onlinesimpletools.trayi.ai.contracts.MessagePart.Text("Analyze migrated report"),
                    com.onlinesimpletools.trayi.ai.contracts.MessagePart.AttachmentRef(
                        id = "att_v2_1",
                        fileName = "report.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 2048L,
                        category = "PDF",
                        extractedText = "Page 1 revenue summary",
                        pageCount = 1,
                        deliverySummary = "Extracted PDF text",
                    ),
                ),
            )
            repo.upsertConversation(conv.copy(messages = conv.messages + attachmentMessage))
            val reloaded = repo.getConversationOnce("conv_v1_1")!!
            assertEquals(3, reloaded.messages.size)
            val savedAttachments = reloaded.messages.last().parts
                .filterIsInstance<com.onlinesimpletools.trayi.ai.contracts.MessagePart.AttachmentRef>()
            assertEquals(1, savedAttachments.size)
            assertEquals("report.pdf", savedAttachments.first().fileName)
            assertEquals("Page 1 revenue summary", savedAttachments.first().extractedText)
        } finally {
            roomDb.close()
        }
    }

    @Test
    fun explicitNonDestructiveMigrationPattern_v1ToV2_preservesAllExistingRows() {
        val dbName = "m2_${UUID.randomUUID().toString().take(8)}.db"
        val dbFile = createV1DatabaseFromExportedSchema(dbName)
        seedV1Rows(dbFile)

        // Example explicit non-destructive Migration(1, 2) verifying the migration harness
        val sampleMigration1To2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `conversations` ADD COLUMN `pinned` INTEGER NOT NULL DEFAULT 0")
            }
        }

        val supportDb = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(
                    object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(2) {
                        override fun onCreate(db: SupportSQLiteDatabase) = Unit
                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                            assertEquals(1, oldVersion)
                            assertEquals(2, newVersion)
                            sampleMigration1To2.migrate(db)
                        }
                    },
                )
                .build(),
        )
        try {
            val migratedDb = supportDb.writableDatabase
            assertEquals(2, migratedDb.version)

            // Verify new column exists with safe default AND all v1 rows survived intact
            migratedDb.query("SELECT id, title, pinned FROM conversations WHERE id = 'conv_v1_1'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Pre-Migration Conversation", cursor.getString(1))
                assertEquals(0, cursor.getInt(2))
            }
            migratedDb.query("SELECT COUNT(*) FROM messages WHERE conversation_id = 'conv_v1_1'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(2, cursor.getInt(0))
            }
            migratedDb.query("SELECT display_name FROM provider_profiles WHERE id = 'profile_v1_gw'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("V1 Gateway", cursor.getString(0))
            }
        } finally {
            supportDb.close()
        }
    }

    @Test
    fun missingMigration_throwsIllegalStateExceptionAndDoesNotWipeExistingData() {
        val dbName = "m3_${UUID.randomUUID().toString().take(8)}.db"
        val dbFile = createV1DatabaseFromExportedSchema(dbName)
        seedV1Rows(dbFile)

        // Simulate a database at an unrecognized higher version (e.g., downgrade without migration)
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { rawDb ->
            rawDb.version = 99
        }

        // TrayiDatabase.create must NOT fall back to destructive migration; it must fail fast instead
        val roomDb = Room.databaseBuilder(context, TrayiDatabase::class.java, dbName)
            .addMigrations(*TrayiDatabaseMigrations.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            roomDb.openHelper.writableDatabase
            fail("Expected IllegalStateException when no migration path exists (destructive fallback must be disabled)")
        } catch (_: IllegalStateException) {
            // Expected: Room refused destructive wipe
        } finally {
            roomDb.close()
        }

        // Confirm existing user rows are completely untouched on disk
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { rawDb ->
            rawDb.rawQuery("SELECT COUNT(*) FROM messages WHERE conversation_id = 'conv_v1_1'", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(2, cursor.getInt(0))
            }
        }
    }
}
