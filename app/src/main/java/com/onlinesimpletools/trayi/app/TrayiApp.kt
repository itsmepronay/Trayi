package com.onlinesimpletools.trayi.app

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.onlinesimpletools.ui.icons.TrayiIcon
import com.onlinesimpletools.ui.icons.TrayiIconResource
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

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useNavigationRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.testTag("bottom_navigation_bar"),
                    ) {
                        trayiNavItems.forEach { item ->
                            val selected = currentRoute == item.route
                            val label = stringResource(item.labelRes)
                            NavigationBarItem(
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
            },
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (useNavigationRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxHeight()
                            .statusBarsPadding()
                            .navigationBarsPadding()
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
