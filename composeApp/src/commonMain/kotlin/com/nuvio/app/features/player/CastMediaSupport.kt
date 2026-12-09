package com.nuvio.app.features.player

/**
 * Returns a MIME type understood by the default Google Cast receiver.
 * Some providers use extensionless signed URLs, so use the provider's filename
 * hint as a fallback rather than rejecting an otherwise identifiable media file.
 */
internal fun castContentTypeForUrl(url: String, filenameHint: String? = null): String? {
    if (url.isBlank() || url != url.trim()) return null
    if (!url.startsWith("http://", ignoreCase = true) &&
        !url.startsWith("https://", ignoreCase = true)
    ) return null

    fun extensionOf(value: String): String {
        val path = value.substringBefore('#').substringBefore('?')
        return path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
    }

    val extension = extensionOf(url).ifBlank { extensionOf(filenameHint.orEmpty()) }
    return when (extension) {
        "m3u8" -> "application/x-mpegurl"
        "mpd" -> "application/dash+xml"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "ts", "m2ts" -> "video/mp2t"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "ogg", "oga" -> "audio/ogg"
        "wav" -> "audio/wav"
        else -> null
    }
}

/** Resolves entity length for both GET and HEAD responses without treating HEAD as empty. */
internal fun castResponseEntityLength(bodyLength: Long?, contentLengthHeader: String?): Long =
    bodyLength?.takeIf { it >= 0L }
        ?: contentLengthHeader?.toLongOrNull()?.takeIf { it >= 0L }
        ?: -1L


/**
 * Selects the MIME type for a relayed response. The probed root response describes
 * the bytes after redirects; it must outrank the original URL suffix (which may lie).
 */
internal fun castSelectResponseContentType(
    isRootMediaResource: Boolean,
    upstreamRecognizedType: String?,
    resolvedRootType: String?,
    urlType: String?,
    upstreamRawType: String?,
    fallbackRootType: String?,
): String =
    upstreamRecognizedType
        ?: (if (isRootMediaResource) resolvedRootType else null)
        ?: urlType
        ?: upstreamRawType
        ?: (if (isRootMediaResource) fallbackRootType else null)
        ?: "application/octet-stream"

/** MIME type for an out-of-band subtitle that the Default Media Receiver can render. */
internal fun castSubtitleContentTypeForUrl(url: String): String? {
    val extension = url.substringBefore('#').substringBefore('?')
        .substringAfterLast('/').substringAfterLast('.', "").lowercase()
    return when (extension) {
        "vtt", "srt" -> "text/vtt"
        "ttml", "xml" -> "application/ttml+xml"
        else -> null
    }
}

/** SRT needs conversion to WebVTT before it can be loaded as a Cast text track. */
internal fun castSubtitleNeedsWebVttConversion(url: String): Boolean =
    url.substringBefore('#').substringBefore('?')
        .substringAfterLast('/').substringAfterLast('.', "").equals("srt", ignoreCase = true)


/** Keeps the most recent TV position when Cast temporarily stops reporting a position. */
internal fun castRestorePositionMs(
    remotePositionMs: Long?,
    lastKnownPositionMs: Long,
    initialPositionMs: Long,
    endedPositionMs: Long? = null,
): Long = endedPositionMs?.takeIf { it > 0L }
    ?: remotePositionMs?.takeIf { it >= 0L && (it > 0L || lastKnownPositionMs <= 0L) }
    ?: lastKnownPositionMs.takeIf { it > 0L }
    ?: initialPositionMs.coerceAtLeast(0L)
