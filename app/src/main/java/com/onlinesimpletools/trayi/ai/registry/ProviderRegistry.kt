package com.onlinesimpletools.trayi.ai.registry

import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.ChatProvider
import com.onlinesimpletools.trayi.ai.contracts.ConnectionTestResult
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.ModelCapabilities
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.core.features.DeveloperFeature
import com.onlinesimpletools.trayi.core.features.DeveloperFeaturePolicy
import com.onlinesimpletools.trayi.core.security.EndpointValidator
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Resolves a configured ProviderProfile to its ChatProvider adapter so the UI
 * and orchestration services never depend on vendor-specific implementations.
 */
class ProviderRegistry(
    adapters: List<ChatProvider>,
) {
    private val adapterByType: Map<ProviderType, ChatProvider> =
        adapters.associateBy { it.providerType }

    fun resolve(profile: ProviderProfile): ChatProvider {
        return adapterByType[profile.providerType]
            ?: PendingMilestoneAdapter(profile.providerType)
    }

    /**
     * Resolves a [ChatProvider] while enforcing [DeveloperFeaturePolicy] execution gating.
     */
    fun resolve(profile: ProviderProfile, policy: DeveloperFeaturePolicy): ChatProvider {
        if (!policy.isProfileAllowed(profile)) {
            return BlockedDevelopmentFeatureAdapter(
                providerType = profile.providerType,
                featureTitle = DeveloperFeature.DEVELOPMENT_MOCK_PROVIDER.title,
            )
        }
        return resolve(profile)
    }

    fun isAdapterRegistered(type: ProviderType): Boolean = adapterByType.containsKey(type)
}

/**
 * Execution guard returned when a development-only or experimental provider is invoked while
 * Developer Mode is turned off.
 */
class BlockedDevelopmentFeatureAdapter(
    override val providerType: ProviderType,
    private val featureTitle: String = DeveloperFeature.DEVELOPMENT_MOCK_PROVIDER.title,
) : ChatProvider {
    override val displayName: String = providerType.displayName
    override val isDevelopmentMock: Boolean = providerType == ProviderType.DEVELOPMENT_MOCK

    override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> =
        Result.failure(ProviderError.DeveloperFeatureDisabled(featureTitle))

    override fun streamChat(
        profile: ProviderProfile,
        model: ModelInfo,
        messages: List<ChatMessage>,
        config: GenerationConfig,
    ): Flow<ChatChunk> = flow {
        throw ProviderError.DeveloperFeatureDisabled(featureTitle)
    }

    override suspend fun testConnection(profile: ProviderProfile): ConnectionTestResult =
        ConnectionTestResult(
            success = false,
            headline = "$featureTitle disabled",
            detail = "Enable Developer Mode in Settings to test or run development-only providers.",
            isSimulated = false,
        )
}

/**
 * Explicit Milestone 1 placeholder adapter for real remote/local providers scheduled
 * for Milestones 2–5. Validates endpoint URLs immediately and surfaces an honest,
 * non-fabricated status error instead of faking live AI output.
 */
class PendingMilestoneAdapter(
    override val providerType: ProviderType,
) : ChatProvider {

    override val displayName: String = providerType.displayName
    override val isDevelopmentMock: Boolean = false

    private val targetMilestone: String = when (providerType) {
        ProviderType.OPENAI_COMPATIBLE -> "Milestone 2"
        ProviderType.GEMINI -> "Milestone 4A"
        ProviderType.ANTHROPIC -> "Milestone 4B"
        ProviderType.OPENROUTER -> "Milestone 4C"
        ProviderType.OLLAMA -> "Milestone 5"
        ProviderType.OPENAI -> "Milestone 6A"
        ProviderType.DEVELOPMENT_MOCK -> "Milestone 1"
    }

    override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> {
        val modelId = profile.defaultModelId.ifBlank { defaultBlueprintModelId(providerType) }
        return Result.success(
            listOf(
                ModelInfo(
                    id = modelId,
                    providerProfileId = profile.id,
                    providerType = providerType,
                    displayName = modelId,
                    description = "Configured blueprint model. Live catalog discovery activates in $targetMilestone.",
                    capabilities = ModelCapabilities(
                        supportsStreaming = true,
                        supportsVision = providerType in setOf(ProviderType.OPENAI, ProviderType.ANTHROPIC, ProviderType.GEMINI),
                        supportsToolCalling = providerType != ProviderType.OLLAMA,
                        supportsSystemPrompt = true,
                    ),
                    isDevelopmentMock = false,
                ),
            ),
        )
    }

    override fun streamChat(
        profile: ProviderProfile,
        model: ModelInfo,
        messages: List<ChatMessage>,
        config: GenerationConfig,
    ): Flow<ChatChunk> = flow {
        val validation = EndpointValidator.validateEndpointUrl(profile.baseUrl, profile.providerType)
        if (!validation.isValid) {
            throw ProviderError.InvalidEndpointConfig(validation.errorMessage ?: "Invalid endpoint URL.")
        }
        if (profile.providerType.requiresApiKey && profile.credentialRef?.hasStoredSecret != true) {
            throw ProviderError.MissingCredentials(profile.displayName)
        }
        throw ProviderError.AdapterNotYetEnabled(profile.displayName, targetMilestone)
    }

    override suspend fun testConnection(profile: ProviderProfile): ConnectionTestResult {
        val urlCheck = EndpointValidator.validateEndpointUrl(profile.baseUrl, profile.providerType)
        if (!urlCheck.isValid) {
            return ConnectionTestResult(
                success = false,
                headline = "Endpoint validation failed",
                detail = urlCheck.errorMessage ?: "Invalid URL configuration.",
            )
        }
        if (profile.providerType.requiresApiKey && profile.credentialRef?.hasStoredSecret != true) {
            return ConnectionTestResult(
                success = false,
                headline = "API key not configured",
                detail = "Enter your own ${profile.displayName} API key first. Live network probing arrives in $targetMilestone.",
            )
        }
        val warningSuffix = urlCheck.securityWarning?.let { "\nNote: $it" }.orEmpty()
        return ConnectionTestResult(
            success = true,
            headline = "Configuration valid ($targetMilestone adapter pending)",
            detail = "Endpoint URL and headers passed security validation. Live network requests activate in $targetMilestone.$warningSuffix",
            isSimulated = true,
        )
    }

    companion object {
        fun defaultBlueprintModelId(type: ProviderType): String = when (type) {
            ProviderType.OPENAI -> "gpt-4.1-mini"
            ProviderType.ANTHROPIC -> "claude-sonnet-4-20250514"
            ProviderType.GEMINI -> "gemini-2.5-flash"
            ProviderType.OPENROUTER -> "openrouter/auto"
            ProviderType.OPENAI_COMPATIBLE -> "custom-model"
            ProviderType.OLLAMA -> "llama3.2"
            ProviderType.DEVELOPMENT_MOCK -> "mock/trayi-fast"
        }
    }
}
