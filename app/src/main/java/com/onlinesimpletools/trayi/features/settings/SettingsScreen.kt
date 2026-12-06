package com.onlinesimpletools.trayi.features.settings

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.onlinesimpletools.R
import com.onlinesimpletools.trayi.app.TrayiUiState
import com.onlinesimpletools.trayi.core.features.DeveloperFeature
import com.onlinesimpletools.ui.icons.TrayiIcon
import com.onlinesimpletools.ui.icons.TrayiIconResource
import com.onlinesimpletools.ui.icons.TrayiIconSize
import com.onlinesimpletools.ui.icons.TrayiIcons
import com.onlinesimpletools.ui.theme.ThemePreference

@Composable
fun SettingsScreen(
    uiState: TrayiUiState,
    onThemeChange: (ThemePreference) -> Unit,
    onDeveloperModeChange: (Boolean) -> Unit,
    onRequestExportSecretFreeJson: ((String) -> Unit) -> Unit,
    onNotifyExported: () -> Unit,
    onDeleteAllConversations: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboardManager.current
    var showDeleteAllDialog by remember { mutableStateOf(false) }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
                .testTag("settings_list"),
        ) {
            item {
                Column {
                    Text(
                        text = stringResource(R.string.settings_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Appearance, local privacy, and storage controls",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Appearance Section
            item {
                SettingsSectionCard(title = stringResource(R.string.settings_appearance_section)) {
                    val options = listOf(
                        ThemePreference.SYSTEM to stringResource(R.string.settings_theme_system),
                        ThemePreference.LIGHT to stringResource(R.string.settings_theme_light),
                        ThemePreference.DARK to stringResource(R.string.settings_theme_dark),
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        options.forEachIndexed { index, (pref, label) ->
                            SegmentedButton(
                                selected = uiState.themePreference == pref,
                                onClick = { onThemeChange(pref) },
                                shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                                modifier = Modifier.testTag("theme_option_${pref.name.lowercase()}"),
                            ) {
                                Text(label)
                            }
                        }
                    }
                }
            }

            // Privacy & Data Boundary Section
            item {
                SettingsSectionCard(title = stringResource(R.string.settings_privacy_section)) {
                    PrivacyBulletRow(
                        icon = TrayiIcons.Lock,
                        title = "Local-first storage · No Trayi account",
                        body = "Conversations and settings stay on your device by default. Android Cloud Auto-Backup and device-to-device data extraction are disabled for sensitive app data.",
                    )
                    PrivacyBulletRow(
                        icon = TrayiIcons.Policy,
                        title = "Provider data processing disclosure",
                        body = "When you send a prompt to a live external AI provider, your messages are transmitted directly to that provider under its privacy policy and terms. Conversations are not private from the selected AI provider.",
                    )
                    PrivacyBulletRow(
                        icon = TrayiIcons.Security,
                        title = "Credential boundary & TLS posture",
                        body = "Raw API keys are never persisted in SQLite, logs, or exports. Remote endpoints require HTTPS, block embedded credentials, and prevent internal-network request leaks.",
                    )
                    PrivacyBulletRow(
                        icon = TrayiIcons.LocalHost,
                        title = "Local inference support",
                        body = "Ollama endpoints connect directly to your LAN or host machine without cloud accounts or mandatory API keys. Prefer HTTPS reverse proxies on untrusted networks.",
                    )
                }
            }

            // Storage & Export Section
            item {
                SettingsSectionCard(title = stringResource(R.string.settings_storage_section)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = stringResource(R.string.settings_export_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.settings_export_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(
                            onClick = {
                                onRequestExportSecretFreeJson { json ->
                                    clipboard.setText(AnnotatedString(json))
                                    onNotifyExported()
                                }
                            },
                            modifier = Modifier.testTag("export_conversations_button"),
                        ) {
                            TrayiIcon(
                                icon = TrayiIcons.Download,
                                contentDescription = null,
                                size = TrayiIconSize.Small,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Copy Secret-Free JSON Export")
                        }

                        Spacer(Modifier.height(4.dp))

                        Text(
                            text = stringResource(R.string.settings_clear_all_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = stringResource(R.string.settings_clear_all_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(
                            onClick = { showDeleteAllDialog = true },
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                            modifier = Modifier.testTag("delete_all_conversations_button"),
                        ) {
                            TrayiIcon(
                                icon = TrayiIcons.DeleteForever,
                                contentDescription = null,
                                size = TrayiIconSize.Small,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.settings_clear_all_title))
                        }
                    }
                }
            }

            // Developer Mode Section
            item {
                SettingsSectionCard(title = stringResource(R.string.settings_developer_section)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TrayiIcon(
                            icon = TrayiIcons.Code,
                            contentDescription = null,
                            size = TrayiIconSize.Medium,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.settings_developer_mode_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.settings_developer_mode_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = uiState.developerModeEnabled,
                            onCheckedChange = onDeveloperModeChange,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = MaterialTheme.colorScheme.primary,
                            ),
                            modifier = Modifier.testTag("developer_mode_switch"),
                        )
                    }
                    if (uiState.isFeatureAvailable(DeveloperFeature.DEV_DIAGNOSTIC_UI)) {
                        Text(
                            text = stringResource(R.string.settings_developer_mode_active_note),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.testTag("developer_mode_active_note"),
                        )
                    }
                }
            }

            // About Section
            item {
                SettingsSectionCard(title = stringResource(R.string.settings_about_section)) {
                    val showDevDiagnostics = uiState.isFeatureAvailable(DeveloperFeature.DEV_DIAGNOSTIC_UI)
                    Text(
                        text = if (showDevDiagnostics) {
                            "Trayi · Developer Diagnostics (Room SQLite & Keystore Vault)"
                        } else {
                            stringResource(R.string.settings_about_title)
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.settings_about_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    if (showDeleteAllDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteAllDialog = false },
            title = { Text(stringResource(R.string.settings_clear_all_dialog_title)) },
            text = { Text(stringResource(R.string.settings_clear_all_dialog_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteAllConversations()
                        showDeleteAllDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier.testTag("confirm_delete_all_button"),
                ) {
                    Text(stringResource(R.string.settings_clear_all_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteAllDialog = false }) {
                    Text(stringResource(R.string.chat_cancel_action))
                }
            },
        )
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            content()
        }
    }
}

@Composable
private fun PrivacyBulletRow(
    icon: TrayiIconResource,
    title: String,
    body: String,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        TrayiIcon(
            icon = icon,
            contentDescription = null,
            size = TrayiIconSize.Medium,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 2.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
