package com.onlinesimpletools.trayi.attachments

import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.ai.contracts.ModelCapabilities
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.core.security.EndpointValidator
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import okio.ByteString.Companion.toByteString

sealed interface ResolvedAttachmentPayload {
    val fileName: String
    val deliverySummary: String

    data class TextBlock(
        override val fileName: String,
        val formattedText: String,
        override val deliverySummary: String,
    ) : ResolvedAttachmentPayload

    data class NativeImage(
        override val fileName: String,
        val mimeType: String,
        val base64Data: String,
        val captionText: String?,
        override val deliverySummary: String,
    ) : ResolvedAttachmentPayload

    data class NativePdf(
        override val fileName: String,
        val base64Data: String,
        val fallbackText: String?,
        override val deliverySummary: String,
    ) : ResolvedAttachmentPayload

    data class NativeAudio(
        override val fileName: String,
        val mimeType: String,
        val openAiAudioFormat: String?, // "wav" or "mp3"
        val base64Data: String,
        override val deliverySummary: String,
    ) : ResolvedAttachmentPayload

    data class NativeVideo(
        override val fileName: String,
        val mimeType: String,
        val base64Data: String,
        override val deliverySummary: String,
    ) : ResolvedAttachmentPayload

    data class KeyframeImages(
        override val fileName: String,
        val metadataText: String,
        val images: List<NativeImage>,
        override val deliverySummary: String,
    ) : ResolvedAttachmentPayload

    data class HistoricalUnavailableMarker(
        override val fileName: String,
        val markerText: String,
        override val deliverySummary: String,
    ) : ResolvedAttachmentPayload
}

data class ResolvedMessagePayload(
    val message: ChatMessage,
    val userText: String,
    val attachments: List<ResolvedAttachmentPayload>,
) {
    val hasBinaryPayloads: Boolean
        get() = attachments.any {
            it is ResolvedAttachmentPayload.NativeImage ||
                it is ResolvedAttachmentPayload.NativePdf ||
                it is ResolvedAttachmentPayload.NativeAudio ||
                it is ResolvedAttachmentPayload.NativeVideo ||
                it is ResolvedAttachmentPayload.KeyframeImages
        }
}

/**
 * Resolves [MessagePart.AttachmentRef] entries against the active [ProviderType] and [ModelInfo]
 * capabilities into provider-ready multimodal or extracted-text payloads.
 *
 * Guarantees:
 * - Never silently drops an attachment.
 * - Throws [ProviderError.UnsupportedCapability] with actionable guidance when the selected model
 *   or provider cannot safely inspect an attachment.
 * - Frames extracted file text clearly as untrusted user-attached file content.
 * - Enforces total extracted character and binary payload size caps.
 */
object AttachmentCapabilityResolver {

    /**
     * Resolves all messages in a conversation turn for outbound provider serialization.
     * Current-turn (last user message) unsupported attachments fail fast; older historical
     * attachments whose managed binary was removed degrade transparently to a clear note.
     */
    fun resolveConversationMessages(
        messages: List<ChatMessage>,
        providerType: ProviderType,
        model: ModelInfo,
        limits: AttachmentLimits = AttachmentLimits(),
    ): List<ResolvedMessagePayload> {
        val lastUserIndex = messages.indexOfLast { it.role == com.onlinesimpletools.trayi.ai.contracts.MessageRole.USER }
        val effectiveCaps = effectiveCapabilities(providerType, model)
        var remainingTextBudget = limits.maxTotalExtractedCharsPerMessage

        return messages.mapIndexed { index, msg ->
            val attachmentParts = msg.parts.filterIsInstance<MessagePart.AttachmentRef>()
            if (attachmentParts.isEmpty()) {
                ResolvedMessagePayload(
                    message = msg,
                    userText = msg.content,
                    attachments = emptyList(),
                )
            } else {
                val isHistoricalTurn = index != lastUserIndex
                val resolvedList = mutableListOf<ResolvedAttachmentPayload>()
                for (att in attachmentParts) {
                    val resolved = resolveSingleAttachment(
                        attachment = att,
                        providerType = providerType,
                        model = model,
                        capabilities = effectiveCaps,
                        limits = limits,
                        isHistoricalTurn = isHistoricalTurn,
                        remainingTextBudget = remainingTextBudget,
                    )
                    if (resolved is ResolvedAttachmentPayload.TextBlock) {
                        remainingTextBudget = (remainingTextBudget - resolved.formattedText.length).coerceAtLeast(0)
                    }
                    resolvedList += resolved
                }
                ResolvedMessagePayload(
                    message = msg,
                    userText = msg.content,
                    attachments = resolvedList,
                )
            }
        }
    }

