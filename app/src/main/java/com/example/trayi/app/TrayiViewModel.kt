package com.example.trayi.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.trayi.ai.contracts.ChatMessage
import com.example.trayi.ai.contracts.ConnectionTestResult
import com.example.trayi.ai.contracts.Conversation
import com.example.trayi.ai.contracts.CredentialReference
import com.example.trayi.ai.contracts.GenerationConfig
import com.example.trayi.ai.contracts.GenerationState
import com.example.trayi.ai.contracts.MessageRole
import com.example.trayi.ai.contracts.MessageStatus
import com.example.trayi.ai.contracts.ModelInfo
import com.example.trayi.ai.contracts.ProviderError
import com.example.trayi.ai.contracts.ProviderProfile
import com.example.trayi.ai.contracts.ProviderType
import com.example.trayi.ai.providers.mock.DevelopmentMockProvider
import com.example.trayi.ai.providers.ollama.OllamaProvider
import com.example.trayi.core.security.EndpointValidator
import com.example.trayi.core.security.VaultCryptoException
import com.example.trayi.data.local.database.AppSettings
import com.example.trayi.di.TrayiContainer
import com.example.ui.theme.ThemePreference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class TrayiUiState(
    val conversations: List<Conversation> = emptyList(),
    val activeConversationId: String? = null,
    val providerProfiles: List<ProviderProfile> = emptyList(),
    val availableModels: List<ModelInfo> = emptyList(),
    val selectedProviderProfileId: String = DevelopmentMockProvider.PROFILE_ID,
    val selectedModelId: String = "mock/trayi-fast",
    val composerText: String = "",
    val generationState: GenerationState = GenerationState.Idle,
    val searchQuery: String = "",
    val themePreference: ThemePreference = ThemePreference.SYSTEM,
    val connectionTestResults: Map<String, ConnectionTestResult> = emptyMap(),
    val testingProfileId: String? = null,
    val refreshingModelsProfileId: String? = null,
    val isHardwareBackedVault: Boolean = false,
    val isStorageReady: Boolean = false,
    val storageError: String? = null,
    val snackbarMessage: String? = null,
) {
    /**
     * Overlays live in-memory streaming chunks onto the active conversation so
     * tokens render at 60fps without requiring a SQLite write per token.
     */
    val activeConversation: Conversation?
        get() {
            val base = conversations.firstOrNull { it.id == activeConversationId } ?: return null
            val streaming = generationState as? GenerationState.Streaming ?: return base
            if (base.messages.none { it.id == streaming.messageId }) return base
            return base.copy(
                messages = base.messages.map { msg ->
                    if (msg.id == streaming.messageId && msg.status == MessageStatus.STREAMING) {
                        msg.copy(content = streaming.partialText)
                    } else {
                        msg
                    }
                },
            )
        }

    val selectedProfile: ProviderProfile?
        get() = providerProfiles.firstOrNull { it.id == selectedProviderProfileId }

    val selectedModel: ModelInfo?
        get() = availableModels.firstOrNull {
            it.id == selectedModelId && it.providerProfileId == selectedProviderProfileId
        } ?: availableModels.firstOrNull { it.providerProfileId == selectedProviderProfileId }

    val filteredConversations: List<Conversation>
        get() {
            val q = searchQuery.trim().lowercase()
            if (q.isEmpty()) return conversations
            return conversations.filter { conv ->
                conv.title.lowercase().contains(q) ||
                    conv.activeModelId.lowercase().contains(q) ||
                    conv.messages.any { it.content.lowercase().contains(q) }
            }
        }
}

