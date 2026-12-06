package com.onlinesimpletools.trayi.features.providers

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.onlinesimpletools.R
import com.onlinesimpletools.trayi.ai.contracts.ConnectionTestResult
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.registry.PendingMilestoneAdapter
import com.onlinesimpletools.trayi.app.TrayiUiState
import com.onlinesimpletools.trayi.core.features.DeveloperFeature
import com.onlinesimpletools.trayi.core.security.EndpointValidator
import com.onlinesimpletools.ui.components.TrayiBadgeTone
import com.onlinesimpletools.ui.components.TrayiDestructiveDialog
import com.onlinesimpletools.ui.components.TrayiPageHeader
import com.onlinesimpletools.ui.components.TrayiSectionHeader
import com.onlinesimpletools.ui.components.TrayiSpacing
import com.onlinesimpletools.ui.components.TrayiStatusBadge
import com.onlinesimpletools.ui.icons.TrayiIcon
import com.onlinesimpletools.ui.icons.TrayiIconSize
import com.onlinesimpletools.ui.icons.TrayiIcons
import com.onlinesimpletools.ui.theme.LocalTrayiColors

private enum class ModelsScreenMode {
    PROVIDERS,
    SELECT_MODEL,
}

@Composable
fun ModelsProvidersScreen(
    uiState: TrayiUiState,
    onSelectProvider: (profileId: String) -> Unit = {},
    onSelectModel: (profileId: String, modelId: String) -> Unit,
    onTestConnection: (profileId: String) -> Unit,
    onRefreshModels: (profileId: String) -> Unit = {},
    onSaveProfile: (
        existingId: String?,
        displayName: String,
        providerType: ProviderType,
        baseUrl: String,
        defaultModelId: String,
        rawApiKey: String,
        requiresApiKey: Boolean,
        customHeadersText: String,
    ) -> String?,
    onDeleteKey: (profileId: String) -> Unit,
    onDeleteProfile: (profileId: String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var screenMode by remember { mutableStateOf(ModelsScreenMode.PROVIDERS) }
    var focusedCatalogProfileId by remember { mutableStateOf(uiState.selectedProviderProfileId) }
    var editingProfile by remember { mutableStateOf<ProviderProfile?>(null) }
    var deleteProfileTarget by remember { mutableStateOf<ProviderProfile?>(null) }
    var showCreateSheet by remember { mutableStateOf(false) }
    var showByokDetails by remember { mutableStateOf(false) }

    val modelCountsByProfile = remember(uiState.availableModels) {
        uiState.availableModels.groupingBy { it.providerProfileId }.eachCount()
    }
    val liveProfiles = remember(uiState.providerProfiles) {
        uiState.providerProfiles.filter { !it.isDevelopmentMock }
    }
    val mockProfiles = remember(uiState.providerProfiles) {
        uiState.providerProfiles.filter { it.isDevelopmentMock }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        if (screenMode == ModelsScreenMode.PROVIDERS) {
            LazyColumn(
                contentPadding = PaddingValues(TrayiSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(TrayiSpacing.md),
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 760.dp)
                    .testTag("models_providers_list"),
            ) {
                // Header + Add Provider
                item(key = "header") {
                    TrayiPageHeader(
                        title = stringResource(R.string.models_title),
                        subtitle = "Direct BYOK provider routing · No Trayi proxy",
                        trailingAction = {
                            FilledTonalButton(
                                onClick = { showCreateSheet = true },
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                modifier = Modifier.testTag("add_provider_button"),
                            ) {
                                TrayiIcon(
                                    icon = TrayiIcons.Add,
                                    contentDescription = null,
                                    size = TrayiIconSize.Small,
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.models_add_provider))
                            }
                        },
                    )
                }

                // Segmented Switch: Provider Management vs Provider-Scoped Model Selection
                item(key = "mode_switch") {
                    ModelsModeSegmentedRow(
                        screenMode = screenMode,
                        onSelectProviders = { screenMode = ModelsScreenMode.PROVIDERS },
                        onSelectModel = {
                            focusedCatalogProfileId = uiState.selectedProviderProfileId
                            screenMode = ModelsScreenMode.SELECT_MODEL
                        },
                    )
                }

                // Active Model Summary Card
                item(key = "active_model") {
                    val isRestricted = uiState.isActiveModelRestrictedByDeveloperMode
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (isRestricted) {
                            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                        },
                        border = BorderStroke(
                            1.dp,
                            if (isRestricted) {
                                MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                            },
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("active_model_card"),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (isRestricted) {
                                            MaterialTheme.colorScheme.errorContainer
                                        } else {
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                TrayiIcon(
                                    icon = uiState.selectedProfile?.let { TrayiIcons.forProviderType(it.providerType) }
                                        ?: TrayiIcons.ModelChip,
                                    contentDescription = null,
                                    size = TrayiIconSize.Medium,
                                    tint = if (isRestricted) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                )
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.models_active_label),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (isRestricted) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                )
                                Text(
                                    text = if (isRestricted) {
                                        stringResource(R.string.chat_dev_model_unavailable_title)
                                    } else {
                                        uiState.selectedModel?.displayName ?: uiState.selectedModelId
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = if (isRestricted) {
                                        "Choose a generally available provider and model"
                                    } else {
                                        "${uiState.selectedProfile?.displayName ?: "Provider"} · ${uiState.selectedModelId}"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    focusedCatalogProfileId = if (isRestricted) {
                                        uiState.providerProfiles.firstOrNull()?.id ?: uiState.selectedProviderProfileId
                                    } else {
                                        uiState.selectedProviderProfileId
                                    }
                                    screenMode = ModelsScreenMode.SELECT_MODEL
                                },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                modifier = Modifier.testTag("open_model_picker_button"),
                            ) {
                                Text(stringResource(R.string.models_change_model))
                            }
                        }
                    }
                }

                // Compact Collapsible BYOK & Encrypted Vault Security Strip
                item(key = "byok_notice") {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { showByokDetails = !showByokDetails }
                            .testTag("byok_vault_summary"),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                TrayiIcon(
                                    icon = TrayiIcons.Lock,
                                    contentDescription = null,
                                    size = TrayiIconSize.Small,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    text = if (uiState.isHardwareBackedVault) {
                                        "BYOK · Keystore AES-256-GCM vault"
                                    } else {
                                        "BYOK · Encrypted credential vault"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = if (showByokDetails) "Hide" else "Details",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            AnimatedVisibility(visible = showByokDetails) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = stringResource(R.string.models_byok_notice_body),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = if (uiState.isFeatureAvailable(DeveloperFeature.DEV_DIAGNOSTIC_UI)) {
                                            stringResource(R.string.models_milestone_notice)
                                        } else {
                                            stringResource(R.string.models_production_notice)
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                // Live BYOK Providers Section
                item(key = "providers_header") {
                    TrayiSectionHeader(
                        title = stringResource(R.string.models_providers_section),
                        trailing = {
                            Text(
                                text = "${liveProfiles.size} configured",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                    )
                }

                items(liveProfiles, key = { it.id }) { profile ->
                    val cachedCount = modelCountsByProfile[profile.id] ?: 0
                    ProviderProfileCard(
                        profile = profile,
                        cachedModelCount = cachedCount,
                        isActiveProfile = profile.id == uiState.selectedProviderProfileId,
                        isTesting = uiState.testingProfileId == profile.id,
                        isRefreshingModels = uiState.refreshingModelsProfileId == profile.id,
                        testResult = uiState.connectionTestResults[profile.id],
                        onTestConnection = { onTestConnection(profile.id) },
                        onRefreshModels = { onRefreshModels(profile.id) },
                        onBrowseModels = {
                            focusedCatalogProfileId = profile.id
                            screenMode = ModelsScreenMode.SELECT_MODEL
                        },
                        onConfigure = { editingProfile = profile },
                        onSelectForChat = { onSelectProvider(profile.id) },
                        onDeleteKey = { onDeleteKey(profile.id) },
                        onDeleteProfile = { deleteProfileTarget = profile },
                    )
                }

                // Separate Developer Testing Section when Developer Mode is ON
                if (mockProfiles.isNotEmpty()) {
                    item(key = "dev_providers_header") {
                        Spacer(Modifier.height(4.dp))
                        TrayiSectionHeader(
                            title = "Developer testing",
                            trailing = {
                                TrayiStatusBadge(
                                    label = "Simulated",
                                    tone = TrayiBadgeTone.WARNING,
                                    showDot = true,
                                )
                            },
                        )
                    }

                    items(mockProfiles, key = { it.id }) { profile ->
                        val cachedCount = modelCountsByProfile[profile.id] ?: 0
                        ProviderProfileCard(
                            profile = profile,
                            cachedModelCount = cachedCount,
                            isActiveProfile = profile.id == uiState.selectedProviderProfileId,
                            isTesting = uiState.testingProfileId == profile.id,
                            isRefreshingModels = uiState.refreshingModelsProfileId == profile.id,
                            testResult = uiState.connectionTestResults[profile.id],
                            onTestConnection = { onTestConnection(profile.id) },
                            onRefreshModels = { onRefreshModels(profile.id) },
                            onBrowseModels = {
                                focusedCatalogProfileId = profile.id
                                screenMode = ModelsScreenMode.SELECT_MODEL
                            },
                            onConfigure = { editingProfile = profile },
                            onSelectForChat = { onSelectProvider(profile.id) },
                            onDeleteKey = { onDeleteKey(profile.id) },
                            onDeleteProfile = { deleteProfileTarget = profile },
                        )
                    }
                }

                item(key = "providers_bottom_spacer") { Spacer(Modifier.height(12.dp)) }
            }
        } else {
            // Provider-Scoped Model Selection View
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 760.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    ModelsModeSegmentedRow(
                        screenMode = screenMode,
                        onSelectProviders = { screenMode = ModelsScreenMode.PROVIDERS },
                        onSelectModel = {
                            focusedCatalogProfileId = uiState.selectedProviderProfileId
                            screenMode = ModelsScreenMode.SELECT_MODEL
                        },
                    )
                }

                ProviderScopedModelBrowser(
                    profiles = uiState.providerProfiles,
                    allModels = uiState.availableModels,
                    activeProviderProfileId = uiState.selectedProviderProfileId,
                    activeModelId = uiState.selectedModelId,
                    initialBrowsedProfileId = focusedCatalogProfileId,
                    refreshingModelsProfileId = uiState.refreshingModelsProfileId,
                    modelRefreshErrors = uiState.modelRefreshErrors,
                    onSelectModel = onSelectModel,
                    onRefreshModels = onRefreshModels,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .testTag("models_scoped_browser"),
                )
            }
        }
    }

    if (showCreateSheet) {
        ProviderConfigSheet(
            existingProfile = null,
            isHardwareBackedVault = uiState.isHardwareBackedVault,
            onSave = onSaveProfile,
            onDismiss = { showCreateSheet = false },
        )
    }

    editingProfile?.let { profile ->
        ProviderConfigSheet(
            existingProfile = profile,
            isHardwareBackedVault = uiState.isHardwareBackedVault,
            onSave = onSaveProfile,
            onDismiss = { editingProfile = null },
        )
    }

    deleteProfileTarget?.let { target ->
        TrayiDestructiveDialog(
            title = "Delete provider profile?",
            message = "Removes '${target.displayName}' and its cached models from local storage. Any API key stored solely for this profile will also be deleted from the encrypted vault.",
            confirmLabel = "Delete",
            confirmTag = "confirm_delete_profile_button",
            onConfirm = {
                onDeleteProfile(target.id)
                deleteProfileTarget = null
            },
            onDismiss = { deleteProfileTarget = null },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelsModeSegmentedRow(
    screenMode: ModelsScreenMode,
    onSelectProviders: () -> Unit,
    onSelectModel: () -> Unit,
) {
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("models_mode_segmented_row"),
    ) {
        SegmentedButton(
            selected = screenMode == ModelsScreenMode.PROVIDERS,
            onClick = onSelectProviders,
            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            modifier = Modifier.testTag("models_mode_providers"),
        ) {
            Text(stringResource(R.string.models_mode_providers))
        }
        SegmentedButton(
            selected = screenMode == ModelsScreenMode.SELECT_MODEL,
            onClick = onSelectModel,
            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            modifier = Modifier.testTag("models_mode_select"),
        ) {
            Text(stringResource(R.string.models_mode_select))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderProfileCard(
    profile: ProviderProfile,
    cachedModelCount: Int,
    isActiveProfile: Boolean,
    isTesting: Boolean,
    isRefreshingModels: Boolean,
    testResult: ConnectionTestResult?,
    onTestConnection: () -> Unit,
    onRefreshModels: () -> Unit,
    onBrowseModels: () -> Unit,
    onConfigure: () -> Unit,
    onSelectForChat: () -> Unit,
    onDeleteKey: () -> Unit,
    onDeleteProfile: () -> Unit,
) {
    val trayiColors = LocalTrayiColors.current

    val badgeLabel = when {
        profile.isDevelopmentMock -> "Dev Mock"
        isActiveProfile -> "Active"
        profile.providerType.isLiveAdapterReady -> "Ready"
        else -> "Blueprint"
    }
    val badgeTone = when {
        profile.isDevelopmentMock -> TrayiBadgeTone.WARNING
        isActiveProfile -> TrayiBadgeTone.ACCENT
        profile.providerType.isLiveAdapterReady -> TrayiBadgeTone.SUCCESS
        else -> TrayiBadgeTone.NEUTRAL
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (profile.isDevelopmentMock) {
            MaterialTheme.colorScheme.surfaceContainerLow
        } else if (isActiveProfile) {
            MaterialTheme.colorScheme.surfaceContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        border = if (isActiveProfile) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f))
        } else {
            null
        },
        modifier = Modifier
            .fillMaxWidth()
            .testTag("provider_card_${profile.id}"),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (profile.isDevelopmentMock) {
                                MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f)
                            } else {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    TrayiIcon(
                        icon = TrayiIcons.forProviderType(profile.providerType),
                        contentDescription = null,
                        size = TrayiIconSize.Medium,
                        tint = if (profile.isDevelopmentMock) {
                            MaterialTheme.colorScheme.tertiary
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = profile.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = profile.baseUrl.ifBlank { "No URL configured · Tap Configure" },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                TrayiStatusBadge(
                    label = badgeLabel,
                    tone = badgeTone,
                    showDot = true,
                )
            }

            Text(
                text = profile.providerType.billingNote,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Credential reference summary (never displays complete key)
            if (profile.requiresApiKey || profile.credentialRef?.hasStoredSecret == true) {
                val hasKey = profile.credentialRef?.hasStoredSecret == true
                val isMissingRequiredLiveKey = !hasKey && profile.requiresApiKey && profile.providerType.isLiveAdapterReady
                if (isMissingRequiredLiveKey) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("credential_status_${profile.id}"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            TrayiIcon(
                                icon = TrayiIcons.Warning,
                                contentDescription = "API key missing",
                                size = TrayiIconSize.Compact,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                            Text(
                                text = "API key required · Tap Configure to store key in vault",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        }
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.testTag("credential_status_${profile.id}"),
                    ) {
                        TrayiIcon(
                            icon = TrayiIcons.Key,
                            contentDescription = null,
                            size = TrayiIconSize.Compact,
                            tint = if (hasKey) trayiColors.success else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val storedPreview = profile.credentialRef?.maskedPreview
                        val credLabel = if (hasKey) {
                            "Encrypted vault key (${storedPreview ?: "••••"})"
                        } else {
                            "No API key stored"
                        }
                        Text(
                            text = credLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (profile.customHeaders.isNotEmpty()) {
                Text(
                    text = "${profile.customHeaders.size} validated custom header(s) configured",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            testResult?.let { result ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (result.success) trayiColors.successContainer else MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("connection_result_${profile.id}"),
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TrayiIcon(
                            icon = if (result.success) TrayiIcons.Success else TrayiIcons.Error,
                            contentDescription = null,
                            size = TrayiIconSize.Small,
                            tint = if (result.success) trayiColors.success else MaterialTheme.colorScheme.error,
                        )
                        Column {
                            Text(
                                text = result.headline,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = result.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // Primary Provider Actions
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OutlinedButton(
                    onClick = onTestConnection,
                    enabled = !isTesting,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("test_connection_${profile.id}"),
                ) {
                    if (isTesting) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.models_testing_connection))
                    } else {
                        TrayiIcon(
                            icon = TrayiIcons.NetworkCheck,
                            contentDescription = null,
                            size = TrayiIconSize.Compact,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.models_test_connection))
                    }
                }

                if (!profile.isDevelopmentMock) {
                    FilledTonalButton(
                        onClick = onConfigure,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("configure_provider_${profile.id}"),
                    ) {
                        TrayiIcon(
                            icon = TrayiIcons.Configure,
                            contentDescription = null,
                            size = TrayiIconSize.Compact,
                        )
                        Spacer(Modifier.width(5.dp))
                        Text("Configure")
                    }
                }

                if (!profile.isDevelopmentMock && profile.providerType.isLiveAdapterReady) {
                    TextButton(
                        onClick = onRefreshModels,
                        enabled = !isRefreshingModels,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("refresh_models_${profile.id}"),
                    ) {
                        if (isRefreshingModels) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.models_refreshing_models))
                        } else {
                            TrayiIcon(
                                icon = TrayiIcons.Refresh,
                                contentDescription = null,
                                size = TrayiIconSize.Compact,
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.models_refresh_models))
                        }
                    }
                }

                TextButton(
                    onClick = onBrowseModels,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("browse_models_${profile.id}"),
                ) {
                    TrayiIcon(
                        icon = TrayiIcons.ModelChip,
                        contentDescription = null,
                        size = TrayiIconSize.Compact,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (cachedModelCount > 0) "Models ($cachedModelCount)" else "Models")
                }

                if (!isActiveProfile && profile.providerType.isLiveAdapterReady) {
                    TextButton(
                        onClick = onSelectForChat,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("use_provider_${profile.id}"),
                    ) {
                        Text("Use in Chat")
                    }
                }
            }

            // Quietly separated destructive actions so they cannot be tapped accidentally near Refresh/Models
            val hasStoredKey = profile.credentialRef?.hasStoredSecret == true
            val canDeleteProfile = !profile.isDevelopmentMock
            if (hasStoredKey || canDeleteProfile) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hasStoredKey) {
                        TextButton(
                            onClick = onDeleteKey,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("delete_key_${profile.id}"),
                        ) {
                            TrayiIcon(
                                icon = TrayiIcons.KeyOff,
                                contentDescription = null,
                                size = TrayiIconSize.Compact,
                                tint = MaterialTheme.colorScheme.error,
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("Remove Key", color = MaterialTheme.colorScheme.error)
                        }
                    }

                    if (canDeleteProfile) {
                        TextButton(
                            onClick = onDeleteProfile,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("delete_profile_${profile.id}"),
                        ) {
                            TrayiIcon(
                                icon = TrayiIcons.Delete,
                                contentDescription = null,
                                size = TrayiIconSize.Compact,
                                tint = MaterialTheme.colorScheme.error,
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("Delete Profile", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}


@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ProviderConfigSheet(
    existingProfile: ProviderProfile?,
    isHardwareBackedVault: Boolean,
    onSave: (
        existingId: String?,
        displayName: String,
        providerType: ProviderType,
        baseUrl: String,
        defaultModelId: String,
        rawApiKey: String,
        requiresApiKey: Boolean,
        customHeadersText: String,
    ) -> String?,
    onDismiss: () -> Unit,
) {
    val selectableTypes = remember {
        ProviderType.entries.filter { it != ProviderType.DEVELOPMENT_MOCK }
    }
    var selectedType by remember {
        mutableStateOf(existingProfile?.providerType ?: ProviderType.OPENAI_COMPATIBLE)
    }
    var displayName by remember {
        mutableStateOf(existingProfile?.displayName ?: selectedType.displayName)
    }
    var baseUrl by remember {
        mutableStateOf(existingProfile?.baseUrl ?: selectedType.defaultBaseUrl)
    }
    var defaultModelId by remember {
        mutableStateOf(
            existingProfile?.defaultModelId
                ?: PendingMilestoneAdapter.defaultBlueprintModelId(selectedType),
        )
    }
    var apiKey by remember { mutableStateOf("") }
    var showKeyText by remember { mutableStateOf(false) }
    var requiresApiKey by remember {
        mutableStateOf(existingProfile?.requiresApiKey ?: selectedType.requiresApiKey)
    }
    var customHeadersText by remember {
        mutableStateOf(
            existingProfile?.customHeaders
                ?.entries
                ?.joinToString("\n") { "${it.key}: ${it.value}" }
                .orEmpty(),
        )
    }
    var formError by remember { mutableStateOf<String?>(null) }

    val liveValidation = remember(baseUrl, selectedType) {
        if (baseUrl.isBlank()) null else EndpointValidator.validateEndpointUrl(baseUrl, selectedType)
    }
    val liveHeadersValidation = remember(customHeadersText) {
        if (customHeadersText.isBlank()) null else EndpointValidator.parseCustomHeadersText(customHeadersText)
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.models_custom_endpoint_title),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )

            if (existingProfile == null) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    selectableTypes.forEach { type ->
                        FilterChip(
                            selected = selectedType == type,
                            onClick = {
                                selectedType = type
                                displayName = type.displayName
                                baseUrl = type.defaultBaseUrl
                                defaultModelId = PendingMilestoneAdapter.defaultBlueprintModelId(type)
                                requiresApiKey = type.requiresApiKey
                                formError = null
                            },
                            label = { Text(type.displayName) },
                        )
                    }
                }
            }

            OutlinedTextField(
                value = displayName,
                onValueChange = { displayName = it; formError = null },
                label = { Text(stringResource(R.string.models_display_name_label)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("provider_name_input"),
            )

            val uriHandler = LocalUriHandler.current

            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it; formError = null },
                label = { Text(stringResource(R.string.models_base_url_label)) },
                singleLine = true,
                isError = liveValidation?.isValid == false,
                supportingText = {
                    when {
                        liveValidation?.isValid == false -> Text(liveValidation.errorMessage.orEmpty())
                        liveValidation?.securityWarning != null -> Text(liveValidation.securityWarning)
                        selectedType == ProviderType.OPENAI -> Text(
                            "Official OpenAI API URL: https://api.openai.com/v1 (Chat Completions + Models API). HTTPS required; embedded user:pass@ URLs are blocked.",
                        )
                        selectedType == ProviderType.GEMINI -> Text(
                            "Official Gemini REST URL: https://generativelanguage.googleapis.com/v1beta. HTTPS required; embedded user:pass@ URLs are blocked.",
                        )
                        selectedType == ProviderType.ANTHROPIC -> Text(
                            "Official Anthropic API URL: https://api.anthropic.com (Messages API + Models API). HTTPS required; embedded user:pass@ URLs are blocked.",
                        )
                        selectedType == ProviderType.OPENROUTER -> Text(
                            "Official OpenRouter API URL: https://openrouter.ai/api/v1. HTTPS required; embedded user:pass@ URLs are blocked.",
                        )
                        selectedType == ProviderType.OLLAMA -> Text(
                            "Default: http://127.0.0.1:11434 (use http://10.0.2.2:11434 in Android Emulator, http://<host>.local:11434, adb reverse, or an HTTPS reverse proxy on physical devices). Public HTTP is blocked.",
                        )
                        else -> Text("For third-party HTTPS OpenAI-compatible servers (e.g., Groq, Together, LiteLLM, vLLM). For official OpenAI accounts, use the native OpenAI provider.")
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("provider_url_input"),
            )

            OutlinedTextField(
                value = defaultModelId,
                onValueChange = { defaultModelId = it; formError = null },
                label = { Text(stringResource(R.string.models_model_id_label)) },
                singleLine = true,
                supportingText = when (selectedType) {
                    ProviderType.OPENAI -> {
                        { Text("Fallback model ID (e.g., gpt-4.1-mini, gpt-4o-mini, o4-mini) until you save your key and refresh live models from OpenAI's GET /v1/models.") }
                    }
                    ProviderType.GEMINI -> {
                        { Text("Sample model IDs: gemini-2.5-flash, gemini-2.5-pro, gemini-2.0-flash") }
                    }
                    ProviderType.ANTHROPIC -> {
                        { Text("Fallback model ID until you save your key and refresh live models from Anthropic's GET /v1/models.") }
                    }
                    ProviderType.OPENROUTER -> {
                        { Text("Fallback model ID (e.g., openrouter/auto) until you save your key and refresh live models from OpenRouter's GET /api/v1/models.") }
                    }
                    ProviderType.OLLAMA -> {
                        { Text("Fallback model tag (e.g., llama3.2:latest) until you tap Test Connection or Refresh Models to load installed models from GET /api/tags.") }
                    }
                    else -> null
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("provider_model_input"),
            )

            if (selectedType == ProviderType.OPENAI_COMPATIBLE) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Require API key authentication",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Sends Authorization: Bearer header from encrypted vault.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = requiresApiKey,
                        onCheckedChange = { requiresApiKey = it },
                        modifier = Modifier.testTag("provider_requires_key_switch"),
                    )
                }
            }

            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it; formError = null },
                label = {
                    Text(
                        when (selectedType) {
                            ProviderType.OPENAI -> "OpenAI API key"
                            ProviderType.GEMINI -> "Google AI Studio API key"
                            ProviderType.ANTHROPIC -> "Anthropic Console API key"
                            ProviderType.OPENROUTER -> "OpenRouter API key"
                            ProviderType.OLLAMA -> "Optional reverse-proxy Bearer token"
                            else -> stringResource(R.string.models_api_key_label)
                        },
                    )
                },
                singleLine = true,
                visualTransformation = if (showKeyText) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(
                        onClick = { showKeyText = !showKeyText },
                        modifier = Modifier.testTag("toggle_key_visibility_button"),
                    ) {
                        TrayiIcon(
                            icon = if (showKeyText) TrayiIcons.VisibilityOff else TrayiIcons.Visibility,
                            contentDescription = if (showKeyText) "Hide API key" else "Show API key",
                            size = TrayiIconSize.Medium,
                        )
                    }
                },
                supportingText = {
                    val baseNote = if (existingProfile?.credentialRef?.hasStoredSecret == true) {
                        "Leave blank to keep stored key (${existingProfile.credentialRef.maskedPreview}). Encrypted via ${if (isHardwareBackedVault) "Android Keystore AES-GCM" else "vault"}."
                    } else {
                        "Encrypted via ${if (isHardwareBackedVault) "Android Keystore AES-256-GCM" else "credential vault"}. Never stored in SQLite, SharedPreferences, or logs."
                    }
                    val ollamaHttpKeyWarning = if (
                        selectedType == ProviderType.OLLAMA &&
                        apiKey.isNotBlank() &&
                        baseUrl.trim().lowercase().startsWith("http://")
                    ) {
                        " Warning: Avoid sending Bearer tokens over unencrypted http://; prefer an HTTPS reverse proxy."
                    } else {
                        ""
                    }
                    Text(
                        when (selectedType) {
                            ProviderType.OPENAI -> "Sent only via Authorization: Bearer header. Optional OpenAI-Organization and OpenAI-Project routing headers can be configured below. $baseNote"
                            ProviderType.GEMINI -> "Sent only via x-goog-api-key header (never in URLs). $baseNote"
                            ProviderType.ANTHROPIC -> "Sent only via x-api-key header with anthropic-version: 2023-06-01. $baseNote"
                            ProviderType.OPENROUTER -> "Sent only via Authorization: Bearer header. Trayi sends X-OpenRouter-Title: Trayi; optional HTTP-Referer can be configured below. $baseNote"
                            ProviderType.OLLAMA -> "Not needed for standard local Ollama. Only set if your HTTPS reverse proxy requires Authorization: Bearer.$ollamaHttpKeyWarning $baseNote"
                            else -> baseNote
                        },
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("provider_key_input"),
            )

            if (selectedType == ProviderType.OPENAI) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("openai_setup_guidance"),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            TrayiIcon(
                                icon = TrayiIcons.Info,
                                contentDescription = null,
                                size = TrayiIconSize.Small,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "Create an API key at platform.openai.com/api-keys. OpenAI API usage is billed separately from ChatGPT Plus, Team, or Pro consumer subscriptions.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = {
                                runCatching {
                                    uriHandler.openUri("https://platform.openai.com/api-keys")
                                }
                            },
                            modifier = Modifier.testTag("openai_keys_link_button"),
                        ) {
                            Text("Open OpenAI API Keys (platform.openai.com)")
                            Spacer(Modifier.width(4.dp))
                            TrayiIcon(
                                icon = TrayiIcons.OpenInNew,
                                contentDescription = null,
                                size = TrayiIconSize.Compact,
                            )
                        }
                    }
                }
            }

            if (selectedType == ProviderType.GEMINI) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        TrayiIcon(
                            icon = TrayiIcons.Info,
                            contentDescription = null,
                            size = TrayiIconSize.Small,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "Generate an API key in Google AI Studio. Gemini API usage is billed separately from Google AI consumer web subscriptions.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (selectedType == ProviderType.ANTHROPIC) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("anthropic_setup_guidance"),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            TrayiIcon(
                                icon = TrayiIcons.Info,
                                contentDescription = null,
                                size = TrayiIconSize.Small,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "Create an API key in the Anthropic Console. Claude API access and charges are billed separately from consumer Claude web subscriptions.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = {
                                runCatching {
                                    uriHandler.openUri("https://platform.claude.com/docs/en/manage-claude/api-keys")
                                }
                            },
                            modifier = Modifier.testTag("anthropic_docs_link_button"),
                        ) {
                            Text("Open Anthropic API Key Docs (platform.claude.com)")
                            Spacer(Modifier.width(4.dp))
                            TrayiIcon(
                                icon = TrayiIcons.OpenInNew,
                                contentDescription = null,
                                size = TrayiIconSize.Compact,
                            )
                        }
                    }
                }
            }

            if (selectedType == ProviderType.OPENROUTER) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("openrouter_setup_guidance"),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            TrayiIcon(
                                icon = TrayiIcons.Info,
                                contentDescription = null,
                                size = TrayiIconSize.Small,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "Create an API key in your OpenRouter account. OpenRouter usage and pricing vary by model and are billed through your OpenRouter credits, separately from consumer AI web subscriptions.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = {
                                runCatching {
                                    uriHandler.openUri("https://openrouter.ai/docs/api-reference/overview")
                                }
                            },
                            modifier = Modifier.testTag("openrouter_docs_link_button"),
                        ) {
                            Text("Open OpenRouter API Docs (openrouter.ai)")
                            Spacer(Modifier.width(4.dp))
                            TrayiIcon(
                                icon = TrayiIcons.OpenInNew,
                                contentDescription = null,
                                size = TrayiIconSize.Compact,
                            )
                        }
                    }
                }
            }

            if (selectedType == ProviderType.OPENAI ||
                selectedType == ProviderType.OPENAI_COMPATIBLE ||
                selectedType == ProviderType.OPENROUTER ||
                selectedType == ProviderType.OLLAMA
            ) {
                OutlinedTextField(
                    value = customHeadersText,
                    onValueChange = { customHeadersText = it; formError = null },
                    label = { Text("Optional custom headers (Header-Name: value)") },
                    minLines = 2,
                    maxLines = 4,
                    isError = liveHeadersValidation?.isFailure == true,
                    supportingText = {
                        if (liveHeadersValidation?.isFailure == true) {
                            Text(liveHeadersValidation.exceptionOrNull()?.message ?: "Invalid custom headers.")
                        } else if (selectedType == ProviderType.OPENAI) {
                            Text("Optional non-secret routing headers such as OpenAI-Organization: org-... and OpenAI-Project: proj_... (not treated as secrets). Auth, token, key, cookie, and protected transport headers are blocked.")
                        } else if (selectedType == ProviderType.OPENROUTER) {
                            Text("Optional non-secret headers such as HTTP-Referer or a custom X-OpenRouter-Title. Auth, token, key, cookie, and protected transport headers are blocked.")
                        } else if (selectedType == ProviderType.OLLAMA) {
                            Text("Optional non-secret headers for reverse proxies (never for secrets). Auth, token, key, cookie, and protected transport headers are blocked.")
                        } else {
                            Text("Non-secret headers only. Auth, token, key, cookie, and protected transport headers are blocked from plaintext storage.")
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("provider_headers_input"),
                )
            }

            if (selectedType == ProviderType.OLLAMA) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ollama_setup_guidance"),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            TrayiIcon(
                                icon = TrayiIcons.Warning,
                                contentDescription = null,
                                size = TrayiIconSize.Small,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                            Text(
                                text = stringResource(R.string.models_ollama_local_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        }
                        TextButton(
                            onClick = {
                                runCatching {
                                    uriHandler.openUri("https://docs.ollama.com/")
                                }
                            },
                            modifier = Modifier.testTag("ollama_docs_link_button"),
                        ) {
                            Text("Open Ollama API Docs (docs.ollama.com)")
                            Spacer(Modifier.width(4.dp))
                            TrayiIcon(
                                icon = TrayiIcons.OpenInNew,
                                contentDescription = null,
                                size = TrayiIconSize.Compact,
                            )
                        }
                    }
                }
            }

            formError?.let { errorText ->
                Text(
                    text = errorText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("provider_form_error"),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.chat_cancel_action))
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        val error = onSave(
                            existingProfile?.id,
                            displayName,
                            selectedType,
                            baseUrl,
                            defaultModelId,
                            apiKey,
                            requiresApiKey,
                            customHeadersText,
                        )
                        if (error == null) {
                            onDismiss()
                        } else {
                            formError = error
                        }
                    },
                    modifier = Modifier.testTag("save_provider_profile_button"),
                ) {
                    Text(stringResource(R.string.models_validate_save))
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}
