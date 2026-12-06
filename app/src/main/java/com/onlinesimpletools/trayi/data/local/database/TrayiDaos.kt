package com.onlinesimpletools.trayi.data.local.database

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {

    @Transaction
    @Query("SELECT * FROM conversations ORDER BY updated_at_epoch_ms DESC, created_at_epoch_ms DESC")
    fun observeConversationsWithMessages(): Flow<List<ConversationWithMessages>>

    @Transaction
    @Query("SELECT * FROM conversations ORDER BY updated_at_epoch_ms DESC, created_at_epoch_ms DESC")
    suspend fun getAllConversationsWithMessagesOnce(): List<ConversationWithMessages>

    @Transaction
    @Query("SELECT * FROM conversations WHERE id = :conversationId LIMIT 1")
    suspend fun getConversationWithMessagesOnce(conversationId: String): ConversationWithMessages?

    @Query("SELECT COUNT(*) FROM conversations")
    suspend fun countConversations(): Int

    @Upsert
    suspend fun upsertConversation(conversation: ConversationEntity)

    @Query("UPDATE conversations SET title = :title, updated_at_epoch_ms = :updatedAtEpochMs WHERE id = :conversationId")
    suspend fun renameConversation(conversationId: String, title: String, updatedAtEpochMs: Long)

    @Query("UPDATE conversations SET active_provider_profile_id = :profileId, active_model_id = :modelId WHERE id = :conversationId")
    suspend fun updateActiveModel(conversationId: String, profileId: String, modelId: String)

    @Query("UPDATE conversations SET updated_at_epoch_ms = :updatedAtEpochMs WHERE id = :conversationId")
    suspend fun touchConversation(conversationId: String, updatedAtEpochMs: Long)

    @Query("DELETE FROM conversations WHERE id = :conversationId")
    suspend fun deleteConversationById(conversationId: String)

    @Query("DELETE FROM conversations")
    suspend fun deleteAllConversations()

    @Query("SELECT * FROM messages WHERE conversation_id = :conversationId ORDER BY sequence_number ASC, created_at_epoch_ms ASC")
    suspend fun getMessagesForConversationOnce(conversationId: String): List<MessageEntity>

    @Query("SELECT COALESCE(MAX(sequence_number), 0) FROM messages WHERE conversation_id = :conversationId")
    suspend fun getMaxSequenceNumber(conversationId: String): Long

    @Upsert
    suspend fun upsertMessage(message: MessageEntity)

    @Upsert
    suspend fun upsertMessages(messages: List<MessageEntity>)

    @Query(
        """
        UPDATE messages
        SET content = :content,
            status = :status,
            prompt_tokens = :promptTokens,
            completion_tokens = :completionTokens,
            total_tokens = :totalTokens,
            usage_is_estimated = :usageIsEstimated,
            error_code = :errorCode,
            error_title = :errorTitle,
            error_message = :errorMessage,
            error_retryable = :errorRetryable
        WHERE id = :messageId AND conversation_id = :conversationId
        """,
    )
    suspend fun updateMessageState(
        conversationId: String,
        messageId: String,
        content: String,
        status: String,
        promptTokens: Int?,
        completionTokens: Int?,
        totalTokens: Int?,
        usageIsEstimated: Boolean,
        errorCode: String?,
        errorTitle: String?,
        errorMessage: String?,
        errorRetryable: Boolean,
    ): Int

    @Query("DELETE FROM messages WHERE id = :messageId AND conversation_id = :conversationId")
    suspend fun deleteMessageById(conversationId: String, messageId: String)

    @Query("DELETE FROM messages WHERE conversation_id = :conversationId")
    suspend fun deleteMessagesForConversation(conversationId: String)

    @Upsert
    suspend fun upsertAttachments(attachments: List<MessageAttachmentEntity>)

    @Query("SELECT * FROM message_attachments WHERE message_id = :messageId ORDER BY created_at_epoch_ms ASC")
    suspend fun getAttachmentsForMessageOnce(messageId: String): List<MessageAttachmentEntity>

    @Query("DELETE FROM message_attachments WHERE message_id = :messageId")
    suspend fun deleteAttachmentsForMessage(messageId: String)

    /**
     * Process-death recovery: removes empty abandoned STREAMING placeholders so blank
     * assistant bubbles never linger after a crash or process kill.
     */
    @Query("DELETE FROM messages WHERE status = 'STREAMING' AND TRIM(content) = ''")
    suspend fun deleteEmptyStreamingMessages(): Int

    /**
     * Process-death recovery: transitions any non-empty STREAMING checkpoint left behind
     * by an abrupt process termination into FAILED (INCOMPLETE), never COMPLETED.
     */
    @Query(
        """
        UPDATE messages
        SET status = 'FAILED',
            error_code = 'ERR_INTERRUPTED_PROCESS_DEATH',
            error_title = 'Response interrupted',
            error_message = 'Generation stopped unexpectedly before completion. Partial output was preserved as incomplete.',
            error_retryable = 1
        WHERE status = 'STREAMING' AND TRIM(content) != ''
        """,
    )
    suspend fun markInterruptedStreamingMessagesAsFailed(): Int
}