class TrayiViewModel(
    private val container: TrayiContainer,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        TrayiUiState(isHardwareBackedVault = container.credentialVault.isHardwareBacked),
    )
    val uiState: StateFlow<TrayiUiState> = _uiState.asStateFlow()

    private var activeGenerationJob: Job? = null
    private var activeGenerationToken: String? = null
    private var lastLoadedSettings: AppSettings = AppSettings()

    init {
        viewModelScope.launch {
            try {
                container.repository.initialize()
                _uiState.update { it.copy(isStorageReady = true, storageError = null) }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isStorageReady = true,
                        storageError = "Local database initialization failed. Restart the app if storage remains unavailable.",
                    )
                }
            }
        }

        // Observe persisted app settings (theme + last selected model/provider)
        viewModelScope.launch {
            container.repository.appSettings.collect { settings ->
                lastLoadedSettings = settings
                _uiState.update { state ->
                    state.copy(
                        themePreference = settings.themePreference,
                        selectedProviderProfileId = settings.selectedProviderProfileId,
                        selectedModelId = settings.selectedModelId,
                    )
                }
            }
        }

        // Observe persisted conversations and messages reactively
        viewModelScope.launch {
            container.repository.conversations.collect { convs ->
                _uiState.update { state ->
                    val resolvedActiveId = when {
                        state.activeConversationId != null &&
                            convs.any { it.id == state.activeConversationId } -> state.activeConversationId
                        else -> convs.firstOrNull()?.id
                    }
                    state.copy(
                        conversations = convs,
                        activeConversationId = resolvedActiveId,
                    )
                }
            }
        }

        // Observe persisted model catalog
        viewModelScope.launch {
            container.repository.modelCatalog.collect { persistedModels ->
                if (persistedModels.isNotEmpty()) {
                    _uiState.update { state ->
                        val validModelId = if (persistedModels.any {
                                it.id == state.selectedModelId && it.providerProfileId == state.selectedProviderProfileId
                            }
                        ) {
                            state.selectedModelId
                        } else {
                            persistedModels.firstOrNull { it.providerProfileId == state.selectedProviderProfileId }?.id
                                ?: state.selectedModelId
                        }
                        state.copy(
                            availableModels = persistedModels,
                            selectedModelId = validModelId,
                        )
                    }
                }
            }
        }

        // Observe persisted non-secret provider profiles & hydrate vault status in-memory only
        viewModelScope.launch {
            container.repository.providerProfiles.collect { rawProfiles ->
                val hydratedProfiles = rawProfiles.map { profile ->
                    if (profile.isDevelopmentMock) {
                        profile
                    } else {
                        val alias = profile.credentialRef?.keyAlias ?: "vault_key_${profile.id}"
                        val hasSecret = runCatching { container.credentialVault.hasKey(alias) }.getOrDefault(false)
                        val preview = if (hasSecret) {
                            runCatching { container.credentialVault.getKeyPreview(alias) }.getOrNull()
                        } else {
                            null
                        }
                        if (hasSecret) {
                            profile.copy(
                                credentialRef = CredentialReference(
                                    keyAlias = alias,
                                    hasStoredSecret = true,
                                    maskedPreview = preview,
                                ),
                            )
                        } else {
                            profile.copy(credentialRef = null)
                        }
                    }
                }

                // Refresh catalog entries from adapters and persist into Room model_catalog;
                // preserve existing cached Room models for any profile whose live discovery fails offline.
                // For Ollama (which requires no API key), avoid unsolicited startup network probes that
                // could hang when the user is away from their LAN; refresh live via Test Connection or Refresh Models.
                val existingCachedModels = _uiState.value.availableModels
                val discovered = mutableListOf<ModelInfo>()
                for (profile in hydratedProfiles) {
                    if (profile.providerType == ProviderType.OLLAMA) {
                        val cachedForOllama = existingCachedModels.filter { it.providerProfileId == profile.id }
                        val configuredId = profile.defaultModelId.trim().ifBlank { OllamaProvider.FALLBACK_MODEL_ID }
                        val isStaleFallback = cachedForOllama.size == 1 &&
                            cachedForOllama.first().description.startsWith("Configured default Ollama model.") &&
                            cachedForOllama.first().id != configuredId
                        if (cachedForOllama.isNotEmpty() && !isStaleFallback) {
                            discovered.addAll(cachedForOllama)
                        } else {
                            val fallback = OllamaProvider.fallbackModelsFor(profile)
                            discovered.addAll(fallback)
                            runCatching {
                                container.repository.replaceModelsForProfile(profile.id, fallback)
                            }
                        }
                        continue
                    }
                    val adapter = container.providerRegistry.resolve(profile)
                    adapter.discoverModels(profile).onSuccess { models ->
                        if (models.isNotEmpty()) {
                            discovered.addAll(models)
                            runCatching {
                                container.repository.replaceModelsForProfile(profile.id, models)
                            }
                        } else {
                            discovered.addAll(existingCachedModels.filter { it.providerProfileId == profile.id })
                        }
                    }.onFailure {
                        discovered.addAll(existingCachedModels.filter { it.providerProfileId == profile.id })
                    }
                }

                _uiState.update { state ->
                    val validProfileId = if (hydratedProfiles.any { it.id == state.selectedProviderProfileId }) {
                        state.selectedProviderProfileId
                    } else {
                        hydratedProfiles.firstOrNull()?.id ?: DevelopmentMockProvider.PROFILE_ID
                    }
                    val effectiveModels = discovered.ifEmpty { state.availableModels }
                    val validModelId = if (effectiveModels.any {
                            it.id == state.selectedModelId && it.providerProfileId == validProfileId
                        }
                    ) {
                        state.selectedModelId
                    } else {
                        effectiveModels.firstOrNull { it.providerProfileId == validProfileId }?.id
                            ?: "mock/trayi-fast"
                    }
                    state.copy(
                        providerProfiles = hydratedProfiles,
                        availableModels = effectiveModels,
                        selectedProviderProfileId = validProfileId,
                        selectedModelId = validModelId,
                    )
                }
            }
        }
    }

    fun onComposerTextChanged(text: String) {
        _uiState.update { it.copy(composerText = text) }
    }

    fun onSearchQueryChanged(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun setThemePreference(preference: ThemePreference) {
        _uiState.update { it.copy(themePreference = preference) }
        val updated = lastLoadedSettings.copy(
            themePreference = preference,
            selectedProviderProfileId = _uiState.value.selectedProviderProfileId,
            selectedModelId = _uiState.value.selectedModelId,
            updatedAtEpochMs = System.currentTimeMillis(),
        )
        viewModelScope.launch {
            runCatching { container.repository.updateAppSettings(updated) }
        }
    }

    fun consumeSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    fun showMessage(message: String) {
        _uiState.update { it.copy(snackbarMessage = message) }
    }

    fun dismissError() {
        _uiState.update { state ->
            if (state.generationState is GenerationState.Failed) {
                state.copy(generationState = GenerationState.Idle)
            } else {
                state
            }
        }
    }

    fun startNewConversation() {
        stopGeneration()
        val state = _uiState.value
        viewModelScope.launch {
            val created = container.repository.createConversation(
                providerProfileId = state.selectedProviderProfileId,
                modelId = state.selectedModelId,
                title = "New conversation",
            )
            _uiState.update {
                it.copy(
                    activeConversationId = created.id,
                    generationState = GenerationState.Idle,
                    composerText = "",
                )
            }
        }
    }

    fun selectConversation(conversationId: String) {
        if (_uiState.value.activeConversationId == conversationId) return
        stopGeneration()
        val conv = _uiState.value.conversations.firstOrNull { it.id == conversationId } ?: return
        _uiState.update {
            it.copy(
                activeConversationId = conv.id,
                selectedProviderProfileId = conv.activeProviderProfileId,
                selectedModelId = conv.activeModelId,
                generationState = GenerationState.Idle,
            )
        }
    }

    fun selectModel(profileId: String, modelId: String) {
        _uiState.update { state ->
            state.copy(
                selectedProviderProfileId = profileId,
                selectedModelId = modelId,
            )
        }
        val activeConvId = _uiState.value.activeConversationId
        val updatedSettings = lastLoadedSettings.copy(
            themePreference = _uiState.value.themePreference,
            selectedProviderProfileId = profileId,
            selectedModelId = modelId,
            updatedAtEpochMs = System.currentTimeMillis(),
        )
        viewModelScope.launch {
            runCatching { container.repository.updateAppSettings(updatedSettings) }
            if (activeConvId != null) {
                // Preserve existing messages while updating active model on the current conversation
                runCatching {
                    container.repository.updateConversationActiveModel(activeConvId, profileId, modelId)
                }
            }
        }
    }

    fun renameConversation(conversationId: String, newTitle: String) {
        val cleaned = newTitle.trim()
        if (cleaned.isEmpty()) return
        viewModelScope.launch {
            container.repository.renameConversation(conversationId, cleaned)
            showMessage("Conversation renamed")
        }
    }

    fun deleteConversation(conversationId: String) {
        if (_uiState.value.activeConversationId == conversationId) {
            stopGeneration()
            _uiState.update { it.copy(generationState = GenerationState.Idle) }
        }
        viewModelScope.launch {
            container.repository.deleteConversation(conversationId)
            showMessage("Conversation deleted")
        }
    }

    fun deleteAllLocalConversations() {
        stopGeneration()
        viewModelScope.launch {
            container.repository.deleteAllConversations()
            _uiState.update {
                it.copy(
                    activeConversationId = null,
                    generationState = GenerationState.Idle,
                    snackbarMessage = "All local conversations deleted",
                )
            }
        }
    }

    fun exportConversationsSecretFreeJson(onExportReady: (String) -> Unit) {
        viewModelScope.launch {
            val json = container.repository.exportConversationsSecretFreeJson()
            onExportReady(json)
        }
    }

    fun sendMessage(overridePrompt: String? = null, isRetry: Boolean = false) {
        val currentState = _uiState.value
        // Guard against rapid-tap duplicate submissions while a generation is active
        if (currentState.generationState is GenerationState.Submitting ||
            currentState.generationState is GenerationState.Streaming
        ) {
            return
        }

        val prompt = (overridePrompt ?: currentState.composerText).trim()
        if (prompt.isEmpty()) return

        val profile = currentState.selectedProfile ?: return
        val model = currentState.selectedModel ?: return

        val myToken = UUID.randomUUID().toString()
        activeGenerationToken = myToken

        _uiState.update {
            it.copy(
                composerText = if (overridePrompt == null) "" else it.composerText,
                generationState = GenerationState.Submitting,
            )
        }

        activeGenerationJob = viewModelScope.launch {
            val now = System.currentTimeMillis()
            val baseConversation = currentState.activeConversation ?: container.repository.createConversation(
                providerProfileId = profile.id,
                modelId = model.id,
                title = generateLocalTitle(prompt),
            )

            val updatedTitle = if (baseConversation.title == "New conversation" || baseConversation.messages.isEmpty()) {
                generateLocalTitle(prompt)
            } else {
                baseConversation.title
            }

            val userMessage = if (isRetry) {
                null
            } else {
                ChatMessage(
                    id = "msg_u_${UUID.randomUUID()}",
                    conversationId = baseConversation.id,
                    role = MessageRole.USER,
                    content = prompt,
                    status = MessageStatus.COMPLETED,
                    createdAtEpochMs = now,
                )
            }

            val historyForProvider = if (isRetry) {
                baseConversation.messages.dropLastWhile {
                    it.role == MessageRole.ASSISTANT && it.status != MessageStatus.COMPLETED
                }
            } else {
                baseConversation.messages + listOfNotNull(userMessage)
            }

            val assistantMessageId = "msg_a_${UUID.randomUUID()}"
            val streamingPlaceholder = ChatMessage(
                id = assistantMessageId,
                conversationId = baseConversation.id,
                role = MessageRole.ASSISTANT,
                content = "",
                modelId = model.id,
                providerName = profile.displayName,
                isMockResponse = profile.isDevelopmentMock,
                status = MessageStatus.STREAMING,
                createdAtEpochMs = now + 1L,
            )

            val targetConversation = baseConversation.copy(
                title = updatedTitle,
                activeProviderProfileId = profile.id,
                activeModelId = model.id,
                updatedAtEpochMs = now,
            )

            container.repository.startStreamingTurn(
                conversation = targetConversation,
                userMessage = userMessage,
                assistantPlaceholder = streamingPlaceholder,
                isRetry = isRetry,
            )

            if (activeGenerationToken == myToken) {
                _uiState.update { it.copy(activeConversationId = targetConversation.id) }
            }

            val adapter = container.providerRegistry.resolve(profile)
            val buffer = StringBuilder()
            var lastCheckpointTimeMs = now
            var lastCheckpointLength = 0

            try {
                var finalUsage = streamingPlaceholder.usage
                adapter.streamChat(
                    profile = profile,
                    model = model,
                    messages = historyForProvider,
                    config = GenerationConfig(),
                ).catch { throwable ->
                    throw throwable
                }.collect { chunk ->
                    if (!isActive || activeGenerationToken != myToken) return@collect
                    if (chunk.deltaText.isNotEmpty()) {
                        buffer.append(chunk.deltaText)
                    }
                    if (chunk.usage != null) {
                        finalUsage = chunk.usage
                    }
                    val partial = buffer.toString()
                    if (_uiState.value.activeConversationId == targetConversation.id) {
                        _uiState.update {
                            it.copy(generationState = GenerationState.Streaming(assistantMessageId, partial))
                        }
                    }

                    // Throttled SQLite checkpointing: persists STREAMING progress periodically
                    // without writing on every single token (limits churn + protects against process death).
                    val currentTimeMs = System.currentTimeMillis()
                    val charsSinceCheckpoint = partial.length - lastCheckpointLength
                    if (partial.isNotEmpty() &&
                        (currentTimeMs - lastCheckpointTimeMs >= STREAM_CHECKPOINT_INTERVAL_MS ||
                            charsSinceCheckpoint >= STREAM_CHECKPOINT_CHAR_THRESHOLD)
                    ) {
                        lastCheckpointTimeMs = currentTimeMs
                        lastCheckpointLength = partial.length
                        container.repository.updateAssistantMessage(
                            conversationId = targetConversation.id,
                            message = streamingPlaceholder.copy(
                                content = partial,
                                status = MessageStatus.STREAMING,
                                usage = finalUsage,
                            ),
                            updatedAtEpochMs = currentTimeMs,
                        )
                    }
                }

                if (!isActive || activeGenerationToken != myToken) return@launch

                val finalText = buffer.toString()
                if (finalText.isBlank()) {
                    throw ProviderError.MalformedResponse("Provider stream ended without returning any content.")
                }

                // Mark COMPLETED only after the entire stream finishes cleanly
                container.repository.updateAssistantMessage(
                    conversationId = targetConversation.id,
                    message = streamingPlaceholder.copy(
                        content = finalText,
                        status = MessageStatus.COMPLETED,
                        usage = finalUsage,
                        error = null,
                    ),
                    updatedAtEpochMs = System.currentTimeMillis(),
                )
                if (_uiState.value.activeConversationId == targetConversation.id) {
                    _uiState.update { it.copy(generationState = GenerationState.Completed(assistantMessageId)) }
                }
            } catch (_: CancellationException) {
                val partial = buffer.toString()
                withContext(NonCancellable) {
                    if (partial.isBlank()) {
                        container.repository.removeMessage(targetConversation.id, assistantMessageId)
                    } else {
                        // Never mark cancelled partial output as COMPLETED
                        container.repository.updateAssistantMessage(
                            conversationId = targetConversation.id,
                            message = streamingPlaceholder.copy(
                                content = partial,
                                status = MessageStatus.CANCELLED,
                                usage = null,
                                error = null,
                            ),
                            updatedAtEpochMs = System.currentTimeMillis(),
                        )
                    }
                }
                if (activeGenerationToken == myToken &&
                    _uiState.value.activeConversationId == targetConversation.id
                ) {
                    _uiState.update {
                        it.copy(generationState = GenerationState.Cancelled(assistantMessageId, partial))
                    }
                }
            } catch (throwable: Throwable) {
                if (activeGenerationToken != myToken) return@launch
                val providerError = when (throwable) {
                    is ProviderError -> throwable
                    else -> ProviderError.NetworkFailure(
                        EndpointValidator.redactSecretsInText(
                            throwable.message ?: "Unexpected error while communicating with provider.",
                        ),
                    )
                }
                val partial = buffer.toString()
                if (partial.isBlank()) {
                    container.repository.removeMessage(targetConversation.id, assistantMessageId)
                } else {
                    // Preserve useful partial output on stream failure, explicitly marked FAILED (INCOMPLETE)
                    container.repository.updateAssistantMessage(
                        conversationId = targetConversation.id,
                        message = streamingPlaceholder.copy(
                            content = partial,
                            status = MessageStatus.FAILED,
                            usage = null,
                            error = providerError,
                        ),
                        updatedAtEpochMs = System.currentTimeMillis(),
                    )
                }
                if (_uiState.value.activeConversationId == targetConversation.id) {
                    _uiState.update {
                        it.copy(
                            generationState = GenerationState.Failed(
                                error = providerError,
                                retryablePrompt = if (providerError.isRetryable) prompt else null,
                            ),
                        )
                    }
                }
            } finally {
                if (activeGenerationToken == myToken) {
                    activeGenerationJob = null
                    activeGenerationToken = null
                }
            }
        }
    }

    fun stopGeneration() {
        val job = activeGenerationJob ?: return
        if (job.isActive) {
            job.cancel(CancellationException("User cancelled generation"))
        }
    }

    fun retryLastFailedGeneration() {
        val failed = _uiState.value.generationState as? GenerationState.Failed ?: return
        val prompt = failed.retryablePrompt ?: return
        _uiState.update { it.copy(generationState = GenerationState.Idle) }
        sendMessage(overridePrompt = prompt, isRetry = true)
    }

    fun testProviderConnection(profileId: String) {
        val profile = _uiState.value.providerProfiles.firstOrNull { it.id == profileId } ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(testingProfileId = profileId) }
            val adapter = container.providerRegistry.resolve(profile)
            var result = adapter.testConnection(profile)
            if (result.success) {
                adapter.discoverModels(profile)
                    .onSuccess { refreshedModels ->
                        if (refreshedModels.isNotEmpty()) {
                            runCatching {
                                container.repository.replaceModelsForProfile(profile.id, refreshedModels)
                            }
                        }
                    }
                    .onFailure { err ->
                        val reason = (err as? ProviderError)?.userMessage
                            ?: "Model discovery failed; previously cached models were preserved."
                        result = result.copy(
                            detail = "${result.detail} Model refresh skipped: $reason",
                        )
                    }
            }
            _uiState.update { state ->
                state.copy(
                    testingProfileId = null,
                    connectionTestResults = state.connectionTestResults + (profileId to result),
                )
            }
        }
    }

    /**
     * Explicitly refreshes the model catalog for a provider profile.
     * On failure, preserves any previously cached Room models and surfaces a sanitized error.
     */
    fun refreshProviderModels(profileId: String) {
        val profile = _uiState.value.providerProfiles.firstOrNull { it.id == profileId } ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(refreshingModelsProfileId = profileId) }
            val adapter = container.providerRegistry.resolve(profile)
            adapter.discoverModels(profile)
                .onSuccess { models ->
                    if (models.isNotEmpty()) {
                        runCatching {
                            container.repository.replaceModelsForProfile(profile.id, models)
                        }
                        showMessage("Refreshed ${models.size} model(s) for ${profile.displayName}")
                    } else {
                        showMessage("No models returned for ${profile.displayName}; cached models preserved.")
                    }
                }
                .onFailure { err ->
                    val safeMsg = (err as? ProviderError)?.userMessage
                        ?: EndpointValidator.redactSecretsInText(
                            err.message ?: "Model discovery failed. Cached models were preserved.",
                        )
                    showMessage("Model refresh failed (cached models preserved): $safeMsg")
                }
            _uiState.update { it.copy(refreshingModelsProfileId = null) }
        }
    }

    fun saveProviderProfile(
        existingId: String?,
        displayName: String,
        providerType: ProviderType,
        baseUrl: String,
        defaultModelId: String,
        rawApiKey: String,
        requiresApiKey: Boolean = providerType.requiresApiKey,
        customHeadersText: String = "",
    ): String? {
        val cleanedName = displayName.trim()
        if (cleanedName.isEmpty()) return "Display name is required."

        val validation = EndpointValidator.validateEndpointUrl(baseUrl, providerType)
        if (!validation.isValid) return validation.errorMessage ?: "Invalid endpoint URL."

        val cleanedModel = defaultModelId.trim()
        if (cleanedModel.isEmpty()) return "Enter a default model identifier."

        val parsedHeadersResult = EndpointValidator.parseCustomHeadersText(customHeadersText)
        val validatedHeaders = parsedHeadersResult.getOrElse { err ->
            return err.message ?: "Invalid custom headers."
        }

        val profileId = existingId ?: "profile_${UUID.randomUUID()}"
        val existing = _uiState.value.providerProfiles.firstOrNull { it.id == profileId }

        viewModelScope.launch {
            val keyAlias = existing?.credentialRef?.keyAlias ?: "vault_key_$profileId"
            val updatedCredRef = if (rawApiKey.isNotBlank()) {
                val chars = rawApiKey.trim().toCharArray()
                try {
                    container.credentialVault.storeKey(keyAlias, chars)
                } catch (e: VaultCryptoException) {
                    showMessage(e.message ?: "Failed to encrypt API key in Keystore.")
                    return@launch
                } finally {
                    chars.fill('\u0000')
                }
            } else {
                existing?.credentialRef
            }

            val profile = ProviderProfile(
                id = profileId,
                displayName = cleanedName,
                providerType = providerType,
                baseUrl = validation.normalizedUrl ?: baseUrl.trim(),
                credentialRef = updatedCredRef,
                customHeaders = validatedHeaders,
                requiresApiKey = requiresApiKey,
                isEnabled = true,
                isDevelopmentMock = providerType == ProviderType.DEVELOPMENT_MOCK,
                defaultModelId = cleanedModel,
                createdAtEpochMs = existing?.createdAtEpochMs ?: System.currentTimeMillis(),
            )
            container.repository.upsertProviderProfile(profile)
            showMessage("Saved ${profile.displayName} profile")
        }
        return null
    }

    fun deleteStoredCredential(profileId: String) {
        val profile = _uiState.value.providerProfiles.firstOrNull { it.id == profileId } ?: return
        val alias = profile.credentialRef?.keyAlias ?: "vault_key_${profile.id}"
        viewModelScope.launch {
            val shared = container.repository.isCredentialAliasShared(alias, excludeProfileId = profileId)
            if (!shared) {
                container.credentialVault.deleteKey(alias)
            }
            container.repository.upsertProviderProfile(
                profile.copy(credentialRef = null),
            )
            _uiState.update { state ->
                state.copy(
                    connectionTestResults = state.connectionTestResults - profileId,
                )
            }
            showMessage("Credential removed from encrypted vault")
        }
    }

    /**
     * Deletes a custom provider profile from Room and removes its associated vault
     * credential ONLY if no other persisted profile references the same key alias.
     */
    fun deleteProviderProfile(profileId: String) {
        if (profileId == DevelopmentMockProvider.PROFILE_ID) return
        val profile = _uiState.value.providerProfiles.firstOrNull { it.id == profileId } ?: return
        val alias = profile.credentialRef?.keyAlias
        viewModelScope.launch {
            if (!alias.isNullOrBlank()) {
                val shared = container.repository.isCredentialAliasShared(alias, excludeProfileId = profileId)
                if (!shared) {
                    container.credentialVault.deleteKey(alias)
                }
            }
            container.repository.deleteProviderProfile(profileId)
            _uiState.update { state ->
                val resetToMock = state.selectedProviderProfileId == profileId
                state.copy(
                    selectedProviderProfileId = if (resetToMock) DevelopmentMockProvider.PROFILE_ID else state.selectedProviderProfileId,
                    selectedModelId = if (resetToMock) "mock/trayi-fast" else state.selectedModelId,
                    connectionTestResults = state.connectionTestResults - profileId,
                    snackbarMessage = "Deleted ${profile.displayName} profile",
                )
            }
            if (_uiState.value.selectedProviderProfileId == DevelopmentMockProvider.PROFILE_ID) {
                runCatching {
                    container.repository.updateAppSettings(
                        lastLoadedSettings.copy(
                            themePreference = _uiState.value.themePreference,
                            selectedProviderProfileId = DevelopmentMockProvider.PROFILE_ID,
                            selectedModelId = "mock/trayi-fast",
                            updatedAtEpochMs = System.currentTimeMillis(),
                        ),
                    )
                }
            }
        }
    }

    private fun generateLocalTitle(prompt: String): String {
        val cleaned = prompt.replace(Regex("\\s+"), " ").trim()
        return if (cleaned.length <= 40) cleaned else cleaned.take(39) + "…"
    }

    override fun onCleared() {
        stopGeneration()
        super.onCleared()
    }

    companion object {
        const val STREAM_CHECKPOINT_INTERVAL_MS = 400L
        const val STREAM_CHECKPOINT_CHAR_THRESHOLD = 256

        fun factory(container: TrayiContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return TrayiViewModel(container) as T
                }
            }
    }
}
