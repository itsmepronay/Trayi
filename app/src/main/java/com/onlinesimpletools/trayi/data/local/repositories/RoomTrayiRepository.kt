package com.onlinesimpletools.trayi.data.local.repositories

import androidx.room.withTransaction
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.Conversation
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.MessageStatus
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.providers.mock.DevelopmentMockProvider
import com.onlinesimpletools.trayi.attachments.AttachmentStorageManager
import com.onlinesimpletools.trayi.data.local.database.AppSettings
import com.onlinesimpletools.trayi.data.local.database.TrayiDatabase
import com.onlinesimpletools.trayi.data.local.database.TrayiEntityMappers
import com.onlinesimpletools.trayi.data.repository.DefaultSeedData
import com.onlinesimpletools.trayi.data.repository.TrayiRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Room SQLite-backed implementation of TrayiRepository.
 *
 * - Executes all database mutations off the main thread on `ioDispatcher`.
 * - Uses explicit Room transactions for multi-step writes so conversations,
 *   messages, attachments, profiles, and catalog entries remain consistent on crashes.
 * - Recovers abandoned STREAMING messages on startup into FAILED (INCOMPLETE),
 *   never silently relabeling interrupted output as COMPLETED.
 * - Never stores plaintext API keys, tokens, secret-bearing headers, or raw binary blobs in SQLite.
 */
