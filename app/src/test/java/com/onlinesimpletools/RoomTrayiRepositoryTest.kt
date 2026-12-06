package com.onlinesimpletools

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.CredentialReference
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.MessageStatus
import com.onlinesimpletools.trayi.ai.contracts.ModelCapabilities
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.contracts.TokenUsage
import com.onlinesimpletools.trayi.ai.providers.mock.DevelopmentMockProvider
import com.onlinesimpletools.trayi.core.security.AndroidKeystoreAesGcmCipher
import com.onlinesimpletools.trayi.core.security.EncryptedCredentialVault
import com.onlinesimpletools.trayi.core.security.EncryptedPayload
import com.onlinesimpletools.trayi.core.security.FileVaultBackingStore
import com.onlinesimpletools.trayi.core.security.VaultCipher
import com.onlinesimpletools.trayi.data.local.database.AppSettings
import com.onlinesimpletools.trayi.data.local.database.MessageEntity
import com.onlinesimpletools.trayi.data.local.database.TrayiDatabase
import com.onlinesimpletools.trayi.data.local.database.TrayiDatabaseMigrations
import com.onlinesimpletools.trayi.data.local.repositories.RoomTrayiRepository
import com.onlinesimpletools.ui.theme.ThemePreference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * End-to-end Room SQLite persistence, cascade delete, process-death recovery,
 * transaction integrity, and vault-only API key isolation tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RoomTrayiRepositoryTest {

    private lateinit var context: Context
    private val openedDatabases = mutableListOf<TrayiDatabase>()
    private val tempDbNames = mutableListOf<String>()
    private val tempDirs = mutableListOf<File>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        openedDatabases.forEach { runCatching { it.close() } }
        openedDatabases.clear()
        tempDbNames.forEach { dbName ->
            context.deleteDatabase(dbName)
        }
        tempDbNames.clear()
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private fun openFileBackedDatabase(dbName: String): TrayiDatabase {
        val db = Room.databaseBuilder(context, TrayiDatabase::class.java, dbName)
            .addMigrations(*TrayiDatabaseMigrations.ALL_MIGRATIONS)
            .addCallback(
                object : RoomDatabase.Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        super.onOpen(db)
                        db.execSQL("PRAGMA foreign_keys=ON;")
                    }
                },
            )
            .allowMainThreadQueries()
            .build()
        openedDatabases.add(db)
        if (!tempDbNames.contains(dbName)) {
            tempDbNames.add(dbName)
        }
        return db
    }

    private fun openInMemoryDatabase(): TrayiDatabase {
        val db = TrayiDatabase.createInMemory(context)
        openedDatabases.add(db)
        return db
    }

    /** Software AES-256-GCM cipher for JVM vault isolation testing without Android Keystore hardware. */
    private class JvmTestAesGcmCipher : VaultCipher {
        override val isHardwareBacked: Boolean = false
        override val algorithmName: String = AndroidKeystoreAesGcmCipher.TRANSFORMATION
        private val secretKey: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        private val secureRandom = SecureRandom()

        override fun encrypt(plaintext: ByteArray): EncryptedPayload {
            val iv = ByteArray(12).also { secureRandom.nextBytes(it) }
            val cipher = Cipher.getInstance(algorithmName)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            return EncryptedPayload(iv = iv, ciphertext = cipher.doFinal(plaintext))
        }

        override fun decrypt(payload: EncryptedPayload): ByteArray {
            val cipher = Cipher.getInstance(algorithmName)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, payload.iv))
            return cipher.doFinal(payload.ciphertext)
        }
    }

    @Test
    fun conversationCrud_orderingRenameModelSwitchAndCascadeDelete() = runBlocking {
        val db = openInMemoryDatabase()
        val repo = RoomTrayiRepository(db)
        repo.initialize()

        val older = repo.createConversation(
            providerProfileId = DevelopmentMockProvider.PROFILE_ID,
            modelId = "mock/trayi-fast",
            title = "Older thread",
        ).copy(updatedAtEpochMs = 1_000L)
        repo.upsertConversation(older)

        val newer = repo.createConversation(
            providerProfileId = DevelopmentMockProvider.PROFILE_ID,
            modelId = "mock/trayi-code",
            title = "Newer thread",
        ).copy(
            updatedAtEpochMs = 5_000L,
            messages = listOf(
                ChatMessage(
                    id = "m_u1",
                    conversationId = "placeholder",
                    role = MessageRole.USER,
                    content = "Explain Room relations",
                    status = MessageStatus.COMPLETED,
                    createdAtEpochMs = 5_000L,
                ),
                ChatMessage(
                    id = "m_a1",
                    conversationId = "placeholder",
                    role = MessageRole.ASSISTANT,
                    content = "Room maps foreign keys with @Relation.",
                    status = MessageStatus.COMPLETED,
                    usage = TokenUsage(10, 12, 22, isEstimated = false),
                    createdAtEpochMs = 5_001L,
                ),
            ),
        )
        val newerFixed = newer.copy(
            messages = newer.messages.map { it.copy(conversationId = newer.id) },
        )
        repo.upsertConversation(newerFixed)

        // Verify rename and model switch preserve message history
        repo.renameConversation(newerFixed.id, "Renamed Room Thread")
        repo.updateConversationActiveModel(newerFixed.id, DevelopmentMockProvider.PROFILE_ID, "mock/trayi-reasoning")

        val loaded = repo.getConversationOnce(newerFixed.id)!!
        assertEquals("Renamed Room Thread", loaded.title)
        assertEquals("mock/trayi-reasoning", loaded.activeModelId)
        assertEquals(2, loaded.messages.size)
        assertEquals(22, loaded.messages[1].usage?.totalTokens)

        // Verify DESC updatedAt ordering
        val all = repo.conversations.first()
        val newerIdx = all.indexOfFirst { it.id == newerFixed.id }
        val olderIdx = all.indexOfFirst { it.id == older.id }
        assertTrue(newerIdx in 0 until olderIdx)

        // Verify FK ON DELETE CASCADE removes child messages when conversation is deleted
        assertEquals(2, db.conversationDao().getMessagesForConversationOnce(newerFixed.id).size)
        repo.deleteConversation(newerFixed.id)
        assertNull(repo.getConversationOnce(newerFixed.id))
        assertEquals(0, db.conversationDao().getMessagesForConversationOnce(newerFixed.id).size)
    }

    @Test
    fun messages_preserveDeterministicOrderEvenWithIdenticalTimestamps() = runBlocking {
        val db = openInMemoryDatabase()
        val repo = RoomTrayiRepository(db)
        repo.initialize()

        val conv = repo.createConversation(
            providerProfileId = DevelopmentMockProvider.PROFILE_ID,
            modelId = "mock/trayi-fast",
            title = "Same Timestamp Ordering",
        )
        val sameTs = 1_750_000_000_000L
        val messages = (1..6).map { index ->
            ChatMessage(
                id = "msg_seq_$index",
                conversationId = conv.id,
                role = if (index % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                content = "Turn #$index",
                status = MessageStatus.COMPLETED,
                createdAtEpochMs = sameTs,
            )
        }
        repo.upsertConversation(conv.copy(messages = messages))

        val loaded = repo.getConversationOnce(conv.id)!!
        assertEquals(listOf("Turn #1", "Turn #2", "Turn #3", "Turn #4", "Turn #5", "Turn #6"), loaded.messages.map { it.content })
    }

    @Test
    fun conversationsProfilesModelsAndSettings_persistAcrossDatabaseCloseAndReopen() = runBlocking {
        val dbName = "r1_${UUID.randomUUID().toString().take(8)}.db"

        // --- Session 1: write full user state and close DB ---
        val db1 = openFileBackedDatabase(dbName)
        val repo1 = RoomTrayiRepository(db1)
        repo1.initialize()

        val customProfile = ProviderProfile(
            id = "profile_custom_gateway",
            displayName = "Corporate Gateway",
            providerType = ProviderType.OPENAI_COMPATIBLE,
            baseUrl = "https://gateway.example.com/v1",
            credentialRef = CredentialReference(
                keyAlias = "vault_key_profile_custom_gateway",
                hasStoredSecret = true,
                maskedPreview = "sk-••••9999",
            ),
            customHeaders = mapOf("X-Team-Id" to "mobile-platform"),
            requiresApiKey = true,
            defaultModelId = "trayi-enterprise-1",
            createdAtEpochMs = 2_000L,
        )
        repo1.upsertProviderProfile(customProfile)

        val customModel = ModelInfo(
            id = "trayi-enterprise-1",
            providerProfileId = customProfile.id,
            providerType = ProviderType.OPENAI_COMPATIBLE,
            displayName = "Trayi Enterprise 1",
            description = "Persisted custom model",
            capabilities = ModelCapabilities(
                supportsStreaming = true,
                supportsVision = true,
                contextWindowTokens = 64_000,
            ),
        )
        repo1.replaceModelsForProfile(customProfile.id, listOf(customModel))

        repo1.updateAppSettings(
            AppSettings(
                themePreference = ThemePreference.DARK,
                selectedProviderProfileId = customProfile.id,
                selectedModelId = customModel.id,
                updatedAtEpochMs = 3_000L,
            ),
        )

        val conv = repo1.createConversation(
            providerProfileId = customProfile.id,
            modelId = customModel.id,
            title = "Persistent Restart Chat",
        )
        repo1.startStreamingTurn(
            conversation = conv,
            userMessage = ChatMessage(
                id = "u_restart",
                conversationId = conv.id,
                role = MessageRole.USER,
                content = "Will you remember this after restart?",
                status = MessageStatus.COMPLETED,
                createdAtEpochMs = 3_010L,
            ),
            assistantPlaceholder = ChatMessage(
                id = "a_restart",
                conversationId = conv.id,
                role = MessageRole.ASSISTANT,
                content = "",
                modelId = customModel.id,
                providerName = customProfile.displayName,
                status = MessageStatus.STREAMING,
                createdAtEpochMs = 3_011L,
            ),
            isRetry = false,
        )
        repo1.updateAssistantMessage(
            conversationId = conv.id,
            message = ChatMessage(
                id = "a_restart",
                conversationId = conv.id,
                role = MessageRole.ASSISTANT,
                content = "Yes, safely persisted in Room SQLite.",
                modelId = customModel.id,
                providerName = customProfile.displayName,
                status = MessageStatus.COMPLETED,
                usage = TokenUsage(12, 8, 20, isEstimated = false),
                createdAtEpochMs = 3_011L,
            ),
            updatedAtEpochMs = 3_050L,
        )

        db1.close()
        openedDatabases.remove(db1)

        // --- Session 2: reopen fresh DB + Repository instance ---
        val db2 = openFileBackedDatabase(dbName)
        val repo2 = RoomTrayiRepository(db2)
        repo2.initialize()

        val restoredSettings = repo2.appSettings.first()
        assertEquals(ThemePreference.DARK, restoredSettings.themePreference)
        assertEquals(customProfile.id, restoredSettings.selectedProviderProfileId)
        assertEquals(customModel.id, restoredSettings.selectedModelId)

        val restoredProfile = repo2.getProviderProfilesOnce().firstOrNull { it.id == customProfile.id }
        assertNotNull(restoredProfile)
        assertEquals("Corporate Gateway", restoredProfile!!.displayName)
        assertEquals("https://gateway.example.com/v1", restoredProfile.baseUrl)
        assertEquals("mobile-platform", restoredProfile.customHeaders["X-Team-Id"])
        // Alias pointer survives, maskedPreview is NOT persisted in SQLite (hydrated from vault at runtime)
        assertEquals("vault_key_profile_custom_gateway", restoredProfile.credentialRef?.keyAlias)
        assertNull(restoredProfile.credentialRef?.maskedPreview)

        val restoredModels = repo2.modelCatalog.first()
        assertTrue(restoredModels.any { it.id == "trayi-enterprise-1" && it.capabilities.supportsVision })

        val restoredConv = repo2.getConversationOnce(conv.id)
        assertNotNull(restoredConv)
        assertEquals("Persistent Restart Chat", restoredConv!!.title)
        assertEquals(2, restoredConv.messages.size)
        assertEquals("Will you remember this after restart?", restoredConv.messages[0].content)
        assertEquals("Yes, safely persisted in Room SQLite.", restoredConv.messages[1].content)
        assertEquals(MessageStatus.COMPLETED, restoredConv.messages[1].status)
    }

    @Test
    fun deletingProviderProfile_cascadesToModelCatalog() = runBlocking {
        val db = openInMemoryDatabase()
        val repo = RoomTrayiRepository(db)
        repo.initialize()

        val profile = ProviderProfile(
            id = "profile_cascade_models",
            displayName = "Temp Gateway",
            providerType = ProviderType.OPENAI_COMPATIBLE,
            baseUrl = "https://temp.example.com/v1",
            defaultModelId = "temp-model-1",
        )
        repo.upsertProviderProfile(profile)
        repo.replaceModelsForProfile(
            profile.id,
            listOf(
                ModelInfo(
                    id = "temp-model-1",
                    providerProfileId = profile.id,
                    providerType = ProviderType.OPENAI_COMPATIBLE,
                    displayName = "Temp Model 1",
                ),
            ),
        )

        assertTrue(repo.modelCatalog.first().any { it.providerProfileId == profile.id })
        // Updating the profile must NOT trigger ON DELETE CASCADE on child model_catalog rows
        repo.upsertProviderProfile(profile.copy(displayName = "Temp Gateway Updated"))
        assertTrue(repo.modelCatalog.first().any { it.providerProfileId == profile.id })

        repo.deleteProviderProfile(profile.id)
        assertTrue(repo.modelCatalog.first().none { it.providerProfileId == profile.id })
    }

    @Test
    fun processDeathRecovery_marksPartialStreamingAsFailedAndRemovesEmptyPlaceholders() = runBlocking {
        val dbName = "r2_${UUID.randomUUID().toString().take(8)}.db"
        val db1 = openFileBackedDatabase(dbName)
        val repo1 = RoomTrayiRepository(db1)
        repo1.initialize()

        val conv = repo1.createConversation(
            providerProfileId = DevelopmentMockProvider.PROFILE_ID,
            modelId = "mock/trayi-fast",
            title = "Interrupted Stream Chat",
        )

        // Simulate a streaming turn that checkpointed partial content and then the OS killed the process
        db1.conversationDao().upsertMessages(
            listOf(
                MessageEntity(
                    id = "m_user_1",
                    conversationId = conv.id,
                    sequenceNumber = 0,
                    role = MessageRole.USER.name,
                    content = "Tell me a long story",
                    modelId = null,
                    providerName = null,
                    isMockResponse = false,
                    status = MessageStatus.COMPLETED.name,
                    promptTokens = null,
                    completionTokens = null,
                    totalTokens = null,
                    usageIsEstimated = false,
                    errorCode = null,
                    errorTitle = null,
                    errorMessage = null,
                    errorRetryable = false,
                    createdAtEpochMs = 100L,
                ),
                MessageEntity(
                    id = "m_partial_streaming",
                    conversationId = conv.id,
                    sequenceNumber = 1,
                    role = MessageRole.ASSISTANT.name,
                    content = "Once upon a time before process death...",
                    modelId = "mock/trayi-fast",
                    providerName = "Development Mock",
                    isMockResponse = true,
                    status = MessageStatus.STREAMING.name,
                    promptTokens = null,
                    completionTokens = null,
                    totalTokens = null,
                    usageIsEstimated = false,
                    errorCode = null,
                    errorTitle = null,
                    errorMessage = null,
                    errorRetryable = false,
                    createdAtEpochMs = 101L,
                ),
                MessageEntity(
                    id = "m_empty_streaming",
                    conversationId = conv.id,
                    sequenceNumber = 2,
                    role = MessageRole.ASSISTANT.name,
                    content = "   ",
                    modelId = "mock/trayi-fast",
                    providerName = "Development Mock",
                    isMockResponse = true,
                    status = MessageStatus.STREAMING.name,
                    promptTokens = null,
                    completionTokens = null,
                    totalTokens = null,
                    usageIsEstimated = false,
                    errorCode = null,
                    errorTitle = null,
                    errorMessage = null,
                    errorRetryable = false,
                    createdAtEpochMs = 102L,
                ),
            ),
        )

        db1.close()
        openedDatabases.remove(db1)

        // Simulate app relaunch
        val db2 = openFileBackedDatabase(dbName)
        val repo2 = RoomTrayiRepository(db2)
        repo2.initialize()

        val recovered = repo2.getConversationOnce(conv.id)!!
        // Empty placeholder deleted, partial content preserved and marked FAILED (never COMPLETED)
        assertEquals(2, recovered.messages.size)
        assertEquals("m_user_1", recovered.messages[0].id)
        assertEquals("m_partial_streaming", recovered.messages[1].id)
        assertEquals(MessageStatus.FAILED, recovered.messages[1].status)
        assertEquals("Once upon a time before process death...", recovered.messages[1].content)
        assertNotNull(recovered.messages[1].error)
        assertTrue(recovered.messages[1].error!!.isRetryable)
    }

    @Test
    fun streamingCheckpointsAndManualRetry_doNotDuplicateMessages() = runBlocking {
        val db = openInMemoryDatabase()
        val repo = RoomTrayiRepository(db)
        repo.initialize()

        val conv = repo.createConversation(
            providerProfileId = DevelopmentMockProvider.PROFILE_ID,
            modelId = "mock/trayi-fast",
            title = "Retry Stability",
        )
        val userMsg = ChatMessage(
            id = "u_retry_1",
            conversationId = conv.id,
            role = MessageRole.USER,
            content = "Prompt once",
            status = MessageStatus.COMPLETED,
            createdAtEpochMs = 100L,
        )
        val firstAssistant = ChatMessage(
            id = "a_retry_1",
            conversationId = conv.id,
            role = MessageRole.ASSISTANT,
            content = "",
            status = MessageStatus.STREAMING,
            createdAtEpochMs = 101L,
        )
        repo.startStreamingTurn(conv, userMsg, firstAssistant, isRetry = false)

        // Multiple streaming checkpoints update the exact same row without inserting duplicates
        repo.updateAssistantMessage(conv.id, firstAssistant.copy(content = "Chunk 1"), 110L)
        repo.updateAssistantMessage(conv.id, firstAssistant.copy(content = "Chunk 1 + Chunk 2"), 120L)
        repo.updateAssistantMessage(
            conv.id,
            firstAssistant.copy(
                content = "Chunk 1 + Chunk 2",
                status = MessageStatus.FAILED,
                error = ProviderError.NetworkFailure("Socket dropped"),
            ),
            130L,
        )

        val afterFail = repo.getConversationOnce(conv.id)!!
        assertEquals(2, afterFail.messages.size)
        assertEquals(MessageStatus.FAILED, afterFail.messages[1].status)

        // Manual retry replaces the failed assistant message and keeps the original user prompt once
        val retryAssistant = ChatMessage(
            id = "a_retry_2",
            conversationId = conv.id,
            role = MessageRole.ASSISTANT,
            content = "",
            status = MessageStatus.STREAMING,
            createdAtEpochMs = 140L,
        )
        repo.startStreamingTurn(conv, userMessage = null, assistantPlaceholder = retryAssistant, isRetry = true)
        repo.updateAssistantMessage(
            conv.id,
            retryAssistant.copy(content = "Complete recovered reply", status = MessageStatus.COMPLETED),
            150L,
        )

        val afterRetry = repo.getConversationOnce(conv.id)!!
        assertEquals(2, afterRetry.messages.size)
        assertEquals("u_retry_1", afterRetry.messages[0].id)
        assertEquals("a_retry_2", afterRetry.messages[1].id)
        assertEquals(MessageStatus.COMPLETED, afterRetry.messages[1].status)
        assertEquals("Complete recovered reply", afterRetry.messages[1].content)
    }

    @Test
    fun foreignKeyConstraint_rejectsOrphanMessageAndHandlesMissingConversationSafely() = runBlocking {
        val db = openInMemoryDatabase()
        val repo = RoomTrayiRepository(db)
        repo.initialize()

        // Direct insert of a message with a non-existent conversation_id must fail due to FK constraint
        try {
            db.conversationDao().upsertMessage(
                MessageEntity(
                    id = "orphan_msg",
                    conversationId = "non_existent_conv_id",
                    sequenceNumber = 0,
                    role = MessageRole.USER.name,
                    content = "Should be rejected by FK",
                    modelId = null,
                    providerName = null,
                    isMockResponse = false,
                    status = MessageStatus.COMPLETED.name,
                    promptTokens = null,
                    completionTokens = null,
                    totalTokens = null,
                    usageIsEstimated = false,
                    errorCode = null,
                    errorTitle = null,
                    errorMessage = null,
                    errorRetryable = false,
                    createdAtEpochMs = 100L,
                ),
            )
            fail("Expected SQLiteConstraintException when inserting message with invalid foreign key")
        } catch (_: SQLiteConstraintException) {
            // Expected
        }

        // Repository update on a deleted/missing conversation fails safely without creating orphans
        repo.updateAssistantMessage(
            conversationId = "deleted_conv_id",
            message = ChatMessage(
                id = "orphan_assistant",
                conversationId = "deleted_conv_id",
                role = MessageRole.ASSISTANT,
                content = "Ignored safely",
                status = MessageStatus.CANCELLED,
            ),
            updatedAtEpochMs = 200L,
        )
        assertEquals(0, db.conversationDao().getMessagesForConversationOnce("deleted_conv_id").size)
    }

    @Test
    fun apiKeysAndSecretHeaders_neverAppearInSqliteTablesOrRawDatabaseFile() = runBlocking {
        val dbName = "r3_${UUID.randomUUID().toString().take(8)}.db"
        val vaultDir = File(context.cacheDir, "v3_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        tempDirs.add(vaultDir)

        val secretApiKey = "sk-trayi-vault-only-secret-9988776655"
        val leakedHeaderSecret = "Bearer super-secret-header-token-443322"

        val vault = EncryptedCredentialVault(
            cipher = JvmTestAesGcmCipher(),
            backingStore = FileVaultBackingStore(File(vaultDir, "trayi_encrypted_vault_test.json")),
        )
        val credRef = vault.storeKey("vault_key_profile_audit", secretApiKey.toCharArray())

        val db = openFileBackedDatabase(dbName)
        val repo = RoomTrayiRepository(db)
        repo.initialize()

        // Attempt to persist a profile referencing the vault alias AND passing both safe & secret custom headers
        // (simulating defense-in-depth at the persistence mapper layer even if UI validation were bypassed)
        repo.upsertProviderProfile(
            ProviderProfile(
                id = "profile_audit",
                displayName = "Audit Gateway",
                providerType = ProviderType.OPENAI_COMPATIBLE,
                baseUrl = "https://api.example.com/v1",
                credentialRef = credRef,
                customHeaders = mapOf(
                    "X-Safe-Org" to "team-security",
                    "Authorization" to leakedHeaderSecret,
                    "X-Api-Key" to secretApiKey,
                    "X-Custom-Leak" to secretApiKey,
                ),
                defaultModelId = "gpt-4o-mini",
            ),
        )

        // Force WAL flush and close so all SQLite pages are written to the main database file
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").close()
        db.close()
        openedDatabases.remove(db)

        // 1. Inspect raw SQLite provider_profiles table directly
        val dbFile = context.getDatabasePath(dbName)
        assertTrue(dbFile.exists())
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { rawDb ->
            rawDb.rawQuery("SELECT * FROM provider_profiles WHERE id = ?", arrayOf("profile_audit")).use { cursor ->
                assertTrue(cursor.moveToFirst())
                val colNames = cursor.columnNames.toSet()
                assertFalse(colNames.any { it.contains("api_key") && it != "requires_api_key" })
                assertFalse(colNames.any { it.contains("secret") || it.contains("preview") || it.contains("token") })

                val headersJson = cursor.getString(cursor.getColumnIndexOrThrow("custom_headers_json"))
                assertTrue(headersJson.contains("X-Safe-Org"))
                assertFalse(headersJson.contains("Authorization"))
                assertFalse(headersJson.contains("X-Api-Key"))
                assertFalse(headersJson.contains(secretApiKey))
                assertFalse(headersJson.contains(leakedHeaderSecret))
            }
        }

        // 2. Scan raw SQLite file bytes (+ WAL/SHM if present) for zero secret leakage
        val relatedFiles = listOf(
            dbFile,
            File("${dbFile.absolutePath}-wal"),
            File("${dbFile.absolutePath}-shm"),
        ).filter { it.exists() }
        for (file in relatedFiles) {
            val content = file.readBytes().toString(Charsets.UTF_8)
            assertFalse("Raw API key leaked into ${file.name}", content.contains(secretApiKey))
            assertFalse("Secret header value leaked into ${file.name}", content.contains(leakedHeaderSecret))
            assertFalse("Masked preview leaked into ${file.name}", content.contains(credRef.maskedPreview!!))
        }
    }

    @Test
    fun sharedCredentialAliasCheck_accuratelyDistinguishesSharedAndUniqueAliases() = runBlocking {
        val db = openInMemoryDatabase()
        val repo = RoomTrayiRepository(db)
        repo.initialize()

        val profileA = ProviderProfile(
            id = "profile_alias_a",
            displayName = "Alias A",
            providerType = ProviderType.OPENAI_COMPATIBLE,
            baseUrl = "https://api.example.com/v1",
            credentialRef = CredentialReference("vault_key_shared_1", hasStoredSecret = true),
            defaultModelId = "gpt-4o-mini",
        )
        repo.upsertProviderProfile(profileA)
        assertFalse(repo.isCredentialAliasShared("vault_key_shared_1", excludeProfileId = "profile_alias_a"))

        repo.upsertProviderProfile(profileA.copy(id = "profile_alias_b", displayName = "Alias B"))
        assertTrue(repo.isCredentialAliasShared("vault_key_shared_1", excludeProfileId = "profile_alias_a"))
        assertTrue(repo.isCredentialAliasShared("vault_key_shared_1", excludeProfileId = "profile_alias_b"))
    }

    @Test
    fun geminiProfileVaultIntegration_neverPersistsApiKeyInRoomOrSqliteBytes() = runBlocking {
        val dbName = "r4_${UUID.randomUUID().toString().take(8)}.db"
        val vaultDir = File(context.cacheDir, "v4_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        tempDirs.add(vaultDir)

        val fakeGeminiKey = "AIzaSyFakeRoomVaultAuditKey9876543210xyz"
        val vault = EncryptedCredentialVault(
            cipher = JvmTestAesGcmCipher(),
            backingStore = FileVaultBackingStore(File(vaultDir, "trayi_gemini_vault.json")),
        )
        val credRef = vault.storeKey("vault_key_profile_gemini_blueprint", fakeGeminiKey.toCharArray())

        val db = openFileBackedDatabase(dbName)
        val repo = RoomTrayiRepository(db)
        repo.initialize()

        repo.upsertProviderProfile(
            ProviderProfile(
                id = "profile_gemini_blueprint",
                displayName = "Google Gemini",
                providerType = ProviderType.GEMINI,
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                credentialRef = credRef,
                customHeaders = mapOf(
                    "x-goog-api-key" to fakeGeminiKey,
                    "X-Safe-Trace" to "gemini-audit",
                ),
                defaultModelId = "gemini-2.5-flash",
            ),
        )

        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").close()
        db.close()
        openedDatabases.remove(db)

        val dbFile = context.getDatabasePath(dbName)
        assertTrue(dbFile.exists())
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { rawDb ->
            rawDb.rawQuery(
                "SELECT provider_type, credential_key_alias, custom_headers_json FROM provider_profiles WHERE id = ?",
                arrayOf("profile_gemini_blueprint"),
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(ProviderType.GEMINI.name, cursor.getString(0))
                assertEquals("vault_key_profile_gemini_blueprint", cursor.getString(1))
                val headersJson = cursor.getString(2)
                assertTrue(headersJson.contains("X-Safe-Trace"))
                assertFalse(headersJson.contains("x-goog-api-key", ignoreCase = true))
                assertFalse(headersJson.contains(fakeGeminiKey))
            }
        }

        val relatedFiles = listOf(
            dbFile,
            File("${dbFile.absolutePath}-wal"),
            File("${dbFile.absolutePath}-shm"),
        ).filter { it.exists() }
        for (file in relatedFiles) {
            val content = file.readBytes().toString(Charsets.UTF_8)
            assertFalse("Gemini API key leaked into ${file.name}", content.contains(fakeGeminiKey))
            assertFalse("Gemini masked preview leaked into ${file.name}", content.contains(credRef.maskedPreview!!))
        }
    }

    @Test
    fun anthropicProfileVaultIntegration_neverPersistsApiKeyInRoomAndPreservesCachedModelsAcrossRestart() = runBlocking {
        val dbName = "r5_${UUID.randomUUID().toString().take(8)}.db"
        val vaultDir = File(context.cacheDir, "v5_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        tempDirs.add(vaultDir)

        val fakeClaudeKey = "sk-ant-api03-FakeRoomVaultAuditKey9876543210xyz"
        val vault = EncryptedCredentialVault(
            cipher = JvmTestAesGcmCipher(),
            backingStore = FileVaultBackingStore(File(vaultDir, "trayi_anthropic_vault.json")),
        )
        val credRef = vault.storeKey("vault_key_profile_anthropic_blueprint", fakeClaudeKey.toCharArray())

        val db1 = openFileBackedDatabase(dbName)
        val repo1 = RoomTrayiRepository(db1)
        repo1.initialize()

        repo1.upsertProviderProfile(
            ProviderProfile(
                id = "profile_anthropic_blueprint",
                displayName = "Anthropic Claude",
                providerType = ProviderType.ANTHROPIC,
                baseUrl = "https://api.anthropic.com",
                credentialRef = credRef,
                customHeaders = mapOf(
                    "x-api-key" to fakeClaudeKey,
                    "anthropic-version" to "2023-06-01",
                    "anthropic-beta" to "experimental-beta",
                    "X-Safe-Trace" to "claude-audit",
                ),
                defaultModelId = "claude-sonnet-4-20250514",
            ),
        )
        repo1.replaceModelsForProfile(
            "profile_anthropic_blueprint",
            listOf(
                ModelInfo(
                    id = "claude-opus-4-20250514",
                    providerProfileId = "profile_anthropic_blueprint",
                    providerType = ProviderType.ANTHROPIC,
                    displayName = "Claude Opus 4",
                    description = "Discovered from Anthropic Models API.",
                    capabilities = ModelCapabilities(
                        supportsStreaming = true,
                        supportsVision = false,
                        supportsToolCalling = false,
                        supportsSystemPrompt = true,
                    ),
                ),
                ModelInfo(
                    id = "claude-sonnet-4-20250514",
                    providerProfileId = "profile_anthropic_blueprint",
                    providerType = ProviderType.ANTHROPIC,
                    displayName = "Claude Sonnet 4",
                    description = "Discovered from Anthropic Models API.",
                    capabilities = ModelCapabilities(
                        supportsStreaming = true,
                        supportsVision = false,
                        supportsToolCalling = false,
                        supportsSystemPrompt = true,
                    ),
                ),
            ),
        )

        db1.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").close()
        db1.close()
        openedDatabases.remove(db1)

        // 1. Inspect raw SQLite rows and raw bytes for zero secret leakage
        val dbFile = context.getDatabasePath(dbName)
        assertTrue(dbFile.exists())
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { rawDb ->
            rawDb.rawQuery(
                "SELECT provider_type, credential_key_alias, custom_headers_json FROM provider_profiles WHERE id = ?",
                arrayOf("profile_anthropic_blueprint"),
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(ProviderType.ANTHROPIC.name, cursor.getString(0))
                assertEquals("vault_key_profile_anthropic_blueprint", cursor.getString(1))
                val headersJson = cursor.getString(2)
                assertTrue(headersJson.contains("X-Safe-Trace"))
                assertFalse(headersJson.contains("x-api-key", ignoreCase = true))
                assertFalse(headersJson.contains("anthropic-version", ignoreCase = true))
                assertFalse(headersJson.contains("anthropic-beta", ignoreCase = true))
                assertFalse(headersJson.contains(fakeClaudeKey))
            }
        }

        val relatedFiles = listOf(
            dbFile,
            File("${dbFile.absolutePath}-wal"),
            File("${dbFile.absolutePath}-shm"),
        ).filter { it.exists() }
        for (file in relatedFiles) {
            val content = file.readBytes().toString(Charsets.UTF_8)
            assertFalse("Anthropic API key leaked into ${file.name}", content.contains(fakeClaudeKey))
            assertFalse("Anthropic masked preview leaked into ${file.name}", content.contains(credRef.maskedPreview!!))
        }

        // 2. Reopen database and confirm cached Claude models persist across restart
        val db2 = openFileBackedDatabase(dbName)
        val repo2 = RoomTrayiRepository(db2)
        repo2.initialize()
        val cachedClaudeModels = repo2.modelCatalog.first().filter { it.providerProfileId == "profile_anthropic_blueprint" }
        assertEquals(2, cachedClaudeModels.size)
        assertTrue(cachedClaudeModels.any { it.id == "claude-opus-4-20250514" && it.displayName == "Claude Opus 4" })
    }

    @Test
    fun openRouterProfileVaultIntegration_neverPersistsApiKeyInRoomAndPreservesCachedModelsAcrossRestart() = runBlocking {
        val dbName = "r6_${UUID.randomUUID().toString().take(8)}.db"
        val vaultDir = File(context.cacheDir, "v6_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        tempDirs.add(vaultDir)

        val fakeOpenRouterKey = "sk-or-v1-FakeRoomVaultAuditKey9876543210xyz12345"
        val vault = EncryptedCredentialVault(
            cipher = JvmTestAesGcmCipher(),
            backingStore = FileVaultBackingStore(File(vaultDir, "trayi_openrouter_vault.json")),
        )
        val credRef = vault.storeKey("vault_key_profile_openrouter_blueprint", fakeOpenRouterKey.toCharArray())

        val db1 = openFileBackedDatabase(dbName)
        val repo1 = RoomTrayiRepository(db1)
        repo1.initialize()

        repo1.upsertProviderProfile(
            ProviderProfile(
                id = "profile_openrouter_blueprint",
                displayName = "OpenRouter",
                providerType = ProviderType.OPENROUTER,
                baseUrl = "https://openrouter.ai/api/v1",
                credentialRef = credRef,
                customHeaders = mapOf(
                    "Authorization" to "Bearer $fakeOpenRouterKey",
                    "HTTP-Referer" to "https://my-client.example.org",
                    "X-OpenRouter-Title" to "Trayi",
                ),
                defaultModelId = "openrouter/auto",
            ),
        )
        repo1.replaceModelsForProfile(
            "profile_openrouter_blueprint",
            listOf(
                ModelInfo(
                    id = "anthropic/claude-3.5-sonnet",
                    providerProfileId = "profile_openrouter_blueprint",
                    providerType = ProviderType.OPENROUTER,
                    displayName = "Anthropic: Claude 3.5 Sonnet",
                    description = "$3.00/M in · $15.00/M out",
                    capabilities = ModelCapabilities(
                        supportsStreaming = true,
                        supportsVision = true,
                        supportsToolCalling = true,
                        supportsSystemPrompt = true,
                        contextWindowTokens = 200_000,
                    ),
                ),
                ModelInfo(
                    id = "openai/gpt-4o-mini",
                    providerProfileId = "profile_openrouter_blueprint",
                    providerType = ProviderType.OPENROUTER,
                    displayName = "OpenAI: GPT-4o Mini",
                    description = "$0.15/M in · $0.60/M out",
                    capabilities = ModelCapabilities(
                        supportsStreaming = true,
                        supportsVision = false,
                        supportsToolCalling = false,
                        supportsSystemPrompt = true,
                        contextWindowTokens = 128_000,
                    ),
                ),
            ),
        )

        db1.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").close()
        db1.close()
        openedDatabases.remove(db1)

        // 1. Inspect raw SQLite rows and raw DB/WAL/SHM bytes for zero secret leakage
        val dbFile = context.getDatabasePath(dbName)
        assertTrue(dbFile.exists())
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { rawDb ->
            rawDb.rawQuery(
                "SELECT provider_type, credential_key_alias, custom_headers_json FROM provider_profiles WHERE id = ?",
                arrayOf("profile_openrouter_blueprint"),
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(ProviderType.OPENROUTER.name, cursor.getString(0))
                assertEquals("vault_key_profile_openrouter_blueprint", cursor.getString(1))
                val headersJson = cursor.getString(2)
                assertTrue(headersJson.contains("HTTP-Referer"))
                assertTrue(headersJson.contains("X-OpenRouter-Title"))
                assertFalse(headersJson.contains("Authorization", ignoreCase = true))
                assertFalse(headersJson.contains(fakeOpenRouterKey))
            }
        }

        val relatedFiles = listOf(
            dbFile,
            File("${dbFile.absolutePath}-wal"),
            File("${dbFile.absolutePath}-shm"),
        ).filter { it.exists() }
        for (file in relatedFiles) {
            val content = file.readBytes().toString(Charsets.UTF_8)
            assertFalse("OpenRouter API key leaked into ${file.name}", content.contains(fakeOpenRouterKey))
            assertFalse("OpenRouter masked preview leaked into ${file.name}", content.contains(credRef.maskedPreview!!))
        }

        // 2. Reopen database and confirm cached OpenRouter models persist across restart
        val db2 = openFileBackedDatabase(dbName)
        val repo2 = RoomTrayiRepository(db2)
        repo2.initialize()
        val cachedModels = repo2.modelCatalog.first().filter { it.providerProfileId == "profile_openrouter_blueprint" }
        assertEquals(2, cachedModels.size)
        val cachedClaude = cachedModels.first { it.id == "anthropic/claude-3.5-sonnet" }
        assertEquals("Anthropic: Claude 3.5 Sonnet", cachedClaude.displayName)
        assertTrue(cachedClaude.capabilities.supportsVision)
        assertTrue(cachedClaude.capabilities.supportsToolCalling)
        assertEquals(200_000, cachedClaude.capabilities.contextWindowTokens)
    }

    @Test
    fun ollamaProfileVaultIntegration_neverPersistsOptionalProxyKeyInRoomAndPreservesCachedModelsAcrossRestart() = runBlocking {
        val dbName = "r7_${UUID.randomUUID().toString().take(8)}.db"
        val vaultDir = File(context.cacheDir, "v7_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        tempDirs.add(vaultDir)

        val fakeProxyToken = "ollama-proxy-secret-token-9876543210xyz"
        val vault = EncryptedCredentialVault(
            cipher = JvmTestAesGcmCipher(),
            backingStore = FileVaultBackingStore(File(vaultDir, "trayi_ollama_vault.json")),
        )
        val credRef = vault.storeKey("vault_key_profile_ollama_blueprint", fakeProxyToken.toCharArray())

        val db1 = openFileBackedDatabase(dbName)
        val repo1 = RoomTrayiRepository(db1)
        repo1.initialize()

        repo1.upsertProviderProfile(
            ProviderProfile(
                id = "profile_ollama_blueprint",
                displayName = "Private Ollama Proxy",
                providerType = ProviderType.OLLAMA,
                baseUrl = "https://ollama.private-host.example.com",
                credentialRef = credRef,
                customHeaders = mapOf(
                    "Authorization" to "Bearer $fakeProxyToken",
                    "X-Client-Node" to "pixel-test",
                ),
                requiresApiKey = false,
                defaultModelId = "llama3.2:latest",
            ),
        )
        repo1.replaceModelsForProfile(
            "profile_ollama_blueprint",
            listOf(
                ModelInfo(
                    id = "llama3.2:latest",
                    providerProfileId = "profile_ollama_blueprint",
                    providerType = ProviderType.OLLAMA,
                    displayName = "llama3.2:latest",
                    description = "Local Ollama model · 3.2B · Q4_K_M · 2.0 GB",
                    capabilities = ModelCapabilities(
                        supportsStreaming = true,
                        supportsVision = false,
                        supportsToolCalling = false,
                        supportsSystemPrompt = true,
                        contextWindowTokens = null,
                    ),
                ),
                ModelInfo(
                    id = "qwen2.5-coder:7b-instruct-q4_K_M",
                    providerProfileId = "profile_ollama_blueprint",
                    providerType = ProviderType.OLLAMA,
                    displayName = "qwen2.5-coder:7b-instruct-q4_K_M",
                    description = "Local Ollama model · 7B · Q4_K_M · 4.5 GB",
                    capabilities = ModelCapabilities(
                        supportsStreaming = true,
                        supportsVision = false,
                        supportsToolCalling = false,
                        supportsSystemPrompt = true,
                        contextWindowTokens = null,
                    ),
                ),
            ),
        )

        db1.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").close()
        db1.close()
        openedDatabases.remove(db1)

        // 1. Inspect raw SQLite rows and raw DB/WAL/SHM bytes for zero proxy-token leakage
        val dbFile = context.getDatabasePath(dbName)
        assertTrue(dbFile.exists())
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { rawDb ->
            rawDb.rawQuery(
                "SELECT provider_type, credential_key_alias, custom_headers_json FROM provider_profiles WHERE id = ?",
                arrayOf("profile_ollama_blueprint"),
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(ProviderType.OLLAMA.name, cursor.getString(0))
                assertEquals("vault_key_profile_ollama_blueprint", cursor.getString(1))
                val headersJson = cursor.getString(2)
                assertTrue(headersJson.contains("X-Client-Node"))
                assertFalse(headersJson.contains("Authorization", ignoreCase = true))
                assertFalse(headersJson.contains(fakeProxyToken))
            }
        }

        val relatedFiles = listOf(
            dbFile,
            File("${dbFile.absolutePath}-wal"),
            File("${dbFile.absolutePath}-shm"),
        ).filter { it.exists() }
        for (file in relatedFiles) {
            val content = file.readBytes().toString(Charsets.UTF_8)
            assertFalse("Ollama optional proxy token leaked into ${file.name}", content.contains(fakeProxyToken))
            assertFalse("Ollama masked preview leaked into ${file.name}", content.contains(credRef.maskedPreview!!))
        }

        // 2. Reopen database and confirm exact tagged Ollama models persist across restart
        val db2 = openFileBackedDatabase(dbName)
        val repo2 = RoomTrayiRepository(db2)
        repo2.initialize()
        val cachedOllamaModels = repo2.modelCatalog.first().filter { it.providerProfileId == "profile_ollama_blueprint" }
        assertEquals(2, cachedOllamaModels.size)
        assertTrue(cachedOllamaModels.any { it.id == "llama3.2:latest" && !it.capabilities.supportsVision })
        assertTrue(cachedOllamaModels.any { it.id == "qwen2.5-coder:7b-instruct-q4_K_M" && !it.capabilities.supportsToolCalling })
    }

    @Test
    fun openAiProfileVaultIntegration_neverPersistsApiKeyAllowsOrgProjectHeadersAndPreservesCachedModelsAcrossRestart() = runBlocking {
        val dbName = "r8_${UUID.randomUUID().toString().take(8)}.db"
        val vaultDir = File(context.cacheDir, "v8_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        tempDirs.add(vaultDir)

        val fakeOpenAiKey = "sk-proj-FakeRoomVaultAuditKey9876543210xyz12345"
        val vault = EncryptedCredentialVault(
            cipher = JvmTestAesGcmCipher(),
            backingStore = FileVaultBackingStore(File(vaultDir, "trayi_openai_vault.json")),
        )
        val credRef = vault.storeKey("vault_key_profile_openai_blueprint", fakeOpenAiKey.toCharArray())

        val db1 = openFileBackedDatabase(dbName)
        val repo1 = RoomTrayiRepository(db1)
        repo1.initialize()

        repo1.upsertProviderProfile(
            ProviderProfile(
                id = "profile_openai_blueprint",
                displayName = "OpenAI",
                providerType = ProviderType.OPENAI,
                baseUrl = "https://api.openai.com/v1",
                credentialRef = credRef,
                customHeaders = mapOf(
                    "Authorization" to "Bearer $fakeOpenAiKey",
                    "OpenAI-Organization" to "org-trayi-room",
                    "OpenAI-Project" to "proj_trayi_room",
                ),
                defaultModelId = "gpt-4.1-mini",
            ),
        )
        repo1.replaceModelsForProfile(
            "profile_openai_blueprint",
            listOf(
                ModelInfo(
                    id = "gpt-4.1-mini",
                    providerProfileId = "profile_openai_blueprint",
                    providerType = ProviderType.OPENAI,
                    displayName = "gpt-4.1-mini",
                    description = "Discovered from OpenAI Models API · Owner: system",
                    capabilities = ModelCapabilities(
                        supportsStreaming = true,
                        supportsVision = false,
                        supportsToolCalling = false,
                        supportsSystemPrompt = true,
                        contextWindowTokens = null,
                    ),
                ),
                ModelInfo(
                    id = "o4-mini",
                    providerProfileId = "profile_openai_blueprint",
                    providerType = ProviderType.OPENAI,
                    displayName = "o4-mini",
                    description = "Discovered from OpenAI Models API · Owner: system",
                    capabilities = ModelCapabilities(
                        supportsStreaming = true,
                        supportsVision = false,
                        supportsToolCalling = false,
                        supportsSystemPrompt = true,
                        contextWindowTokens = null,
                    ),
                ),
            ),
        )

        db1.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").close()
        db1.close()
        openedDatabases.remove(db1)

        // 1. Inspect raw SQLite rows and raw DB/WAL/SHM bytes for zero API key leakage
        val dbFile = context.getDatabasePath(dbName)
        assertTrue(dbFile.exists())
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { rawDb ->
            rawDb.rawQuery(
                "SELECT provider_type, credential_key_alias, custom_headers_json FROM provider_profiles WHERE id = ?",
                arrayOf("profile_openai_blueprint"),
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(ProviderType.OPENAI.name, cursor.getString(0))
                assertEquals("vault_key_profile_openai_blueprint", cursor.getString(1))
                val headersJson = cursor.getString(2)
                assertTrue(headersJson.contains("OpenAI-Organization"))
                assertTrue(headersJson.contains("org-trayi-room"))
                assertTrue(headersJson.contains("OpenAI-Project"))
                assertTrue(headersJson.contains("proj_trayi_room"))
                assertFalse(headersJson.contains("Authorization", ignoreCase = true))
                assertFalse(headersJson.contains(fakeOpenAiKey))
            }
        }

        val relatedFiles = listOf(
            dbFile,
            File("${dbFile.absolutePath}-wal"),
            File("${dbFile.absolutePath}-shm"),
        ).filter { it.exists() }
        for (file in relatedFiles) {
            val content = file.readBytes().toString(Charsets.UTF_8)
            assertFalse("OpenAI API key leaked into ${file.name}", content.contains(fakeOpenAiKey))
            assertFalse("OpenAI masked preview leaked into ${file.name}", content.contains(credRef.maskedPreview!!))
        }

        // 2. Reopen database and confirm cached OpenAI models persist across restart
        val db2 = openFileBackedDatabase(dbName)
        val repo2 = RoomTrayiRepository(db2)
        repo2.initialize()
        val cachedOpenAiModels = repo2.modelCatalog.first().filter { it.providerProfileId == "profile_openai_blueprint" }
        assertEquals(2, cachedOpenAiModels.size)
        assertTrue(cachedOpenAiModels.any { it.id == "gpt-4.1-mini" && !it.capabilities.supportsVision })
        assertTrue(cachedOpenAiModels.any { it.id == "o4-mini" && !it.capabilities.supportsToolCalling })
    }
}
