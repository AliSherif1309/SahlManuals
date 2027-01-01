package com.sahl.manuals.data

import android.content.Context
import android.content.SharedPreferences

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

    companion object {
        private const val PREFS_NAME = "sahl_manuals_prefs"
        private const val KEY_FOLDER_URI = "folder_uri"
        private const val KEY_ZIP_URIS = "individual_zip_uris"
        private const val LAST_URL_PREFIX = "last_path_"
    }
}
