package com.onlinesimpletools.trayi.attachments

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

data class NormalizedImageResult(
    val normalizedFilePath: String,
    val normalizedMimeType: String,
    val normalizedSizeBytes: Long,
    val widthPx: Int,
    val heightPx: Int,
    val previewFilePath: String?,
    val wasResizedOrConverted: Boolean,
    val note: String? = null,
)

/**
 * Injectable image decode/resize/normalization bridge.
 * Uses Android [BitmapFactory] at runtime and can be swapped with a deterministic fake in JVM tests.
 */
fun interface ImageProcessorBridge {
    fun normalizeImage(
        sourceFile: File,
        sourceMimeType: String,
        attachmentId: String,
        storageManager: AttachmentStorageManager,
        limits: AttachmentLimits,
    ): NormalizedImageResult?
}

/**
 * Android platform [BitmapFactory] image processor.
 * Decodes bounds first (`inJustDecodeBounds = true`), downsamples large bitmaps safely without
 * OOM, converts BMP/TIFF/HEIC/oversized inputs to provider-friendly JPEG/PNG within `maxNativeImageBytes`,
 * and creates a lightweight UI thumbnail preview.
 */
object AndroidImageProcessorBridge : ImageProcessorBridge {
    override fun normalizeImage(
        sourceFile: File,
        sourceMimeType: String,
        attachmentId: String,
        storageManager: AttachmentStorageManager,
        limits: AttachmentLimits,
    ): NormalizedImageResult? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(sourceFile.absolutePath, boundsOpts)
            val origW = boundsOpts.outWidth
            val origH = boundsOpts.outHeight
            if (origW <= 0 || origH <= 0) return null

            val maxEdge = maxOf(origW, origH)
            val needsResize = maxEdge > limits.maxImageDimensionPx
            val nativelyFriendly = sourceMimeType in setOf("image/jpeg", "image/png", "image/webp", "image/gif")
            val needsFormatConvert = !nativelyFriendly || sourceFile.length() > limits.maxNativeImageBytes

            val sampleSize = computeInSampleSize(origW, origH, limits.maxImageDimensionPx)
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeFile(sourceFile.absolutePath, decodeOpts) ?: return null

