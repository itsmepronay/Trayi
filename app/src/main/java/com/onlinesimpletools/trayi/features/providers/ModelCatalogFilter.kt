package com.onlinesimpletools.trayi.features.providers

import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderType

enum class PriceFilter(val label: String) {
    ALL("All prices"),
    FREE("Free"),
    PAID("Paid"),
}

enum class PricingKind {
    FREE,
    PAID,
    UNKNOWN,
}

enum class ContextSizeFilter(val label: String, val minTokens: Int?) {
    ANY("Any context", null),
    CONTEXT_32K("32k+", 32_000),
    CONTEXT_128K("128k+", 128_000),
    CONTEXT_200K("200k+", 200_000),
}

data class UpstreamProviderFacet(
    val slug: String,
    val label: String,
    val count: Int,
)

data class ModelCatalogFilterState(
    val query: String = "",
    val upstreamProvider: String? = null,
    val priceFilter: PriceFilter = PriceFilter.ALL,
    val contextSizeFilter: ContextSizeFilter = ContextSizeFilter.ANY,
    val requireVision: Boolean = false,
    val requireTools: Boolean = false,
) {
    val activeFilterCount: Int
        get() {
            var count = 0
            if (upstreamProvider != null) count++
            if (priceFilter != PriceFilter.ALL) count++
            if (contextSizeFilter != ContextSizeFilter.ANY) count++
            if (requireVision) count++
            if (requireTools) count++
            return count
        }

    val hasActiveFilters: Boolean
        get() = query.isNotBlank() || activeFilterCount > 0
}

data class AvailableCatalogFacets(
    val upstreamProviders: List<UpstreamProviderFacet> = emptyList(),
    val hasFreeModels: Boolean = false,
    val hasPaidModels: Boolean = false,
    val availableContextFilters: List<ContextSizeFilter> = emptyList(),
    val hasVisionModels: Boolean = false,
    val hasToolModels: Boolean = false,
) {
    val hasPricingMetadata: Boolean
        get() = hasFreeModels || hasPaidModels

    val hasAnyFilterFacet: Boolean
        get() = upstreamProviders.size > 1 ||
            hasPricingMetadata ||
            availableContextFilters.isNotEmpty() ||
            hasVisionModels ||
            hasToolModels
}

/**
 * Pure, deterministic provider-scoped model search and metadata-driven filtering helper.
 *
 * Only enables optional filters (upstream provider, price, context window, vision, tools)
 * when reliable metadata exists in the selected provider's cached catalog.
 */
object ModelCatalogFilter {

    private val NON_ZERO_PRICE_REGEX = Regex("""Pricing:\s*\$([0-9]+(?:\.[0-9]+)?)/1M""")

    fun extractUpstreamProvider(modelId: String): String? {
        val slashIndex = modelId.indexOf('/')
        if (slashIndex <= 0) return null
        val slug = modelId.substring(0, slashIndex).trim().lowercase()
        return slug.ifEmpty { null }
    }

    fun formatUpstreamLabel(slug: String): String = when (slug.lowercase()) {
        "openai" -> "OpenAI"
        "anthropic" -> "Anthropic"
        "google" -> "Google"
        "meta-llama" -> "Meta Llama"
        "deepseek" -> "DeepSeek"
        "mistralai" -> "Mistral"
        "qwen" -> "Qwen"
        "x-ai" -> "xAI"
        "cohere" -> "Cohere"
        "openrouter" -> "OpenRouter"
        "perplexity" -> "Perplexity"
        "nvidia" -> "NVIDIA"
        "microsoft" -> "Microsoft"
        "amazon" -> "Amazon"
        else -> slug
            .split('-', '_')
            .filter { it.isNotBlank() }
            .joinToString(" ") { part ->
                part.replaceFirstChar { ch -> ch.uppercase() }
            }
            .ifBlank { slug }
    }

    /**
     * Determines pricing strictly from structured OpenRouter pricing descriptions or
     * explicit `:free` OpenRouter model tags; never guesses when metadata is absent.
     */
    fun parsePricingKind(model: ModelInfo): PricingKind {
        val desc = model.description
        if (desc.contains("Pricing: \$0/1M", ignoreCase = true)) {
            return PricingKind.FREE
        }
        val match = NON_ZERO_PRICE_REGEX.find(desc)
        if (match != null) {
            val amount = match.groupValues[1].toDoubleOrNull()
            if (amount != null) {
                return if (amount == 0.0) PricingKind.FREE else PricingKind.PAID
            }
        }
        if (model.providerType == ProviderType.OPENROUTER &&
            model.id.trim().lowercase().endsWith(":free")
        ) {
            return PricingKind.FREE
        }
        return PricingKind.UNKNOWN
    }

