package com.onlinesimpletools.trayi.attachments

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.Inflater

data class PdfRasterizationResult(
    val pageCount: Int,
    val previewThumbnailPath: String?,
    val renderedPageImagePaths: List<String>,
)

/**
 * Injectable PDF rendering bridge so JVM unit tests run deterministically while Android devices
 * use native [PdfRenderer] for page thumbnails and scanned-PDF vision fallbacks.
 */
fun interface PdfRasterizer {
    fun rasterize(
        pdfFile: File,
        attachmentId: String,
        storageManager: AttachmentStorageManager,
        renderPagesForVision: Boolean,
        maxPagesToRender: Int,
        maxEdgePx: Int,
    ): PdfRasterizationResult?
}

/**
 * Android platform [PdfRenderer]-based rasterizer.
 */
object AndroidPdfRasterizer : PdfRasterizer {
    override fun rasterize(
        pdfFile: File,
        attachmentId: String,
        storageManager: AttachmentStorageManager,
        renderPagesForVision: Boolean,
        maxPagesToRender: Int,
        maxEdgePx: Int,
    ): PdfRasterizationResult? {
        return try {
            val pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
            pfd.use { descriptor ->
                PdfRenderer(descriptor).use { renderer ->
                    val totalPages = renderer.pageCount
                    if (totalPages <= 0) return null

                    // 1. Render compact page-1 preview thumbnail
                    val thumbFile = storageManager.allocateStagingDerivedFile(attachmentId, "pdf_thumb", "jpg")
                    val thumbRendered = renderSinglePageToJpeg(
                        renderer = renderer,
                        pageIndex = 0,
                        outputFile = thumbFile,
                        targetMaxEdgePx = 420,
                        quality = 80,
                    )

                    // 2. Optionally render up to maxPagesToRender pages for scanned-PDF vision analysis
                    val pagePaths = mutableListOf<String>()
                    if (renderPagesForVision) {
                        val count = totalPages.coerceAtMost(maxPagesToRender)
                        for (pageIdx in 0 until count) {
                            val pageFile = storageManager.allocateStagingDerivedFile(
                                attachmentId = attachmentId,
                                suffix = "pdf_page_${pageIdx + 1}",
                                extension = "jpg",
                            )
                            if (renderSinglePageToJpeg(renderer, pageIdx, pageFile, maxEdgePx.coerceAtMost(1280), 82)) {
                                pagePaths += pageFile.absolutePath
                            }
                        }
                    }

                    PdfRasterizationResult(
                        pageCount = totalPages,
                        previewThumbnailPath = if (thumbRendered) thumbFile.absolutePath else null,
                        renderedPageImagePaths = pagePaths,
                    )
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun renderSinglePageToJpeg(
        renderer: PdfRenderer,
        pageIndex: Int,
        outputFile: File,
        targetMaxEdgePx: Int,
        quality: Int,
    ): Boolean {
        return try {
            renderer.openPage(pageIndex).use { page ->
                val srcW = page.width.coerceAtLeast(1)
                val srcH = page.height.coerceAtLeast(1)
                val scale = targetMaxEdgePx.toFloat() / maxOf(srcW, srcH).toFloat()
                val dstW = (srcW * scale).toInt().coerceIn(64, targetMaxEdgePx)
                val dstH = (srcH * scale).toInt().coerceIn(64, targetMaxEdgePx)
                val bitmap = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
                try {
                    Canvas(bitmap).drawColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    FileOutputStream(outputFile).use { fos ->
                        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, fos)
                    }
                    true
                } finally {
                    bitmap.recycle()
                }
            }
        } catch (_: Throwable) {
            outputFile.delete()
            false
        }
    }
}

/**
 * Pure-Kotlin PDF text extractor + optional native Android [PdfRasterizer] for thumbnails
 * and scanned-PDF vision page rendering.
 *
 * Security & safety:
 * - Detects encrypted / password-protected PDFs (`/Encrypt`) and fails clearly.
 * - Bounds `FlateDecode` inflation to block PDF decompression bombs.
 * - Never executes JavaScript, actions, or external URIs embedded in PDF objects.
 */
object PdfAttachmentProcessor {

    private const val MAX_INFLATED_STREAM_BYTES = 2 * 1024 * 1024
    private const val MAX_TOTAL_INFLATED_BYTES = 12 * 1024 * 1024

    fun process(
        file: File,
        attachmentId: String,
        inspection: AttachmentInspectionResult.Valid,
        storageManager: AttachmentStorageManager,
        limits: AttachmentLimits,
        rasterizer: PdfRasterizer?,
    ): ProcessedAttachmentResult {
        val bytes = try {
            if (file.length() > limits.maxFileSizeBytes) {
                return ProcessedAttachmentResult.Failure(
                    userMessage = "'${inspection.sanitizedFileName}' exceeds Trayi's ${formatByteSize(limits.maxFileSizeBytes)} per-file limit.",
                    diagnosticCode = "ERR_FILE_TOO_LARGE",
                )
            }
            FileInputStream(file).use { it.readBytes() }
        } catch (_: Exception) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' could not be read.",
                diagnosticCode = "ERR_PDF_READ",
            )
        }

        val rawLatin = String(bytes, StandardCharsets.ISO_8859_1)
        val headerIdx = rawLatin.indexOf("%PDF-")
        if (headerIdx < 0 || headerIdx > 1024) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is not a valid PDF file.",
                diagnosticCode = "ERR_INVALID_PDF",
            )
        }

