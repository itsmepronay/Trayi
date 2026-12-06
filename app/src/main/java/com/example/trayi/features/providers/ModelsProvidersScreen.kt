package com.example.trayi.features.providers

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.trayi.ai.contracts.ConnectionTestResult
import com.example.trayi.ai.contracts.ModelInfo
import com.example.trayi.ai.contracts.ProviderProfile
import com.example.trayi.ai.contracts.ProviderType
import com.example.trayi.ai.registry.PendingMilestoneAdapter
import com.example.trayi.app.TrayiUiState
import com.example.trayi.core.security.EndpointValidator
import com.example.ui.theme.LocalTrayiColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelsProvidersScreen(
    uiState: TrayiUiState,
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
    var editingProfile by remember { mutableStateOf<ProviderProfile?>(null) }
    var deleteProfileTarget by remember { mutableStateOf<ProviderProfile?>(null) }
    var showCreateSheet by remember { mutableStateOf(false) }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
                .testTag("models_providers_list"),
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.models_title),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Direct BYOK provider routing · No Trayi proxy",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = { showCreateSheet = true },
                        modifier = Modifier.testTag("add_provider_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.models_add_provider))
                    }
                }
            }

            // Active Model Summary Card
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("active_model_card"),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.models_active_label).uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = uiState.selectedModel?.displayName ?: uiState.selectedModelId,
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "${uiState.selectedProfile?.displayName ?: "Provider"} · ${uiState.selectedModelId}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Honest BYOK Billing & Encrypted Vault Notice
            item {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = stringResource(R.string.models_byok_notice_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Text(
                            text = stringResource(R.string.models_byok_notice_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Lock,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                text = if (uiState.isHardwareBackedVault) {
                                    "Vault active: Android Keystore AES-256-GCM encrypted storage."
                                } else {
                                    "Vault mode: In-memory test vault (Android Keystore activates on device)."
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            text = stringResource(R.string.models_milestone_notice),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Configured Providers Section
            item {
                Text(
                    text = stringResource(R.string.models_providers_section),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            items(uiState.providerProfiles, key = { it.id }) { profile ->
                ProviderProfileCard(
                    profile = profile,
                    isActiveProfile = profile.id == uiState.selectedProviderProfileId,
                    isTesting = uiState.testingProfileId == profile.id,
                    isRefreshingModels = uiState.refreshingModelsProfileId == profile.id,
                    testResult = uiState.connectionTestResults[profile.id],
                    onTestConnection = { onTestConnection(profile.id) },
                    onRefreshModels = { onRefreshModels(profile.id) },
                    onConfigure = { editingProfile = profile },
                    onSelectForChat = {
                        val modelId = profile.defaultModelId.ifBlank {
                            uiState.availableModels.firstOrNull { it.providerProfileId == profile.id }?.id
                                ?: PendingMilestoneAdapter.defaultBlueprintModelId(profile.providerType)
                        }
                        onSelectModel(profile.id, modelId)
                    },
                    onDeleteKey = { onDeleteKey(profile.id) },
                    onDeleteProfile = { deleteProfileTarget = profile },
                )
            }

            // Model Catalog Section
            item {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.models_catalog_section),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            items(uiState.availableModels, key = { "${it.providerProfileId}_${it.id}" }) { model ->
                val isSelected = model.id == uiState.selectedModelId &&
                    model.providerProfileId == uiState.selectedProviderProfileId
                ModelCatalogCard(
                    model = model,
                    isSelected = isSelected,
                    onClick = { onSelectModel(model.providerProfileId, model.id) },
                )
            }

            item { Spacer(Modifier.height(16.dp)) }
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
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { deleteProfileTarget = null },
            title = { Text("Delete provider profile?") },
            text = {
                Text(
                    "Removes '${target.displayName}' and its cached models from local storage. Any API key stored solely for this profile will also be deleted from the encrypted vault.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteProfile(target.id)
                        deleteProfileTarget = null
                    },
                    modifier = Modifier.testTag("confirm_delete_profile_button"),
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteProfileTarget = null }) {
                    Text(stringResource(R.string.chat_cancel_action))
                }
            },
        )
    }
}

@Composable
private fun ProviderProfileCard(
    profile: ProviderProfile,
    isActiveProfile: Boolean,
    isTesting: Boolean,
    isRefreshingModels: Boolean,
    testResult: ConnectionTestResult?,
    onTestConnection: () -> Unit,
    onRefreshModels: () -> Unit,
    onConfigure: () -> Unit,
    onSelectForChat: () -> Unit,
    onDeleteKey: () -> Unit,
    onDeleteProfile: () -> Unit,
) {
    val trayiColors = LocalTrayiColors.current

    val badgeLabel = when {
        profile.isDevelopmentMock -> "DEV MOCK"
        profile.providerType.isLiveAdapterReady -> "LIVE READY"
        else -> "BLUEPRINT"
    }
    val badgeBg = when {
        profile.isDevelopmentMock -> MaterialTheme.colorScheme.tertiaryContainer
        profile.providerType.isLiveAdapterReady -> trayiColors.successContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val badgeFg = when {
        profile.isDevelopmentMock -> MaterialTheme.colorScheme.onTertiaryContainer
        profile.providerType.isLiveAdapterReady -> trayiColors.success
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            width = 1.dp,
            color = if (isActiveProfile) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("provider_card_${profile.id}"),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Dns,
                        contentDescription = null,
                        tint = if (profile.isDevelopmentMock) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
                    )
                    Column {
                        Text(
                            text = profile.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = profile.baseUrl.ifBlank { "No URL configured" },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = badgeBg,
                ) {
                    Text(
                        text = badgeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeFg,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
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
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f),
                        modifier = Modifier.testTag("credential_status_${profile.id}"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.WarningAmber,
                                contentDescription = "API key missing",
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.size(16.dp),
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
                        Icon(
                            imageVector = Icons.Outlined.Key,
                            contentDescription = null,
                            tint = if (hasKey) trayiColors.success else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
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
                    shape = RoundedCornerShape(10.dp),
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
                        Icon(
                            imageVector = if (result.success) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = if (result.success) trayiColors.success else MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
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

            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = onTestConnection,
                    enabled = !isTesting,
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
                        Text(stringResource(R.string.models_test_connection))
                    }
                }

                if (!profile.isDevelopmentMock) {
                    TextButton(
                        onClick = onConfigure,
                        modifier = Modifier.testTag("configure_provider_${profile.id}"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Tune,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("Configure")
                    }
                }

                if (!profile.isDevelopmentMock && profile.providerType.isLiveAdapterReady) {
                    TextButton(
                        onClick = onRefreshModels,
                        enabled = !isRefreshingModels,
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
                            Text(stringResource(R.string.models_refresh_models))
                        }
                    }
                }

                if (!isActiveProfile && profile.providerType.isLiveAdapterReady) {
                    TextButton(
                        onClick = onSelectForChat,
                        modifier = Modifier.testTag("use_provider_${profile.id}"),
                    ) {
                        Text("Use in Chat")
                    }
                }

                if (profile.credentialRef?.hasStoredSecret == true) {
                    TextButton(
                        onClick = onDeleteKey,
                        modifier = Modifier.testTag("delete_key_${profile.id}"),
                    ) {
                        Text("Remove Key", color = MaterialTheme.colorScheme.error)
                    }
                }

                if (!profile.isDevelopmentMock) {
                    TextButton(
                        onClick = onDeleteProfile,
                        modifier = Modifier.testTag("delete_profile_${profile.id}"),
                    ) {
                        Text("Delete Profile", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelCatalogCard(
    model: ModelInfo,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isSelected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .testTag("catalog_model_${model.id}"),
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
                    Icon(
                        imageVector = Icons.Outlined.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Column {
                        Text(
                            text = model.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = model.id,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (isSelected) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Active model",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            if (model.description.isNotBlank()) {
                Text(
                    text = model.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (model.capabilities.supportsStreaming) CapabilityPill("Streaming")
                if (model.capabilities.supportsVision) CapabilityPill("Vision")
                if (model.capabilities.supportsToolCalling) CapabilityPill("Tools")
                model.capabilities.contextWindowTokens?.let { ctx ->
                    CapabilityPill("${ctx / 1000}k ctx")
                }
                if (model.isDevelopmentMock) CapabilityPill("Simulated")
                if (!model.isDevelopmentMock && model.providerType.isLiveAdapterReady) {
                    CapabilityPill(if (model.providerType == ProviderType.OLLAMA) "Ollama Native" else "Live HTTPS")
                }
            }
        }
    }
}

@Composable
private fun CapabilityPill(label: String) {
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
                        else -> Text("HTTPS required for remote hosts (e.g., https://api.openai.com/v1). Embedded user:pass@ URLs are blocked.")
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
                        Icon(
                            imageVector = if (showKeyText) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                            contentDescription = if (showKeyText) "Hide API key" else "Show API key",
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
                        Icon(
                            imageVector = Icons.Outlined.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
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
                            Icon(
                                imageVector = Icons.Outlined.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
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
                            Icon(
                                imageVector = Icons.Outlined.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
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
                        }
                    }
                }
            }

            if (selectedType == ProviderType.OPENAI_COMPATIBLE ||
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
                            Icon(
                                imageVector = Icons.Outlined.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.size(18.dp),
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
