package io.github.overfin.android

import org.json.JSONException
import org.json.JSONObject

/**
 * NowPlaying is the video the site's player plays, as the page tells it
 * (PageVideo): what the device's controls show. The title, the series and
 * episode, and the picture are what the site gives the browser's Media
 * Session; the rest is the video's.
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
) {
    companion object {
        /** parse reads the page's report; null when no video is there (or for nonsense). */
        fun parse(json: String): NowPlaying? = try {
            val o = JSONObject(json)
            if (!o.has("playing")) null
            else NowPlaying(
                playing = o.getBoolean("playing"),
                positionMs = o.optLong("position").coerceAtLeast(0),
                durationMs = o.optLong("duration").coerceAtLeast(0),
                width = o.optInt("width").coerceAtLeast(0),
                height = o.optInt("height").coerceAtLeast(0),
                title = o.optString("title").take(300),
                artist = o.optString("artist").take(300),
                album = o.optString("album").take(300),
                artwork = o.optString("artwork").take(2000),
            )
        } catch (_: JSONException) {
            null
        }
    }
}