@Dao
interface ProviderProfileDao {

    @Query("SELECT * FROM provider_profiles ORDER BY is_development_mock DESC, created_at_epoch_ms ASC")
    fun observeProviderProfiles(): Flow<List<ProviderProfileEntity>>

    @Query("SELECT * FROM provider_profiles ORDER BY is_development_mock DESC, created_at_epoch_ms ASC")
    suspend fun getAllProfilesOnce(): List<ProviderProfileEntity>

    @Query("SELECT * FROM provider_profiles WHERE id = :profileId LIMIT 1")
    suspend fun getProfileByIdOnce(profileId: String): ProviderProfileEntity?

    @Query("SELECT COUNT(*) FROM provider_profiles")
    suspend fun countProfiles(): Int

    @Query("SELECT COUNT(*) FROM provider_profiles WHERE credential_key_alias = :alias AND id != :excludeProfileId")
    suspend fun countOtherProfilesUsingCredentialAlias(alias: String, excludeProfileId: String): Int

    @Upsert
    suspend fun upsertProfile(profile: ProviderProfileEntity)

    @Upsert
    suspend fun upsertProfiles(profiles: List<ProviderProfileEntity>)

    @Query("DELETE FROM provider_profiles WHERE id = :profileId")
    suspend fun deleteProfileById(profileId: String)
}

@Dao
interface ModelCatalogDao {

    @Query("SELECT * FROM model_catalog ORDER BY is_development_mock DESC, display_name ASC")
    fun observeModelCatalog(): Flow<List<ModelCatalogEntity>>

    @Query("SELECT * FROM model_catalog WHERE provider_profile_id = :profileId ORDER BY display_name ASC")
    fun observeModelsForProfile(profileId: String): Flow<List<ModelCatalogEntity>>

    @Query("SELECT * FROM model_catalog WHERE provider_profile_id = :profileId ORDER BY display_name ASC")
    suspend fun getModelsForProfileOnce(profileId: String): List<ModelCatalogEntity>

    @Upsert
    suspend fun upsertModels(models: List<ModelCatalogEntity>)

    @Query("DELETE FROM model_catalog WHERE provider_profile_id = :profileId")
    suspend fun deleteModelsForProfile(profileId: String)
}

@Dao
interface AppSettingsDao {

    @Query("SELECT * FROM app_settings WHERE id = 1 LIMIT 1")
    fun observeSettings(): Flow<AppSettingsEntity?>

    @Query("SELECT * FROM app_settings WHERE id = 1 LIMIT 1")
    suspend fun getSettingsOnce(): AppSettingsEntity?

    @Upsert
    suspend fun upsertSettings(settings: AppSettingsEntity)
}
