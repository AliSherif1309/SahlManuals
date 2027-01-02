package com.sahl.manuals.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class ManualBookmark(
    val manualId: String,
    val manualTitle: String,
    val zipUriString: String,
    val entryPath: String,
    val pagePath: String,
    val pageTitle: String,
    val note: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    val key: String
        get() = "$manualId::$pagePath"

    fun toJson(): JSONObject = JSONObject().apply {
        put("manualId", manualId)
        put("manualTitle", manualTitle)
        put("zipUriString", zipUriString)
        put("entryPath", entryPath)
        put("pagePath", pagePath)
        put("pageTitle", pageTitle)
        put("note", note)
        put("createdAtMs", createdAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): ManualBookmark? {
            val manualId = obj.optString("manualId").trim()
            val zipUriString = obj.optString("zipUriString").trim()
            val pagePath = obj.optString("pagePath").trim()
            if (manualId.isEmpty() || zipUriString.isEmpty() || pagePath.isEmpty()) return null
            return ManualBookmark(
                manualId = manualId,
                manualTitle = obj.optString("manualTitle").trim(),
                zipUriString = zipUriString,
                entryPath = obj.optString("entryPath").trim(),
                pagePath = pagePath,
                pageTitle = obj.optString("pageTitle").trim(),
                note = obj.optString("note").trim(),
                createdAtMs = obj.optLong("createdAtMs", 0L),
            )
        }
    }
}

class ManualPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var folderUri: String?
        get() = prefs.getString(KEY_FOLDER_URI, null)
        set(value) = prefs.edit().putString(KEY_FOLDER_URI, value).apply()

    fun getIndividualZipUris(): Set<String> {
        return prefs.getStringSet(KEY_ZIP_URIS, emptySet())?.toSet() ?: emptySet()
    }

    fun addIndividualZipUri(uriString: String) {
        val updated = getIndividualZipUris().toMutableSet()
        updated.add(uriString)
        prefs.edit().putStringSet(KEY_ZIP_URIS, updated).apply()
    }

    fun removeIndividualZipUri(uriString: String) {
        val updated = getIndividualZipUris().toMutableSet()
        updated.remove(uriString)
        prefs.edit().putStringSet(KEY_ZIP_URIS, updated).apply()
    }

    fun getLastVisitedPath(manualId: String): String? {
        return prefs.getString(LAST_URL_PREFIX + manualId, null)
    }

    fun setLastVisitedPath(manualId: String, relativePathWithQuery: String?) {
        val editor = prefs.edit()
        if (relativePathWithQuery.isNullOrBlank()) {
            editor.remove(LAST_URL_PREFIX + manualId)
        } else {
            editor.putString(LAST_URL_PREFIX + manualId, relativePathWithQuery)
        }
        editor.apply()
    }

    fun recordRecent(manualId: String) {
        val current = getRecentManualIds().toMutableList()
        current.remove(manualId)
        current.add(0, manualId)
        val trimmed = current.take(MAX_RECENTS)
        val arr = JSONArray()
        trimmed.forEach { arr.put(it) }
        prefs.edit().putString(KEY_RECENTS_JSON, arr.toString()).apply()
    }

    fun getRecentManualIds(): List<String> {
        val raw = prefs.getString(KEY_RECENTS_JSON, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i).trim()
                    if (id.isNotEmpty()) add(id)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getBookmarks(): List<ManualBookmark> {
        val raw = prefs.getString(KEY_BOOKMARKS_JSON, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    ManualBookmark.fromJson(obj)?.let { add(it) }
                }
            }.sortedByDescending { it.createdAtMs }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getBookmark(manualId: String, pagePath: String): ManualBookmark? {
        return getBookmarks().firstOrNull { it.manualId == manualId && it.pagePath == pagePath }
    }

    fun isBookmarked(manualId: String, pagePath: String): Boolean {
        return getBookmark(manualId, pagePath) != null
    }

    fun saveBookmark(bookmark: ManualBookmark) {
        val list = getBookmarks().filterNot { it.manualId == bookmark.manualId && it.pagePath == bookmark.pagePath }
            .toMutableList()
        list.add(0, bookmark)
        persistBookmarks(list)
    }

    fun removeBookmark(manualId: String, pagePath: String) {
        val list = getBookmarks().filterNot { it.manualId == manualId && it.pagePath == pagePath }
        persistBookmarks(list)
    }

    private fun persistBookmarks(bookmarks: List<ManualBookmark>) {
        val arr = JSONArray()
        bookmarks.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_BOOKMARKS_JSON, arr.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "sahl_manuals_prefs"
        private const val KEY_FOLDER_URI = "folder_uri"
        private const val KEY_ZIP_URIS = "individual_zip_uris"
        private const val KEY_BOOKMARKS_JSON = "bookmarks_json"
        private const val KEY_RECENTS_JSON = "recents_json"
        private const val LAST_URL_PREFIX = "last_path_"
        private const val MAX_RECENTS = 20
    }
}
