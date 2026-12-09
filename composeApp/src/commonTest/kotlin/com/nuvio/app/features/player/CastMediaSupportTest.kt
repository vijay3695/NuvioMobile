package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CastMediaSupportTest {
    @Test
    fun mapsCastCompatibleMediaExtensions() {
        assertEquals("application/x-mpegurl", castContentTypeForUrl("https://cdn.example/master.m3u8?token=abc"))
        assertEquals("application/dash+xml", castContentTypeForUrl("https://cdn.example/manifest.mpd"))
        assertEquals("video/mp4", castContentTypeForUrl("https://cdn.example/movie.mp4"))
        assertEquals("video/mp4", castContentTypeForUrl("https://cdn.example/movie.m4v"))
        assertEquals("video/webm", castContentTypeForUrl("https://cdn.example/movie.webm"))
        assertEquals("video/mp2t", castContentTypeForUrl("https://cdn.example/segment.ts"))
        assertEquals("audio/mpeg", castContentTypeForUrl("https://cdn.example/audio.mp3"))
        assertEquals("audio/mp4", castContentTypeForUrl("https://cdn.example/audio.m4a"))
        assertEquals("audio/aac", castContentTypeForUrl("https://cdn.example/audio.aac"))
        assertEquals("audio/ogg", castContentTypeForUrl("https://cdn.example/audio.ogg"))
        assertEquals("audio/wav", castContentTypeForUrl("https://cdn.example/audio.wav"))
    }

    @Test
    fun usesFilenameHintForSignedExtensionlessUrls() {
        assertEquals("video/mp4", castContentTypeForUrl("https://cdn.example/play?id=123", "movie.mp4"))
        assertEquals("application/x-mpegurl", castContentTypeForUrl("https://cdn.example/token/123", "master.m3u8"))
        assertEquals("application/dash+xml", castContentTypeForUrl("https://cdn.example/manifest?id=1", "movie.mpd"))
    }

    @Test
    fun rejectsUnsupportedAndNonHttpSources() {
        assertNull(castContentTypeForUrl("magnet:?xt=urn:btih:abc"))
        assertNull(castContentTypeForUrl("ftp://cdn.example/movie.mp4"))
        assertNull(castContentTypeForUrl("https://cdn.example/movie.mkv"))
        assertNull(castContentTypeForUrl("https://cdn.example/stream"))
        assertNull(castContentTypeForUrl(" https://cdn.example/movie.mp4"))
    }
    @Test
    fun prefersProbedMimeOverOriginalUrlSuffixAfterRedirect() {
        assertEquals(
            "application/x-mpegurl",
            castSelectResponseContentType(
                isRootMediaResource = true,
                upstreamRecognizedType = null,
                resolvedRootType = "application/x-mpegurl",
                urlType = "video/mp4",
                upstreamRawType = "application/octet-stream",
                fallbackRootType = "video/mp4",
            ),
        )
    }

    @Test
    fun keepsRecognizedUpstreamMimeAheadOfProbeAndUrlHints() {
        assertEquals(
            "application/dash+xml",
            castSelectResponseContentType(
                isRootMediaResource = true,
                upstreamRecognizedType = "application/dash+xml",
                resolvedRootType = "video/mp4",
                urlType = "video/mp4",
                upstreamRawType = "application/octet-stream",
                fallbackRootType = "video/mp4",
            ),
        )
    }

    @Test
    fun preservesEntityLengthForHeadResponsesWithoutBodies() {
        assertEquals(1_048_576L, castResponseEntityLength(null, "1048576"))
        assertEquals(1_048_576L, castResponseEntityLength(1_048_576L, "0"))
        assertEquals(-1L, castResponseEntityLength(null, null))
        assertEquals(-1L, castResponseEntityLength(null, "-1"))
        assertEquals(-1L, castResponseEntityLength(null, "invalid"))
    }


    @Test
    fun restoresFromLatestKnownCastPositionWhenReceiverPositionIsUnavailable() {
        assertEquals(1_800_000L, castRestorePositionMs(null, 1_800_000L, 900_000L))
        assertEquals(900_000L, castRestorePositionMs(-1L, 0L, 900_000L))
        assertEquals(1_800_000L, castRestorePositionMs(0L, 1_800_000L, 900_000L))
        assertEquals(0L, castRestorePositionMs(0L, 0L, 900_000L))
        assertEquals(0L, castRestorePositionMs(null, 0L, -1L))
        assertEquals(7_200_000L, castRestorePositionMs(0L, 1_800_000L, 900_000L, 7_200_000L))
    }
}
