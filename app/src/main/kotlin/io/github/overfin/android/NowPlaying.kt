package io.github.overfin.android

/**
 * NowPlaying is what the app's player plays, as its controls show it (the
 * notification, the lock screen, picture in picture): its state, from the
 * player; the title, the series and episode and the picture, from the
 * site's Media Session (NativePlayer.Bridge.metadata).
 */
data class NowPlaying(
    val playing: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val title: String,
    val artist: String,
    val album: String,
    val artwork: String,
)
