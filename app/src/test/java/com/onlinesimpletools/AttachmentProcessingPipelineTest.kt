package com.onlinesimpletools

import com.onlinesimpletools.trayi.attachments.AttachmentCategory
import com.onlinesimpletools.trayi.attachments.AttachmentLimits
import com.onlinesimpletools.trayi.attachments.AttachmentProcessingCoordinator
import com.onlinesimpletools.trayi.attachments.AttachmentProcessingState
import com.onlinesimpletools.trayi.attachments.AttachmentSource
import com.onlinesimpletools.trayi.attachments.AttachmentStorageManager
import com.onlinesimpletools.trayi.attachments.ImageProcessorBridge
import com.onlinesimpletools.trayi.attachments.MediaInspectionResult
import com.onlinesimpletools.trayi.attachments.MediaProcessorBridge
import com.onlinesimpletools.trayi.attachments.NormalizedImageResult
import com.onlinesimpletools.trayi.attachments.PdfRasterizationResult
import com.onlinesimpletools.trayi.attachments.PdfRasterizer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Comprehensive tests for Trayi's multi-format local attachment validation,
 * security hardening, extraction, and bounded-resource pipeline.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentProcessingPipelineTest {

    private lateinit var tempRoot: File
    private lateinit var storage: AttachmentStorageManager
    private lateinit var coordinator: AttachmentProcessingCoordinator

    @Before
    fun setUp() {
        tempRoot = File(System.getProperty("java.io.tmpdir"), "trayi_att_test_${System.nanoTime()}")
        tempRoot.mkdirs()
        storage = AttachmentStorageManager(tempRoot)
        coordinator = AttachmentProcessingCoordinator(
            storageManager = storage,
            limits = AttachmentLimits(),
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun bytesSource(
        name: String,
        bytes: ByteArray,
        mime: String? = null,
        declaredSize: Long? = bytes.size.toLong(),
    ): AttachmentSource = AttachmentSource(
        sourceId = "test://$name-${bytes.size}",
        displayName = name,
        declaredMimeType = mime,
        declaredSizeBytes = declaredSize,
        openStream = { ByteArrayInputStream(bytes) },
    )

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((path, data) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    // -------------------------------------------------------------------------
    // 1. Security & Validation (Executables, Spoofing, Oversized, Empty, ZIP Bombs)
    // -------------------------------------------------------------------------

    @Test
    fun rejectsDisguisedExecutablesAndGenericArchivesAndCleansUpStaging() = runBlocking {
        // ELF binary disguised as .txt
        val elfBytes = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 0x02, 0x01, 0x01, 0x00)
        val elfResult = coordinator.processSource(bytesSource("notes.txt", elfBytes, "text/plain"))
        assertEquals(AttachmentProcessingState.FAILED, elfResult.state)
        assertTrue(elfResult.errorMessage!!.contains("executable", ignoreCase = true) || elfResult.errorMessage!!.contains("security", ignoreCase = true))

        // Windows PE (.exe) disguised as .csv
        val peBytes = byteArrayOf('M'.code.toByte(), 'Z'.code.toByte(), 0x90.toByte(), 0x00, 0x03, 0x00)
        val peResult = coordinator.processSource(bytesSource("budget.csv", peBytes, "text/csv"))
        assertEquals(AttachmentProcessingState.FAILED, peResult.state)

        // Generic ZIP archive (not DOCX/XLSX/PPTX/ODT/EPUB)
        val genericZip = buildZip(mapOf("readme.txt" to "hello".toByteArray()))
        val zipResult = coordinator.processSource(bytesSource("archive.zip", genericZip, "application/zip"))
        assertEquals(AttachmentProcessingState.FAILED, zipResult.state)

        // Android APK disguised as .docx
        val apkZip = buildZip(
            mapOf(
                "AndroidManifest.xml" to "<manifest/>".toByteArray(),
                "classes.dex" to byteArrayOf('d'.code.toByte(), 'e'.code.toByte(), 'x'.code.toByte(), 0x0A),
            ),
        )
        val apkResult = coordinator.processSource(bytesSource("fake.docx", apkZip, "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
        assertEquals(AttachmentProcessingState.FAILED, apkResult.state)

        // Staging directory should have zero leftover files after rejections
        val stagingFiles = File(tempRoot, "staging").listFiles().orEmpty()
        assertEquals(0, stagingFiles.size)
    }

    @Test
    fun rejectsEmptyAndOversizedFilesCleanly() = runBlocking {
        val emptyResult = coordinator.processSource(bytesSource("empty.txt", ByteArray(0), "text/plain"))
        assertEquals(AttachmentProcessingState.FAILED, emptyResult.state)
        assertTrue(emptyResult.errorMessage!!.contains("empty", ignoreCase = true))

        val tightCoordinator = AttachmentProcessingCoordinator(
            storageManager = storage,
            limits = AttachmentLimits(maxFileSizeBytes = 1024L),
            ioDispatcher = Dispatchers.Unconfined,
        )
        // Oversized via declared size
        val declaredBig = tightCoordinator.processSource(
            bytesSource("huge.txt", ByteArray(2048) { 'A'.code.toByte() }, "text/plain", declaredSize = 2048L),
        )
        assertEquals(AttachmentProcessingState.FAILED, declaredBig.state)
        assertTrue(declaredBig.errorMessage!!.contains("limit", ignoreCase = true))

        // Oversized when SAF lies about size (declaredSize = null)
        val undeclaredBig = tightCoordinator.processSource(
            bytesSource("sneaky.txt", ByteArray(2048) { 'B'.code.toByte() }, "text/plain", declaredSize = null),
        )
        assertEquals(AttachmentProcessingState.FAILED, undeclaredBig.state)
        assertTrue(undeclaredBig.errorMessage!!.contains("limit", ignoreCase = true))
    }

    @Test
    fun blocksZipSlipAndZipBombInOoxmlContainers() = runBlocking {
        // Zip-Slip path traversal entry inside a DOCX
        val traversalDocx = buildZip(
            mapOf(
                "[Content_Types].xml" to "<Types/>".toByteArray(),
                "word/document.xml" to "<w:document><w:body><w:p><w:r><w:t>Hi</w:t></w:r></w:p></w:body></w:document>".toByteArray(),
                "../../evil.txt" to "pwned".toByteArray(),
            ),
        )
        val slipResult = coordinator.processSource(bytesSource("evil.docx", traversalDocx))
        assertEquals(AttachmentProcessingState.FAILED, slipResult.state)
        assertTrue(slipResult.errorMessage!!.contains("path", ignoreCase = true) || slipResult.errorMessage!!.contains("unsafe", ignoreCase = true))

        // High compression ratio ZIP bomb (1 MB of zeros compresses to ~1 KB -> ratio ~1000x > 100x limit)
        val bombPayload = ByteArray(1_500_000) { '0'.code.toByte() }
        val bombDocx = buildZip(
            mapOf(
                "[Content_Types].xml" to "<Types/>".toByteArray(),
                "word/document.xml" to bombPayload,
            ),
        )
        val bombResult = coordinator.processSource(bytesSource("bomb.docx", bombDocx))
        assertEquals(AttachmentProcessingState.FAILED, bombResult.state)
        assertTrue(
            bombResult.errorMessage!!.contains("compression", ignoreCase = true) ||
                bombResult.errorMessage!!.contains("limit", ignoreCase = true) ||
                bombResult.errorMessage!!.contains("unsafe", ignoreCase = true),
        )
    }

    // -------------------------------------------------------------------------
    // 2. Office Documents: DOCX, XLSX, PPTX, ODT, EPUB, Legacy OLE2 (DOC/XLS/PPT)
    // -------------------------------------------------------------------------

    @Test
    fun extractsDocxParagraphsAndTablesCleanly() = runBlocking {
        val docXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p><w:r><w:t>Quarterly Engineering Review</w:t></w:r></w:p>
                <w:tbl>
                  <w:tr>
                    <w:tc><w:p><w:r><w:t>Metric</w:t></w:r></w:p></w:tc>
                    <w:tc><w:p><w:r><w:t>Value</w:t></w:r></w:p></w:tc>
                  </w:tr>
                  <w:tr>
                    <w:tc><w:p><w:r><w:t>Latency</w:t></w:r></w:p></w:tc>
                    <w:tc><w:p><w:r><w:t>42ms</w:t></w:r></w:p></w:tc>
                  </w:tr>
                </w:tbl>
              </w:body>
            </w:document>
        """.trimIndent()

        val docxBytes = buildZip(
            mapOf(
                "[Content_Types].xml" to "<Types/>".toByteArray(),
                "word/document.xml" to docXml.toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val res = coordinator.processSource(bytesSource("review.docx", docxBytes))
        assertEquals(AttachmentProcessingState.READY, res.state)
        assertEquals(AttachmentCategory.DOCUMENT, res.category)
        assertTrue(res.extractedText!!.contains("Quarterly Engineering Review"))
        assertTrue(res.extractedText!!.contains("Metric | Value"))
        assertTrue(res.extractedText!!.contains("Latency | 42ms"))
    }

    @Test
    fun extractsXlsxMultiSheetSharedStringsAndEnforcesRowTruncation() = runBlocking {
        val workbookXml = """
            <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                      xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <sheets>
                <sheet name="Revenue" sheetId="1" r:id="rId1"/>
                <sheet name="Notes" sheetId="2" r:id="rId2"/>
              </sheets>
            </workbook>
        """.trimIndent()
        val relsXml = """
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Target="worksheets/sheet1.xml"/>
              <Relationship Id="rId2" Target="worksheets/sheet2.xml"/>
            </Relationships>
        """.trimIndent()
        val sharedStringsXml = """
            <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <si><t>Region</t></si>
              <si><t>North</t></si>
              <si><t>South</t></si>
            </sst>
        """.trimIndent()
        val sheet1Xml = """
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="inlineStr"><is><t>Sales</t></is></c></row>
                <row r="2"><c r="A2" t="s"><v>1</v></c><c r="B2"><v>1200</v></c></row>
                <row r="3"><c r="A3" t="s"><v>2</v></c><c r="B3"><v>980</v></c></row>
                <row r="4"><c r="A4" t="s"><v>2</v></c><c r="B4"><v>777</v></c></row>
              </sheetData>
            </worksheet>
        """.trimIndent()
        val sheet2Xml = """
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>Forecast looks healthy</t></is></c></row>
              </sheetData>
            </worksheet>
        """.trimIndent()

        val xlsxBytes = buildZip(
            mapOf(
                "[Content_Types].xml" to "<Types/>".toByteArray(),
                "xl/workbook.xml" to workbookXml.toByteArray(),
                "xl/_rels/workbook.xml.rels" to relsXml.toByteArray(),
                "xl/sharedStrings.xml" to sharedStringsXml.toByteArray(),
                "xl/worksheets/sheet1.xml" to sheet1Xml.toByteArray(),
                "xl/worksheets/sheet2.xml" to sheet2Xml.toByteArray(),
            ),
        )

        val limitedCoordinator = AttachmentProcessingCoordinator(
            storageManager = storage,
            limits = AttachmentLimits(maxSpreadsheetRowsPerSheet = 2),
            ioDispatcher = Dispatchers.Unconfined,
        )
        val res = limitedCoordinator.processSource(bytesSource("q4.xlsx", xlsxBytes))
        assertEquals(AttachmentProcessingState.READY, res.state)
        assertEquals(AttachmentCategory.SPREADSHEET, res.category)
        val xlsxText = res.extractedText.orEmpty()
        assertTrue(xlsxText.contains("### Sheet: Revenue"))
        assertTrue(xlsxText.contains("Region | Sales"))
        assertTrue(xlsxText.contains("North | 1200"))
        assertTrue(xlsxText.contains("### Sheet: Notes"))
        assertTrue(xlsxText.contains("Forecast looks healthy"))
        assertTrue(res.isTruncated)
        assertNotNull(res.truncationNote)
    }

    @Test
    fun extractsPptxSlidesAndSpeakerNotesInNumericOrder() = runBlocking {
        val slide1 = """
            <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                   xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>Architecture Overview</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld>
            </p:sld>
        """.trimIndent()
        val slide2 = """
            <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                   xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>Rollout Timeline</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld>
            </p:sld>
        """.trimIndent()
        val note1 = """
            <p:notes xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                     xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>Emphasize zero-cloud-sync privacy.</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld>
            </p:notes>
        """.trimIndent()

        val pptxBytes = buildZip(
            mapOf(
                "[Content_Types].xml" to "<Types/>".toByteArray(),
                "ppt/presentation.xml" to "<p:presentation xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\"/>".toByteArray(),
                "ppt/slides/slide2.xml" to slide2.toByteArray(),
                "ppt/slides/slide1.xml" to slide1.toByteArray(),
                "ppt/notesSlides/notesSlide1.xml" to note1.toByteArray(),
            ),
        )

        val res = coordinator.processSource(bytesSource("deck.pptx", pptxBytes))
        assertEquals(AttachmentProcessingState.READY, res.state)
        assertEquals(AttachmentCategory.PRESENTATION, res.category)
        assertEquals(2, res.pageCount)
        val text = res.extractedText!!
        assertTrue(text.indexOf("Architecture Overview") < text.indexOf("Rollout Timeline"))
        assertTrue(text.contains("Emphasize zero-cloud-sync privacy."))
    }

    @Test
    fun extractsOdtAndEpubDocuments() = runBlocking {
        // ODT
        val odtContent = """
            <office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
                                     xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
              <office:body><office:text>
                <text:h>OpenDocument Heading</text:h>
                <text:p>This is an ODT paragraph with details.</text:p>
              </office:text></office:body>
            </office:document-content>
        """.trimIndent()
        val odtBytes = buildZip(
            mapOf(
                "mimetype" to "application/vnd.oasis.opendocument.text".toByteArray(),
                "content.xml" to odtContent.toByteArray(),
            ),
        )
        val odtRes = coordinator.processSource(bytesSource("memo.odt", odtBytes))
        assertEquals(AttachmentProcessingState.READY, odtRes.state)
        assertEquals(AttachmentCategory.DOCUMENT, odtRes.category)
        assertTrue(odtRes.extractedText!!.contains("OpenDocument Heading"))
        assertTrue(odtRes.extractedText!!.contains("This is an ODT paragraph with details."))

        // EPUB
        val containerXml = """
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>
        """.trimIndent()
        val opfXml = """
            <package xmlns="http://www.idpf.org/2007/opf">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Trayi Handbook</dc:title></metadata>
              <manifest><item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
              <spine><itemref idref="ch1"/></spine>
            </package>
        """.trimIndent()
        val ch1Xhtml = """
            <html><body><h1>Chapter One</h1><script>alert('xss')</script><p>Privacy belongs to the user.</p></body></html>
        """.trimIndent()
        val epubBytes = buildZip(
            mapOf(
                "mimetype" to "application/epub+zip".toByteArray(),
                "META-INF/container.xml" to containerXml.toByteArray(),
                "OEBPS/content.opf" to opfXml.toByteArray(),
                "OEBPS/ch1.xhtml" to ch1Xhtml.toByteArray(),
            ),
        )
        val epubRes = coordinator.processSource(bytesSource("handbook.epub", epubBytes))
        assertEquals(AttachmentProcessingState.READY, epubRes.state)
        assertEquals(AttachmentCategory.DOCUMENT, epubRes.category)
        assertTrue(epubRes.extractedText!!.contains("Chapter One"))
        assertTrue(epubRes.extractedText!!.contains("Privacy belongs to the user."))
        assertFalse(epubRes.extractedText!!.contains("alert('xss')"))
    }

    private fun buildMinimalOle2File(streamName: String, streamPayload: ByteArray): ByteArray {
        // 4 sectors of 512 bytes: Header + Sector 0 (FAT) + Sector 1 (Directory) + Sector 2..N (Stream)
        val sectorSize = 512
        val dataSectors = ((streamPayload.size + sectorSize - 1) / sectorSize).coerceAtLeast(1)
        val totalBytes = sectorSize * (3 + dataSectors)
        val bytes = ByteArray(totalBytes)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        // OLE2 Header (512 bytes)
        val magic = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte())
        System.arraycopy(magic, 0, bytes, 0, 8)
        bb.putShort(24, 0x003E) // minor version
        bb.putShort(26, 0x0003) // major version 3
        bb.putShort(28, 0xFFFE.toShort()) // little-endian BOM
        bb.putShort(30, 9) // sectorShift = 9 (512 bytes)
        bb.putShort(32, 6) // miniSectorShift = 6 (64 bytes)
        bb.putInt(44, 1) // 1 FAT sector
        bb.putInt(48, 1) // firstDirSector = 1
        bb.putInt(56, 4096) // miniStreamCutoff = 4096 (force regular stream if >= 4096, or no miniStream)
        bb.putInt(60, -2) // firstMiniFatSector = ENDOFCHAIN
        bb.putInt(64, 0) // numMiniFatSectors = 0
        bb.putInt(68, -2) // firstDifatSector = ENDOFCHAIN
        bb.putInt(72, 0) // numDifatSectors = 0
        // DIFAT[0] = sector 0; rest = FREESECT (-1)
        bb.putInt(76, 0)
        for (i in 1 until 109) bb.putInt(76 + i * 4, -1)

        // Sector 0 (offset 512): FAT table
        val fatOff = sectorSize
        bb.putInt(fatOff + 0 * 4, -3) // FATSECT
        bb.putInt(fatOff + 1 * 4, -2) // Directory ENDOFCHAIN
        for (s in 0 until dataSectors) {
            val next = if (s + 1 < dataSectors) 2 + s + 1 else -2
            bb.putInt(fatOff + (2 + s) * 4, next)
        }
        for (i in (2 + dataSectors) until 128) bb.putInt(fatOff + i * 4, -1)

        // Sector 1 (offset 1024): Directory entries (128 bytes each)
        fun writeDirEntry(slot: Int, name: String, objType: Int, startSec: Int, size: Int) {
            val off = sectorSize * 2 + slot * 128
            val nameUtf16 = (name + "\u0000").toByteArray(StandardCharsets.UTF_16LE)
            System.arraycopy(nameUtf16, 0, bytes, off, nameUtf16.size.coerceAtMost(64))
            bb.putShort(off + 64, nameUtf16.size.coerceAtMost(64).toShort())
            bytes[off + 66] = objType.toByte()
            bb.putInt(off + 116, startSec)
            bb.putInt(off + 120, size)
        }
        writeDirEntry(0, "Root Entry", objType = 5, startSec = -2, size = 0)
        writeDirEntry(1, streamName, objType = 2, startSec = 2, size = streamPayload.size)

        // Sector 2.. (offset 1536): Stream data
        System.arraycopy(streamPayload, 0, bytes, sectorSize * 3, streamPayload.size)
        return bytes
    }

    @Test
    fun extractsLegacyOle2DocAndDetectsEncryptedOle2() = runBlocking {
        // Minimal valid OLE2 Compound File with a WordDocument stream containing readable UTF-16LE text
        val wordStream = ByteArray(128) +
            "Legacy Word Specification: Trayi supports classic DOC files reliably.".toByteArray(StandardCharsets.UTF_16LE) +
            ByteArray(128)
        val docBytes = buildMinimalOle2File("WordDocument", wordStream)

        val docRes = coordinator.processSource(bytesSource("spec.doc", docBytes, "application/msword"))
        assertEquals(AttachmentProcessingState.READY, docRes.state)
        assertEquals(AttachmentCategory.DOCUMENT, docRes.category)
        assertTrue(docRes.extractedText.orEmpty().contains("Legacy Word Specification"))

        // Encrypted OLE2 container with EncryptedPackage stream
        val encryptedDoc = buildMinimalOle2File("EncryptedPackage", ByteArray(256) { 0x42 })
        val encRes = coordinator.processSource(bytesSource("secret.doc", encryptedDoc, "application/msword"))
        assertEquals(AttachmentProcessingState.FAILED, encRes.state)
        assertTrue(
            encRes.errorMessage.orEmpty().contains("password", ignoreCase = true) ||
                encRes.errorMessage.orEmpty().contains("encrypted", ignoreCase = true),
        )
    }

    // -------------------------------------------------------------------------
    // 3. PDF Extraction (Plain, FlateDecode, Encrypted, Scanned Fallback)
    // -------------------------------------------------------------------------

    private fun buildMinimalPdf(streamContent: String, compress: Boolean = false, encrypted: Boolean = false): ByteArray {
        val rawStreamBytes = streamContent.toByteArray(StandardCharsets.ISO_8859_1)
        val finalStreamBytes = if (compress) {
            val deflater = Deflater()
            deflater.setInput(rawStreamBytes)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                out.write(buf, 0, n)
            }
            deflater.end()
            out.toByteArray()
        } else {
            rawStreamBytes
        }

        val out = ByteArrayOutputStream()
        fun writeAscii(s: String) = out.write(s.toByteArray(StandardCharsets.ISO_8859_1))

        writeAscii("%PDF-1.4\n")
        writeAscii("1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n")
        writeAscii("2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n")
        writeAscii("3 0 obj << /Type /Page /Parent 2 0 R /Contents 4 0 R >> endobj\n")
        val filterPart = if (compress) " /Filter /FlateDecode" else ""
        writeAscii("4 0 obj << /Length ${finalStreamBytes.size}$filterPart >>\nstream\n")
        out.write(finalStreamBytes)
        writeAscii("\nendstream\nendobj\n")
        val encryptEntry = if (encrypted) " /Encrypt 5 0 R" else ""
        writeAscii("trailer << /Root 1 0 R$encryptEntry >>\n%%EOF\n")
        return out.toByteArray()
    }

    @Test
    fun extractsTextFromUncompressedAndFlateCompressedPdfsAndRejectsEncryptedPdf() = runBlocking {
        val plainPdf = buildMinimalPdf("BT /F1 12 Tf (Trayi PDF Analysis Report) Tj ET", compress = false)
        val plainRes = coordinator.processSource(bytesSource("plain.pdf", plainPdf, "application/pdf"))
        assertEquals(AttachmentProcessingState.READY, plainRes.state)
        assertEquals(AttachmentCategory.PDF, plainRes.category)
        assertTrue(plainRes.extractedText!!.contains("Trayi PDF Analysis Report"))

        val flatePdf = buildMinimalPdf("BT /F1 12 Tf [(Compressed ) -10 (Flate PDF Text)] TJ ET", compress = true)
        val flateRes = coordinator.processSource(bytesSource("flate.pdf", flatePdf, "application/pdf"))
        assertEquals(AttachmentProcessingState.READY, flateRes.state)
        assertTrue(flateRes.extractedText!!.contains("Compressed Flate PDF Text"))

        val encryptedPdf = buildMinimalPdf("BT (Hidden) Tj ET", encrypted = true)
        val encRes = coordinator.processSource(bytesSource("locked.pdf", encryptedPdf, "application/pdf"))
        assertEquals(AttachmentProcessingState.FAILED, encRes.state)
        assertTrue(encRes.errorMessage!!.contains("password", ignoreCase = true) || encRes.errorMessage!!.contains("encrypted", ignoreCase = true))
    }

    @Test
    fun scannedPdfWithNoTextLayerUsesRasterizerFallbackAndReportsWarning() = runBlocking {
        val fakeRasterizer = PdfRasterizer { _, attachmentId, storageManager, _, _, _ ->
            val pageImg = storageManager.allocateStagingDerivedFile(attachmentId, "page1", "jpg")
            pageImg.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00))
            PdfRasterizationResult(
                pageCount = 2,
                previewThumbnailPath = pageImg.absolutePath,
                renderedPageImagePaths = listOf(pageImg.absolutePath),
            )
        }
        val coordWithRaster = AttachmentProcessingCoordinator(
            storageManager = storage,
            pdfRasterizer = fakeRasterizer,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val scannedPdf = buildMinimalPdf("q 100 0 0 100 0 0 cm /Im0 Do Q", compress = false)
        val res = coordWithRaster.processSource(bytesSource("scan.pdf", scannedPdf, "application/pdf"))
        assertEquals(AttachmentProcessingState.READY, res.state)
        assertEquals(AttachmentCategory.PDF, res.category)
        assertEquals(2, res.pageCount)
        assertEquals(1, res.derivedImagePaths.size)
        assertTrue(res.warningMessage!!.contains("scanned", ignoreCase = true))
    }

    // -------------------------------------------------------------------------
    // 4. Structured Text, RTF, HTML, XML/XXE, SVG, CSV/TSV, JSON/JSONL, Code
    // -------------------------------------------------------------------------

    @Test
    fun extractsRtfHtmlXmlSvgCsvTsvJsonJsonlAndCodeWithSecurityGuards() = runBlocking {
        // RTF
        val rtf = """{\rtf1\ansi{\fonttbl\f0 Arial;}{\stylesheet Normal;}Hello\tab World\par Line 2\'e9}"""
        val rtfRes = coordinator.processSource(bytesSource("letter.rtf", rtf.toByteArray(), "application/rtf"))
        assertEquals(AttachmentProcessingState.READY, rtfRes.state)
        assertTrue(rtfRes.extractedText!!.contains("Hello\tWorld"))
        assertTrue(rtfRes.extractedText!!.contains("Line 2"))
        assertFalse(rtfRes.extractedText!!.contains("Arial"))

        // HTML strips <script> and <style>
        val html = "<html><head><style>body{color:red}</style><script>evil()</script></head><body><h1>Title</h1><p>Safe &amp; clean</p></body></html>"
        val htmlRes = coordinator.processSource(bytesSource("page.html", html.toByteArray(), "text/html"))
        assertEquals(AttachmentProcessingState.READY, htmlRes.state)
        assertTrue(htmlRes.extractedText!!.contains("Title"))
        assertTrue(htmlRes.extractedText!!.contains("Safe & clean"))
        assertFalse(htmlRes.extractedText!!.contains("evil()"))
        assertFalse(htmlRes.extractedText!!.contains("color:red"))

        // XML with XXE blocked
        val xxeXml = """<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><root>&xxe;</root>"""
        val xxeRes = coordinator.processSource(bytesSource("attack.xml", xxeXml.toByteArray(), "application/xml"))
        assertEquals(AttachmentProcessingState.FAILED, xxeRes.state)
        assertTrue(xxeRes.errorMessage!!.contains("ENTITY", ignoreCase = true) || xxeRes.errorMessage!!.contains("security", ignoreCase = true))

        // SVG strips embedded script
        val svg = """<svg xmlns="http://www.w3.org/2000/svg"><script>steal()</script><rect width="10" height="10"/></svg>"""
        val svgRes = coordinator.processSource(bytesSource("icon.svg", svg.toByteArray(), "image/svg+xml"))
        assertEquals(AttachmentProcessingState.READY, svgRes.state)
        assertFalse(svgRes.extractedText!!.contains("steal()"))
        assertTrue(svgRes.extractedText!!.contains("rect"))

        // CSV with quoted comma
        val csv = "Name,Role,City\n\"Doe, Jane\",Engineer,Seattle\nAlex,Designer,Austin"
        val csvRes = coordinator.processSource(bytesSource("team.csv", csv.toByteArray(), "text/csv"))
        assertEquals(AttachmentProcessingState.READY, csvRes.state)
        assertEquals(AttachmentCategory.SPREADSHEET, csvRes.category)
        assertTrue(csvRes.extractedText!!.contains("Doe, Jane | Engineer | Seattle"))

        // JSONL with one bad line
        val jsonl = "{\"id\":1,\"ok\":true}\nnot-json\n{\"id\":2,\"ok\":false}\n"
        val jsonlRes = coordinator.processSource(bytesSource("events.jsonl", jsonl.toByteArray(), "application/x-ndjson"))
        assertEquals(AttachmentProcessingState.READY, jsonlRes.state)
        assertEquals(AttachmentCategory.DATA, jsonlRes.category)
        assertTrue(jsonlRes.warningMessage!!.contains("malformed", ignoreCase = true))

        // Code/config with secret warning
        val envText = "API_KEY=sk-test-1234567890abcdef123456\nAPP_ENV=prod\n"
        val envRes = coordinator.processSource(bytesSource("config.env", envText.toByteArray(), "text/plain"))
        assertEquals(AttachmentProcessingState.READY, envRes.state)
        assertTrue(envRes.warningMessage!!.contains("credentials", ignoreCase = true) || envRes.warningMessage!!.contains("secret", ignoreCase = true))

        // Binary NUL bytes disguised as .kt rejected
        val binaryKt = ByteArray(100) { if (it % 3 == 0) 0 else 65 }
        val binKtRes = coordinator.processSource(bytesSource("Main.kt", binaryKt, "text/plain"))
        assertEquals(AttachmentProcessingState.FAILED, binKtRes.state)
    }

    // -------------------------------------------------------------------------
    // 5. Images, Audio & Video (Magic-Byte Verification, Bridges, Duration Caps)
    // -------------------------------------------------------------------------

    @Test
    fun processesImageWithBridgeAndRejectsCorruptImageHeader() = runBlocking {
        val fakeImageBridge = ImageProcessorBridge { _, _, attachmentId, storageManager, _ ->
            val outImg = storageManager.allocateStagingDerivedFile(attachmentId, "norm", "jpg")
            val bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x01, 0x02)
            outImg.writeBytes(bytes)
            NormalizedImageResult(
                normalizedFilePath = outImg.absolutePath,
                normalizedMimeType = "image/jpeg",
                normalizedSizeBytes = bytes.size.toLong(),
                widthPx = 800,
                heightPx = 600,
                previewFilePath = outImg.absolutePath,
                wasResizedOrConverted = true,
            )
        }
        val imgCoordinator = AttachmentProcessingCoordinator(
            storageManager = storage,
            imageBridge = fakeImageBridge,
            ioDispatcher = Dispatchers.Unconfined,
        )

        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D)
        val okImg = imgCoordinator.processSource(bytesSource("diagram.png", pngHeader, "image/png"))
        assertEquals(AttachmentProcessingState.READY, okImg.state)
        assertEquals(AttachmentCategory.IMAGE, okImg.category)
        assertEquals("image/jpeg", okImg.mimeType)
        assertNotNull(okImg.previewFilePath)

        // Random garbage named .png should fail verification
        val badPng = "this is not really a png image".toByteArray()
        val badRes = imgCoordinator.processSource(bytesSource("broken.png", badPng, "image/png"))
        assertEquals(AttachmentProcessingState.FAILED, badRes.state)
    }

    @Test
    fun processesAudioAndVideoWithMetadataKeyframesAndDurationLimit() = runBlocking {
        // Construct valid RIFF/WAVE header
        val wavBytes = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(16000)
            putInt(32000)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(0)
        }.array()

        // Construct valid ISO-BMFF MP4 ftyp box
        val mp4Bytes = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '1'.code.toByte(),
        )

        var simulatedDurationMs = 12_000L
        val fakeMediaBridge = MediaProcessorBridge { _, category, attachmentId, storageManager, _ ->
            val frames = if (category == AttachmentCategory.VIDEO) {
                val f1 = storageManager.allocateStagingDerivedFile(attachmentId, "kf1", "jpg")
                f1.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
                listOf(f1.absolutePath)
            } else {
                emptyList()
            }
            MediaInspectionResult(
                durationMs = simulatedDurationMs,
                widthPx = if (category == AttachmentCategory.VIDEO) 1280 else null,
                heightPx = if (category == AttachmentCategory.VIDEO) 720 else null,
                bitrateBps = 128_000,
                hasAudio = true,
                hasVideo = category == AttachmentCategory.VIDEO,
                previewFilePath = frames.firstOrNull(),
                keyframePaths = frames,
            )
        }
        val mediaCoordinator = AttachmentProcessingCoordinator(
            storageManager = storage,
            mediaBridge = fakeMediaBridge,
            ioDispatcher = Dispatchers.Unconfined,
        )

        val wavRes = mediaCoordinator.processSource(bytesSource("memo.wav", wavBytes, "audio/wav"))
        assertEquals(AttachmentProcessingState.READY, wavRes.state)
        assertEquals(AttachmentCategory.AUDIO, wavRes.category)
        assertEquals(12_000L, wavRes.durationMs)

        val mp4Res = mediaCoordinator.processSource(bytesSource("demo.mp4", mp4Bytes, "video/mp4"))
        assertEquals(AttachmentProcessingState.READY, mp4Res.state)
        assertEquals(AttachmentCategory.VIDEO, mp4Res.category)
        assertEquals(1, mp4Res.derivedImagePaths.size)
        assertTrue(mp4Res.extractedText!!.contains("1280x720"))

        // Exceeding 15-minute duration cap fails cleanly
        simulatedDurationMs = 20L * 60L * 1000L
        val longRes = mediaCoordinator.processSource(bytesSource("long_clip.mp4", mp4Bytes, "video/mp4"))
        assertEquals(AttachmentProcessingState.FAILED, longRes.state)
        assertTrue(longRes.errorMessage!!.contains("duration", ignoreCase = true) || longRes.errorMessage!!.contains("limit", ignoreCase = true))
    }
}
