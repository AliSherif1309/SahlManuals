package com.sahl.manuals.server

import com.sahl.manuals.zip.ZipArchiveReader
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Embedded HTTP/1.1 server bound strictly to loopback `127.0.0.1` on an ephemeral port.
 *
 * Serves entries directly out of registered [ZipArchiveReader] instances under:
 *   `/m/<manualKey>/<relativePath>`
 *
 * Features:
 * - Safe UTF-8 percent decoding (preserving `+` in filenames)
 * - `.` and `..` path normalization preventing traversal outside archive root
 * - MIME detection with `RIFF....WEBP` sniffing for `.png` files
 * - Full HTTP byte-range (`206 Partial Content` / `416 Range Not Satisfiable`) support
 *   with 64 KB chunk streaming for large media files
 */
class LocalManualServer(
    private val threadCount: Int = 8,
) : Closeable {

    private val manuals = ConcurrentHashMap<String, ZipArchiveReader>()
    private val threadCounter = AtomicInteger(1)
    private val executor: ExecutorService = Executors.newFixedThreadPool(threadCount) { runnable ->
        Thread(runnable, "sahl-http-${threadCounter.getAndIncrement()}").apply {
            isDaemon = true
        }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    @Volatile
    private var acceptThread: Thread? = null

    val port: Int
        get() = serverSocket?.localPort ?: -1

    val baseUrl: String
        get() = "http://127.0.0.1:$port"

    @Synchronized
    fun start(): Int {
        if (running && serverSocket != null && !serverSocket!!.isClosed) {
            return serverSocket!!.localPort
        }
        val socket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        running = true
        val t = Thread({ acceptLoop(socket) }, "sahl-http-accept").apply {
            isDaemon = true
        }
        acceptThread = t
        t.start()
        return socket.localPort
    }

    fun registerManual(manualKey: String, reader: ZipArchiveReader) {
        manuals[manualKey] = reader
    }

    fun unregisterManual(manualKey: String): ZipArchiveReader? {
        return manuals.remove(manualKey)
    }

    fun clearManuals(): List<ZipArchiveReader> {
        val snapshot = ArrayList<ZipArchiveReader>(manuals.values)
        manuals.clear()
        return snapshot
    }

    fun buildUrl(manualKey: String, relativePath: String): String {
        val clean = relativePath.replace('\\', '/').trimStart('/')
        val encoded = clean.split('/').joinToString("/") { segment -> encodePathSegment(segment) }
        return "$baseUrl/m/${encodePathSegment(manualKey)}/$encoded"
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running && !socket.isClosed) {
            try {
                val client = socket.accept()
                executor.execute { handleClient(client) }
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (!running) break
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = SOCKET_TIMEOUT_MS
                val input = BufferedInputStream(sock.getInputStream(), 8192)
                val output = BufferedOutputStream(sock.getOutputStream(), 16384)

                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeError(output, 400, "Bad Request", "Malformed request line")
                    return
                }
                val method = parts[0].uppercase(Locale.ROOT)
                val rawTarget = parts[1]

                // Read headers
                var rangeHeader: String? = null
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                        val value = line.substring(colon + 1).trim()
                        if (name == "range") {
                            rangeHeader = value
                        }
                    }
                }

                if (method != "GET" && method != "HEAD") {
                    writeError(output, 405, "Method Not Allowed", "Only GET and HEAD are supported")
                    return
                }

                val isHead = method == "HEAD"

                // Strip fragment and query string
                val withoutFragment = rawTarget.substringBefore('#')
                val withoutQuery = withoutFragment.substringBefore('?')

                if (!withoutQuery.startsWith("/m/")) {
                    writeError(output, 404, "Not Found", "Invalid route")
                    return
                }

                val afterPrefix = withoutQuery.substring(3)
                val slashIdx = afterPrefix.indexOf('/')
                if (slashIdx <= 0) {
                    writeError(output, 404, "Not Found", "Missing manual path")
                    return
                }

                val manualKey = percentDecodeUtf8(afterPrefix.substring(0, slashIdx))
                val rawRelative = afterPrefix.substring(slashIdx + 1)
                val decodedRelative = percentDecodeUtf8(rawRelative)
                val normalizedPath = normalizeRelativePath(decodedRelative)

                if (normalizedPath == null) {
                    writeError(output, 403, "Forbidden", "Invalid path")
                    return
                }

                val reader = manuals[manualKey]
                if (reader == null) {
                    writeError(output, 404, "Not Found", "Manual not loaded")
                    return
                }

                val entry = reader.findEntry(normalizedPath)
                if (entry == null) {
                    writeError(output, 404, "Not Found", "Entry not found: $normalizedPath")
                    return
                }

                val totalLength = entry.uncompressedSize
                val contentType = MimeTypes.detectMimeType(entry.name) {
                    reader.peekHeaderBytes(entry, 12)
                }

                if (rangeHeader != null && rangeHeader.lowercase(Locale.ROOT).startsWith("bytes=")) {
                    val parsedRange = parseByteRange(rangeHeader, totalLength)
                    if (parsedRange == null) {
                        val headers = buildString {
                            append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                            append("Content-Range: bytes */$totalLength\r\n")
                            append("Access-Control-Allow-Origin: *\r\n")
                            append("Content-Length: 0\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
                        output.flush()
                        return
                    }
                    val (start, end) = parsedRange
                    val rangeLength = (end - start) + 1L
                    val headers = buildString {
                        append("HTTP/1.1 206 Partial Content\r\n")
                        append("Content-Type: $contentType\r\n")
                        append("Content-Length: $rangeLength\r\n")
                        append("Content-Range: bytes $start-$end/$totalLength\r\n")
                        if (entry.isStored) {
                            append("Accept-Ranges: bytes\r\n")
                        }
                        append("Access-Control-Allow-Origin: *\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    output.write(headers.toByteArray(StandardCharsets.US_ASCII))
                    if (!isHead) {
                        reader.streamRange(entry, start, rangeLength, output)
                    }
                    output.flush()
                    return
                }

                // Normal 200 OK response
                val headers = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: $contentType\r\n")
                    append("Content-Length: $totalLength\r\n")
                    if (entry.isStored) {
                        append("Accept-Ranges: bytes\r\n")
                    }
                    append("Access-Control-Allow-Origin: *\r\n")
                    append("Cache-Control: public, max-age=3600\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(headers.toByteArray(StandardCharsets.US_ASCII))
                if (!isHead && totalLength > 0L) {
                    reader.streamRange(entry, 0L, totalLength, output)
                }
                output.flush()
            } catch (_: IOException) {
                // Client disconnected mid-stream (common when WebView cancels image/video loads)
            }
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var gotAny = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (gotAny) baos.toString("ISO-8859-1") else null
            }
            gotAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                baos.write(b)
                if (baos.size() > MAX_HEADER_LINE_LENGTH) {
                    throw IOException("Header line too long")
                }
            }
        }
        return baos.toString("ISO-8859-1")
    }

    private fun writeError(output: OutputStream, code: Int, reason: String, message: String) {
        val body = message.toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    @Synchronized
    override fun close() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        executor.shutdownNow()
    }

    companion object {
        private const val SOCKET_TIMEOUT_MS = 15_000
        private const val MAX_HEADER_LINE_LENGTH = 16 * 1024

        /**
         * Percent-decodes UTF-8 URL path bytes WITHOUT turning `+` into spaces.
         */
        fun percentDecodeUtf8(input: String): String {
            if (!input.contains('%')) return input
            val out = ByteArrayOutputStream(input.length)
            var i = 0
            while (i < input.length) {
                val c = input[i]
                if (c == '%' && i + 2 < input.length) {
                    val hi = hexDigit(input[i + 1])
                    val lo = hexDigit(input[i + 2])
                    if (hi >= 0 && lo >= 0) {
                        out.write((hi shl 4) or lo)
                        i += 3
                        continue
                    }
                }
                if (c.code < 0x80) {
                    out.write(c.code)
                } else {
                    out.write(c.toString().toByteArray(StandardCharsets.UTF_8))
                }
                i++
            }
            return String(out.toByteArray(), StandardCharsets.UTF_8)
        }

        private fun hexDigit(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        fun encodePathSegment(segment: String): String {
            val bytes = segment.toByteArray(StandardCharsets.UTF_8)
            val sb = StringBuilder(bytes.size)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                val c = v.toChar()
                if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' ||
                    c == '-' || c == '_' || c == '.' || c == '~' || c == '+'
                ) {
                    sb.append(c)
                } else {
                    sb.append('%')
                    sb.append(HEX_CHARS[v ushr 4])
                    sb.append(HEX_CHARS[v and 0x0F])
                }
            }
            return sb.toString()
        }

        private val HEX_CHARS = "0123456789ABCDEF".toCharArray()

        /**
         * Resolves `.` and `..` segments safely; rejects traversal above archive root.
         */
        fun normalizeRelativePath(path: String): String? {
            val rawSegments = path.replace('\\', '/').split('/')
            val resolved = ArrayDeque<String>()
            for (seg in rawSegments) {
                when {
                    seg.isEmpty() || seg == "." -> Unit
                    seg == ".." -> {
                        if (resolved.isEmpty()) return null
                        resolved.removeLast()
                    }
                    else -> resolved.addLast(seg)
                }
            }
            if (resolved.isEmpty()) return null
            return resolved.joinToString("/")
        }

        /**
         * Parses a single HTTP `Range: bytes=...` specification.
         * Supports `bytes=start-end`, `bytes=start-`, and `bytes=-suffix`.
         * Returns inclusive `(start, end)` pair or `null` if unsatisfiable.
         */
        fun parseByteRange(header: String, totalLength: Long): Pair<Long, Long>? {
            if (totalLength <= 0L) return null
            val spec = header.substring(6).trim().substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return null

            val startStr = spec.substring(0, dash).trim()
            val endStr = spec.substring(dash + 1).trim()

            return try {
                when {
                    startStr.isEmpty() && endStr.isNotEmpty() -> {
                        // suffix range: bytes=-500
                        val suffix = endStr.toLong()
                        if (suffix <= 0L) return null
                        val start = maxOf(0L, totalLength - suffix)
                        start to (totalLength - 1L)
                    }
                    startStr.isNotEmpty() && endStr.isEmpty() -> {
                        // open-ended: bytes=100-
                        val start = startStr.toLong()
                        if (start < 0L || start >= totalLength) return null
                        start to (totalLength - 1L)
                    }
                    startStr.isNotEmpty() && endStr.isNotEmpty() -> {
                        // explicit range: bytes=10-29
                        val start = startStr.toLong()
                        val rawEnd = endStr.toLong()
                        if (start < 0L || start >= totalLength || rawEnd < start) return null
                        val end = minOf(rawEnd, totalLength - 1L)
                        start to end
                    }
                    else -> null
                }
            } catch (_: NumberFormatException) {
                null
            }
        }
    }
}
