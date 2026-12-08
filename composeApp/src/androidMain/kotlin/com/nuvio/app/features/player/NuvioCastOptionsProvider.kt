package com.nuvio.app.features.player

import android.content.Context
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider

class NuvioCastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions {
        // The registered Nuvio Web Receiver ID is supplied as an Android string
        // resource. Keep Google's default receiver as a development fallback only.
        val configuredId = runCatching {
            context.getString(com.nuvio.app.R.string.cast_receiver_app_id).trim()
        }.getOrNull()
        val receiverId = configuredId
            ?.takeIf { it.matches(Regex("[A-Fa-f0-9]{8}")) }
            ?: CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID

        return CastOptions.Builder()
            .setReceiverApplicationId(receiverId)
            .build()
    }

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}
