package com.onlinesimpletools.trayi.features.settings

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.onlinesimpletools.R
import com.onlinesimpletools.trayi.app.TrayiUiState
import com.onlinesimpletools.trayi.core.features.DeveloperFeature
import com.onlinesimpletools.ui.components.TrayiBadgeTone
import com.onlinesimpletools.ui.components.TrayiDestructiveDialog
import com.onlinesimpletools.ui.components.TrayiLotusEmblem
import com.onlinesimpletools.ui.components.TrayiPageHeader
import com.onlinesimpletools.ui.components.TrayiSectionHeader
import com.onlinesimpletools.ui.components.TrayiSpacing
import com.onlinesimpletools.ui.components.TrayiStatusBadge
import com.onlinesimpletools.ui.components.TrayiSurfaceCard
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
    var expandPrivacyDetails by remember { mutableStateOf(false) }
    val showDevDiagnostics = uiState.isFeatureAvailable(DeveloperFeature.DEV_DIAGNOSTIC_UI)

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            contentPadding = PaddingValues(horizontal = TrayiSpacing.lg, vertical = TrayiSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(TrayiSpacing.lg),
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
                .testTag("settings_list"),
        ) {
            item {
                TrayiPageHeader(
                    title = stringResource(R.string.settings_title),
                    subtitle = "Appearance, local privacy, and storage controls",
                )
            }

            // Appearance Section
            item {
                Column(verticalArrangement = Arrangement.spacedBy(TrayiSpacing.sm)) {
                    TrayiSectionHeader(title = stringResource(R.string.settings_appearance_section))
                    TrayiSurfaceCard {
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
            }

            // Privacy & Data Boundary Section (concise overview + expandable disclosures)
            item {
                Column(verticalArrangement = Arrangement.spacedBy(TrayiSpacing.sm)) {
                    TrayiSectionHeader(
                        title = stringResource(R.string.settings_privacy_section),
                        trailing = {
                            TextButton(
                                onClick = { expandPrivacyDetails = !expandPrivacyDetails },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.testTag("privacy_details_toggle"),
                            ) {
                                Text(if (expandPrivacyDetails) "Show less" else "Details")
                            }
                        },
                    )
                    TrayiSurfaceCard {
                        PrivacyBulletRow(
                            icon = TrayiIcons.Lock,
                            title = "Local-first storage · No Trayi account",
                            body = if (expandPrivacyDetails) {
                                "Conversations and settings stay on your device by default. Android Cloud Auto-Backup and device-to-device data extraction are disabled for sensitive app data."
                            } else {
                                "Conversations stay on-device with cloud auto-backup disabled."
                            },
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                        PrivacyBulletRow(
                            icon = TrayiIcons.Security,
                            title = "Credential boundary & TLS posture",
                            body = if (expandPrivacyDetails) {
                                "Raw API keys are never persisted in SQLite, logs, or exports. Remote endpoints require HTTPS, block embedded credentials, and prevent internal-network request leaks."
                            } else {
                                "API keys remain inside Android Keystore AES-256-GCM; remote endpoints enforce HTTPS."
                            },
                        )
                        AnimatedVisibility(visible = expandPrivacyDetails) {
                            Column(verticalArrangement = Arrangement.spacedBy(TrayiSpacing.md)) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                PrivacyBulletRow(
                                    icon = TrayiIcons.Policy,
                                    title = "Provider data processing disclosure",
                                    body = "When you send a prompt to a live external AI provider, your messages are transmitted directly to that provider under its privacy policy and terms. Conversations are not private from the selected AI provider.",
                                )
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                PrivacyBulletRow(
                                    icon = TrayiIcons.LocalHost,
                                    title = "Local inference support",
                                    body = "Ollama endpoints connect directly to your LAN or host machine without cloud accounts or mandatory API keys. Prefer HTTPS reverse proxies on untrusted networks.",
                                )
                            }
                        }
                    }
                }
            }

            // Storage & Export Section
            item {
                Column(verticalArrangement = Arrangement.spacedBy(TrayiSpacing.sm)) {
                    TrayiSectionHeader(title = stringResource(R.string.settings_storage_section))
                    TrayiSurfaceCard {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                shape = RoundedCornerShape(12.dp),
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
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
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
            }

            // Developer Mode Section
            item {
                Column(verticalArrangement = Arrangement.spacedBy(TrayiSpacing.sm)) {
                    TrayiSectionHeader(
                        title = stringResource(R.string.settings_developer_section),
                        trailing = {
                            if (showDevDiagnostics) {
                                TrayiStatusBadge(
                                    label = "Enabled",
                                    tone = TrayiBadgeTone.WARNING,
                                    showDot = true,
                                )
                            }
                        },
                    )
                    TrayiSurfaceCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onDeveloperModeChange(!uiState.developerModeEnabled) },
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                TrayiIcon(
                                    icon = TrayiIcons.Code,
                                    contentDescription = null,
                                    size = TrayiIconSize.Medium,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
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
                        if (showDevDiagnostics) {
                            Text(
                                text = stringResource(R.string.settings_developer_mode_active_note),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.testTag("developer_mode_active_note"),
                            )
                        }
                    }
                }
            }

            // About Section
            item {
                Column(verticalArrangement = Arrangement.spacedBy(TrayiSpacing.sm)) {
                    TrayiSectionHeader(title = stringResource(R.string.settings_about_section))
                    TrayiSurfaceCard {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            TrayiLotusEmblem(containerSize = 44.dp, iconSize = 32.dp)
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = if (showDevDiagnostics) {
                                        "Trayi · Developer Diagnostics"
                                    } else {
                                        stringResource(R.string.settings_about_title)
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(R.string.app_tagline),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Text(
                            text = stringResource(R.string.settings_about_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            item { Spacer(Modifier.height(TrayiSpacing.lg)) }
        }
    }

    if (showDeleteAllDialog) {
        TrayiDestructiveDialog(
            title = stringResource(R.string.settings_clear_all_dialog_title),
            message = stringResource(R.string.settings_clear_all_dialog_body),
            confirmLabel = stringResource(R.string.settings_clear_all_confirm),
            confirmTag = "confirm_delete_all_button",
            onConfirm = {
                onDeleteAllConversations()
                showDeleteAllDialog = false
            },
            onDismiss = { showDeleteAllDialog = false },
        )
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
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            TrayiIcon(
                icon = icon,
                contentDescription = null,
                size = TrayiIconSize.Small,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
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
