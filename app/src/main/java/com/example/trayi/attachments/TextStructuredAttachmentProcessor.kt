package com.example.trayi.attachments

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.Moshi
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import org.xmlpull.v1.XmlPullParser

/**
 * Extracts bounded, structured text from plain text, Markdown, source code, config/log files,
 * CSV/TSV tables, JSON/JSONL, HTML/XHTML, XML/SVG, and RTF documents.
 */
object TextStructuredAttachmentProcessor {

    private val moshi = Moshi.Builder().build()
    private val anyJsonAdapter: JsonAdapter<Any> = moshi.adapter(Any::class.java).indent("  ")

    private val potentialSecretLinePattern = Regex(
        pattern = """(?i)(api[_\-]?key|secret[_\-]?key|private[_\-]?key|password|bearer\s+[A-Za-z0-9._\-]{12,}|sk-[A-Za-z0-9_\-]{16,}|AIza[0-9A-Za-z\-_]{20,})""",
    )

    fun process(
        file: File,
        inspection: AttachmentInspectionResult.Valid,
        limits: AttachmentLimits,
    ): ProcessedAttachmentResult {
        val rawBytes = try {
            readBoundedBytes(file, limits.maxFileSizeBytes)
        } catch (e: Exception) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "Could not read '${inspection.sanitizedFileName}': ${e.message ?: "I/O error"}.",
                diagnosticCode = "ERR_READ_FAILED",
            )
        }

        // Security check: XML/SVG external entities blocked before parsing
        if (inspection.verifiedMimeType in setOf("application/xml", "text/xml", "image/svg+xml") &&
            SafeXmlParser.containsUnsafeExternalEntity(rawBytes)
        ) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' contains external XML DTD/ENTITY declarations, which Trayi blocks for security.",
                diagnosticCode = "ERR_XXE_BLOCKED",
            )
        }

        val text = AttachmentValidatorAndMimeDetector.decodeSampleText(rawBytes)

        val extraction: TextExtractionOutcome = when (inspection.verifiedMimeType) {
            "application/rtf", "text/rtf" -> extractRtf(text, limits)
            "text/csv" -> extractDelimitedTable(text, delimiter = ',', label = "CSV", limits = limits)
            "text/tab-separated-values" -> extractDelimitedTable(text, delimiter = '\t', label = "TSV", limits = limits)
            "application/json" -> extractJson(text, limits)
            "application/x-ndjson" -> extractJsonLines(text, limits)
            "text/html", "application/xhtml+xml" -> extractHtml(text, limits)
            "application/xml", "text/xml" -> extractXml(rawBytes, text, limits)
            "image/svg+xml" -> extractSvg(rawBytes, text, limits)
            else -> extractPlainOrCodeText(text, inspection, limits)
        }

        if (extraction is TextExtractionOutcome.Error) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}': ${extraction.message}",
                diagnosticCode = extraction.code,
            )
        }

        val ok = extraction as TextExtractionOutcome.Success
        val secretWarning = if (
            (inspection.category == AttachmentCategory.CODE || inspection.category == AttachmentCategory.TEXT || inspection.category == AttachmentCategory.DATA) &&
            (inspection.sanitizedFileName.contains(".env", ignoreCase = true) || potentialSecretLinePattern.containsMatchIn(ok.text.take(16_000)))
        ) {
            "This file may contain credentials or secret tokens. Review before sending to a cloud provider."
        } else {
            null
        }

        val combinedWarning = listOfNotNull(inspection.warningMessage, ok.warning, secretWarning)
            .joinToString(" ")
            .ifBlank { null }

        return ProcessedAttachmentResult.Success(
            verifiedMimeType = inspection.verifiedMimeType,
            category = inspection.category,
            managedFilePath = file.absolutePath,
            sizeBytes = file.length(),
            extractedText = ok.text,
            isTruncated = ok.isTruncated,
            truncationNote = ok.truncationNote,
            warningMessage = combinedWarning,
        )
    }

    internal sealed interface TextExtractionOutcome {
        data class Success(
            val text: String,
            val isTruncated: Boolean = false,
            val truncationNote: String? = null,
            val warning: String? = null,
        ) : TextExtractionOutcome

        data class Error(
            val message: String,
            val code: String,
        ) : TextExtractionOutcome
    }

    private fun extractPlainOrCodeText(
        raw: String,
        inspection: AttachmentInspectionResult.Valid,
        limits: AttachmentLimits,
    ): TextExtractionOutcome {
        val normalized = raw.replace("\r\n", "\n").replace("\r", "\n")
        val trimmed = truncateWithNote(normalized, limits.maxExtractedCharsPerFile, "characters")
        val finalContent = if (inspection.category == AttachmentCategory.CODE) {
            val lang = inspection.extension.ifBlank { "text" }
            "```$lang\n${trimmed.text}\n```"
        } else {
            trimmed.text
        }
        return TextExtractionOutcome.Success(
            text = finalContent,
            isTruncated = trimmed.isTruncated,
            truncationNote = trimmed.note,
        )
    }

    private fun extractJson(raw: String, limits: AttachmentLimits): TextExtractionOutcome {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return TextExtractionOutcome.Error("JSON file is empty.", "ERR_EMPTY_JSON")
        }
        val formatted = try {
            val parsed = anyJsonAdapter.fromJson(trimmed)
                ?: return TextExtractionOutcome.Error("JSON file does not contain a valid JSON value.", "ERR_INVALID_JSON")
            anyJsonAdapter.toJson(parsed)
        } catch (e: Exception) {
            return TextExtractionOutcome.Error(
                "Invalid JSON syntax (${e.message?.take(120) ?: "parse error"}).",
                "ERR_INVALID_JSON",
            )
        }
        val bounded = truncateWithNote(formatted, limits.maxExtractedCharsPerFile, "characters of JSON")
        return TextExtractionOutcome.Success(
            text = "```json\n${bounded.text}\n```",
            isTruncated = bounded.isTruncated,
            truncationNote = bounded.note,
        )
    }

    private fun extractJsonLines(raw: String, limits: AttachmentLimits): TextExtractionOutcome {
        val lines = raw.replace("\r\n", "\n").replace("\r", "\n")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (lines.isEmpty()) {
            return TextExtractionOutcome.Error("JSONL file is empty.", "ERR_EMPTY_JSONL")
        }
        val sb = StringBuilder()
        var validCount = 0
        var invalidCount = 0
        var truncated = false
        val maxRecords = limits.maxSpreadsheetRowsPerSheet
        for ((index, line) in lines.withIndex()) {
            if (index >= maxRecords) {
                truncated = true
                break
            }
            try {
                val parsed = anyJsonAdapter.fromJson(line)
                if (parsed != null || line == "null") {
                    validCount++
                } else {
                    invalidCount++
                }
            } catch (_: Exception) {
                invalidCount++
            }
            if (sb.length + line.length + 2 > limits.maxExtractedCharsPerFile) {
                truncated = true
                break
            }
            sb.append(line).append('\n')
        }
        if (validCount == 0 && invalidCount > 0) {
            return TextExtractionOutcome.Error("None of the inspected lines contained valid JSON.", "ERR_INVALID_JSONL")
        }
        val note = if (truncated) {
            "Showing first $validCount of ${lines.size} JSONL records (bounded by attachment limits)."
        } else {
            null
        }
        val warning = if (invalidCount > 0) "$invalidCount malformed JSONL line(s) encountered." else null
        return TextExtractionOutcome.Success(
            text = "```jsonl\n${sb.toString().trimEnd()}\n```",
            isTruncated = truncated,
            truncationNote = note,
            warning = warning,
        )
    }

    internal fun extractDelimitedTable(
        raw: String,
        delimiter: Char,
        label: String,
        limits: AttachmentLimits,
    ): TextExtractionOutcome {
        val rows = parseDelimitedRows(
            raw = raw,
            delimiter = delimiter,
            maxRows = limits.maxSpreadsheetRowsPerSheet + 1,
            maxCols = limits.maxSpreadsheetColsPerSheet + 1,
        )
        if (rows.rows.isEmpty()) {
            return TextExtractionOutcome.Error("$label file contains no readable rows.", "ERR_EMPTY_TABLE")
        }

        val sb = StringBuilder()
        sb.append("$label Table (${rows.totalRowsSeen} rows inspected")
        if (rows.rowsTruncated) sb.append(", truncated to ${limits.maxSpreadsheetRowsPerSheet} rows")
        if (rows.colsTruncated) sb.append(", columns capped at ${limits.maxSpreadsheetColsPerSheet}")
        sb.append("):\n\n")

        val colCount = rows.rows.maxOf { it.size }.coerceIn(1, limits.maxSpreadsheetColsPerSheet)
        var charTruncated = false
        for ((rowIdx, row) in rows.rows.withIndex()) {
            val padded = (0 until colCount).map { col ->
                row.getOrElse(col) { "" }
                    .replace('\n', ' ')
                    .replace('\r', ' ')
                    .replace("|", "\\|")
                    .trim()
                    .take(160)
            }
            val line = "| " + padded.joinToString(" | ") + " |\n"
            if (sb.length + line.length > limits.maxExtractedCharsPerFile) {
                charTruncated = true
                break
            }
            sb.append(line)
            if (rowIdx == 0) {
                val sep = "| " + List(colCount) { "---" }.joinToString(" | ") + " |\n"
                if (sb.length + sep.length <= limits.maxExtractedCharsPerFile) {
                    sb.append(sep)
                }
            }
        }

        val isTruncated = rows.rowsTruncated || rows.colsTruncated || charTruncated
        val note = if (isTruncated) {
            buildString {
                append("$label truncated for safety: ")
                val parts = mutableListOf<String>()
                if (rows.rowsTruncated) parts += "row cap ${limits.maxSpreadsheetRowsPerSheet}"
                if (rows.colsTruncated) parts += "column cap ${limits.maxSpreadsheetColsPerSheet}"
                if (charTruncated) parts += "character cap ${limits.maxExtractedCharsPerFile}"
                append(parts.joinToString(", "))
                append('.')
            }
        } else {
            null
        }
        return TextExtractionOutcome.Success(
            text = sb.toString().trimEnd(),
            isTruncated = isTruncated,
            truncationNote = note,
        )
    }

    private data class ParsedDelimitedResult(
        val rows: List<List<String>>,
        val totalRowsSeen: Int,
        val rowsTruncated: Boolean,
        val colsTruncated: Boolean,
    )

    private fun parseDelimitedRows(
        raw: String,
        delimiter: Char,
        maxRows: Int,
        maxCols: Int,
    ): ParsedDelimitedResult {
        val rows = mutableListOf<List<String>>()
        var currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var rowsTruncated = false
        var colsTruncated = false
        var i = 0
        val len = raw.length

        fun finishRow() {
            if (currentRow.isNotEmpty() || field.isNotEmpty()) {
                if (currentRow.size < maxCols - 1) {
                    currentRow.add(field.toString())
                } else {
                    colsTruncated = true
                }
                field.setLength(0)
                if (currentRow.any { it.isNotBlank() }) {
                    if (rows.size < maxRows - 1) {
                        rows.add(currentRow)
                    } else {
                        rowsTruncated = true
                    }
                }
                currentRow = mutableListOf()
            }
        }

        while (i < len) {
            val ch = raw[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < len && raw[i + 1] == '"') {
                        field.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> if (field.isEmpty()) inQuotes = true else field.append(ch)
                    delimiter -> {
                        if (currentRow.size < maxCols - 1) {
                            currentRow.add(field.toString())
                        } else {
                            colsTruncated = true
                        }
                        field.setLength(0)
                    }
                    '\r' -> {
                        if (i + 1 < len && raw[i + 1] == '\n') i++
                        finishRow()
                        if (rowsTruncated) break
                    }
                    '\n' -> {
                        finishRow()
                        if (rowsTruncated) break
                    }
                    else -> field.append(ch)
                }
            }
            i++
        }
        if (!rowsTruncated) {
            finishRow()
        }
        return ParsedDelimitedResult(
            rows = rows,
            totalRowsSeen = rows.size,
            rowsTruncated = rowsTruncated,
            colsTruncated = colsTruncated,
        )
    }

    private fun extractHtml(raw: String, limits: AttachmentLimits): TextExtractionOutcome {
        // Strip script, style, noscript, head comments without ever executing HTML
        var cleaned = raw
            .replace(Regex("""(?is)<!--.*?-->"""), " ")
            .replace(Regex("""(?is)<(script|style|noscript|template)[^>]*>.*?</\1>"""), "\n")
            .replace(Regex("""(?i)<(br|/p|/div|/h[1-6]|/li|/tr|/section|/article|/header|/footer)[^>]*>"""), "\n")
            .replace(Regex("""(?i)<(td|th)[^>]*>"""), " | ")
            .replace(Regex("""(?s)<[^>]+>"""), " ")
        cleaned = decodeHtmlEntities(cleaned)
            .lines()
            .map { it.replace(Regex("""[ \t]+"""), " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")

        if (cleaned.isBlank()) {
            return TextExtractionOutcome.Error("HTML document contained no readable text content.", "ERR_EMPTY_HTML")
        }
        val bounded = truncateWithNote(cleaned, limits.maxExtractedCharsPerFile, "characters of HTML text")
        return TextExtractionOutcome.Success(
            text = bounded.text,
            isTruncated = bounded.isTruncated,
            truncationNote = bounded.note,
        )
    }

    private fun extractXml(rawBytes: ByteArray, rawText: String, limits: AttachmentLimits): TextExtractionOutcome {
        // Validate well-formedness safely without DTD/XXE
        try {
            val parser = SafeXmlParser.newPullParser(rawBytes, namespaceAware = false)
            var event = parser.eventType
            var elementCount = 0
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    elementCount++
                    if (elementCount > 50_000) break
                }
                event = parser.next()
            }
        } catch (e: SecurityException) {
            return TextExtractionOutcome.Error(e.message ?: "Blocked unsafe XML entity.", "ERR_XXE_BLOCKED")
        } catch (e: Exception) {
            return TextExtractionOutcome.Error(
                "Malformed XML document (${e.message?.take(100) ?: "parse error"}).",
                "ERR_INVALID_XML",
            )
        }
        val normalized = rawText.replace("\r\n", "\n").replace("\r", "\n")
        val bounded = truncateWithNote(normalized, limits.maxExtractedCharsPerFile, "characters of XML")
        return TextExtractionOutcome.Success(
            text = "```xml\n${bounded.text}\n```",
            isTruncated = bounded.isTruncated,
            truncationNote = bounded.note,
        )
    }

    private fun extractSvg(rawBytes: ByteArray, rawText: String, limits: AttachmentLimits): TextExtractionOutcome {
        // Treat SVG as structured vector XML (never execute embedded scripts)
        val sanitized = rawText
            .replace(Regex("""(?is)<script[^>]*>.*?</script>"""), "<!-- script removed -->")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        val xmlCheck = extractXml(rawBytes, sanitized, limits)
        return when (xmlCheck) {
            is TextExtractionOutcome.Error -> xmlCheck
            is TextExtractionOutcome.Success -> xmlCheck.copy(
                warning = "SVG analyzed as structured vector XML source (embedded scripts stripped).",
            )
        }
    }

    /**
     * Pure-Kotlin RTF text extractor that skips non-content groups (`\fonttbl`, `\colortbl`,
     * `\stylesheet`, `\pict`, `\info`, `\*`) and decodes `\par`, `\tab`, `\uN`, and `\'hh` escapes.
     */
    internal fun extractRtf(raw: String, limits: AttachmentLimits): TextExtractionOutcome {
        if (!raw.trimStart().startsWith("{\\rtf", ignoreCase = true)) {
            return TextExtractionOutcome.Error("Not a valid RTF document.", "ERR_INVALID_RTF")
        }
        val skipDestinations = setOf(
            "fonttbl", "colortbl", "stylesheet", "info", "pict", "object",
            "header", "footer", "headerl", "headerr", "headerf", "footerl", "footerr", "footerf",
            "fldinst", "datastore", "themedata", "colorschememapping", "latentstyles", "xmlnstbl",
        )
        val out = StringBuilder()
        var depth = 0
        var skipDepth = Int.MAX_VALUE
        var ucSkip = 1
        var i = 0
        val n = raw.length

        while (i < n && out.length < limits.maxExtractedCharsPerFile + 256) {
            val ch = raw[i]
            when (ch) {
                '{' -> {
                    depth++
                    i++
                }
                '}' -> {
                    if (depth == skipDepth) {
                        skipDepth = Int.MAX_VALUE
                    }
                    depth = (depth - 1).coerceAtLeast(0)
                    i++
                }
                '\\' -> {
                    if (i + 1 >= n) break
                    val next = raw[i + 1]
                    when {
                        next == '\\' || next == '{' || next == '}' -> {
                            if (depth < skipDepth) out.append(next)
                            i += 2
                        }
                        next == '*' -> {
                            if (depth < skipDepth) skipDepth = depth
                            i += 2
                        }
                        next == '\'' && i + 3 < n -> {
                            val hex = raw.substring(i + 2, i + 4)
                            val code = hex.toIntOrNull(16)
                            if (code != null && depth < skipDepth) {
                                out.append(code.toChar())
                            }
                            i += 4
                        }
                        next == '~' -> {
                            if (depth < skipDepth) out.append(' ')
                            i += 2
                        }
                        next == '\n' || next == '\r' -> {
                            if (depth < skipDepth) out.append('\n')
                            i += 2
                        }
                        next.isLetter() -> {
                            var j = i + 1
                            while (j < n && raw[j].isLetter()) j++
                            val word = raw.substring(i + 1, j).lowercase(Locale.US)
                            var k = j
                            if (k < n && (raw[k] == '-' || raw[k].isDigit())) {
                                k++
                                while (k < n && raw[k].isDigit()) k++
                            }
                            val param = raw.substring(j, k).toIntOrNull()
                            if (k < n && raw[k] == ' ') k++

                            if (word in skipDestinations) {
                                if (depth < skipDepth) skipDepth = depth
                            } else if (depth < skipDepth) {
                                when (word) {
                                    "par", "line" -> out.append('\n')
                                    "tab" -> out.append('\t')
                                    "cell" -> out.append(" | ")
                                    "row" -> out.append('\n')
                                    "emdash" -> out.append('—')
                                    "endash" -> out.append('–')
                                    "lquote", "rquote" -> out.append('\'')
                                    "ldblquote", "rdblquote" -> out.append('"')
                                    "uc" -> if (param != null && param in 0..8) ucSkip = param
                                    "u" -> {
                                        if (param != null) {
                                            val codePoint = if (param < 0) param + 65536 else param
                                            out.append(codePoint.toChar())
                                            // Skip fallback ANSI chars following \uN
                                            var skipped = 0
                                            while (skipped < ucSkip && k < n && raw[k] != '{' && raw[k] != '}') {
                                                if (raw[k] == '\\' && k + 3 < n && raw[k + 1] == '\'') {
                                                    k += 4
                                                } else {
                                                    k++
                                                }
                                                skipped++
                                            }
                                        }
                                    }
                                }
                            }
                            i = k
                        }
                        else -> i += 2
                    }
                }
                '\r', '\n' -> i++
                else -> {
                    if (depth < skipDepth) out.append(ch)
                    i++
                }
            }
        }

        val cleaned = out.toString()
            .lines()
            .map { it.trimEnd() }
            .joinToString("\n")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
        if (cleaned.isEmpty()) {
            return TextExtractionOutcome.Error("RTF document contained no extractable text.", "ERR_EMPTY_RTF")
        }
        val bounded = truncateWithNote(cleaned, limits.maxExtractedCharsPerFile, "characters of RTF text")
        return TextExtractionOutcome.Success(
            text = bounded.text,
            isTruncated = bounded.isTruncated,
            truncationNote = bounded.note,
        )
    }

    internal data class TruncatedText(
        val text: String,
        val isTruncated: Boolean,
        val note: String?,
    )

    internal fun truncateWithNote(text: String, maxChars: Int, unitLabel: String): TruncatedText {
        if (text.length <= maxChars) {
            return TruncatedText(text = text, isTruncated = false, note = null)
        }
        return TruncatedText(
            text = text.substring(0, maxChars).trimEnd() + "\n\n[... content truncated after $maxChars $unitLabel ...]",
            isTruncated = true,
            note = "Truncated to $maxChars of ${text.length} $unitLabel to stay within context and payload bounds.",
        )
    }

    internal fun decodeHtmlEntities(input: String): String {
        val numericDecoded = Regex("""&#(x?[0-9A-Fa-f]+);""").replace(input) { match ->
            val raw = match.groupValues[1]
            val code = if (raw.startsWith("x", ignoreCase = true)) {
                raw.drop(1).toIntOrNull(16)
            } else {
                raw.toIntOrNull(10)
            }
            if (code != null && code in 1..0x10FFFF) {
                runCatching { String(Character.toChars(code)) }.getOrDefault(match.value)
            } else {
                match.value
            }
        }
        return numericDecoded
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
    }

    private fun readBoundedBytes(file: File, maxBytes: Long): ByteArray {
        val length = file.length()
        if (length > maxBytes) {
            throw AttachmentOversizedException("File exceeds ${formatByteSize(maxBytes)} limit.")
        }
        FileInputStream(file).use { input ->
            return input.readBytes()
        }
    }
}
