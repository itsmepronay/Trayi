package com.example.trayi.data.repository

import com.example.trayi.ai.contracts.ChatMessage
import com.example.trayi.ai.contracts.Conversation
import com.example.trayi.ai.contracts.MessageRole
import com.example.trayi.ai.contracts.MessageStatus
import com.example.trayi.ai.contracts.ModelInfo
import com.example.trayi.ai.contracts.ProviderProfile
import com.example.trayi.ai.contracts.ProviderType
import com.example.trayi.ai.providers.mock.DevelopmentMockProvider
import com.example.trayi.ai.registry.PendingMilestoneAdapter
import com.example.trayi.data.local.database.AppSettings
import com.squareup.moshi.JsonWriter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import okio.Buffer
import java.util.UUID

/**
 * Local storage abstraction for conversations, messages, non-secret provider profiles,
 * model catalog metadata, and app settings.
 *
 * Production Android builds use RoomTrayiRepository (Room SQLite).
 * InMemoryTrayiRepository is retained for fast isolated unit tests.
 */
interface TrayiRepository {
    val conversations: Flow<List<Conversation>>
    val providerProfiles: Flow<List<ProviderProfile>>
    val modelCatalog: Flow<List<ModelInfo>>
    val appSettings: Flow<AppSettings>

    fun observeModelsForProfile(profileId: String): Flow<List<ModelInfo>>

    /**
     * Initializes local storage on startup: seeds initial defaults if empty and
     * recovers any STREAMING messages left behind by an abrupt process death.
     */
    suspend fun initialize()

    suspend fun getConversationOnce(conversationId: String): Conversation?
    suspend fun getProviderProfilesOnce(): List<ProviderProfile>

    suspend fun createConversation(
        providerProfileId: String,
        modelId: String,
        title: String = "New conversation",
    ): Conversation

    suspend fun upsertConversation(conversation: Conversation)

    /**
     * Atomically starts a user/assistant streaming turn: ensures the conversation exists,
     * drops trailing non-completed assistant messages on retry, inserts the user message
     * (when not retrying), inserts the initial STREAMING assistant placeholder, and updates
     * conversation timestamps.
     */
    suspend fun startStreamingTurn(
        conversation: Conversation,
        userMessage: ChatMessage?,
        assistantPlaceholder: ChatMessage,
        isRetry: Boolean,
    )

    suspend fun updateAssistantMessage(
        conversationId: String,
        message: ChatMessage,
        updatedAtEpochMs: Long = System.currentTimeMillis(),
    )

    suspend fun removeMessage(conversationId: String, messageId: String)

    suspend fun updateConversationActiveModel(
        conversationId: String,
        providerProfileId: String,
        modelId: String,
    )

    suspend fun renameConversation(conversationId: String, newTitle: String)
    suspend fun deleteConversation(conversationId: String)
    suspend fun deleteAllConversations()

    suspend fun upsertProviderProfile(profile: ProviderProfile)
    suspend fun deleteProviderProfile(profileId: String)
    suspend fun isCredentialAliasShared(alias: String, excludeProfileId: String): Boolean

    suspend fun replaceModelsForProfile(profileId: String, models: List<ModelInfo>)
    suspend fun updateAppSettings(settings: AppSettings)

    suspend fun exportConversationsSecretFreeJson(): String
}

