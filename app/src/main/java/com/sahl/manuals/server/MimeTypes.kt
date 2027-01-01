package com.sahl.manuals.server

import java.util.Locale

object MimeTypes {
    private val map = mapOf(
        "htm" to "text/html; charset=utf-8",
        "html" to "text/html; charset=utf-8",
        "js" to "application/javascript; charset=utf-8",
        "mjs" to "application/javascript; charset=utf-8",
        "css" to "text/css; charset=utf-8",
        "xml" to "application/xml; charset=utf-8",
        "mcwebhelp" to "application/xml; charset=utf-8",
        "json" to "application/json; charset=utf-8",
        "svg" to "image/svg+xml",
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "gif" to "image/gif",
        "webp" to "image/webp",
        "bmp" to "image/bmp",
        "ico" to "image/x-icon",
        "mp4" to "video/mp4",
        "webm" to "video/webm",
        "pdf" to "application/pdf",
        "woff" to "font/woff",
        "woff2" to "font/woff2",
        "ttf" to "font/ttf",
        "otf" to "font/otf",
        "txt" to "text/plain; charset=utf-8",
    )

    fun isWebPHeader(bytes: ByteArray): Boolean {
        return bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
    }

    /**
     * Resolves Content-Type by extension, sniffing magic bytes for `.png` files
     * that actually contain WebP image data (`RIFF....WEBP`).
     */
    fun detectMimeType(path: String, peekHeader: () -> ByteArray): String {
        val dot = path.lastIndexOf('.')
        val ext = if (dot >= 0 && dot < path.length - 1) {
            path.substring(dot + 1).lowercase(Locale.ROOT)
        } else {
            ""
        }
        if (ext == "png") {
            val header = try {
                peekHeader()
            } catch (_: Exception) {
                ByteArray(0)
            }
            if (isWebPHeader(header)) {
                return "image/webp"
            }
        }
        return map[ext] ?: "application/octet-stream"
    }
}
