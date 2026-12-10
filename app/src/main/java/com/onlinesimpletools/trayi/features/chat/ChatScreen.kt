package com.onlinesimpletools.trayi.features.chat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.onlinesimpletools.R
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.GenerationState
import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.MessageStatus
import com.onlinesimpletools.trayi.app.TrayiUiState
import com.onlinesimpletools.trayi.attachments.AndroidSafAttachmentSourceFactory
import com.onlinesimpletools.trayi.attachments.AttachmentSource
import com.onlinesimpletools.trayi.core.features.DeveloperFeature
import com.onlinesimpletools.trayi.core.features.DeveloperFeaturePolicy
import com.onlinesimpletools.trayi.features.providers.ProviderModelPickerSheet
import com.onlinesimpletools.ui.components.TrayiBadgeTone
import com.onlinesimpletools.ui.components.TrayiLotusEmblem
import com.onlinesimpletools.ui.components.TrayiSpacing
import com.onlinesimpletools.ui.components.TrayiStatusBadge
import com.onlinesimpletools.ui.icons.TrayiIcon
import com.onlinesimpletools.ui.icons.TrayiIconSize
import com.onlinesimpletools.ui.icons.TrayiIcons
import com.onlinesimpletools.ui.theme.LocalTrayiColors

@Composable
fun ChatScreen(
    uiState: TrayiUiState,
    onComposerChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onRetry: () -> Unit,
    onDismissError: () -> Unit,
    onNewChat: () -> Unit,
    onRenameConversation: (String, String) -> Unit,
    onSelectModel: (profileId: String, modelId: String) -> Unit,
    onRefreshModels: (profileId: String) -> Unit = {},
    onNotifyCopied: () -> Unit,
    onStageAttachments: (List<AttachmentSource>) -> Unit = {},
    onRemoveStagedAttachment: (String) -> Unit = {},
    onRetryStagedAttachment: (String) -> Unit = {},
    onDismissAttachmentNotice: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()
    var showModelSheet by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showAttachmentSheet by remember { mutableStateOf(false) }
    var activePreviewData by remember { mutableStateOf<AttachmentPreviewData?>(null) }

    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            val sources = uris.map { uri -> AndroidSafAttachmentSourceFactory.fromUri(context, uri) }
            onStageAttachments(sources)
        }
    }

    val activeConversation = uiState.activeConversation
    val messages = activeConversation?.messages.orEmpty()
    val isGenerating = uiState.generationState is GenerationState.Submitting ||
        uiState.generationState is GenerationState.Streaming
    val showDevDiagnostics = uiState.isFeatureAvailable(DeveloperFeature.DEV_DIAGNOSTIC_UI)
    val showMockErrorTriggers = uiState.isFeatureAvailable(DeveloperFeature.MOCK_ERROR_TRIGGERS)
    val isModelRestricted = uiState.isActiveModelRestrictedByDeveloperMode

    val displayConversationTitle = uiState.featurePolicy.sanitizeConversationTitleForDisplay(
        activeConversation?.title ?: stringResource(R.string.app_name),
    )
    val activeModelDisplayName = if (isModelRestricted) {
        stringResource(R.string.chat_dev_model_unavailable_title)
    } else {
        uiState.selectedModel?.displayName ?: uiState.selectedModelId
    }
    val activeProviderDisplayName = if (isModelRestricted) {
        stringResource(R.string.chat_choose_model_action)
    } else {
        uiState.selectedProfile?.displayName ?: "Provider"
    }

    LaunchedEffect(messages.size, (uiState.generationState as? GenerationState.Streaming)?.partialText?.length) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        // Compact, aligned Conversation Header
        ChatTopHeader(
            conversationTitle = displayConversationTitle,
            activeModelName = activeModelDisplayName,
            activeProviderName = activeProviderDisplayName,
            isMockActive = showDevDiagnostics && uiState.selectedProfile?.isDevelopmentMock == true,
            isModelRestricted = isModelRestricted,
            canRename = activeConversation != null,
            onOpenModelSelector = { showModelSheet = true },
            onRenameClick = { showRenameDialog = true },
            onNewChatClick = onNewChat,
        )

        // Subtle Developer Mode indicator whenever Development Mock is active
        AnimatedVisibility(visible = showDevDiagnostics && uiState.selectedProfile?.isDevelopmentMock == true) {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("dev_mock_banner"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = TrayiSpacing.lg, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TrayiIcon(
                        icon = TrayiIcons.DevMock,
                        contentDescription = null,
                        size = TrayiIconSize.Compact,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                    Text(
                        text = stringResource(R.string.chat_dev_mock_banner),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
            }
        }

        // Safe recovery prompt when Developer Mode was turned OFF while a dev-only model was active
        AnimatedVisibility(visible = isModelRestricted) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("dev_model_unavailable_banner"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = TrayiSpacing.lg, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TrayiIcon(
                        icon = TrayiIcons.Warning,
                        contentDescription = null,
                        size = TrayiIconSize.Small,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.chat_dev_model_unavailable_title),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Text(
                            text = stringResource(R.string.chat_dev_model_unavailable_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                    OutlinedButton(
                        onClick = { showModelSheet = true },
                        modifier = Modifier.testTag("choose_model_from_banner_button"),
                    ) {
                        Text(stringResource(R.string.chat_choose_model_action))
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

        // Scrollable Message Area
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            if (messages.isEmpty()) {
                ChatEmptyState(
                    showErrorTriggerPrompts = showMockErrorTriggers,
                    onPromptChipClick = { prompt ->
                        onComposerChange(prompt)
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 640.dp),
                )
            } else {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = TrayiSpacing.lg, vertical = TrayiSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 760.dp)
                        .testTag("chat_message_list"),
                ) {
                    items(messages, key = { it.id }) { message ->
                        MessageRow(
                            message = message,
                            showDevDiagnostics = showDevDiagnostics,
                            onCopyMessage = {
                                clipboard.setText(AnnotatedString(message.content))
                                onNotifyCopied()
                            },
                            onCopyCode = { code ->
                                clipboard.setText(AnnotatedString(code))
                                onNotifyCopied()
                            },
                            onPreviewAttachment = { att ->
                                activePreviewData = AttachmentPreviewData(
                                    fileName = att.fileName,
                                    mimeType = att.mimeType,
                                    category = att.category,
                                    sizeBytes = att.sizeBytes,
                                    imagePath = att.previewFilePath ?: att.managedFilePath.takeIf {
                                        att.category.equals("IMAGE", ignoreCase = true)
                                    },
                                    extractedText = att.extractedText,
                                    truncationNote = att.truncationNote,
                                    pageCount = att.pageCount,
                                    durationMs = att.durationMs,
                                    deliverySummary = att.deliverySummary,
                                    isAvailable = att.isManagedFileAvailable,
                                )
                            },
                        )
                    }
                }
            }
        }

        // Recoverable Error Banner with manual Retry
        val failedState = uiState.generationState as? GenerationState.Failed
        AnimatedVisibility(visible = failedState != null) {
            if (failedState != null) {
                ErrorRecoveryBanner(
                    title = failedState.error.title,
                    message = failedState.error.userMessage,
                    diagnosticCode = failedState.error.safeDiagnosticCode,
                    canRetry = failedState.retryablePrompt != null,
                    onRetry = onRetry,
                    onDismiss = onDismissError,
                )
            }
        }

        // Streaming / Cancelled Status Strip (avoids duplicate preparing indicator)
        val hasInlineAssistantPreparing = messages.any {
            it.role == MessageRole.ASSISTANT &&
                it.status == MessageStatus.STREAMING &&
                it.content.isBlank()
        }
        when (uiState.generationState) {
            is GenerationState.Submitting -> {
                if (!hasInlineAssistantPreparing) {
                    GenerationStatusStrip(
                        label = stringResource(R.string.chat_state_submitting),
                        showSpinner = true,
                    )
                }
            }
            is GenerationState.Streaming -> {
                if (!hasInlineAssistantPreparing) {
                    GenerationStatusStrip(
                        label = stringResource(R.string.chat_state_streaming),
                        showSpinner = true,
                    )
                }
            }
            is GenerationState.Cancelled -> {
                GenerationStatusStrip(
                    label = stringResource(R.string.chat_state_cancelled),
                    showSpinner = false,
                )
            }
            else -> Unit
        }

        // Staged Attachments Strip + Privacy & Notice Banners
        StagedAttachmentStrip(
            attachments = uiState.stagedAttachments,
            attachmentNotice = uiState.attachmentNotice,
            activeProfile = uiState.selectedProfile,
            compatibilityProvider = { att -> uiState.compatibilityFor(att) },
            onRemove = onRemoveStagedAttachment,
            onRetry = onRetryStagedAttachment,
            onDismissNotice = onDismissAttachmentNotice,
            onPreview = { att ->
                val compat = uiState.compatibilityFor(att)
                activePreviewData = AttachmentPreviewData(
                    fileName = att.fileName,
                    mimeType = att.mimeType,
                    category = att.category.name,
                    sizeBytes = att.sizeBytes,
                    imagePath = att.previewFilePath ?: att.managedFilePath.takeIf {
                        att.category.name == "IMAGE"
                    },
                    extractedText = att.extractedText,
                    truncationNote = att.truncationNote,
                    pageCount = att.pageCount,
                    durationMs = att.durationMs,
                    deliverySummary = compat.statusLabel,
                    isAvailable = att.managedFilePath != null || !att.extractedText.isNullOrBlank(),
                )
            },
        )

        // Anchored Multiline Composer
        ChatComposer(
            text = uiState.composerText,
            placeholderText = if (isModelRestricted) {
                stringResource(R.string.chat_composer_select_model_placeholder)
            } else {
                stringResource(R.string.chat_composer_placeholder, activeModelDisplayName)
            },
            isGenerating = isGenerating,
            showSend = uiState.shouldShowSendButton,
            canSend = uiState.canSendComposer,
            onTextChange = onComposerChange,
            onAttachClick = { showAttachmentSheet = true },
            onSend = onSend,
            onStop = onStop,
        )
    }

    if (showAttachmentSheet) {
        AttachmentPickerSheet(
            onSelectPreset = { preset ->
                showAttachmentSheet = false
                documentPickerLauncher.launch(preset.mimeFilters)
            },
            onDismiss = { showAttachmentSheet = false },
        )
    }

    activePreviewData?.let { preview ->
        AttachmentPreviewDialog(
            data = preview,
            onCopyExtractedText = { text ->
                clipboard.setText(AnnotatedString(text))
                onNotifyCopied()
            },
            onDismiss = { activePreviewData = null },
        )
    }

    if (showModelSheet) {
        ProviderModelPickerSheet(
            profiles = uiState.providerProfiles,
            allModels = uiState.availableModels,
            activeProviderProfileId = uiState.selectedProviderProfileId,
            activeModelId = uiState.selectedModelId,
            initialBrowsedProfileId = uiState.selectedProviderProfileId,
            refreshingModelsProfileId = uiState.refreshingModelsProfileId,
            modelRefreshErrors = uiState.modelRefreshErrors,
            onSelectModel = { profileId, modelId ->
                onSelectModel(profileId, modelId)
                showModelSheet = false
            },
            onRefreshModels = onRefreshModels,
            onDismiss = { showModelSheet = false },
        )
    }

    if (showRenameDialog && activeConversation != null) {
        RenameConversationDialog(
            initialTitle = activeConversation.title,
            onConfirm = { newTitle ->
                onRenameConversation(activeConversation.id, newTitle)
                showRenameDialog = false
            },
            onDismiss = { showRenameDialog = false },
        )
    }
}

@Composable
private fun ChatTopHeader(
    conversationTitle: String,
    activeModelName: String,
    activeProviderName: String,
    isMockActive: Boolean,
    isModelRestricted: Boolean,
    canRename: Boolean,
    onOpenModelSelector: () -> Unit,
    onRenameClick: () -> Unit,
    onNewChatClick: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = conversationTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (canRename) {
                        IconButton(
                            onClick = onRenameClick,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("rename_conversation_button"),
                        ) {
                            TrayiIcon(
                                icon = TrayiIcons.Edit,
                                contentDescription = stringResource(R.string.chat_edit_title),
                                size = TrayiIconSize.Small,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onNewChatClick,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("new_chat_button"),
                ) {
                    TrayiIcon(
                        icon = TrayiIcons.NewChat,
                        contentDescription = stringResource(R.string.chat_new_conversation),
                        size = TrayiIconSize.Default,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            // Compact Model & Provider Selector Pill
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
                modifier = Modifier
                    .padding(end = 10.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(onClick = onOpenModelSelector)
                    .testTag("model_selector_chip"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    isModelRestricted -> MaterialTheme.colorScheme.error
                                    isMockActive -> MaterialTheme.colorScheme.tertiary
                                    else -> MaterialTheme.colorScheme.primary
                                },
                            ),
                    )
                    Text(
                        text = "$activeModelName · $activeProviderName",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    TrayiIcon(
                        icon = TrayiIcons.Dropdown,
                        contentDescription = stringResource(R.string.chat_select_model),
                        size = TrayiIconSize.Compact,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageRow(
    message: ChatMessage,
    showDevDiagnostics: Boolean,
    onCopyMessage: () -> Unit,
    onCopyCode: (String) -> Unit,
    onPreviewAttachment: (MessagePart.AttachmentRef) -> Unit = {},
) {
    val trayiColors = LocalTrayiColors.current
    val isUser = message.role == MessageRole.USER
    val isMockMessage = message.isMockResponse ||
        DeveloperFeaturePolicy.isMockModelId(message.modelId.orEmpty())
    val attachments = remember(message.parts) {
        message.parts.filterIsInstance<MessagePart.AttachmentRef>()
    }

    if (isUser) {
        val youPrefix = stringResource(R.string.chat_role_you)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            Surface(
                shape = RoundedCornerShape(topStart = 18.dp, topEnd = 6.dp, bottomStart = 18.dp, bottomEnd = 18.dp),
                color = trayiColors.userBubble,
                border = BorderStroke(1.dp, trayiColors.userBubbleBorder.copy(alpha = 0.55f)),
                modifier = Modifier
                    .widthIn(max = 520.dp)
                    .semantics {
                        contentDescription = "$youPrefix: ${message.content}"
                    },
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (attachments.isNotEmpty()) {
                        MessageAttachmentList(
                            messageId = message.id,
                            attachments = attachments,
                            onClickAttachment = onPreviewAttachment,
                        )
                    }
                    if (message.content.isNotBlank()) {
                        Text(
                            text = message.content,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            if (message.status == MessageStatus.FAILED) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        ),
                )
                val modelHeaderLabel = if (!showDevDiagnostics && isMockMessage) {
                    "Assistant"
                } else {
                    message.modelId ?: "Assistant"
                }
                Text(
                    text = modelHeaderLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (message.isMockResponse && showDevDiagnostics) {
                    TrayiStatusBadge(
                        label = stringResource(R.string.chat_dev_mock_badge),
                        tone = TrayiBadgeTone.WARNING,
                        modifier = Modifier.testTag("chat_dev_mock_badge"),
                    )
                }
                if (message.status == MessageStatus.CANCELLED) {
                    TrayiStatusBadge(
                        label = "Stopped",
                        tone = TrayiBadgeTone.NEUTRAL,
                    )
                }
                if (message.status == MessageStatus.FAILED) {
                    TrayiStatusBadge(
                        label = "Incomplete",
                        tone = TrayiBadgeTone.ERROR,
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            if (message.content.isBlank() && message.status == MessageStatus.STREAMING) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .padding(vertical = 4.dp)
                        .testTag("assistant_preparing_indicator"),
                ) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(R.string.chat_state_submitting),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                MarkdownMessageContent(
                    markdown = message.content,
                    onCopyCode = onCopyCode,
                )
            }

            val showFooter = (message.content.isNotBlank() && message.status != MessageStatus.STREAMING) ||
                message.usage != null
            if (showFooter) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    message.usage?.let { usage ->
                        val prefix = if (usage.isEstimated) "Est. tokens" else "Tokens"
                        Text(
                            text = "$prefix: ${usage.totalTokens ?: "—"} (${usage.promptTokens ?: "—"} in / ${usage.completionTokens ?: "—"} out)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                        )
                    } ?: Spacer(Modifier.width(1.dp))

                    if (message.content.isNotBlank() && message.status != MessageStatus.STREAMING) {
                        IconButton(
                            onClick = onCopyMessage,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("copy_message_${message.id}"),
                        ) {
                            TrayiIcon(
                                icon = TrayiIcons.Copy,
                                contentDescription = stringResource(R.string.chat_copy_message),
                                size = TrayiIconSize.Small,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ErrorRecoveryBanner(
    title: String,
    message: String,
    diagnosticCode: String,
    canRetry: Boolean,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = TrayiSpacing.lg, vertical = TrayiSpacing.sm)
            .testTag("error_recovery_banner"),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TrayiIcon(
                    icon = TrayiIcons.Error,
                    contentDescription = null,
                    size = TrayiIconSize.Medium,
                    tint = MaterialTheme.colorScheme.error,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Text(
                        text = diagnosticCode,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.75f),
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(Modifier.height(10.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (canRetry) {
                    Button(
                        onClick = onRetry,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                        modifier = Modifier.testTag("retry_response_button"),
                    ) {
                        TrayiIcon(
                            icon = TrayiIcons.Refresh,
                            contentDescription = null,
                            size = TrayiIconSize.Compact,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.chat_retry_response))
                    }
                }
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("dismiss_error_button"),
                ) {
                    Text(stringResource(R.string.chat_dismiss_error))
                }
            }
        }
    }
}

@Composable
private fun GenerationStatusStrip(
    label: String,
    showSpinner: Boolean,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 6.dp)
            .testTag("generation_status_strip"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showSpinner) {
            CircularProgressIndicator(
                strokeWidth = 2.dp,
                modifier = Modifier.size(14.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ChatComposer(
    text: String,
    placeholderText: String,
    isGenerating: Boolean,
    showSend: Boolean,
    canSend: Boolean,
    onTextChange: (String) -> Unit,
    onAttachClick: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    var isFocused by remember { mutableStateOf(false) }
    var hasWrappedLines by remember { mutableStateOf(false) }
    val showTrailingAction = isGenerating || showSend
    val isMultiline = text.contains('\n') || (text.isNotEmpty() && hasWrappedLines)

    val borderColor by animateColorAsState(
        targetValue = if (isFocused) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
        } else {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
        },
        animationSpec = tween(durationMillis = 150),
        label = "composer_border_color",
    )

    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(width = 1.dp, color = borderColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 760.dp)
                        .testTag("chat_composer_container"),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalAlignment = if (isMultiline) {
                            Alignment.Bottom
                        } else {
                            Alignment.CenterVertically
                        },
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        IconButton(
                            onClick = onAttachClick,
                            enabled = !isGenerating,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("attach_file_button"),
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = if (isGenerating) {
                                    MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.55f)
                                } else {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                },
                                modifier = Modifier.size(38.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    TrayiIcon(
                                        icon = TrayiIcons.Add,
                                        contentDescription = stringResource(R.string.chat_attach_file),
                                        size = 22.dp,
                                        tint = if (isGenerating) {
                                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        },
                                    )
                                }
                            }
                        }

                        BasicTextField(
                            value = text,
                            onValueChange = onTextChange,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            minLines = 1,
                            maxLines = 5,
                            onTextLayout = { result ->
                                hasWrappedLines = result.lineCount > 1
                            },
                            modifier = Modifier
                                .weight(1f)
                                .onFocusChanged { isFocused = it.isFocused }
                                .testTag("chat_composer_input"),
                            decorationBox = { innerTextField ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = 48.dp)
                                        .padding(
                                            start = 4.dp,
                                            end = if (showTrailingAction) 4.dp else 14.dp,
                                            top = 10.dp,
                                            bottom = 10.dp,
                                        ),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    if (text.isEmpty()) {
                                        Text(
                                            text = placeholderText,
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    innerTextField()
                                }
                            },
                        )

                        AnimatedVisibility(
                            visible = showTrailingAction,
                            enter = fadeIn(tween(150)) +
                                scaleIn(initialScale = 0.8f, animationSpec = tween(150)) +
                                expandHorizontally(expandFrom = Alignment.End, animationSpec = tween(150)),
                            exit = fadeOut(tween(120)) +
                                scaleOut(targetScale = 0.8f, animationSpec = tween(120)) +
                                shrinkHorizontally(shrinkTowards = Alignment.End, animationSpec = tween(120)),
                        ) {
                            AnimatedContent(
                                targetState = isGenerating,
                                transitionSpec = {
                                    (fadeIn(tween(140)) + scaleIn(initialScale = 0.85f, animationSpec = tween(140)))
                                        .togetherWith(
                                            fadeOut(tween(110)) + scaleOut(targetScale = 0.85f, animationSpec = tween(110)),
                                        )
                                },
                                label = "composer_trailing_action",
                            ) { generating ->
                                if (generating) {
                                    IconButton(
                                        onClick = onStop,
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("stop_generation_button"),
                                    ) {
                                        Surface(
                                            shape = CircleShape,
                                            color = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(38.dp),
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                TrayiIcon(
                                                    icon = TrayiIcons.Stop,
                                                    contentDescription = stringResource(R.string.chat_stop_generation),
                                                    size = TrayiIconSize.Medium,
                                                    tint = MaterialTheme.colorScheme.onError,
                                                )
                                            }
                                        }
                                    }
                                } else {
                                    val sendContainerColor by animateColorAsState(
                                        targetValue = if (canSend) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerHigh
                                        },
                                        animationSpec = tween(120),
                                        label = "send_button_bg",
                                    )
                                    val sendIconTint by animateColorAsState(
                                        targetValue = if (canSend) {
                                            MaterialTheme.colorScheme.onPrimary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                                        },
                                        animationSpec = tween(120),
                                        label = "send_button_tint",
                                    )
                                    IconButton(
                                        onClick = onSend,
                                        enabled = canSend,
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("send_message_button"),
                                    ) {
                                        Surface(
                                            shape = CircleShape,
                                            color = sendContainerColor,
                                            modifier = Modifier.size(38.dp),
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                TrayiIcon(
                                                    icon = TrayiIcons.Send,
                                                    contentDescription = stringResource(R.string.chat_send_message),
                                                    size = TrayiIconSize.Medium,
                                                    tint = sendIconTint,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatEmptyState(
    showErrorTriggerPrompts: Boolean,
    onPromptChipClick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val suggestions = remember(showErrorTriggerPrompts) {
        buildList {
            add("Show a Kotlin code example for Trayi")
            add("Explain Trayi's privacy and BYOK security model")
            if (showErrorTriggerPrompts) {
                add("/error rate_limit")
            }
        }
    }
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        TrayiLotusEmblem(containerSize = 72.dp, iconSize = 52.dp)
        Spacer(Modifier.height(18.dp))
        Text(
            text = stringResource(R.string.chat_empty_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.chat_empty_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(22.dp))
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            suggestions.forEachIndexed { idx, prompt ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { onPromptChipClick(prompt) }
                        .testTag("starter_prompt_$idx"),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        TrayiIcon(
                            icon = if (idx == 0) TrayiIcons.Code else TrayiIcons.Lock,
                            contentDescription = null,
                            size = TrayiIconSize.Small,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = prompt,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun RenameConversationDialog(
    initialTitle: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var titleText by remember(initialTitle) { mutableStateOf(initialTitle) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_rename_dialog_title)) },
        text = {
            OutlinedTextField(
                value = titleText,
                onValueChange = { titleText = it },
                label = { Text(stringResource(R.string.chat_rename_label)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("rename_title_input"),
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(titleText) },
                enabled = titleText.isNotBlank(),
                modifier = Modifier.testTag("confirm_rename_button"),
            ) {
                Text(stringResource(R.string.chat_save_action))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.chat_cancel_action))
            }
        },
    )
}