            var workingBitmap = decoded
            try {
                // Scale down precisely if still larger than maxImageDimensionPx
                val curMax = maxOf(workingBitmap.width, workingBitmap.height)
                if (curMax > limits.maxImageDimensionPx) {
                    val ratio = limits.maxImageDimensionPx.toFloat() / curMax.toFloat()
                    val dstW = (workingBitmap.width * ratio).toInt().coerceAtLeast(1)
                    val dstH = (workingBitmap.height * ratio).toInt().coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(workingBitmap, dstW, dstH, true)
                    if (scaled !== workingBitmap) {
                        workingBitmap.recycle()
                        workingBitmap = scaled
                    }
                }

                // Always write a small preview thumbnail for fast chat/composer rendering
                val thumbFile = storageManager.allocateStagingDerivedFile(attachmentId, "thumb", "jpg")
                val thumbPath = writeThumbnail(workingBitmap, thumbFile, maxEdgePx = 360)

                if (!needsResize && !needsFormatConvert) {
                    return NormalizedImageResult(
                        normalizedFilePath = sourceFile.absolutePath,
                        normalizedMimeType = sourceMimeType,
                        normalizedSizeBytes = sourceFile.length(),
                        widthPx = origW,
                        heightPx = origH,
                        previewFilePath = thumbPath ?: sourceFile.absolutePath,
                        wasResizedOrConverted = false,
                    )
                }

                val hasAlpha = workingBitmap.hasAlpha() && sourceMimeType in setOf("image/png", "image/webp", "image/gif")
                val outExt = if (hasAlpha) "png" else "jpg"
                val outMime = if (hasAlpha) "image/png" else "image/jpeg"
                val outFile = storageManager.allocateStagingDerivedFile(attachmentId, "norm", outExt)

                var quality = 85
                var compressedOk = false
                while (quality >= 50) {
                    FileOutputStream(outFile).use { fos ->
                        val fmt = if (hasAlpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                        compressedOk = workingBitmap.compress(fmt, quality, fos)
                    }
                    if (!compressedOk || hasAlpha || outFile.length() <= limits.maxNativeImageBytes) {
                        break
                    }
                    quality -= 15
                }
                if (!compressedOk || outFile.length() == 0L) {
                    outFile.delete()
                    return null
                }

                val note = buildString {
                    if (needsResize) append("Resized from ${origW}x${origH} to ${workingBitmap.width}x${workingBitmap.height}")
                    if (!nativelyFriendly) {
                        if (isNotEmpty()) append("; ")
                        append("converted from $sourceMimeType to $outMime for broad vision-model compatibility")
                    }
                }.ifBlank { null }

                NormalizedImageResult(
                    normalizedFilePath = outFile.absolutePath,
                    normalizedMimeType = outMime,
                    normalizedSizeBytes = outFile.length(),
                    widthPx = workingBitmap.width,
                    heightPx = workingBitmap.height,
                    previewFilePath = thumbPath ?: outFile.absolutePath,
                    wasResizedOrConverted = true,
                    note = note,
                )
            } finally {
                if (!workingBitmap.isRecycled) {
                    workingBitmap.recycle()
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun computeInSampleSize(width: Int, height: Int, reqMaxEdge: Int): Int {
        var sample = 1
        var maxDim = maxOf(width, height)
        while (maxDim / 2 >= reqMaxEdge) {
            sample *= 2
            maxDim /= 2
        }
        return sample
    }

    private fun writeThumbnail(bitmap: Bitmap, outFile: File, maxEdgePx: Int): String? {
        return try {
            val curMax = maxOf(bitmap.width, bitmap.height)
            val thumb = if (curMax > maxEdgePx) {
                val scale = maxEdgePx.toFloat() / curMax.toFloat()
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                bitmap
            }
            try {
                FileOutputStream(outFile).use { fos ->
                    thumb.compress(Bitmap.CompressFormat.JPEG, 78, fos)
                }
                outFile.absolutePath
            } finally {
                if (thumb !== bitmap && !thumb.isRecycled) thumb.recycle()
            }
        } catch (_: Throwable) {
            outFile.delete()
            null
        }
    }
}

data class MediaInspectionResult(
    val durationMs: Long?,
    val widthPx: Int?,
    val heightPx: Int?,
    val bitrateBps: Int?,
    val hasAudio: Boolean,
    val hasVideo: Boolean,
    val previewFilePath: String?,
    val keyframePaths: List<String>,
)

/**
 * Injectable audio/video metadata and keyframe extraction bridge.
 */
fun interface MediaProcessorBridge {
    fun inspectMedia(
        sourceFile: File,
        category: AttachmentCategory,
        attachmentId: String,
        storageManager: AttachmentStorageManager,
        limits: AttachmentLimits,
    ): MediaInspectionResult?
}

/**
 * Android platform [MediaMetadataRetriever] implementation for audio & video files.
 * Extracts bounded container metadata and up to [AttachmentLimits.maxVideoKeyframes] evenly spaced
 * JPEG frames for vision-model analysis of video attachments.
 */
object AndroidMediaProcessorBridge : MediaProcessorBridge {
    override fun inspectMedia(
        sourceFile: File,
        category: AttachmentCategory,
        attachmentId: String,
        storageManager: AttachmentStorageManager,
        limits: AttachmentLimits,
    ): MediaInspectionResult? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(sourceFile.absolutePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            val widthPx = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val heightPx = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val bitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull()
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
                ?.equals("yes", ignoreCase = true) ?: (category == AttachmentCategory.AUDIO)
            val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                ?.equals("yes", ignoreCase = true) ?: (category == AttachmentCategory.VIDEO)

            var previewPath: String? = null
            val keyframes = mutableListOf<String>()
            if (category == AttachmentCategory.VIDEO && hasVideo) {
                val frameCount = limits.maxVideoKeyframes.coerceIn(1, 6)
                val safeDurationUs = (durationMs ?: 0L).coerceAtLeast(0L) * 1000L
                val sampleTimesUs = if (safeDurationUs > 0L) {
                    (0 until frameCount).map { idx ->
                        val fraction = (idx + 0.5) / frameCount.toDouble()
                        (safeDurationUs * fraction).toLong()
                    }
                } else {
                    listOf(0L)
                }

                sampleTimesUs.forEachIndexed { idx, timeUs ->
                    val frame = runCatching {
                        retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    }.getOrNull()
                    if (frame != null) {
                        try {
                            val outFile = storageManager.allocateStagingDerivedFile(
                                attachmentId = attachmentId,
                                suffix = "vframe_${idx + 1}",
                                extension = "jpg",
                            )
                            val saved = saveScaledFrame(frame, outFile, maxEdgePx = 1024, quality = 80)
                            if (saved) {
                                keyframes += outFile.absolutePath
                                if (previewPath == null) previewPath = outFile.absolutePath
                            }
                        } finally {
                            if (!frame.isRecycled) frame.recycle()
                        }
                    }
                }
            }

            MediaInspectionResult(
                durationMs = durationMs,
                widthPx = widthPx,
                heightPx = heightPx,
                bitrateBps = bitrateBps,
                hasAudio = hasAudio,
                hasVideo = hasVideo,
                previewFilePath = previewPath,
                keyframePaths = keyframes,
            )
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun saveScaledFrame(bitmap: Bitmap, outFile: File, maxEdgePx: Int, quality: Int): Boolean {
        return try {
            val curMax = maxOf(bitmap.width, bitmap.height)
            val target = if (curMax > maxEdgePx) {
                val scale = maxEdgePx.toFloat() / curMax.toFloat()
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                bitmap
            }
            try {
                FileOutputStream(outFile).use { fos ->
                    target.compress(Bitmap.CompressFormat.JPEG, quality, fos)
                }
                outFile.length() > 0L
            } finally {
                if (target !== bitmap && !target.isRecycled) target.recycle()
            }
        } catch (_: Throwable) {
            outFile.delete()
            false
        }
    }
}

/**
 * Coordinates image normalization and audio/video inspection for Trayi attachments.
 */
object ImageAndMediaAttachmentProcessor {

    fun processImage(
        file: File,
        attachmentId: String,
        inspection: AttachmentInspectionResult.Valid,
        storageManager: AttachmentStorageManager,
        limits: AttachmentLimits,
        imageBridge: ImageProcessorBridge?,
    ): ProcessedAttachmentResult {
        val normalized = imageBridge?.normalizeImage(
            sourceFile = file,
            sourceMimeType = inspection.verifiedMimeType,
            attachmentId = attachmentId,
            storageManager = storageManager,
            limits = limits,
        )

        if (normalized != null) {
            if (normalized.normalizedSizeBytes > limits.maxNativeImageBytes) {
                return ProcessedAttachmentResult.Failure(
                    userMessage = "'${inspection.sanitizedFileName}' remains ${formatByteSize(normalized.normalizedSizeBytes)} even after optimization, exceeding the ${formatByteSize(limits.maxNativeImageBytes)} image payload limit.",
                    diagnosticCode = "ERR_IMAGE_TOO_LARGE",
                )
            }
            val warning = listOfNotNull(inspection.warningMessage, normalized.note)
                .joinToString(" ")
                .ifBlank { null }
            return ProcessedAttachmentResult.Success(
                verifiedMimeType = normalized.normalizedMimeType,
                category = AttachmentCategory.IMAGE,
                managedFilePath = normalized.normalizedFilePath,
                sizeBytes = normalized.normalizedSizeBytes,
                previewFilePath = normalized.previewFilePath,
                warningMessage = warning,
            )
        }

        // If native decoding wasn't available (e.g., TIFF/HEIC unsupported by decoder or headless JVM),
        // allow standard JPEG/PNG/WebP/GIF within size limit, or fail cleanly for non-decodable TIFF/BMP/HEIC.
        val standardWebImage = inspection.verifiedMimeType in setOf("image/jpeg", "image/png", "image/webp", "image/gif")
        if (!standardWebImage) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' (${inspection.verifiedMimeType}) could not be decoded on this device. Convert it to PNG or JPEG and try again.",
                diagnosticCode = "ERR_IMAGE_DECODE_FAILED",
            )
        }
        if (file.length() > limits.maxNativeImageBytes) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is ${formatByteSize(file.length())}, exceeding Trayi's ${formatByteSize(limits.maxNativeImageBytes)} image payload limit.",
                diagnosticCode = "ERR_IMAGE_TOO_LARGE",
            )
        }
        return ProcessedAttachmentResult.Success(
            verifiedMimeType = inspection.verifiedMimeType,
            category = AttachmentCategory.IMAGE,
            managedFilePath = file.absolutePath,
            sizeBytes = file.length(),
            previewFilePath = file.absolutePath,
            warningMessage = inspection.warningMessage,
        )
    }