    /**
     * Pre-send compatibility preview for a staged composer attachment against the selected model.
     */
    fun assessStagedAttachmentForModel(
        attachment: ComposerAttachment,
        providerType: ProviderType,
        model: ModelInfo?,
        limits: AttachmentLimits = AttachmentLimits(),
    ): AttachmentModelCompatibility {
        if (attachment.state == AttachmentProcessingState.PROCESSING) {
            return AttachmentModelCompatibility(
                deliveryMode = AttachmentDeliveryMode.EXTRACTED_TEXT,
                isSupported = true,
                statusLabel = "Processing…",
            )
        }
        if (attachment.state == AttachmentProcessingState.FAILED) {
            return AttachmentModelCompatibility(
                deliveryMode = AttachmentDeliveryMode.UNSUPPORTED_FOR_MODEL,
                isSupported = false,
                statusLabel = "Error",
                warningOrBlockReason = attachment.errorMessage ?: "Attachment failed processing.",
            )
        }

        if (providerType == ProviderType.DEVELOPMENT_MOCK) {
            return AttachmentModelCompatibility(
                deliveryMode = AttachmentDeliveryMode.EXTRACTED_TEXT,
                isSupported = true,
                statusLabel = "Mock Inspection",
                warningOrBlockReason = "Development Mock simulates local inspection without calling a live AI model.",
            )
        }

        val caps = if (model != null) {
            effectiveCapabilities(providerType, model)
        } else {
            ModelCapabilities()
        }

        return when (attachment.category) {
            AttachmentCategory.DOCUMENT,
            AttachmentCategory.SPREADSHEET,
            AttachmentCategory.PRESENTATION,
            AttachmentCategory.DATA,
            AttachmentCategory.CODE,
            AttachmentCategory.TEXT,
            -> if (!attachment.extractedText.isNullOrBlank()) {
                AttachmentModelCompatibility(
                    deliveryMode = AttachmentDeliveryMode.EXTRACTED_TEXT,
                    isSupported = true,
                    statusLabel = "Extracted Text",
                )
            } else {
                AttachmentModelCompatibility(
                    deliveryMode = AttachmentDeliveryMode.UNSUPPORTED_FOR_MODEL,
                    isSupported = false,
                    statusLabel = "Unreadable",
                    warningOrBlockReason = "No text could be extracted from '${attachment.fileName}'.",
                )
            }

            AttachmentCategory.IMAGE -> if (caps.supportsVision) {
                AttachmentModelCompatibility(
                    deliveryMode = AttachmentDeliveryMode.NATIVE_IMAGE,
                    isSupported = true,
                    statusLabel = "Native Vision",
                )
            } else {
                AttachmentModelCompatibility(
                    deliveryMode = AttachmentDeliveryMode.UNSUPPORTED_FOR_MODEL,
                    isSupported = false,
                    statusLabel = "Vision Required",
                    warningOrBlockReason = "${model?.displayName ?: "Selected model"} does not support image inputs. Switch to a vision-capable model (e.g., GPT-4o, Claude Sonnet, Gemini, or an Ollama vision model).",
                )
            }

            AttachmentCategory.PDF -> {
                val withinNativePdfSize = attachment.sizeBytes <= limits.maxNativePdfBytes
                val canNativePdf = caps.supportsPdfInput && withinNativePdfSize &&
                    providerSupportsNativePdfTransport(providerType)
                when {
                    canNativePdf -> AttachmentModelCompatibility(
                        deliveryMode = AttachmentDeliveryMode.NATIVE_PDF,
                        isSupported = true,
                        statusLabel = "Native PDF",
                    )
                    !attachment.extractedText.isNullOrBlank() -> AttachmentModelCompatibility(
                        deliveryMode = AttachmentDeliveryMode.EXTRACTED_TEXT,
                        isSupported = true,
                        statusLabel = "Extracted Text",
                    )
                    attachment.derivedImagePaths.isNotEmpty() && caps.supportsVision -> AttachmentModelCompatibility(
                        deliveryMode = AttachmentDeliveryMode.KEYFRAME_IMAGES,
                        isSupported = true,
                        statusLabel = "Rendered Pages",
                    )
                    else -> AttachmentModelCompatibility(
                        deliveryMode = AttachmentDeliveryMode.UNSUPPORTED_FOR_MODEL,
                        isSupported = false,
                        statusLabel = "PDF Unsupported",
                        warningOrBlockReason = "'${attachment.fileName}' has no selectable text layer and ${model?.displayName ?: "the selected model"} cannot accept native PDF or vision page renders. Switch to OpenAI, Claude, or Gemini.",
                    )
                }
            }

            AttachmentCategory.AUDIO -> {
                val withinMediaSize = attachment.sizeBytes <= limits.maxNativeMediaBytes
                val canNativeAudio = caps.supportsAudioInput && withinMediaSize &&
                    providerSupportsAudioMime(providerType, attachment.mimeType)
                if (canNativeAudio) {
                    AttachmentModelCompatibility(
                        deliveryMode = AttachmentDeliveryMode.NATIVE_AUDIO,
                        isSupported = true,
                        statusLabel = "Native Audio",
                    )
                } else {
                    val reason = if (!withinMediaSize) {
                        "'${attachment.fileName}' exceeds the ${formatByteSize(limits.maxNativeMediaBytes)} direct audio upload limit."
                    } else {
                        "${model?.displayName ?: "The selected model"} on ${providerType.displayName} does not support direct audio analysis for ${attachment.mimeType}. Switch to a Gemini multimodal model (or an OpenAI audio model for WAV/MP3)."
                    }
                    AttachmentModelCompatibility(
                        deliveryMode = AttachmentDeliveryMode.UNSUPPORTED_FOR_MODEL,
                        isSupported = false,
                        statusLabel = "Audio Unsupported",
                        warningOrBlockReason = reason,
                    )
                }
            }

            AttachmentCategory.VIDEO -> {
                val withinMediaSize = attachment.sizeBytes <= limits.maxNativeMediaBytes
                val canNativeVideo = caps.supportsVideoInput && withinMediaSize &&
                    providerType == ProviderType.GEMINI
                when {
                    canNativeVideo -> AttachmentModelCompatibility(
                        deliveryMode = AttachmentDeliveryMode.NATIVE_VIDEO,
                        isSupported = true,
                        statusLabel = "Native Video",
                    )
                    attachment.derivedImagePaths.isNotEmpty() && caps.supportsVision -> AttachmentModelCompatibility(
                        deliveryMode = AttachmentDeliveryMode.KEYFRAME_IMAGES,
                        isSupported = true,
                        statusLabel = "Video Frames",
                        warningOrBlockReason = "Sending ${attachment.derivedImagePaths.size} sampled visual keyframes + metadata (no audio track) to vision model.",
                    )
                    else -> AttachmentModelCompatibility(
                        deliveryMode = AttachmentDeliveryMode.UNSUPPORTED_FOR_MODEL,
                        isSupported = false,
                        statusLabel = "Video Unsupported",
                        warningOrBlockReason = "${model?.displayName ?: "The selected model"} on ${providerType.displayName} cannot analyze video directly. Use Google Gemini for native video, or a vision model when visual keyframes are available.",
                    )
                }
            }

            AttachmentCategory.UNSUPPORTED -> AttachmentModelCompatibility(
                deliveryMode = AttachmentDeliveryMode.UNSUPPORTED_FOR_MODEL,
                isSupported = false,
                statusLabel = "Unsupported",
                warningOrBlockReason = "'${attachment.fileName}' is not a supported format.",
            )
        }
    }

