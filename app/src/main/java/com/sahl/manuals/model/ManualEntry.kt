package com.sahl.manuals.model

import com.sahl.manuals.zip.ZipArchiveReader
import com.sahl.manuals.zip.ZipEntryMeta
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Locale

data class ManualManifest(
    val id: String,
    val title: String,
    val version: String,
    val vendor: String,
    val machine: String,
    val category: String,
    val entry: String,
)

data class ManualItem(
    val id: String,
    val title: String,
    val version: String,
    val vendor: String,
    val machine: String,
    val category: String,
    val entryPath: String,
    val zipUriString: String,
    val fileName: String,
    val fileSizeBytes: Long,
    val lastVisitedRelativePath: String? = null,
) {
    fun matchesQuery(query: String): Boolean {
        if (query.isBlank()) return true
        val q = query.trim().lowercase(Locale.ROOT)
        return title.lowercase(Locale.ROOT).contains(q) ||
            vendor.lowercase(Locale.ROOT).contains(q) ||
            machine.lowercase(Locale.ROOT).contains(q) ||
            category.lowercase(Locale.ROOT).contains(q) ||
            fileName.lowercase(Locale.ROOT).contains(q) ||
            version.lowercase(Locale.ROOT).contains(q)
    }

    val vendorMachineLabel: String
        get() = when {
            vendor.isNotBlank() && machine.isNotBlank() -> "$vendor • $machine"
            vendor.isNotBlank() -> vendor
            machine.isNotBlank() -> machine
            else -> ""
        }
}

object ManualCatalogScanner {
    const val MANIFEST_FILE_NAME = "manual_manifest.json"

    fun parseManifestJson(json: String): ManualManifest? {
        return try {
            val obj = JSONObject(json)
            val id = obj.optString("id").trim()
            val title = obj.optString("title").trim()
            val version = obj.optString("version").trim()
            val vendor = obj.optString("vendor").trim()
            val machine = obj.optString("machine").trim()
            val category = obj.optString("category").trim()
            val entry = obj.optString("entry").replace('\\', '/').trimStart('/').trim()
            if (entry.isEmpty() && title.isEmpty()) return null
            ManualManifest(
                id = id,
                title = title,
                version = version,
                vendor = vendor,
                machine = machine,
                category = category,
                entry = entry,
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Auto-detects the HTML entry point if no `manual_manifest.json` is present.
     * Supports nested top-level folders in raw manufacturer ZIPs.
     * Priority:
     * 1. Nested or root `servicingcenter-html/sc-*.htm(l)` (excluding `Search.htm`, shallowest first)
     * 2. Matching `.htm`/`.html` next to any `*.mcwebhelp` file (shallowest first)
     * 3. Shallowest `Default.htm` / `Default.html` / `Index.html` / `index.htm` / `*_Parts_Library.htm`
     */
    fun detectEntryPath(entries: List<ZipEntryMeta>): String? {
        val scRegex = Regex("(^|.*/)servicingcenter-html/sc-[^/]+\\.html?$", RegexOption.IGNORE_CASE)
        val scCandidate = entries
            .filter { entry ->
                val norm = entry.normalizedPath
                scRegex.matches(norm) && !norm.endsWith("/search.htm") && !norm.endsWith("/search.html")
            }
            .minWithOrNull(
                compareBy<ZipEntryMeta>(
                    { it.normalizedPath.count { ch -> ch == '/' } },
                    { it.normalizedPath.length }
                )
            )
        if (scCandidate != null) return scCandidate.name

        // Check for matching .htm/.html next to any *.mcwebhelp file
        val byNormalized = entries.associateBy { it.normalizedPath }
        val mcCandidates = entries
            .filter { it.normalizedPath.endsWith(".mcwebhelp") }
            .mapNotNull { mc ->
                val stem = mc.normalizedPath.removeSuffix(".mcwebhelp")
                byNormalized["$stem.html"] ?: byNormalized["$stem.htm"]
            }
            .minWithOrNull(
                compareBy<ZipEntryMeta>(
                    { it.normalizedPath.count { ch -> ch == '/' } },
                    { it.normalizedPath.length }
                )
            )
        if (mcCandidates != null) return mcCandidates.name

        val fallbackNames = setOf("default.htm", "default.html", "index.html", "index.htm")
        val fallbackCandidates = entries.filter { entry ->
            val fileName = entry.normalizedPath.substringAfterLast('/')
            fileName in fallbackNames || fileName.endsWith("_parts_library.htm") || fileName.endsWith("_parts_library.html")
        }
        return fallbackCandidates
            .minWithOrNull(
                compareBy<ZipEntryMeta>(
                    { it.normalizedPath.count { ch -> ch == '/' } },
                    {
                        val name = it.normalizedPath.substringAfterLast('/')
                        when {
                            name == "default.htm" || name == "default.html" -> 0
                            name == "index.html" || name == "index.htm" -> 1
                            else -> 2
                        }
                    },
                    { it.normalizedPath.length }
                )
            )?.name
    }

    fun buildManualItem(
        zipUriString: String,
        fileName: String,
        fileSizeBytes: Long,
        reader: ZipArchiveReader,
        lastVisitedRelativePath: String? = null,
    ): ManualItem? {
        val manifestEntry = reader.findEntry(MANIFEST_FILE_NAME)
            ?: reader.listEntries().firstOrNull { entry ->
                val norm = entry.normalizedPath
                norm.endsWith("/$MANIFEST_FILE_NAME") && norm.count { it == '/' } == 1
            }
        val manifest = if (manifestEntry != null && manifestEntry.uncompressedSize <= 512 * 1024) {
            try {
                val json = String(reader.readEntryBytes(manifestEntry), StandardCharsets.UTF_8)
                parseManifestJson(json)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }

        val resolvedEntry = when {
            manifest != null && manifest.entry.isNotBlank() && reader.findEntry(manifest.entry) != null -> {
                reader.findEntry(manifest.entry)!!.name
            }
            else -> detectEntryPath(reader.listEntries())
        } ?: return null

        val fallbackTitle = fileName
            .removeSuffix(".zip")
            .removeSuffix(".ZIP")
            .replace('_', ' ')
            .replace('-', ' ')
            .trim()
            .ifEmpty { "Untitled Manual" }

        val id = manifest?.id?.takeIf { it.isNotBlank() }
            ?: fileName.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_')

        return ManualItem(
            id = id,
            title = manifest?.title?.takeIf { it.isNotBlank() } ?: fallbackTitle,
            version = manifest?.version.orEmpty(),
            vendor = manifest?.vendor.orEmpty(),
            machine = manifest?.machine.orEmpty(),
            category = manifest?.category.orEmpty(),
            entryPath = resolvedEntry,
            zipUriString = zipUriString,
            fileName = fileName,
            fileSizeBytes = fileSizeBytes,
            lastVisitedRelativePath = lastVisitedRelativePath,
        )
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }
}
