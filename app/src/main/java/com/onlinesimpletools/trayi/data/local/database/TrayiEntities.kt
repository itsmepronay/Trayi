package com.onlinesimpletools.trayi.data.local.database

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation

@Entity(
    tableName = "conversations",
    indices = [
        Index(value = ["updated_at_epoch_ms"]),
    ],
)
data class ConversationEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "title")
    val title: String,
    @ColumnInfo(name = "active_provider_profile_id")
    val activeProviderProfileId: String,
    @ColumnInfo(name = "active_model_id")
    val activeModelId: String,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long,
    @ColumnInfo(name = "updated_at_epoch_ms")
    val updatedAtEpochMs: Long,
)

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["conversation_id"]),
        Index(value = ["conversation_id", "sequence_number"], unique = true),
    ],
)
data class MessageEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "conversation_id")
    val conversationId: String,
    @ColumnInfo(name = "sequence_number")
    val sequenceNumber: Long,
    @ColumnInfo(name = "role")
    val role: String,
    @ColumnInfo(name = "content")
    val content: String,
    @ColumnInfo(name = "model_id")
    val modelId: String?,
    @ColumnInfo(name = "provider_name")
    val providerName: String?,
    @ColumnInfo(name = "is_mock_response")
    val isMockResponse: Boolean,
    @ColumnInfo(name = "status")
    val status: String,
    @ColumnInfo(name = "prompt_tokens")
    val promptTokens: Int?,
    @ColumnInfo(name = "completion_tokens")
    val completionTokens: Int?,
    @ColumnInfo(name = "total_tokens")
    val totalTokens: Int?,
    @ColumnInfo(name = "usage_is_estimated")
    val usageIsEstimated: Boolean,
    @ColumnInfo(name = "error_code")
    val errorCode: String?,
    @ColumnInfo(name = "error_title")
    val errorTitle: String?,
    @ColumnInfo(name = "error_message")
    val errorMessage: String?,
    @ColumnInfo(name = "error_retryable")
    val errorRetryable: Boolean,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long,
)

@Entity(
    tableName = "message_attachments",
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["message_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["message_id"]),
        Index(value = ["conversation_id"]),
    ],
)
data class MessageAttachmentEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "message_id")
    val messageId: String,
    @ColumnInfo(name = "conversation_id")
    val conversationId: String,
    @ColumnInfo(name = "file_name")
    val fileName: String,
    @ColumnInfo(name = "mime_type")
    val mimeType: String,
    @ColumnInfo(name = "category")
    val category: String,
    @ColumnInfo(name = "size_bytes")
    val sizeBytes: Long,
    @ColumnInfo(name = "managed_file_path")
    val managedFilePath: String?,
    @ColumnInfo(name = "preview_file_path")
    val previewFilePath: String?,
    @ColumnInfo(name = "extracted_text")
    val extractedText: String?,
    @ColumnInfo(name = "derived_image_paths_json")
    val derivedImagePathsJson: String,
    @ColumnInfo(name = "is_truncated")
    val isTruncated: Boolean,
    @ColumnInfo(name = "truncation_note")
    val truncationNote: String?,
    @ColumnInfo(name = "page_count")
    val pageCount: Int?,
    @ColumnInfo(name = "duration_ms")
    val durationMs: Long?,
    @ColumnInfo(name = "delivery_summary")
    val deliverySummary: String?,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long,
)

data class MessageWithAttachments(
    @Embedded val message: MessageEntity,
    @Relation(
        parentColumn = "id",
        entityColumn = "message_id",
    )
    val attachments: List<MessageAttachmentEntity>,
)

data class ConversationWithMessages(
    @Embedded val conversation: ConversationEntity,
    @Relation(
        entity = MessageEntity::class,
        parentColumn = "id",
        entityColumn = "conversation_id",
    )
    val messages: List<MessageWithAttachments>,
)

/**
 * Strictly non-secret provider profile metadata.
 * Raw API keys, bearer tokens, and even masked key characters are NEVER stored in SQLite;
 * only an opaque `credential_key_alias` pointing to EncryptedCredentialVault is retained.
 */
@Entity(
    tableName = "provider_profiles",
    indices = [
        Index(value = ["provider_type"]),
    ],
)
data class ProviderProfileEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "provider_type")
    val providerType: String,
    @ColumnInfo(name = "display_name")
    val displayName: String,
    @ColumnInfo(name = "base_url")
    val baseUrl: String,
    @ColumnInfo(name = "default_model_id")
    val defaultModelId: String,
    @ColumnInfo(name = "requires_api_key")
    val requiresApiKey: Boolean,
    @ColumnInfo(name = "custom_headers_json")
    val customHeadersJson: String,
    @ColumnInfo(name = "credential_key_alias")
    val credentialKeyAlias: String?,
    @ColumnInfo(name = "is_enabled")
    val isEnabled: Boolean,
    @ColumnInfo(name = "is_development_mock")
    val isDevelopmentMock: Boolean,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long,
    @ColumnInfo(name = "updated_at_epoch_ms")
    val updatedAtEpochMs: Long,
)

@Entity(
    tableName = "model_catalog",
    primaryKeys = ["provider_profile_id", "model_id"],
    foreignKeys = [
        ForeignKey(
            entity = ProviderProfileEntity::class,
            parentColumns = ["id"],
            childColumns = ["provider_profile_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["provider_profile_id"]),
    ],
)
data class ModelCatalogEntity(
    @ColumnInfo(name = "provider_profile_id")
    val providerProfileId: String,
    @ColumnInfo(name = "model_id")
    val modelId: String,
    @ColumnInfo(name = "provider_type")
    val providerType: String,
    @ColumnInfo(name = "display_name")
    val displayName: String,
    @ColumnInfo(name = "description")
    val description: String,
    @ColumnInfo(name = "supports_streaming")
    val supportsStreaming: Boolean,
    @ColumnInfo(name = "supports_vision")
    val supportsVision: Boolean,
    @ColumnInfo(name = "supports_tool_calling")
    val supportsToolCalling: Boolean,
    @ColumnInfo(name = "supports_system_prompt")
    val supportsSystemPrompt: Boolean,
    @ColumnInfo(name = "context_window_tokens")
    val contextWindowTokens: Int?,
    @ColumnInfo(name = "supports_pdf_input", defaultValue = "0")
    val supportsPdfInput: Boolean = false,
    @ColumnInfo(name = "supports_audio_input", defaultValue = "0")
    val supportsAudioInput: Boolean = false,
    @ColumnInfo(name = "supports_video_input", defaultValue = "0")
    val supportsVideoInput: Boolean = false,
    @ColumnInfo(name = "is_development_mock")
    val isDevelopmentMock: Boolean,
    @ColumnInfo(name = "updated_at_epoch_ms")
    val updatedAtEpochMs: Long,
)

@Entity(tableName = "app_settings")
data class AppSettingsEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: Int = SINGLETON_ID,
    @ColumnInfo(name = "theme_preference")
    val themePreference: String,
    @ColumnInfo(name = "selected_provider_profile_id")
    val selectedProviderProfileId: String,
    @ColumnInfo(name = "selected_model_id")
    val selectedModelId: String,
    @ColumnInfo(name = "updated_at_epoch_ms")
    val updatedAtEpochMs: Long,
) {
    companion object {
        const val SINGLETON_ID = 1
    }
}
