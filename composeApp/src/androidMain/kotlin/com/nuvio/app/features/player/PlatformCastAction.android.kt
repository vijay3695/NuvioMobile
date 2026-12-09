package com.nuvio.app.features.player

import android.util.Log
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
actual fun PlatformCastAction(modifier: Modifier) {
    val context = LocalContext.current
    val castContext = remember(context.applicationContext) {
        runCatching { CastContext.getSharedInstance(context.applicationContext) }.getOrNull()
    }

    AndroidView(
        modifier = modifier,
        factory = { viewContext -> MediaRouteButtonCompat.create(viewContext, castContext) },
        update = { button ->
            if (castContext == null) button.isEnabled = false
        },
    )
}

@Composable
actual fun PlatformCastSessionEffect(
    url: String,
    title: String,
    positionMs: Long,
    headers: Map<String, String>,
    responseHeaders: Map<String, String>,
    filenameHint: String?,
    canCast: Boolean,
    wasPlaying: Boolean,
    selectedAudioLanguage: String?,
    selectedSubtitleUrl: String?,
    selectedSubtitleLanguage: String?,
    selectedSubtitleLabel: String?,
    onPauseLocal: () -> Unit,
    onRestoreLocal: (positionMs: Long, resumePlayback: Boolean) -> Unit,
    onRemotePlaybackSnapshot: (PlayerPlaybackSnapshot) -> Unit,
    onUnsupported: () -> Unit,
) {
    val context = LocalContext.current
    val current = rememberUpdatedState(
        CastRequest(url, title, positionMs, headers, responseHeaders, filenameHint, canCast, wasPlaying, selectedAudioLanguage, selectedSubtitleUrl, selectedSubtitleLanguage, selectedSubtitleLabel, onPauseLocal, onRestoreLocal, onRemotePlaybackSnapshot, onUnsupported),
    )
    val castContext = remember(context.applicationContext) {
        runCatching { CastContext.getSharedInstance(context.applicationContext) }.getOrNull()
    }

    DisposableEffect(castContext) {
        if (castContext == null) return@DisposableEffect onDispose {}

        val castScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var remoteClient: RemoteMediaClient? = null
        var remoteStatusCallback: RemoteMediaClient.Callback? = null
        var handledSession: CastSession? = null
        var streamProxy: CastStreamProxyServer? = null
        var localPlaybackWasPaused = false
        var localPlaybackShouldResume = false
        var localStartPositionMs = 0L
        // Keep the last receiver-reported position: Cast can briefly return -1 while
        // disconnecting, and falling back to the original phone position would rewind.
        var latestRemotePositionMs = 0L
        var remoteLoadSucceeded = false
        var restoreLocal: ((Long, Boolean) -> Unit)? = null
        var remoteProgressJob: Job? = null

        fun publishRemoteSnapshot(client: RemoteMediaClient?) {
            val remote = client ?: return
            val state = remote.playerState
            val duration = remote.streamDuration.takeIf { it > 0L } ?: 0L
            val isEnded = state == MediaStatus.PLAYER_STATE_IDLE &&
                remote.idleReason == MediaStatus.IDLE_REASON_FINISHED
            val position = duration.takeIf { isEnded && it > 0L }
                ?: remote.approximateStreamPosition.takeIf { it >= 0L }
                ?: return
            latestRemotePositionMs = position
            current.value.onRemotePlaybackSnapshot(
                PlayerPlaybackSnapshot(
                    isLoading = state == MediaStatus.PLAYER_STATE_BUFFERING,
                    isPlaying = state == MediaStatus.PLAYER_STATE_PLAYING,
                    isEnded = isEnded,
                    durationMs = duration,
                    positionMs = position,
                ),
            )
        }

        fun startRemoteProgressPolling(session: CastSession, client: RemoteMediaClient) {
            remoteProgressJob?.cancel()
            remoteProgressJob = castScope.launch {
                while (session.isConnected && castContext.sessionManager.currentCastSession === session) {
                    publishRemoteSnapshot(client)
                    delay(2_000L)
                }
            }
        }

        fun restoreLocalPlayback() {
            publishRemoteSnapshot(remoteClient)
            remoteProgressJob?.cancel()
            remoteProgressJob = null
            handledSession = null
            streamProxy?.stop()
            streamProxy = null
            remoteStatusCallback?.let { callback -> remoteClient?.unregisterCallback(callback) }
            remoteStatusCallback = null
            if (!localPlaybackWasPaused) return
            val remotePosition = if (remoteLoadSucceeded) {
                castRestorePositionMs(
                    remotePositionMs = remoteClient?.approximateStreamPosition,
                    lastKnownPositionMs = latestRemotePositionMs,
                    initialPositionMs = localStartPositionMs,
                    endedPositionMs = remoteClient?.takeIf {
                        it.playerState == MediaStatus.PLAYER_STATE_IDLE &&
                            it.idleReason == MediaStatus.IDLE_REASON_FINISHED
                    }?.streamDuration,
                )
            } else {
                localStartPositionMs
            }
            restoreLocal?.invoke(remotePosition, localPlaybackShouldResume)
            localPlaybackWasPaused = false
            localPlaybackShouldResume = false
            restoreLocal = null
            remoteClient = null
        }

        val listener = object : SessionManagerListener<CastSession> {
            override fun onSessionStarted(session: CastSession, sessionId: String) {
                if (handledSession === session) return
                handledSession = session
                remoteLoadSucceeded = false
                remoteProgressJob?.cancel()
                remoteProgressJob = null
                val request = current.value
                val guessedContentType = castContentTypeForUrl(request.url, request.filenameHint)
                if (!request.canCast) {
                    Log.e(TAG, "Cast preflight rejected request: canCast=false; source identifiers redacted")
                    request.onUnsupported()
                    castContext.sessionManager.endCurrentSession(true)
                    return
                }

                val client = session.remoteMediaClient
                if (client == null) {
                    Log.e(TAG, "Cast setup failed: connected session has no RemoteMediaClient")
                    request.onUnsupported()
                    castContext.sessionManager.endCurrentSession(true)
                    return
                }

                val proxy = try {
                    CastStreamProxyServer(
                        context = context.applicationContext,
                        sourceUrl = request.url,
                        sourceHeaders = request.headers,
                        responseHeaders = request.responseHeaders,
                        fallbackContentType = guessedContentType ?: "application/octet-stream",
                        preferredAudioLanguage = request.selectedAudioLanguage,
                        preferredSubtitleLanguage = request.selectedSubtitleLanguage
                            .takeIf { request.selectedSubtitleUrl.isNullOrBlank() },
                    ).also { streamProxy = it }
                } catch (error: Exception) {
                    Log.e(TAG, "Cast proxy construction failed: ${error.javaClass.simpleName}: ${error.message}")
                    request.onUnsupported()
                    castContext.sessionManager.endCurrentSession(true)
                    return
                }

                val receiverAddress = runCatching { session.castDevice?.inetAddress }.getOrNull()
                castScope.launch {
                    val receiverUrl = try {
                        withContext(Dispatchers.IO) { proxy.startForReceiver(receiverAddress) }
                    } catch (error: Exception) {
                        Log.e(TAG, "Cast proxy startup failed: ${error.javaClass.simpleName}: ${error.message}; receiver=${receiverAddress?.hostAddress ?: "unknown"}")
                        proxy.stop()
                        if (streamProxy === proxy) streamProxy = null
                        if (castContext.sessionManager.currentCastSession === session) {
                            request.onUnsupported()
                            castContext.sessionManager.endCurrentSession(true)
                        }
                        return@launch
                    }

                    if (castContext.sessionManager.currentCastSession !== session || !session.isConnected) {
                        proxy.stop()
                        if (streamProxy === proxy) streamProxy = null
                        return@launch
                    }

                    val contentType = proxy.resolvedContentType
                    Log.i(TAG, "Cast proxy ready; receiver=${receiverAddress?.hostAddress ?: "unknown"}; mime=${contentType ?: "unresolved"}")
                    if (contentType == null) {
                        Log.e(TAG, "Cast rejected before LOAD: proxy could not resolve a receiver-compatible MIME type")
                        proxy.stop()
                        if (streamProxy === proxy) streamProxy = null
                        request.onUnsupported()
                        castContext.sessionManager.endCurrentSession(true)
                        return@launch
                    }

                    remoteClient = client
                    localPlaybackShouldResume = request.wasPlaying
                    localStartPositionMs = request.positionMs.coerceAtLeast(0L)
                    latestRemotePositionMs = localStartPositionMs
                    remoteLoadSucceeded = false
                    restoreLocal = request.onRestoreLocal
                    localPlaybackWasPaused = true
                    request.onPauseLocal()

                    val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
                        putString(MediaMetadata.KEY_TITLE, request.title)
                    }
                    val subtitleTrack = request.selectedSubtitleUrl
                        ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                        ?.let { subtitleUrl ->
                            val subtitleMimeType = castSubtitleContentTypeForUrl(subtitleUrl)
                            if (subtitleMimeType == null) null else {
                                val subtitleReceiverUrl = proxy.receiverUrlFor(
                                    subtitleUrl,
                                    forceWebVtt = castSubtitleNeedsWebVttConversion(subtitleUrl),
                                )
                                MediaTrack.Builder(CAST_SUBTITLE_TRACK_ID, MediaTrack.TYPE_TEXT)
                                    .setName(request.selectedSubtitleLabel?.takeIf { it.isNotBlank() }
                                        ?: request.selectedSubtitleLanguage?.takeIf { it.isNotBlank() }
                                        ?: "Subtitles")
                                    .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                                    .setContentId(subtitleReceiverUrl)
                                    .setContentType(subtitleMimeType)
                                    .setLanguage(request.selectedSubtitleLanguage?.takeIf { it.isNotBlank() } ?: "und")
                                    .build()
                            }
                        }
                    val mediaTracks = subtitleTrack?.let(::listOf).orEmpty()
                    val media = MediaInfo.Builder(receiverUrl)
                        .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                        .setContentType(contentType)
                        .setMetadata(metadata)
                        .setMediaTracks(mediaTracks)
                        .build()

                    var remoteFailureHandled = false
                    var selectedTracksApplied = false
                    fun applySelectedTracks() {
                        if (selectedTracksApplied) return
                        val availableTracks = client.mediaInfo?.mediaTracks.orEmpty()
                        val requestedAudioLanguage = request.selectedAudioLanguage
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                        val audioTrack = requestedAudioLanguage?.let { requested ->
                            availableTracks.firstOrNull { track ->
                                val trackLanguage = track.language
                                track.type == MediaTrack.TYPE_AUDIO &&
                                    !trackLanguage.isNullOrBlank() &&
                                    (trackLanguage.equals(requested, true) ||
                                        trackLanguage.substringBefore('-').equals(requested.substringBefore('-'), true))
                            }
                        }
                        val activeTrackIds = buildList {
                            audioTrack?.let { add(it.id) }
                            subtitleTrack?.let { add(it.id) }
                        }.distinct().toLongArray()
                        if (activeTrackIds.isEmpty()) {
                            if (requestedAudioLanguage != null) {
                                Log.i(TAG, "Cast receiver has not exposed a matching audio track yet; requested language=$requestedAudioLanguage")
                            }
                            return
                        }
                        client.setActiveMediaTracks(activeTrackIds).setResultCallback { trackResult ->
                            if (trackResult.status.isSuccess) {
                                selectedTracksApplied = true
                                Log.i(TAG, "Cast selected tracks activated: audio=${audioTrack?.language ?: "receiver default"}; subtitles=${subtitleTrack != null}")
                            } else {
                                Log.w(TAG, "Cast selected tracks could not be activated: ${trackResult.status}")
                            }
                        }
                    }
                    fun handleRemoteFailure(details: String) {
                        if (remoteFailureHandled) return
                        remoteFailureHandled = true
                        Log.e(TAG, "Cast LOAD failed: $details; mime=$contentType; receiver=${receiverAddress?.hostAddress ?: "unknown"}")
                        request.onUnsupported()
                        castContext.sessionManager.endCurrentSession(true)
                    }
                    val statusCallback = object : RemoteMediaClient.Callback() {
                        override fun onMediaError(mediaError: MediaError) {
                            handleRemoteFailure("MediaError=$mediaError; playerState=${client.playerState}; idleReason=${client.idleReason}; mediaType=${client.mediaInfo?.contentType}")
                        }

                        override fun onStatusUpdated() {
                            if (remoteLoadSucceeded) {
                                publishRemoteSnapshot(client)
                                applySelectedTracks()
                            }
                            if (remoteLoadSucceeded &&
                                client.playerState == MediaStatus.PLAYER_STATE_IDLE &&
                                client.idleReason == MediaStatus.IDLE_REASON_ERROR
                            ) {
                                handleRemoteFailure("receiver entered IDLE with ERROR reason")
                            }
                        }
                    }
                    client.registerCallback(statusCallback)
                    remoteStatusCallback = statusCallback

                    client.load(
                        MediaLoadRequestData.Builder()
                            .setMediaInfo(media)
                            .setAutoplay(request.wasPlaying)
                            .setCurrentTime(request.positionMs.coerceAtLeast(0L))
                            .build(),
                    ).setResultCallback { result ->
                        remoteLoadSucceeded = result.status.isSuccess
                        if (!result.status.isSuccess) {
                            handleRemoteFailure("MediaLoadResult=${result.status}; statusCode=${result.status.statusCode}; statusMessage=${result.status.statusMessage}")
                        } else {
                            publishRemoteSnapshot(client)
                            startRemoteProgressPolling(session, client)
                            applySelectedTracks()
                        }
                        if (result.status.isSuccess && (
                            client.playerState == MediaStatus.PLAYER_STATE_IDLE &&
                            client.idleReason == MediaStatus.IDLE_REASON_ERROR
                        )) {
                            handleRemoteFailure("receiver reported an immediate media error")
                        }
                    }
                }
            }

            override fun onSessionEnding(session: CastSession) = restoreLocalPlayback()
            override fun onSessionEnded(session: CastSession, error: Int) = restoreLocalPlayback()
            override fun onSessionStarting(session: CastSession) = Unit
            override fun onSessionStartFailed(session: CastSession, error: Int) = restoreLocalPlayback()
            override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
            override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
                if (localPlaybackWasPaused) return
                val request = current.value
                remoteClient = session.remoteMediaClient
                localPlaybackShouldResume = request.wasPlaying
                localStartPositionMs = request.positionMs.coerceAtLeast(0L)
                latestRemotePositionMs = localStartPositionMs
                remoteLoadSucceeded = remoteClient?.mediaInfo != null
                restoreLocal = request.onRestoreLocal
                localPlaybackWasPaused = true
                remoteClient?.let {
                    publishRemoteSnapshot(it)
                    startRemoteProgressPolling(session, it)
                }
                request.onPauseLocal()
            }
            override fun onSessionResumeFailed(session: CastSession, error: Int) = restoreLocalPlayback()
            override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
        }

        castContext.sessionManager.addSessionManagerListener(listener, CastSession::class.java)
        // The route can be selected before the P2P engine has produced its local
        // HTTP URL. When that URL becomes available, attach to an already-active
        // Cast session instead of waiting for a second session-start event.
        castContext.sessionManager.currentCastSession
            ?.takeIf { it.isConnected }
            ?.let { listener.onSessionStarted(it, "") }
        onDispose {
            castContext.sessionManager.removeSessionManagerListener(listener, CastSession::class.java)
            castScope.cancel()
            restoreLocalPlayback()
        }
    }
}

