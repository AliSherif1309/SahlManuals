package com.sahl.manuals.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import com.sahl.manuals.model.ManualItem
import com.sahl.manuals.server.ManualServerManager
import java.io.File
import java.security.MessageDigest
import java.util.Locale

data class FtsSearchResult(
    val manual: ManualItem,
    val path: String,
    val pageTitle: String,
    val snippetHtml: String,
    val query: String,
    val rank: Double = 0.0,
)

/**
 * Extracts `search_index.sqlite` from packed manual ZIPs into `cacheDir/fts_indexes/`
 * on demand (automatically invalidated by file size / mtime) and runs fast FTS5 queries.
 */
object FtsSearchEngine {

    const val INDEX_ENTRY_NAME = "search_index.sqlite"
    private const val CACHE_SUBDIR = "fts_indexes"
    private const val NO_INDEX_SUFFIX = ".noindex"

    /**
     * Converts a user search string into a safe FTS5 MATCH expression.
     * Each whitespace-separated token is quoted so hyphens (e.g. `E-402`) and
     * slashes (e.g. `P/N`) never trigger FTS5 operator syntax errors.
     */
    fun buildFtsMatchQuery(rawQuery: String): String? {
        val tokens = rawQuery
            .trim()
            .split(Regex("\\s+"))
            .map { it.replace("\"", "").trim() }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        return tokens.joinToString(" ") { token ->
            val escaped = token.replace("\"", "\"\"")
            if (token.length >= 2 && !token.contains('*')) {
                "\"$escaped\"*"
            } else {
                "\"$escaped\""
            }
        }
    }

    fun searchAcrossManuals(
        context: Context,
        manuals: List<ManualItem>,
        rawQuery: String,
        perManualLimit: Int = 8,
        totalLimit: Int = 60,
    ): List<FtsSearchResult> {
        val matchQuery = buildFtsMatchQuery(rawQuery) ?: return emptyList()
        val appContext = context.applicationContext
        val allResults = mutableListOf<FtsSearchResult>()

        for (manual in manuals) {
            if (manual.isPdf) continue
            val dbFile = ensureCachedIndexFile(appContext, manual) ?: continue
            try {
                SQLiteDatabase.openDatabase(
                    dbFile.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                ).use { db ->
                    val sql = """
                        SELECT path, title, snippet(pages, 2, '<b>', '</b>', '…', 14), bm25(pages)
                        FROM pages
                        WHERE pages MATCH ?
                        ORDER BY bm25(pages)
                        LIMIT ?
                    """.trimIndent()
                    db.rawQuery(sql, arrayOf(matchQuery, perManualLimit.toString())).use { cursor ->
                        while (cursor.moveToNext()) {
                            val path = cursor.getString(0).orEmpty()
                            val title = cursor.getString(1).orEmpty()
                            val snippet = cursor.getString(2).orEmpty()
                            val rank = if (cursor.isNull(3)) 0.0 else cursor.getDouble(3)
                            if (path.isNotBlank()) {
                                allResults.add(
                                    FtsSearchResult(
                                        manual = manual,
                                        path = path,
                                        pageTitle = title.ifBlank {
                                            path.substringAfterLast('/').substringBeforeLast('.')
                                        },
                                        snippetHtml = snippet,
                                        query = rawQuery.trim(),
                                        rank = rank,
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Corrupt/incompatible index cache: remove so next run re-extracts or skips cleanly
                try {
                    dbFile.delete()
                } catch (_: Exception) {
                }
            }
        }

        return allResults
            .sortedBy { it.rank }
            .take(totalLimit)
    }

    private fun ensureCachedIndexFile(context: Context, manual: ManualItem): File? {
        val cacheDir = File(context.cacheDir, CACHE_SUBDIR)
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }

        val idHash = sha1Hex("${manual.id}|${manual.zipUriString}").take(16)
        val stamp = "${manual.fileSizeBytes}_${manual.lastModifiedMs}"
        val dbFile = File(cacheDir, "${idHash}_${stamp}.sqlite")
        val noIndexMarker = File(cacheDir, "${idHash}_${stamp}$NO_INDEX_SUFFIX")

        if (dbFile.exists() && dbFile.length() > 0L) {
            return dbFile
        }
        if (noIndexMarker.exists()) {
            return null
        }

        // Remove stale index files or markers for the same manual before extracting new one
        cacheDir.listFiles()?.forEach { file ->
            if (file.name.startsWith("${idHash}_") && file != dbFile && file != noIndexMarker) {
                try {
                    file.delete()
                } catch (_: Exception) {
                }
            }
        }

        return try {
            val uri = Uri.parse(manual.zipUriString)
            ManualServerManager.openZipFromUri(context, uri).use { reader ->
                val entry = reader.findEntry(INDEX_ENTRY_NAME)
                if (entry == null) {
                    try {
                        noIndexMarker.writeText("none")
                    } catch (_: Exception) {
                    }
                    return null
                }
                val tmpFile = File(cacheDir, "${idHash}_${stamp}.sqlite.tmp")
                reader.copyEntryToFile(entry, tmpFile)
                if (!tmpFile.renameTo(dbFile)) {
                    tmpFile.copyTo(dbFile, overwrite = true)
                    tmpFile.delete()
                }
                dbFile
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun sha1Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { String.format(Locale.US, "%02x", it) }
    }
}