object DefaultSeedData {
    fun initialProfiles(now: Long = System.currentTimeMillis()): List<ProviderProfile> = listOf(
        DevelopmentMockProvider.defaultProfile().copy(createdAtEpochMs = now - 650L),
        ProviderProfile(
            id = "profile_openai_blueprint",
            displayName = "OpenAI",
            providerType = ProviderType.OPENAI,
            baseUrl = ProviderType.OPENAI.defaultBaseUrl,
            defaultModelId = PendingMilestoneAdapter.defaultBlueprintModelId(ProviderType.OPENAI),
            createdAtEpochMs = now - 600L,
        ),
        ProviderProfile(
            id = "profile_gemini_blueprint",
            displayName = "Google Gemini",
            providerType = ProviderType.GEMINI,
            baseUrl = ProviderType.GEMINI.defaultBaseUrl,
            defaultModelId = PendingMilestoneAdapter.defaultBlueprintModelId(ProviderType.GEMINI),
            createdAtEpochMs = now - 550L,
        ),
        ProviderProfile(
            id = "profile_anthropic_blueprint",
            displayName = "Anthropic Claude",
            providerType = ProviderType.ANTHROPIC,
            baseUrl = ProviderType.ANTHROPIC.defaultBaseUrl,
            defaultModelId = PendingMilestoneAdapter.defaultBlueprintModelId(ProviderType.ANTHROPIC),
            createdAtEpochMs = now - 400L,
        ),
        ProviderProfile(
            id = "profile_openrouter_blueprint",
            displayName = "OpenRouter",
            providerType = ProviderType.OPENROUTER,
            baseUrl = ProviderType.OPENROUTER.defaultBaseUrl,
            defaultModelId = PendingMilestoneAdapter.defaultBlueprintModelId(ProviderType.OPENROUTER),
            createdAtEpochMs = now - 300L,
        ),
        ProviderProfile(
            id = "profile_ollama_blueprint",
            displayName = "Local Ollama Server",
            providerType = ProviderType.OLLAMA,
            baseUrl = ProviderType.OLLAMA.defaultBaseUrl,
            defaultModelId = PendingMilestoneAdapter.defaultBlueprintModelId(ProviderType.OLLAMA),
            createdAtEpochMs = now - 200L,
        ),
        ProviderProfile(
            id = "profile_openai_compatible_default",
            displayName = "Custom OpenAI-Compatible (HTTPS)",
            providerType = ProviderType.OPENAI_COMPATIBLE,
            baseUrl = ProviderType.OPENAI_COMPATIBLE.defaultBaseUrl,
            defaultModelId = PendingMilestoneAdapter.defaultBlueprintModelId(ProviderType.OPENAI_COMPATIBLE),
            requiresApiKey = true,
            createdAtEpochMs = now - 100L,
        ),
    )

    fun welcomeConversation(now: Long = System.currentTimeMillis()): Conversation {
        val convId = "conv_welcome_m1"
        return Conversation(
            id = convId,
            title = "Welcome to Trayi (Dev Preview)",
            activeProviderProfileId = DevelopmentMockProvider.PROFILE_ID,
            activeModelId = "mock/trayi-fast",
            createdAtEpochMs = now - 60_000L,
            updatedAtEpochMs = now - 30_000L,
            messages = listOf(
                ChatMessage(
                    id = "msg_welcome_1",
                    conversationId = convId,
                    role = MessageRole.ASSISTANT,
                    content = """
### Welcome to Trayi

> **Development Mock Mode:** This preview thread uses Trayi's isolated local mock provider. Configure **OpenAI**, **Google Gemini**, **Anthropic Claude**, **OpenRouter**, **Ollama** (local/LAN/HTTPS proxy), or a **Custom OpenAI-Compatible (HTTPS)** server in **Models** to chat live.

**What works locally on this device:**
- Conversations, messages, model catalog, and settings are persisted in local **Room SQLite**.
- API keys (and optional Ollama proxy tokens) stay exclusively in **Android Keystore AES-256-GCM** encrypted storage—never in SQLite or exports.
- Send `/error rate_limit` or tap **Stop** mid-stream to verify recoverable errors and `STOPPED` / `INCOMPLETE` persistence.

```kotlin
// Trayi Milestone 6A — Native OpenAI + Gemini + Claude + OpenRouter + Ollama + Local Room SQLite
val pillars = listOf("Native OpenAI SSE", "Native Gemini SSE", "Native Claude SSE", "OpenRouter SSE", "Ollama NDJSON")
```
                    """.trimIndent(),
                    modelId = "mock/trayi-fast",
                    providerName = "Development Mock",
                    isMockResponse = true,
                    status = MessageStatus.COMPLETED,
                    createdAtEpochMs = now - 30_000L,
                ),
            ),
        )
    }

