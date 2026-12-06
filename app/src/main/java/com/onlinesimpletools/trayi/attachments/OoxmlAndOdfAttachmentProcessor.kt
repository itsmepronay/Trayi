package com.onlinesimpletools.trayi.attachments

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import org.xmlpull.v1.XmlPullParser

/**
 * Extracts structured text from ZIP-based OpenXML, OpenDocument, and eBook formats:
 * - DOCX (headings, paragraphs, lists, tables, footnotes)
 * - XLSX (sheet names, shared strings, sparse cells, headers, rows & columns with limits)
 * - PPTX (ordered slides, titles, bullets, tables, speaker notes)
 * - ODT  (OpenDocument headings, paragraphs, tables)
 * - EPUB (OPF spine order, metadata, chapter XHTML text)
 *
 * Uses [SafeZipReader] and [SafeXmlParser] to prevent zip bombs, zip-slip, and XXE attacks.
 */
object OoxmlAndOdfAttachmentProcessor {

    fun process(
        file: File,
        inspection: AttachmentInspectionResult.Valid,
        limits: AttachmentLimits,
    ): ProcessedAttachmentResult {
        return when (inspection.verifiedMimeType) {
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ->
                processDocx(file, inspection, limits)
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" ->
                processXlsx(file, inspection, limits)
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" ->
                processPptx(file, inspection, limits)
            "application/vnd.oasis.opendocument.text" ->
                processOdt(file, inspection, limits)
            "application/epub+zip" ->
                processEpub(file, inspection, limits)
            else -> ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is not a supported ZIP document format.",
                diagnosticCode = "ERR_UNSUPPORTED_ZIP_DOC",
            )
        }
    }

    private fun processDocx(
        file: File,
        inspection: AttachmentInspectionResult.Valid,
        limits: AttachmentLimits,
    ): ProcessedAttachmentResult {
        val extracted = SafeZipReader.readEntries(file, limits) { path ->
            val lower = path.lowercase(Locale.US)
            lower == "word/document.xml" ||
                lower == "word/footnotes.xml" ||
                lower == "word/endnotes.xml" ||
                (lower.startsWith("word/header") && lower.endsWith(".xml")) ||
                (lower.startsWith("word/footer") && lower.endsWith(".xml"))
        }
        if (extracted is SafeZipExtraction.Error) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}': ${extracted.reason}",
                diagnosticCode = extracted.code,
            )
        }
        val entries = (extracted as SafeZipExtraction.Success).entries
        val docBytes = entries.entries.firstOrNull { it.key.equals("word/document.xml", ignoreCase = true) }?.value
            ?: return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is missing word/document.xml and appears corrupted.",
                diagnosticCode = "ERR_CORRUPT_DOCX",
            )

        val sb = StringBuilder()
        try {
            parseWordXml(docBytes, sb, limits.maxExtractedCharsPerFile + 512)
            entries.entries
                .filter { it.key.equals("word/footnotes.xml", ignoreCase = true) }
                .forEach { (_, bytes) ->
                    val fnSb = StringBuilder()
                    parseWordXml(bytes, fnSb, 8_000)
                    val fnText = fnSb.toString().trim()
                    if (fnText.isNotEmpty() && sb.length < limits.maxExtractedCharsPerFile) {
                        sb.append("\n\n--- Footnotes ---\n").append(fnText)
                    }
                }
        } catch (e: Exception) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' could not be parsed as DOCX (${e.message?.take(100) ?: "XML error"}).",
                diagnosticCode = "ERR_PARSE_DOCX",
            )
        }

        val cleaned = sb.toString().replace(Regex("""\n{3,}"""), "\n\n").trim()
        if (cleaned.isEmpty()) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' contained no extractable text (it may only contain embedded images).",
                diagnosticCode = "ERR_EMPTY_DOCX",
            )
        }
        val bounded = TextStructuredAttachmentProcessor.truncateWithNote(cleaned, limits.maxExtractedCharsPerFile, "characters of DOCX text")
        return ProcessedAttachmentResult.Success(
            verifiedMimeType = inspection.verifiedMimeType,
            category = AttachmentCategory.DOCUMENT,
            managedFilePath = file.absolutePath,
            sizeBytes = file.length(),
            extractedText = bounded.text,
            isTruncated = bounded.isTruncated,
            truncationNote = bounded.note,
            warningMessage = inspection.warningMessage,
        )
    }

    private fun parseWordXml(xmlBytes: ByteArray, out: StringBuilder, maxLen: Int) {
        val parser = SafeXmlParser.newPullParser(xmlBytes, namespaceAware = true)
        var event = parser.eventType
        var inTableRow = false
        val rowCells = mutableListOf<String>()
        val currentParagraph = StringBuilder()
        var currentHeadingLevel = 0
        var isListItem = false
        var insideParagraph = false

        while (event != XmlPullParser.END_DOCUMENT && out.length < maxLen) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "p" -> {
                            insideParagraph = true
                            currentParagraph.setLength(0)
                            currentHeadingLevel = 0
                            isListItem = false
                        }
                        "pStyle" -> {
                            val styleVal = attrValue(parser, "val").orEmpty().lowercase(Locale.US)
                            val headingMatch = Regex("""heading\s*([1-6])""").find(styleVal)
                            if (headingMatch != null) {
                                currentHeadingLevel = headingMatch.groupValues[1].toIntOrNull() ?: 1
                            } else if (styleVal == "title") {
                                currentHeadingLevel = 1
                            }
                        }
                        "numPr" -> isListItem = true
                        "tab" -> if (insideParagraph) currentParagraph.append('\t')
                        "br", "cr" -> if (insideParagraph) currentParagraph.append('\n')
                        "tr" -> {
                            inTableRow = true
                            rowCells.clear()
                        }
                        "tc" -> {
                            if (inTableRow) rowCells.add("")
                        }
                        "t" -> {
                            val text = parser.nextText()
                            if (insideParagraph) currentParagraph.append(text)
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "p" -> {
                            val paraText = currentParagraph.toString().trim()
                            if (inTableRow && rowCells.isNotEmpty()) {
                                if (paraText.isNotEmpty()) {
                                    val idx = rowCells.lastIndex
                                    rowCells[idx] = if (rowCells[idx].isEmpty()) paraText else "${rowCells[idx]} $paraText"
                                }
                            } else if (paraText.isNotEmpty()) {
                                if (currentHeadingLevel in 1..6) {
                                    out.append("#".repeat(currentHeadingLevel)).append(' ').append(paraText).append("\n\n")
                                } else if (isListItem) {
                                    out.append("- ").append(paraText).append('\n')
                                } else {
                                    out.append(paraText).append("\n\n")
                                }
                            }
                            insideParagraph = false
                        }
                        "tr" -> {
                            if (inTableRow && rowCells.any { it.isNotBlank() }) {
                                out.append("| ")
                                out.append(rowCells.joinToString(" | ") { it.replace("|", "\\|").replace('\n', ' ').trim() })
                                out.append(" |\n")
                            }
                            inTableRow = false
                            rowCells.clear()
                        }
                        "tbl" -> out.append('\n')
                    }
                }
            }
            event = parser.next()
        }
    }

    private fun processXlsx(
        file: File,
        inspection: AttachmentInspectionResult.Valid,
        limits: AttachmentLimits,
    ): ProcessedAttachmentResult {
        val extracted = SafeZipReader.readEntries(file, limits) { path ->
            val lower = path.lowercase(Locale.US)
            lower == "xl/workbook.xml" ||
                lower == "xl/_rels/workbook.xml.rels" ||
                lower == "xl/sharedstrings.xml" ||
                (lower.startsWith("xl/worksheets/") && lower.endsWith(".xml"))
        }
        if (extracted is SafeZipExtraction.Error) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}': ${extracted.reason}",
                diagnosticCode = extracted.code,
            )
        }
        val entries = (extracted as SafeZipExtraction.Success).entries
        val workbookBytes = entries.findCaseInsensitive("xl/workbook.xml")
            ?: return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is missing xl/workbook.xml and appears corrupted.",
                diagnosticCode = "ERR_CORRUPT_XLSX",
            )

        return try {
            val sharedStrings = entries.findCaseInsensitive("xl/sharedstrings.xml")
                ?.let { parseXlsxSharedStrings(it) }
                ?: emptyList()

            val relsMap = entries.findCaseInsensitive("xl/_rels/workbook.xml.rels")
                ?.let { parseRelationships(it) }
                ?: emptyMap()

            val sheetSpecs = parseWorkbookSheets(workbookBytes, relsMap)
            val resolvedSheets = if (sheetSpecs.isNotEmpty()) {
                sheetSpecs
            } else {
                entries.keys
                    .filter { it.lowercase(Locale.US).startsWith("xl/worksheets/sheet") && it.lowercase(Locale.US).endsWith(".xml") }
                    .sorted()
                    .mapIndexed { idx, path -> SheetSpec("Sheet${idx + 1}", path) }
            }

            if (resolvedSheets.isEmpty()) {
                return ProcessedAttachmentResult.Failure(
                    userMessage = "'${inspection.sanitizedFileName}' contains no readable worksheets.",
                    diagnosticCode = "ERR_EMPTY_XLSX",
                )
            }

            val sb = StringBuilder()
            val truncationNotes = mutableListOf<String>()
            var totalSheetsProcessed = 0
            val sheetsToInspect = resolvedSheets.take(limits.maxSpreadsheetSheets)
            if (resolvedSheets.size > limits.maxSpreadsheetSheets) {
                truncationNotes += "sheets capped at ${limits.maxSpreadsheetSheets} of ${resolvedSheets.size}"
            }

            for (spec in sheetsToInspect) {
                val sheetBytes = entries.findCaseInsensitive(spec.zipPath)
                    ?: entries.findCaseInsensitive("xl/${spec.zipPath.removePrefix("/")}")
                    ?: continue
                totalSheetsProcessed++
                val parsedSheet = parseXlsxWorksheet(sheetBytes, sharedStrings, limits)
                sb.append("### Sheet: ").append(spec.name).append('\n')
                if (parsedSheet.rows.isEmpty()) {
                    sb.append("(empty worksheet)\n\n")
                    continue
                }
                val colCount = parsedSheet.rows.maxOf { it.size }.coerceIn(1, limits.maxSpreadsheetColsPerSheet)
                for ((rowIdx, row) in parsedSheet.rows.withIndex()) {
                    val cells = (0 until colCount).map { col ->
                        row.getOrElse(col) { "" }.replace("|", "\\|").replace('\n', ' ').trim().take(140)
                    }
                    val line = "| " + cells.joinToString(" | ") + " |\n"
                    if (sb.length + line.length > limits.maxExtractedCharsPerFile) {
                        truncationNotes += "character cap ${limits.maxExtractedCharsPerFile}"
                        break
                    }
                    sb.append(line)
                    if (rowIdx == 0) {
                        sb.append("| ").append(List(colCount) { "---" }.joinToString(" | ")).append(" |\n")
                    }
                }
                sb.append('\n')
                if (parsedSheet.rowsTruncated) {
                    truncationNotes += "${spec.name} capped at ${limits.maxSpreadsheetRowsPerSheet} rows"
                }
                if (parsedSheet.colsTruncated) {
                    truncationNotes += "${spec.name} capped at ${limits.maxSpreadsheetColsPerSheet} columns"
                }
                if (sb.length >= limits.maxExtractedCharsPerFile) break
            }

            val cleaned = sb.toString().trim()
            if (cleaned.isEmpty()) {
                return ProcessedAttachmentResult.Failure(
                    userMessage = "'${inspection.sanitizedFileName}' had no readable cell values.",
                    diagnosticCode = "ERR_EMPTY_XLSX",
                )
            }
            val bounded = TextStructuredAttachmentProcessor.truncateWithNote(cleaned, limits.maxExtractedCharsPerFile, "characters of XLSX workbook")
            val combinedTruncation = (truncationNotes + listOfNotNull(bounded.note)).distinct().joinToString("; ").ifBlank { null }

            ProcessedAttachmentResult.Success(
                verifiedMimeType = inspection.verifiedMimeType,
                category = AttachmentCategory.SPREADSHEET,
                managedFilePath = file.absolutePath,
                sizeBytes = file.length(),
                extractedText = bounded.text,
                isTruncated = combinedTruncation != null,
                truncationNote = combinedTruncation,
                pageCount = totalSheetsProcessed,
                warningMessage = inspection.warningMessage,
            )
        } catch (e: Exception) {
            ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' could not be parsed as XLSX (${e.message?.take(100) ?: "XML error"}).",
                diagnosticCode = "ERR_PARSE_XLSX",
            )
        }
    }

    private data class SheetSpec(val name: String, val zipPath: String)

    private fun parseWorkbookSheets(workbookBytes: ByteArray, rels: Map<String, String>): List<SheetSpec> {
        val parser = SafeXmlParser.newPullParser(workbookBytes, namespaceAware = true)
        val sheets = mutableListOf<SheetSpec>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "sheet") {
                val name = attrValue(parser, "name") ?: "Sheet${sheets.size + 1}"
                val relId = attrValue(parser, "id")
                val target = relId?.let { rels[it] } ?: "worksheets/sheet${sheets.size + 1}.xml"
                val normalizedPath = if (target.startsWith("/")) {
                    target.removePrefix("/")
                } else if (target.startsWith("xl/")) {
                    target
                } else {
                    "xl/${target.removePrefix("./")}"
                }
                sheets += SheetSpec(name = name, zipPath = normalizedPath)
            }
            event = parser.next()
        }
        return sheets
    }

    private fun parseRelationships(relsBytes: ByteArray): Map<String, String> {
        val parser = SafeXmlParser.newPullParser(relsBytes, namespaceAware = true)
        val map = mutableMapOf<String, String>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "Relationship") {
                val id = attrValue(parser, "Id")
                val target = attrValue(parser, "Target")
                if (!id.isNullOrBlank() && !target.isNullOrBlank()) {
                    map[id] = target
                }
            }
            event = parser.next()
        }
        return map
    }

    private fun parseXlsxSharedStrings(bytes: ByteArray): List<String> {
        val parser = SafeXmlParser.newPullParser(bytes, namespaceAware = true)
        val strings = mutableListOf<String>()
        var event = parser.eventType
        val current = StringBuilder()
        var inSi = false
        while (event != XmlPullParser.END_DOCUMENT && strings.size < 100_000) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "si" -> {
                            inSi = true
                            current.setLength(0)
                        }
                        "t" -> if (inSi) current.append(parser.nextText())
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "si") {
                        strings += current.toString()
                        inSi = false
                    }
                }
            }
            event = parser.next()
        }
        return strings
    }

    private data class ParsedSheet(
        val rows: List<List<String>>,
        val rowsTruncated: Boolean,
        val colsTruncated: Boolean,
    )

    private fun parseXlsxWorksheet(
        sheetBytes: ByteArray,
        sharedStrings: List<String>,
        limits: AttachmentLimits,
    ): ParsedSheet {
        val parser = SafeXmlParser.newPullParser(sheetBytes, namespaceAware = true)
        val rows = mutableListOf<List<String>>()
        var rowsTruncated = false
        var colsTruncated = false

        var currentRowCells = sortedMapOf<Int, String>()
        var currentCellCol = -1
        var currentCellType: String? = null
        var inCell = false
        var nextSequentialCol = 0

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "row" -> {
                            currentRowCells = sortedMapOf()
                            nextSequentialCol = 0
                        }
                        "c" -> {
                            inCell = true
                            currentCellType = attrValue(parser, "t")
                            val ref = attrValue(parser, "r")
                            currentCellCol = ref?.let { columnRefToIndex(it) } ?: nextSequentialCol
                            nextSequentialCol = currentCellCol + 1
                        }
                        "v" -> {
                            if (inCell) {
                                val rawVal = parser.nextText()
                                val decoded = when (currentCellType) {
                                    "s" -> rawVal.toIntOrNull()?.let { sharedStrings.getOrNull(it) } ?: rawVal
                                    "b" -> if (rawVal == "1") "TRUE" else "FALSE"
                                    else -> rawVal
                                }
                                if (currentCellCol in 0 until limits.maxSpreadsheetColsPerSheet) {
                                    currentRowCells[currentCellCol] = decoded
                                } else if (currentCellCol >= limits.maxSpreadsheetColsPerSheet) {
                                    colsTruncated = true
                                }
                            }
                        }
                        "t" -> {
                            if (inCell && currentCellType == "inlineStr") {
                                val decoded = parser.nextText()
                                if (currentCellCol in 0 until limits.maxSpreadsheetColsPerSheet) {
                                    currentRowCells[currentCellCol] = (currentRowCells[currentCellCol] ?: "") + decoded
                                } else if (currentCellCol >= limits.maxSpreadsheetColsPerSheet) {
                                    colsTruncated = true
                                }
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "c" -> inCell = false
                        "row" -> {
                            if (currentRowCells.isNotEmpty()) {
                                if (rows.size < limits.maxSpreadsheetRowsPerSheet) {
                                    val maxCol = currentRowCells.lastKey().coerceAtMost(limits.maxSpreadsheetColsPerSheet - 1)
                                    val denseRow = (0..maxCol).map { idx -> currentRowCells[idx].orEmpty() }
                                    if (denseRow.any { it.isNotBlank() }) {
                                        rows += denseRow
                                    }
                                } else {
                                    rowsTruncated = true
                                    break
                                }
                            }
                        }
                    }
                }
            }
            event = parser.next()
        }
        return ParsedSheet(rows = rows, rowsTruncated = rowsTruncated, colsTruncated = colsTruncated)
    }

    internal fun columnRefToIndex(cellRef: String): Int {
        var col = 0
        for (ch in cellRef) {
            if (ch in 'A'..'Z') {
                col = col * 26 + (ch - 'A' + 1)
            } else if (ch in 'a'..'z') {
                col = col * 26 + (ch - 'a' + 1)
            } else {
                break
            }
        }
        return (col - 1).coerceAtLeast(0)
    }

    private fun processPptx(
        file: File,
        inspection: AttachmentInspectionResult.Valid,
        limits: AttachmentLimits,
    ): ProcessedAttachmentResult {
        val extracted = SafeZipReader.readEntries(file, limits) { path ->
            val lower = path.lowercase(Locale.US)
            (lower.startsWith("ppt/slides/slide") && lower.endsWith(".xml")) ||
                (lower.startsWith("ppt/notesslides/notesslide") && lower.endsWith(".xml"))
        }
        if (extracted is SafeZipExtraction.Error) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}': ${extracted.reason}",
                diagnosticCode = extracted.code,
            )
        }
        val entries = (extracted as SafeZipExtraction.Success).entries
        val slideEntries = entries.entries
            .filter { it.key.lowercase(Locale.US).startsWith("ppt/slides/slide") }
            .sortedBy { extractTrailingNumber(it.key) }

        if (slideEntries.isEmpty()) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' contains no readable slides.",
                diagnosticCode = "ERR_EMPTY_PPTX",
            )
        }

        val notesByNumber = entries.entries
            .filter { it.key.lowercase(Locale.US).startsWith("ppt/notesslides/notesslide") }
            .associate { extractTrailingNumber(it.key) to it.value }

        val sb = StringBuilder()
        var slidesIncluded = 0
        try {
            for ((index, slideEntry) in slideEntries.withIndex()) {
                val slideNum = extractTrailingNumber(slideEntry.key).takeIf { it > 0 } ?: (index + 1)
                val slideText = extractDrawingMlText(slideEntry.value)
                val notesText = notesByNumber[slideNum]?.let { extractDrawingMlText(it) }.orEmpty()
                slidesIncluded++
                sb.append("--- Slide ").append(slideNum).append(" ---\n")
                if (slideText.isNotBlank()) {
                    sb.append(slideText).append('\n')
                } else {
                    sb.append("(no text on slide)\n")
                }
                if (notesText.isNotBlank()) {
                    sb.append("Speaker notes: ").append(notesText).append('\n')
                }
                sb.append('\n')
                if (sb.length >= limits.maxExtractedCharsPerFile + 512) break
            }
        } catch (e: Exception) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' could not be parsed as PPTX (${e.message?.take(100) ?: "XML error"}).",
                diagnosticCode = "ERR_PARSE_PPTX",
            )
        }

        val cleaned = sb.toString().trim()
        val bounded = TextStructuredAttachmentProcessor.truncateWithNote(cleaned, limits.maxExtractedCharsPerFile, "characters of presentation text")
        return ProcessedAttachmentResult.Success(
            verifiedMimeType = inspection.verifiedMimeType,
            category = AttachmentCategory.PRESENTATION,
            managedFilePath = file.absolutePath,
            sizeBytes = file.length(),
            extractedText = bounded.text,
            isTruncated = bounded.isTruncated || slidesIncluded < slideEntries.size,
            truncationNote = bounded.note ?: if (slidesIncluded < slideEntries.size) {
                "Showing $slidesIncluded of ${slideEntries.size} slides."
            } else {
                null
            },
            pageCount = slideEntries.size,
            warningMessage = inspection.warningMessage,
        )
    }

    private fun extractDrawingMlText(xmlBytes: ByteArray): String {
        val parser = SafeXmlParser.newPullParser(xmlBytes, namespaceAware = true)
        val lines = mutableListOf<String>()
        val para = StringBuilder()
        var inParagraph = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "p" -> {
                            inParagraph = true
                            para.setLength(0)
                        }
                        "t" -> if (inParagraph) para.append(parser.nextText())
                        "br" -> if (inParagraph) para.append('\n')
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "p") {
                        val text = para.toString().trim()
                        if (text.isNotEmpty()) lines += text
                        inParagraph = false
                    }
                }
            }
            event = parser.next()
        }
        return lines.joinToString("\n")
    }

    private fun processOdt(
        file: File,
        inspection: AttachmentInspectionResult.Valid,
        limits: AttachmentLimits,
    ): ProcessedAttachmentResult {
        val extracted = SafeZipReader.readEntries(file, limits) { path ->
            path.equals("content.xml", ignoreCase = true)
        }
        if (extracted is SafeZipExtraction.Error) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}': ${extracted.reason}",
                diagnosticCode = extracted.code,
            )
        }
        val contentBytes = (extracted as SafeZipExtraction.Success).entries.findCaseInsensitive("content.xml")
            ?: return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is missing content.xml and appears corrupted.",
                diagnosticCode = "ERR_CORRUPT_ODT",
            )

        val sb = StringBuilder()
        try {
            val parser = SafeXmlParser.newPullParser(contentBytes, namespaceAware = true)
            var event = parser.eventType
            val block = StringBuilder()
            var headingLevel = 0
            var inBlock = false
            while (event != XmlPullParser.END_DOCUMENT && sb.length < limits.maxExtractedCharsPerFile + 512) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name) {
                            "h" -> {
                                inBlock = true
                                block.setLength(0)
                                headingLevel = attrValue(parser, "outline-level")?.toIntOrNull()?.coerceIn(1, 6) ?: 1
                            }
                            "p" -> {
                                inBlock = true
                                block.setLength(0)
                                headingLevel = 0
                            }
                            "tab" -> if (inBlock) block.append('\t')
                            "line-break" -> if (inBlock) block.append('\n')
                            "s" -> {
                                val count = attrValue(parser, "c")?.toIntOrNull()?.coerceIn(1, 16) ?: 1
                                if (inBlock) block.append(" ".repeat(count))
                            }
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (inBlock) block.append(parser.text)
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name == "h" || parser.name == "p") {
                            val text = block.toString().trim()
                            if (text.isNotEmpty()) {
                                if (headingLevel > 0) {
                                    sb.append("#".repeat(headingLevel)).append(' ').append(text).append("\n\n")
                                } else {
                                    sb.append(text).append("\n\n")
                                }
                            }
                            inBlock = false
                        }
                    }
                }
                event = parser.next()
            }
        } catch (e: Exception) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' could not be parsed as ODT (${e.message?.take(100) ?: "XML error"}).",
                diagnosticCode = "ERR_PARSE_ODT",
            )
        }

        val cleaned = sb.toString().trim()
        if (cleaned.isEmpty()) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' contained no readable text.",
                diagnosticCode = "ERR_EMPTY_ODT",
            )
        }
        val bounded = TextStructuredAttachmentProcessor.truncateWithNote(cleaned, limits.maxExtractedCharsPerFile, "characters of ODT text")
        return ProcessedAttachmentResult.Success(
            verifiedMimeType = inspection.verifiedMimeType,
            category = AttachmentCategory.DOCUMENT,
            managedFilePath = file.absolutePath,
            sizeBytes = file.length(),
            extractedText = bounded.text,
            isTruncated = bounded.isTruncated,
            truncationNote = bounded.note,
            warningMessage = inspection.warningMessage,
        )
    }

    private fun processEpub(
        file: File,
        inspection: AttachmentInspectionResult.Valid,
        limits: AttachmentLimits,
    ): ProcessedAttachmentResult {
        val extracted = SafeZipReader.readEntries(file, limits) { path ->
            val lower = path.lowercase(Locale.US)
            lower == "meta-inf/container.xml" ||
                lower.endsWith(".opf") ||
                lower.endsWith(".xhtml") ||
                lower.endsWith(".html") ||
                lower.endsWith(".htm")
        }
        if (extracted is SafeZipExtraction.Error) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}': ${extracted.reason}",
                diagnosticCode = extracted.code,
            )
        }
        val entries = (extracted as SafeZipExtraction.Success).entries
        return try {
            val opfPath = entries.findCaseInsensitive("META-INF/container.xml")
                ?.let { parseEpubOpfPath(it) }
                ?: entries.keys.firstOrNull { it.lowercase(Locale.US).endsWith(".opf") }

            val orderedChapters = if (opfPath != null) {
                val opfBytes = entries.findCaseInsensitive(opfPath)
                if (opfBytes != null) {
                    parseEpubSpinePaths(opfPath, opfBytes)
                } else {
                    emptyList()
                }
            } else {
                emptyList()
            }

            val chapterPaths = if (orderedChapters.isNotEmpty()) {
                orderedChapters
            } else {
                entries.keys
                    .filter {
                        val l = it.lowercase(Locale.US)
                        l.endsWith(".xhtml") || l.endsWith(".html") || l.endsWith(".htm")
                    }
                    .sorted()
            }

            if (chapterPaths.isEmpty()) {
                return ProcessedAttachmentResult.Failure(
                    userMessage = "'${inspection.sanitizedFileName}' contains no readable EPUB chapters.",
                    diagnosticCode = "ERR_EMPTY_EPUB",
                )
            }

            val sb = StringBuilder()
            var chaptersRead = 0
            for (chapterPath in chapterPaths) {
                val bytes = entries.findCaseInsensitive(chapterPath) ?: continue
                val html = String(bytes, StandardCharsets.UTF_8)
                val chapterText = html
                    .replace(Regex("""(?is)<(script|style)[^>]*>.*?</\1>"""), "\n")
                    .replace(Regex("""(?i)<(br|/p|/div|/h[1-6]|/li)[^>]*>"""), "\n")
                    .replace(Regex("""(?s)<[^>]+>"""), " ")
                    .let { TextStructuredAttachmentProcessor.decodeHtmlEntities(it) }
                    .lines()
                    .map { it.replace(Regex("""[ \t]+"""), " ").trim() }
                    .filter { it.isNotEmpty() }
                    .joinToString("\n")
                if (chapterText.isNotBlank()) {
                    chaptersRead++
                    sb.append("--- Chapter ").append(chaptersRead).append(" ---\n")
                    sb.append(chapterText).append("\n\n")
                }
                if (sb.length >= limits.maxExtractedCharsPerFile + 512) break
            }

            val cleaned = sb.toString().trim()
            if (cleaned.isEmpty()) {
                return ProcessedAttachmentResult.Failure(
                    userMessage = "'${inspection.sanitizedFileName}' contained no readable EPUB text.",
                    diagnosticCode = "ERR_EMPTY_EPUB",
                )
            }
            val bounded = TextStructuredAttachmentProcessor.truncateWithNote(cleaned, limits.maxExtractedCharsPerFile, "characters of EPUB text")
            ProcessedAttachmentResult.Success(
                verifiedMimeType = inspection.verifiedMimeType,
                category = AttachmentCategory.DOCUMENT,
                managedFilePath = file.absolutePath,
                sizeBytes = file.length(),
                extractedText = bounded.text,
                isTruncated = bounded.isTruncated || chaptersRead < chapterPaths.size,
                truncationNote = bounded.note ?: if (chaptersRead < chapterPaths.size) {
                    "Showing $chaptersRead of ${chapterPaths.size} EPUB chapters."
                } else {
                    null
                },
                pageCount = chapterPaths.size,
                warningMessage = inspection.warningMessage,
            )
        } catch (e: Exception) {
            ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' could not be parsed as EPUB (${e.message?.take(100) ?: "parse error"}).",
                diagnosticCode = "ERR_PARSE_EPUB",
            )
        }
    }

    private fun parseEpubOpfPath(containerBytes: ByteArray): String? {
        val parser = SafeXmlParser.newPullParser(containerBytes, namespaceAware = true)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "rootfile") {
                val fullPath = attrValue(parser, "full-path")
                if (!fullPath.isNullOrBlank()) return fullPath
            }
            event = parser.next()
        }
        return null
    }

    private fun parseEpubSpinePaths(opfPath: String, opfBytes: ByteArray): List<String> {
        val baseDir = opfPath.substringBeforeLast('/', "")
        val manifest = mutableMapOf<String, String>()
        val spineIds = mutableListOf<String>()
        val parser = SafeXmlParser.newPullParser(opfBytes, namespaceAware = true)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "item" -> {
                        val id = attrValue(parser, "id")
                        val href = attrValue(parser, "href")
                        if (!id.isNullOrBlank() && !href.isNullOrBlank()) {
                            manifest[id] = href
                        }
                    }
                    "itemref" -> {
                        val idref = attrValue(parser, "idref")
                        if (!idref.isNullOrBlank()) spineIds += idref
                    }
                }
            }
            event = parser.next()
        }
        return spineIds.mapNotNull { id ->
            val href = manifest[id] ?: return@mapNotNull null
            if (baseDir.isEmpty()) href.removePrefix("./") else "$baseDir/${href.removePrefix("./")}"
        }
    }

    private fun attrValue(parser: XmlPullParser, localName: String): String? {
        for (i in 0 until parser.attributeCount) {
            if (parser.getAttributeName(i) == localName) {
                return parser.getAttributeValue(i)
            }
        }
        return null
    }

    private fun Map<String, ByteArray>.findCaseInsensitive(path: String): ByteArray? {
        this[path]?.let { return it }
        return entries.firstOrNull { it.key.equals(path, ignoreCase = true) }?.value
    }

    private fun extractTrailingNumber(path: String): Int {
        val digits = Regex("""(\d+)\.xml$""", RegexOption.IGNORE_CASE).find(path)?.groupValues?.get(1)
        return digits?.toIntOrNull() ?: 0
    }
}
