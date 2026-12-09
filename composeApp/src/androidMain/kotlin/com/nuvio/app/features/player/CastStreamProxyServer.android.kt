package com.nuvio.app.features.player

import android.content.Context
import android.net.ConnectivityManager
import android.util.Base64
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Exposes a phone-local stream to a Cast receiver on the same LAN.
 *
 * The receiver cannot access the sender's 127.0.0.1 URLs or the sender's
 * private addon headers. This relay keeps those details on the phone and
 * forwards Range/HEAD requests from the receiver to the original source.
 */
internal class CastStreamProxyServer(
    private val context: Context,
    private val sourceUrl: String,
    private val sourceHeaders: Map<String, String>,
    private val responseHeaders: Map<String, String>,
    private val fallbackContentType: String,
    private val preferredAudioLanguage: String? = null,
    private val preferredSubtitleLanguage: String? = null,
) : NanoHTTPD(availablePort()) {

    private val accessKey = UUID.randomUUID().toString().replace("-", "")
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    @Volatile private var closed = false
    var resolvedContentType: String? = normalizeCastMimeType(fallbackContentType)
        private set
    @Volatile private var receiverBaseUrl: String? = null

    fun startForReceiver(receiverAddress: InetAddress? = null): String {
        start(SOCKET_READ_TIMEOUT, false)
        // A URL extension is only a hint: providers frequently redirect an .mp4-looking
        // URL to an HLS/DASH manifest (or serve extensionless signed media). Probe the
        // actual upstream response first so the MIME sent in Cast LOAD matches the bytes.
        resolvedContentType = probeContentType() ?: resolvedContentType
        val ip = receiverReachableAddress(receiverAddress)
            ?: run {
                stop()
                throw IllegalStateException("The phone has no reachable Wi-Fi/LAN address")
            }
        receiverBaseUrl = "http://$ip:$listeningPort/$accessKey"
        return receiverUrlFor(sourceUrl)
    }

    fun receiverUrlFor(url: String, forceWebVtt: Boolean = false): String {
        val base = receiverBaseUrl ?: throw IllegalStateException("Cast relay has not been started")
        val format = if (forceWebVtt) "&format=vtt" else ""
        return "$base?u=${encode(url)}$format"
    }

    override fun serve(session: IHTTPSession): Response {
        if (closed) return response(Response.Status.GONE, "Cast relay stopped")
        if (session.method == Method.OPTIONS) {
            return response(Response.Status.OK, "")
        }
        val keyedPath = session.uri == "/$accessKey" || session.uri.startsWith("/$accessKey/")
        if (session.parms["k"] != accessKey && !keyedPath) {
            return response(Response.Status.FORBIDDEN, "Invalid Cast relay key")
        }

        val target = when {
            session.uri.startsWith("/$accessKey/d/") -> {
                resolveDashResource(session)
                    ?: return response(Response.Status.BAD_REQUEST, "Invalid DASH resource URL")
            }
            else -> {
                val encodedUrl = session.parms["u"]
                if (encodedUrl.isNullOrBlank()) sourceUrl
                else decode(encodedUrl) ?: return response(Response.Status.BAD_REQUEST, "Invalid media URL")
            }
        }
        if (!target.startsWith("http://", true) && !target.startsWith("https://", true)) {
            return response(Response.Status.BAD_REQUEST, "Unsupported media URL")
        }
        return proxyRequest(session, target, forceWebVtt = session.parms["format"] == "vtt")
    }

    /**
     * DASH manifests reference many resources through relative paths and dynamic
     * SegmentTemplate tokens. A query-string-only proxy cannot preserve those
     * tokens, so DASH uses a path-prefix route whose suffix remains receiver-expanded.
     */
    private fun resolveDashResource(session: IHTTPSession): String? {
        val route = session.uri.removePrefix("/$accessKey/d/")
        val encodedBase = route.substringBefore('/')
        val relativePath = route.substringAfter('/', "")
        val baseUrl = decode(encodedBase) ?: return null
        val relative = buildString {
            append(relativePath)
            session.queryParameterString
                ?.takeIf { it.isNotBlank() }
                ?.let { append('?').append(it) }
        }
        return runCatching { resolveSourceUri(baseUrl, relative) }.getOrNull()
    }

    private fun resolveSourceUri(baseUrl: String, reference: String): String {
        val base = URI(baseUrl)
        val relative = URI(reference)
        val resolved = base.resolve(relative)
        if (base.rawQuery == null || relative.isAbsolute || relative.rawAuthority != null) {
            return resolved.toString()
        }

        // Signed manifests commonly put the token on the manifest/BaseURL itself.
        // Relative child URLs inherit that token; if the child has its own query,
        // preserve both sets of parameters.
        val query = when {
            relative.rawQuery.isNullOrBlank() -> base.rawQuery
            else -> "${base.rawQuery}&${relative.rawQuery}"
        }
        val rendered = resolved.toString()
        val fragment = resolved.rawFragment?.let { "#$it" }.orEmpty()
        val withoutFragment = rendered.removeSuffix(fragment)
        return withoutFragment.substringBefore('?') + "?" + query + fragment
    }

    private fun probeContentType(): String? {
        fun request(method: String): String? {
            val builder = Request.Builder().url(sourceUrl).header("Accept-Encoding", "identity")
            sourceHeaders.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank() &&
                    !name.equals("Host", true) && !name.equals("Range", true)
                ) builder.header(name, value)
            }
            if (method == "GET") builder.header("Range", "bytes=0-31")
            return try {
                client.newCall(builder.method(method, null).build()).execute().use { response ->
                    Log.i(TAG, "Cast MIME probe: method=$method status=${response.code} contentType=${response.header("Content-Type") ?: "missing"}")
                    // Prefer recognizable bytes over a stale/misconfigured Content-Type.
                    // Some CDNs redirect signed .mp4 URLs to HLS while retaining video/mp4.
                    val sniffedType = if (method == "GET") {
                        sniffCastMimeType(response.body?.byteStream())
                    } else {
                        null
                    }
                    sniffedType
                        ?: normalizeCastMimeType(response.header("Content-Type"))
                        ?: response.header("Content-Disposition")
                            ?.let(::mimeTypeFromContentDisposition)
                }
            } catch (_: Exception) {
                null
            }
        }
        return request("HEAD") ?: request("GET")
    }

    private fun mimeTypeFromContentDisposition(value: String): String? {
        val filename = Regex("""filename\*?=(?:UTF-8''|")?([^";]+)""", RegexOption.IGNORE_CASE)
            .find(value)?.groupValues?.getOrNull(1)?.trim('"')
            ?: return null
        return castContentTypeForUrl("https://cast.invalid/$filename")
    }

    private fun sniffCastMimeType(input: java.io.InputStream?): String? {
        if (input == null) return null
        // Content-Type and URL extensions are often stripped by signed/CDN URLs.
        // Read a small prefix so we can identify common Cast manifests/containers.
        val bytes = ByteArray(128)
        var count = 0
        while (count < bytes.size) {
            val read = runCatching { input.read(bytes, count, bytes.size - count) }.getOrDefault(-1)
            if (read <= 0) break
            count += read
        }
        if (count < 4) return null

        fun ascii(offset: Int, value: String): Boolean {
            val expected = value.toByteArray(Charsets.US_ASCII)
            return offset + expected.size <= count &&
                expected.indices.all { bytes[offset + it] == expected[it] }
        }
        fun containsAscii(value: String): Boolean {
            val expected = value.toByteArray(Charsets.US_ASCII)
            if (expected.size > count) return false
            return (0..count - expected.size).any { offset ->
                expected.indices.all { index ->
                    bytes[offset + index].toInt().toChar().equals(expected[index].toInt().toChar(), ignoreCase = true)
                }
            }
        }

        // HLS playlists may begin with a UTF-8 BOM or harmless whitespace.
        // A strict byte-zero check misses these extensionless provider URLs.
        val textPrefix = runCatching {
            String(bytes, 0, count, Charsets.UTF_8)
                .removePrefix("\uFEFF")
                .trimStart()
        }.getOrDefault("")
        return when {
            textPrefix.startsWith("#EXTM3U", ignoreCase = true) -> "application/x-mpegurl"
            // DASH manifests are XML and contain an MPD root element.
            containsAscii("<MPD") || containsAscii("<mpd") -> "application/dash+xml"
            ascii(4, "ftyp") -> "video/mp4"
            bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
                bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte() ->
                if (containsAscii("webm")) "video/webm" else null
            bytes[0] == 0x47.toByte() -> "video/mp2t"
            ascii(0, "ID3") -> "audio/mpeg"
            (bytes[0].toInt() and 0xFF) == 0xFF &&
                (bytes[1].toInt() and 0xF6) == 0xF0 -> "audio/aac"
            (bytes[0].toInt() and 0xFF) == 0xFF &&
                (bytes[1].toInt() and 0xE0) == 0xE0 -> "audio/mpeg"
            else -> null
        }
    }

    private fun normalizeCastMimeType(value: String?): String? = when (value?.substringBefore(';')?.trim()?.lowercase()) {
        "application/x-mpegurl", "application/vnd.apple.mpegurl" -> "application/x-mpegurl"
        "application/dash+xml" -> "application/dash+xml"
        "video/mp4" -> "video/mp4"
        "video/webm" -> "video/webm"
        "video/mp2t" -> "video/mp2t"
        "audio/mpeg", "audio/mp3" -> "audio/mpeg"
        "audio/aac" -> "audio/aac"
        "audio/mp4" -> "audio/mp4"
        "audio/ogg", "application/ogg" -> "audio/ogg"
        "audio/wav", "audio/wave", "audio/x-wav" -> "audio/wav"
        else -> null
    }

    /**
     * Prefer a recognized upstream MIME type, but do not let generic values such
     * as application/octet-stream override a known URL/filename type. Cast's
     * default receiver is sensitive to the manifest/media MIME it receives.
     */
    private fun responseContentType(upstream: okhttp3.Response, target: String): String {
        val isRootMediaResource = target == sourceUrl
        val rawContentType = upstream.header("Content-Type")?.substringBefore(';')?.trim()
        return castSelectResponseContentType(
            isRootMediaResource = isRootMediaResource,
            upstreamRecognizedType = normalizeCastMimeType(rawContentType),
            // This probe follows redirects and sniffs the actual bytes. Prefer it over
            // the source URL extension, which may describe only the pre-redirect URL.
            resolvedRootType = if (isRootMediaResource) resolvedContentType else null,
            urlType = castContentTypeForUrl(target),
            upstreamRawType = rawContentType,
            fallbackRootType = if (isRootMediaResource) fallbackContentType else null,
        )
    }

    private fun proxyRequest(session: IHTTPSession, target: String, forceWebVtt: Boolean = false): Response {
        val isHead = session.method == Method.HEAD
        if (!isHead && session.method != Method.GET) {
            return response(Response.Status.METHOD_NOT_ALLOWED, "Only GET and HEAD are supported")
        }

        val builder = Request.Builder().url(target)
            .header("Accept-Encoding", "identity")
        sourceHeaders.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank() &&
                !name.equals("Host", true) &&
                !name.equals("Range", true) &&
                !name.equals("Connection", true) &&
                !name.equals("Accept-Encoding", true)
            ) builder.header(name, value)
        }
        session.headers["range"]?.let { builder.header("Range", it) }
        session.headers["if-range"]?.let { builder.header("If-Range", it) }
        session.headers["if-none-match"]?.let { builder.header("If-None-Match", it) }
        session.headers["if-modified-since"]?.let { builder.header("If-Modified-Since", it) }
        val userAgent = session.headers["user-agent"]
        if (userAgent != null && sourceHeaders.keys.none { it.equals("User-Agent", true) }) {
            builder.header("User-Agent", userAgent)
        }
        builder.method(if (isHead) "HEAD" else "GET", null)

        val upstream = try {
            client.newCall(builder.build()).execute()
        } catch (error: Exception) {
            Log.w(TAG, "Upstream request failed: ${error.javaClass.simpleName}")
            return response(Response.Status.INTERNAL_ERROR, "Upstream request failed")
        }

        val body = upstream.body
        Log.i(TAG, "Cast relay request: method=${session.method} status=${upstream.code} contentType=${upstream.header("Content-Type") ?: "missing"} range=${session.headers["range"] != null}")
        val status = Response.Status.lookup(upstream.code) ?: Response.Status.INTERNAL_ERROR
        if (body == null || isHead) {
            // OkHttp deliberately exposes no response body for HEAD requests. The
            // entity length is still present in the upstream headers; using
            // body.contentLength() here incorrectly reports zero to Cast receivers.
            val upstreamLength = castResponseEntityLength(
                bodyLength = body?.contentLength(),
                contentLengthHeader = upstream.header("Content-Length"),
            )
            body?.close()
            val mimeType = if (forceWebVtt) "text/vtt; charset=utf-8" else responseContentType(upstream, target)
            val result = if (isHead && forceWebVtt) {
                newFixedLengthResponse(status, mimeType, "")
            } else if (isHead && upstreamLength >= 0L) {
                newFixedLengthResponse(
                    status,
                    mimeType,
                    java.io.ByteArrayInputStream(byteArrayOf()),
                    upstreamLength,
                )
            } else {
                newFixedLengthResponse(status, mimeType, "")
            }
            copyResponseHeaders(upstream, result)
            upstream.close()
            return result
        }

        if (forceWebVtt && upstream.isSuccessful) {
            val subtitleText = try { body.string() } catch (_: Exception) {
                upstream.close()
                return response(Response.Status.INTERNAL_ERROR, "Could not read subtitle")
            }
            val normalized = subtitleText.removePrefix("\uFEFF")
                .replace(Regex("""(\d{2}:\d{2}:\d{2}),(\d{3})"""), "$1.$2")
            val webVtt = if (normalized.trimStart().startsWith("WEBVTT", true)) {
                normalized
            } else {
                "WEBVTT\n\n$normalized"
            }
            val result = newFixedLengthResponse(status, "text/vtt; charset=utf-8", webVtt)
            copyResponseHeaders(upstream, result, includeLength = false)
            upstream.close()
            return result
        }

        val contentType = responseContentType(upstream, target)
        val isPlaylist = contentType.contains("mpegurl", true) ||
            target.substringBefore('?').endsWith(".m3u8", true)
        val isDashManifest = contentType.contains("dash+xml", true) ||
            target.substringBefore('?').endsWith(".mpd", true)
        if ((isPlaylist || isDashManifest) && upstream.isSuccessful) {
            val text = try { body.string() } catch (_: Exception) {
                upstream.close()
                return response(Response.Status.INTERNAL_ERROR, "Could not read media manifest")
            }
            val rewritten = if (isDashManifest) {
                rewriteDashManifest(text, target)
            } else {
                rewritePlaylist(text, target)
            }
            val manifestType = if (isDashManifest) "application/dash+xml" else "application/x-mpegurl"
            val result = newFixedLengthResponse(status, manifestType, rewritten)
            copyResponseHeaders(upstream, result, includeLength = false)
            upstream.close()
            return result
        }

        // Keep the upstream response alive while NanoHTTPD streams the body, then
        // release the OkHttp connection as soon as the receiver closes its request.
        val stream = object : java.io.FilterInputStream(body.byteStream()) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    upstream.close()
                }
            }
        }
        val result = if (body.contentLength() >= 0L) {
            newFixedLengthResponse(status, contentType, stream, body.contentLength())
        } else {
            newChunkedResponse(status, contentType, stream)
        }
        copyResponseHeaders(upstream, result)
        return result
    }


    /**
     * Gives the selected audio/text language first priority in DASH manifests.
     * This keeps the receiver on the same language without requiring a custom Cast receiver.
     */
    private fun prioritizeDashLanguage(
        manifest: String,
        requestedLanguage: String?,
        contentType: String,
    ): String {
        val requested = requestedLanguage?.trim()?.takeIf { it.isNotBlank() } ?: return manifest
        val adaptationSetTag = Regex("""<AdaptationSet\b[^>]*>""", RegexOption.IGNORE_CASE)
        val tags = adaptationSetTag.findAll(manifest).map { it.value }.toList()
        fun isRequestedType(tag: String): Boolean = when (contentType) {
            "audio" -> tag.contains("""contentType="audio"""", true) ||
                tag.contains("""mimeType="audio/""", true)
            else -> tag.contains("""contentType="text"""", true) ||
                tag.contains("""mimeType="text/""", true) ||
                tag.contains("application/ttml", true) ||
                tag.contains("stpp", true) ||
                tag.contains("wvtt", true)
        }
        fun languageOf(tag: String): String? =
            Regex("""(?:xml:)?lang="([^"]+)"""", RegexOption.IGNORE_CASE)
                .find(tag)?.groupValues?.get(1)
        fun matches(candidate: String?): Boolean =
            !candidate.isNullOrBlank() && (
                candidate.equals(requested, true) ||
                    candidate.substringBefore('-').equals(requested.substringBefore('-'), true)
                )
        val targetTags = tags.filter(::isRequestedType)
        val matchingTags = targetTags.filter { matches(languageOf(it)) }.toSet()
        if (matchingTags.isEmpty()) return manifest
        val priorityAttribute = Regex("""\bselectionPriority=(?:"[^"]*"|[^>\s]*)""", RegexOption.IGNORE_CASE)
        return adaptationSetTag.replace(manifest) { match ->
            if (!isRequestedType(match.value)) {
                match.value
            } else {
                val priority = if (match.value in matchingTags) "100" else "0"
                if (priorityAttribute.containsMatchIn(match.value)) {
                    priorityAttribute.replace(match.value) { "selectionPriority=$priority" }
                } else if (match.value.endsWith("/>")) {
                    match.value.dropLast(2) + """ selectionPriority="$priority"/>"""
                } else {
                    match.value.dropLast(1) + """ selectionPriority="$priority">"""
                }
            }
        }
    }

    private fun rewriteDashManifest(manifest: String, manifestUrl: String): String {
        val languageAdjustedManifest = prioritizeDashLanguage(
            prioritizeDashLanguage(manifest, preferredAudioLanguage, "audio"),
            preferredSubtitleLanguage,
            "text",
        )
        fun xmlUnescape(value: String): String = value
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")

        val baseElement = Regex(
            """<BaseURL(?:\s+[^>]*)?>(.*?)</BaseURL>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        val baseMatch = baseElement.find(languageAdjustedManifest)
        val resolvedBase = if (baseMatch != null) {
            runCatching {
                resolveSourceUri(manifestUrl, xmlUnescape(baseMatch.groupValues[1].trim()))
            }.getOrDefault(resolveSourceUri(manifestUrl, "."))
        } else {
            resolveSourceUri(manifestUrl, ".")
        }
        val proxyBase = "/$accessKey/d/${encode(resolvedBase)}/"
        val rewrittenBase = if (baseMatch != null) {
            baseElement.replace(languageAdjustedManifest) { match ->
                val rawBase = xmlUnescape(match.groupValues[1].trim())
                val absoluteBase = runCatching {
                    val parsed = URI(rawBase)
                    if (parsed.isAbsolute) rawBase else resolveSourceUri(resolvedBase, rawBase)
                }.getOrDefault(resolvedBase)
                val opening = match.value.substringBefore('>') + ">"
                val closing = match.value.substringAfterLast("</")
                opening + "/$accessKey/d/${encode(absoluteBase)}/" + "</" + closing
            }
        } else {
            val rootTag = Regex(
                """<((?:[A-Za-z_][\w.-]*:)?MPD\b[^>]*)>""",
                RegexOption.IGNORE_CASE,
            ).find(languageAdjustedManifest)
            if (rootTag == null) languageAdjustedManifest else {
                languageAdjustedManifest.replaceRange(
                    rootTag.range,
                    "<${rootTag.groupValues[1]}><BaseURL>$proxyBase</BaseURL>",
                )
            }
        }

        // Absolute segment URLs do not inherit BaseURL. Route them through the same
        // directory endpoint while leaving DASH $Number$/$Time$ template tokens intact.
        val absoluteResourceAttribute = Regex(
            """((?:media|initialization|sourceURL|href)\s*=\s*")((?:https?://)[^"]+)(")""",
            RegexOption.IGNORE_CASE,
        )
        return absoluteResourceAttribute.replace(rewrittenBase) { match ->
            val value = match.groupValues[2]
            val resource = runCatching { URI(value) }.getOrNull()
            if (resource == null || resource.rawPath.isNullOrBlank()) {
                match.value
            } else {
                val directory = runCatching {
                    resource.resolve(".").toString()
                }.getOrDefault(value.substringBeforeLast('/') + "/")
                val filename = resource.rawPath.substringAfterLast('/')
                val query = resource.rawQuery?.let { "?$it" }.orEmpty()
                val relay = "/$accessKey/d/${encode(directory)}/$filename$query"
                match.groupValues[1] + relay + match.groupValues[3]
            }
        }
    }

    private fun rewritePlaylist(playlist: String, baseUrl: String): String {
        fun relay(uri: String): String {
            if (uri.isBlank() || uri.startsWith("data:", true)) return uri
            val absolute = try { resolveSourceUri(baseUrl, uri) } catch (_: Exception) { uri }
            return "/$accessKey?u=${encode(absolute)}"
        }

        fun isAudioRendition(line: String): Boolean =
            line.startsWith("#EXT-X-MEDIA:", true) && line.contains("TYPE=AUDIO", true)

        fun isSubtitleRendition(line: String): Boolean =
            line.startsWith("#EXT-X-MEDIA:", true) && line.contains("TYPE=SUBTITLES", true)

        fun languageOf(line: String): String? =
            Regex("""LANGUAGE="?([^",]+)"?""", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.get(1)?.trim()

        fun matchesLanguage(candidate: String?, requested: String?): Boolean {
            if (candidate.isNullOrBlank() || requested.isNullOrBlank()) return false
            return candidate.equals(requested, true) ||
                candidate.substringBefore('-').equals(requested.substringBefore('-'), true)
        }

        val lines = playlist.lineSequence().toList()
        fun groupId(line: String): String =
            Regex("""GROUP-ID="([^"]+)"""", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.get(1).orEmpty()

        // HLS permits at most one DEFAULT=YES rendition per group. Several entries
        // can share a language (for example stereo and 5.1), so choose one per group
        // instead of marking every same-language entry as the default.
        fun selectedRenditions(
            isRendition: (String) -> Boolean,
            requestedLanguage: String?,
        ): Map<String, String> {
            if (requestedLanguage.isNullOrBlank()) return emptyMap()
            return lines.filter(isRendition)
                .groupBy(::groupId)
                .mapNotNull { (group, renditions) ->
                    renditions.firstOrNull { line ->
                        matchesLanguage(languageOf(line), requestedLanguage)
                    }?.let { group to it }
                }
                .toMap()
        }

        val selectedAudioByGroup = selectedRenditions(
            ::isAudioRendition,
            preferredAudioLanguage?.trim()?.takeIf { it.isNotBlank() },
        )
        val selectedSubtitleByGroup = selectedRenditions(
            ::isSubtitleRendition,
            preferredSubtitleLanguage?.trim()?.takeIf { it.isNotBlank() },
        )
        val uriAttribute = Regex("""URI="([^"]+)"""")

        fun setAttribute(line: String, name: String, value: String): String {
            val attribute = Regex("""\b$name=(?:"[^"]*"|[^,]*)""", RegexOption.IGNORE_CASE)
            return if (attribute.containsMatchIn(line)) {
                attribute.replace(line) { "$name=$value" }
            } else {
                "$line,$name=$value"
            }
        }

        return lines.joinToString("\n") { original ->
            var line = original
            if (isAudioRendition(line)) {
                selectedAudioByGroup[groupId(line)]?.let { selectedLine ->
                    val selected = line == selectedLine
                    line = setAttribute(line, "DEFAULT", if (selected) "YES" else "NO")
                    line = setAttribute(line, "AUTOSELECT", if (selected) "YES" else "NO")
                }
            }
            if (isSubtitleRendition(line)) {
                selectedSubtitleByGroup[groupId(line)]?.let { selectedLine ->
                    val selected = line == selectedLine
                    line = setAttribute(line, "DEFAULT", if (selected) "YES" else "NO")
                    line = setAttribute(line, "AUTOSELECT", if (selected) "YES" else "NO")
                }
            }
            if (line.startsWith("#")) {
                uriAttribute.replace(line) { match -> """URI="${relay(match.groupValues[1])}"""" }
            } else if (line.isBlank()) {
                line
            } else {
                relay(line.trim())
            }
        }
    }

    private fun copyResponseHeaders(
        upstream: okhttp3.Response,
        response: Response,
        includeLength: Boolean = true,
    ) {
        listOf("Content-Range", "Accept-Ranges", "ETag", "Last-Modified", "Cache-Control").forEach { name ->
            upstream.header(name)?.let { response.addHeader(name, it) }
        }
        responseHeaders.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank() &&
                !name.equals("Content-Length", true) &&
                !name.equals("Content-Range", true) &&
                !name.equals("Content-Type", true) &&
                !name.equals("Content-Encoding", true) &&
                !name.equals("Transfer-Encoding", true) &&
                !name.equals("Connection", true)
            ) response.addHeader(name, value)
        }
        response.addHeader("Access-Control-Allow-Origin", "*")
        response.addHeader("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
        response.addHeader("Access-Control-Allow-Headers", "Range, Accept, Accept-Encoding, Origin, Content-Type")
        response.addHeader("Access-Control-Expose-Headers", "Content-Length, Content-Range, Accept-Ranges")
        response.addHeader("Connection", "close")
    }

    private fun response(status: Response.IStatus, text: String): Response =
        newFixedLengthResponse(status, "text/plain; charset=utf-8", text).apply {
            addHeader("Access-Control-Allow-Origin", "*")
            addHeader("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
            addHeader("Access-Control-Allow-Headers", "Range, Accept, Accept-Encoding, Origin, Content-Type")
        }

    private fun receiverReachableAddress(receiverAddress: InetAddress?): String? {
        // A phone can expose more than one LAN interface (Wi-Fi, hotspot, Wi-Fi Direct).
        // Prefer the sender address on the same subnet as the selected Cast receiver;
        // choosing an unrelated interface produces a valid-looking URL the TV cannot reach.
        val receiverIpv4 = receiverAddress as? Inet4Address
        if (receiverIpv4 != null) {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!runCatching { networkInterface.isUp && !networkInterface.isLoopback }.getOrDefault(false)) continue
                if (networkInterface.name.startsWith("rmnet", true) ||
                    networkInterface.name.startsWith("tun", true) ||
                    networkInterface.name.startsWith("lo", true)
                ) continue
                val matchingAddress = networkInterface.interfaceAddresses.firstNotNullOfOrNull { item ->
                    val local = item.address as? Inet4Address ?: return@firstNotNullOfOrNull null
                    if (!local.isSiteLocalAddress || local.isLoopbackAddress || local.isLinkLocalAddress) return@firstNotNullOfOrNull null
                    if (isSameIpv4Subnet(local, receiverIpv4, item.networkPrefixLength.toInt())) local else null
                }
                if (matchingAddress != null) return matchingAddress.hostAddress
            }
        }

        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val activeInterface = connectivity?.activeNetwork?.let { connectivity.getLinkProperties(it)?.interfaceName }
        if (activeInterface != null &&
            !activeInterface.startsWith("tun", true) &&
            !activeInterface.startsWith("rmnet", true) &&
            !activeInterface.startsWith("lo", true)
        ) {
            val address = runCatching {
                NetworkInterface.getByName(activeInterface)?.interfaceAddresses
                    ?.mapNotNull { it.address as? Inet4Address }
                    ?.firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress && !it.isLinkLocalAddress }
            }.getOrNull()
            if (address != null) return address.hostAddress
        }

        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        val candidates = mutableListOf<Pair<Int, String>>()
        while (interfaces.hasMoreElements()) {
            val networkInterface = interfaces.nextElement()
            if (!runCatching { networkInterface.isUp && !networkInterface.isLoopback }.getOrDefault(false)) continue
            if (networkInterface.name.startsWith("rmnet", true) ||
                networkInterface.name.startsWith("tun", true) ||
                networkInterface.name.startsWith("lo", true)
            ) continue
            networkInterface.interfaceAddresses.forEach { item ->
                val address = item.address as? Inet4Address ?: return@forEach
                if (!address.isSiteLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress) return@forEach
                val priority = when {
                    networkInterface.name.startsWith("wlan", true) -> 0
                    networkInterface.name.startsWith("ap", true) -> 1
                    networkInterface.name.startsWith("p2p", true) -> 2
                    else -> 3
                }
                candidates += priority to (address.hostAddress ?: return@forEach)
            }
        }
        return candidates.minByOrNull { it.first }?.second
    }

    private fun isSameIpv4Subnet(local: Inet4Address, remote: Inet4Address, prefixLength: Int): Boolean {
        val prefix = prefixLength.coerceIn(0, 32)
        val localBytes = local.address
        val remoteBytes = remote.address
        for (index in 0 until 4) {
            val bits = (prefix - index * 8).coerceIn(0, 8)
            val mask = if (bits == 0) 0 else (0xFF shl (8 - bits)) and 0xFF
            if ((localBytes[index].toInt() and 0xFF and mask) !=
                (remoteBytes[index].toInt() and 0xFF and mask)
            ) return false
        }
        return true
    }

    override fun stop() {
        closed = true
        super.stop()
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }

    companion object {
        private const val TAG = "CastStreamProxy"

        private fun availablePort(): Int = ServerSocket(0).use { it.localPort }

        private fun encode(value: String): String =
            Base64.encodeToString(value.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

        private fun decode(value: String): String? = runCatching {
            String(Base64.decode(value, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
        }.getOrNull()
    }
}