    /**
     * Computes conservative effective model capabilities from explicit [ModelInfo.capabilities].
     */
    fun effectiveCapabilities(providerType: ProviderType, model: ModelInfo): ModelCapabilities {
        val base = model.capabilities
        if (providerType == ProviderType.OPENAI_COMPATIBLE) {
            // Conservative for generic third-party OpenAI-compatible gateways unless explicitly flagged
            return base
        }
        return base
    }

    fun providerSupportsNativePdfTransport(providerType: ProviderType): Boolean = when (providerType) {
        ProviderType.OPENAI,
        ProviderType.ANTHROPIC,
        ProviderType.GEMINI,
        ProviderType.OPENROUTER,
        -> true
        ProviderType.OLLAMA,
        ProviderType.OPENAI_COMPATIBLE,
        ProviderType.DEVELOPMENT_MOCK,
        -> false
    }

    fun providerSupportsAudioMime(providerType: ProviderType, mimeType: String): Boolean {
        val normalized = mimeType.lowercase(Locale.US)
        return when (providerType) {
            ProviderType.GEMINI -> normalized in setOf(
                "audio/mpeg", "audio/mp3", "audio/wav", "audio/x-wav",
                "audio/mp4", "audio/m4a", "audio/aac", "audio/ogg", "audio/flac", "audio/webm",
            )
            ProviderType.OPENAI, ProviderType.OPENROUTER -> openAiAudioFormat(normalized) != null
            else -> false
        }
    }

