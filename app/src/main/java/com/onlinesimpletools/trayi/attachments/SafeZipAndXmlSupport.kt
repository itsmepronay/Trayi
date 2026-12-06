package com.onlinesimpletools.trayi.attachments

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

sealed interface SafeZipInspection {
    data class Success(val entryNames: List<String>) : SafeZipInspection
    data class Error(val reason: String, val code: String) : SafeZipInspection
}

sealed interface SafeZipExtraction {
    data class Success(val entries: Map<String, ByteArray>) : SafeZipExtraction
    data class Error(val reason: String, val code: String) : SafeZipExtraction
}

/**
 * Decompression-bomb-safe and zip-slip-safe ZIP reader for OOXML (DOCX/XLSX/PPTX), ODT, and EPUB.
 */
object SafeZipReader {

    /**
     * Checks local file header bit 0 (encrypted entry flag) before inflating entries.
     */
    fun hasEncryptedLocalHeader(file: File): Boolean {
        return try {
            FileInputStream(file).use { input ->
                val header = ByteArray(10)
                val read = input.read(header)
                if (read < 8) return false
                // PK\x03\x04 local file header -> general purpose bit flag at offset 6..7
                val isLocalHeader = header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    header[2] == 0x03.toByte() &&
                    header[3] == 0x04.toByte()
                if (!isLocalHeader) return false
                val flags = (header[6].toInt() and 0xFF) or ((header[7].toInt() and 0xFF) shl 8)
                (flags and 0x01) != 0
            }
        } catch (_: Exception) {
            false
        }
    }

