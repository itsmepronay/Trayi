package com.onlinesimpletools.trayi.core.features

import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.providers.mock.DevelopmentMockProvider

/**
 * Lifecycle stage for features managed by Trayi's centralized rollout policy.
 *
 * Enabling Developer Mode grants runtime visibility/execution for [DEVELOPMENT_ONLY] and
 * [EXPERIMENTAL] features without changing their release status to [GENERAL_AVAILABILITY].
 * Promotion to [GENERAL_AVAILABILITY] is an explicit release decision made only after a feature
 * passes defined acceptance criteria.
 */
enum class FeatureReleaseStatus {
    /** Internal development, mock, or diagnostic tools never promoted to general users. */
    DEVELOPMENT_ONLY,

    /** Pre-GA feature candidates gated behind Developer Mode until acceptance criteria pass. */
    EXPERIMENTAL,

    /** Stable production features available to all users regardless of Developer Mode. */
    GENERAL_AVAILABILITY,
}

/**
 * Centralized registry of features governed by [DeveloperFeaturePolicy].
 *
 * To gate a new experimental feature:
 * 1. Register a new entry here with [FeatureReleaseStatus.EXPERIMENTAL].
 * 2. Check `uiState.isFeatureAvailable(DeveloperFeature.YOUR_FEATURE)` in UI layers and
 *    `featurePolicy.isAvailable(DeveloperFeature.YOUR_FEATURE)` in ViewModel/execution paths.
 * 3. Promote to [FeatureReleaseStatus.GENERAL_AVAILABILITY] only after acceptance criteria pass.
 */
enum class DeveloperFeature(
    val defaultStatus: FeatureReleaseStatus,
    val title: String,
    val description: String,
) {
    DEVELOPMENT_MOCK_PROVIDER(
        defaultStatus = FeatureReleaseStatus.DEVELOPMENT_ONLY,
        title = "Development Mock Provider",
        description = "Local simulated chat provider (Development Mock) and mock models for offline UI testing.",
    ),
    MOCK_ERROR_TRIGGERS(
        defaultStatus = FeatureReleaseStatus.DEVELOPMENT_ONLY,
        title = "Simulated Error Commands",
        description = "Starter prompt and slash-command triggers (/error rate_limit, /error auth, etc.) for testing error recovery.",
    ),
    DEV_DIAGNOSTIC_UI(
        defaultStatus = FeatureReleaseStatus.DEVELOPMENT_ONLY,
        title = "Developer Diagnostic Labels & Banners",
        description = "Dev Preview labels, DEV MOCK badges, mock banners, and internal build milestone notes.",
    ),
}

/**
 * Resolved availability snapshot for a single [DeveloperFeature].
 */
data class FeatureAvailability(
    val feature: DeveloperFeature,
    val releaseStatus: FeatureReleaseStatus,
    val isAvailable: Boolean,
    val requiresDeveloperMode: Boolean,
)

/**
 * Centralized single source of truth for feature visibility and execution gating across Trayi.
 */
data class DeveloperFeaturePolicy(
    val developerModeEnabled: Boolean = false,
    val statusOverrides: Map<DeveloperFeature, FeatureReleaseStatus> = emptyMap(),
) {
    fun releaseStatusOf(feature: DeveloperFeature): FeatureReleaseStatus =
        statusOverrides[feature] ?: feature.defaultStatus

    fun availabilityOf(feature: DeveloperFeature): FeatureAvailability {
        val status = releaseStatusOf(feature)
        val requiresDevMode = status != FeatureReleaseStatus.GENERAL_AVAILABILITY
        val available = !requiresDevMode || developerModeEnabled
        return FeatureAvailability(
            feature = feature,
            releaseStatus = status,
            isAvailable = available,
            requiresDeveloperMode = requiresDevMode,
        )
    }

    fun isAvailable(feature: DeveloperFeature): Boolean = availabilityOf(feature).isAvailable

    fun withFeatureStatus(
        feature: DeveloperFeature,
        releaseStatus: FeatureReleaseStatus,
    ): DeveloperFeaturePolicy = copy(
        statusOverrides = statusOverrides + (feature to releaseStatus),
    )

    fun isProviderAllowed(
        providerType: ProviderType,
        isDevelopmentMockFlag: Boolean = false,
    ): Boolean {
        val isMock = isDevelopmentMockFlag || (providerType == ProviderType.DEVELOPMENT_MOCK)
        return !isMock || isAvailable(DeveloperFeature.DEVELOPMENT_MOCK_PROVIDER)
    }

    fun isProfileAllowed(profile: ProviderProfile): Boolean =
        isProviderAllowed(
            providerType = profile.providerType,
            isDevelopmentMockFlag = profile.isDevelopmentMock || isMockProfileId(profile.id),
        )

    fun isModelAllowed(model: ModelInfo): Boolean {
        val isMock = model.isDevelopmentMock ||
            model.providerType == ProviderType.DEVELOPMENT_MOCK ||
            isMockProfileId(model.providerProfileId) ||
            isMockModelId(model.id)
        return !isMock || isAvailable(DeveloperFeature.DEVELOPMENT_MOCK_PROVIDER)
    }

    fun filterVisibleProfiles(profiles: List<ProviderProfile>): List<ProviderProfile> =
        profiles.filter { isProfileAllowed(it) }

    fun filterVisibleModels(
        models: List<ModelInfo>,
        visibleProfiles: List<ProviderProfile>? = null,
    ): List<ModelInfo> {
        val allowedProfileIds = visibleProfiles?.mapTo(mutableSetOf()) { it.id }
        return models.filter { model ->
            isModelAllowed(model) && (allowedProfileIds == null || model.providerProfileId in allowedProfileIds)
        }
    }

    fun sanitizeConversationTitleForDisplay(title: String): String {
        if (isAvailable(DeveloperFeature.DEV_DIAGNOSTIC_UI)) return title
        val cleaned = title.replace(DEV_PREVIEW_SUFFIX, "", ignoreCase = true).trim()
        return cleaned.ifEmpty { "Trayi" }
    }

    companion object {
        const val DEFAULT_GA_PROVIDER_PROFILE_ID = "profile_openai_blueprint"
        const val DEFAULT_GA_MODEL_ID = "gpt-4.1-mini"
        const val DEV_PREVIEW_SUFFIX = " (Dev Preview)"

        private val MOCK_ERROR_COMMANDS = setOf(
            "/error auth",
            "/error rate_limit",
            "/error billing",
            "/error network",
            "/error timeout",
            "/error ollama",
            "/error malformed",
        )

        fun isMockProfileId(profileId: String): Boolean =
            profileId == DevelopmentMockProvider.PROFILE_ID

        fun isMockModelId(modelId: String): Boolean =
            modelId.trim().startsWith("mock/", ignoreCase = true)

        fun isMockSelection(
            profileId: String,
            modelId: String,
            allProfiles: List<ProviderProfile> = emptyList(),
        ): Boolean {
            val matchingProfile = allProfiles.firstOrNull { it.id == profileId }
            if (matchingProfile != null &&
                (matchingProfile.isDevelopmentMock || matchingProfile.providerType == ProviderType.DEVELOPMENT_MOCK)
            ) {
                return true
            }
            return isMockProfileId(profileId) || isMockModelId(modelId)
        }

        fun isMockErrorCommand(prompt: String): Boolean {
            val normalized = prompt.trim().lowercase()
            return normalized in MOCK_ERROR_COMMANDS
        }
    }
}
