package com.example.trayi.data.local.database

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
        const val SCHEMA_VERSION = 1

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
 * Future schema changes (e.g., MIGRATION_1_2) MUST be appended here and verified with
 * schema-based migration tests—never bypassed with destructive fallbacks.
 */
object TrayiDatabaseMigrations {
    val ALL_MIGRATIONS: Array<Migration> = emptyArray()
}