    fun inspectEntryNames(file: File, limits: AttachmentLimits): SafeZipInspection {
        if (hasEncryptedLocalHeader(file)) {
            return SafeZipInspection.Error(
                reason = "This archive is encrypted or password-protected.",
                code = "ERR_ENCRYPTED_ZIP",
            )
        }
        val names = mutableListOf<String>()
        return try {
            ZipInputStream(FileInputStream(file)).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                while (entry != null) {
                    if (names.size >= limits.maxZipEntries) {
                        return SafeZipInspection.Error(
                            reason = "Archive contains more than ${limits.maxZipEntries} entries and was blocked for safety.",
                            code = "ERR_ZIP_TOO_MANY_ENTRIES",
                        )
                    }
                    val normalized = validateEntryName(entry.name)
                        ?: return SafeZipInspection.Error(
                            reason = "Archive contains an unsafe file path entry ('${entry.name.take(40)}').",
                            code = "ERR_ZIP_SLIP",
                        )
                    names += normalized
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            if (names.isEmpty()) {
                SafeZipInspection.Error(
                    reason = "Archive is empty or corrupted.",
                    code = "ERR_CORRUPT_ZIP",
                )
            } else {
                SafeZipInspection.Success(names)
            }
        } catch (e: ZipException) {
            val msg = e.message.orEmpty().lowercase()
            if (msg.contains("encrypted") || msg.contains("password")) {
                SafeZipInspection.Error("This document is password-protected / encrypted.", "ERR_ENCRYPTED_ZIP")
            } else {
                SafeZipInspection.Error("The archive structure is corrupted or incomplete.", "ERR_CORRUPT_ZIP")
            }
        } catch (_: Exception) {
            SafeZipInspection.Error("The archive could not be read safely.", "ERR_CORRUPT_ZIP")
        }
    }

    /**
     * Reads selected entries from [file] into bounded byte arrays while enforcing per-entry,
     * total uncompressed byte, entry count, zip-slip, and compression-ratio limits.
     */
    fun readEntries(
        file: File,
        limits: AttachmentLimits,
        predicate: (String) -> Boolean,
    ): SafeZipExtraction {
        if (hasEncryptedLocalHeader(file)) {
            return SafeZipExtraction.Error(
                reason = "This document is encrypted or password-protected.",
                code = "ERR_ENCRYPTED_ZIP",
            )
        }

        val result = linkedMapOf<String, ByteArray>()
        var entryCount = 0
        var totalUncompressed = 0L
        val buffer = ByteArray(8 * 1024)

        return try {
            ZipInputStream(FileInputStream(file)).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                while (entry != null) {
                    entryCount++
                    if (entryCount > limits.maxZipEntries) {
                        return SafeZipExtraction.Error(
                            reason = "Archive exceeds the ${limits.maxZipEntries}-entry safety limit.",
                            code = "ERR_ZIP_BOMB_ENTRIES",
                        )
                    }
                    val safePath = validateEntryName(entry.name)
                        ?: return SafeZipExtraction.Error(
                            reason = "Archive contains an unsafe path traversal entry.",
                            code = "ERR_ZIP_SLIP",
                        )

                    if (!entry.isDirectory && predicate(safePath)) {
                        val out = ByteArrayOutputStream()
                        var entryBytes = 0L
                        while (true) {
                            val read = zis.read(buffer)
                            if (read == -1) break
                            entryBytes += read
                            totalUncompressed += read
                            if (entryBytes > limits.maxZipEntryUncompressedBytes) {
                                return SafeZipExtraction.Error(
                                    reason = "An entry inside this document exceeds the ${formatByteSize(limits.maxZipEntryUncompressedBytes)} safety limit.",
                                    code = "ERR_ZIP_BOMB_ENTRY_SIZE",
                                )
                            }
                            if (totalUncompressed > limits.maxZipTotalUncompressedBytes) {
                                return SafeZipExtraction.Error(
                                    reason = "Decompressed document size exceeds Trayi's ${formatByteSize(limits.maxZipTotalUncompressedBytes)} safety limit.",
                                    code = "ERR_ZIP_BOMB_TOTAL_SIZE",
                                )
                            }
                            out.write(buffer, 0, read)
                        }
                        val compressed = entry.compressedSize
                        if (compressed > 0L && entryBytes > 64 * 1024L &&
                            (entryBytes / compressed) > limits.maxZipCompressionRatio
                        ) {
                            return SafeZipExtraction.Error(
                                reason = "Document compression ratio exceeds safe decompression bounds (potential zip bomb).",
                                code = "ERR_ZIP_BOMB_RATIO",
                            )
                        }
                        result[safePath] = out.toByteArray()
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            SafeZipExtraction.Success(result)
        } catch (e: ZipException) {
            val msg = e.message.orEmpty().lowercase()
            if (msg.contains("encrypted") || msg.contains("password")) {
                SafeZipExtraction.Error("This document is password-protected / encrypted.", "ERR_ENCRYPTED_ZIP")
            } else {
                SafeZipExtraction.Error("This archive appears corrupted or truncated.", "ERR_CORRUPT_ZIP")
            }
        } catch (_: Exception) {
            SafeZipExtraction.Error("This archive could not be parsed safely.", "ERR_CORRUPT_ZIP")
        }
    }

    internal fun validateEntryName(rawName: String?): String? {
        if (rawName.isNullOrBlank()) return null
        val normalized = rawName.replace('\\', '/')
        if (normalized.startsWith("/") || normalized.contains('\u0000')) return null
        val segments = normalized.split('/')
        if (segments.any { it == ".." }) return null
        return normalized.trimStart('/')
    }
}

/**
 * XXE-safe XML Pull Parser wrapper that blocks DTD / external entity resolution.
 */
object SafeXmlParser {

    private val externalEntityPattern = Regex(
        pattern = """<!(ENTITY|DOCTYPE)\b[^>]*(SYSTEM|PUBLIC)""",
        option = RegexOption.IGNORE_CASE,
    )

    fun containsUnsafeExternalEntity(xmlBytes: ByteArray): Boolean {
        val sample = String(xmlBytes, 0, xmlBytes.size.coerceAtMost(32 * 1024), StandardCharsets.UTF_8)
        return externalEntityPattern.containsMatchIn(sample)
    }

    fun newPullParser(xmlBytes: ByteArray, namespaceAware: Boolean = true): XmlPullParser {
        if (containsUnsafeExternalEntity(xmlBytes)) {
            throw SecurityException("XML contains external DTD/ENTITY references which are blocked for security.")
        }
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = namespaceAware
        runCatching { factory.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) }
        runCatching { factory.setFeature("http://xmlpull.org/v1/doc/features.html#process-docdecl", false) }
        val parser = factory.newPullParser()
        parser.setInput(ByteArrayInputStream(xmlBytes), "UTF-8")
        return parser
    }
}