    fun processMedia(
        file: File,
        attachmentId: String,
        inspection: AttachmentInspectionResult.Valid,
        storageManager: AttachmentStorageManager,
        limits: AttachmentLimits,
        mediaBridge: MediaProcessorBridge?,
    ): ProcessedAttachmentResult {
        val meta = mediaBridge?.inspectMedia(
            sourceFile = file,
            category = inspection.category,
            attachmentId = attachmentId,
            storageManager = storageManager,
            limits = limits,
        )

        if (meta?.durationMs != null && meta.durationMs > limits.maxMediaDurationMs) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is ${formatDurationMs(meta.durationMs)} long, exceeding Trayi's ${formatDurationMs(limits.maxMediaDurationMs)} media duration limit.",
                diagnosticCode = "ERR_MEDIA_TOO_LONG",
            )
        }

        val summaryLines = buildList {
            add("Media Type: ${inspection.category.displayLabel} (${inspection.verifiedMimeType})")
            add("File Size: ${formatByteSize(file.length())}")
            meta?.durationMs?.let { add("Duration: ${formatDurationMs(it)}") }
            if (meta?.widthPx != null && meta.heightPx != null && meta.widthPx > 0 && meta.heightPx > 0) {
                add("Resolution: ${meta.widthPx}x${meta.heightPx}")
            }
            meta?.bitrateBps?.takeIf { it > 0 }?.let {
                add("Bitrate: ${String.format(Locale.US, "%d kbps", it / 1000)}")
            }
            if (inspection.category == AttachmentCategory.VIDEO && !meta?.keyframePaths.isNullOrEmpty()) {
                add("Sampled Visual Keyframes: ${meta.keyframePaths.size} evenly spaced frame(s)")
            }
        }.joinToString("\n")

        val warning = buildList {
            inspection.warningMessage?.let { add(it) }
            if (file.length() > limits.maxNativeMediaBytes) {
                if (inspection.category == AttachmentCategory.VIDEO && !meta?.keyframePaths.isNullOrEmpty()) {
                    add("Video exceeds ${formatByteSize(limits.maxNativeMediaBytes)} native media limit; sampled keyframes can still be analyzed by vision-capable models.")
                } else {
                    add("Media exceeds ${formatByteSize(limits.maxNativeMediaBytes)} direct upload limit for native audio/video models.")
                }
            }
        }.joinToString(" ").ifBlank { null }

        return ProcessedAttachmentResult.Success(
            verifiedMimeType = inspection.verifiedMimeType,
            category = inspection.category,
            managedFilePath = file.absolutePath,
            sizeBytes = file.length(),
            previewFilePath = meta?.previewFilePath,
            extractedText = summaryLines,
            derivedImagePaths = meta?.keyframePaths ?: emptyList(),
            durationMs = meta?.durationMs,
            warningMessage = warning,
        )
    }
}
