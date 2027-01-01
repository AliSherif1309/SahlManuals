package com.sahl.manuals

import com.sahl.manuals.server.LocalManualServer
import com.sahl.manuals.zip.ZipArchiveReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalManualServerTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private fun writeStored(zos: ZipOutputStream, name: String, data: ByteArray) {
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

    private fun writeDeflated(zos: ZipOutputStream, name: String, data: ByteArray) {
        zos.putNextEntry(ZipEntry(name).apply { method = ZipEntry.DEFLATED })
        zos.write(data)
        zos.closeEntry()
    }

    private data class RawHttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun sendRawRequest(
        port: Int,
        method: String,
        target: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): RawHttpResponse {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            val out = socket.getOutputStream()
            val req = buildString {
                append("$method $target HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                for ((k, v) in extraHeaders) {
                    append("$k: $v\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            out.write(req.toByteArray(StandardCharsets.US_ASCII))
            out.flush()

            val raw = socket.getInputStream().readBytes()
            val separator = "\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
            var sepIdx = -1
            for (i in 0..raw.size - separator.size) {
                if (raw[i] == separator[0] &&
                    raw[i + 1] == separator[1] &&
                    raw[i + 2] == separator[2] &&
                    raw[i + 3] == separator[3]
                ) {
                    sepIdx = i
                    break
                }
            }
            assertTrue("Expected HTTP header separator", sepIdx > 0)
            val headerText = String(raw, 0, sepIdx, StandardCharsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val statusCode = lines[0].split(" ")[1].toInt()
            val headers = mutableMapOf<String, String>()
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            val body = raw.copyOfRange(sepIdx + 4, raw.size)
            return RawHttpResponse(statusCode, headers, body)
        }
    }

    @Test
    fun servesMimeTypesWebpSniffingRelativeTraversalAndRanges() {
        val zipFile = File(tempDir.root, "server_test.zip")
        val htmlBytes = "<h1>Manual</h1>".toByteArray(StandardCharsets.UTF_8)
        val jsBytes = "console.log('ok');".toByteArray(StandardCharsets.UTF_8)
        val fakePngWebpBytes = byteArrayOf(
            'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
            0x10, 0x00, 0x00, 0x00,
            'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(),
            0x01, 0x02, 0x03, 0x04
        )
        val realPngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D
        )
        val pdfBytes = "%PDF-1.7 TEST".toByteArray(StandardCharsets.US_ASCII)
        val plusBytes = "A+B OK".toByteArray(StandardCharsets.UTF_8)
        val storedBlob = ByteArray(100) { it.toByte() }

        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            writeDeflated(zos, "ServicingCenter-html/SC-Test.htm", htmlBytes)
            writeDeflated(zos, "ServicingCenter-html/app.js", jsBytes)
            writeDeflated(zos, "images/converted.png", fakePngWebpBytes)
            writeStored(zos, "images/real.png", realPngBytes)
            writeStored(zos, "RelatedDocuments/test.pdf", pdfBytes)
            writeDeflated(zos, "docs/A+B Test.txt", plusBytes)
            writeStored(zos, "media/video.mp4", storedBlob)
        }

        ZipArchiveReader.openFile(zipFile).use { reader ->
            LocalManualServer().use { server ->
                val port = server.start()
                server.registerManual("demo", reader)

                // 1. HTML
                val htmlResp = sendRawRequest(port, "GET", "/m/demo/ServicingCenter-html/SC-Test.htm?v=1#top")
                assertEquals(200, htmlResp.statusCode)
                assertEquals("text/html; charset=utf-8", htmlResp.headers["content-type"])
                assertArrayEquals(htmlBytes, htmlResp.body)

                // 2. JS
                val jsResp = sendRawRequest(port, "GET", "/m/demo/ServicingCenter-html/app.js")
                assertEquals(200, jsResp.statusCode)
                assertEquals("application/javascript; charset=utf-8", jsResp.headers["content-type"])
                assertArrayEquals(jsBytes, jsResp.body)

                // 3. WebP sniffed from .png extension
                val webpResp = sendRawRequest(port, "GET", "/m/demo/images/converted.png")
                assertEquals(200, webpResp.statusCode)
                assertEquals("image/webp", webpResp.headers["content-type"])
                assertArrayEquals(fakePngWebpBytes, webpResp.body)

                // 4. Genuine PNG stays image/png
                val pngResp = sendRawRequest(port, "GET", "/m/demo/images/real.png")
                assertEquals(200, pngResp.statusCode)
                assertEquals("image/png", pngResp.headers["content-type"])
                assertEquals("bytes", pngResp.headers["accept-ranges"])
                assertArrayEquals(realPngBytes, pngResp.body)

                // 5. Relative `..` path normalization resolves to RelatedDocuments/test.pdf
                val pdfResp = sendRawRequest(
                    port,
                    "GET",
                    "/m/demo/ServicingCenter-html/Topics/a/b/../../../../RelatedDocuments/test.pdf"
                )
                assertEquals(200, pdfResp.statusCode)
                assertEquals("application/pdf", pdfResp.headers["content-type"])
                assertArrayEquals(pdfBytes, pdfResp.body)

                // 6. Preserves `+` and decodes `%20`
                val plusResp = sendRawRequest(port, "GET", "/m/demo/docs/A+B%20Test.txt")
                assertEquals(200, plusResp.statusCode)
                assertArrayEquals(plusBytes, plusResp.body)

                // 7. Range: bytes=10-29 -> 206 Partial Content
                val rangeResp = sendRawRequest(
                    port,
                    "GET",
                    "/m/demo/media/video.mp4",
                    mapOf("Range" to "bytes=10-29")
                )
                assertEquals(206, rangeResp.statusCode)
                assertEquals("video/mp4", rangeResp.headers["content-type"])
                assertEquals("bytes 10-29/100", rangeResp.headers["content-range"])
                assertEquals("bytes", rangeResp.headers["accept-ranges"])
                assertEquals("20", rangeResp.headers["content-length"])
                assertArrayEquals(ByteArray(20) { (10 + it).toByte() }, rangeResp.body)

                // 8. Suffix range: bytes=-10
                val suffixResp = sendRawRequest(
                    port,
                    "GET",
                    "/m/demo/media/video.mp4",
                    mapOf("Range" to "bytes=-10")
                )
                assertEquals(206, suffixResp.statusCode)
                assertEquals("bytes 90-99/100", suffixResp.headers["content-range"])
                assertArrayEquals(ByteArray(10) { (90 + it).toByte() }, suffixResp.body)

                // 9. Out-of-bounds range -> 416 Range Not Satisfiable
                val badRangeResp = sendRawRequest(
                    port,
                    "GET",
                    "/m/demo/media/video.mp4",
                    mapOf("Range" to "bytes=500-")
                )
                assertEquals(416, badRangeResp.statusCode)

                // 10. HEAD request returns empty body with Content-Length
                val headResp = sendRawRequest(port, "HEAD", "/m/demo/media/video.mp4")
                assertEquals(200, headResp.statusCode)
                assertEquals("100", headResp.headers["content-length"])
                assertEquals(0, headResp.body.size)

                // 11. Directory traversal outside root rejected
                val traversalResp = sendRawRequest(port, "GET", "/m/demo/../../secret.txt")
                assertEquals(403, traversalResp.statusCode)
            }
        }
    }
}
