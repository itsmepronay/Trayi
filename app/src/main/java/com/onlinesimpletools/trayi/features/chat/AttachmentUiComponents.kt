package com.onlinesimpletools.trayi.features.chat

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.onlinesimpletools.R
import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.attachments.AttachmentCategory
import com.onlinesimpletools.trayi.attachments.AttachmentFilterPreset
import com.onlinesimpletools.trayi.attachments.AttachmentModelCompatibility
import com.onlinesimpletools.trayi.attachments.AttachmentProcessingState
import com.onlinesimpletools.trayi.attachments.ComposerAttachment
import com.onlinesimpletools.trayi.attachments.formatByteSize
import com.onlinesimpletools.trayi.attachments.formatDurationMs
import com.onlinesimpletools.ui.icons.TrayiIcon
import com.onlinesimpletools.ui.icons.TrayiIconResource
import com.onlinesimpletools.ui.icons.TrayiIconSize
import com.onlinesimpletools.ui.icons.TrayiIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AttachmentPickerSheet(
    onSelectPreset: (AttachmentFilterPreset) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.testTag("attachment_picker_sheet"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.chat_attach_sheet_title),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.chat_attach_sheet_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))

            AttachmentFilterPreset.entries.forEach { preset ->
                val icon = iconForPreset(preset)
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { onSelectPreset(preset) }
                        .testTag("attachment_preset_${preset.name.lowercase()}"),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(40.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                TrayiIcon(
                                    icon = icon,
                                    contentDescription = null,
                                    size = TrayiIconSize.Medium,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = preset.label,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = preset.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun StagedAttachmentStrip(
    attachments: List<ComposerAttachment>,
    attachmentNotice: String?,
    activeProfile: ProviderProfile?,
    compatibilityProvider: (ComposerAttachment) -> AttachmentModelCompatibility,
    onRemove: (String) -> Unit,
    onRetry: (String) -> Unit,
    onDismissNotice: () -> Unit,
    onPreview: (ComposerAttachment) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        AnimatedVisibility(visible = !attachmentNotice.isNullOrBlank()) {
            if (!attachmentNotice.isNullOrBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("attachment_notice_banner"),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TrayiIcon(
                            icon = TrayiIcons.Warning,
                            contentDescription = null,
                            size = TrayiIconSize.Compact,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Text(
                            text = attachmentNotice,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = onDismissNotice,
                            modifier = Modifier.testTag("dismiss_attachment_notice_button"),
                        ) {
                            TrayiIcon(
                                icon = TrayiIcons.Close,
                                contentDescription = stringResource(R.string.chat_dismiss_error),
                                size = TrayiIconSize.Small,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }
            }
        }

        if (attachments.isNotEmpty()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Concise privacy & transfer boundary reminder for staged files
            if (activeProfile != null && !activeProfile.isDevelopmentMock) {
                val privacyNote = if (activeProfile.providerType == ProviderType.OLLAMA) {
                    stringResource(R.string.chat_attach_local_privacy_note)
                } else {
                    stringResource(R.string.chat_attach_cloud_privacy_note, activeProfile.displayName)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                        .testTag("attachment_privacy_note"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TrayiIcon(
                        icon = TrayiIcons.Shield,
                        contentDescription = null,
                        size = TrayiIconSize.Compact,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = privacyNote,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("staged_attachment_strip"),
            ) {
                items(attachments, key = { it.id }) { attachment ->
                    val compat = compatibilityProvider(attachment)
                    StagedAttachmentCard(
                        attachment = attachment,
                        compatibility = compat,
                        onRemove = { onRemove(attachment.id) },
                        onRetry = { onRetry(attachment.id) },
                        onClick = { onPreview(attachment) },
                    )
                }
            }
        }
    }
}

@Composable
private fun StagedAttachmentCard(
    attachment: ComposerAttachment,
    compatibility: AttachmentModelCompatibility,
    onRemove: () -> Unit,
    onRetry: () -> Unit,
    onClick: () -> Unit,
) {
    val isError = attachment.state == AttachmentProcessingState.FAILED || !compatibility.isSupported
    val borderColor = if (isError) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.65f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val containerColor = if (isError) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .widthIn(min = 210.dp, max = 276.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = attachment.state == AttachmentProcessingState.READY, onClick = onClick)
            .testTag("staged_attachment_${attachment.id}"),
    ) {
        Column(
            modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AttachmentThumbnailBox(
                    previewPath = attachment.previewFilePath,
                    category = attachment.category.name,
                    isProcessing = attachment.state == AttachmentProcessingState.PROCESSING,
                    sizeDp = 42,
                )

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = attachment.fileName,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val metaParts = buildList {
                        if (attachment.sizeBytes > 0L) add(formatByteSize(attachment.sizeBytes))
                        attachment.pageCount?.let { add("${it}p") }
                        attachment.durationMs?.let { add(formatDurationMs(it)) }
                    }
                    if (metaParts.isNotEmpty()) {
                        Text(
                            text = metaParts.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(2.dp))
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (isError) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MaterialTheme.colorScheme.primaryContainer
                        },
                    ) {
                        Text(
                            text = compatibility.statusLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isError) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            },
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (attachment.state == AttachmentProcessingState.FAILED && attachment.sourceRef != null) {
                    IconButton(
                        onClick = onRetry,
                        modifier = Modifier.testTag("retry_attachment_${attachment.id}"),
                    ) {
                        TrayiIcon(
                            icon = TrayiIcons.Refresh,
                            contentDescription = stringResource(R.string.chat_attach_retry),
                            size = TrayiIconSize.Small,
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                IconButton(
                    onClick = onRemove,
                    modifier = Modifier.testTag("remove_attachment_${attachment.id}"),
                ) {
                    TrayiIcon(
                        icon = TrayiIcons.Close,
                        contentDescription = stringResource(R.string.chat_attach_remove),
                        size = TrayiIconSize.Small,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            val detailLine = attachment.errorMessage
                ?: compatibility.warningOrBlockReason
                ?: attachment.warningMessage
                ?: attachment.truncationNote
            if (!detailLine.isNullOrBlank()) {
                Text(
                    text = detailLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = 6.dp),
                )
            }
        }
    }
}

@Composable
fun MessageAttachmentList(
    messageId: String,
    attachments: List<MessagePart.AttachmentRef>,
    onClickAttachment: (MessagePart.AttachmentRef) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (attachments.isEmpty()) return
    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("message_attachments_$messageId"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        attachments.forEach { att ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onClickAttachment(att) }
                    .testTag("message_attachment_${att.id}"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AttachmentThumbnailBox(
                        previewPath = att.previewFilePath ?: att.managedFilePath.takeIf {
                            att.category.equals(AttachmentCategory.IMAGE.name, ignoreCase = true)
                        },
                        category = att.category,
                        isProcessing = false,
                        sizeDp = 38,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = att.fileName,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val meta = buildList {
                            if (att.sizeBytes > 0L) add(formatByteSize(att.sizeBytes))
                            att.pageCount?.let { add("$it pages") }
                            att.durationMs?.let { add(formatDurationMs(it)) }
                            att.deliverySummary?.takeIf { it.isNotBlank() }?.let { add(it) }
                        }
                        if (meta.isNotEmpty()) {
                            Text(
                                text = meta.joinToString(" · "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (att.isTruncated) {
                            Text(
                                text = att.truncationNote ?: "Content truncated to fit limits",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else if (!att.isManagedFileAvailable && att.extractedText.isNullOrBlank()) {
                            Text(
                                text = stringResource(R.string.chat_attach_unavailable),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

data class AttachmentPreviewData(
    val fileName: String,
    val mimeType: String,
    val category: String,
    val sizeBytes: Long,
    val imagePath: String?,
    val extractedText: String?,
    val truncationNote: String?,
    val pageCount: Int?,
    val durationMs: Long?,
    val deliverySummary: String?,
    val isAvailable: Boolean,
)

@Composable
fun AttachmentPreviewDialog(
    data: AttachmentPreviewData,
    onCopyExtractedText: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val previewBitmap by rememberDecodedImageBitmap(data.imagePath)

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("attachment_preview_dialog"),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = data.fileName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = buildList {
                    add(data.mimeType)
                    if (data.sizeBytes > 0L) add(formatByteSize(data.sizeBytes))
                    data.pageCount?.let { add("$it pages") }
                    data.durationMs?.let { add(formatDurationMs(it)) }
                }.joinToString(" · ")
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (!data.deliverySummary.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Text(
                            text = "Delivery: ${data.deliverySummary}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }

                if (!data.truncationNote.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                    ) {
                        Text(
                            text = data.truncationNote,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                }

                if (previewBitmap != null) {
                    Image(
                        bitmap = previewBitmap!!,
                        contentDescription = data.fileName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                    )
                }

                if (!data.extractedText.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = data.extractedText.take(6_000),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                } else if (previewBitmap == null) {
                    Text(
                        text = if (data.isAvailable) {
                            "Binary attachment stored locally in Trayi's app-private workspace."
                        } else {
                            stringResource(R.string.chat_attach_unavailable)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!data.extractedText.isNullOrBlank()) {
                    TextButton(
                        onClick = { onCopyExtractedText(data.extractedText) },
                        modifier = Modifier.testTag("copy_extracted_text_button"),
                    ) {
                        Text(stringResource(R.string.chat_attach_copy_extracted))
                    }
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("close_attachment_preview_button"),
                ) {
                    Text(stringResource(R.string.chat_attach_preview_close))
                }
            }
        },
    )
}

@Composable
private fun AttachmentThumbnailBox(
    previewPath: String?,
    category: String,
    isProcessing: Boolean,
    sizeDp: Int,
) {
    val bitmap by rememberDecodedImageBitmap(previewPath)

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.size(sizeDp.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.fillMaxSize(),
        ) {
            when {
                isProcessing -> CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(18.dp),
                )
                bitmap != null -> Image(
                    bitmap = bitmap!!,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                else -> TrayiIcon(
                    icon = TrayiIcons.forAttachmentCategory(category),
                    contentDescription = null,
                    size = TrayiIconSize.Medium,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun rememberDecodedImageBitmap(path: String?): androidx.compose.runtime.State<ImageBitmap?> {
    val state = remember(path) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(path) {
        if (path.isNullOrBlank()) {
            state.value = null
            return@LaunchedEffect
        }
        state.value = withContext(Dispatchers.IO) {
            runCatching {
                val f = File(path)
                if (!f.exists() || !f.isFile || f.length() <= 0L) return@runCatching null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
                var sample = 1
                while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > 512) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeFile(f.absolutePath, opts)?.asImageBitmap()
            }.getOrNull()
        }
    }
    return state
}

private fun iconForPreset(preset: AttachmentFilterPreset): TrayiIconResource = when (preset) {
    AttachmentFilterPreset.ALL -> TrayiIcons.AttachFile
    AttachmentFilterPreset.IMAGES -> TrayiIcons.Image
    AttachmentFilterPreset.DOCUMENTS -> TrayiIcons.Document
    AttachmentFilterPreset.SPREADSHEETS -> TrayiIcons.Spreadsheet
    AttachmentFilterPreset.PRESENTATIONS -> TrayiIcons.Presentation
    AttachmentFilterPreset.CODE_TEXT -> TrayiIcons.Code
    AttachmentFilterPreset.AUDIO_VIDEO -> TrayiIcons.VideoFile
}
