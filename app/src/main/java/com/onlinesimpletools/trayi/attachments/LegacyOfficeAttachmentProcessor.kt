package com.onlinesimpletools.trayi.attachments

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Minimal, hardened pure-Kotlin OLE2 Compound File Binary Format (CFBF) reader.
 * Supports reading streams from legacy Microsoft Office `.doc`, `.xls`, and `.ppt` files
 * without requiring ~25 MB of Apache POI dependencies.
 */
object Ole2CompoundFileReader {

    private const val END_OF_CHAIN = -2 // 0xFFFFFFFE
    private const val FREE_SECT = -1 // 0xFFFFFFFF
    private const val MAX_CHAIN_STEPS = 65_536

    data class Ole2DirectoryEntry(
        val name: String,
        val objectType: Int, // 1=storage, 2=stream, 5=root
        val startSector: Int,
        val streamSize: Long,
    )

    class Ole2Archive private constructor(
        private val bytes: ByteArray,
        private val sectorSize: Int,
        private val miniSectorSize: Int,
        private val miniStreamCutoff: Int,
        private val fat: IntArray,
        private val miniFat: IntArray,
        private val miniStream: ByteArray,
        val entries: List<Ole2DirectoryEntry>,
    ) {
        fun readStream(name: String, maxBytes: Int = 8 * 1024 * 1024): ByteArray? {
            val entry = entries.firstOrNull {
                it.objectType == 2 && it.name.equals(name, ignoreCase = true)
            } ?: return null
            val targetSize = entry.streamSize.coerceAtMost(maxBytes.toLong()).toInt()
            if (targetSize <= 0) return ByteArray(0)
            return if (entry.streamSize < miniStreamCutoff && miniStream.isNotEmpty()) {
                readMiniStream(entry.startSector, targetSize)
            } else {
                readRegularStream(entry.startSector, targetSize)
            }
        }

        private fun readRegularStream(startSector: Int, size: Int): ByteArray {
            val out = ByteArrayOutputStream(size.coerceAtMost(256 * 1024))
            var sector = startSector
            var steps = 0
            val visited = HashSet<Int>()
            while (sector >= 0 && sector != END_OF_CHAIN && out.size() < size && steps < MAX_CHAIN_STEPS) {
                if (!visited.add(sector)) break
                val offset = (sector + 1) * sectorSize
                if (offset < 0 || offset >= bytes.size) break
                val toCopy = (size - out.size()).coerceAtMost(sectorSize).coerceAtMost(bytes.size - offset)
                if (toCopy <= 0) break
                out.write(bytes, offset, toCopy)
                sector = if (sector < fat.size) fat[sector] else END_OF_CHAIN
                steps++
            }
            return out.toByteArray()
        }

        private fun readMiniStream(startSector: Int, size: Int): ByteArray {
            val out = ByteArrayOutputStream(size.coerceAtMost(64 * 1024))
            var sector = startSector
            var steps = 0
            val visited = HashSet<Int>()
            while (sector >= 0 && sector != END_OF_CHAIN && out.size() < size && steps < MAX_CHAIN_STEPS) {
                if (!visited.add(sector)) break
                val offset = sector * miniSectorSize
                if (offset < 0 || offset >= miniStream.size) break
                val toCopy = (size - out.size()).coerceAtMost(miniSectorSize).coerceAtMost(miniStream.size - offset)
                if (toCopy <= 0) break
                out.write(miniStream, offset, toCopy)
                sector = if (sector < miniFat.size) miniFat[sector] else END_OF_CHAIN
                steps++
            }
            return out.toByteArray()
        }

        companion object {
            fun open(file: File, maxFileSizeBytes: Long = 20L * 1024 * 1024): Ole2Archive? {
                if (!file.exists() || file.length() < 512L || file.length() > maxFileSizeBytes) return null
                val bytes = FileInputStream(file).use { it.readBytes() }
                if (bytes.size < 512) return null
                // Verify OLE2 magic D0 CF 11 E0 A1 B1 1A E1
                if (bytes[0] != 0xD0.toByte() || bytes[1] != 0xCF.toByte() || bytes[2] != 0x11.toByte() || bytes[3] != 0xE0.toByte() ||
                    bytes[4] != 0xA1.toByte() || bytes[5] != 0xB1.toByte() || bytes[6] != 0x1A.toByte() || bytes[7] != 0xE1.toByte()
                ) {
                    return null
                }

                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val sectorShift = bb.getShort(30).toInt() and 0xFFFF
                val miniSectorShift = bb.getShort(32).toInt() and 0xFFFF
                if (sectorShift !in 9..12 || miniSectorShift !in 6..sectorShift) return null

                val sectorSize = 1 shl sectorShift
                val miniSectorSize = 1 shl miniSectorShift
                val firstDirSector = bb.getInt(48)
                val miniStreamCutoff = bb.getInt(56).takeIf { it > 0 } ?: 4096
                val firstMiniFatSector = bb.getInt(60)
                val numMiniFatSectors = bb.getInt(64).coerceIn(0, 4096)
                val firstDifatSector = bb.getInt(68)
                val numDifatSectors = bb.getInt(72).coerceIn(0, 1024)

                // Collect FAT sector IDs from header DIFAT (109 entries) + optional DIFAT chain
                val fatSectors = mutableListOf<Int>()
                for (i in 0 until 109) {
                    val s = bb.getInt(76 + i * 4)
                    if (s >= 0) fatSectors += s
                }
                var difatSector = firstDifatSector
                var difatSteps = 0
                val entriesPerDifat = (sectorSize / 4) - 1
                while (difatSector >= 0 && difatSector != END_OF_CHAIN && difatSteps < numDifatSectors) {
                    val offset = (difatSector + 1) * sectorSize
                    if (offset < 0 || offset + sectorSize > bytes.size) break
                    for (i in 0 until entriesPerDifat) {
                        val s = bb.getInt(offset + i * 4)
                        if (s >= 0) fatSectors += s
                    }
                    difatSector = bb.getInt(offset + entriesPerDifat * 4)
                    difatSteps++
                }

                val intsPerSector = sectorSize / 4
                val fat = IntArray(fatSectors.size * intsPerSector) { FREE_SECT }
                for ((idx, fatSect) in fatSectors.withIndex()) {
                    val offset = (fatSect + 1) * sectorSize
                    if (offset < 0 || offset + sectorSize > bytes.size) continue
                    for (j in 0 until intsPerSector) {
                        fat[idx * intsPerSector + j] = bb.getInt(offset + j * 4)
                    }
                }

                fun readChain(startSect: Int, maxBytes: Int): ByteArray {
                    val out = ByteArrayOutputStream()
                    var sect = startSect
                    var steps = 0
                    val seen = HashSet<Int>()
                    while (sect >= 0 && sect != END_OF_CHAIN && out.size() < maxBytes && steps < MAX_CHAIN_STEPS) {
                        if (!seen.add(sect)) break
                        val off = (sect + 1) * sectorSize
                        if (off < 0 || off >= bytes.size) break
                        val copyLen = sectorSize.coerceAtMost(bytes.size - off).coerceAtMost(maxBytes - out.size())
                        if (copyLen <= 0) break
                        out.write(bytes, off, copyLen)
                        sect = if (sect < fat.size) fat[sect] else END_OF_CHAIN
                        steps++
                    }
                    return out.toByteArray()
                }

                // Read Directory stream (each entry is 128 bytes)
                val dirBytes = readChain(firstDirSector, 2 * 1024 * 1024)
                val entries = mutableListOf<Ole2DirectoryEntry>()
                var dirOff = 0
                while (dirOff + 128 <= dirBytes.size) {
                    val dbb = ByteBuffer.wrap(dirBytes, dirOff, 128).slice().order(ByteOrder.LITTLE_ENDIAN)
                    val nameLen = dbb.getShort(64).toInt() and 0xFFFF
                    val objType = dbb.get(66).toInt() and 0xFF
                    if (objType != 0 && nameLen in 2..64) {
                        val nameChars = (nameLen - 2).coerceAtLeast(0)
                        val name = String(dirBytes, dirOff, nameChars, StandardCharsets.UTF_16LE)
                            .trimEnd('\u0000')
                        val startSect = dbb.getInt(116)
                        val sizeLow = dbb.getInt(120).toLong() and 0xFFFFFFFFL
                        entries += Ole2DirectoryEntry(
                            name = name,
                            objectType = objType,
                            startSector = startSect,
                            streamSize = sizeLow,
                        )
                    }
                    dirOff += 128
                }
                if (entries.isEmpty()) return null

                // Read MiniFAT
                val miniFatBytes = if (firstMiniFatSector >= 0 && numMiniFatSectors > 0) {
                    readChain(firstMiniFatSector, numMiniFatSectors * sectorSize)
                } else {
                    ByteArray(0)
                }
                val miniFat = IntArray(miniFatBytes.size / 4)
                if (miniFat.isNotEmpty()) {
                    val mbb = ByteBuffer.wrap(miniFatBytes).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in miniFat.indices) {
                        miniFat[i] = mbb.getInt(i * 4)
                    }
                }

                // Root Entry holds the MiniStream
                val rootEntry = entries.firstOrNull { it.objectType == 5 }
                val miniStream = if (rootEntry != null && rootEntry.startSector >= 0 && rootEntry.streamSize > 0) {
                    readChain(rootEntry.startSector, rootEntry.streamSize.coerceAtMost(8L * 1024 * 1024).toInt())
                } else {
                    ByteArray(0)
                }

                return Ole2Archive(
                    bytes = bytes,
                    sectorSize = sectorSize,
                    miniSectorSize = miniSectorSize,
                    miniStreamCutoff = miniStreamCutoff,
                    fat = fat,
                    miniFat = miniFat,
                    miniStream = miniStream,
                    entries = entries,
                )
            }
        }
    }

    fun listTopLevelStreamNames(file: File): List<String>? {
        return Ole2Archive.open(file)?.entries
            ?.filter { it.objectType == 2 }
            ?.map { it.name }
    }
}

