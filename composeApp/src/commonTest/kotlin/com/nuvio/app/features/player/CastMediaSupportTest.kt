package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CastMediaSupportTest {
    @Test
    fun mapsSupportedDirectMediaUrlsToReceiverContentTypes() {
        assertEquals("application/x-mpegURL", castContentTypeForUrl("https://cdn.example/video.m3u8?token=abc"))
        assertEquals("application/dash+xml", castContentTypeForUrl("https://cdn.example/manifest.mpd"))
        assertEquals("video/mp4", castContentTypeForUrl("https://cdn.example/movie.mp4"))
        assertEquals("video/mp4", castContentTypeForUrl("https://cdn.example/movie.m4v"))
        assertEquals("video/webm", castContentTypeForUrl("http://cdn.example/movie.webm"))
    }

    @Test
    fun rejectsNonHttpAndUnknownMediaUrls() {
        assertNull(castContentTypeForUrl("magnet:?xt=urn:btih:abc"))
        assertNull(castContentTypeForUrl("ftp://cdn.example/movie.mp4"))
        assertNull(castContentTypeForUrl("https://cdn.example/movie.mkv"))
        assertNull(castContentTypeForUrl("https://cdn.example/stream"))
        assertNull(castContentTypeForUrl(" https://cdn.example/movie.mp4"))
    }
}
