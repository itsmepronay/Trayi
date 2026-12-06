package com.onlinesimpletools.trayi.attachments

import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.core.security.EndpointValidator
import java.io.InputStream
import java.util.Locale

/**
 * Semantic classification for user-attached files after magic-byte and metadata verification.
 */
enum class AttachmentCategory(val displayLabel: String) {
    IMAGE("Image"),
    PDF("PDF"),
    DOCUMENT("Document"),
    SPREADSHEET("Spreadsheet"),
    PRESENTATION("Presentation"),
    DATA("Data"),
    CODE("Code"),
    TEXT("Text"),
    AUDIO("Audio"),
    VIDEO("Video"),
    UNSUPPORTED("Unsupported"),
    ;

    companion object {
        fun fromName(name: String?): AttachmentCategory {
            if (name.isNullOrBlank()) return UNSUPPORTED
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: UNSUPPORTED
        }
    }
}

enum class AttachmentProcessingState {
    PROCESSING,
    READY,
    FAILED,
}

enum class AttachmentDeliveryMode(val badgeLabel: String) {
    NATIVE_IMAGE("Native Vision"),
    NATIVE_PDF("Native PDF"),
    NATIVE_AUDIO("Native Audio"),
    NATIVE_VIDEO("Native Video"),
    KEYFRAME_IMAGES("Visual Frames"),
    EXTRACTED_TEXT("Extracted Text"),
    UNSUPPORTED_FOR_MODEL("Unsupported"),
}

/**
 * Storage Access Framework (SAF) MIME filter presets exposed in the attachment picker sheet.
 * All presets use Android's zero-permission OpenMultipleDocuments contract.
 */
enum class AttachmentFilterPreset(
    val label: String,
    val subtitle: String,
    val mimeFilters: Array<String>,
    val iconCategory: AttachmentCategory,
) {
    ALL(
        label = "All Supported Files",
        subtitle = "Images, PDF, Office, CSV, JSON, code, audio & video",
        mimeFilters = arrayOf("*/*"),
        iconCategory = AttachmentCategory.UNSUPPORTED,
    ),
    IMAGES(
        label = "Images",
        subtitle = "JPEG, PNG, WebP, GIF, BMP, TIFF, HEIC, SVG",
        mimeFilters = arrayOf("image/*"),
        iconCategory = AttachmentCategory.IMAGE,
    ),
    DOCUMENTS(
        label = "Documents & eBooks",
        subtitle = "PDF, DOCX, DOC, RTF, ODT, EPUB, HTML, Markdown, TXT",
        mimeFilters = arrayOf(
            "application/pdf",
            "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/rtf",
            "text/rtf",
            "application/vnd.oasis.opendocument.text",
            "application/epub+zip",
            "text/*",
            "application/xml",
            "application/xhtml+xml",
        ),
        iconCategory = AttachmentCategory.DOCUMENT,
    ),
    SPREADSHEETS(
        label = "Spreadsheets & Data",
        subtitle = "XLSX, XLS, CSV, TSV, JSON, JSONL",
        mimeFilters = arrayOf(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.ms-excel",
            "text/csv",
            "text/tab-separated-values",
            "application/json",
            "application/x-ndjson",
            "text/plain",
        ),
        iconCategory = AttachmentCategory.SPREADSHEET,
    ),
    PRESENTATIONS(
        label = "Presentations",
        subtitle = "PPTX, PPT slide decks and speaker notes",
        mimeFilters = arrayOf(
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.ms-powerpoint",
        ),
        iconCategory = AttachmentCategory.PRESENTATION,
    ),
    CODE_TEXT(
        label = "Code, Config & Logs",
        subtitle = "Source code, SQL, YAML, TOML, logs, plain text",
        mimeFilters = arrayOf("*/*"),
        iconCategory = AttachmentCategory.CODE,
    ),
    AUDIO_VIDEO(
        label = "Audio & Video",
        subtitle = "MP3, WAV, M4A, OGG, FLAC, MP4, WebM, MKV, MOV",
        mimeFilters = arrayOf("audio/*", "video/*"),
        iconCategory = AttachmentCategory.VIDEO,
    ),
}

/**
 * Explicit resource, extraction, decompression, and multimodal payload bounds.
 */
