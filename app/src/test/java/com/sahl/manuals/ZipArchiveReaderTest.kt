package com.sahl.manuals

import com.sahl.manuals.model.ManualCatalogScanner
import com.sahl.manuals.zip.ZipArchiveReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipArchiveReaderTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private fun writeStoredEntry(zos: ZipOutputStream, name: String, data: ByteArray) {
        val entry = ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = data.size.toLong()
            compressedSize = data.size.toLong()
            val crc = CRC32()
            crc.update(data)
            this.crc = crc.value
        }
        zos.putNextEntry(entry)
        zos.write(data)
        zos.closeEntry()
    }

    private fun writeDeflatedEntry(zos: ZipOutputStream, name: String, data: ByteArray) {
        val entry = ZipEntry(name).apply {
            method = ZipEntry.DEFLATED
        }
        zos.putNextEntry(entry)
        zos.write(data)
        zos.closeEntry()
    }

    private fun createSampleZip(): File {
        val zipFile = tempDir.newFile("sample_manual.zip")
        val blob = ByteArray(256) { it.toByte() }
        val webpHeader = "RIFF\u0020\u0000\u0000\u0000WEBP".toByteArray(StandardCharsets.ISO_8859_1) + ByteArray(20)
        val manifest = """
            {
              "id": "grifols_panther_sc",
              "title": "Panther Servicing Center",
              "version": "v4.2",
              "vendor": "Grifols",
              "machine": "Panther",
              "category": "Service Manual",
              "entry": "ServicingCenter-html/SC-Panther.htm"
            }
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        val html = "<html><body>Hello SahlManuals</body></html>".repeat(10).toByteArray(StandardCharsets.UTF_8)

        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            writeDeflatedEntry(zos, "manual_manifest.json", manifest)
            writeDeflatedEntry(zos, "ServicingCenter-html/SC-Panther.htm", html)
            writeDeflatedEntry(zos, "ServicingCenter-html/Search.htm", "<html>Search</html>".toByteArray())
            writeStoredEntry(zos, "media/blob.bin", blob)
            writeDeflatedEntry(zos, "images\\fake_png.png", webpHeader)
            writeStoredEntry(zos, "RelatedDocuments/Guide.pdf", "%PDF-1.4 sample content".toByteArray())
        }
        return zipFile
    }

    @Test
    fun readsStoredAndDeflatedEntriesCaseInsensitively() {
        val zipFile = createSampleZip()
        ZipArchiveReader.openFile(zipFile).use { reader ->
            val htmlEntry = reader.findEntry("servicingcenter-html/sc-panther.htm")
            assertNotNull(htmlEntry)
            assertTrue(htmlEntry!!.isDeflated)
            val htmlText = String(reader.readEntryBytes(htmlEntry), StandardCharsets.UTF_8)
            assertTrue(htmlText.startsWith("<html><body>Hello SahlManuals</body></html>"))

            val blobEntry = reader.findEntry("MEDIA\\BLOB.BIN")
            assertNotNull(blobEntry)
            assertTrue(blobEntry!!.isStored)
            val expectedBlob = ByteArray(256) { it.toByte() }
            assertArrayEquals(expectedBlob, reader.readEntryBytes(blobEntry))

            assertNull(reader.findEntry("does/not/exist.htm"))
        }
    }

    @Test
    fun readsByteRangesForStoredAndDeflatedEntries() {
        val zipFile = createSampleZip()
        ZipArchiveReader.openFile(zipFile).use { reader ->
            val blobEntry = reader.findEntry("media/blob.bin")!!
            val slice = reader.readRange(blobEntry, 10L, 20)
            assertArrayEquals(ByteArray(20) { (10 + it).toByte() }, slice)

            val htmlEntry = reader.findEntry("ServicingCenter-html/SC-Panther.htm")!!
            val htmlSlice = reader.readRange(htmlEntry, 6L, 6)
            assertEquals("<body>", String(htmlSlice, StandardCharsets.UTF_8))
        }
    }

    @Test
    fun peeksHeaderBytesAndCopiesToFile() {
        val zipFile = createSampleZip()
        val destPdf = File(tempDir.root, "out/guide.pdf")
        ZipArchiveReader.openFile(zipFile).use { reader ->
            val webpEntry = reader.findEntry("images/fake_png.png")!!
            val header = reader.peekHeaderBytes(webpEntry, 12)
            assertEquals(12, header.size)
            assertEquals("RIFF", String(header, 0, 4, StandardCharsets.US_ASCII))
            assertEquals("WEBP", String(header, 8, 4, StandardCharsets.US_ASCII))

            val pdfEntry = reader.findEntry("RelatedDocuments/Guide.pdf")!!
            reader.copyEntryToFile(pdfEntry, destPdf)
            assertTrue(destPdf.exists())
            assertEquals("%PDF-1.4 sample content", destPdf.readText(StandardCharsets.UTF_8))
        }
    }

    @Test
    fun parsesManifestAndAutoDetectsEntry() {
        val zipFile = createSampleZip()
        ZipArchiveReader.openFile(zipFile).use { reader ->
            val item = ManualCatalogScanner.buildManualItem(
                zipUriString = "content://test/sample_manual.zip",
                fileName = "sample_manual.zip",
                fileSizeBytes = zipFile.length(),
                reader = reader,
                lastVisitedRelativePath = "ServicingCenter-html/SC-Panther.htm"
            )
            assertNotNull(item)
            assertEquals("grifols_panther_sc", item!!.id)
            assertEquals("Panther Servicing Center", item.title)
            assertEquals("v4.2", item.version)
            assertEquals("Grifols", item.vendor)
            assertEquals("Panther", item.machine)
            assertEquals("Service Manual", item.category)
            assertEquals("ServicingCenter-html/SC-Panther.htm", item.entryPath)

            // Verify auto-detection ignores Search.htm
            val detected = ManualCatalogScanner.detectEntryPath(reader.listEntries())
            assertEquals("ServicingCenter-html/SC-Panther.htm", detected)
        }
    }

    @Test
    fun detectsNestedServicingCenterAndMcWebHelpStemEntries() {
        // 1. Nested raw Grifols Servicing Center ZIP
        val nestedScZip = tempDir.newFile("nested_eflexis.zip")
        ZipOutputStream(FileOutputStream(nestedScZip)).use { zos ->
            writeDeflatedEntry(zos, "eflexis-1.15/ServicingCenter-html/Search.htm", "<html>Search</html>".toByteArray())
            writeDeflatedEntry(zos, "eflexis-1.15/ServicingCenter-html/SC-EFLEXIS-1.15.htm", "<html>Main</html>".toByteArray())
            writeDeflatedEntry(zos, "eflexis-1.15/ServicingCenter-html/Default.htm", "<html>Default</html>".toByteArray())
        }
        ZipArchiveReader.openFile(nestedScZip).use { reader ->
            val detected = ManualCatalogScanner.detectEntryPath(reader.listEntries())
            assertEquals("eflexis-1.15/ServicingCenter-html/SC-EFLEXIS-1.15.htm", detected)
        }

        // 2. .mcwebhelp stem detection
        val mcZip = tempDir.newFile("panther_mc.zip")
        ZipOutputStream(FileOutputStream(mcZip)).use { zos ->
            writeDeflatedEntry(zos, "Panther/MAN-06020.mcwebhelp", "<WebHelp/>".toByteArray())
            writeDeflatedEntry(zos, "Panther/MAN-06020.html", "<html>Panther</html>".toByteArray())
            writeDeflatedEntry(zos, "Panther/sub/Default.htm", "<html>DeepDefault</html>".toByteArray())
        }
        ZipArchiveReader.openFile(mcZip).use { reader ->
            val detected = ManualCatalogScanner.detectEntryPath(reader.listEntries())
            assertEquals("Panther/MAN-06020.html", detected)
        }
    }
}