    fun exportSecretFreeJson(conversations: List<Conversation>): String {
        val buffer = Buffer()
        JsonWriter.of(buffer).use { writer ->
            writer.indent = "  "
            writer.beginObject()
            writer.name("app").value("Trayi")
            writer.name("schemaVersion").value(2)
            writer.name("containsSecrets").value(false)
            writer.name("conversations")
            writer.beginArray()
            for (conv in conversations) {
                writer.beginObject()
                writer.name("id").value(conv.id)
                writer.name("title").value(conv.title)
                writer.name("modelId").value(conv.activeModelId)
                writer.name("updatedAtEpochMs").value(conv.updatedAtEpochMs)
                writer.name("messages")
                writer.beginArray()
                val exportable = conv.messages.filter { it.status != MessageStatus.STREAMING }
                for (msg in exportable) {
                    writer.beginObject()
                    writer.name("role").value(msg.role.name.lowercase())
                    writer.name("status").value(msg.status.name.lowercase())
                    writer.name("isMockResponse").value(msg.isMockResponse)
                    writer.name("content").value(msg.content)
                    val attachments = msg.parts.filterIsInstance<com.example.trayi.ai.contracts.MessagePart.AttachmentRef>()
                    if (attachments.isNotEmpty()) {
                        writer.name("attachments")
                        writer.beginArray()
                        for (att in attachments) {
                            writer.beginObject()
                            writer.name("fileName").value(att.fileName)
                            writer.name("mimeType").value(att.mimeType)
                            writer.name("category").value(att.category)
                            writer.name("sizeBytes").value(att.sizeBytes)
                            att.pageCount?.let { writer.name("pageCount").value(it) }
                            att.durationMs?.let { writer.name("durationMs").value(it) }
                            writer.name("isTruncated").value(att.isTruncated)
                            att.deliverySummary?.let { writer.name("deliverySummary").value(it) }
                            writer.endObject()
                        }
                        writer.endArray()
                    }
                    writer.name("createdAtEpochMs").value(msg.createdAtEpochMs)
                    writer.endObject()
                }
                writer.endArray()
                writer.endObject()
            }
            writer.endArray()
            writer.endObject()
        }
        return buffer.readUtf8()
    }
}

/**
 * In-memory fake implementation retained for fast JVM unit tests that do not require SQLite.
 */
class InMemoryTrayiRepository : TrayiRepository {

    private val _providerProfiles = MutableStateFlow(DefaultSeedData.initialProfiles())
    override val providerProfiles: Flow<List<ProviderProfile>> = _providerProfiles.asStateFlow()

    private val _conversations = MutableStateFlow(listOf(DefaultSeedData.welcomeConversation()))
    override val conversations: Flow<List<Conversation>> = _conversations.asStateFlow()

    private val _modelCatalog = MutableStateFlow<List<ModelInfo>>(emptyList())
    override val modelCatalog: Flow<List<ModelInfo>> = _modelCatalog.asStateFlow()

    private val _appSettings = MutableStateFlow(AppSettings())
    override val appSettings: Flow<AppSettings> = _appSettings.asStateFlow()

    override fun observeModelsForProfile(profileId: String): Flow<List<ModelInfo>> =
        _modelCatalog.map { all -> all.filter { it.providerProfileId == profileId } }

    override suspend fun initialize() = Unit

    override suspend fun getConversationOnce(conversationId: String): Conversation? =
        _conversations.value.firstOrNull { it.id == conversationId }

    override suspend fun getProviderProfilesOnce(): List<ProviderProfile> =
        _providerProfiles.value

    override suspend fun createConversation(
        providerProfileId: String,
        modelId: String,
        title: String,
    ): Conversation {
        val timestamp = System.currentTimeMillis()
        val created = Conversation(
            id = "conv_${UUID.randomUUID()}",
            title = title,
            activeProviderProfileId = providerProfileId,
            activeModelId = modelId,
            messages = emptyList(),
            createdAtEpochMs = timestamp,
            updatedAtEpochMs = timestamp,
        )
        _conversations.update { current -> listOf(created) + current }
        return created
    }

    override suspend fun upsertConversation(conversation: Conversation) {
        _conversations.update { current ->
            val exists = current.any { it.id == conversation.id }
            val updatedList = if (exists) {
                current.map { if (it.id == conversation.id) conversation else it }
            } else {
                listOf(conversation) + current
            }
            updatedList.sortedByDescending { it.updatedAtEpochMs }
        }
    }

