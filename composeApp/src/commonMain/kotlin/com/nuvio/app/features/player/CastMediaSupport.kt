package com.nuvio.app.features.player

/**
 * Returns the MIME type understood by the default Google Cast receiver for a direct URL.
 * Unknown formats are rejected instead of being mislabeled as MP4 and failing after handoff.
 */
internal fun castContentTypeForUrl(url: String): String? {
    if (url.isBlank() || url != url.trim()) return null
    if (!url.startsWith("http://", ignoreCase = true) &&
        !url.startsWith("https://", ignoreCase = true)
    ) return null

    val path = url.substringBefore('#').substringBefore('?')
    val extension = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
    return when (extension) {
        "m3u8" -> "application/x-mpegURL"
        "mpd" -> "application/dash+xml"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        else -> null
    }
}