/**
 * Extracts readable structured text from legacy binary Microsoft Office documents:
 * - `.doc` (Word 97–2003 FIB + piece/text extraction, with encryption detection)
 * - `.xls` (Excel 97–2003 BIFF8 BOUNDSHEET/SST/LABELSST/NUMBER/RK/MULRK/LABEL/BOOLERR)
 * - `.ppt` (PowerPoint 97–2003 `PowerPoint Document` TextCharsAtom & TextBytesAtom records)
 */
object LegacyOfficeAttachmentProcessor {

    fun process(
        file: File,
        inspection: AttachmentInspectionResult.Valid,
        limits: AttachmentLimits,
    ): ProcessedAttachmentResult {
        val archive = Ole2CompoundFileReader.Ole2Archive.open(file, limits.maxFileSizeBytes)
            ?: return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' could not be opened as a valid legacy Office file.",
                diagnosticCode = "ERR_CORRUPT_OLE2",
            )

        val streamNamesLower = archive.entries.map { it.name.lowercase(Locale.US) }.toSet()
        if (streamNamesLower.contains("encryptedpackage") || streamNamesLower.contains("encryptioninfo")) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is password-protected / encrypted. Remove encryption before attaching it.",
                diagnosticCode = "ERR_ENCRYPTED_FILE",
            )
        }

        return when (inspection.verifiedMimeType) {
            "application/msword" -> processDoc(archive, file, inspection, limits)
            "application/vnd.ms-excel" -> processXls(archive, file, inspection, limits)
            "application/vnd.ms-powerpoint" -> processPpt(archive, file, inspection, limits)
            else -> ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is not a supported legacy Office format.",
                diagnosticCode = "ERR_UNSUPPORTED_OLE2",
            )
        }
    }

    private fun processDoc(
        archive: Ole2CompoundFileReader.Ole2Archive,
        file: File,
        inspection: AttachmentInspectionResult.Valid,
        limits: AttachmentLimits,
    ): ProcessedAttachmentResult {
        val wordStream = archive.readStream("WordDocument")
            ?: return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is missing the WordDocument stream.",
                diagnosticCode = "ERR_CORRUPT_DOC",
            )
        if (wordStream.size < 32) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' has a truncated WordDocument header.",
                diagnosticCode = "ERR_CORRUPT_DOC",
            )
        }

        val bb = ByteBuffer.wrap(wordStream).order(ByteOrder.LITTLE_ENDIAN)
        val flags = bb.getShort(10).toInt() and 0xFFFF
        val isEncrypted = (flags and 0x0100) != 0
        if (isEncrypted) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is password-protected / encrypted and cannot be read.",
                diagnosticCode = "ERR_ENCRYPTED_DOC",
            )
        }

        // Try FIB piece table first if 0Table/1Table is available, otherwise extract readable runs from WordDocument
        val tableStreamName = if ((flags and 0x0200) != 0) "1Table" else "0Table"
        val tableStream = archive.readStream(tableStreamName)
        val extractedFromPieceTable = if (tableStream != null) {
            extractDocViaPieceTable(wordStream, tableStream, limits.maxExtractedCharsPerFile)
        } else {
            null
        }

        val rawText = if (!extractedFromPieceTable.isNullOrBlank()) {
            extractedFromPieceTable
        } else {
            extractReadableRunsFromWordStream(wordStream, limits.maxExtractedCharsPerFile)
        }

        val cleaned = rawText
            .replace('\r', '\n')
            .replace('\u0007', '\t')
            .replace(Regex("""[\u0000-\u0008\u000B\u000C\u000E-\u001F]"""), "")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()

        if (cleaned.isEmpty()) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' contained no extractable Word text. Re-saving as DOCX or PDF is recommended.",
                diagnosticCode = "ERR_EMPTY_DOC",
            )
        }
        val bounded = TextStructuredAttachmentProcessor.truncateWithNote(cleaned, limits.maxExtractedCharsPerFile, "characters of DOC text")
        return ProcessedAttachmentResult.Success(
            verifiedMimeType = inspection.verifiedMimeType,
            category = AttachmentCategory.DOCUMENT,
            managedFilePath = file.absolutePath,
            sizeBytes = file.length(),
            extractedText = bounded.text,
            isTruncated = bounded.isTruncated,
            truncationNote = bounded.note,
            warningMessage = inspection.warningMessage ?: "Legacy .doc binary extracted via text stream parser; complex formatting may be simplified.",
        )
    }

    private fun extractDocViaPieceTable(wordStream: ByteArray, tableStream: ByteArray, maxChars: Int): String? {
        if (wordStream.size < 0x1AE) return null
        val wbb = ByteBuffer.wrap(wordStream).order(ByteOrder.LITTLE_ENDIAN)
        val fcClx = wbb.getInt(0x1A2)
        val lcbClx = wbb.getInt(0x1A6)
        if (fcClx < 0 || lcbClx <= 0 || fcClx + lcbClx > tableStream.size) return null

        var pos = fcClx
        val end = fcClx + lcbClx
        // Skip optional Grpprl (type 1) entries until Pcdt (type 2)
        while (pos < end && tableStream[pos].toInt() == 1) {
            if (pos + 3 > end) return null
            val cb = ((tableStream[pos + 1].toInt() and 0xFF) or ((tableStream[pos + 2].toInt() and 0xFF) shl 8))
            pos += 3 + cb
        }
        if (pos + 5 > end || tableStream[pos].toInt() != 2) return null
        val tbb = ByteBuffer.wrap(tableStream).order(ByteOrder.LITTLE_ENDIAN)
        val plcSize = tbb.getInt(pos + 1)
        val plcStart = pos + 5
        if (plcSize < 12 || plcStart + plcSize > end) return null

        // PlcPcd has (n+1) 4-byte CPs followed by n 8-byte PCDs -> 4*(n+1) + 8*n = plcSize -> 12*n = plcSize - 4
        val pieceCount = (plcSize - 4) / 12
        if (pieceCount <= 0) return null

        val sb = StringBuilder()
        val pcdBase = plcStart + (pieceCount + 1) * 4
        for (i in 0 until pieceCount) {
            if (sb.length >= maxChars + 512) break
            val cpStart = tbb.getInt(plcStart + i * 4)
            val cpEnd = tbb.getInt(plcStart + (i + 1) * 4)
            val charCount = (cpEnd - cpStart).coerceAtLeast(0).coerceAtMost(maxChars)
            val fcValue = tbb.getInt(pcdBase + i * 8 + 2)
            val isCompressedAnsi = (fcValue and 0x40000000) != 0
            val byteOffset = if (isCompressedAnsi) (fcValue and 0x3FFFFFFF) / 2 else (fcValue and 0x3FFFFFFF)
            val byteLen = if (isCompressedAnsi) charCount else charCount * 2
            if (byteOffset < 0 || byteOffset >= wordStream.size || byteLen <= 0) continue
            val safeLen = byteLen.coerceAtMost(wordStream.size - byteOffset)
            if (isCompressedAnsi) {
                sb.append(String(wordStream, byteOffset, safeLen, StandardCharsets.ISO_8859_1))
            } else {
                sb.append(String(wordStream, byteOffset, safeLen - (safeLen % 2), StandardCharsets.UTF_16LE))
            }
        }
        return sb.toString()
    }

    private fun extractReadableRunsFromWordStream(wordStream: ByteArray, maxChars: Int): String {
        val startOffset = if (wordStream.size >= 1024) 512 else 32.coerceAtMost(wordStream.size)

        // Pass 1: Extract UTF-16LE readable runs (common in Word 97-2003 documents)
        val utf16Sb = StringBuilder()
        val utf16Run = StringBuilder()
        var i = startOffset
        while (i + 1 < wordStream.size) {
            val lo = wordStream[i].toInt() and 0xFF
            val hi = wordStream[i + 1].toInt() and 0xFF
            val codeUnit = lo or (hi shl 8)
            val isReadable = (codeUnit in 0x20..0x7E) || codeUnit == 0x0A || codeUnit == 0x0D || codeUnit == 0x09 ||
                (codeUnit in 0x00A0..0x024F)
            if (isReadable) {
                utf16Run.append(codeUnit.toChar())
            } else {
                if (utf16Run.length >= 6) {
                    utf16Sb.append(utf16Run).append('\n')
                    if (utf16Sb.length >= maxChars) break
                }
                utf16Run.setLength(0)
            }
            i += 2
        }
        if (utf16Run.length >= 6 && utf16Sb.length < maxChars) {
            utf16Sb.append(utf16Run)
        }
        if (utf16Sb.length >= 16) {
            return utf16Sb.toString()
        }

        // Pass 2: Extract 8-bit ASCII/Windows-1252 readable runs
        val sb = StringBuilder()
        val currentRun = StringBuilder()
        for (idx in startOffset until wordStream.size) {
            val b = wordStream[idx].toInt() and 0xFF
            if ((b in 0x20..0x7E) || b == 0x0A || b == 0x0D || b == 0x09) {
                currentRun.append(b.toChar())
            } else {
                if (currentRun.length >= 6) {
                    sb.append(currentRun).append('\n')
                    if (sb.length >= maxChars) break
                }
                currentRun.setLength(0)
            }
        }
        if (currentRun.length >= 6 && sb.length < maxChars) {
            sb.append(currentRun)
        }
        return if (sb.length >= utf16Sb.length) sb.toString() else utf16Sb.toString()
    }

    private fun processXls(
        archive: Ole2CompoundFileReader.Ole2Archive,
        file: File,
        inspection: AttachmentInspectionResult.Valid,
        limits: AttachmentLimits,
    ): ProcessedAttachmentResult {
        val stream = archive.readStream("Workbook") ?: archive.readStream("Book")
            ?: return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is missing the Excel Workbook stream.",
                diagnosticCode = "ERR_CORRUPT_XLS",
            )
        if (stream.size < 8) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is truncated or corrupted.",
                diagnosticCode = "ERR_CORRUPT_XLS",
            )
        }

        val bb = ByteBuffer.wrap(stream).order(ByteOrder.LITTLE_ENDIAN)
        val sheetNames = mutableListOf<String>()
        val sheetOffsets = mutableListOf<Int>()
        val sst = mutableListOf<String>()

        // Pass 1: Read workbook globals (detect FILEPASS encryption, BOUNDSHEET names, SST shared strings)
        var pos = 0
        var inGlobals = true
        while (pos + 4 <= stream.size) {
            val recId = bb.getShort(pos).toInt() and 0xFFFF
            val recLen = bb.getShort(pos + 2).toInt() and 0xFFFF
            val dataStart = pos + 4
            if (dataStart + recLen > stream.size) break

            when (recId) {
                0x002F -> { // FILEPASS -> encrypted workbook
                    return ProcessedAttachmentResult.Failure(
                        userMessage = "'${inspection.sanitizedFileName}' is password-protected / encrypted and cannot be read.",
                        diagnosticCode = "ERR_ENCRYPTED_XLS",
                    )
                }
                0x0085 -> { // BOUNDSHEET
                    if (recLen >= 8) {
                        val bofOffset = bb.getInt(dataStart)
                        val nameLen = stream[dataStart + 6].toInt() and 0xFF
                        val flags = stream[dataStart + 7].toInt() and 0xFF
                        val isUtf16 = (flags and 0x01) != 0
                        val nameStart = dataStart + 8
                        val byteCount = if (isUtf16) nameLen * 2 else nameLen
                        val safeCount = byteCount.coerceAtMost((dataStart + recLen) - nameStart).coerceAtLeast(0)
                        val name = if (isUtf16) {
                            String(stream, nameStart, safeCount - (safeCount % 2), StandardCharsets.UTF_16LE)
                        } else {
                            String(stream, nameStart, safeCount, StandardCharsets.ISO_8859_1)
                        }
                        sheetNames += name.ifBlank { "Sheet${sheetNames.size + 1}" }
                        sheetOffsets += bofOffset
                    }
                }
                0x00FC -> { // SST (Shared String Table, optionally spanning CONTINUE 0x003C records)
                    parseBiff8Sst(stream, pos, sst)
                }
                0x000A -> { // EOF
                    if (inGlobals) {
                        inGlobals = false
                        break
                    }
                }
            }
            pos = dataStart + recLen
        }

        // Pass 2: Parse each sheet's cell records
        val sb = StringBuilder()
        val notes = mutableListOf<String>()
        val sheetsToRead = sheetOffsets.indices.take(limits.maxSpreadsheetSheets)
        if (sheetOffsets.size > limits.maxSpreadsheetSheets) {
            notes += "sheets capped at ${limits.maxSpreadsheetSheets} of ${sheetOffsets.size}"
        }

        for (idx in sheetsToRead) {
            val name = sheetNames[idx]
            val startOff = sheetOffsets[idx]
            if (startOff < 0 || startOff >= stream.size) continue

            val rowsMap = sortedMapOf<Int, MutableMap<Int, String>>()
            var rowsTruncated = false
            var colsTruncated = false
            var sPos = startOff

            while (sPos + 4 <= stream.size) {
                val recId = bb.getShort(sPos).toInt() and 0xFFFF
                val recLen = bb.getShort(sPos + 2).toInt() and 0xFFFF
                val d = sPos + 4
                if (d + recLen > stream.size) break
                if (recId == 0x000A) break // Sheet EOF

                fun putCell(row: Int, col: Int, value: String) {
                    if (row >= limits.maxSpreadsheetRowsPerSheet) {
                        rowsTruncated = true
                        return
                    }
                    if (col >= limits.maxSpreadsheetColsPerSheet) {
                        colsTruncated = true
                        return
                    }
                    rowsMap.getOrPut(row) { sortedMapOf() }[col] = value
                }

                when (recId) {
                    0x00FD -> if (recLen >= 10) { // LABELSST
                        val row = bb.getShort(d).toInt() and 0xFFFF
                        val col = bb.getShort(d + 2).toInt() and 0xFFFF
                        val sstIdx = bb.getInt(d + 6)
                        putCell(row, col, sst.getOrElse(sstIdx) { "" })
                    }
                    0x0203 -> if (recLen >= 14) { // NUMBER
                        val row = bb.getShort(d).toInt() and 0xFFFF
                        val col = bb.getShort(d + 2).toInt() and 0xFFFF
                        val num = bb.getDouble(d + 6)
                        putCell(row, col, formatExcelNumber(num))
                    }
                    0x027E -> if (recLen >= 10) { // RK
                        val row = bb.getShort(d).toInt() and 0xFFFF
                        val col = bb.getShort(d + 2).toInt() and 0xFFFF
                        val rk = bb.getInt(d + 6)
                        putCell(row, col, formatExcelNumber(decodeRkNumber(rk)))
                    }
                    0x00BD -> if (recLen >= 10) { // MULRK
                        val row = bb.getShort(d).toInt() and 0xFFFF
                        val firstCol = bb.getShort(d + 2).toInt() and 0xFFFF
                        val count = (recLen - 6) / 6
                        for (k in 0 until count) {
                            val rk = bb.getInt(d + 4 + k * 6 + 2)
                            putCell(row, firstCol + k, formatExcelNumber(decodeRkNumber(rk)))
                        }
                    }
                    0x0204 -> if (recLen >= 8) { // LABEL
                        val row = bb.getShort(d).toInt() and 0xFFFF
                        val col = bb.getShort(d + 2).toInt() and 0xFFFF
                        val strLen = bb.getShort(d + 6).toInt() and 0xFFFF
                        if (d + 8 < d + recLen) {
                            val flags = stream[d + 8].toInt() and 0xFF
                            val isUtf16 = (flags and 0x01) != 0
                            val textStart = d + 9
                            val byteLen = if (isUtf16) strLen * 2 else strLen
                            val safeLen = byteLen.coerceAtMost((d + recLen) - textStart).coerceAtLeast(0)
                            val txt = if (isUtf16) {
                                String(stream, textStart, safeLen - (safeLen % 2), StandardCharsets.UTF_16LE)
                            } else {
                                String(stream, textStart, safeLen, StandardCharsets.ISO_8859_1)
                            }
                            putCell(row, col, txt)
                        }
                    }
                    0x0205 -> if (recLen >= 8) { // BOOLERR
                        val row = bb.getShort(d).toInt() and 0xFFFF
                        val col = bb.getShort(d + 2).toInt() and 0xFFFF
                        val value = stream[d + 6].toInt() and 0xFF
                        val isErr = stream[d + 7].toInt() != 0
                        putCell(row, col, if (isErr) "#ERR" else if (value != 0) "TRUE" else "FALSE")
                    }
                    0x0006 -> if (recLen >= 14) { // FORMULA cached numeric result
                        val row = bb.getShort(d).toInt() and 0xFFFF
                        val col = bb.getShort(d + 2).toInt() and 0xFFFF
                        val marker1 = stream[d + 12].toInt() and 0xFF
                        val marker2 = stream[d + 13].toInt() and 0xFF
                        if (!(marker1 == 0xFF && marker2 == 0xFF)) {
                            val num = bb.getDouble(d + 6)
                            putCell(row, col, formatExcelNumber(num))
                        }
                    }
                }
                sPos = d + recLen
            }

            sb.append("### Sheet: ").append(name).append('\n')
            if (rowsMap.isEmpty()) {
                sb.append("(empty worksheet)\n\n")
                continue
            }
            val maxCol = rowsMap.values.maxOf { it.keys.maxOrNull() ?: 0 }.coerceAtMost(limits.maxSpreadsheetColsPerSheet - 1)
            val colCount = maxCol + 1
            var rowRendered = 0
            for ((_, cols) in rowsMap) {
                val cells = (0 until colCount).map { c ->
                    cols[c].orEmpty().replace("|", "\\|").replace('\n', ' ').trim().take(140)
                }
                val line = "| " + cells.joinToString(" | ") + " |\n"
                if (sb.length + line.length > limits.maxExtractedCharsPerFile) {
                    notes += "character cap ${limits.maxExtractedCharsPerFile}"
                    break
                }
                sb.append(line)
                if (rowRendered == 0) {
                    sb.append("| ").append(List(colCount) { "---" }.joinToString(" | ")).append(" |\n")
                }
                rowRendered++
            }
            sb.append('\n')
            if (rowsTruncated) notes += "$name capped at ${limits.maxSpreadsheetRowsPerSheet} rows"
            if (colsTruncated) notes += "$name capped at ${limits.maxSpreadsheetColsPerSheet} columns"
            if (sb.length >= limits.maxExtractedCharsPerFile) break
        }

        val cleaned = sb.toString().trim()
        if (cleaned.isEmpty()) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' contained no readable Excel BIFF8 cell data.",
                diagnosticCode = "ERR_EMPTY_XLS",
            )
        }
        val bounded = TextStructuredAttachmentProcessor.truncateWithNote(cleaned, limits.maxExtractedCharsPerFile, "characters of XLS workbook")
        val note = (notes + listOfNotNull(bounded.note)).distinct().joinToString("; ").ifBlank { null }
        return ProcessedAttachmentResult.Success(
            verifiedMimeType = inspection.verifiedMimeType,
            category = AttachmentCategory.SPREADSHEET,
            managedFilePath = file.absolutePath,
            sizeBytes = file.length(),
            extractedText = bounded.text,
            isTruncated = note != null,
            truncationNote = note,
            pageCount = sheetsToRead.size,
            warningMessage = inspection.warningMessage,
        )
    }

    private fun parseBiff8Sst(stream: ByteArray, sstRecordPos: Int, out: MutableList<String>) {
        val bb = ByteBuffer.wrap(stream).order(ByteOrder.LITTLE_ENDIAN)
        val sstLen = bb.getShort(sstRecordPos + 2).toInt() and 0xFFFF
        if (sstLen < 8 || sstRecordPos + 4 + sstLen > stream.size) return
        val uniqueCount = bb.getInt(sstRecordPos + 8).coerceIn(0, 50_000)

        var recEnd = sstRecordPos + 4 + sstLen
        var cursor = sstRecordPos + 12

        fun advanceToContinueIfNeeded(): Boolean {
            if (cursor < recEnd) return true
            if (recEnd + 4 > stream.size) return false
            val nextId = bb.getShort(recEnd).toInt() and 0xFFFF
            val nextLen = bb.getShort(recEnd + 2).toInt() and 0xFFFF
            if (nextId != 0x003C || recEnd + 4 + nextLen > stream.size) return false
            cursor = recEnd + 4
            recEnd = cursor + nextLen
            return true
        }

        for (i in 0 until uniqueCount) {
            if (!advanceToContinueIfNeeded() || cursor + 3 > recEnd) break
            val charCount = bb.getShort(cursor).toInt() and 0xFFFF
            val flags = stream[cursor + 2].toInt() and 0xFF
            cursor += 3
            var isUtf16 = (flags and 0x01) != 0
            val hasExtended = (flags and 0x04) != 0
            val hasRichText = (flags and 0x08) != 0
            var rtRuns = 0
            var extSize = 0
            if (hasRichText && cursor + 2 <= recEnd) {
                rtRuns = bb.getShort(cursor).toInt() and 0xFFFF
                cursor += 2
            }
            if (hasExtended && cursor + 4 <= recEnd) {
                extSize = bb.getInt(cursor)
                cursor += 4
            }

            val sb = StringBuilder(charCount.coerceAtMost(256))
            var remaining = charCount
            while (remaining > 0) {
                if (cursor >= recEnd) {
                    if (!advanceToContinueIfNeeded() || cursor >= recEnd) break
                    val contFlags = stream[cursor].toInt() and 0xFF
                    cursor++
                    isUtf16 = (contFlags and 0x01) != 0
                }
                val bytesPerChar = if (isUtf16) 2 else 1
                val availChars = ((recEnd - cursor) / bytesPerChar).coerceAtLeast(0)
                if (availChars == 0) break
                val take = remaining.coerceAtMost(availChars)
                if (isUtf16) {
                    sb.append(String(stream, cursor, take * 2, StandardCharsets.UTF_16LE))
                } else {
                    sb.append(String(stream, cursor, take, StandardCharsets.ISO_8859_1))
                }
                cursor += take * bytesPerChar
                remaining -= take
            }
            out += sb.toString()

            var skipBytes = (rtRuns * 4) + extSize
            while (skipBytes > 0) {
                if (cursor >= recEnd && !advanceToContinueIfNeeded()) break
                val step = skipBytes.coerceAtMost(recEnd - cursor)
                if (step <= 0) break
                cursor += step
                skipBytes -= step
            }
        }
    }

    private fun decodeRkNumber(rk: Int): Double {
        val isDiv100 = (rk and 0x01) != 0
        val isInt = (rk and 0x02) != 0
        val base = if (isInt) {
            (rk shr 2).toDouble()
        } else {
            val bits = (rk and -4).toLong() shl 32
            java.lang.Double.longBitsToDouble(bits)
        }
        return if (isDiv100) base / 100.0 else base
    }

    private fun formatExcelNumber(value: Double): String {
        if (value.isNaN() || value.isInfinite()) return ""
        val asLong = value.toLong()
        return if (value == asLong.toDouble() && kotlin.math.abs(value) < 1e15) {
            asLong.toString()
        } else {
            String.format(Locale.US, "%.6g", value).trim()
        }
    }

    private fun processPpt(
        archive: Ole2CompoundFileReader.Ole2Archive,
        file: File,
        inspection: AttachmentInspectionResult.Valid,
        limits: AttachmentLimits,
    ): ProcessedAttachmentResult {
        val pptStream = archive.readStream("PowerPoint Document")
            ?: return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' is missing the PowerPoint Document stream.",
                diagnosticCode = "ERR_CORRUPT_PPT",
            )
        val bb = ByteBuffer.wrap(pptStream).order(ByteOrder.LITTLE_ENDIAN)
        val texts = mutableListOf<String>()
        var pos = 0
        var slideCount = 0

        // Scan PPT binary record headers (8 bytes: verInst[2], recType[2], recLen[4])
        while (pos + 8 <= pptStream.size && texts.size < 2000) {
            val verInst = bb.getShort(pos).toInt() and 0xFFFF
            val recVer = verInst and 0x000F
            val recType = bb.getShort(pos + 2).toInt() and 0xFFFF
            val recLen = bb.getInt(pos + 4)

            if (recLen < 0 || pos + 8L + recLen > pptStream.size) {
                pos += 8
                continue
            }

            if (recType == 0x03EE) { // Slide container
                slideCount++
                texts += "\n--- Slide $slideCount ---"
            }

            if (recVer == 0x0F) {
                // Container record -> descend into its children
                pos += 8
            } else {
                when (recType) {
                    0x0FA0 -> { // TextCharsAtom (UTF-16LE)
                        val text = String(pptStream, pos + 8, recLen - (recLen % 2), StandardCharsets.UTF_16LE)
                            .replace('\r', '\n')
                            .trim()
                        if (text.isNotEmpty()) texts += text
                    }
                    0x0FA8 -> { // TextBytesAtom (ISO-8859-1)
                        val text = String(pptStream, pos + 8, recLen, StandardCharsets.ISO_8859_1)
                            .replace('\r', '\n')
                            .trim()
                        if (text.isNotEmpty()) texts += text
                    }
                }
                pos += 8 + recLen
            }
        }

        val cleaned = texts.joinToString("\n").replace(Regex("""\n{3,}"""), "\n\n").trim()
        if (cleaned.isEmpty()) {
            return ProcessedAttachmentResult.Failure(
                userMessage = "'${inspection.sanitizedFileName}' contained no readable PowerPoint text records.",
                diagnosticCode = "ERR_EMPTY_PPT",
            )
        }
        val bounded = TextStructuredAttachmentProcessor.truncateWithNote(cleaned, limits.maxExtractedCharsPerFile, "characters of PPT text")
        return ProcessedAttachmentResult.Success(
            verifiedMimeType = inspection.verifiedMimeType,
            category = AttachmentCategory.PRESENTATION,
            managedFilePath = file.absolutePath,
            sizeBytes = file.length(),
            extractedText = bounded.text,
            isTruncated = bounded.isTruncated,
            truncationNote = bounded.note,
            pageCount = slideCount.takeIf { it > 0 },
            warningMessage = inspection.warningMessage ?: "Legacy .ppt slides extracted from binary text atoms.",
        )
    }
}