    override suspend fun startStreamingTurn(
        conversation: Conversation,
        userMessage: ChatMessage?,
        assistantPlaceholder: ChatMessage,
        isRetry: Boolean,
    ) {
        val baseMessages = if (isRetry) {
            conversation.messages.dropLastWhile {
                it.role == MessageRole.ASSISTANT && it.status != MessageStatus.COMPLETED
            }
        } else {
            if (userMessage != null) conversation.messages + userMessage else conversation.messages
        }
        upsertConversation(
            conversation.copy(
                messages = baseMessages + assistantPlaceholder,
                updatedAtEpochMs = assistantPlaceholder.createdAtEpochMs,
            ),
        )
    }

    override suspend fun updateAssistantMessage(
        conversationId: String,
        message: ChatMessage,
        updatedAtEpochMs: Long,
    ) {
        _conversations.update { current ->
            current.map { conv ->
                if (conv.id == conversationId) {
                    val exists = conv.messages.any { it.id == message.id }
                    val updatedMsgs = if (exists) {
                        conv.messages.map { if (it.id == message.id) message else it }
                    } else {
                        conv.messages + message
                    }
                    conv.copy(messages = updatedMsgs, updatedAtEpochMs = updatedAtEpochMs)
                } else {
                    conv
                }
            }.sortedByDescending { it.updatedAtEpochMs }
        }
    }

    override suspend fun removeMessage(conversationId: String, messageId: String) {
        _conversations.update { current ->
            current.map { conv ->
                if (conv.id == conversationId) {
                    conv.copy(messages = conv.messages.filterNot { it.id == messageId })
                } else {
                    conv
                }
            }
        }
    }

    override suspend fun updateConversationActiveModel(
        conversationId: String,
        providerProfileId: String,
        modelId: String,
    ) {
        _conversations.update { current ->
            current.map { conv ->
                if (conv.id == conversationId) {
                    conv.copy(activeProviderProfileId = providerProfileId, activeModelId = modelId)
                } else {
                    conv
                }
            }
        }
    }

    override suspend fun renameConversation(conversationId: String, newTitle: String) {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return
        _conversations.update { current ->
            current.map { conv ->
                if (conv.id == conversationId) {
                    conv.copy(title = trimmed, updatedAtEpochMs = System.currentTimeMillis())
                } else {
                    conv
                }
            }
        }
    }

    override suspend fun deleteConversation(conversationId: String) {
        _conversations.update { current -> current.filterNot { it.id == conversationId } }
    }

    override suspend fun deleteAllConversations() {
        _conversations.value = emptyList()
    }

    override suspend fun upsertProviderProfile(profile: ProviderProfile) {
        _providerProfiles.update { current ->
            val exists = current.any { it.id == profile.id }
            if (exists) {
                current.map { if (it.id == profile.id) profile else it }
            } else {
                current + profile
            }
        }
    }

    override suspend fun deleteProviderProfile(profileId: String) {
        if (profileId == DevelopmentMockProvider.PROFILE_ID) return
        _providerProfiles.update { current -> current.filterNot { it.id == profileId } }
        _modelCatalog.update { current -> current.filterNot { it.providerProfileId == profileId } }
    }

    override suspend fun isCredentialAliasShared(alias: String, excludeProfileId: String): Boolean {
        return _providerProfiles.value.any {
            it.id != excludeProfileId && it.credentialRef?.keyAlias == alias
        }
    }

    override suspend fun replaceModelsForProfile(profileId: String, models: List<ModelInfo>) {
        val profile = _providerProfiles.value.firstOrNull { it.id == profileId } ?: return
        val scoped = models
            .filter { it.providerProfileId == profileId && it.id.isNotBlank() }
            .distinctBy { it.id }
            .map { it.copy(providerProfileId = profileId, providerType = profile.providerType) }
        _modelCatalog.update { current ->
            current.filterNot { it.providerProfileId == profileId } + scoped
        }
    }

    override suspend fun updateAppSettings(settings: AppSettings) {
        _appSettings.value = settings
    }

    override suspend fun exportConversationsSecretFreeJson(): String =
        DefaultSeedData.exportSecretFreeJson(_conversations.value)
}
