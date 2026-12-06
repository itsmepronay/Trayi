package com.onlinesimpletools.trayi.data.local.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Local-only SQLite database for Trayi.
 *
 * Security & Durability Policies:
 * - Stores ONLY non-secret conversation history, message metadata, provider profile config,
 *   model catalog metadata, and app settings.
 * - API keys and tokens are strictly excluded and kept solely inside EncryptedCredentialVault.
 * - Destructive migrations are intentionally NEVER enabled so user data is never silently wiped.
 * - Schema JSON is exported to `app/schemas/` for explicit migration testing and version control.
 */
@Database(
    entities = [
        ConversationEntity::class,
        MessageEntity::class,
        MessageAttachmentEntity::class,
        ProviderProfileEntity::class,
        ModelCatalogEntity::class,
        AppSettingsEntity::class,
    ],
    version = TrayiDatabase.SCHEMA_VERSION,
    exportSchema = true,
)
abstract class TrayiDatabase : RoomDatabase() {

    abstract fun conversationDao(): ConversationDao
    abstract fun providerProfileDao(): ProviderProfileDao
    abstract fun modelCatalogDao(): ModelCatalogDao
    abstract fun appSettingsDao(): AppSettingsDao

    companion object {
        const val DATABASE_NAME = "trayi_local.db"
        const val SCHEMA_VERSION = 2

        /**
         * Creates the production file-backed Room database with explicit foreign-key enforcement
         * and explicit migrations (never destructive fallback).
         */
        fun create(context: Context): TrayiDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                TrayiDatabase::class.java,
                DATABASE_NAME,
            )
                .addMigrations(*TrayiDatabaseMigrations.ALL_MIGRATIONS)
                .addCallback(ForeignKeyEnforcementCallback)
                .build()
        }

        /**
         * Creates an isolated in-memory Room database for unit and Robolectric tests.
         */
        fun createInMemory(context: Context): TrayiDatabase {
            return Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                TrayiDatabase::class.java,
            )
                .allowMainThreadQueries()
                .addMigrations(*TrayiDatabaseMigrations.ALL_MIGRATIONS)
                .addCallback(ForeignKeyEnforcementCallback)
                .build()
        }

        private val ForeignKeyEnforcementCallback = object : Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                super.onOpen(db)
                db.execSQL("PRAGMA foreign_keys=ON;")
            }
        }
    }
}

/**
 * Central registry for explicit Room schema migrations.
 * Every schema change MUST be appended here and verified with schema-based migration tests—never
 * bypassed with destructive fallbacks.
 */
object TrayiDatabaseMigrations {

    val MIGRATION_1_2: Migration = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `model_catalog` ADD COLUMN `supports_pdf_input` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `model_catalog` ADD COLUMN `supports_audio_input` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "ALTER TABLE `model_catalog` ADD COLUMN `supports_video_input` INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `message_attachments` (
                    `id` TEXT NOT NULL,
                    `message_id` TEXT NOT NULL,
                    `conversation_id` TEXT NOT NULL,
                    `file_name` TEXT NOT NULL,
                    `mime_type` TEXT NOT NULL,
                    `category` TEXT NOT NULL,
                    `size_bytes` INTEGER NOT NULL,
                    `managed_file_path` TEXT,
                    `preview_file_path` TEXT,
                    `extracted_text` TEXT,
                    `derived_image_paths_json` TEXT NOT NULL,
                    `is_truncated` INTEGER NOT NULL,
                    `truncation_note` TEXT,
                    `page_count` INTEGER,
                    `duration_ms` INTEGER,
                    `delivery_summary` TEXT,
                    `created_at_epoch_ms` INTEGER NOT NULL,
                    PRIMARY KEY(`id`),
                    FOREIGN KEY(`message_id`) REFERENCES `messages`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_message_attachments_message_id` ON `message_attachments` (`message_id`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_message_attachments_conversation_id` ON `message_attachments` (`conversation_id`)",
            )
        }
    }

    val ALL_MIGRATIONS: Array<Migration> = arrayOf(
        MIGRATION_1_2,
    )
}
