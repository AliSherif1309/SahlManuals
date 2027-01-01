package com.sahl.manuals

import com.sahl.manuals.model.ManualCatalogScanner
import com.sahl.manuals.server.LocalManualServer
import com.sahl.manuals.zip.ZipArchiveReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * Optional integration smoke test against the real packed manual ZIPs in `D:\Manuals_Phone`.
 * Cleanly skips when `D:\Manuals_Phone` is absent or empty.
 */
class RealPackedManualsSmokeTest {

    private data class HttpResp(
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun request(
        port: Int,
        method: String,
        path: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): HttpResp {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 15_000
            val out = socket.getOutputStream()
            val req = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                for ((k, v) in extraHeaders) {
                    append("$k: $v\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            out.write(req.toByteArray(StandardCharsets.US_ASCII))
            out.flush()

            val raw = socket.getInputStream().readBytes()
            val sep = "\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
            var sepIdx = -1
            for (i in 0..raw.size - sep.size) {
                if (raw[i] == sep[0] && raw[i + 1] == sep[1] && raw[i + 2] == sep[2] && raw[i + 3] == sep[3]) {
                    sepIdx = i
                    break
                }
            }
            assertTrue("Expected HTTP header terminator for $path", sepIdx > 0)
            val lines = String(raw, 0, sepIdx, StandardCharsets.ISO_8859_1).split("\r\n")
            val status = lines[0].split(" ")[1].toInt()
            val headers = mutableMapOf<String, String>()
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            return HttpResp(status, headers, raw.copyOfRange(sepIdx + 4, raw.size))
        }
    }

    @Test
    fun smokeTestAllPackedManualsAndEflexisLargeArchive() {
        val dir = File("D:\\Manuals_Phone")
        assumeTrue("D:\\Manuals_Phone not present", dir.exists() && dir.isDirectory)

        val zipFiles = dir.listFiles { f -> f.isFile && f.name.lowercase().endsWith(".zip") }
            ?.sortedBy { it.name }
            .orEmpty()
        assumeTrue("No .zip files found in D:\\Manuals_Phone", zipFiles.isNotEmpty())

        LocalManualServer().use { server ->
            val port = server.start()

            for (zipFile in zipFiles) {
                ZipArchiveReader.openFile(zipFile).use { reader ->
                    val item = ManualCatalogScanner.buildManualItem(
                        zipUriString = zipFile.toURI().toString(),
                        fileName = zipFile.name,
                        fileSizeBytes = zipFile.length(),
                        reader = reader,
                    )
                    assertNotNull("Failed to parse manifest/entry for ${zipFile.name}", item)
                    val manual = item!!
                    val key = manual.id
                    server.registerManual(key, reader)

                    val entryUrlPath = server.buildUrl(key, manual.entryPath)
                        .removePrefix(server.baseUrl)
                    val resp = request(port, "GET", entryUrlPath)
                    assertEquals(
                        "Entry HTML failed for ${zipFile.name} (${manual.entryPath})",
                        200,
                        resp.statusCode
                    )
                    val ct = resp.headers["content-type"].orEmpty()
                    assertTrue(
                        "Expected text/html for ${zipFile.name}, got $ct",
                        ct.startsWith("text/html")
                    )

                    if (zipFile.name.equals("Grifols_Eflexis_Servicing_Center_1.14.0.zip", ignoreCase = true)) {
                        val entries = reader.listEntries()

                        // Verify a .png entry serves WebP (largest PNGs are most likely WebP-reencoded)
                        val pngEntries = entries
                            .filter { it.normalizedPath.endsWith(".png") }
                            .sortedByDescending { it.uncompressedSize }
                        assertTrue("Expected .png entries in Eflexis ZIP", pngEntries.isNotEmpty())
                        var foundWebp = false
                        var webpSampleName = ""
                        for (pngEntry in pngEntries.take(100)) {
                            val pngPath = server.buildUrl(key, pngEntry.name).removePrefix(server.baseUrl)
                            val pngResp = request(port, "HEAD", pngPath)
                            if (pngResp.statusCode == 200 && pngResp.headers["content-type"] == "image/webp") {
                                foundWebp = true
                                webpSampleName = pngEntry.name
                                break
                            }
                        }
                        assertTrue("Expected at least one .png entry in Eflexis ZIP to sniff as image/webp", foundWebp)
                        println("  Eflexis WebP sample: $webpSampleName -> image/webp")

                        // Verify an .mp4 entry responds to Range: bytes=0-65535 with 206 Partial Content
                        val mp4Entry = entries.firstOrNull { it.normalizedPath.endsWith(".mp4") }
                        assertNotNull("Expected .mp4 entry in Eflexis ZIP", mp4Entry)
                        val mp4Path = server.buildUrl(key, mp4Entry!!.name).removePrefix(server.baseUrl)
                        val mp4Resp = request(port, "GET", mp4Path, mapOf("Range" to "bytes=0-65535"))
                        assertEquals("Expected 206 for MP4 range request", 206, mp4Resp.statusCode)
                        assertEquals("video/mp4", mp4Resp.headers["content-type"])
                        assertEquals("bytes", mp4Resp.headers["accept-ranges"])
                        assertEquals(65536, mp4Resp.body.size)

                        // Verify a RelatedDocuments/.../*.pdf entry serves application/pdf
                        val pdfEntry = entries.firstOrNull {
                            it.normalizedPath.startsWith("relateddocuments/") && it.normalizedPath.endsWith(".pdf")
                        }
                        assertNotNull("Expected RelatedDocuments/*.pdf entry in Eflexis ZIP", pdfEntry)
                        val pdfPath = server.buildUrl(key, pdfEntry!!.name).removePrefix(server.baseUrl)
                        val pdfResp = request(port, "HEAD", pdfPath)
                        assertEquals("Expected 200 for PDF entry", 200, pdfResp.statusCode)
                        assertEquals("application/pdf", pdfResp.headers["content-type"])
                    }

                    server.unregisterManual(key)
                    println("OK: ${zipFile.name} -> id=${manual.id}, entries=${reader.entryCount}, entry=${manual.entryPath}")
                }
            }
        }
    }
}