    fun openAiAudioFormat(mimeType: String): String? = when (mimeType.lowercase(Locale.US)) {
        "audio/wav", "audio/x-wav" -> "wav"
        "audio/mpeg", "audio/mp3" -> "mp3"
        else -> null
    }

    /**
     * Formats extracted text from an attached file with clear untrusted-content delimiters.
     */
    fun formatAttachedTextBlock(
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        extractedText: String,
        truncationNote: String? = null,
        maxChars: Int = Int.MAX_VALUE,
    ): String {
        val safeName = EndpointValidator.redactSecretsInText(fileName)
        val trimmedBody = if (extractedText.length > maxChars) {
            extractedText.take(maxChars.coerceAtLeast(256)) +
                "\n[... truncated to fit combined attachment text budget ...]"
        } else {
            extractedText
        }
        return buildString {
            append("[Attached file: ").append(safeName)
            append(" | Type: ").append(mimeType)
            append(" | Size: ").append(formatByteSize(sizeBytes)).append("]\n")
            if (!truncationNote.isNullOrBlank()) {
                append("Note: ").append(truncationNote).append('\n')
            }
            append(trimmedBody)
            append("\n[End of attached file: ").append(safeName).append("]")
        }
    }

    private fun resolveSingleAttachment(
        attachment: MessagePart.AttachmentRef,
        providerType: ProviderType,
        model: ModelInfo,
        capabilities: ModelCapabilities,
        limits: AttachmentLimits,
        isHistoricalTurn: Boolean,
        remainingTextBudget: Int,
    ): ResolvedAttachmentPayload {
        val category = inferCategory(attachment)
        val managedFile = attachment.managedFilePath?.let { File(it) }?.takeIf { it.exists() && it.isFile && it.length() > 0L }

        if (providerType == ProviderType.DEVELOPMENT_MOCK) {
            val previewSnippet = attachment.extractedText?.take(800)
                ?: "Binary ${category.displayLabel} file (${attachment.mimeType}, ${formatByteSize(attachment.sizeBytes)})"
            return ResolvedAttachmentPayload.TextBlock(
                fileName = attachment.fileName,
                formattedText = formatAttachedTextBlock(
                    fileName = attachment.fileName,
                    mimeType = attachment.mimeType,
                    sizeBytes = attachment.sizeBytes,
                    extractedText = previewSnippet,
                    truncationNote = attachment.truncationNote,
                ),
                deliverySummary = "Mock local inspection",
            )
        }

        // 1. Text-extractable documents, spreadsheets, presentations, code, data, plain text
        if (category in setOf(
                AttachmentCategory.DOCUMENT,
                AttachmentCategory.SPREADSHEET,
                AttachmentCategory.PRESENTATION,
                AttachmentCategory.DATA,
                AttachmentCategory.CODE,
                AttachmentCategory.TEXT,
            )
        ) {
            val text = attachment.extractedText
            if (!text.isNullOrBlank()) {
                val budget = remainingTextBudget.coerceAtLeast(1024)
                return ResolvedAttachmentPayload.TextBlock(
                    fileName = attachment.fileName,
                    formattedText = formatAttachedTextBlock(
                        fileName = attachment.fileName,
                        mimeType = attachment.mimeType,
                        sizeBytes = attachment.sizeBytes,
                        extractedText = text,
                        truncationNote = attachment.truncationNote,
                        maxChars = budget,
                    ),
                    deliverySummary = "Extracted text (${formatByteSize(attachment.sizeBytes)})",
                )
            }
            if (isHistoricalTurn) {
                return ResolvedAttachmentPayload.HistoricalUnavailableMarker(
                    fileName = attachment.fileName,
                    markerText = "[Earlier attached file '${attachment.fileName}' (${attachment.mimeType}) is no longer cached locally.]",
                    deliverySummary = "Unavailable historical attachment",
                )
            }
            throw ProviderError.UnsupportedCapability(
                "attachment '${attachment.fileName}' (${attachment.mimeType}) because no readable content was extracted",
            )
        }

        // 2. Images -> require vision-capable model
        if (category == AttachmentCategory.IMAGE) {
            if (!capabilities.supportsVision) {
                if (isHistoricalTurn) {
                    return ResolvedAttachmentPayload.HistoricalUnavailableMarker(
                        fileName = attachment.fileName,
                        markerText = "[Earlier attached image '${attachment.fileName}' was omitted because the currently selected model (${model.displayName}) does not support vision inputs.]",
                        deliverySummary = "Omitted (model lacks vision)",
                    )
                }
                throw ProviderError.UnsupportedCapability(
                    "image attachments on ${model.displayName} (${providerType.displayName}). Switch to a vision-capable model",
                )
            }
            if (managedFile == null) {
                if (isHistoricalTurn) {
                    return ResolvedAttachmentPayload.HistoricalUnavailableMarker(
                        fileName = attachment.fileName,
                        markerText = "[Earlier attached image '${attachment.fileName}' is no longer stored on device.]",
                        deliverySummary = "Original file removed",
                    )
                }
                throw ProviderError.UnsupportedCapability(
                    "image attachment '${attachment.fileName}' because its local file is unavailable",
                )
            }
            if (managedFile.length() > limits.maxNativeImageBytes) {
                throw ProviderError.UnsupportedCapability(
                    "image '${attachment.fileName}' (${formatByteSize(managedFile.length())}) exceeding the ${formatByteSize(limits.maxNativeImageBytes)} image payload limit",
                )
            }
            val b64 = encodeFileBase64(managedFile)
            return ResolvedAttachmentPayload.NativeImage(
                fileName = attachment.fileName,
                mimeType = normalizeImageMime(attachment.mimeType),
                base64Data = b64,
                captionText = "Attached image: ${attachment.fileName} (${attachment.mimeType}, ${formatByteSize(managedFile.length())})",
                deliverySummary = "Native vision (${attachment.mimeType})",
            )
        }

        // 3. PDF -> Native PDF if supported & within limit, else extracted text, else scanned page renders for vision
        if (category == AttachmentCategory.PDF) {
            val canNativePdf = capabilities.supportsPdfInput &&
                providerSupportsNativePdfTransport(providerType) &&
                managedFile != null &&
                managedFile.length() <= limits.maxNativePdfBytes

            if (canNativePdf) {
                val b64 = encodeFileBase64(managedFile)
                return ResolvedAttachmentPayload.NativePdf(
                    fileName = attachment.fileName,
                    base64Data = b64,
                    fallbackText = attachment.extractedText,
                    deliverySummary = "Native PDF (${attachment.pageCount?.let { "$it pages" } ?: formatByteSize(managedFile.length())})",
                )
            }

            if (!attachment.extractedText.isNullOrBlank()) {
                val budget = remainingTextBudget.coerceAtLeast(1024)
                return ResolvedAttachmentPayload.TextBlock(
                    fileName = attachment.fileName,
                    formattedText = formatAttachedTextBlock(
                        fileName = attachment.fileName,
                        mimeType = attachment.mimeType,
                        sizeBytes = attachment.sizeBytes,
                        extractedText = attachment.extractedText,
                        truncationNote = attachment.truncationNote,
                        maxChars = budget,
                    ),
                    deliverySummary = "Extracted PDF text (${attachment.pageCount?.let { "$it pages" } ?: formatByteSize(attachment.sizeBytes)})",
                )
            }

            val renderedPages = loadDerivedImages(attachment, limits.maxPdfPagesToRasterize, limits.maxNativeImageBytes)
            if (capabilities.supportsVision && renderedPages.isNotEmpty()) {
                val meta = "[Attached scanned PDF: ${attachment.fileName} | Rendered ${renderedPages.size} page(s) as images for visual analysis]"
                return ResolvedAttachmentPayload.KeyframeImages(
                    fileName = attachment.fileName,
                    metadataText = meta,
                    images = renderedPages,
                    deliverySummary = "Scanned PDF rendered as ${renderedPages.size} page image(s)",
                )
            }

            if (isHistoricalTurn) {
                return ResolvedAttachmentPayload.HistoricalUnavailableMarker(
                    fileName = attachment.fileName,
                    markerText = "[Earlier attached PDF '${attachment.fileName}' could not be resent to ${model.displayName}.]",
                    deliverySummary = "Historical PDF omitted",
                )
            }
            throw ProviderError.UnsupportedCapability(
                "scanned or binary PDF '${attachment.fileName}' on ${model.displayName}. Switch to a model with native PDF or vision support (such as OpenAI, Claude, or Gemini)",
            )
        }

        // 4. Audio -> Native audio where supported (Gemini, OpenAI audio models)
        if (category == AttachmentCategory.AUDIO) {
            val canNativeAudio = capabilities.supportsAudioInput &&
                providerSupportsAudioMime(providerType, attachment.mimeType) &&
                managedFile != null &&
                managedFile.length() <= limits.maxNativeMediaBytes

            if (canNativeAudio) {
                val b64 = encodeFileBase64(managedFile)
                return ResolvedAttachmentPayload.NativeAudio(
                    fileName = attachment.fileName,
                    mimeType = attachment.mimeType,
                    openAiAudioFormat = openAiAudioFormat(attachment.mimeType),
                    base64Data = b64,
                    deliverySummary = "Native audio (${attachment.mimeType})",
                )
            }
            if (isHistoricalTurn) {
                return ResolvedAttachmentPayload.HistoricalUnavailableMarker(
                    fileName = attachment.fileName,
                    markerText = "[Earlier attached audio '${attachment.fileName}' was omitted because ${model.displayName} does not support direct audio input.]",
                    deliverySummary = "Historical audio omitted",
                )
            }
            throw ProviderError.UnsupportedCapability(
                "audio attachments (${attachment.mimeType}) on ${model.displayName} (${providerType.displayName}). Use Google Gemini for native audio analysis or an OpenAI audio model for WAV/MP3",
            )
        }

        // 5. Video -> Native video on Gemini, else sampled keyframes on vision models
        if (category == AttachmentCategory.VIDEO) {
            val canNativeVideo = capabilities.supportsVideoInput &&
                providerType == ProviderType.GEMINI &&
                managedFile != null &&
                managedFile.length() <= limits.maxNativeMediaBytes

            if (canNativeVideo) {
                val b64 = encodeFileBase64(managedFile)
                return ResolvedAttachmentPayload.NativeVideo(
                    fileName = attachment.fileName,
                    mimeType = attachment.mimeType,
                    base64Data = b64,
                    deliverySummary = "Native video (${attachment.mimeType})",
                )
            }

            val keyframes = loadDerivedImages(attachment, limits.maxVideoKeyframes, limits.maxNativeImageBytes)
            if (capabilities.supportsVision && keyframes.isNotEmpty()) {
                val meta = buildString {
                    append("[Attached video: ").append(attachment.fileName)
                    append(" | Note: The model is receiving ").append(keyframes.size)
                    append(" evenly spaced visual keyframes and container metadata only (no audio track).]\n")
                    if (!attachment.extractedText.isNullOrBlank()) {
                        append(attachment.extractedText).append('\n')
                    }
                }
                return ResolvedAttachmentPayload.KeyframeImages(
                    fileName = attachment.fileName,
                    metadataText = meta.trim(),
                    images = keyframes,
                    deliverySummary = "${keyframes.size} sampled video frame(s)",
                )
            }

            if (isHistoricalTurn) {
                return ResolvedAttachmentPayload.HistoricalUnavailableMarker(
                    fileName = attachment.fileName,
                    markerText = "[Earlier attached video '${attachment.fileName}' was omitted because ${model.displayName} cannot inspect video or sampled frames.]",
                    deliverySummary = "Historical video omitted",
                )
            }
            throw ProviderError.UnsupportedCapability(
                "video attachments (${attachment.mimeType}) on ${model.displayName} (${providerType.displayName}). Use Google Gemini for native video analysis or a vision-capable model for sampled video frames",
            )
        }

        if (isHistoricalTurn) {
            return ResolvedAttachmentPayload.HistoricalUnavailableMarker(
                fileName = attachment.fileName,
                markerText = "[Earlier attachment '${attachment.fileName}' (${attachment.mimeType}) is unsupported on ${model.displayName}.]",
                deliverySummary = "Unsupported",
            )
        }
        throw ProviderError.UnsupportedCapability(
            "attachment '${attachment.fileName}' (${attachment.mimeType}) on ${providerType.displayName}",
        )
    }

