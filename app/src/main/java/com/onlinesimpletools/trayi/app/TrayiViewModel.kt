package com.onlinesimpletools.trayi.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.ConnectionTestResult
import com.onlinesimpletools.trayi.ai.contracts.Conversation
import com.onlinesimpletools.trayi.ai.contracts.CredentialReference
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.GenerationState
import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.MessageStatus
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.providers.mock.DevelopmentMockProvider
import com.onlinesimpletools.trayi.ai.providers.ollama.OllamaProvider
import com.onlinesimpletools.trayi.ai.registry.PendingMilestoneAdapter
import com.onlinesimpletools.trayi.attachments.AttachmentCapabilityResolver
import com.onlinesimpletools.trayi.attachments.AttachmentCategory
import com.onlinesimpletools.trayi.attachments.AttachmentModelCompatibility
import com.onlinesimpletools.trayi.attachments.AttachmentProcessingState
import com.onlinesimpletools.trayi.attachments.AttachmentSource
import com.onlinesimpletools.trayi.attachments.AttachmentValidatorAndMimeDetector
import com.onlinesimpletools.trayi.attachments.ComposerAttachment
import com.onlinesimpletools.trayi.core.features.DeveloperFeature
import com.onlinesimpletools.trayi.core.features.DeveloperFeaturePolicy
import com.onlinesimpletools.trayi.core.security.EndpointValidator
import com.onlinesimpletools.trayi.core.security.VaultCryptoException
import com.onlinesimpletools.trayi.data.local.database.AppSettings
import com.onlinesimpletools.trayi.di.TrayiContainer
import com.onlinesimpletools.ui.theme.ThemePreference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
    val selectedProviderProfileId: String = DeveloperFeaturePolicy.DEFAULT_GA_PROVIDER_PROFILE_ID,
    val selectedModelId: String = DeveloperFeaturePolicy.DEFAULT_GA_MODEL_ID,
    val developerModeEnabled: Boolean = false,
    val featurePolicy: DeveloperFeaturePolicy = DeveloperFeaturePolicy(developerModeEnabled = false),
    val composerText: String = "",
    val stagedAttachments: List<ComposerAttachment> = emptyList(),
    val attachmentNotice: String? = null,
    val generationState: GenerationState = GenerationState.Idle,
    val searchQuery: String = "",
    val themePreference: ThemePreference = ThemePreference.SYSTEM,
    val connectionTestResults: Map<String, ConnectionTestResult> = emptyMap(),
    val modelRefreshErrors: Map<String, String> = emptyMap(),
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

    fun modelsForProfile(profileId: String): List<ModelInfo> =
        availableModels.filter { it.providerProfileId == profileId }

    val selectedProviderModels: List<ModelInfo>
        get() = modelsForProfile(selectedProviderProfileId)

    val selectedModel: ModelInfo?
        get() = availableModels.firstOrNull {
            it.id == selectedModelId && it.providerProfileId == selectedProviderProfileId
        } ?: availableModels.firstOrNull { it.providerProfileId == selectedProviderProfileId }

    fun isFeatureAvailable(feature: DeveloperFeature): Boolean =
        featurePolicy.isAvailable(feature)

    val isActiveModelRestrictedByDeveloperMode: Boolean
        get() = !featurePolicy.isAvailable(DeveloperFeature.DEVELOPMENT_MOCK_PROVIDER) &&
            DeveloperFeaturePolicy.isMockSelection(
                profileId = selectedProviderProfileId,
                modelId = selectedModelId,
                allProfiles = providerProfiles,
            )

    fun compatibilityFor(attachment: ComposerAttachment): AttachmentModelCompatibility {
        val providerType = selectedProfile?.providerType ?: ProviderType.OPENAI
        return AttachmentCapabilityResolver.assessStagedAttachmentForModel(
            attachment = attachment,
            providerType = providerType,
            model = selectedModel,
        )
    }

    val hasSupportedStagedAttachment: Boolean
        get() = stagedAttachments.any {
            it.state == AttachmentProcessingState.READY && compatibilityFor(it).isSupported
        }

    val shouldShowSendButton: Boolean
        get() = composerText.isNotBlank() || hasSupportedStagedAttachment

    val canSendComposer: Boolean
        get() {
            if (isActiveModelRestrictedByDeveloperMode) return false
            if (stagedAttachments.isEmpty()) {
                return composerText.isNotBlank()
            }
            return stagedAttachments.all {
                it.state == AttachmentProcessingState.READY && compatibilityFor(it).isSupported
            }
        }

    val filteredConversations: List<Conversation>
        get() {
            val q = searchQuery.trim().lowercase()
            if (q.isEmpty()) return conversations
            return conversations.filter { conv ->
                conv.title.lowercase().contains(q) ||
                    conv.activeModelId.lowercase().contains(q) ||
                    conv.messages.any { msg ->
                        msg.content.lowercase().contains(q) ||
                            msg.parts.filterIsInstance<MessagePart.AttachmentRef>()
                                .any { att -> att.fileName.lowercase().contains(q) }
                    }
            }
        }
}

