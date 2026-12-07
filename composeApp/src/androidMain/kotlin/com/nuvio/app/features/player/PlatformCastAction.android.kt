package com.nuvio.app.features.player

import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
    onPauseLocal: () -> Unit,
    onRestoreLocal: (positionMs: Long, resumePlayback: Boolean) -> Unit,
    onUnsupported: () -> Unit,
) {
    val context = LocalContext.current
    val current = rememberUpdatedState(
        CastRequest(url, title, positionMs, headers, responseHeaders, filenameHint, canCast, wasPlaying, onPauseLocal, onRestoreLocal, onUnsupported),
    )
    val castContext = remember(context.applicationContext) {
        runCatching { CastContext.getSharedInstance(context.applicationContext) }.getOrNull()
    }

    DisposableEffect(castContext) {
        if (castContext == null) return@DisposableEffect onDispose {}

        val castScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var remoteClient: RemoteMediaClient? = null
        var streamProxy: CastStreamProxyServer? = null
        var localPlaybackWasPaused = false
        var localPlaybackShouldResume = false
        var localStartPositionMs = 0L
        var remoteLoadSucceeded = false
        var restoreLocal: ((Long, Boolean) -> Unit)? = null

        fun restoreLocalPlayback() {
            streamProxy?.stop()
            streamProxy = null
            if (!localPlaybackWasPaused) return
            val remotePosition = if (remoteLoadSucceeded) {
                remoteClient?.approximateStreamPosition?.takeIf { it >= 0L } ?: localStartPositionMs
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
                val request = current.value
                val guessedContentType = castContentTypeForUrl(request.url, request.filenameHint)
                if (!request.canCast) {
                    request.onUnsupported()
                    castContext.sessionManager.endCurrentSession(true)
                    return
                }

                val client = session.remoteMediaClient
                if (client == null) {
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
                    ).also { streamProxy = it }
                } catch (_: Exception) {
                    request.onUnsupported()
                    castContext.sessionManager.endCurrentSession(true)
                    return
                }

                castScope.launch {
                    val receiverUrl = try {
                        withContext(Dispatchers.IO) { proxy.startForReceiver() }
                    } catch (_: Exception) {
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
                    if (contentType == null) {
                        proxy.stop()
                        if (streamProxy === proxy) streamProxy = null
                        request.onUnsupported()
                        castContext.sessionManager.endCurrentSession(true)
                        return@launch
                    }

                    remoteClient = client
                    localPlaybackShouldResume = request.wasPlaying
                    localStartPositionMs = request.positionMs.coerceAtLeast(0L)
                    remoteLoadSucceeded = false
                    restoreLocal = request.onRestoreLocal
                    localPlaybackWasPaused = true
                    request.onPauseLocal()

                    val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
                        putString(MediaMetadata.KEY_TITLE, request.title)
                    }
                    val media = MediaInfo.Builder(receiverUrl)
                        .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                        .setContentType(contentType)
                        .setMetadata(metadata)
                        .build()

                    client.load(
                        MediaLoadRequestData.Builder()
                            .setMediaInfo(media)
                            .setAutoplay(request.wasPlaying)
                            .setCurrentTime(request.positionMs.coerceAtLeast(0L))
                            .build(),
                    ).setResultCallback { result ->
                        remoteLoadSucceeded = result.status.isSuccess
                        if (!result.status.isSuccess) {
                            castContext.sessionManager.endCurrentSession(true)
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
                remoteLoadSucceeded = remoteClient?.mediaInfo != null
                restoreLocal = request.onRestoreLocal
                localPlaybackWasPaused = true
                request.onPauseLocal()
            }
            override fun onSessionResumeFailed(session: CastSession, error: Int) = restoreLocalPlayback()
            override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
        }

        castContext.sessionManager.addSessionManagerListener(listener, CastSession::class.java)
        onDispose {
            castContext.sessionManager.removeSessionManagerListener(listener, CastSession::class.java)
            castScope.cancel()
            restoreLocalPlayback()
        }
    }
}

private data class CastRequest(
    val url: String,
    val title: String,
    val positionMs: Long,
    val headers: Map<String, String>,
    val responseHeaders: Map<String, String>,
    val filenameHint: String?,
    val canCast: Boolean,
    val wasPlaying: Boolean,
    val onPauseLocal: () -> Unit,
    val onRestoreLocal: (Long, Boolean) -> Unit,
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
