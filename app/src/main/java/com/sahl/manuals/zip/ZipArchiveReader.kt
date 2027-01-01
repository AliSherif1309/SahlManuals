package com.sahl.manuals.zip

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.Inflater
import kotlin.math.min

/**
 * Metadata for a single file entry inside a ZIP archive.
 * [dataOffset] is resolved lazily from the Local File Header on first read.
 */
class ZipEntryMeta(
    val name: String,
    val normalizedPath: String,
    val method: Int,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val localHeaderOffset: Long,
) {
    @Volatile
    internal var cachedDataOffset: Long = -1L

    val isStored: Boolean get() = method == ZipArchiveReader.METHOD_STORED
    val isDeflated: Boolean get() = method == ZipArchiveReader.METHOD_DEFLATED
}

/**
 * Thread-safe, pure-Kotlin random-access ZIP reader supporting standard ZIP and Zip64.
 *
 * Uses positional [FileChannel.read] so multiple HTTP worker threads can read different
 * entries or byte ranges concurrently without locking a shared file cursor.
 */
class ZipArchiveReader(
    private val channel: FileChannel,
    private val closeableOwner: Closeable? = null,
) : Closeable {

    val fileSize: Long = channel.size()
    private val entriesByPath: Map<String, ZipEntryMeta>
    private val entryList: List<ZipEntryMeta>

    init {
        val parsed = parseCentralDirectory()
        entryList = parsed
        val map = LinkedHashMap<String, ZipEntryMeta>(parsed.size)
        for (entry in parsed) {
            map[entry.normalizedPath] = entry
        }
        entriesByPath = map
    }

    val entryCount: Int get() = entryList.size

    fun listEntries(): List<ZipEntryMeta> = entryList

    fun findEntry(path: String): ZipEntryMeta? {
        val key = normalizePath(path)
        return entriesByPath[key]
    }

    /**
     * Resolves and caches the byte offset where the entry's payload starts inside the archive.
     */
    @Throws(IOException::class)
    fun resolveDataOffset(entry: ZipEntryMeta): Long {
        val cached = entry.cachedDataOffset
        if (cached >= 0L) return cached

        val lfh = readFully(entry.localHeaderOffset, LOCAL_FILE_HEADER_SIZE)
        val buf = ByteBuffer.wrap(lfh).order(ByteOrder.LITTLE_ENDIAN)
        val sig = buf.getInt(0)
        if (sig != LOCAL_FILE_HEADER_SIG) {
            throw IOException("Invalid Local File Header signature for ${entry.name}: 0x${sig.toString(16)}")
        }
        val nameLen = buf.getShort(26).toInt() and 0xFFFF
        val extraLen = buf.getShort(28).toInt() and 0xFFFF
        val dataOffset = entry.localHeaderOffset + LOCAL_FILE_HEADER_SIZE + nameLen + extraLen
        entry.cachedDataOffset = dataOffset
        return dataOffset
    }

    /**
     * Reads up to [maxBytes] decompressed header bytes for content sniffing (e.g. RIFF/WEBP).
     */
    @Throws(IOException::class)
    fun peekHeaderBytes(entry: ZipEntryMeta, maxBytes: Int = 16): ByteArray {
        if (maxBytes <= 0 || entry.uncompressedSize <= 0L) return ByteArray(0)
        val target = min(maxBytes.toLong(), entry.uncompressedSize).toInt()
        return when (entry.method) {
            METHOD_STORED -> {
                val dataOffset = resolveDataOffset(entry)
                readFully(dataOffset, target)
            }
            METHOD_DEFLATED -> {
                val dataOffset = resolveDataOffset(entry)
                val out = ByteArray(target)
                var outPos = 0
                val inflater = Inflater(true)
                try {
                    var inOffset = dataOffset
                    var remainingIn = entry.compressedSize
                    val inBuf = ByteArray(min(4096L, maxOf(1L, remainingIn)).toInt())
                    while (outPos < target && !inflater.finished()) {
                        if (inflater.needsInput()) {
                            if (remainingIn <= 0L) break
                            val toRead = min(inBuf.size.toLong(), remainingIn).toInt()
                            readInto(inOffset, inBuf, 0, toRead)
                            inOffset += toRead
                            remainingIn -= toRead
                            inflater.setInput(inBuf, 0, toRead)
                        }
                        val produced = inflater.inflate(out, outPos, target - outPos)
                        if (produced == 0 && (inflater.needsDictionary() || inflater.finished())) {
                            break
                        }
                        outPos += produced
                    }
                    if (outPos == target) out else out.copyOf(outPos)
                } finally {
                    inflater.end()
                }
            }
            else -> throw IOException("Unsupported ZIP compression method ${entry.method} for ${entry.name}")
        }
    }

    /**
     * Reads the full decompressed bytes of [entry] into memory.
     */
    @Throws(IOException::class)
    fun readEntryBytes(entry: ZipEntryMeta): ByteArray {
        if (entry.uncompressedSize > Int.MAX_VALUE) {
            throw IOException("Entry too large to load into memory: ${entry.name} (${entry.uncompressedSize} bytes)")
        }
        val expectedSize = entry.uncompressedSize.toInt()
        if (expectedSize == 0) return ByteArray(0)

        val dataOffset = resolveDataOffset(entry)
        return when (entry.method) {
            METHOD_STORED -> readFully(dataOffset, expectedSize)
            METHOD_DEFLATED -> {
                val compressed = readFully(dataOffset, entry.compressedSize.toInt())
                inflateBytes(compressed, expectedSize, entry.name)
            }
            else -> throw IOException("Unsupported ZIP compression method ${entry.method} for ${entry.name}")
        }
    }

    /**
     * Reads a byte range `[start, start + length)` from [entry].
     * Direct zero-copy positional read for STORED entries; safe fallback for DEFLATED entries.
     */
    @Throws(IOException::class)
    fun readRange(entry: ZipEntryMeta, start: Long, length: Int): ByteArray {
        if (start < 0L || length < 0) {
            throw IllegalArgumentException("Invalid range: start=$start length=$length")
        }
        if (length == 0 || start >= entry.uncompressedSize) return ByteArray(0)
        val clampedLength = min(length.toLong(), entry.uncompressedSize - start).toInt()

        return if (entry.isStored) {
            val dataOffset = resolveDataOffset(entry)
            readFully(dataOffset + start, clampedLength)
        } else {
            val full = readEntryBytes(entry)
            val from = start.toInt()
            val to = min(full.size, from + clampedLength)
            if (from >= to) ByteArray(0) else full.copyOfRange(from, to)
        }
    }

    /**
     * Streams a byte range `[start, start + length)` directly to [output] in chunks
     * so large media files (e.g. MP4) do not allocate huge heap buffers.
     */
    @Throws(IOException::class)
    fun streamRange(
        entry: ZipEntryMeta,
        start: Long,
        length: Long,
        output: OutputStream,
        bufferSize: Int = DEFAULT_STREAM_BUFFER_SIZE,
    ) {
        if (length <= 0L || start >= entry.uncompressedSize) return
        val totalToWrite = min(length, entry.uncompressedSize - start)

        if (entry.isStored) {
            val dataOffset = resolveDataOffset(entry)
            var currentOffset = dataOffset + start
            var remaining = totalToWrite
            val buffer = ByteArray(min(bufferSize.toLong(), remaining).toInt())
            while (remaining > 0L) {
                val chunk = min(buffer.size.toLong(), remaining).toInt()
                readInto(currentOffset, buffer, 0, chunk)
                output.write(buffer, 0, chunk)
                currentOffset += chunk
                remaining -= chunk
            }
        } else if (entry.isDeflated) {
            streamDeflatedRange(entry, start, totalToWrite, output, bufferSize)
        } else {
            throw IOException("Unsupported ZIP compression method ${entry.method} for ${entry.name}")
        }
    }

    /**
     * Streams an entire entry directly to [destFile] without loading it all into RAM.
     */
    @Throws(IOException::class)
    fun copyEntryToFile(entry: ZipEntryMeta, destFile: File) {
        destFile.parentFile?.mkdirs()
        val tmpFile = File(destFile.parentFile, "${destFile.name}.tmp")
        try {
            FileOutputStream(tmpFile).use { fos ->
                streamRange(entry, 0L, entry.uncompressedSize, fos)
                fos.flush()
            }
            if (destFile.exists()) destFile.delete()
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        }
    }

    override fun close() {
        var firstError: Throwable? = null
        try {
            channel.close()
        } catch (t: Throwable) {
            firstError = t
        }
        try {
            closeableOwner?.close()
        } catch (t: Throwable) {
            if (firstError == null) firstError = t
        }
        if (firstError is IOException) throw firstError
    }

    private fun streamDeflatedRange(
        entry: ZipEntryMeta,
        start: Long,
        totalToWrite: Long,
        output: OutputStream,
        bufferSize: Int,
    ) {
        val dataOffset = resolveDataOffset(entry)
        val inflater = Inflater(true)
        try {
            val inBuf = ByteArray(bufferSize)
            val outBuf = ByteArray(bufferSize)
            var inOffset = dataOffset
            var remainingIn = entry.compressedSize
            var skipped = 0L
            var written = 0L

            while (written < totalToWrite && !inflater.finished()) {
                if (inflater.needsInput()) {
                    if (remainingIn <= 0L) break
                    val toRead = min(inBuf.size.toLong(), remainingIn).toInt()
                    readInto(inOffset, inBuf, 0, toRead)
                    inOffset += toRead
                    remainingIn -= toRead
                    inflater.setInput(inBuf, 0, toRead)
                }
                val produced = inflater.inflate(outBuf, 0, outBuf.size)
                if (produced == 0) {
                    if (inflater.needsDictionary()) break
                    continue
                }
                var bufStart = 0
                var available = produced
                if (skipped < start) {
                    val toSkip = min(available.toLong(), start - skipped)
                    skipped += toSkip
                    bufStart += toSkip.toInt()
                    available -= toSkip.toInt()
                }
                if (available > 0) {
                    val toWrite = min(available.toLong(), totalToWrite - written).toInt()
                    output.write(outBuf, bufStart, toWrite)
                    written += toWrite
                }
            }
        } finally {
            inflater.end()
        }
    }

    private fun inflateBytes(compressed: ByteArray, expectedSize: Int, entryName: String): ByteArray {
        val inflater = Inflater(true)
        try {
            inflater.setInput(compressed)
            val out = ByteArray(expectedSize)
            var offset = 0
            while (!inflater.finished() && offset < expectedSize) {
                val count = inflater.inflate(out, offset, expectedSize - offset)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
                offset += count
            }
            if (offset == expectedSize) return out
            return out.copyOf(offset)
        } catch (e: Exception) {
            throw IOException("Failed to inflate entry $entryName", e)
        } finally {
            inflater.end()
        }
    }

    private fun parseCentralDirectory(): List<ZipEntryMeta> {
        if (fileSize < EOCD_MIN_SIZE) {
            throw IOException("File is too small to be a ZIP archive ($fileSize bytes)")
        }

        val maxSearch = min(fileSize, EOCD_MIN_SIZE.toLong() + MAX_COMMENT_LENGTH)
        val searchStart = fileSize - maxSearch
        val tail = readFully(searchStart, maxSearch.toInt())

        var eocdRelOffset = -1
        for (i in tail.size - EOCD_MIN_SIZE downTo 0) {
            if (tail[i] == 0x50.toByte() &&
                tail[i + 1] == 0x4B.toByte() &&
                tail[i + 2] == 0x05.toByte() &&
                tail[i + 3] == 0x06.toByte()
            ) {
                val commentLen = ((tail[i + 20].toInt() and 0xFF) or
                    ((tail[i + 21].toInt() and 0xFF) shl 8))
                if (i + EOCD_MIN_SIZE + commentLen == tail.size) {
                    eocdRelOffset = i
                    break
                }
            }
        }
        if (eocdRelOffset < 0) {
            throw IOException("ZIP End of Central Directory record not found")
        }

        val eocdAbsOffset = searchStart + eocdRelOffset
        val eocdBuf = ByteBuffer.wrap(tail, eocdRelOffset, EOCD_MIN_SIZE).slice().order(ByteOrder.LITTLE_ENDIAN)
        var totalEntries = (eocdBuf.getShort(10).toInt() and 0xFFFF).toLong()
        var cdSize = eocdBuf.getInt(12).toLong() and 0xFFFFFFFFL
        var cdOffset = eocdBuf.getInt(16).toLong() and 0xFFFFFFFFL

        // Check for Zip64 EOCD Locator immediately before EOCD
        val locatorOffset = eocdAbsOffset - ZIP64_LOCATOR_SIZE
        if (locatorOffset >= 0L) {
            val locBytes = readFully(locatorOffset, ZIP64_LOCATOR_SIZE)
            val locBuf = ByteBuffer.wrap(locBytes).order(ByteOrder.LITTLE_ENDIAN)
            if (locBuf.getInt(0) == ZIP64_LOCATOR_SIG) {
                val zip64EocdOffset = locBuf.getLong(8)
                val z64Bytes = readFully(zip64EocdOffset, ZIP64_EOCD_MIN_SIZE)
                val z64Buf = ByteBuffer.wrap(z64Bytes).order(ByteOrder.LITTLE_ENDIAN)
                if (z64Buf.getInt(0) == ZIP64_EOCD_SIG) {
                    totalEntries = z64Buf.getLong(32)
                    cdSize = z64Buf.getLong(40)
                    cdOffset = z64Buf.getLong(48)
                }
            }
        }

        if (cdOffset < 0L || cdSize < 0L || cdOffset + cdSize > fileSize) {
            throw IOException("Invalid Central Directory bounds: offset=$cdOffset size=$cdSize fileSize=$fileSize")
        }

        val entries = ArrayList<ZipEntryMeta>(min(totalEntries, 65536L).toInt())
        var pos = cdOffset
        val cdEnd = cdOffset + cdSize

        // Read CD in buffered chunks for fast parsing even with tens of thousands of entries
        val chunkBuf = ByteArray(min(CD_READ_CHUNK_SIZE.toLong(), maxOf(1L, cdSize)).toInt())
        var chunkFileStart = -1L
        var chunkValidLen = 0

        fun ensureBytes(offset: Long, needed: Int): Pair<ByteArray, Int> {
            if (chunkFileStart >= 0L && offset >= chunkFileStart && offset + needed <= chunkFileStart + chunkValidLen) {
                return chunkBuf to (offset - chunkFileStart).toInt()
            }
            if (needed <= chunkBuf.size) {
                val toRead = min(chunkBuf.size.toLong(), cdEnd - offset).toInt()
                readInto(offset, chunkBuf, 0, toRead)
                chunkFileStart = offset
                chunkValidLen = toRead
                return chunkBuf to 0
            }
            return readFully(offset, needed) to 0
        }

        var readCount = 0L
        while (pos + CD_HEADER_SIZE <= cdEnd && readCount < totalEntries) {
            val (hdrArr, hdrIdx) = ensureBytes(pos, CD_HEADER_SIZE)
            val hdr = ByteBuffer.wrap(hdrArr, hdrIdx, CD_HEADER_SIZE).slice().order(ByteOrder.LITTLE_ENDIAN)
            val sig = hdr.getInt(0)
            if (sig != CD_HEADER_SIG) {
                break
            }

            val flags = hdr.getShort(8).toInt() and 0xFFFF
            val method = hdr.getShort(10).toInt() and 0xFFFF
            var compressedSize = hdr.getInt(20).toLong() and 0xFFFFFFFFL
            var uncompressedSize = hdr.getInt(24).toLong() and 0xFFFFFFFFL
            val nameLen = hdr.getShort(28).toInt() and 0xFFFF
            val extraLen = hdr.getShort(30).toInt() and 0xFFFF
            val commentLen = hdr.getShort(32).toInt() and 0xFFFF
            var localHeaderOffset = hdr.getInt(42).toLong() and 0xFFFFFFFFL

            val varLen = nameLen + extraLen + commentLen
            val (varArr, varIdx) = ensureBytes(pos + CD_HEADER_SIZE, varLen)

            val charset = if ((flags and FLAG_UTF8) != 0) StandardCharsets.UTF_8 else StandardCharsets.ISO_8859_1
            val rawName = String(varArr, varIdx, nameLen, charset)

            // Parse Zip64 extra field (0x0001) if any field holds the 0xFFFFFFFF sentinel
            if (extraLen > 0 &&
                (uncompressedSize == 0xFFFFFFFFL || compressedSize == 0xFFFFFFFFL || localHeaderOffset == 0xFFFFFFFFL)
            ) {
                var ePos = varIdx + nameLen
                val eEnd = ePos + extraLen
                while (ePos + 4 <= eEnd) {
                    val headerId = (varArr[ePos].toInt() and 0xFF) or ((varArr[ePos + 1].toInt() and 0xFF) shl 8)
                    val dataSize = (varArr[ePos + 2].toInt() and 0xFF) or ((varArr[ePos + 3].toInt() and 0xFF) shl 8)
                    ePos += 4
                    if (headerId == ZIP64_EXTRA_ID && ePos + dataSize <= eEnd) {
                        val extraBuf = ByteBuffer.wrap(varArr, ePos, dataSize).slice().order(ByteOrder.LITTLE_ENDIAN)
                        var cursor = 0
                        if (uncompressedSize == 0xFFFFFFFFL && cursor + 8 <= dataSize) {
                            uncompressedSize = extraBuf.getLong(cursor)
                            cursor += 8
                        }
                        if (compressedSize == 0xFFFFFFFFL && cursor + 8 <= dataSize) {
                            compressedSize = extraBuf.getLong(cursor)
                            cursor += 8
                        }
                        if (localHeaderOffset == 0xFFFFFFFFL && cursor + 8 <= dataSize) {
                            localHeaderOffset = extraBuf.getLong(cursor)
                        }
                        break
                    }
                    ePos += dataSize
                }
            }

            pos += CD_HEADER_SIZE + varLen
            readCount++

            val slashName = rawName.replace('\\', '/')
            if (!slashName.endsWith("/")) {
                val normalized = normalizePath(slashName)
                if (normalized.isNotEmpty()) {
                    entries.add(
                        ZipEntryMeta(
                            name = slashName.trimStart('/'),
                            normalizedPath = normalized,
                            method = method,
                            compressedSize = compressedSize,
                            uncompressedSize = uncompressedSize,
                            localHeaderOffset = localHeaderOffset,
                        )
                    )
                }
            }
        }

        return entries
    }

    private fun readFully(position: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        readInto(position, out, 0, length)
        return out
    }

    private fun readInto(position: Long, dest: ByteArray, destOffset: Int, length: Int) {
        if (length == 0) return
        val buf = ByteBuffer.wrap(dest, destOffset, length)
        var currentPos = position
        while (buf.hasRemaining()) {
            val read = channel.read(buf, currentPos)
            if (read <= 0) {
                throw EOFException("Unexpected EOF at offset $currentPos (wanted $length bytes, fileSize=$fileSize)")
            }
            currentPos += read
        }
    }

    companion object {
        const val METHOD_STORED = 0
        const val METHOD_DEFLATED = 8

        private const val LOCAL_FILE_HEADER_SIG = 0x04034B50
        private const val CD_HEADER_SIG = 0x02014B50
        private const val ZIP64_LOCATOR_SIG = 0x07064B50
        private const val ZIP64_EOCD_SIG = 0x06064B50

        private const val LOCAL_FILE_HEADER_SIZE = 30
        private const val CD_HEADER_SIZE = 46
        private const val EOCD_MIN_SIZE = 22
        private const val ZIP64_LOCATOR_SIZE = 20
        private const val ZIP64_EOCD_MIN_SIZE = 56
        private const val MAX_COMMENT_LENGTH = 65535
        private const val ZIP64_EXTRA_ID = 0x0001
        private const val FLAG_UTF8 = 1 shl 11

        private const val CD_READ_CHUNK_SIZE = 256 * 1024
        private const val DEFAULT_STREAM_BUFFER_SIZE = 64 * 1024

        fun normalizePath(path: String): String {
            return path.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)
        }

        fun openFile(file: File): ZipArchiveReader {
            val raf = RandomAccessFile(file, "r")
            return ZipArchiveReader(raf.channel, raf)
        }
    }
}