    private fun inferCategory(attachment: MessagePart.AttachmentRef): AttachmentCategory {
        val explicit = AttachmentCategory.fromName(attachment.category)
        if (explicit != AttachmentCategory.UNSUPPORTED) return explicit
        val mime = attachment.mimeType.lowercase(Locale.US)
        return when {
            mime == "image/svg+xml" -> AttachmentCategory.DOCUMENT
            mime.startsWith("image/") -> AttachmentCategory.IMAGE
            mime == "application/pdf" -> AttachmentCategory.PDF
            mime.startsWith("audio/") -> AttachmentCategory.AUDIO
            mime.startsWith("video/") -> AttachmentCategory.VIDEO
            mime == "text/csv" || mime == "text/tab-separated-values" ||
                mime.contains("spreadsheet") || mime == "application/vnd.ms-excel" -> AttachmentCategory.SPREADSHEET
            mime.contains("presentation") || mime == "application/vnd.ms-powerpoint" -> AttachmentCategory.PRESENTATION
            mime == "application/json" || mime == "application/x-ndjson" -> AttachmentCategory.DATA
            mime.startsWith("text/") || mime.contains("word") || mime.contains("rtf") ||
                mime.contains("opendocument") || mime.contains("epub") || mime.contains("xml") -> AttachmentCategory.DOCUMENT
            else -> AttachmentCategory.UNSUPPORTED
        }
    }

    private fun loadDerivedImages(
        attachment: MessagePart.AttachmentRef,
        maxImages: Int,
        maxSingleImageBytes: Long,
    ): List<ResolvedAttachmentPayload.NativeImage> {
        return attachment.derivedImagePaths
            .take(maxImages)
            .mapIndexedNotNull { idx, path ->
                val f = File(path)
                if (!f.exists() || !f.isFile || f.length() <= 0L || f.length() > maxSingleImageBytes) {
                    null
                } else {
                    ResolvedAttachmentPayload.NativeImage(
                        fileName = "${attachment.fileName}#frame${idx + 1}",
                        mimeType = "image/jpeg",
                        base64Data = encodeFileBase64(f),
                        captionText = "Sampled image ${idx + 1} from ${attachment.fileName}",
                        deliverySummary = "Derived frame ${idx + 1}",
                    )
                }
            }
    }

    private fun normalizeImageMime(mime: String): String {
        val lower = mime.lowercase(Locale.US)
        return if (lower in setOf("image/jpeg", "image/png", "image/webp", "image/gif")) lower else "image/jpeg"
    }

    private fun encodeFileBase64(file: File): String {
        val bytes = FileInputStream(file).use { it.readBytes() }
        return bytes.toByteString().base64()
    }
}