        if (isEncryptedPdf(rawLatin)) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is password-protected or encrypted. Remove the PDF password before attaching it.",
                diagnosticCode = "ERR_ENCRYPTED_PDF",
            )
        }

        // Extract text streams and ToUnicode CMaps safely with bounded inflation
        val extracted = try {
            extractPdfTextContent(bytes, rawLatin, limits)
        } catch (e: PdfBombException) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}': ${e.message}",
                diagnosticCode = "ERR_PDF_DECOMPRESSION_BOMB",
            )
        } catch (_: Exception) {
            PdfTextExtraction(text = "", pageCount = countPagesHeuristically(rawLatin), pagesTruncated = false)
        }

        val hasMeaningfulText = extracted.text.count { it.isLetterOrDigit() } >= 16
        val rasterResult = rasterizer?.rasterize(
            pdfFile = file,
            attachmentId = attachmentId,
            storageManager = storageManager,
            renderPagesForVision = !hasMeaningfulText,
            maxPagesToRender = limits.maxPdfPagesToRasterize,
            maxEdgePx = limits.maxImageDimensionPx,
        )

        val resolvedPageCount = rasterResult?.pageCount ?: extracted.pageCount.takeIf { it > 0 }
        val bounded = if (extracted.text.isNotBlank()) {
            TextStructuredAttachmentProcessor.truncateWithNote(
                text = extracted.text,
                maxChars = limits.maxExtractedCharsPerFile,
                unitLabel = "characters of PDF text",
            )
        } else {
            TextStructuredAttachmentProcessor.TruncatedText(text = "", isTruncated = false, note = null)
        }

        val truncationParts = mutableListOf<String>()
        if (extracted.pagesTruncated && resolvedPageCount != null) {
            truncationParts += "Text extracted from first ${limits.maxPdfPagesToExtract} of $resolvedPageCount pages."
        }
        bounded.note?.let { truncationParts += it }
        if (!hasMeaningfulText && !rasterResult?.renderedPageImagePaths.isNullOrEmpty() &&
            resolvedPageCount != null && resolvedPageCount > rasterResult.renderedPageImagePaths.size
        ) {
            truncationParts += "Rendered first ${rasterResult.renderedPageImagePaths.size} of $resolvedPageCount scanned pages for vision fallback."
        }

        val warningParts = mutableListOf<String>()
        inspection.warningMessage?.let { warningParts += it }
        if (!hasMeaningfulText) {
            if (!rasterResult?.renderedPageImagePaths.isNullOrEmpty()) {
                warningParts += "No selectable text layer detected (likely a scanned PDF); native PDF or rendered page images will be used on compatible models."
            } else {
                warningParts += "No selectable text layer detected; requires a model with native PDF support (such as OpenAI, Claude, or Gemini)."
            }
        }

        return ProcessedAttachmentResult.Success(
            verifiedMimeType = "application/pdf",
            category = AttachmentCategory.PDF,
            managedFilePath = file.absolutePath,
            sizeBytes = file.length(),
            previewFilePath = rasterResult?.previewThumbnailPath,
            extractedText = bounded.text.ifBlank { null },
            derivedImagePaths = rasterResult?.renderedPageImagePaths ?: emptyList(),
            isTruncated = truncationParts.isNotEmpty(),
            truncationNote = truncationParts.joinToString(" ").ifBlank { null },
            pageCount = resolvedPageCount,
            warningMessage = warningParts.joinToString(" ").ifBlank { null },
        )
    }

    private fun isEncryptedPdf(rawLatin: String): Boolean {
        // Check trailer /Encrypt reference or /Filter /Standard encryption dictionary
        return Regex("""/Encrypt\s+(\d+\s+\d+\s+R|<<)""").containsMatchIn(rawLatin)
    }

    private data class PdfTextExtraction(
        val text: String,
        val pageCount: Int,
        val pagesTruncated: Boolean,
    )

    private class PdfBombException(message: String) : Exception(message)

    private fun extractPdfTextContent(
        bytes: ByteArray,
        rawLatin: String,
        limits: AttachmentLimits,
    ): PdfTextExtraction {
        val streams = collectDecodedStreams(bytes, rawLatin)
        // Build combined ToUnicode CMap from any CMap streams
        val cmap = mutableMapOf<Int, String>()
        for (stream in streams) {
            if (stream.contains("begincmap") || stream.contains("beginbfchar") || stream.contains("beginbfrange")) {
                parseToUnicodeCMap(stream, cmap)
            }
        }

        val pageTexts = mutableListOf<String>()
        for (stream in streams) {
            if (stream.contains("begincmap")) continue
            if (!stream.contains("BT") && !stream.contains("Tj") && !stream.contains("TJ")) continue
            val text = extractTextFromContentStream(stream, cmap).trim()
            if (text.isNotEmpty()) {
                pageTexts += text
            }
        }

        val heuristicPages = countPagesHeuristically(rawLatin).coerceAtLeast(pageTexts.size)
        val pagesTruncated = pageTexts.size > limits.maxPdfPagesToExtract
        val limitedPages = pageTexts.take(limits.maxPdfPagesToExtract)

        val formatted = buildString {
            limitedPages.forEachIndexed { idx, pageText ->
                if (isNotEmpty()) append("\n\n")
                append("--- Page ").append(idx + 1).append(" ---\n")
                append(pageText)
            }
        }

        return PdfTextExtraction(
            text = formatted,
            pageCount = heuristicPages,
            pagesTruncated = pagesTruncated,
        )
    }

    private fun collectDecodedStreams(bytes: ByteArray, rawLatin: String): List<String> {
        val result = mutableListOf<String>()
        var totalInflated = 0
        var searchPos = 0

        while (searchPos < rawLatin.length) {
            val streamIdx = rawLatin.indexOf("stream", searchPos)
            if (streamIdx < 0) break

            // Ensure "stream" is not part of "endstream"
            if (streamIdx >= 3 && rawLatin.substring(streamIdx - 3, streamIdx) == "end") {
                searchPos = streamIdx + 6
                continue
            }

            // Look back up to 512 chars for the stream dictionary
            val dictStart = (streamIdx - 512).coerceAtLeast(0)
            val dictHeader = rawLatin.substring(dictStart, streamIdx)
            val isFlate = dictHeader.contains("/FlateDecode")
            val isUnsupportedFilter = dictHeader.contains("/DCTDecode") ||
                dictHeader.contains("/JPXDecode") ||
                dictHeader.contains("/CCITTFaxDecode") ||
                dictHeader.contains("/JBIG2Decode")

            var dataStart = streamIdx + 6
            if (dataStart < bytes.size && bytes[dataStart] == 0x0D.toByte()) dataStart++
            if (dataStart < bytes.size && bytes[dataStart] == 0x0A.toByte()) dataStart++

            val endStreamIdx = rawLatin.indexOf("endstream", dataStart)
            if (endStreamIdx < 0) break

            var dataEnd = endStreamIdx
            while (dataEnd > dataStart && (bytes[dataEnd - 1] == 0x0A.toByte() || bytes[dataEnd - 1] == 0x0D.toByte())) {
                dataEnd--
            }

            if (!isUnsupportedFilter && dataEnd > dataStart) {
                val slice = bytes.copyOfRange(dataStart, dataEnd)
                val decodedBytes = if (isFlate) {
                    inflateBounded(slice, MAX_INFLATED_STREAM_BYTES)
                } else {
                    slice
                }
                if (decodedBytes != null) {
                    totalInflated += decodedBytes.size
                    if (totalInflated > MAX_TOTAL_INFLATED_BYTES) {
                        throw PdfBombException("Decompressed PDF streams exceeded Trayi's safety memory limit.")
                    }
                    result += String(decodedBytes, StandardCharsets.ISO_8859_1)
                }
            }
            searchPos = endStreamIdx + 9
        }
        return result
    }

    private fun inflateBounded(compressed: ByteArray, maxBytes: Int): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
                if (out.size() + count > maxBytes) {
                    throw PdfBombException("Compressed PDF stream exceeds safe decompression bounds.")
                }
                out.write(buf, 0, count)
            }
            out.toByteArray()
        } catch (e: PdfBombException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun parseToUnicodeCMap(cmapText: String, target: MutableMap<Int, String>) {
        // Parse <srcHex> <dstUtf16BeHex> entries in bfchar sections
        val bfCharRegex = Regex("""<([0-9A-Fa-f]{2,4})>\s*<([0-9A-Fa-f]{2,16})>""")
        Regex("""beginbfchar(.*?)endbfchar""", RegexOption.DOT_MATCHES_ALL)
            .findAll(cmapText)
            .forEach { section ->
                bfCharRegex.findAll(section.groupValues[1]).forEach { m ->
                    val code = m.groupValues[1].toIntOrNull(16) ?: return@forEach
                    val unicode = decodeUtf16BeHex(m.groupValues[2])
                    if (unicode.isNotEmpty()) target[code] = unicode
                }
            }

        // Parse <startHex> <endHex> <dstStartHex> in bfrange sections
        val bfRangeRegex = Regex("""<([0-9A-Fa-f]{2,4})>\s*<([0-9A-Fa-f]{2,4})>\s*<([0-9A-Fa-f]{2,8})>""")
        Regex("""beginbfrange(.*?)endbfrange""", RegexOption.DOT_MATCHES_ALL)
            .findAll(cmapText)
            .forEach { section ->
                bfRangeRegex.findAll(section.groupValues[1]).forEach { m ->
                    val start = m.groupValues[1].toIntOrNull(16) ?: return@forEach
                    val end = m.groupValues[2].toIntOrNull(16) ?: return@forEach
                    val dstStart = m.groupValues[3].toIntOrNull(16) ?: return@forEach
                    if (end >= start && (end - start) <= 512) {
                        for (c in start..end) {
                            val codePoint = dstStart + (c - start)
                            if (codePoint in 1..0xFFFF) {
                                target[c] = codePoint.toChar().toString()
                            }
                        }
                    }
                }
            }
    }

    private fun extractTextFromContentStream(stream: String, cmap: Map<Int, String>): String {
        val sb = StringBuilder()
        var i = 0
        val n = stream.length
        var inTextObject = false
        val pendingStrings = mutableListOf<String>()

        while (i < n) {
            val ch = stream[i]
            when {
                ch == '%' -> {
                    while (i < n && stream[i] != '\n' && stream[i] != '\r') i++
                }
                ch == '(' && inTextObject -> {
                    val (decoded, nextIdx) = readPdfLiteralString(stream, i, cmap)
                    pendingStrings += decoded
                    i = nextIdx
                }
                ch == '<' && inTextObject && i + 1 < n && stream[i + 1] != '<' -> {
                    val close = stream.indexOf('>', i + 1)
                    if (close > i) {
                        val hex = stream.substring(i + 1, close).filter { !it.isWhitespace() }
                        pendingStrings += decodePdfHexString(hex, cmap)
                        i = close + 1
                    } else {
                        i++
                    }
                }
                ch == '[' && inTextObject -> {
                    val (arrayText, nextIdx) = readPdfTextArray(stream, i, cmap)
                    pendingStrings += arrayText
                    i = nextIdx
                }
                ch.isLetter() || ch == '\'' || ch == '"' -> {
                    val start = i
                    if (ch == '\'' || ch == '"') {
                        i++
                    } else {
                        while (i < n && (stream[i].isLetterOrDigit() || stream[i] == '*')) i++
                    }
                    when (stream.substring(start, i)) {
                        "BT" -> {
                            inTextObject = true
                            pendingStrings.clear()
                        }
                        "ET" -> {
                            inTextObject = false
                            pendingStrings.clear()
                            if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append('\n')
                        }
                        "Tj", "TJ" -> {
                            if (pendingStrings.isNotEmpty()) {
                                sb.append(pendingStrings.joinToString(""))
                                pendingStrings.clear()
                            }
                        }
                        "'", "\"" -> {
                            if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append('\n')
                            if (pendingStrings.isNotEmpty()) {
                                sb.append(pendingStrings.joinToString(""))
                                pendingStrings.clear()
                            }
                        }
                        "T*", "Td", "TD" -> {
                            if (inTextObject && sb.isNotEmpty() && !sb.endsWith("\n") && !sb.endsWith(" ")) {
                                sb.append('\n')
                            }
                        }
                    }
                }
                else -> i++
            }
        }
        return sb.toString()
            .lines()
            .map { it.replace(Regex("""[ \t]+"""), " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private fun readPdfTextArray(stream: String, startBracket: Int, cmap: Map<Int, String>): Pair<String, Int> {
        val sb = StringBuilder()
        var i = startBracket + 1
        val n = stream.length
        while (i < n && stream[i] != ']') {
            when {
                stream[i] == '(' -> {
                    val (s, next) = readPdfLiteralString(stream, i, cmap)
                    sb.append(s)
                    i = next
                }
                stream[i] == '<' && i + 1 < n && stream[i + 1] != '<' -> {
                    val close = stream.indexOf('>', i + 1)
                    if (close > i) {
                        val hex = stream.substring(i + 1, close).filter { !it.isWhitespace() }
                        sb.append(decodePdfHexString(hex, cmap))
                        i = close + 1
                    } else {
                        i++
                    }
                }
                stream[i] == '-' || stream[i].isDigit() -> {
                    val numStart = i
                    i++
                    while (i < n && (stream[i].isDigit() || stream[i] == '.')) i++
                    val kerning = stream.substring(numStart, i).toDoubleOrNull()
                    if (kerning != null && kerning <= -140.0 && sb.isNotEmpty() && !sb.endsWith(" ")) {
                        sb.append(' ')
                    }
                }
                else -> i++
            }
        }
        return sb.toString() to (if (i < n) i + 1 else n)
    }

    private fun readPdfLiteralString(stream: String, startParen: Int, cmap: Map<Int, String>): Pair<String, Int> {
        val sb = StringBuilder()
        var i = startParen + 1
        val n = stream.length
        var depth = 1
        while (i < n && depth > 0) {
            val c = stream[i]
            when (c) {
                '\\' -> {
                    if (i + 1 >= n) break
                    val next = stream[i + 1]
                    when (next) {
                        'n' -> { sb.append('\n'); i += 2 }
                        'r' -> { sb.append('\r'); i += 2 }
                        't' -> { sb.append('\t'); i += 2 }
                        'b' -> { sb.append('\b'); i += 2 }
                        'f' -> { sb.append('\u000C'); i += 2 }
                        '(', ')', '\\' -> { sb.append(next); i += 2 }
                        '\r' -> { i += if (i + 2 < n && stream[i + 2] == '\n') 3 else 2 }
                        '\n' -> { i += 2 }
                        in '0'..'7' -> {
                            var octEnd = i + 2
                            while (octEnd < n && octEnd < i + 4 && stream[octEnd] in '0'..'7') octEnd++
                            val code = stream.substring(i + 1, octEnd).toIntOrNull(8)
                            if (code != null) {
                                sb.append(cmap[code] ?: code.toChar().toString())
                            }
                            i = octEnd
                        }
                        else -> { sb.append(next); i += 2 }
                    }
                }
                '(' -> {
                    depth++
                    sb.append('(')
                    i++
                }
                ')' -> {
                    depth--
                    if (depth > 0) sb.append(')')
                    i++
                }
                else -> {
                    val code = c.code and 0xFF
                    sb.append(cmap[code] ?: c.toString())
                    i++
                }
            }
        }
        return sb.toString() to i
    }

    private fun decodePdfHexString(hex: String, cmap: Map<Int, String>): String {
        if (hex.isEmpty()) return ""
        val padded = if (hex.length % 2 == 1) hex + "0" else hex
        // Try 2-byte CMap lookup first when length is multiple of 4 and CMap has multi-byte keys
        val has2ByteCmap = cmap.keys.any { it > 0xFF }
        if (has2ByteCmap && padded.length % 4 == 0) {
            val sb = StringBuilder()
            var i = 0
            while (i + 4 <= padded.length) {
                val code = padded.substring(i, i + 4).toIntOrNull(16)
                if (code != null) {
                    sb.append(cmap[code] ?: if (code in 0x20..0x7E) code.toChar().toString() else "")
                }
                i += 4
            }
            if (sb.isNotEmpty()) return sb.toString()
        }
        val sb = StringBuilder()
        var i = 0
        while (i + 2 <= padded.length) {
            val code = padded.substring(i, i + 2).toIntOrNull(16)
            if (code != null) {
                sb.append(cmap[code] ?: if (code in 0x20..0x7E || code == 0x0A || code == 0x09) code.toChar().toString() else "")
            }
            i += 2
        }
        return sb.toString()
    }

    private fun decodeUtf16BeHex(hex: String): String {
        if (hex.length < 2) return ""
        val bytes = ByteArray(hex.length / 2)
        for (i in bytes.indices) {
            bytes[i] = (hex.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: 0).toByte()
        }
        return if (bytes.size == 1) {
            (bytes[0].toInt() and 0xFF).toChar().toString()
        } else {
            String(bytes, StandardCharsets.UTF_16BE)
        }
    }

    private fun countPagesHeuristically(rawLatin: String): Int {
        val explicitPages = Regex("""/Type\s*/Page\b(?!s)""").findAll(rawLatin).count()
        if (explicitPages > 0) return explicitPages
        val countMatch = Regex("""/Count\s+(\d+)""").findAll(rawLatin)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .maxOrNull()
        return countMatch ?: 0
    }
}
