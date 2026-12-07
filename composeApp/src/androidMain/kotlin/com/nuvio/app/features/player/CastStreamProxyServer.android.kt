package com.nuvio.app.features.player

import android.content.Context
import android.net.ConnectivityManager
import android.util.Base64
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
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

    fun startForReceiver(): String {
        start(SOCKET_READ_TIMEOUT, false)
        if (resolvedContentType == null) {
            resolvedContentType = probeContentType()
        }
        val ip = receiverReachableAddress()
            ?: run {
                stop()
                throw IllegalStateException("The phone has no reachable Wi-Fi/LAN address")
            }
        return "http://$ip:$listeningPort/$accessKey?u=${encode(sourceUrl)}"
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
        return proxyRequest(session, target)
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
                    normalizeCastMimeType(response.header("Content-Type"))
                        ?: response.header("Content-Disposition")
                            ?.let(::mimeTypeFromContentDisposition)
                        ?: if (method == "GET") sniffCastMimeType(response.body?.byteStream()) else null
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

        return when {
            ascii(0, "#EXTM3U") -> "application/x-mpegURL"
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
        "application/x-mpegurl", "application/vnd.apple.mpegurl" -> "application/x-mpegURL"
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
        return normalizeCastMimeType(upstream.header("Content-Type"))
            ?: castContentTypeForUrl(target)
            ?: (if (isRootMediaResource) resolvedContentType else null)
            ?: upstream.header("Content-Type")?.substringBefore(';')?.trim()
            ?: (if (isRootMediaResource) fallbackContentType else "application/octet-stream")
    }

    private fun proxyRequest(session: IHTTPSession, target: String): Response {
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
            val mimeType = responseContentType(upstream, target)
            val result = if (isHead && upstreamLength >= 0L) {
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
            val manifestType = if (isDashManifest) "application/dash+xml" else "application/x-mpegURL"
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

    private fun rewriteDashManifest(manifest: String, manifestUrl: String): String {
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
        val baseMatch = baseElement.find(manifest)
        val resolvedBase = if (baseMatch != null) {
            runCatching {
                resolveSourceUri(manifestUrl, xmlUnescape(baseMatch.groupValues[1].trim()))
            }.getOrDefault(resolveSourceUri(manifestUrl, "."))
        } else {
            resolveSourceUri(manifestUrl, ".")
        }
        val proxyBase = "/$accessKey/d/${encode(resolvedBase)}/"
        val rewrittenBase = if (baseMatch != null) {
            baseElement.replace(manifest) { match ->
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
            ).find(manifest)
            if (rootTag == null) manifest else {
                manifest.replaceRange(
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

        val uriAttribute = Regex("""URI="([^"]+)"""")
        return playlist.lineSequence().joinToString("\n") { line ->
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
        response.addHeader("Access-Control-Allow-Headers", "Range, Accept, Origin, Content-Type")
        response.addHeader("Access-Control-Expose-Headers", "Content-Length, Content-Range, Accept-Ranges")
        response.addHeader("Connection", "close")
    }

    private fun response(status: Response.IStatus, text: String): Response =
        newFixedLengthResponse(status, "text/plain; charset=utf-8", text).apply {
            addHeader("Access-Control-Allow-Origin", "*")
            addHeader("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
            addHeader("Access-Control-Allow-Headers", "Range, Accept, Origin, Content-Type")
        }

    private fun receiverReachableAddress(): String? {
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