class RoomTrayiRepository(
    private val database: TrayiDatabase,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val attachmentStorageManager: AttachmentStorageManager? = null,
) : TrayiRepository {

    private val conversationDao = database.conversationDao()
    private val providerProfileDao = database.providerProfileDao()
    private val modelCatalogDao = database.modelCatalogDao()
    private val appSettingsDao = database.appSettingsDao()

    private val initMutex = Mutex()
    private var initialized = false

    override val conversations: Flow<List<Conversation>> =
        conversationDao.observeConversationsWithMessages().map { list ->
            list.map { TrayiEntityMappers.toDomain(it) }
        }

    override val providerProfiles: Flow<List<ProviderProfile>> =
        providerProfileDao.observeProviderProfiles().map { list ->
            list.map { TrayiEntityMappers.toDomain(it) }
        }

    override val modelCatalog: Flow<List<ModelInfo>> =
        modelCatalogDao.observeModelCatalog().map { list ->
            list.map { TrayiEntityMappers.toDomain(it) }
        }

    override val appSettings: Flow<AppSettings> =
        appSettingsDao.observeSettings().map { entity ->
            TrayiEntityMappers.toDomain(entity)
        }

    override fun observeModelsForProfile(profileId: String): Flow<List<ModelInfo>> =
        modelCatalogDao.observeModelsForProfile(profileId).map { list ->
            list.map { TrayiEntityMappers.toDomain(it) }
        }

    override suspend fun initialize() = withContext(ioDispatcher) {
        initMutex.withLock {
            if (initialized) return@withLock
            database.withTransaction {
                // 1. Recover any STREAMING responses interrupted by prior process death
                conversationDao.deleteEmptyStreamingMessages()
                conversationDao.markInterruptedStreamingMessagesAsFailed()

                // 2. Seed default profiles & welcome preview ONLY on first fresh install
                if (providerProfileDao.countProfiles() == 0) {
                    val now = System.currentTimeMillis()
                    val seedProfiles = DefaultSeedData.initialProfiles(now)
                    providerProfileDao.upsertProfiles(
                        seedProfiles.map { TrayiEntityMappers.toEntity(it, now) },
                    )
                    if (conversationDao.countConversations() == 0) {
                        val welcome = DefaultSeedData.welcomeConversation(now)
                        conversationDao.upsertConversation(TrayiEntityMappers.toEntity(welcome))
                        val welcomeMessages = welcome.messages.mapIndexed { idx, msg ->
                            TrayiEntityMappers.toEntity(msg, sequenceNumber = (idx + 1).toLong())
                        }
                        conversationDao.upsertMessages(welcomeMessages)
                    }
                }

                // 3. Ensure default app settings row exists
                if (appSettingsDao.getSettingsOnce() == null) {
                    appSettingsDao.upsertSettings(
                        TrayiEntityMappers.toEntity(AppSettings(updatedAtEpochMs = System.currentTimeMillis())),
                    )
                }
            }
            initialized = true
        }
    }

    override suspend fun getConversationOnce(conversationId: String): Conversation? =
        withContext(ioDispatcher) {
            conversationDao.getConversationWithMessagesOnce(conversationId)
                ?.let { TrayiEntityMappers.toDomain(it) }
        }

    override suspend fun getProviderProfilesOnce(): List<ProviderProfile> =
        withContext(ioDispatcher) {
            providerProfileDao.getAllProfilesOnce().map { TrayiEntityMappers.toDomain(it) }
        }

    override suspend fun createConversation(
        providerProfileId: String,
        modelId: String,
        title: String,
    ): Conversation = withContext(ioDispatcher) {
        val now = System.currentTimeMillis()
        val created = Conversation(
            id = "conv_${UUID.randomUUID()}",
            title = title,
            activeProviderProfileId = providerProfileId,
            activeModelId = modelId,
            messages = emptyList(),
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
        )
        conversationDao.upsertConversation(TrayiEntityMappers.toEntity(created))
        created
    }

    override suspend fun upsertConversation(conversation: Conversation) = withContext(ioDispatcher) {
        database.withTransaction {
            conversationDao.upsertConversation(TrayiEntityMappers.toEntity(conversation))
            val existingMessages = conversationDao.getMessagesForConversationOnce(conversation.id)
            val existingSeqById = existingMessages.associate { it.id to it.sequenceNumber }
            val incomingIds = conversation.messages.mapTo(mutableSetOf()) { it.id }

            // Delete messages removed from this conversation
            for (old in existingMessages) {
                if (old.id !in incomingIds) {
                    conversationDao.deleteMessageById(conversation.id, old.id)
                }
            }

            var nextSeq = (existingMessages.maxOfOrNull { it.sequenceNumber } ?: 0L)
            val entities = conversation.messages.map { msg ->
                val seq = existingSeqById[msg.id] ?: (++nextSeq)
                TrayiEntityMappers.toEntity(msg, sequenceNumber = seq)
            }
            if (entities.isNotEmpty()) {
                conversationDao.upsertMessages(entities)
            }
            val attachmentEntities = conversation.messages.flatMap { TrayiEntityMappers.toAttachmentEntities(it) }
            if (attachmentEntities.isNotEmpty()) {
                conversationDao.upsertAttachments(attachmentEntities)
            }
        }
    }

    override suspend fun startStreamingTurn(
        conversation: Conversation,
        userMessage: ChatMessage?,
        assistantPlaceholder: ChatMessage,
        isRetry: Boolean,
    ) = withContext(ioDispatcher) {
        database.withTransaction {
            val now = assistantPlaceholder.createdAtEpochMs
            conversationDao.upsertConversation(
                TrayiEntityMappers.toEntity(conversation.copy(updatedAtEpochMs = now)),
            )

            if (isRetry) {
                val existing = conversationDao.getMessagesForConversationOnce(conversation.id)
                val trailingNonCompleted = existing.takeLastWhile {
                    it.role == MessageRole.ASSISTANT.name && it.status != MessageStatus.COMPLETED.name
                }
                for (stale in trailingNonCompleted) {
                    conversationDao.deleteMessageById(conversation.id, stale.id)
                }
            }

            var nextSeq = conversationDao.getMaxSequenceNumber(conversation.id)
            if (!isRetry && userMessage != null) {
                nextSeq += 1L
                conversationDao.upsertMessage(
                    TrayiEntityMappers.toEntity(userMessage, sequenceNumber = nextSeq),
                )
                val userAttachments = TrayiEntityMappers.toAttachmentEntities(userMessage)
                if (userAttachments.isNotEmpty()) {
                    conversationDao.upsertAttachments(userAttachments)
                }
            }

            nextSeq += 1L
            conversationDao.upsertMessage(
                TrayiEntityMappers.toEntity(assistantPlaceholder, sequenceNumber = nextSeq),
            )
            conversationDao.touchConversation(conversation.id, now)
        }
    }

    override suspend fun updateAssistantMessage(
        conversationId: String,
        message: ChatMessage,
        updatedAtEpochMs: Long,
    ) = withContext(ioDispatcher) {
        database.withTransaction {
            // Skip safely if the parent conversation was deleted concurrently
            if (conversationDao.getConversationWithMessagesOnce(conversationId) == null) {
                return@withTransaction
            }
            val entity = TrayiEntityMappers.toEntity(message, sequenceNumber = 0L)
            val updatedRows = conversationDao.updateMessageState(
                conversationId = conversationId,
                messageId = message.id,
                content = entity.content,
                status = entity.status,
                promptTokens = entity.promptTokens,
                completionTokens = entity.completionTokens,
                totalTokens = entity.totalTokens,
                usageIsEstimated = entity.usageIsEstimated,
                errorCode = entity.errorCode,
                errorTitle = entity.errorTitle,
                errorMessage = entity.errorMessage,
                errorRetryable = entity.errorRetryable,
            )
            if (updatedRows == 0) {
                val nextSeq = conversationDao.getMaxSequenceNumber(conversationId) + 1L
                conversationDao.upsertMessage(
                    TrayiEntityMappers.toEntity(message, sequenceNumber = nextSeq),
                )
            }
            conversationDao.touchConversation(conversationId, updatedAtEpochMs)
        }
    }

    override suspend fun removeMessage(conversationId: String, messageId: String) =
        withContext(ioDispatcher) {
            val attachments = conversationDao.getAttachmentsForMessageOnce(messageId)
            conversationDao.deleteMessageById(conversationId, messageId)
            if (attachments.isNotEmpty()) {
                val paths = attachments.flatMap { att ->
                    val domain = TrayiEntityMappers.toDomain(att)
                    listOfNotNull(att.managedFilePath, att.previewFilePath) + domain.derivedImagePaths
                }
                attachmentStorageManager?.deleteManagedPaths(paths)
            }
        }

    override suspend fun updateConversationActiveModel(
        conversationId: String,
        providerProfileId: String,
        modelId: String,
    ) = withContext(ioDispatcher) {
        conversationDao.updateActiveModel(conversationId, providerProfileId, modelId)
    }

    override suspend fun renameConversation(conversationId: String, newTitle: String) =
        withContext(ioDispatcher) {
            val trimmed = newTitle.trim()
            if (trimmed.isEmpty()) return@withContext
            conversationDao.renameConversation(conversationId, trimmed, System.currentTimeMillis())
        }

    override suspend fun deleteConversation(conversationId: String) {
        withContext(ioDispatcher) {
            // Foreign key ON DELETE CASCADE automatically removes all child messages & attachments
            conversationDao.deleteConversationById(conversationId)
            attachmentStorageManager?.deleteConversationFiles(conversationId)
        }
    }

    override suspend fun deleteAllConversations() {
        withContext(ioDispatcher) {
            conversationDao.deleteAllConversations()
            attachmentStorageManager?.deleteAllConversationFiles()
        }
    }

    override suspend fun upsertProviderProfile(profile: ProviderProfile) = withContext(ioDispatcher) {
        providerProfileDao.upsertProfile(
            TrayiEntityMappers.toEntity(profile, updatedAtEpochMs = System.currentTimeMillis()),
        )
    }

    override suspend fun deleteProviderProfile(profileId: String) = withContext(ioDispatcher) {
        if (profileId == DevelopmentMockProvider.PROFILE_ID) return@withContext
        // Foreign key ON DELETE CASCADE automatically removes profile's model_catalog entries
        providerProfileDao.deleteProfileById(profileId)
    }

    override suspend fun isCredentialAliasShared(alias: String, excludeProfileId: String): Boolean =
        withContext(ioDispatcher) {
            providerProfileDao.countOtherProfilesUsingCredentialAlias(alias, excludeProfileId) > 0
        }

    override suspend fun replaceModelsForProfile(profileId: String, models: List<ModelInfo>) =
        withContext(ioDispatcher) {
            database.withTransaction {
                val profileEntity = providerProfileDao.getProfileByIdOnce(profileId)
                    ?: return@withTransaction
                val profileDomain = TrayiEntityMappers.toDomain(profileEntity)
                val scopedModels = models
                    .filter { it.providerProfileId == profileId && it.id.isNotBlank() }
                    .distinctBy { it.id }
                    .map {
                        it.copy(
                            providerProfileId = profileId,
                            providerType = profileDomain.providerType,
                        )
                    }
                modelCatalogDao.deleteModelsForProfile(profileId)
                if (scopedModels.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    modelCatalogDao.upsertModels(
                        scopedModels.map { TrayiEntityMappers.toEntity(it, updatedAtEpochMs = now) },
                    )
                }
            }
        }

    override suspend fun updateAppSettings(settings: AppSettings) = withContext(ioDispatcher) {
        appSettingsDao.upsertSettings(
            TrayiEntityMappers.toEntity(settings.copy(updatedAtEpochMs = System.currentTimeMillis())),
        )
    }

    override suspend fun exportConversationsSecretFreeJson(): String = withContext(ioDispatcher) {
        val all = conversationDao.getAllConversationsWithMessagesOnce()
            .map { TrayiEntityMappers.toDomain(it) }
        DefaultSeedData.exportSecretFreeJson(all)
    }
}