private const val TAG = "NuvioCast"
private const val CAST_SUBTITLE_TRACK_ID = 900_001L

private data class CastRequest(
    val url: String,
    val title: String,
    val positionMs: Long,
    val headers: Map<String, String>,
    val responseHeaders: Map<String, String>,
    val filenameHint: String?,
    val canCast: Boolean,
    val wasPlaying: Boolean,
    val selectedAudioLanguage: String?,
    val selectedSubtitleUrl: String?,
    val selectedSubtitleLanguage: String?,
    val selectedSubtitleLabel: String?,
    val onPauseLocal: () -> Unit,
    val onRestoreLocal: (Long, Boolean) -> Unit,
    val onRemotePlaybackSnapshot: (PlayerPlaybackSnapshot) -> Unit,
    val onUnsupported: () -> Unit,
)

private object MediaRouteButtonCompat {
    fun create(
        context: android.content.Context,
        castContext: CastContext?,
    ): androidx.mediarouter.app.MediaRouteButton =
        androidx.mediarouter.app.MediaRouteButton(context).apply {
            layoutParams = ViewGroup.LayoutParams(dp(context, 48), dp(context, 48))
            isEnabled = castContext != null && runCatching {
                CastButtonFactory.setUpMediaRouteButton(context, this)
            }.isSuccess
        }
}

private fun dp(context: android.content.Context, value: Int): Int =
    (value * context.resources.displayMetrics.density).toInt()
