package com.onlinesimpletools.trayi.features.conversations

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.onlinesimpletools.trayi.ai.contracts.Conversation
import com.onlinesimpletools.trayi.app.TrayiUiState
import com.onlinesimpletools.trayi.core.features.DeveloperFeature
import com.onlinesimpletools.trayi.core.features.DeveloperFeaturePolicy
import com.onlinesimpletools.trayi.features.chat.RenameConversationDialog
import com.onlinesimpletools.ui.components.TrayiDestructiveDialog
import com.onlinesimpletools.ui.components.TrayiEmptyState
import com.onlinesimpletools.ui.components.TrayiPageHeader
import com.onlinesimpletools.ui.components.TrayiSpacing
import com.onlinesimpletools.ui.icons.TrayiIcon
import com.onlinesimpletools.ui.icons.TrayiIconSize
import com.onlinesimpletools.ui.icons.TrayiIcons
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ConversationsScreen(
    uiState: TrayiUiState,
    onSearchQueryChange: (String) -> Unit,
    onSelectConversation: (String) -> Unit,
    onNewConversation: () -> Unit,
    onRenameConversation: (String, String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var renameTarget by remember { mutableStateOf<Conversation?>(null) }
    var deleteTarget by remember { mutableStateOf<Conversation?>(null) }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
                .padding(horizontal = TrayiSpacing.lg),
        ) {
            Spacer(Modifier.height(TrayiSpacing.lg))
            TrayiPageHeader(
                title = stringResource(R.string.conversations_title),
                subtitle = "Stored locally on this device · ${uiState.conversations.size} saved",
            )

            Spacer(Modifier.height(TrayiSpacing.md))

            OutlinedTextField(
                value = uiState.searchQuery,
                onValueChange = onSearchQueryChange,
                placeholder = {
                    Text(
                        text = stringResource(R.string.conversations_search_placeholder),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                leadingIcon = {
                    TrayiIcon(
                        icon = TrayiIcons.Search,
                        contentDescription = null,
                        size = TrayiIconSize.Medium,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                trailingIcon = {
                    if (uiState.searchQuery.isNotEmpty()) {
                        IconButton(
                            onClick = { onSearchQueryChange("") },
                            modifier = Modifier.testTag("clear_search_button"),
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
                    .testTag("conversations_search_input"),
            )

            Spacer(Modifier.height(TrayiSpacing.md))

            val displayed = uiState.filteredConversations
            if (displayed.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(bottom = 64.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    TrayiEmptyState(
                        title = if (uiState.searchQuery.isBlank()) {
                            stringResource(R.string.conversations_empty_title)
                        } else {
                            stringResource(R.string.conversations_no_search_results)
                        },
                        subtitle = stringResource(R.string.conversations_empty_subtitle),
                        icon = TrayiIcons.Conversations,
                    )
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("conversations_list"),
                ) {
                    items(displayed, key = { it.id }) { conversation ->
                        ConversationListCard(
                            conversation = conversation,
                            isActive = conversation.id == uiState.activeConversationId,
                            featurePolicy = uiState.featurePolicy,
                            onClick = { onSelectConversation(conversation.id) },
                            onRename = { renameTarget = conversation },
                            onDelete = { deleteTarget = conversation },
                        )
                    }
                }
            }
        }

        ExtendedFloatingActionButton(
            onClick = onNewConversation,
            icon = {
                TrayiIcon(
                    icon = TrayiIcons.NewChat,
                    contentDescription = null,
                    size = TrayiIconSize.Medium,
                )
            },
            text = { Text(stringResource(R.string.chat_new_conversation)) },
            shape = RoundedCornerShape(16.dp),
            elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 3.dp),
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(TrayiSpacing.lg)
                .testTag("conversations_new_chat_fab"),
        )
    }

    renameTarget?.let { target ->
        RenameConversationDialog(
            initialTitle = target.title,
            onConfirm = { newTitle ->
                onRenameConversation(target.id, newTitle)
                renameTarget = null
            },
            onDismiss = { renameTarget = null },
        )
    }

    deleteTarget?.let { target ->
        TrayiDestructiveDialog(
            title = stringResource(R.string.conversations_delete_title),
            message = stringResource(R.string.conversations_delete_message),
            confirmLabel = stringResource(R.string.conversations_delete_action),
            confirmTag = "confirm_delete_conversation_button",
            onConfirm = {
                onDeleteConversation(target.id)
                deleteTarget = null
            },
            onDismiss = { deleteTarget = null },
        )
    }
}

@Composable
private fun ConversationListCard(
    conversation: Conversation,
    isActive: Boolean,
    featurePolicy: DeveloperFeaturePolicy,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val showDevDiagnostics = featurePolicy.isAvailable(DeveloperFeature.DEV_DIAGNOSTIC_UI)
    val displayTitle = featurePolicy.sanitizeConversationTitleForDisplay(conversation.title)
    val isMockModelBadge = DeveloperFeaturePolicy.isMockProfileId(conversation.activeProviderProfileId) ||
        DeveloperFeaturePolicy.isMockModelId(conversation.activeModelId)
    val preview = conversation.messages.lastOrNull()?.content
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        ?: "Empty conversation"
    val formattedTime = remember(conversation.updatedAtEpochMs) {
        SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(conversation.updatedAtEpochMs))
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (isActive) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        border = if (isActive) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f))
        } else {
            null
        },
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .testTag("conversation_card_${conversation.id}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 6.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (isActive) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary),
                        )
                    }
                    Text(
                        text = displayTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (showDevDiagnostics || !isMockModelBadge) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Text(
                                text = conversation.activeModelId,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .widthIn(max = 180.dp)
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                    Text(
                        text = "${conversation.messages.size} msgs · $formattedTime",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.testTag("conversation_menu_${conversation.id}"),
                ) {
                    TrayiIcon(
                        icon = TrayiIcons.MoreVert,
                        contentDescription = stringResource(R.string.conversations_more_actions),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.conversations_rename_action)) },
                        leadingIcon = {
                            TrayiIcon(
                                icon = TrayiIcons.Edit,
                                contentDescription = null,
                                size = TrayiIconSize.Medium,
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = stringResource(R.string.conversations_delete_action),
                                color = MaterialTheme.colorScheme.error,
                            )
                        },
                        leadingIcon = {
                            TrayiIcon(
                                icon = TrayiIcons.Delete,
                                contentDescription = null,
                                size = TrayiIconSize.Medium,
                                tint = MaterialTheme.colorScheme.error,
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}