data class AttachmentLimits(
    val maxAttachmentsPerMessage: Int = 5,
    val maxFileSizeBytes: Long = 20L * 1024 * 1024, // 20 MB per file
    val maxExtractedCharsPerFile: Int = 60_000,
    val maxTotalExtractedCharsPerMessage: Int = 120_000,
    val maxPdfPagesToExtract: Int = 40,
    val maxPdfPagesToRasterize: Int = 4,
    val maxSpreadsheetSheets: Int = 10,
    val maxSpreadsheetRowsPerSheet: Int = 300,
    val maxSpreadsheetColsPerSheet: Int = 40,
    val maxZipEntries: Int = 250,
    val maxZipEntryUncompressedBytes: Long = 8L * 1024 * 1024, // 8 MB
    val maxZipTotalUncompressedBytes: Long = 20L * 1024 * 1024, // 20 MB
    val maxZipCompressionRatio: Int = 100,
    val maxImageDimensionPx: Int = 1600,
    val maxNativeImageBytes: Long = 4L * 1024 * 1024, // 4 MB normalized
    val maxNativePdfBytes: Long = 10L * 1024 * 1024, // 10 MB
    val maxNativeMediaBytes: Long = 12L * 1024 * 1024, // 12 MB
    val maxMediaDurationMs: Long = 15L * 60 * 1000, // 15 minutes
    val maxVideoKeyframes: Int = 4,
    val maxMultimodalPayloadBytes: Int = EndpointValidator.MAX_MULTIMODAL_REQUEST_BODY_BYTES,
)

/**
 * Platform-independent input source descriptor (backed by SAF ContentResolver in Android,
 * or in-memory/temp files in JVM unit tests).
 */
data class AttachmentSource(
    val sourceId: String,
    val displayName: String,
    val declaredMimeType: String?,
    val declaredSizeBytes: Long?,
    val openStream: () -> InputStream,
)

/**
 * Staged composer attachment shown above the chat input bar prior to send.
 */
data class ComposerAttachment(
    val id: String,
    val sourceId: String,
    val fileName: String,
    val mimeType: String,
    val category: AttachmentCategory,
    val sizeBytes: Long,
    val state: AttachmentProcessingState,
    val managedFilePath: String? = null,
    val previewFilePath: String? = null,
    val extractedText: String? = null,
    val derivedImagePaths: List<String> = emptyList(),
    val isTruncated: Boolean = false,
    val truncationNote: String? = null,
    val pageCount: Int? = null,
    val durationMs: Long? = null,
    val contentSha256Prefix: String? = null,
    val warningMessage: String? = null,
    val errorMessage: String? = null,
    val sourceRef: AttachmentSource? = null,
) {
    fun toMessageAttachmentRef(
        promotedFilePath: String? = managedFilePath,
        promotedPreviewPath: String? = previewFilePath,
        promotedDerivedPaths: List<String> = derivedImagePaths,
        deliverySummary: String? = null,
    ): MessagePart.AttachmentRef = MessagePart.AttachmentRef(
        id = id,
        fileName = fileName,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        category = category.name,
        managedFilePath = promotedFilePath,
        previewFilePath = promotedPreviewPath,
        extractedText = extractedText,
        derivedImagePaths = promotedDerivedPaths,
        isTruncated = isTruncated,
        truncationNote = truncationNote,
        pageCount = pageCount,
        durationMs = durationMs,
        deliverySummary = deliverySummary,
        isManagedFileAvailable = promotedFilePath != null || !extractedText.isNullOrBlank(),
    )
}

/**
 * Outcome of processing a single staged file through its format processor.
 */
sealed interface ProcessedAttachmentResult {
    data class Success(
        val verifiedMimeType: String,
        val category: AttachmentCategory,
        val managedFilePath: String,
        val sizeBytes: Long,
        val previewFilePath: String? = null,
        val extractedText: String? = null,
        val derivedImagePaths: List<String> = emptyList(),
        val isTruncated: Boolean = false,
        val truncationNote: String? = null,
        val pageCount: Int? = null,
        val durationMs: Long? = null,
        val warningMessage: String? = null,
    ) : ProcessedAttachmentResult

    data class Failure(
        val userMessage: String,
        val diagnosticCode: String,
    ) : ProcessedAttachmentResult
}

/**
 * Preview assessment of how a staged attachment will be delivered to the currently selected model.
 */
data class AttachmentModelCompatibility(
    val deliveryMode: AttachmentDeliveryMode,
    val isSupported: Boolean,
    val statusLabel: String,
    val warningOrBlockReason: String? = null,
)

/**
 * Formats byte counts cleanly for UI cards and error messages.
 */
fun formatByteSize(bytes: Long): String {
    if (bytes < 0L) return "0 B"
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}

/**
 * Formats milliseconds into mm:ss or h:mm:ss for audio/video badges.
 */
fun formatDurationMs(durationMs: Long): String {
    if (durationMs <= 0L) return "0:00"
    val totalSeconds = durationMs / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}