    fun computeFacets(
        providerType: ProviderType,
        models: List<ModelInfo>,
    ): AvailableCatalogFacets {
        if (models.isEmpty()) return AvailableCatalogFacets()

        val upstreamCounts = linkedMapOf<String, Int>()
        var hasFree = false
        var hasPaid = false
        var has32k = false
        var has128k = false
        var has200k = false
        var hasVision = false
        var hasTools = false

        for (model in models) {
            if (providerType == ProviderType.OPENROUTER) {
                extractUpstreamProvider(model.id)?.let { slug ->
                    upstreamCounts[slug] = (upstreamCounts[slug] ?: 0) + 1
                }
            }
            when (parsePricingKind(model)) {
                PricingKind.FREE -> hasFree = true
                PricingKind.PAID -> hasPaid = true
                PricingKind.UNKNOWN -> Unit
            }
            val ctx = model.capabilities.contextWindowTokens
            if (ctx != null) {
                if (ctx >= 32_000) has32k = true
                if (ctx >= 128_000) has128k = true
                if (ctx >= 200_000) has200k = true
            }
            if (model.capabilities.supportsVision) hasVision = true
            if (model.capabilities.supportsToolCalling) hasTools = true
        }

        val upstreamFacets = upstreamCounts.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, Int>> { it.value }
                    .thenBy { it.key },
            )
            .map { (slug, count) ->
                UpstreamProviderFacet(
                    slug = slug,
                    label = formatUpstreamLabel(slug),
                    count = count,
                )
            }

        val contextFilters = buildList {
            if (has32k) add(ContextSizeFilter.CONTEXT_32K)
            if (has128k) add(ContextSizeFilter.CONTEXT_128K)
            if (has200k) add(ContextSizeFilter.CONTEXT_200K)
        }

        return AvailableCatalogFacets(
            upstreamProviders = upstreamFacets,
            hasFreeModels = hasFree,
            hasPaidModels = hasPaid,
            availableContextFilters = contextFilters,
            hasVisionModels = hasVision,
            hasToolModels = hasTools,
        )
    }

    fun filterModels(
        providerType: ProviderType,
        models: List<ModelInfo>,
        filter: ModelCatalogFilterState,
    ): List<ModelInfo> {
        if (!filter.hasActiveFilters) return models

        val queryTokens = filter.query
            .trim()
            .lowercase()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }

        val targetUpstream = filter.upstreamProvider?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val minContext = filter.contextSizeFilter.minTokens

        return models.filter { model ->
            if (targetUpstream != null && providerType == ProviderType.OPENROUTER) {
                if (extractUpstreamProvider(model.id) != targetUpstream) {
                    return@filter false
                }
            }

            if (filter.priceFilter != PriceFilter.ALL) {
                val pricingKind = parsePricingKind(model)
                when (filter.priceFilter) {
                    PriceFilter.FREE -> if (pricingKind != PricingKind.FREE) return@filter false
                    PriceFilter.PAID -> if (pricingKind != PricingKind.PAID) return@filter false
                    PriceFilter.ALL -> Unit
                }
            }

            if (minContext != null) {
                val ctx = model.capabilities.contextWindowTokens ?: return@filter false
                if (ctx < minContext) return@filter false
            }

            if (filter.requireVision && !model.capabilities.supportsVision) {
                return@filter false
            }

            if (filter.requireTools && !model.capabilities.supportsToolCalling) {
                return@filter false
            }

            if (queryTokens.isNotEmpty()) {
                val lowerName = model.displayName.lowercase()
                val lowerId = model.id.lowercase()
                val upstreamLabel = if (providerType == ProviderType.OPENROUTER) {
                    extractUpstreamProvider(model.id)?.let { formatUpstreamLabel(it).lowercase() }.orEmpty()
                } else {
                    ""
                }
                val matchesAllTokens = queryTokens.all { token ->
                    lowerName.contains(token) ||
                        lowerId.contains(token) ||
                        (upstreamLabel.isNotEmpty() && upstreamLabel.contains(token))
                }
                if (!matchesAllTokens) return@filter false
            }

            true
        }
    }
}
