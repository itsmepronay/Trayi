package com.onlinesimpletools.trayi.features.providers

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.onlinesimpletools.R
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.ui.icons.TrayiIcon
import com.onlinesimpletools.ui.icons.TrayiIconSize
import com.onlinesimpletools.ui.icons.TrayiIcons
import androidx.compose.material3.OutlinedTextFieldDefaults

/**
 * Reusable provider-scoped model selection browser.
 *
 * Strictly isolates models by `providerProfileId`, provides an explicit provider selector at
 * the top, renders models lazily with stable composite keys, supports responsive search and
 * metadata-driven OpenRouter filters without making network calls on recomposition, and
 * surfaces clear loading, empty, error, and retry states while preserving cached models.
 */
@Composable
fun ProviderScopedModelBrowser(
    profiles: List<ProviderProfile>,
    allModels: List<ModelInfo>,
    activeProviderProfileId: String,
    activeModelId: String,
    initialBrowsedProfileId: String,
    refreshingModelsProfileId: String?,
    modelRefreshErrors: Map<String, String>,
    onSelectModel: (profileId: String, modelId: String) -> Unit,
    onRefreshModels: (profileId: String) -> Unit,
    modifier: Modifier = Modifier,
    headerTitle: String? = null,
    headerSubtitle: String? = null,
) {
    var browsedProfileId by remember(initialBrowsedProfileId) {
        mutableStateOf(
            if (profiles.any { it.id == initialBrowsedProfileId }) {
                initialBrowsedProfileId
            } else {
                profiles.firstOrNull { it.id == activeProviderProfileId }?.id
                    ?: profiles.firstOrNull()?.id.orEmpty()
            },
        )
    }

    // Keep browsedProfileId valid if the browsed profile is deleted
    LaunchedEffect(profiles) {
        if (profiles.isNotEmpty() && profiles.none { it.id == browsedProfileId }) {
            browsedProfileId = profiles.firstOrNull { it.id == activeProviderProfileId }?.id
                ?: profiles.first().id
        }
    }

    var filterState by remember(browsedProfileId) {
        mutableStateOf(ModelCatalogFilterState())
    }

    val modelCountsByProfile = remember(allModels) {
        allModels.groupingBy { it.providerProfileId }.eachCount()
    }

    val browsedProfile = remember(profiles, browsedProfileId) {
        profiles.firstOrNull { it.id == browsedProfileId }
    }

    val providerModels = remember(allModels, browsedProfileId) {
        allModels.filter { it.providerProfileId == browsedProfileId }
    }

    val facets = remember(browsedProfile?.providerType, providerModels) {
        if (browsedProfile == null) {
            AvailableCatalogFacets()
        } else {
            ModelCatalogFilter.computeFacets(browsedProfile.providerType, providerModels)
        }
    }

    val filteredModels = remember(browsedProfile?.providerType, providerModels, filterState) {
        if (browsedProfile == null) {
            emptyList()
        } else {
            ModelCatalogFilter.filterModels(browsedProfile.providerType, providerModels, filterState)
        }
    }

    val isRefreshing = browsedProfile != null && refreshingModelsProfileId == browsedProfile.id
    val refreshError = browsedProfile?.let { modelRefreshErrors[it.id] }
    val showSearchAndFilters = browsedProfile != null && (
        browsedProfile.providerType == ProviderType.OPENROUTER ||
            providerModels.size > 3 ||
            facets.hasAnyFilterFacet
        )

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!headerTitle.isNullOrBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = headerTitle,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (!headerSubtitle.isNullOrBlank()) {
                    Text(
                        text = headerSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Pinned Explicit Provider Selector Row (always 1 tap away)
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("picker_provider_row"),
        ) {
            items(profiles, key = { it.id }) { profile ->
                val isBrowsed = profile.id == browsedProfileId
                val isChatActive = profile.id == activeProviderProfileId
                val count = modelCountsByProfile[profile.id] ?: 0
                FilterChip(
                    selected = isBrowsed,
                    onClick = { browsedProfileId = profile.id },
                    label = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (isChatActive) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary),
                                )
                            }
                            Text(
                                text = if (count > 0) "${profile.displayName} ($count)" else profile.displayName,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    modifier = Modifier.testTag("picker_provider_chip_${profile.id}"),
                )
            }
        }

        if (browsedProfile != null) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            LazyColumn(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag("model_picker_lazy_list"),
            ) {
                // Selected Provider Context Bar + Explicit Refresh Action
                item(key = "selected_provider_header") {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("picker_selected_provider_header"),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = browsedProfile.displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val countLabel = if (filterState.hasActiveFilters) {
                                    "Showing ${filteredModels.size} of ${providerModels.size} model(s)"
                                } else {
                                    "${providerModels.size} model(s) · ${browsedProfile.providerType.displayName}"
                                }
                                Text(
                                    text = countLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            if (filterState.hasActiveFilters) {
                                TextButton(
                                    onClick = { filterState = ModelCatalogFilterState() },
                                    modifier = Modifier.testTag("model_picker_clear_filters"),
                                ) {
                                    Text("Clear")
                                }
                            }

                            if (!browsedProfile.isDevelopmentMock && browsedProfile.providerType.isLiveAdapterReady) {
                                TextButton(
                                    onClick = { onRefreshModels(browsedProfile.id) },
                                    enabled = !isRefreshing,
                                    modifier = Modifier.testTag("picker_refresh_models_button"),
                                ) {
                                    if (isRefreshing) {
                                        CircularProgressIndicator(
                                            strokeWidth = 2.dp,
                                            modifier = Modifier.size(14.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.models_refreshing_models))
                                    } else {
                                        TrayiIcon(
                                            icon = TrayiIcons.Refresh,
                                            contentDescription = stringResource(R.string.models_refresh_models),
                                            size = TrayiIconSize.Compact,
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text("Refresh")
                                    }
                                }
                            }
                        }
                    }
                }

                // Responsive Search Field
                if (showSearchAndFilters) {
                    item(key = "search_bar") {
                        OutlinedTextField(
                            value = filterState.query,
                            onValueChange = { q -> filterState = filterState.copy(query = q) },
                            placeholder = {
                                Text(
                                    text = stringResource(
                                        R.string.models_picker_search_placeholder,
                                        browsedProfile.displayName,
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            leadingIcon = {
                                TrayiIcon(
                                    icon = TrayiIcons.Search,
                                    contentDescription = null,
                                    size = TrayiIconSize.Medium,
                                )
                            },
                            trailingIcon = {
                                if (filterState.query.isNotEmpty()) {
                                    IconButton(
                                        onClick = { filterState = filterState.copy(query = "") },
                                        modifier = Modifier.testTag("model_picker_clear_search"),
                                    ) {
                                        TrayiIcon(
                                            icon = TrayiIcons.Close,
                                            contentDescription = stringResource(R.string.conversations_clear_search),
                                            size = TrayiIconSize.Medium,
                                        )
                                    }
                                }
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                focusedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                                unfocusedBorderColor = Color.Transparent,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("model_picker_search_input"),
                        )
                    }

                    // Optional Metadata-Driven Facets (Price, Context Size, Capabilities)
                    if (facets.hasPricingMetadata ||
                        facets.availableContextFilters.isNotEmpty() ||
                        facets.hasVisionModels ||
                        facets.hasToolModels ||
                        filterState.hasActiveFilters
                    ) {
                        item(key = "facet_chips") {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("model_picker_facets_row"),
                            ) {
                                if (facets.hasFreeModels) {
                                    item(key = "price_free") {
                                        val selected = filterState.priceFilter == PriceFilter.FREE
                                        FilterChip(
                                            selected = selected,
                                            onClick = {
                                                filterState = filterState.copy(
                                                    priceFilter = if (selected) PriceFilter.ALL else PriceFilter.FREE,
                                                )
                                            },
                                            label = { Text("Free") },
                                            modifier = Modifier.testTag("filter_price_free"),
                                        )
                                    }
                                }
                                if (facets.hasPaidModels) {
                                    item(key = "price_paid") {
                                        val selected = filterState.priceFilter == PriceFilter.PAID
                                        FilterChip(
                                            selected = selected,
                                            onClick = {
                                                filterState = filterState.copy(
                                                    priceFilter = if (selected) PriceFilter.ALL else PriceFilter.PAID,
                                                )
                                            },
                                            label = { Text("Paid") },
                                            modifier = Modifier.testTag("filter_price_paid"),
                                        )
                                    }
                                }
                                facets.availableContextFilters.forEach { ctxFilter ->
                                    item(key = "ctx_${ctxFilter.name}") {
                                        val selected = filterState.contextSizeFilter == ctxFilter
                                        val tagSuffix = when (ctxFilter) {
                                            ContextSizeFilter.CONTEXT_32K -> "32k"
                                            ContextSizeFilter.CONTEXT_128K -> "128k"
                                            ContextSizeFilter.CONTEXT_200K -> "200k"
                                            ContextSizeFilter.ANY -> "any"
                                        }
                                        FilterChip(
                                            selected = selected,
                                            onClick = {
                                                filterState = filterState.copy(
                                                    contextSizeFilter = if (selected) ContextSizeFilter.ANY else ctxFilter,
                                                )
                                            },
                                            label = { Text(ctxFilter.label) },
                                            modifier = Modifier.testTag("filter_context_$tagSuffix"),
                                        )
                                    }
                                }
                                if (facets.hasVisionModels) {
                                    item(key = "cap_vision") {
                                        FilterChip(
                                            selected = filterState.requireVision,
                                            onClick = {
                                                filterState = filterState.copy(requireVision = !filterState.requireVision)
                                            },
                                            leadingIcon = {
                                                TrayiIcon(
                                                    icon = TrayiIcons.Visibility,
                                                    contentDescription = null,
                                                    size = TrayiIconSize.Compact,
                                                )
                                            },
                                            label = { Text("Vision") },
                                            modifier = Modifier.testTag("filter_cap_vision"),
                                        )
                                    }
                                }
                                if (facets.hasToolModels) {
                                    item(key = "cap_tools") {
                                        FilterChip(
                                            selected = filterState.requireTools,
                                            onClick = {
                                                filterState = filterState.copy(requireTools = !filterState.requireTools)
                                            },
                                            leadingIcon = {
                                                TrayiIcon(
                                                    icon = TrayiIcons.Tools,
                                                    contentDescription = null,
                                                    size = TrayiIconSize.Compact,
                                                )
                                            },
                                            label = { Text("Tools") },
                                            modifier = Modifier.testTag("filter_cap_tools"),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Optional Upstream Provider Chips (OpenRouter only when multiple upstream prefixes exist)
                    if (browsedProfile.providerType == ProviderType.OPENROUTER &&
                        facets.upstreamProviders.size > 1
                    ) {
                        item(key = "upstream_chips") {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("model_picker_upstream_row"),
                            ) {
                                item(key = "upstream_all") {
                                    FilterChip(
                                        selected = filterState.upstreamProvider == null,
                                        onClick = {
                                            filterState = filterState.copy(upstreamProvider = null)
                                        },
                                        label = { Text("All upstream") },
                                        modifier = Modifier.testTag("filter_upstream_all"),
                                    )
                                }
                                items(facets.upstreamProviders, key = { it.slug }) { facet ->
                                    val selected = filterState.upstreamProvider == facet.slug
                                    FilterChip(
                                        selected = selected,
                                        onClick = {
                                            filterState = filterState.copy(
                                                upstreamProvider = if (selected) null else facet.slug,
                                            )
                                        },
                                        label = { Text("${facet.label} (${facet.count})") },
                                        modifier = Modifier.testTag("filter_upstream_${facet.slug}"),
                                    )
                                }
                            }
                        }
                    }
                }

                // Loading Banner (non-blocking if cached models exist)
                if (isRefreshing) {
                    item(key = "loading_banner") {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("model_picker_loading"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = "Refreshing ${browsedProfile.displayName} models… Cached models remain selectable.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                        }
                    }
                }

                // Sanitized Error + Retry Banner (preserves cached models below)
                if (!refreshError.isNullOrBlank()) {
                    item(key = "error_banner") {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("model_picker_error"),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                TrayiIcon(
                                    icon = TrayiIcons.Error,
                                    contentDescription = null,
                                    size = TrayiIconSize.Small,
                                    tint = MaterialTheme.colorScheme.error,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Refresh failed · Cached models preserved",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                    Text(
                                        text = refreshError,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                }
                                OutlinedButton(
                                    onClick = { onRefreshModels(browsedProfile.id) },
                                    enabled = !isRefreshing,
                                    modifier = Modifier.testTag("model_picker_retry_button"),
                                ) {
                                    Text(stringResource(R.string.chat_retry_response))
                                }
                            }
                        }
                    }
                }

                // Lazy Model Catalog Items or Empty States
                when {
                    providerModels.isEmpty() && !isRefreshing -> {
                        item(key = "empty_catalog") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp)
                                    .testTag("model_picker_empty_catalog"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    TrayiIcon(
                                        icon = TrayiIcons.ModelChip,
                                        contentDescription = null,
                                        size = TrayiIconSize.EmptyState,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = "No cached models for ${browsedProfile.displayName}",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "Configure this provider and refresh models to load its catalog.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (!browsedProfile.isDevelopmentMock && browsedProfile.providerType.isLiveAdapterReady) {
                                        OutlinedButton(
                                            onClick = { onRefreshModels(browsedProfile.id) },
                                            modifier = Modifier.testTag("model_picker_empty_refresh_button"),
                                        ) {
                                            Text(stringResource(R.string.models_refresh_models))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    filteredModels.isEmpty() && providerModels.isNotEmpty() -> {
                        item(key = "empty_filtered") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp)
                                    .testTag("model_picker_empty_filtered"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = "No ${browsedProfile.displayName} models match your filters",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "Try clearing search terms or active filters to see all ${providerModels.size} cached models.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    OutlinedButton(
                                        onClick = { filterState = ModelCatalogFilterState() },
                                        modifier = Modifier.testTag("model_picker_reset_empty_filters_button"),
                                    ) {
                                        Text("Reset filters")
                                    }
                                }
                            }
                        }
                    }
                    else -> {
                        items(
                            items = filteredModels,
                            key = { "${it.providerProfileId}::${it.id}" },
                        ) { model ->
                            val isSelected = model.id == activeModelId &&
                                model.providerProfileId == activeProviderProfileId
                            ScopedModelItemCard(
                                model = model,
                                isSelected = isSelected,
                                onClick = { onSelectModel(model.providerProfileId, model.id) },
                            )
                        }
                    }
                }

                item(key = "picker_bottom_spacer") {
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderModelPickerSheet(
    profiles: List<ProviderProfile>,
    allModels: List<ModelInfo>,
    activeProviderProfileId: String,
    activeModelId: String,
    initialBrowsedProfileId: String,
    refreshingModelsProfileId: String?,
    modelRefreshErrors: Map<String, String>,
    onSelectModel: (profileId: String, modelId: String) -> Unit,
    onRefreshModels: (profileId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        ProviderScopedModelBrowser(
            profiles = profiles,
            allModels = allModels,
            activeProviderProfileId = activeProviderProfileId,
            activeModelId = activeModelId,
            initialBrowsedProfileId = initialBrowsedProfileId,
            refreshingModelsProfileId = refreshingModelsProfileId,
            modelRefreshErrors = modelRefreshErrors,
            onSelectModel = { profileId, modelId ->
                onSelectModel(profileId, modelId)
                onDismiss()
            },
            onRefreshModels = onRefreshModels,
            headerTitle = stringResource(R.string.chat_select_model),
            headerSubtitle = "Choose a provider first to view only that provider's models. Conversation history stays intact.",
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScopedModelItemCard(
    model: ModelInfo,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val upstreamLabel = remember(model.providerType, model.id) {
        if (model.providerType == ProviderType.OPENROUTER) {
            ModelCatalogFilter.extractUpstreamProvider(model.id)?.let {
                ModelCatalogFilter.formatUpstreamLabel(it)
            }
        } else {
            null
        }
    }
    val pricingKind = remember(model.providerType, model.id, model.description) {
        ModelCatalogFilter.parsePricingKind(model)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isSelected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        border = if (isSelected) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
        } else {
            null
        },
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .testTag("picker_model_${model.providerProfileId}_${model.id}"),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    TrayiIcon(
                        icon = TrayiIcons.ModelChip,
                        contentDescription = null,
                        size = TrayiIconSize.Medium,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column {
                        Text(
                            text = model.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = model.id,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (isSelected) {
                    TrayiIcon(
                        icon = TrayiIcons.SelectedCheck,
                        contentDescription = "Active model",
                        size = TrayiIconSize.Medium,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            if (model.description.isNotBlank()) {
                Text(
                    text = model.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (upstreamLabel != null) {
                    ModelMetaPill(upstreamLabel)
                }
                if (pricingKind == PricingKind.FREE) {
                    ModelMetaPill("Free")
                }
                if (model.capabilities.supportsStreaming) ModelMetaPill("Streaming")
                if (model.capabilities.supportsVision) ModelMetaPill("Vision")
                if (model.capabilities.supportsToolCalling) ModelMetaPill("Tools")
                model.capabilities.contextWindowTokens?.let { ctx ->
                    ModelMetaPill("${ctx / 1000}k ctx")
                }
                if (model.isDevelopmentMock) ModelMetaPill("Simulated")
                if (!model.isDevelopmentMock && model.providerType.isLiveAdapterReady) {
                    ModelMetaPill(if (model.providerType == ProviderType.OLLAMA) "Ollama Native" else "Live HTTPS")
                }
            }
        }
    }
}

@Composable
private fun ModelMetaPill(label: String) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}
