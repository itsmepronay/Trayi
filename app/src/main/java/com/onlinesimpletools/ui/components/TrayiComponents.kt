package com.onlinesimpletools.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.onlinesimpletools.R
import com.onlinesimpletools.ui.icons.TrayiIcon
import com.onlinesimpletools.ui.icons.TrayiIconResource
import com.onlinesimpletools.ui.icons.TrayiIconSize
import com.onlinesimpletools.ui.theme.LocalTrayiColors

/**
 * Consistent layout spacing tokens across Trayi screens.
 */
object TrayiSpacing {
    val xs: Dp = 4.dp
    val sm: Dp = 8.dp
    val md: Dp = 12.dp
    val lg: Dp = 16.dp
    val xl: Dp = 24.dp
}

enum class TrayiBadgeTone {
    NEUTRAL,
    ACCENT,
    SUCCESS,
    WARNING,
    ERROR,
}

/**
 * Trayi's signature lotus emblem derived from the monochrome launcher vector, framed in a subtle
 * translucent teal halo.
 */
@Composable
fun TrayiLotusEmblem(
    modifier: Modifier = Modifier,
    containerSize: Dp = 64.dp,
    iconSize: Dp = 46.dp,
) {
    val primary = MaterialTheme.colorScheme.primary
    val containerTint = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    Box(
        modifier = modifier
            .size(containerSize)
            .clip(CircleShape)
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        containerTint,
                        primary.copy(alpha = 0.08f),
                    ),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(id = R.drawable.ic_launcher_monochrome),
            contentDescription = null,
            tint = primary,
            modifier = Modifier.size(iconSize),
        )
    }
}

/**
 * Shared screen-level header providing consistent title/subtitle hierarchy and optional trailing actions.
 */
@Composable
fun TrayiPageHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailingAction: @Composable (() -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailingAction != null) {
            Spacer(Modifier.width(TrayiSpacing.md))
            trailingAction()
        }
    }
}

/**
 * Clean section header row for lists and grouped settings.
 */
@Composable
fun TrayiSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable (RowScope.() -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (trailing != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TrayiSpacing.xs),
                content = trailing,
            )
        }
    }
}

/**
 * Sentence-case status pill using semantic surface tones and optional leading dot or icon.
 */
@Composable
fun TrayiStatusBadge(
    label: String,
    tone: TrayiBadgeTone,
    modifier: Modifier = Modifier,
    showDot: Boolean = false,
    icon: TrayiIconResource? = null,
) {
    val trayiColors = LocalTrayiColors.current
    val (containerColor, contentColor) = when (tone) {
        TrayiBadgeTone.NEUTRAL -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
        TrayiBadgeTone.ACCENT -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f) to MaterialTheme.colorScheme.onPrimaryContainer
        TrayiBadgeTone.SUCCESS -> trayiColors.successContainer to trayiColors.success
        TrayiBadgeTone.WARNING -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.85f) to MaterialTheme.colorScheme.onTertiaryContainer
        TrayiBadgeTone.ERROR -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (icon != null) {
                TrayiIcon(
                    icon = icon,
                    contentDescription = null,
                    size = 13.dp,
                    tint = contentColor,
                )
            } else if (showDot) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(contentColor),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Tonal surface container that relies on subtle elevation contrast by default and adds an explicit
 * border only when selected or highlighted.
 */
@Composable
fun TrayiSurfaceCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    borderColor: Color? = null,
    contentPadding: Dp = TrayiSpacing.lg,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = borderColor?.let { BorderStroke(1.dp, it) },
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            verticalArrangement = Arrangement.spacedBy(TrayiSpacing.md),
            content = content,
        )
    }
}

/**
 * Reusable empty-state block supporting either Trayi's Lotus emblem or a standard Material Symbol.
 */
@Composable
fun TrayiEmptyState(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    useLotusEmblem: Boolean = false,
    icon: TrayiIconResource? = null,
    action: @Composable (() -> Unit)? = null,
) {
    Column(
        modifier = modifier.padding(horizontal = TrayiSpacing.xl, vertical = TrayiSpacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (useLotusEmblem) {
            TrayiLotusEmblem()
            Spacer(Modifier.height(TrayiSpacing.lg))
        } else if (icon != null) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(56.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    TrayiIcon(
                        icon = icon,
                        contentDescription = null,
                        size = TrayiIconSize.Large,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(TrayiSpacing.md))
        }

        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (action != null) {
            Spacer(Modifier.height(TrayiSpacing.lg))
            action()
        }
    }
}

/**
 * Standardized confirmation dialog for irreversible or destructive actions.
 */
@Composable
fun TrayiDestructiveDialog(
    title: String,
    message: String,
    confirmLabel: String,
    confirmTag: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = if (confirmTag.isNotBlank()) Modifier.testTag(confirmTag) else Modifier,
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.chat_cancel_action))
            }
        },
    )
}
