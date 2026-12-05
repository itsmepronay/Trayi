package com.example.trayi.data.local.database

import com.example.trayi.ai.contracts.ChatMessage
import com.example.trayi.ai.contracts.Conversation
import com.example.trayi.ai.contracts.CredentialReference
import com.example.trayi.ai.contracts.MessageRole
import com.example.trayi.ai.contracts.MessageStatus
import com.example.trayi.ai.contracts.ModelCapabilities
import com.example.trayi.ai.contracts.ModelInfo
import com.example.trayi.ai.contracts.ProviderError
import com.example.trayi.ai.contracts.ProviderProfile
import com.example.trayi.ai.contracts.ProviderType
import com.example.trayi.ai.contracts.TokenUsage
import com.example.trayi.core.security.EndpointValidator
import com.example.ui.theme.ThemePreference
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import okio.Buffer

/**
 * Persisted application preferences domain model (non-secret local settings only).
 */
data class AppSettings(
    val themePreference: ThemePreference = ThemePreference.SYSTEM,
    val selectedProviderProfileId: String = "profile_dev_mock",
    val selectedModelId: String = "mock/trayi-fast",
    val updatedAtEpochMs: Long = 0L,
)

/**
 * Explicit Room Entity <-> Domain mappers keeping SQLite entities isolated from UI/ViewModel layers.
 */
object TrayiEntityMappers {

    fun toDomain(relation: ConversationWithMessages): Conversation {
        val sortedMessages = relation.messages
            .sortedWith(compareBy<MessageEntity> { it.sequenceNumber }.thenBy { it.createdAtEpochMs })
            .map { toDomain(it) }
        return Conversation(
            id = relation.conversation.id,
            title = relation.conversation.title,
            activeProviderProfileId = relation.conversation.activeProviderProfileId,
            activeModelId = relation.conversation.activeModelId,
            messages = sortedMessages,
            createdAtEpochMs = relation.conversation.createdAtEpochMs,
            updatedAtEpochMs = relation.conversation.updatedAtEpochMs,
        )
    }

    fun toEntity(conversation: Conversation): ConversationEntity = ConversationEntity(
        id = conversation.id,
        title = conversation.title,
        activeProviderProfileId = conversation.activeProviderProfileId,
        activeModelId = conversation.activeModelId,
        createdAtEpochMs = conversation.createdAtEpochMs,
        updatedAtEpochMs = conversation.updatedAtEpochMs,
    )

    fun toDomain(entity: MessageEntity): ChatMessage {
        val role = runCatching { MessageRole.valueOf(entity.role) }.getOrDefault(MessageRole.ASSISTANT)
        val status = runCatching { MessageStatus.valueOf(entity.status) }.getOrDefault(MessageStatus.FAILED)
        val usage = if (entity.promptTokens != null || entity.completionTokens != null || entity.totalTokens != null) {
            TokenUsage(
                promptTokens = entity.promptTokens,
                completionTokens = entity.completionTokens,
                totalTokens = entity.totalTokens,
                isEstimated = entity.usageIsEstimated,
            )
        } else {
            null
        }
        val restoredError = if (!entity.errorMessage.isNullOrBlank()) {
            ProviderError.NetworkFailure(
                EndpointValidator.redactSecretsInText(entity.errorMessage),
            )
        } else {
            null
        }
        return ChatMessage(
            id = entity.id,
            conversationId = entity.conversationId,
            role = role,
            content = entity.content,
            modelId = entity.modelId,
            providerName = entity.providerName,
            isMockResponse = entity.isMockResponse,
            status = status,
            usage = usage,
            error = restoredError,
            createdAtEpochMs = entity.createdAtEpochMs,
        )
    }

    fun toEntity(message: ChatMessage, sequenceNumber: Long): MessageEntity {
        val safeErrorMessage = message.error?.userMessage?.let { EndpointValidator.redactSecretsInText(it) }
        return MessageEntity(
            id = message.id,
            conversationId = message.conversationId,
            sequenceNumber = sequenceNumber,
            role = message.role.name,
            content = message.content,
            modelId = message.modelId,
            providerName = message.providerName,
            isMockResponse = message.isMockResponse,
            status = message.status.name,
            promptTokens = message.usage?.promptTokens,
            completionTokens = message.usage?.completionTokens,
            totalTokens = message.usage?.totalTokens,
            usageIsEstimated = message.usage?.isEstimated ?: false,
            errorCode = message.error?.safeDiagnosticCode,
            errorTitle = message.error?.title,
            errorMessage = safeErrorMessage,
            errorRetryable = message.error?.isRetryable ?: false,
            createdAtEpochMs = message.createdAtEpochMs,
        )
    }

    fun toDomain(entity: ProviderProfileEntity): ProviderProfile {
        val providerType = runCatching { ProviderType.valueOf(entity.providerType) }
            .getOrDefault(ProviderType.OPENAI_COMPATIBLE)
        val parsedHeaders = deserializeNonSecretHeaders(entity.customHeadersJson)
        val credRef = entity.credentialKeyAlias?.takeIf { it.isNotBlank() }?.let { alias ->
            CredentialReference(
                keyAlias = alias,
                hasStoredSecret = false, // Hydrated live from EncryptedCredentialVault
                maskedPreview = null,
            )
        }
        return ProviderProfile(
            id = entity.id,
            displayName = entity.displayName,
            providerType = providerType,
            baseUrl = entity.baseUrl,
            credentialRef = credRef,
            customHeaders = parsedHeaders,
            requiresApiKey = entity.requiresApiKey,
            isEnabled = entity.isEnabled,
            isDevelopmentMock = entity.isDevelopmentMock,
            defaultModelId = entity.defaultModelId,
            createdAtEpochMs = entity.createdAtEpochMs,
        )
    }

