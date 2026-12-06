package com.onlinesimpletools.trayi.attachments

import com.onlinesimpletools.trayi.core.security.EndpointValidator
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Verified file inspection result produced by combining magic-byte sniffing, container inspection,
 * filename extension checks, and SAF-declared MIME type validation.
 */
sealed interface AttachmentInspectionResult {
    data class Valid(
        val sanitizedFileName: String,
        val extension: String,
        val verifiedMimeType: String,
        val category: AttachmentCategory,
        val warningMessage: String? = null,
    ) : AttachmentInspectionResult

    data class Rejected(
        val sanitizedFileName: String,
        val userMessage: String,
        val diagnosticCode: String,
    ) : AttachmentInspectionResult
}

/**
 * Hardened filename sanitizer and magic-byte/container MIME verifier.
 *
 * Security goals:
 * - Never trust file extensions or caller-supplied MIME strings alone.
 * - Reject executable/binary files (ELF, PE, Mach-O, DEX, Java class, SQLite DB) even if renamed.
 * - Detect mismatched or disguised extensions (e.g. PNG renamed to .txt, or text renamed to .pdf).
 * - Strip path traversal segments and control characters from filenames.
 */
object AttachmentValidatorAndMimeDetector {

    private const val MAX_FILENAME_LENGTH = 120
    private const val HEADER_SNIFF_BYTES = 8192

    private val codeExtensions = setOf(
        "kt", "kts", "java", "py", "js", "jsx", "mjs", "cjs", "ts", "tsx",
        "c", "h", "cpp", "cxx", "cc", "hpp", "hh", "cs", "go", "rs",
        "rb", "php", "swift", "scala", "dart", "lua", "r", "m", "mm",
        "sql", "sh", "bash", "zsh", "fish", "ps1", "bat", "cmd",
        "yaml", "yml", "toml", "ini", "cfg", "conf", "properties",
        "gradle", "env", "gitignore", "dockerignore", "editorconfig",
        "dockerfile", "makefile", "cmake", "css", "scss", "sass", "less",
        "graphql", "gql", "proto", "tf", "hcl", "diff", "patch", "log",
    )

    private val specialCodeFilenames = setOf(
        "dockerfile", "makefile", "cmakelists.txt", "gemfile", "rakefile",
        "podfile", "procfile", "justfile", "vagrantfile", ".gitignore",
        ".env", ".env.example", ".editorconfig",
    )

