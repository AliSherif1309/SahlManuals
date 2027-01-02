package com.sahl.manuals.server

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.sahl.manuals.zip.ZipArchiveReader
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Process-wide manager for the embedded [LocalManualServer] and the currently active
 * [ZipArchiveReader] (keeping its SAF [ParcelFileDescriptor] open until switched or closed).
 */
object ManualServerManager {

    private var server: LocalManualServer? = null
    private var activeKey: String? = null
    private var activeUri: String? = null
    private var activeReader: ZipArchiveReader? = null

    @Synchronized
    fun ensureStarted(): LocalManualServer {
        val existing = server
        if (existing != null && existing.port > 0) {
            return existing
        }
        val created = LocalManualServer()
        created.start()
        server = created
        return created
    }

    val currentPort: Int
        @Synchronized get() = server?.port ?: -1

    val currentKey: String?
        @Synchronized get() = activeKey

    @Synchronized
    fun getActiveReader(): ZipArchiveReader? = activeReader

    /**
     * Opens a ZIP from a SAF [Uri] using `ContentResolver.openFileDescriptor(uri, "r")`
     * and returns a [ZipArchiveReader] that closes the [ParcelFileDescriptor] on `close()`.
     */
    @Throws(IOException::class)
    fun openZipFromUri(context: Context, uri: Uri): ZipArchiveReader {
        val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("Unable to open file descriptor for $uri")
        return try {
            val fis = FileInputStream(pfd.fileDescriptor)
            ZipArchiveReader(fis.channel, closeableOwner = object : java.io.Closeable {
                override fun close() {
                    try {
                        fis.close()
                    } finally {
                        pfd.close()
                    }
                }
            })
        } catch (t: Throwable) {
            try {
                pfd.close()
            } catch (_: Throwable) {
            }
            throw if (t is IOException) t else IOException("Failed to read ZIP from $uri", t)
        }
    }

    /**
     * Ensures [manualKey] backed by [zipUriString] is loaded and registered on the local server.
     * Reuses the already-open reader when reopening the same manual.
     */
    @Synchronized
    @Throws(IOException::class)
    fun activateManual(context: Context, manualKey: String, zipUriString: String): LocalManualServer {
        val srv = ensureStarted()
        if (activeKey == manualKey && activeUri == zipUriString && activeReader != null) {
            return srv
        }

        val oldReaders = srv.clearManuals()
        activeReader = null
        activeKey = null
        activeUri = null
        for (old in oldReaders) {
            try {
                old.close()
            } catch (_: Exception) {
            }
        }

        val reader = openZipFromUri(context.applicationContext, Uri.parse(zipUriString))
        srv.registerManual(manualKey, reader)
        activeKey = manualKey
        activeUri = zipUriString
        activeReader = reader
        return srv
    }

    /**
     * Extracts a single entry (e.g. a clicked PDF) from the active archive into `cacheDir/pdfs/`.
     */
    @Throws(IOException::class)
    fun extractEntryToPdfCache(context: Context, manualKey: String, relativePath: String): File {
        val reader = synchronized(this) {
            if (activeKey == manualKey) activeReader else null
        } ?: throw IOException("Manual archive is not currently open")

        val entry = reader.findEntry(relativePath)
            ?: throw IOException("File not found in archive: $relativePath")

        val safeName = entry.name.substringAfterLast('/')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .ifBlank { "document.pdf" }
        val hashPrefix = relativePath.lowercase().hashCode().toUInt().toString(16)
        val cacheDir = File(context.cacheDir, "pdfs")
        cacheDir.mkdirs()
        val destFile = File(cacheDir, "${hashPrefix}_$safeName")

        if (!destFile.exists() || destFile.length() != entry.uncompressedSize) {
            reader.copyEntryToFile(entry, destFile)
        }
        return destFile
    }

    /**
     * Copies a standalone PDF from a SAF [Uri] into `cacheDir/pdfs/` for viewing via FileProvider.
     */
    @Throws(IOException::class)
    fun copyStandalonePdfToCache(
        context: Context,
        uri: Uri,
        fileName: String,
        expectedSizeBytes: Long,
    ): File {
        val safeName = fileName
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .ifBlank { "document.pdf" }
        val hashPrefix = uri.toString().lowercase().hashCode().toUInt().toString(16)
        val cacheDir = File(context.cacheDir, "pdfs")
        cacheDir.mkdirs()
        val destFile = File(cacheDir, "standalone_${hashPrefix}_$safeName")

        if (destFile.exists() && expectedSizeBytes > 0L && destFile.length() == expectedSizeBytes) {
            return destFile
        }

        val tmpFile = File(cacheDir, "standalone_${hashPrefix}_${safeName}.tmp")
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open PDF stream for $uri")
        input.use { src ->
            tmpFile.outputStream().use { dst ->
                src.copyTo(dst)
            }
        }
        if (!tmpFile.renameTo(destFile)) {
            tmpFile.copyTo(destFile, overwrite = true)
            tmpFile.delete()
        }
        return destFile
    }

    /**
     * Deletes cached PDF files older than [maxAgeMs] (default 24 hours).
     */
    fun cleanupOldPdfCache(context: Context, maxAgeMs: Long = 24L * 60L * 60L * 1000L) {
        val cacheDir = File(context.cacheDir, "pdfs")
        if (!cacheDir.exists() || !cacheDir.isDirectory) return
        val cutoff = System.currentTimeMillis() - maxAgeMs
        cacheDir.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoff) {
                file.delete()
            }
        }
    }

    @Synchronized
    fun releaseActiveManual() {
        val srv = server ?: return
        val oldReaders = srv.clearManuals()
        activeReader = null
        activeKey = null
        activeUri = null
        for (old in oldReaders) {
            try {
                old.close()
            } catch (_: Exception) {
            }
        }
    }
}