class TrayiViewModel(
    private val container: TrayiContainer,
) : ViewModel() {

    private val initialDeveloperMode = container.developerModePreferences.isDeveloperModeEnabled.value

    private val _uiState = MutableStateFlow(
        TrayiUiState(
            developerModeEnabled = initialDeveloperMode,
            featurePolicy = DeveloperFeaturePolicy(developerModeEnabled = initialDeveloperMode),
            isHardwareBackedVault = container.credentialVault.isHardwareBacked,
        ),
    )
    val uiState: StateFlow<TrayiUiState> = _uiState.asStateFlow()

    private var activeGenerationJob: Job? = null
    private var activeGenerationToken: String? = null
    private var lastLoadedSettings: AppSettings = AppSettings()
    private var allHydratedProfiles: List<ProviderProfile> = emptyList()
    private var allPersistedModels: List<ModelInfo> = emptyList()
    private val discoveredProfileFingerprints = mutableMapOf<String, String>()
    private val attachmentJobs = mutableMapOf<String, Job>()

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

        // Observe centralized Developer Mode preference reactively
        viewModelScope.launch {
            container.developerModePreferences.isDeveloperModeEnabled.collect { enabled ->
                applyDeveloperModePolicy(enabled)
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
                allPersistedModels = persistedModels
                if (persistedModels.isNotEmpty()) {
                    _uiState.update { state ->
                        val policy = state.featurePolicy
                        val visibleProfiles = policy.filterVisibleProfiles(allHydratedProfiles)
                        val visibleModels = policy.filterVisibleModels(persistedModels, visibleProfiles)
                        val activeProfile = visibleProfiles.firstOrNull { it.id == state.selectedProviderProfileId }
                        val validModelId = if (activeProfile != null) {
                            resolveSafeModelIdForProfile(
                                profile = activeProfile,
                                candidateModelId = state.selectedModelId,
                                catalog = visibleModels,
                                preferCandidateIfValid = true,
                            )
                        } else {
                            state.selectedModelId
                        }
                        state.copy(
                            availableModels = visibleModels,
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
                allHydratedProfiles = hydratedProfiles

                // Publish policy-filtered profiles immediately so initial UI renders without waiting on async discovery
                _uiState.update { state ->
                    val policy = state.featurePolicy
                    val visibleProfiles = policy.filterVisibleProfiles(hydratedProfiles)
                    val isMockSelected = DeveloperFeaturePolicy.isMockSelection(
                        profileId = state.selectedProviderProfileId,
                        modelId = state.selectedModelId,
                        allProfiles = hydratedProfiles,
                    )
                    val resolvedProfileId = when {
                        visibleProfiles.any { it.id == state.selectedProviderProfileId } ->
                            state.selectedProviderProfileId
                        isMockSelected && !policy.isAvailable(DeveloperFeature.DEVELOPMENT_MOCK_PROVIDER) ->
                            // Keep mock selection flagged as restricted rather than silently switching to a paid/live provider
                            state.selectedProviderProfileId
                        else ->
                            visibleProfiles.firstOrNull()?.id
                                ?: DeveloperFeaturePolicy.DEFAULT_GA_PROVIDER_PROFILE_ID
                    }
                    state.copy(
                        providerProfiles = visibleProfiles,
                        selectedProviderProfileId = resolvedProfileId,
                    )
                }

                // Refresh catalog entries for policy-allowed adapters and persist into Room model_catalog;
                // preserve existing cached Room models for any profile whose live discovery fails offline.
                val policyAtStart = _uiState.value.featurePolicy
                val existingCachedModels = allPersistedModels.ifEmpty { _uiState.value.availableModels }
                val discovered = mutableListOf<ModelInfo>()
                val activeProfileIds = hydratedProfiles.mapTo(mutableSetOf()) { it.id }
                discoveredProfileFingerprints.keys.retainAll(activeProfileIds)

                for (profile in hydratedProfiles) {
                    val cachedForProfile = existingCachedModels.filter { it.providerProfileId == profile.id }
                    if (!policyAtStart.isProfileAllowed(profile)) {
                        discovered.addAll(cachedForProfile)
                        continue
                    }

                    if (profile.providerType == ProviderType.OLLAMA) {
                        val configuredId = profile.defaultModelId.trim().ifBlank { OllamaProvider.FALLBACK_MODEL_ID }
                        val isStaleFallback = cachedForProfile.size == 1 &&
                            cachedForProfile.first().description.startsWith("Configured default Ollama model.") &&
                            cachedForProfile.first().id != configuredId
                        if (cachedForProfile.isNotEmpty() && !isStaleFallback) {
                            discovered.addAll(cachedForProfile)
                        } else {
                            val fallback = OllamaProvider.fallbackModelsFor(profile)
                            discovered.addAll(fallback)
                            runCatching {
                                container.repository.replaceModelsForProfile(profile.id, fallback)
                            }
                        }
                        discoveredProfileFingerprints[profile.id] = profileDiscoveryFingerprint(profile)
                        continue
                    }

                    val fingerprint = profileDiscoveryFingerprint(profile)
                    val alreadyDiscoveredUnchanged = discoveredProfileFingerprints[profile.id] == fingerprint &&
                        cachedForProfile.isNotEmpty()
                    if (alreadyDiscoveredUnchanged) {
                        discovered.addAll(cachedForProfile)
                        continue
                    }

                    val adapter = container.providerRegistry.resolve(profile, policyAtStart)
                    adapter.discoverModels(profile).onSuccess { models ->
                        discoveredProfileFingerprints[profile.id] = fingerprint
                        if (models.isNotEmpty()) {
                            discovered.addAll(models)
                            runCatching {
                                container.repository.replaceModelsForProfile(profile.id, models)
                            }
                        } else {
                            discovered.addAll(cachedForProfile)
                        }
                    }.onFailure {
                        discovered.addAll(cachedForProfile)
                    }
                }

                if (discovered.isNotEmpty()) {
                    allPersistedModels = discovered
                }

                _uiState.update { state ->
                    val policy = state.featurePolicy
                    val visibleProfiles = policy.filterVisibleProfiles(hydratedProfiles)
                    val mergedAllModels = discovered.ifEmpty { allPersistedModels }
                    val visibleModels = policy.filterVisibleModels(mergedAllModels, visibleProfiles)
                    val activeVisibleProfile = visibleProfiles.firstOrNull { it.id == state.selectedProviderProfileId }
                    val isMockSelected = DeveloperFeaturePolicy.isMockSelection(
                        profileId = state.selectedProviderProfileId,
                        modelId = state.selectedModelId,
                        allProfiles = hydratedProfiles,
                    )
                    val resolvedProfile = when {
                        activeVisibleProfile != null -> activeVisibleProfile
                        isMockSelected && !policy.isAvailable(DeveloperFeature.DEVELOPMENT_MOCK_PROVIDER) -> null
                        else -> visibleProfiles.firstOrNull()
                    }
                    val resolvedProfileId = resolvedProfile?.id ?: state.selectedProviderProfileId
                    val resolvedModelId = if (resolvedProfile != null) {
                        resolveSafeModelIdForProfile(
                            profile = resolvedProfile,
                            candidateModelId = state.selectedModelId,
                            catalog = visibleModels,
                            preferCandidateIfValid = true,
                        )
                    } else {
                        state.selectedModelId
                    }
                    state.copy(
                        providerProfiles = visibleProfiles,
                        availableModels = visibleModels,
                        selectedProviderProfileId = resolvedProfileId,
                        selectedModelId = resolvedModelId,
                    )
                }
            }
        }
    }

    fun onComposerTextChanged(text: String) {
        _uiState.update { it.copy(composerText = text) }
    }

    fun dismissAttachmentNotice() {
        _uiState.update { it.copy(attachmentNotice = null) }
    }

    /**
     * Stages one or more selected [AttachmentSource] items for background processing on [Dispatchers.IO].
     * Enforces per-message attachment limits, deduplicates identical sources/hashes, and isolates
     * each file so one bad file never disrupts valid attachments.
     */
    fun stageAttachmentSources(sources: List<AttachmentSource>) {
        if (sources.isEmpty()) return
        val limits = container.attachmentCoordinator.limits
        val current = _uiState.value.stagedAttachments
        val remainingSlots = (limits.maxAttachmentsPerMessage - current.size).coerceAtLeast(0)
        if (remainingSlots <= 0) {
            _uiState.update {
                it.copy(
                    attachmentNotice = "You can attach up to ${limits.maxAttachmentsPerMessage} files per message. Remove an attachment to add another.",
                )
            }
            return
        }

        val existingSourceIds = current.mapTo(mutableSetOf()) { it.sourceId }
        val accepted = mutableListOf<AttachmentSource>()
        var skippedDuplicates = 0
        var skippedOverflow = 0

        for (src in sources) {
            if (src.sourceId in existingSourceIds) {
                skippedDuplicates++
                continue
            }
            if (accepted.size >= remainingSlots) {
                skippedOverflow++
                continue
            }
            existingSourceIds += src.sourceId
            accepted += src
        }

        val noticeParts = mutableListOf<String>()
        if (skippedDuplicates > 0) {
            noticeParts += "$skippedDuplicates duplicate file(s) skipped."
        }
        if (skippedOverflow > 0) {
            noticeParts += "$skippedOverflow file(s) skipped (max ${limits.maxAttachmentsPerMessage} per message)."
        }
        if (noticeParts.isNotEmpty()) {
            _uiState.update { it.copy(attachmentNotice = noticeParts.joinToString(" ")) }
        } else {
            _uiState.update { it.copy(attachmentNotice = null) }
        }

        for (src in accepted) {
            val attachmentId = "att-${UUID.randomUUID()}"
            val placeholder = ComposerAttachment(
                id = attachmentId,
                sourceId = src.sourceId,
                fileName = AttachmentValidatorAndMimeDetector.sanitizeFileName(src.displayName),
                mimeType = src.declaredMimeType ?: "application/octet-stream",
                category = AttachmentCategory.DOCUMENT,
                sizeBytes = src.declaredSizeBytes ?: 0L,
                state = AttachmentProcessingState.PROCESSING,
                sourceRef = src,
            )
            _uiState.update { state ->
                state.copy(stagedAttachments = state.stagedAttachments + placeholder)
            }
            launchAttachmentProcessing(attachmentId, src)
        }
    }

    fun retryStagedAttachment(attachmentId: String) {
        val existing = _uiState.value.stagedAttachments.firstOrNull { it.id == attachmentId } ?: return
        val source = existing.sourceRef ?: run {
            _uiState.update {
                it.copy(attachmentNotice = "Please pick '${existing.fileName}' again from the file picker.")
            }
            return
        }
        attachmentJobs.remove(attachmentId)?.cancel()
        _uiState.update { state ->
            state.copy(
                attachmentNotice = null,
                stagedAttachments = state.stagedAttachments.map { item ->
                    if (item.id == attachmentId) {
                        item.copy(
                            state = AttachmentProcessingState.PROCESSING,
                            errorMessage = null,
                        )
                    } else {
                        item
                    }
                },
            )
        }
        launchAttachmentProcessing(attachmentId, source)
    }

    fun removeStagedAttachment(attachmentId: String) {
        attachmentJobs.remove(attachmentId)?.cancel()
        val removed = _uiState.value.stagedAttachments.firstOrNull { it.id == attachmentId }
        _uiState.update { state ->
            state.copy(
                stagedAttachments = state.stagedAttachments.filterNot { it.id == attachmentId },
            )
        }
        if (removed != null) {
            val paths = buildList {
                add(removed.managedFilePath)
                add(removed.previewFilePath)
                addAll(removed.derivedImagePaths)
            }
            viewModelScope.launch(Dispatchers.IO) {
                container.attachmentCoordinator.storageManager.deleteManagedPaths(paths)
            }
        }
    }

    fun clearStagedAttachments() {
        attachmentJobs.values.forEach { it.cancel() }
        attachmentJobs.clear()
        val toClean = _uiState.value.stagedAttachments
        _uiState.update { it.copy(stagedAttachments = emptyList(), attachmentNotice = null) }
        if (toClean.isNotEmpty()) {
            val paths = toClean.flatMap { att ->
                listOf(att.managedFilePath, att.previewFilePath) + att.derivedImagePaths
            }
            viewModelScope.launch(Dispatchers.IO) {
                container.attachmentCoordinator.storageManager.deleteManagedPaths(paths)
            }
        }
    }

    private fun launchAttachmentProcessing(attachmentId: String, source: AttachmentSource) {
        val job = viewModelScope.launch {
            try {
                val processed = container.attachmentCoordinator.processSource(
                    source = source,
                    attachmentId = attachmentId,
                )
                // If removed while processing, discard & clean up immediately
                if (_uiState.value.stagedAttachments.none { it.id == attachmentId }) {
                    withContext(Dispatchers.IO) {
                        container.attachmentCoordinator.storageManager.deleteManagedPaths(
                            listOf(processed.managedFilePath, processed.previewFilePath) + processed.derivedImagePaths,
                        )
                    }
                    return@launch
                }

                // Content-hash deduplication against other READY staged attachments
                val hash = processed.contentSha256Prefix
                val duplicateExists = processed.state == AttachmentProcessingState.READY &&
                    !hash.isNullOrBlank() &&
                    _uiState.value.stagedAttachments.any {
                        it.id != attachmentId &&
                            it.state == AttachmentProcessingState.READY &&
                            it.contentSha256Prefix == hash
                    }
                if (duplicateExists) {
                    withContext(Dispatchers.IO) {
                        container.attachmentCoordinator.storageManager.deleteManagedPaths(
                            listOf(processed.managedFilePath, processed.previewFilePath) + processed.derivedImagePaths,
                        )
                    }
                    _uiState.update { state ->
                        state.copy(
                            stagedAttachments = state.stagedAttachments.filterNot { it.id == attachmentId },
                            attachmentNotice = "'${processed.fileName}' matches an already attached file and was skipped.",
                        )
                    }
                    return@launch
                }

                _uiState.update { state ->
                    state.copy(
                        stagedAttachments = state.stagedAttachments.map { item ->
                            if (item.id == attachmentId) processed else item
                        },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                val safeMsg = EndpointValidator.redactSecretsInText(
                    throwable.message ?: "Unable to process '${source.displayName}'.",
                )
                _uiState.update { state ->
                    state.copy(
                        stagedAttachments = state.stagedAttachments.map { item ->
                            if (item.id == attachmentId) {
                                item.copy(
                                    state = AttachmentProcessingState.FAILED,
                                    errorMessage = safeMsg,
                                )
                            } else {
                                item
                            }
                        },
                    )
                }
            } finally {
                attachmentJobs.remove(attachmentId)
            }
        }
        attachmentJobs[attachmentId] = job
    }

    fun onSearchQueryChanged(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun setDeveloperModeEnabled(enabled: Boolean) {
        val wasEnabled = _uiState.value.developerModeEnabled
        container.developerModePreferences.setDeveloperModeEnabled(enabled)
        applyDeveloperModePolicy(enabled)

        if (wasEnabled && !enabled) {
            val state = _uiState.value
            val isMockActive = DeveloperFeaturePolicy.isMockSelection(
                profileId = state.selectedProviderProfileId,
                modelId = state.selectedModelId,
                allProfiles = allHydratedProfiles,
            )
            if (isMockActive) {
                stopGeneration()
                showMessage("Developer Mode turned off. Choose a generally available provider and model to continue.")
            } else {
                showMessage("Developer Mode turned off")
            }
        } else if (!wasEnabled && enabled) {
            showMessage("Developer Mode enabled")
        }
    }

    private fun applyDeveloperModePolicy(enabled: Boolean) {
        val newPolicy = DeveloperFeaturePolicy(developerModeEnabled = enabled)

        // When enabling Developer Mode, ensure any local development-only provider catalog is hydrated
        // locally (no network calls, no auto-switching away from the user's current provider/model).
        if (enabled) {
            val mockProfiles = allHydratedProfiles.filter { it.isDevelopmentMock }
            for (mockProfile in mockProfiles) {
                val hasCachedMockModels = allPersistedModels.any { it.providerProfileId == mockProfile.id }
                if (!hasCachedMockModels) {
                    val localModels = DevelopmentMockProvider.defaultModelsFor(mockProfile.id)
                    allPersistedModels = (allPersistedModels.filterNot { it.providerProfileId == mockProfile.id } + localModels)
                    viewModelScope.launch {
                        val adapter = container.providerRegistry.resolve(mockProfile, newPolicy)
                        adapter.discoverModels(mockProfile).onSuccess { discovered ->
                            if (discovered.isNotEmpty()) {
                                runCatching {
                                    container.repository.replaceModelsForProfile(mockProfile.id, discovered)
                                }
                            }
                        }
                    }
                }
            }
        }

        _uiState.update { state ->
            val visibleProfiles = newPolicy.filterVisibleProfiles(allHydratedProfiles)
            val visibleModels = newPolicy.filterVisibleModels(allPersistedModels, visibleProfiles)
            val cleanedTestResults = if (enabled) {
                state.connectionTestResults
            } else {
                state.connectionTestResults.filterKeys { !DeveloperFeaturePolicy.isMockProfileId(it) }
            }
            val cleanedRefreshErrors = if (enabled) {
                state.modelRefreshErrors
            } else {
                state.modelRefreshErrors.filterKeys { !DeveloperFeaturePolicy.isMockProfileId(it) }
            }
            state.copy(
                developerModeEnabled = enabled,
                featurePolicy = newPolicy,
                providerProfiles = visibleProfiles,
                availableModels = visibleModels,
                connectionTestResults = cleanedTestResults,
                modelRefreshErrors = cleanedRefreshErrors,
            )
        }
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
        val allowedProfile = state.selectedProfile
        val targetProfileId = allowedProfile?.id ?: state.selectedProviderProfileId
        val targetModelId = if (allowedProfile != null) state.selectedModelId else state.selectedModelId
        viewModelScope.launch {
            val created = container.repository.createConversation(
                providerProfileId = targetProfileId,
                modelId = targetModelId,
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
        val state = _uiState.value
        val conv = state.conversations.firstOrNull { it.id == conversationId } ?: return
        val visibleProfile = state.providerProfiles.firstOrNull { it.id == conv.activeProviderProfileId }
        val isMockConversation = DeveloperFeaturePolicy.isMockSelection(
            profileId = conv.activeProviderProfileId,
            modelId = conv.activeModelId,
            allProfiles = allHydratedProfiles,
        )
        val fallbackProfile = state.providerProfiles.firstOrNull()
        val targetProfileId = when {
            visibleProfile != null -> visibleProfile.id
            isMockConversation -> conv.activeProviderProfileId
            else -> fallbackProfile?.id ?: DeveloperFeaturePolicy.DEFAULT_GA_PROVIDER_PROFILE_ID
        }
        val targetModelId = when {
            visibleProfile != null && conv.activeModelId.isNotBlank() -> conv.activeModelId
            visibleProfile != null -> resolveSafeModelIdForProfile(
                profile = visibleProfile,
                candidateModelId = conv.activeModelId,
                catalog = state.availableModels,
                preferCandidateIfValid = true,
            )
            isMockConversation -> conv.activeModelId.ifBlank { "mock/trayi-fast" }
            fallbackProfile != null -> resolveSafeModelIdForProfile(
                profile = fallbackProfile,
                candidateModelId = fallbackProfile.defaultModelId,
                catalog = state.availableModels,
                preferCandidateIfValid = false,
            )
            else -> DeveloperFeaturePolicy.DEFAULT_GA_MODEL_ID
        }
        _uiState.update {
            it.copy(
                activeConversationId = conv.id,
                selectedProviderProfileId = targetProfileId,
                selectedModelId = targetModelId,
                generationState = GenerationState.Idle,
            )
        }
    }

    /**
     * Switches the active provider safely and resolves a model strictly belonging to
     * [profileId] (never silently retaining a model ID belonging to a different provider).
     */
    fun selectProvider(profileId: String) {
        val state = _uiState.value
        val targetProfile = state.providerProfiles.firstOrNull { it.id == profileId } ?: return
        if (!state.featurePolicy.isProfileAllowed(targetProfile)) {
            showMessage("Enable Developer Mode in Settings to use development-only providers.")
            return
        }
        val keepCurrent = state.selectedProviderProfileId == profileId
        val safeModelId = resolveSafeModelIdForProfile(
            profile = targetProfile,
            candidateModelId = if (keepCurrent) state.selectedModelId else targetProfile.defaultModelId,
            catalog = state.availableModels,
            preferCandidateIfValid = true,
        )
        selectModel(profileId = targetProfile.id, modelId = safeModelId)
    }

    fun selectModel(profileId: String, modelId: String) {
        val state = _uiState.value
        if (DeveloperFeaturePolicy.isMockSelection(profileId, modelId, allHydratedProfiles) &&
            !state.featurePolicy.isAvailable(DeveloperFeature.DEVELOPMENT_MOCK_PROVIDER)
        ) {
            showMessage("Enable Developer Mode in Settings to select development-only models.")
            return
        }
        val targetProfile = state.providerProfiles.firstOrNull { it.id == profileId }
        if ((allHydratedProfiles.isNotEmpty() || state.providerProfiles.isNotEmpty()) && targetProfile == null) {
            return
        }
        if (targetProfile != null && !state.featurePolicy.isProfileAllowed(targetProfile)) {
            return
        }
        val safeModelId = if (targetProfile != null) {
            resolveSafeModelIdForProfile(
                profile = targetProfile,
                candidateModelId = modelId,
                catalog = state.availableModels,
                preferCandidateIfValid = true,
            )
        } else {
            modelId.trim()
        }
        if (safeModelId.isBlank()) return

        _uiState.update { current ->
            current.copy(
                selectedProviderProfileId = profileId,
                selectedModelId = safeModelId,
            )
        }
        val activeConvId = _uiState.value.activeConversationId
        val updatedSettings = lastLoadedSettings.copy(
            themePreference = _uiState.value.themePreference,
            selectedProviderProfileId = profileId,
            selectedModelId = safeModelId,
            updatedAtEpochMs = System.currentTimeMillis(),
        )
        viewModelScope.launch {
            runCatching { container.repository.updateAppSettings(updatedSettings) }
            if (activeConvId != null) {
                // Preserve existing messages while updating active model on the current conversation
                runCatching {
                    container.repository.updateConversationActiveModel(activeConvId, profileId, safeModelId)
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
        val stagedForSend = if (isRetry) emptyList() else currentState.stagedAttachments

        if (!isRetry) {
            if (prompt.isEmpty() && stagedForSend.isEmpty()) return
            if (stagedForSend.any { it.state == AttachmentProcessingState.PROCESSING }) {
                _uiState.update {
                    it.copy(attachmentNotice = "Wait for attachments to finish processing before sending.")
                }
                return
            }
            val failedItem = stagedForSend.firstOrNull { it.state == AttachmentProcessingState.FAILED }
            if (failedItem != null) {
                _uiState.update {
                    it.copy(
                        attachmentNotice = failedItem.errorMessage
                            ?: "Remove or retry '${failedItem.fileName}' before sending.",
                    )
                }
                return
            }
        }

        if (currentState.isActiveModelRestrictedByDeveloperMode) {
            val disabledError = ProviderError.DeveloperFeatureDisabled()
            _uiState.update {
                it.copy(
                    generationState = GenerationState.Failed(
                        error = disabledError,
                        retryablePrompt = null,
                    ),
                    snackbarMessage = "Choose a generally available provider and model to send messages.",
                )
            }
            return
        }

        val profile = currentState.selectedProfile ?: run {
            if (DeveloperFeaturePolicy.isMockProfileId(currentState.selectedProviderProfileId)) {
                _uiState.update {
                    it.copy(
                        generationState = GenerationState.Failed(
                            error = ProviderError.DeveloperFeatureDisabled(),
                            retryablePrompt = null,
                        ),
                    )
                }
            }
            return
        }
        if (!currentState.featurePolicy.isProfileAllowed(profile)) {
            _uiState.update {
                it.copy(
                    generationState = GenerationState.Failed(
                        error = ProviderError.DeveloperFeatureDisabled(),
                        retryablePrompt = null,
                    ),
                )
            }
            return
        }
        if (profile.isDevelopmentMock &&
            DeveloperFeaturePolicy.isMockErrorCommand(prompt) &&
            !currentState.featurePolicy.isAvailable(DeveloperFeature.MOCK_ERROR_TRIGGERS)
        ) {
            _uiState.update {
                it.copy(
                    generationState = GenerationState.Failed(
                        error = ProviderError.DeveloperFeatureDisabled(
                            featureTitle = DeveloperFeature.MOCK_ERROR_TRIGGERS.title,
                            detail = "Simulated error triggers require Developer Mode.",
                        ),
                        retryablePrompt = null,
                    ),
                )
            }
            return
        }
        val model = currentState.selectedModel ?: return

        if (!isRetry && stagedForSend.isNotEmpty()) {
            for (att in stagedForSend) {
                val compat = AttachmentCapabilityResolver.assessStagedAttachmentForModel(
                    attachment = att,
                    providerType = profile.providerType,
                    model = model,
                    limits = container.attachmentCoordinator.limits,
                )
                if (!compat.isSupported) {
                    _uiState.update {
                        it.copy(
                            attachmentNotice = compat.warningOrBlockReason
                                ?: "'${att.fileName}' is not supported by ${model.displayName}.",
                        )
                    }
                    return
                }
            }
        }

        val myToken = UUID.randomUUID().toString()
        activeGenerationToken = myToken

        val titleSeed = prompt.ifBlank {
            when {
                stagedForSend.size == 1 -> "File: ${stagedForSend.first().fileName}"
                stagedForSend.size > 1 -> "${stagedForSend.size} files: ${stagedForSend.first().fileName}"
                else -> "Attachment analysis"
            }
        }

        _uiState.update {
            it.copy(
                composerText = if (overridePrompt == null) "" else it.composerText,
                stagedAttachments = if (!isRetry) emptyList() else it.stagedAttachments,
                attachmentNotice = null,
                generationState = GenerationState.Submitting,
            )
        }

        activeGenerationJob = viewModelScope.launch {
            val now = System.currentTimeMillis()
            val buffer = StringBuilder()
            var persistedConversationId: String? = null
            var persistedAssistantMessageId: String? = null
            var streamingPlaceholder: ChatMessage? = null

            try {
                val baseConversation = currentState.activeConversation ?: container.repository.createConversation(
                    providerProfileId = profile.id,
                    modelId = model.id,
                    title = generateLocalTitle(titleSeed),
                )

                val updatedTitle = if (baseConversation.title == "New conversation" || baseConversation.messages.isEmpty()) {
                    generateLocalTitle(titleSeed)
                } else {
                    baseConversation.title
                }

                val userMessage = if (isRetry) {
                    null
                } else {
                    val promotedRefs = if (stagedForSend.isNotEmpty()) {
                        withContext(Dispatchers.IO) {
                            stagedForSend.map { att ->
                                val promoted = container.attachmentCoordinator.storageManager.promoteToConversation(
                                    conversationId = baseConversation.id,
                                    managedFilePath = att.managedFilePath,
                                    previewFilePath = att.previewFilePath,
                                    derivedImagePaths = att.derivedImagePaths,
                                )
                                val compat = AttachmentCapabilityResolver.assessStagedAttachmentForModel(
                                    attachment = att,
                                    providerType = profile.providerType,
                                    model = model,
                                    limits = container.attachmentCoordinator.limits,
                                )
                                MessagePart.AttachmentRef(
                                    id = att.id,
                                    fileName = att.fileName,
                                    mimeType = att.mimeType,
                                    sizeBytes = att.sizeBytes,
                                    category = att.category.name,
                                    managedFilePath = promoted.managedFilePath,
                                    previewFilePath = promoted.previewFilePath,
                                    extractedText = att.extractedText,
                                    derivedImagePaths = promoted.derivedImagePaths,
                                    isTruncated = att.isTruncated,
                                    truncationNote = att.truncationNote,
                                    pageCount = att.pageCount,
                                    durationMs = att.durationMs,
                                    deliverySummary = compat.statusLabel,
                                    isManagedFileAvailable = promoted.managedFilePath != null || !att.extractedText.isNullOrBlank(),
                                )
                            }
                        }
                    } else {
                        emptyList()
                    }

                    val messageParts = buildList<MessagePart> {
                        if (prompt.isNotBlank()) {
                            add(MessagePart.Text(prompt))
                        }
                        addAll(promotedRefs)
                    }

                    ChatMessage(
                        id = "msg_u_${UUID.randomUUID()}",
                        conversationId = baseConversation.id,
                        role = MessageRole.USER,
                        content = prompt,
                        parts = messageParts,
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
                val placeholder = ChatMessage(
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
                    assistantPlaceholder = placeholder,
                    isRetry = isRetry,
                )
                persistedConversationId = targetConversation.id
                persistedAssistantMessageId = assistantMessageId
                streamingPlaceholder = placeholder

                if (activeGenerationToken == myToken) {
                    _uiState.update { it.copy(activeConversationId = targetConversation.id) }
                }

                val adapter = container.providerRegistry.resolve(profile, currentState.featurePolicy)
                var lastCheckpointTimeMs = now
                var lastCheckpointLength = 0
                var finalUsage = placeholder.usage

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
                    // Transition from Submitting to Streaming only once visible text arrives
                    // so empty metadata/keepalive frames do not trigger overlapping indicators.
                    if (partial.isNotBlank() && _uiState.value.activeConversationId == targetConversation.id) {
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
                            message = placeholder.copy(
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
                    message = placeholder.copy(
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
                val convId = persistedConversationId
                val msgId = persistedAssistantMessageId
                val placeholder = streamingPlaceholder
                if (convId != null && msgId != null && placeholder != null) {
                    withContext(NonCancellable) {
                        if (partial.isBlank()) {
                            container.repository.removeMessage(convId, msgId)
                        } else {
                            // Never mark cancelled partial output as COMPLETED
                            container.repository.updateAssistantMessage(
                                conversationId = convId,
                                message = placeholder.copy(
                                    content = partial,
                                    status = MessageStatus.CANCELLED,
                                    usage = null,
                                    error = null,
                                ),
                                updatedAtEpochMs = System.currentTimeMillis(),
                            )
                        }
                    }
                }
                val stillOnTargetConversation = if (convId != null) {
                    _uiState.value.activeConversationId == convId
                } else {
                    _uiState.value.activeConversationId == currentState.activeConversationId &&
                        _uiState.value.generationState !is GenerationState.Idle
                }
                if (activeGenerationToken == myToken && stillOnTargetConversation) {
                    _uiState.update {
                        it.copy(
                            generationState = GenerationState.Cancelled(
                                messageId = msgId.orEmpty(),
                                partialText = partial,
                            ),
                        )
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
                val convId = persistedConversationId
                val msgId = persistedAssistantMessageId
                val placeholder = streamingPlaceholder
                if (convId != null && msgId != null && placeholder != null) {
                    if (partial.isBlank()) {
                        container.repository.removeMessage(convId, msgId)
                    } else {
                        // Preserve useful partial output on stream failure, explicitly marked FAILED (INCOMPLETE)
                        container.repository.updateAssistantMessage(
                            conversationId = convId,
                            message = placeholder.copy(
                                content = partial,
                                status = MessageStatus.FAILED,
                                usage = null,
                                error = providerError,
                            ),
                            updatedAtEpochMs = System.currentTimeMillis(),
                        )
                    }
                }
                val stillOnTargetConversation = if (convId != null) {
                    _uiState.value.activeConversationId == convId
                } else {
                    _uiState.value.activeConversationId == currentState.activeConversationId
                }
                if (stillOnTargetConversation) {
                    _uiState.update {
                        it.copy(
                            composerText = if (msgId == null && overridePrompt == null && it.composerText.isBlank()) {
                                prompt
                            } else {
                                it.composerText
                            },
                            stagedAttachments = if (msgId == null && !isRetry && it.stagedAttachments.isEmpty()) {
                                stagedForSend
                            } else {
                                it.stagedAttachments
                            },
                            generationState = GenerationState.Failed(
                                error = providerError,
                                retryablePrompt = if (providerError.isRetryable && msgId != null) prompt else null,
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
        val currentState = _uiState.value
        if (currentState.isActiveModelRestrictedByDeveloperMode) return
        val failed = currentState.generationState as? GenerationState.Failed ?: return
        val prompt = failed.retryablePrompt ?: return
        _uiState.update { it.copy(generationState = GenerationState.Idle) }
        sendMessage(overridePrompt = prompt, isRetry = true)
    }

    fun testProviderConnection(profileId: String) {
        val currentState = _uiState.value
        val profile = currentState.providerProfiles.firstOrNull { it.id == profileId } ?: return
        if (!currentState.featurePolicy.isProfileAllowed(profile)) return
        viewModelScope.launch {
            _uiState.update { it.copy(testingProfileId = profileId) }
            val adapter = container.providerRegistry.resolve(profile, _uiState.value.featurePolicy)
            var result = adapter.testConnection(profile)
            var refreshError: String? = null
            if (result.success) {
                adapter.discoverModels(profile)
                    .onSuccess { refreshedModels ->
                        discoveredProfileFingerprints[profile.id] = profileDiscoveryFingerprint(profile)
                        if (refreshedModels.isNotEmpty()) {
                            runCatching {
                                container.repository.replaceModelsForProfile(profile.id, refreshedModels)
                            }
                        }
                    }
                    .onFailure { err ->
                        val reason = (err as? ProviderError)?.userMessage
                            ?: "Model discovery failed; previously cached models were preserved."
                        refreshError = reason
                        result = result.copy(
                            detail = "${result.detail} Model refresh skipped: $reason",
                        )
                    }
            }
            _uiState.update { state ->
                val errorText = refreshError
                val updatedRefreshErrors = if (errorText != null) {
                    state.modelRefreshErrors + (profileId to errorText)
                } else if (result.success) {
                    state.modelRefreshErrors - profileId
                } else {
                    state.modelRefreshErrors
                }
                state.copy(
                    testingProfileId = null,
                    connectionTestResults = state.connectionTestResults + (profileId to result),
                    modelRefreshErrors = updatedRefreshErrors,
                )
            }
        }
    }

    /**
     * Explicitly refreshes the model catalog for a provider profile.
     * On failure, preserves any previously cached Room models and surfaces a sanitized error.
     */
    fun refreshProviderModels(profileId: String) {
        val currentState = _uiState.value
        val profile = currentState.providerProfiles.firstOrNull { it.id == profileId } ?: return
        if (!currentState.featurePolicy.isProfileAllowed(profile)) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    refreshingModelsProfileId = profileId,
                    modelRefreshErrors = it.modelRefreshErrors - profileId,
                )
            }
            val adapter = container.providerRegistry.resolve(profile, _uiState.value.featurePolicy)
            adapter.discoverModels(profile)
                .onSuccess { models ->
                    discoveredProfileFingerprints[profile.id] = profileDiscoveryFingerprint(profile)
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
                    _uiState.update {
                        it.copy(modelRefreshErrors = it.modelRefreshErrors + (profileId to safeMsg))
                    }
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
        if (!uiState.value.featurePolicy.isProviderAllowed(providerType)) {
            return "This development-only provider type requires Developer Mode."
        }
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
            val currentState = _uiState.value
            val resetSelection = currentState.selectedProviderProfileId == profileId
            val fallbackProfile = currentState.providerProfiles.firstOrNull {
                it.id != profileId && currentState.featurePolicy.isProfileAllowed(it)
            }
            val fallbackProfileId = fallbackProfile?.id ?: DeveloperFeaturePolicy.DEFAULT_GA_PROVIDER_PROFILE_ID
            val fallbackModelId = if (fallbackProfile != null) {
                resolveSafeModelIdForProfile(
                    profile = fallbackProfile,
                    candidateModelId = fallbackProfile.defaultModelId,
                    catalog = currentState.availableModels,
                    preferCandidateIfValid = false,
                )
            } else {
                DeveloperFeaturePolicy.DEFAULT_GA_MODEL_ID
            }
            _uiState.update { state ->
                state.copy(
                    selectedProviderProfileId = if (resetSelection) fallbackProfileId else state.selectedProviderProfileId,
                    selectedModelId = if (resetSelection) fallbackModelId else state.selectedModelId,
                    connectionTestResults = state.connectionTestResults - profileId,
                    modelRefreshErrors = state.modelRefreshErrors - profileId,
                    snackbarMessage = "Deleted ${profile.displayName} profile",
                )
            }
            if (resetSelection) {
                runCatching {
                    container.repository.updateAppSettings(
                        lastLoadedSettings.copy(
                            themePreference = _uiState.value.themePreference,
                            selectedProviderProfileId = fallbackProfileId,
                            selectedModelId = fallbackModelId,
                            updatedAtEpochMs = System.currentTimeMillis(),
                        ),
                    )
                }
            }
        }
    }

    private fun profileDiscoveryFingerprint(profile: ProviderProfile): String {
        val headersPart = profile.customHeaders.entries
            .sortedBy { it.key }
            .joinToString(";") { "${it.key}=${it.value}" }
        return listOf(
            profile.providerType.name,
            profile.baseUrl.trim(),
            profile.defaultModelId.trim(),
            profile.credentialRef?.keyAlias.orEmpty(),
            (profile.credentialRef?.hasStoredSecret == true).toString(),
            headersPart,
        ).joinToString("|")
    }

    /**
     * Resolves a model ID strictly scoped to [profile]. Never silently selects a model
     * belonging exclusively to a different provider profile.
     */
    internal fun resolveSafeModelIdForProfile(
        profile: ProviderProfile,
        candidateModelId: String,
        catalog: List<ModelInfo>,
        preferCandidateIfValid: Boolean,
    ): String {
        val trimmedCandidate = candidateModelId.trim()
        val profileModels = catalog.filter { it.providerProfileId == profile.id }
        val configuredDefault = profile.defaultModelId.trim()

        if (preferCandidateIfValid && trimmedCandidate.isNotEmpty()) {
            // Exact match inside this profile's own catalog is always valid
            if (profileModels.any { it.id == trimmedCandidate }) {
                return trimmedCandidate
            }
            // If this profile's catalog is empty (before discovery), accept the candidate ONLY
            // if it matches the profile's default or does not belong to another profile's catalog.
            if (profileModels.isEmpty()) {
                val ownedByAnotherProfile = catalog.any {
                    it.providerProfileId != profile.id && it.id == trimmedCandidate
                }
                if (!ownedByAnotherProfile || trimmedCandidate == configuredDefault) {
                    return trimmedCandidate
                }
            }
        }

        // Prefer the profile's configured default if present in its catalog
        if (configuredDefault.isNotEmpty() && profileModels.any { it.id == configuredDefault }) {
            return configuredDefault
        }
        // Otherwise use the first model belonging strictly to this profile
        profileModels.firstOrNull()?.let { return it.id }

        // Final fallback: profile's configured default or provider blueprint default (never another provider's model)
        return configuredDefault.ifEmpty {
            PendingMilestoneAdapter.defaultBlueprintModelId(profile.providerType)
        }
    }

    private fun generateLocalTitle(prompt: String): String {
        val cleaned = prompt.replace(Regex("\\s+"), " ").trim()
        return if (cleaned.length <= 40) cleaned else cleaned.take(39) + "…"
    }

    override fun onCleared() {
        stopGeneration()
        attachmentJobs.values.forEach { it.cancel() }
        attachmentJobs.clear()
        runCatching { container.attachmentCoordinator.storageManager.clearAllStagingFiles() }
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