    private val imageExtensions = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "tif", "tiff", "heic", "heif", "svg",
    )

    private val audioExtensions = setOf(
        "mp3", "wav", "m4a", "aac", "ogg", "oga", "opus", "flac", "amr", "3ga",
    )

    private val videoExtensions = setOf(
        "mp4", "m4v", "webm", "mkv", "mov", "3gp", "3gpp", "avi",
    )

    fun sanitizeFileName(rawName: String?): String {
        val candidate = rawName.orEmpty()
            .replace('\\', '/')
            .substringAfterLast('/')
            .replace("..", "_")
            .filter { ch -> ch.code >= 0x20 && ch != '\u007F' }
            .trim()
            .let { EndpointValidator.redactSecretsInText(it) }
            .replace(Regex("""[<>:"|?*]"""), "_")

        if (candidate.isBlank()) return "attachment"
        return if (candidate.length <= MAX_FILENAME_LENGTH) {
            candidate
        } else {
            val ext = extractExtension(candidate)
            if (ext.isNotEmpty() && ext.length <= 12) {
                val baseMax = (MAX_FILENAME_LENGTH - ext.length - 1).coerceAtLeast(16)
                candidate.substring(0, baseMax) + "." + ext
            } else {
                candidate.take(MAX_FILENAME_LENGTH)
            }
        }
    }

    fun extractExtension(fileName: String): String {
        val clean = fileName.trim()
        val lastDot = clean.lastIndexOf('.')
        if (lastDot <= 0 || lastDot == clean.lastIndex) return ""
        return clean.substring(lastDot + 1).lowercase(Locale.US)
    }

    fun inspectStagedFile(
        file: File,
        rawFileName: String,
        declaredMimeType: String?,
        limits: AttachmentLimits = AttachmentLimits(),
    ): AttachmentInspectionResult {
        val safeName = sanitizeFileName(rawFileName)
        val ext = extractExtension(safeName)
        val normalizedDeclaredMime = declaredMimeType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.US)
            ?.takeIf { it.isNotBlank() && it != "application/octet-stream" }

        if (!file.exists() || !file.isFile) {
            return AttachmentInspectionResult.Rejected(
                sanitizedFileName = safeName,
                userMessage = "The selected file could not be read from temporary storage.",
                diagnosticCode = "ERR_FILE_MISSING",
            )
        }

        val fileSize = file.length()
        if (fileSize <= 0L) {
            return AttachmentInspectionResult.Rejected(
                sanitizedFileName = safeName,
                userMessage = "'$safeName' is empty (0 bytes) and contains no analyzable content.",
                diagnosticCode = "ERR_FILE_EMPTY",
            )
        }

        if (fileSize > limits.maxFileSizeBytes) {
            return AttachmentInspectionResult.Rejected(
                sanitizedFileName = safeName,
                userMessage = "'$safeName' is ${formatByteSize(fileSize)}, which exceeds Trayi's ${formatByteSize(limits.maxFileSizeBytes)} per-file safety limit.",
                diagnosticCode = "ERR_FILE_TOO_LARGE",
            )
        }

        val header = readHeaderBytes(file, HEADER_SNIFF_BYTES)
        if (header.isEmpty()) {
            return AttachmentInspectionResult.Rejected(
                sanitizedFileName = safeName,
                userMessage = "'$safeName' could not be read.",
                diagnosticCode = "ERR_FILE_UNREADABLE",
            )
        }

        // 1. Always reject executable/native binary signatures first
        detectDisallowedExecutable(header)?.let { execLabel ->
            return AttachmentInspectionResult.Rejected(
                sanitizedFileName = safeName,
                userMessage = "'$safeName' is an unsupported binary/executable format ($execLabel) and cannot be attached.",
                diagnosticCode = "ERR_DISALLOWED_BINARY",
            )
        }

        // 2. Check known binary container and media magic signatures
        val magicDetection = sniffBinaryMagic(header, file, ext, normalizedDeclaredMime, limits)
        if (magicDetection != null) {
            if (magicDetection is MagicMatch.Error) {
                return AttachmentInspectionResult.Rejected(
                    sanitizedFileName = safeName,
                    userMessage = magicDetection.message.replace("{FILE}", safeName),
                    diagnosticCode = magicDetection.code,
                )
            }
            val match = magicDetection as MagicMatch.Detected
            val mismatchWarning = buildMismatchWarning(safeName, ext, match.category, match.mimeType)
            return AttachmentInspectionResult.Valid(
                sanitizedFileName = safeName,
                extension = ext,
                verifiedMimeType = match.mimeType,
                category = match.category,
                warningMessage = mismatchWarning ?: match.warning,
            )
        }

        // 3. Reject binary claims where file bytes do NOT match expected binary format (e.g., corrupted/spoofed PDF/DOCX/image)
        if (ext in setOf("pdf", "docx", "xlsx", "pptx", "odt", "epub", "doc", "xls", "ppt", "zip", "apk", "exe", "dmg", "iso", "tar", "gz", "7z", "rar")) {
            return AttachmentInspectionResult.Rejected(
                sanitizedFileName = safeName,
                userMessage = "'$safeName' does not have a valid ${ext.uppercase(Locale.US)} file header. The file may be corrupted, renamed, or unsupported.",
                diagnosticCode = "ERR_INVALID_MAGIC_HEADER",
            )
        }
        if (ext in imageExtensions && ext != "svg") {
            return AttachmentInspectionResult.Rejected(
                sanitizedFileName = safeName,
                userMessage = "'$safeName' does not match a valid ${ext.uppercase(Locale.US)} image header. The file may be corrupted or misnamed.",
                diagnosticCode = "ERR_INVALID_IMAGE_HEADER",
            )
        }
        if (ext in audioExtensions || ext in videoExtensions) {
            return AttachmentInspectionResult.Rejected(
                sanitizedFileName = safeName,
                userMessage = "'$safeName' does not match a recognized audio or video container header. The file may be corrupted or use an unsupported codec container.",
                diagnosticCode = "ERR_INVALID_MEDIA_HEADER",
            )
        }

        // 4. Text-based format verification (ensure it is genuinely text, not an arbitrary binary blob)
        if (!looksLikeText(header)) {
            return AttachmentInspectionResult.Rejected(
                sanitizedFileName = safeName,
                userMessage = "'$safeName' appears to be an unsupported binary file rather than a supported document, media, or text format.",
                diagnosticCode = "ERR_UNSUPPORTED_BINARY",
            )
        }

        return classifyTextFile(safeName, ext, normalizedDeclaredMime, header)
    }

    private fun readHeaderBytes(file: File, maxBytes: Int): ByteArray {
        val len = file.length().coerceAtMost(maxBytes.toLong()).toInt()
        if (len <= 0) return ByteArray(0)
        val buffer = ByteArray(len)
        FileInputStream(file).use { input ->
            var offset = 0
            while (offset < len) {
                val read = input.read(buffer, offset, len - offset)
                if (read <= 0) break
                offset += read
            }
            return if (offset == len) buffer else buffer.copyOf(offset)
        }
    }

    private fun detectDisallowedExecutable(h: ByteArray): String? {
        if (h.size >= 4) {
            // ELF executable / shared library
            if (h[0] == 0x7F.toByte() && h[1] == 0x45.toByte() && h[2] == 0x4C.toByte() && h[3] == 0x46.toByte()) {
                return "ELF binary"
            }
            // Java class file
            if (h[0] == 0xCA.toByte() && h[1] == 0xFE.toByte() && h[2] == 0xBA.toByte() && h[3] == 0xBE.toByte()) {
                return "Java bytecode"
            }
            // Android DEX
            if (h[0] == 0x64.toByte() && h[1] == 0x65.toByte() && h[2] == 0x78.toByte() && h[3] == 0x0A.toByte()) {
                return "Android DEX"
            }
            // Mach-O
            if (
                (h[0] == 0xFE.toByte() && h[1] == 0xED.toByte() && h[2] == 0xFA.toByte() && (h[3] == 0xCE.toByte() || h[3] == 0xCF.toByte())) ||
                ((h[0] == 0xCE.toByte() || h[0] == 0xCF.toByte()) && h[1] == 0xFA.toByte() && h[2] == 0xED.toByte() && h[3] == 0xFE.toByte())
            ) {
                return "Mach-O binary"
            }
        }
        // Windows PE / MZ executable (only when NOT plain text)
        if (h.size >= 64 && h[0] == 0x4D.toByte() && h[1] == 0x5A.toByte() && !looksLikeText(h)) {
            return "Windows executable (PE/MZ)"
        }
        // SQLite database
        if (h.size >= 16 && String(h, 0, 15, StandardCharsets.US_ASCII) == "SQLite format 3") {
            return "SQLite database"
        }
        return null
    }

    private sealed interface MagicMatch {
        data class Detected(
            val mimeType: String,
            val category: AttachmentCategory,
            val warning: String? = null,
        ) : MagicMatch

        data class Error(
            val message: String,
            val code: String,
        ) : MagicMatch
    }

    private fun sniffBinaryMagic(
        h: ByteArray,
        file: File,
        ext: String,
        declaredMime: String?,
        limits: AttachmentLimits,
    ): MagicMatch? {
        // Images
        if (h.size >= 3 && h[0] == 0xFF.toByte() && h[1] == 0xD8.toByte() && h[2] == 0xFF.toByte()) {
            return MagicMatch.Detected("image/jpeg", AttachmentCategory.IMAGE)
        }
        if (h.size >= 8 &&
            h[0] == 0x89.toByte() && h[1] == 0x50.toByte() && h[2] == 0x4E.toByte() && h[3] == 0x47.toByte() &&
            h[4] == 0x0D.toByte() && h[5] == 0x0A.toByte() && h[6] == 0x1A.toByte() && h[7] == 0x0A.toByte()
        ) {
            return MagicMatch.Detected("image/png", AttachmentCategory.IMAGE)
        }
        if (h.size >= 12 && asciiAt(h, 0, "RIFF") && asciiAt(h, 8, "WEBP")) {
            return MagicMatch.Detected("image/webp", AttachmentCategory.IMAGE)
        }
        if (h.size >= 6 && (asciiAt(h, 0, "GIF87a") || asciiAt(h, 0, "GIF89a"))) {
            return MagicMatch.Detected("image/gif", AttachmentCategory.IMAGE)
        }
        if (h.size >= 2 && h[0] == 0x42.toByte() && h[1] == 0x4D.toByte() && !looksLikeText(h)) {
            return MagicMatch.Detected("image/bmp", AttachmentCategory.IMAGE)
        }
        if (h.size >= 4 && (
                (h[0] == 0x49.toByte() && h[1] == 0x49.toByte() && h[2] == 0x2A.toByte() && h[3] == 0x00.toByte()) ||
                    (h[0] == 0x4D.toByte() && h[1] == 0x4D.toByte() && h[2] == 0x00.toByte() && h[3] == 0x2A.toByte())
                )
        ) {
            return MagicMatch.Detected("image/tiff", AttachmentCategory.IMAGE)
        }

        // PDF (%PDF- anywhere in first 1024 bytes per PDF spec)
        val pdfSearchLen = h.size.coerceAtMost(1024)
        val pdfHeaderStr = String(h, 0, pdfSearchLen, StandardCharsets.ISO_8859_1)
        if (pdfHeaderStr.contains("%PDF-")) {
            return MagicMatch.Detected("application/pdf", AttachmentCategory.PDF)
        }

        // RTF ({\rtf)
        val trimmedTextStart = String(h, 0, h.size.coerceAtMost(64), StandardCharsets.ISO_8859_1).trimStart()
        if (trimmedTextStart.startsWith("{\\rtf", ignoreCase = true)) {
            return MagicMatch.Detected("application/rtf", AttachmentCategory.DOCUMENT)
        }

        // ZIP-based office & eBook containers (DOCX, XLSX, PPTX, ODT, EPUB)
        if (h.size >= 4 && h[0] == 0x50.toByte() && h[1] == 0x4B.toByte() &&
            (h[2] == 0x03.toByte() || h[2] == 0x05.toByte() || h[2] == 0x07.toByte())
        ) {
            return classifyZipContainer(file, ext, declaredMime, limits)
        }

        // OLE2 Compound File Binary Format (DOC, XLS, PPT, or encrypted OOXML)
        if (h.size >= 8 &&
            h[0] == 0xD0.toByte() && h[1] == 0xCF.toByte() && h[2] == 0x11.toByte() && h[3] == 0xE0.toByte() &&
            h[4] == 0xA1.toByte() && h[5] == 0xB1.toByte() && h[6] == 0x1A.toByte() && h[7] == 0xE1.toByte()
        ) {
            return classifyOle2Container(file, ext, declaredMime)
        }

        // Audio / Video containers
        if (h.size >= 12 && asciiAt(h, 0, "RIFF") && asciiAt(h, 8, "WAVE")) {
            return MagicMatch.Detected("audio/wav", AttachmentCategory.AUDIO)
        }
        if (h.size >= 4 && asciiAt(h, 0, "fLaC")) {
            return MagicMatch.Detected("audio/flac", AttachmentCategory.AUDIO)
        }
        if (h.size >= 4 && asciiAt(h, 0, "OggS")) {
            val mime = if (ext == "opus") "audio/ogg" else "audio/ogg"
            return MagicMatch.Detected(mime, AttachmentCategory.AUDIO)
        }
        if (h.size >= 3 && asciiAt(h, 0, "ID3")) {
            return MagicMatch.Detected("audio/mpeg", AttachmentCategory.AUDIO)
        }
        if (h.size >= 2 && (h[0].toInt() and 0xFF) == 0xFF &&
            ((h[1].toInt() and 0xE0) == 0xE0) && !looksLikeText(h)
        ) {
            val mime = if (ext == "aac") "audio/aac" else "audio/mpeg"
            return MagicMatch.Detected(mime, AttachmentCategory.AUDIO)
        }

        // ISO Base Media File Format (ftyp): HEIC/HEIF, MP4, M4A, MOV, 3GP
        if (h.size >= 12 && asciiAt(h, 4, "ftyp")) {
            val majorBrand = String(h, 8, 4, StandardCharsets.US_ASCII).lowercase(Locale.US)
            val compatWindow = String(h, 8, (h.size - 8).coerceAtMost(48), StandardCharsets.US_ASCII).lowercase(Locale.US)
            return when {
                majorBrand in setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1") ||
                    compatWindow.contains("heic") || compatWindow.contains("mif1") ->
                    MagicMatch.Detected("image/heic", AttachmentCategory.IMAGE)
                majorBrand == "m4a " || (ext == "m4a" && declaredMime?.startsWith("audio/") != false) ->
                    MagicMatch.Detected("audio/mp4", AttachmentCategory.AUDIO)
                majorBrand == "qt  " || ext == "mov" ->
                    MagicMatch.Detected("video/quicktime", AttachmentCategory.VIDEO)
                majorBrand.startsWith("3gp") || ext in setOf("3gp", "3gpp") ->
                    MagicMatch.Detected("video/3gpp", AttachmentCategory.VIDEO)
                else ->
                    MagicMatch.Detected("video/mp4", AttachmentCategory.VIDEO)
            }
        }

        // EBML (WebM / Matroska MKV)
        if (h.size >= 4 && h[0] == 0x1A.toByte() && h[1] == 0x45.toByte() &&
            h[2] == 0xDF.toByte() && h[3] == 0xA3.toByte()
        ) {
            val ebmlSnippet = String(h, 0, h.size.coerceAtMost(128), StandardCharsets.ISO_8859_1).lowercase(Locale.US)
            return when {
                ebmlSnippet.contains("webm") && (ext == "weba" || declaredMime == "audio/webm") ->
                    MagicMatch.Detected("audio/webm", AttachmentCategory.AUDIO)
                ebmlSnippet.contains("webm") ->
                    MagicMatch.Detected("video/webm", AttachmentCategory.VIDEO)
                else ->
                    MagicMatch.Detected("video/x-matroska", AttachmentCategory.VIDEO)
            }
        }

        // RIFF AVI
        if (h.size >= 12 && asciiAt(h, 0, "RIFF") && asciiAt(h, 8, "AVI ")) {
            return MagicMatch.Detected("video/x-msvideo", AttachmentCategory.VIDEO)
        }

        return null
    }

    private fun classifyZipContainer(
        file: File,
        ext: String,
        declaredMime: String?,
        limits: AttachmentLimits,
    ): MagicMatch {
        val inspection = SafeZipReader.inspectEntryNames(file, limits)
        if (inspection is SafeZipInspection.Error) {
            return MagicMatch.Error(
                message = "'{FILE}' could not be opened safely: ${inspection.reason}",
                code = inspection.code,
            )
        }
        val names = (inspection as SafeZipInspection.Success).entryNames
        val lowerNames = names.map { it.lowercase(Locale.US) }.toSet()

        return when {
            lowerNames.any { it == "word/document.xml" } ->
                MagicMatch.Detected(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    AttachmentCategory.DOCUMENT,
                )
            lowerNames.any { it == "xl/workbook.xml" } ->
                MagicMatch.Detected(
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    AttachmentCategory.SPREADSHEET,
                )
            lowerNames.any { it == "ppt/presentation.xml" } ->
                MagicMatch.Detected(
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                    AttachmentCategory.PRESENTATION,
                )
            lowerNames.contains("meta-inf/container.xml") &&
                (ext == "epub" || declaredMime == "application/epub+zip" || lowerNames.any { it.endsWith(".opf") || it == "mimetype" }) ->
                MagicMatch.Detected("application/epub+zip", AttachmentCategory.DOCUMENT)
            lowerNames.contains("content.xml") &&
                (ext == "odt" || declaredMime == "application/vnd.oasis.opendocument.text" || lowerNames.contains("mimetype")) ->
                MagicMatch.Detected("application/vnd.oasis.opendocument.text", AttachmentCategory.DOCUMENT)
            lowerNames.contains("androidmanifest.xml") ->
                MagicMatch.Error(
                    message = "'{FILE}' is an Android APK package, which is not a supported chat attachment format.",
                    code = "ERR_DISALLOWED_ARCHIVE",
                )
            else ->
                MagicMatch.Error(
                    message = "'{FILE}' is a generic ZIP archive rather than a supported DOCX, XLSX, PPTX, ODT, or EPUB document. Extract the files you want to analyze and attach them directly.",
                    code = "ERR_UNSUPPORTED_ARCHIVE",
                )
        }
    }

    private fun classifyOle2Container(
        file: File,
        ext: String,
        declaredMime: String?,
    ): MagicMatch {
        val streams = Ole2CompoundFileReader.listTopLevelStreamNames(file)
            ?: return MagicMatch.Error(
                message = "'{FILE}' has a legacy Office container header, but its internal directory structure appears corrupted.",
                code = "ERR_CORRUPT_OLE2",
            )
        val lower = streams.map { it.lowercase(Locale.US) }.toSet()

        if (lower.contains("encryptedpackage") || lower.contains("encryptioninfo")) {
            return MagicMatch.Error(
                message = "'{FILE}' is password-protected / encrypted. Remove password protection before attaching it so Trayi can read its contents.",
                code = "ERR_ENCRYPTED_FILE",
            )
        }
        return when {
            lower.contains("worddocument") ->
                MagicMatch.Detected("application/msword", AttachmentCategory.DOCUMENT)
            lower.contains("workbook") || lower.contains("book") ->
                MagicMatch.Detected("application/vnd.ms-excel", AttachmentCategory.SPREADSHEET)
            lower.contains("powerpoint document") ->
                MagicMatch.Detected("application/vnd.ms-powerpoint", AttachmentCategory.PRESENTATION)
            ext == "doc" || declaredMime == "application/msword" ->
                MagicMatch.Detected("application/msword", AttachmentCategory.DOCUMENT)
            ext == "xls" || declaredMime == "application/vnd.ms-excel" ->
                MagicMatch.Detected("application/vnd.ms-excel", AttachmentCategory.SPREADSHEET)
            ext == "ppt" || declaredMime == "application/vnd.ms-powerpoint" ->
                MagicMatch.Detected("application/vnd.ms-powerpoint", AttachmentCategory.PRESENTATION)
            else ->
                MagicMatch.Error(
                    message = "'{FILE}' is an unrecognized legacy compound binary file. Supported legacy Office formats are DOC, XLS, and PPT.",
                    code = "ERR_UNSUPPORTED_OLE2",
                )
        }
    }

    private fun classifyTextFile(
        safeName: String,
        ext: String,
        declaredMime: String?,
        header: ByteArray,
    ): AttachmentInspectionResult {
        val sampleText = decodeSampleText(header).trimStart('\uFEFF').trimStart()
        val lowerSample = sampleText.take(512).lowercase(Locale.US)
        val lowerName = safeName.lowercase(Locale.US)

        return when {
            ext == "svg" || declaredMime == "image/svg+xml" ||
                lowerSample.startsWith("<svg") || (lowerSample.startsWith("<?xml") && lowerSample.contains("<svg")) ->
                AttachmentInspectionResult.Valid(safeName, ext, "image/svg+xml", AttachmentCategory.DOCUMENT)

            ext in setOf("html", "htm", "xhtml") || declaredMime in setOf("text/html", "application/xhtml+xml") ||
                lowerSample.startsWith("<!doctype html") || lowerSample.startsWith("<html") ->
                AttachmentInspectionResult.Valid(safeName, ext, "text/html", AttachmentCategory.DOCUMENT)

            ext in setOf("xml", "xsd", "xsl", "plist", "pom") || declaredMime in setOf("application/xml", "text/xml") ||
                lowerSample.startsWith("<?xml") ->
                AttachmentInspectionResult.Valid(safeName, ext, "application/xml", AttachmentCategory.DOCUMENT)

            ext == "csv" || declaredMime == "text/csv" ->
                AttachmentInspectionResult.Valid(safeName, ext, "text/csv", AttachmentCategory.SPREADSHEET)

            ext == "tsv" || declaredMime == "text/tab-separated-values" ->
                AttachmentInspectionResult.Valid(safeName, ext, "text/tab-separated-values", AttachmentCategory.SPREADSHEET)

            ext == "json" || declaredMime == "application/json" ->
                AttachmentInspectionResult.Valid(safeName, ext, "application/json", AttachmentCategory.DATA)

            ext in setOf("jsonl", "ndjson") || declaredMime == "application/x-ndjson" ->
                AttachmentInspectionResult.Valid(safeName, ext, "application/x-ndjson", AttachmentCategory.DATA)

            ext in setOf("md", "markdown", "mdx") || declaredMime == "text/markdown" ->
                AttachmentInspectionResult.Valid(safeName, ext, "text/markdown", AttachmentCategory.DOCUMENT)

            ext == "rtf" ->
                AttachmentInspectionResult.Rejected(
                    sanitizedFileName = safeName,
                    userMessage = "'$safeName' does not start with a valid RTF header (\\rtf). The file may be corrupted or plain text.",
                    diagnosticCode = "ERR_INVALID_RTF",
                )

            ext in codeExtensions || lowerName in specialCodeFilenames ->
                AttachmentInspectionResult.Valid(safeName, ext, codeMimeForExtension(ext), AttachmentCategory.CODE)

            ext in setOf("txt", "text", "rst", "org", "adoc", "") || declaredMime?.startsWith("text/") == true ->
                AttachmentInspectionResult.Valid(safeName, ext, "text/plain", AttachmentCategory.TEXT)

            else ->
                // Verified valid UTF-8/text with an uncommon extension -> safely treat as plain text with a clear note
                AttachmentInspectionResult.Valid(
                    sanitizedFileName = safeName,
                    extension = ext,
                    verifiedMimeType = "text/plain",
                    category = AttachmentCategory.TEXT,
                    warningMessage = "Unrecognized extension '.$ext' verified as plain text.",
                )
        }
    }

    private fun buildMismatchWarning(
        fileName: String,
        ext: String,
        actualCategory: AttachmentCategory,
        actualMime: String,
    ): String? {
        if (ext.isEmpty()) return null
        val mismatch = when (actualCategory) {
            AttachmentCategory.IMAGE -> ext !in imageExtensions
            AttachmentCategory.PDF -> ext != "pdf"
            AttachmentCategory.SPREADSHEET -> ext !in setOf("xlsx", "xls", "csv", "tsv")
            AttachmentCategory.PRESENTATION -> ext !in setOf("pptx", "ppt")
            AttachmentCategory.AUDIO -> ext !in audioExtensions && ext !in videoExtensions
            AttachmentCategory.VIDEO -> ext !in videoExtensions && ext !in audioExtensions
            AttachmentCategory.DOCUMENT -> ext !in setOf("docx", "doc", "rtf", "odt", "epub", "html", "htm", "xml", "md", "txt", "svg")
            else -> false
        }
        return if (mismatch) {
            "Extension '.$ext' did not match file content; verified as $actualMime (${actualCategory.displayLabel})."
        } else {
            null
        }
    }

    private fun codeMimeForExtension(ext: String): String = when (ext) {
        "kt", "kts" -> "text/x-kotlin"
        "java" -> "text/x-java-source"
        "py" -> "text/x-python"
        "js", "jsx", "mjs", "cjs" -> "text/javascript"
        "ts", "tsx" -> "text/typescript"
        "sql" -> "application/sql"
        "yaml", "yml" -> "application/yaml"
        "css" -> "text/css"
        "sh", "bash", "zsh" -> "text/x-shellscript"
        else -> "text/plain"
    }

    internal fun looksLikeText(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        // Allow UTF-16 BOM text files
        if (bytes.size >= 2 && (
                (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
                    (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
                )
        ) {
            return true
        }
        var controlBytes = 0
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if (v == 0) return false // NUL byte strongly indicates binary
            if (v < 0x20 && v != 0x09 && v != 0x0A && v != 0x0D && v != 0x0C) {
                controlBytes++
            }
        }
        return controlBytes.toDouble() / bytes.size.toDouble() < 0.02
    }

    internal fun decodeSampleText(bytes: ByteArray): String {
        return when {
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
            bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() ->
                String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
            else -> String(bytes, StandardCharsets.UTF_8)
        }
    }

    private fun asciiAt(bytes: ByteArray, offset: Int, expected: String): Boolean {
        if (bytes.size < offset + expected.length) return false
        for (i in expected.indices) {
            if (bytes[offset + i].toInt().toChar() != expected[i]) return false
        }
        return true
    }
}