    fun toEntity(profile: ProviderProfile, updatedAtEpochMs: Long = System.currentTimeMillis()): ProviderProfileEntity {
        // Defense-in-depth: strip any secret-bearing headers before persisting to SQLite
        val safeHeaders = filterNonSecretHeaders(profile.customHeaders)
        return ProviderProfileEntity(
            id = profile.id,
            providerType = profile.providerType.name,
            displayName = profile.displayName,
            baseUrl = profile.baseUrl,
            defaultModelId = profile.defaultModelId,
            requiresApiKey = profile.requiresApiKey,
            customHeadersJson = serializeNonSecretHeaders(safeHeaders),
            // Persist ONLY the opaque key alias pointer; never store raw keys or previews in SQLite
            credentialKeyAlias = profile.credentialRef?.keyAlias?.takeIf { it.isNotBlank() },
            isEnabled = profile.isEnabled,
            isDevelopmentMock = profile.isDevelopmentMock,
            createdAtEpochMs = profile.createdAtEpochMs,
            updatedAtEpochMs = updatedAtEpochMs,
        )
    }

    fun toDomain(entity: ModelCatalogEntity): ModelInfo {
        val type = runCatching { ProviderType.valueOf(entity.providerType) }
            .getOrDefault(ProviderType.OPENAI_COMPATIBLE)
        return ModelInfo(
            id = entity.modelId,
            providerProfileId = entity.providerProfileId,
            providerType = type,
            displayName = entity.displayName,
            description = entity.description,
            capabilities = ModelCapabilities(
                supportsStreaming = entity.supportsStreaming,
                supportsVision = entity.supportsVision,
                supportsToolCalling = entity.supportsToolCalling,
                supportsSystemPrompt = entity.supportsSystemPrompt,
                contextWindowTokens = entity.contextWindowTokens,
            ),
            isDevelopmentMock = entity.isDevelopmentMock,
        )
    }

    fun toEntity(model: ModelInfo, updatedAtEpochMs: Long = System.currentTimeMillis()): ModelCatalogEntity =
        ModelCatalogEntity(
            providerProfileId = model.providerProfileId,
            modelId = model.id,
            providerType = model.providerType.name,
            displayName = model.displayName,
            description = model.description,
            supportsStreaming = model.capabilities.supportsStreaming,
            supportsVision = model.capabilities.supportsVision,
            supportsToolCalling = model.capabilities.supportsToolCalling,
            supportsSystemPrompt = model.capabilities.supportsSystemPrompt,
            contextWindowTokens = model.capabilities.contextWindowTokens,
            isDevelopmentMock = model.isDevelopmentMock,
            updatedAtEpochMs = updatedAtEpochMs,
        )

    fun toDomain(entity: AppSettingsEntity?): AppSettings {
        if (entity == null) return AppSettings()
        val theme = runCatching { ThemePreference.valueOf(entity.themePreference) }
            .getOrDefault(ThemePreference.SYSTEM)
        return AppSettings(
            themePreference = theme,
            selectedProviderProfileId = entity.selectedProviderProfileId,
            selectedModelId = entity.selectedModelId,
            updatedAtEpochMs = entity.updatedAtEpochMs,
        )
    }

    fun toEntity(settings: AppSettings): AppSettingsEntity = AppSettingsEntity(
        id = AppSettingsEntity.SINGLETON_ID,
        themePreference = settings.themePreference.name,
        selectedProviderProfileId = settings.selectedProviderProfileId,
        selectedModelId = settings.selectedModelId,
        updatedAtEpochMs = settings.updatedAtEpochMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
    )

    internal fun filterNonSecretHeaders(headers: Map<String, String>): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val result = EndpointValidator.validateCustomHeaders(headers)
        if (result.isValid) return result.sanitizedHeaders
        // Fallback: retain only individual headers that pass validation
        val safe = linkedMapOf<String, String>()
        for ((k, v) in headers) {
            val single = EndpointValidator.validateCustomHeaders(mapOf(k to v))
            if (single.isValid) {
                safe.putAll(single.sanitizedHeaders)
            }
        }
        return safe
    }

    internal fun serializeNonSecretHeaders(headers: Map<String, String>): String {
        if (headers.isEmpty()) return "{}"
        val buffer = Buffer()
        JsonWriter.of(buffer).use { writer ->
            writer.beginObject()
            for ((k, v) in headers) {
                writer.name(k).value(v)
            }
            writer.endObject()
        }
        return buffer.readUtf8()
    }

    internal fun deserializeNonSecretHeaders(json: String): Map<String, String> {
        if (json.isBlank() || json.trim() == "{}") return emptyMap()
        val raw = linkedMapOf<String, String>()
        try {
            val buffer = Buffer().writeUtf8(json)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) return emptyMap()
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (reader.peek() == JsonReader.Token.STRING) {
                        raw[key] = reader.nextString()
                    } else {
                        reader.skipValue()
                    }
                }
                reader.endObject()
            }
        } catch (_: Exception) {
            return emptyMap()
        }
        return filterNonSecretHeaders(raw)
    }
}
