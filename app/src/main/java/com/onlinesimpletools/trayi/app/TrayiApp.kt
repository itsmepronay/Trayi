package com.onlinesimpletools.trayi.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.onlinesimpletools.ui.icons.TrayiIcon
import com.onlinesimpletools.ui.icons.TrayiIconResource
import com.onlinesimpletools.ui.icons.TrayiIconSize
import com.onlinesimpletools.ui.icons.TrayiIcons
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.onlinesimpletools.R
import com.onlinesimpletools.trayi.features.chat.ChatScreen
import com.onlinesimpletools.trayi.features.conversations.ConversationsScreen
import com.onlinesimpletools.trayi.features.providers.ModelsProvidersScreen
import com.onlinesimpletools.trayi.features.settings.SettingsScreen

object TrayiRoutes {
    const val CHAT = "chat"
    const val CONVERSATIONS = "conversations"
    const val MODELS = "models"
    const val SETTINGS = "settings"
}

private data class TrayiNavItem(
    val route: String,
    val labelRes: Int,
    val selectedIcon: TrayiIconResource,
    val unselectedIcon: TrayiIconResource,
    val testTag: String,
)

private val trayiNavItems = listOf(
    TrayiNavItem(
        route = TrayiRoutes.CHAT,
        labelRes = R.string.nav_chat,
        selectedIcon = TrayiIcons.ChatSelected,
        unselectedIcon = TrayiIcons.Chat,
        testTag = "nav_item_chat",
    ),
    TrayiNavItem(
        route = TrayiRoutes.CONVERSATIONS,
        labelRes = R.string.nav_conversations,
        selectedIcon = TrayiIcons.ConversationsSelected,
        unselectedIcon = TrayiIcons.Conversations,
        testTag = "nav_item_conversations",
    ),
    TrayiNavItem(
        route = TrayiRoutes.MODELS,
        labelRes = R.string.nav_models,
        selectedIcon = TrayiIcons.ModelsSelected,
        unselectedIcon = TrayiIcons.Models,
        testTag = "nav_item_models",
    ),
    TrayiNavItem(
        route = TrayiRoutes.SETTINGS,
        labelRes = R.string.nav_settings,
        selectedIcon = TrayiIcons.SettingsSelected,
        unselectedIcon = TrayiIcons.Settings,
        testTag = "nav_item_settings",
    ),
)

