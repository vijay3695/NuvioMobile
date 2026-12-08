# Nuvio Cast Web Receiver

This is the hosted Google Cast Web Receiver source for Nuvio. It uses the Cast Application Framework (CAF) receiver SDK and Shaka-based playback supplied by CAF.

## Register and deploy

1. Deploy `receiver.html` at a public HTTPS URL reachable by Chromecast/Google TV devices.
2. In Google Cast SDK Developer Console, register a **Custom Web Receiver** using that exact HTTPS URL.
3. Copy the resulting 8-character receiver application ID.
4. Set Android resource `cast_receiver_app_id` in `composeApp/src/androidMain/res/values/strings.xml` to that ID, then build the Android app.

The Android sender intentionally keeps the Google Default Media Receiver ID as its development fallback. It does not pretend that a custom receiver is registered when no ID has been supplied.

## Playback capability

CAF provides receiver-side media playback, native Cast transport controls, seeking, and track support for formats/codecs supported by the receiving device and CAF's player. HDR/Dolby Vision passthrough depends on the Chromecast/TV hardware, stream packaging, codec, DRM, and receiver support. No receiver can make an unsupported source codec playable.

This receiver source is the first custom-receiver integration step. It must be deployed and registered before the Android app can use it. Physical playback, embedded audio/subtitle switching, HDR, and Dolby Vision still require device verification.
