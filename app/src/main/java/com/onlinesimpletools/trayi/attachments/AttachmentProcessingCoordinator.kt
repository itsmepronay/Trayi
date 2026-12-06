package com.onlinesimpletools.trayi.attachments

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Coordinates the complete local attachment ingestion pipeline:
 * 1. Bounded streaming copy from SAF / test source into app-private staging storage.
 * 2. SHA-256 content fingerprinting and filename sanitization.
 * 3. Magic-byte, container, and MIME verification (blocking executables & disguised binaries).
 * 4. Dispatch to format-specific extractors/normalizers (images, PDF, OOXML, ODT, EPUB,
 *    legacy OLE2 DOC/XLS/PPT, RTF, CSV/TSV, JSON/JSONL, HTML, XML/SVG, code/text, audio/video).
 * 5. Guaranteed cleanup of staging files on failure or coroutine cancellation.
 */
class AttachmentProcessingCoordinator(
    val storageManager: AttachmentStorageManager,
    val limits: AttachmentLimits = AttachmentLimits(),
    private val imageBridge: ImageProcessorBridge? = null,
    private val pdfRasterizer: PdfRasterizer? = null,
    private val mediaBridge: MediaProcessorBridge? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    /**
     * Stages and processes a single [AttachmentSource], returning a completed [ComposerAttachment]
     * in either [AttachmentProcessingState.READY] or [AttachmentProcessingState.FAILED].
     */
    suspend fun processSource(
        source: AttachmentSource,
        attachmentId: String = "att-${UUID.randomUUID()}",
    ): ComposerAttachment = withContext(ioDispatcher) {
        val safeName = AttachmentValidatorAndMimeDetector.sanitizeFileName(source.displayName)

        // Fast-fail if SAF already reports a size larger than the configured limit
        if (source.declaredSizeBytes != null && source.declaredSizeBytes > limits.maxFileSizeBytes) {
            return@withContext ComposerAttachment(
                id = attachmentId,
                sourceId = source.sourceId,
                fileName = safeName,
                mimeType = source.declaredMimeType ?: "application/octet-stream",
                category = AttachmentCategory.UNSUPPORTED,
                sizeBytes = source.declaredSizeBytes,
                state = AttachmentProcessingState.FAILED,
                errorMessage = "'$safeName' is ${formatByteSize(source.declaredSizeBytes)}, exceeding Trayi's ${formatByteSize(limits.maxFileSizeBytes)} per-file safety limit.",
                sourceRef = source,
            )
        }

        val stagedFiles = mutableListOf<String>()
        try {
            currentCoroutineContext().ensureActive()

            val copyResult = source.openStream().use { inputStream ->
                storageManager.stageStream(
                    attachmentId = attachmentId,
                    sanitizedFileName = safeName,
                    inputStream = inputStream,
                    maxBytes = limits.maxFileSizeBytes,
                    onCancelledCheck = {
                        if (Thread.currentThread().isInterrupted) {
                            throw CancellationException("Attachment copy cancelled")
                        }
                    },
                )
            }
            stagedFiles += copyResult.file.absolutePath
            currentCoroutineContext().ensureActive()

            val inspection = AttachmentValidatorAndMimeDetector.inspectStagedFile(
                file = copyResult.file,
                rawFileName = safeName,
                declaredMimeType = source.declaredMimeType,
                limits = limits,
            )

            if (inspection is AttachmentInspectionResult.Rejected) {
                storageManager.deleteManagedPaths(stagedFiles)
                return@withContext ComposerAttachment(
                    id = attachmentId,
                    sourceId = source.sourceId,
                    fileName = inspection.sanitizedFileName,
                    mimeType = source.declaredMimeType ?: "application/octet-stream",
                    category = AttachmentCategory.UNSUPPORTED,
                    sizeBytes = copyResult.bytesCopied,
                    state = AttachmentProcessingState.FAILED,
                    contentSha256Prefix = copyResult.sha256Prefix,
                    errorMessage = inspection.userMessage,
                    sourceRef = source,
                )
            }

            val valid = inspection as AttachmentInspectionResult.Valid
            currentCoroutineContext().ensureActive()

            val processed: ProcessedAttachmentResult = when {
                valid.category == AttachmentCategory.IMAGE ->
                    ImageAndMediaAttachmentProcessor.processImage(
                        file = copyResult.file,
                        attachmentId = attachmentId,
                        inspection = valid,
                        storageManager = storageManager,
                        limits = limits,
                        imageBridge = imageBridge,
                    )

                valid.category == AttachmentCategory.PDF ->
                    PdfAttachmentProcessor.process(
                        file = copyResult.file,
                        attachmentId = attachmentId,
                        inspection = valid,
                        storageManager = storageManager,
                        limits = limits,
                        rasterizer = pdfRasterizer,
                    )

                valid.category == AttachmentCategory.AUDIO || valid.category == AttachmentCategory.VIDEO ->
                    ImageAndMediaAttachmentProcessor.processMedia(
                        file = copyResult.file,
                        attachmentId = attachmentId,
                        inspection = valid,
                        storageManager = storageManager,
                        limits = limits,
                        mediaBridge = mediaBridge,
                    )

                valid.verifiedMimeType in setOf(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                    "application/vnd.oasis.opendocument.text",
                    "application/epub+zip",
                ) -> OoxmlAndOdfAttachmentProcessor.process(copyResult.file, valid, limits)

                valid.verifiedMimeType in setOf(
                    "application/msword",
                    "application/vnd.ms-excel",
                    "application/vnd.ms-powerpoint",
                ) -> LegacyOfficeAttachmentProcessor.process(copyResult.file, valid, limits)

                else -> TextStructuredAttachmentProcessor.process(copyResult.file, valid, limits)
            }

            currentCoroutineContext().ensureActive()

            when (processed) {
                is ProcessedAttachmentResult.Failure -> {
                    storageManager.deleteManagedPaths(stagedFiles)
                    ComposerAttachment(
                        id = attachmentId,
                        sourceId = source.sourceId,
                        fileName = valid.sanitizedFileName,
                        mimeType = valid.verifiedMimeType,
                        category = valid.category,
                        sizeBytes = copyResult.bytesCopied,
                        state = AttachmentProcessingState.FAILED,
                        contentSha256Prefix = copyResult.sha256Prefix,
                        errorMessage = processed.userMessage,
                        sourceRef = source,
                    )
                }

                is ProcessedAttachmentResult.Success -> {
                    // If image normalization created a new file, remove the unneeded unoptimized original
                    if (processed.managedFilePath != copyResult.file.absolutePath) {
                        storageManager.deleteManagedPaths(listOf(copyResult.file.absolutePath))
                    }
                    ComposerAttachment(
                        id = attachmentId,
                        sourceId = source.sourceId,
                        fileName = valid.sanitizedFileName,
                        mimeType = processed.verifiedMimeType,
                        category = processed.category,
                        sizeBytes = processed.sizeBytes,
                        state = AttachmentProcessingState.READY,
                        managedFilePath = processed.managedFilePath,
                        previewFilePath = processed.previewFilePath,
                        extractedText = processed.extractedText,
                        derivedImagePaths = processed.derivedImagePaths,
                        isTruncated = processed.isTruncated,
                        truncationNote = processed.truncationNote,
                        pageCount = processed.pageCount,
                        durationMs = processed.durationMs,
                        contentSha256Prefix = copyResult.sha256Prefix,
                        warningMessage = processed.warningMessage,
                        sourceRef = source,
                    )
                }
            }
        } catch (ce: CancellationException) {
            storageManager.deleteManagedPaths(stagedFiles)
            throw ce
        } catch (oversized: AttachmentOversizedException) {
            storageManager.deleteManagedPaths(stagedFiles)
            ComposerAttachment(
                id = attachmentId,
                sourceId = source.sourceId,
                fileName = safeName,
                mimeType = source.declaredMimeType ?: "application/octet-stream",
                category = AttachmentCategory.UNSUPPORTED,
                sizeBytes = source.declaredSizeBytes ?: 0L,
                state = AttachmentProcessingState.FAILED,
                errorMessage = "'$safeName': ${oversized.message}",
                sourceRef = source,
            )
        } catch (e: Exception) {
            storageManager.deleteManagedPaths(stagedFiles)
            ComposerAttachment(
                id = attachmentId,
                sourceId = source.sourceId,
                fileName = safeName,
                mimeType = source.declaredMimeType ?: "application/octet-stream",
                category = AttachmentCategory.UNSUPPORTED,
                sizeBytes = source.declaredSizeBytes ?: 0L,
                state = AttachmentProcessingState.FAILED,
                errorMessage = "Could not process '$safeName': ${e.message?.take(120) ?: "unexpected error"}.",
                sourceRef = source,
            )
        }
    }

    companion object {
        fun forAndroid(appContext: Context, limits: AttachmentLimits = AttachmentLimits()): AttachmentProcessingCoordinator {
            val root = java.io.File(appContext.noBackupFilesDir, "trayi_attachments")
            val storage = AttachmentStorageManager(root)
            storage.sweepStaleStagingFiles()
            return AttachmentProcessingCoordinator(
                storageManager = storage,
                limits = limits,
                imageBridge = AndroidImageProcessorBridge,
                pdfRasterizer = AndroidPdfRasterizer,
                mediaBridge = AndroidMediaProcessorBridge,
            )
        }
    }
}

/**
 * Converts Android Storage Access Framework (SAF) [Uri] handles into [AttachmentSource] instances
 * without requiring any broad storage permissions.
 */
object AndroidSafAttachmentSourceFactory {

    fun fromUri(context: Context, uri: Uri): AttachmentSource {
        val resolver: ContentResolver = context.contentResolver
        var displayName = uri.lastPathSegment?.substringAfterLast('/') ?: "attachment"
        var sizeBytes: Long? = null

        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }
        }

        val mimeType = runCatching { resolver.getType(uri) }.getOrNull()
        return AttachmentSource(
            sourceId = uri.toString(),
            displayName = displayName,
            declaredMimeType = mimeType,
            declaredSizeBytes = sizeBytes,
            openStream = {
                resolver.openInputStream(uri)
                    ?: throw IOException("Unable to open the selected document stream.")
            },
        )
    }
}