@Composable
fun TrayiApp(
    viewModel: TrayiViewModel,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: TrayiRoutes.CHAT

    LaunchedEffect(uiState.snackbarMessage) {
        val message = uiState.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.consumeSnackbar()
    }

    fun navigateTo(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    @Suppress("UnusedBoxWithConstraintsScope")
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = {
                SnackbarHost(hostState = snackbarHostState) { data ->
                    Snackbar(
                        snackbarData = data,
                        shape = RoundedCornerShape(12.dp),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        actionColor = MaterialTheme.colorScheme.primary,
                    )
                }
            },
            bottomBar = {
                if (!useNavigationRail) {
                    TrayiBottomNavigationBar(
                        currentRoute = currentRoute,
                        onNavigate = ::navigateTo,
                    )
                }
            },
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding),
            ) {
                if (useNavigationRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        windowInsets = WindowInsets(0),
                        modifier = Modifier
                            .fillMaxHeight()
                            .padding(vertical = 8.dp)
                            .testTag("side_navigation_rail"),
                    ) {
                        trayiNavItems.forEach { item ->
                            val selected = currentRoute == item.route
                            val label = stringResource(item.labelRes)
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTo(item.route) },
                                icon = {
                                    TrayiIcon(
                                        icon = if (selected) item.selectedIcon else item.unselectedIcon,
                                        contentDescription = label,
                                    )
                                },
                                label = { Text(label) },
                                modifier = Modifier.testTag(item.testTag),
                            )
                        }
                    }
                }

                NavHost(
                    navController = navController,
                    startDestination = TrayiRoutes.CHAT,
                    modifier = Modifier.weight(1f),
                ) {
                    composable(TrayiRoutes.CHAT) {
                        ChatScreen(
                            uiState = uiState,
                            onComposerChange = viewModel::onComposerTextChanged,
                            onSend = { viewModel.sendMessage() },
                            onStop = viewModel::stopGeneration,
                            onRetry = viewModel::retryLastFailedGeneration,
                            onDismissError = viewModel::dismissError,
                            onNewChat = viewModel::startNewConversation,
                            onRenameConversation = viewModel::renameConversation,
                            onSelectModel = viewModel::selectModel,
                            onRefreshModels = viewModel::refreshProviderModels,
                            onNotifyCopied = { viewModel.showMessage("Copied to clipboard") },
                            onStageAttachments = viewModel::stageAttachmentSources,
                            onRemoveStagedAttachment = viewModel::removeStagedAttachment,
                            onRetryStagedAttachment = viewModel::retryStagedAttachment,
                            onDismissAttachmentNotice = viewModel::dismissAttachmentNotice,
                        )
                    }
                    composable(TrayiRoutes.CONVERSATIONS) {
                        ConversationsScreen(
                            uiState = uiState,
                            onSearchQueryChange = viewModel::onSearchQueryChanged,
                            onSelectConversation = { id ->
                                viewModel.selectConversation(id)
                                navigateTo(TrayiRoutes.CHAT)
                            },
                            onNewConversation = {
                                viewModel.startNewConversation()
                                navigateTo(TrayiRoutes.CHAT)
                            },
                            onRenameConversation = viewModel::renameConversation,
                            onDeleteConversation = viewModel::deleteConversation,
                        )
                    }
                    composable(TrayiRoutes.MODELS) {
                        ModelsProvidersScreen(
                            uiState = uiState,
                            onSelectProvider = { profileId ->
                                viewModel.selectProvider(profileId)
                                val name = uiState.providerProfiles.firstOrNull { it.id == profileId }?.displayName ?: "provider"
                                viewModel.showMessage("Switched active provider to $name")
                            },
                            onSelectModel = { profileId, modelId ->
                                viewModel.selectModel(profileId, modelId)
                                viewModel.showMessage("Switched model to $modelId")
                            },
                            onTestConnection = viewModel::testProviderConnection,
                            onRefreshModels = viewModel::refreshProviderModels,
                            onSaveProfile = viewModel::saveProviderProfile,
                            onDeleteKey = viewModel::deleteStoredCredential,
                            onDeleteProfile = viewModel::deleteProviderProfile,
                        )
                    }
                    composable(TrayiRoutes.SETTINGS) {
                        SettingsScreen(
                            uiState = uiState,
                            onThemeChange = viewModel::setThemePreference,
                            onDeveloperModeChange = viewModel::setDeveloperModeEnabled,
                            onRequestExportSecretFreeJson = { onReady ->
                                viewModel.exportConversationsSecretFreeJson(onReady)
                            },
                            onNotifyExported = {
                                viewModel.showMessage("Secret-free JSON export copied to clipboard")
                            },
                            onDeleteAllConversations = viewModel::deleteAllLocalConversations,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TrayiBottomNavigationBar(
    currentRoute: String,
    onNavigate: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier
            .fillMaxWidth()
            .testTag("bottom_navigation_bar"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(NavigationBarDefaults.windowInsets),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min)
                        .defaultMinSize(minHeight = 80.dp)
                        .selectableGroup(),
                    verticalAlignment = Alignment.Top,
                ) {
                    trayiNavItems.forEach { item ->
                        val selected = currentRoute == item.route
                        val label = stringResource(item.labelRes)
                        TrayiBottomNavItem(
                            item = item,
                            label = label,
                            selected = selected,
                            onClick = { onNavigate(item.route) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag(item.testTag),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TrayiBottomNavItem(
    item: TrayiNavItem,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val fontScale = LocalDensity.current.fontScale
    val allowMultiLine = fontScale > 1.15f
    val labelStyle = MaterialTheme.typography.labelMedium.copy(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.sp,
    )

    val indicatorColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            Color.Transparent
        },
        label = "nav_indicator_color",
    )
    val iconColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        label = "nav_icon_color",
    )
    val labelColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.onSurface
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        label = "nav_label_color",
    )

    Column(
        modifier = modifier
            .fillMaxHeight()
            .defaultMinSize(minWidth = 48.dp, minHeight = 80.dp)
            .selectable(
                selected = selected,
                onClick = onClick,
                role = Role.Tab,
                interactionSource = interactionSource,
                indication = null,
            )
            .padding(horizontal = 2.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Top,
    ) {
        Box(
            modifier = Modifier
                .size(width = 64.dp, height = 32.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(indicatorColor)
                .indication(
                    interactionSource = interactionSource,
                    indication = ripple(bounded = true),
                )
                .testTag("nav_pill_${item.route}"),
            contentAlignment = Alignment.Center,
        ) {
            TrayiIcon(
                icon = if (selected) item.selectedIcon else item.unselectedIcon,
                contentDescription = null,
                size = TrayiIconSize.Default,
                tint = iconColor,
                modifier = Modifier.testTag("nav_icon_${item.route}"),
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = label,
            style = labelStyle,
            color = labelColor,
            textAlign = TextAlign.Center,
            maxLines = if (allowMultiLine) 2 else 1,
            softWrap = allowMultiLine,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("nav_label_${item.route}"),
        )
    }
}

