package io.github.overfin.android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import org.json.JSONArray
import org.json.JSONObject

// The app's own player. The site's player page stays the site's (its
// controls, subtitles and menus, drawn by the WebView); the video plays
// here, on a surface under the WebView, with Android's decoders through
// Media3. The page reaches it as OverfinNative (Bridge), through the
// SDK's <overfin-video>, which stands in for <video>; the player tells
// the page what happens as a video element's events
// (window.__overfinNative).
@OptIn(UnstableApi::class)
class NativePlayer(
    private val root: FrameLayout,
    private val web: WebView,
    private val origin: () -> String,
    // What plays, as the app's controls show it (null: nothing).
    private val onState: (NowPlaying?) -> Unit,
    // The page asks for the picture-in-picture window (the player's button).
    private val onPip: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val surface = SurfaceView(root.context).apply { visibility = View.GONE }
    private var player: ExoPlayer? = null
    private var size: VideoSize? = null

    // What the page says plays (its Media Session), for the app's controls.
    private var title = ""
    private var artist = ""
    private var album = ""
    private var artwork = ""

    // When the app's controls were last told the place.
    private var toldAt = 0L

    // What the page was last told, and what it waits for.
    private var loadedMetadata = false
    private var seeking = false

    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return
            report("timeupdate")
            if (p.isPlaying) main.postDelayed(this, TICK)
        }
    }

    init {
        root.addView(surface, 0, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        // The window changed (the screen turned, picture in picture): the
        // picture fits again.
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) size?.let { s -> root.post { fit(s) } }
        }
    }

    /** bridge is what the page calls (OverfinNative). */
    val bridge = Bridge()

    inner class Bridge {
        @JavascriptInterface
        fun canPlay(type: String): String = Codecs.canPlay(root.context.applicationContext, type)

        @JavascriptInterface
        fun load(url: String, autoplay: Boolean, startMs: Double) = main.post { this@NativePlayer.load(url, autoplay, startMs.toLong()) }

        @JavascriptInterface
        fun play() = main.post { player?.play() }

        @JavascriptInterface
        fun pause() = main.post { player?.pause() }

        @JavascriptInterface
        fun seek(ms: Double) = main.post { seekTo(ms.toLong()) }

        @JavascriptInterface
        fun volume(v: Double) = main.post { player?.volume = v.toFloat().coerceIn(0f, 1f) }

        @JavascriptInterface
        fun audioTrack(index: Int) = main.post { chooseAudio(index) }

        @JavascriptInterface
        fun stop() = main.post { this@NativePlayer.stop() }

        @JavascriptInterface
        fun pip() = main.post { if (player != null) onPip() }

        // The page's Media Session (title, series and episode, picture), as
        // JSON: what the notification and the lock screen show.
        @JavascriptInterface
        fun metadata(json: String) = main.post {
            val m = Metadata.parse(json)
            title = m.title
            artist = m.artist
            album = m.album
            artwork = m.artwork
            toldAt = 0
            report()
        }
    }

    /** command has the player do what a control asks: play, pause, seek (to ms), jump (ms ahead, or back when negative). */
    fun command(what: String, ms: Long) {
        val p = player ?: return
        when (what) {
            "play" -> p.play()
            "pause" -> p.pause()
            "seek" -> seekTo(ms)
            "jump" -> seekTo(p.currentPosition + ms)
        }
    }

    /** playing says whether a video is loaded here. */
    val active: Boolean get() = player != null

    // Only the server's own streams, asked by its own pages: the
    // person's sign-in goes nowhere else. Or a copy of that server's kept
    // on the device (Downloads: overfin-store://), read from the store.
    // startMs: where it starts (a resumed film): loaded from there, not
    // from 0 (a conversion asked at 0, then at the place, restarts the
    // server's twice).
    private fun load(url: String, autoplay: Boolean, startMs: Long) {
        val server = origin()
        if (!Server.sameOrigin(web.url ?: "", server)) return
        val stored = Downloads.playable(url, server)
        if (stored == null && !Server.sameOrigin(url, server)) {
            // A stored copy gone from the device since the site read it: the page hears it failed, and streams it.
            NativeReport.storeGone(url)?.let { gone ->
                stop()
                web.evaluateJavascript("window.__overfinNative && window.__overfinNative($gone);", null)
            }
            return
        }
        stop()
        val source = if (stored != null) {
            Downloads.readFactory()
        } else {
            val cookie = CookieManager.getInstance().getCookie(url)
            // A conversion just started takes a few seconds to make its next
            // segment: the server's answer is waited for longer than Media3's 8 s.
            DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(false)
                .setReadTimeoutMs(SEGMENT_WAIT)
                .setDefaultRequestProperties(if (cookie != null) mapOf("Cookie" to cookie) else emptyMap())
        }
        val item = MediaItem.Builder().setUri(url).apply {
            if (url.substringBefore('?').endsWith(".m3u8")) setMimeType(MimeTypes.APPLICATION_M3U8)
        }.build()
        val context = root.context
        loadedMetadata = false
        seeking = false
        player = ExoPlayer.Builder(context, DefaultRenderersFactory(context).setEnableDecoderFallback(true)
            // The phone's decoders first, FFmpeg's for the rest.
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON))
            .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(TfdtFix.Factory(source)))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .build().apply {
                setVideoSurfaceView(surface)
                addListener(Listener())
                playWhenReady = autoplay
                setMediaItem(item, startMs.coerceAtLeast(0))
                prepare()
            }
        // Media3 said it would play while it was being built, before it
        // was here to report: the page hears it now, as a video that
        // plays by itself says "play" first.
        if (autoplay) report("play")
        // Downloads wait while a title plays.
        Downloads.watching(true)
        surface.visibility = View.VISIBLE
        // Around the picture, black, as a video's.
        root.setBackgroundColor(android.graphics.Color.BLACK)
        web.setBackgroundColor(0)
    }

    fun stop() {
        main.removeCallbacks(tick)
        val was = player
        player?.release()
        player = null
        if (was != null) Downloads.watching(false)
        size = null
        title = ""
        artist = ""
        album = ""
        artwork = ""
        if (was != null) onState(null)
        surface.visibility = View.GONE
        root.background = null
        web.setBackgroundColor(web.context.getColor(R.color.page))
    }

    private fun seekTo(ms: Long) {
        val p = player ?: return
        seeking = true
        p.seekTo(ms.coerceAtLeast(0))
    }

    // A file's audio tracks, in the file's order: the index-th plays.
    private fun chooseAudio(index: Int) {
        val p = player ?: return
        val groups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val group = groups.getOrNull(index) ?: return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
            .build()
    }

    private inner class Listener : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> report("waiting")
                Player.STATE_READY -> {
                    val events = mutableListOf<String>()
                    if (!loadedMetadata) {
                        loadedMetadata = true
                        events += listOf("loadedmetadata", "durationchange", "loadeddata")
                    }
                    if (seeking) {
                        seeking = false
                        events += listOf("seeked", "timeupdate")
                    }
                    events += listOf("canplay", "canplaythrough")
                    report(*events.toTypedArray())
                }
                Player.STATE_ENDED -> report("timeupdate", "pause", "ended")
            }
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            // A seek within what's loaded: no buffering in between.
            if (reason == Player.DISCONTINUITY_REASON_SEEK && seeking && player?.playbackState == Player.STATE_READY) {
                seeking = false
                report("seeked", "timeupdate")
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            report(if (playWhenReady) "play" else "pause")
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            main.removeCallbacks(tick)
            if (isPlaying) {
                report("playing")
                main.postDelayed(tick, TICK)
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            fit(videoSize)
            report("resize")
        }

        override fun onTracksChanged(tracks: Tracks) = report()

        override fun onPlayerError(error: PlaybackException) {
            report("error")
        }
    }

    // report tells the page the player's state, then the events.
    private fun report(vararg events: String) {
        val p = player ?: return
        val audio = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val duration = p.duration
        val state = JSONObject()
            .put("time", p.currentPosition)
            .put("duration", if (duration == C.TIME_UNSET) 0 else duration)
            .put("paused", !p.playWhenReady || p.playbackState == Player.STATE_ENDED)
            .put("ended", p.playbackState == Player.STATE_ENDED)
            .put("ready", if (p.playbackState == Player.STATE_READY) 4 else if (loadedMetadata) 1 else 0)
            .put("seeking", seeking)
            .put("width", p.videoSize.width)
            .put("height", p.videoSize.height)
            .put("buffered", p.bufferedPosition)
            .put("audio", audio.size)
            .put("audioOn", audio.indexOfFirst { it.isSelected })
            .put("decodedAudio", p.audioDecoderCounters?.renderedOutputBufferCount ?: 0)
            .put("error", errorCode(p.playerError))
        val json = JSONObject().put("state", state).put("events", JSONArray(events.toList()))
        web.evaluateJavascript("window.__overfinNative && window.__overfinNative($json);", null)
        // The app's controls: on what changes, and the place every 2 s.
        val now = SystemClock.elapsedRealtime()
        if (events.any { it != "timeupdate" } || now - toldAt >= TOLD_EVERY) {
            toldAt = now
            onState(
                NowPlaying(
                    playing = p.playWhenReady && p.playbackState != Player.STATE_ENDED,
                    positionMs = p.currentPosition,
                    durationMs = if (duration == C.TIME_UNSET) 0 else duration,
                    width = p.videoSize.width,
                    height = p.videoSize.height,
                    title = title,
                    artist = artist,
                    album = album,
                    artwork = artwork,
                ),
            )
        }
    }

    // A media element's error codes: 2 network, 3 decoding, 4 not supported.
    private fun errorCode(error: PlaybackException?): Int = when (error?.errorCode) {
        null -> 0
        in 2000..2999 -> 2
        in 4000..4999 -> if (error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED) 4 else 3
        in 3000..3999 -> 4
        else -> 3
    }

    private fun fit(videoSize: VideoSize) {
        size = videoSize
        if (videoSize.width == 0 || videoSize.height == 0 || root.width == 0 || root.height == 0) return
        val w0 = root.width - root.paddingLeft - root.paddingRight
        val h0 = root.height - root.paddingTop - root.paddingBottom
        val ratio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
        val (w, h) = if (w0 / ratio <= h0) w0 to (w0 / ratio).toInt() else (h0 * ratio).toInt() to h0
        surface.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }

    companion object {
        /** NAME is what the page calls it. */
        const val NAME = "OverfinNative"

        // How often the page hears the time while playing, as a video's timeupdate.
        private const val TICK = 250L

        // How often the app's controls hear the place.
        private const val TOLD_EVERY = 2_000L

        /** pip is the script that marks the page as in a picture-in-picture window, or no more. */
        fun pip(on: Boolean): String = "document.documentElement.classList.toggle('pip', $on);"

        // How long a segment's answer is waited for.
        private const val SEGMENT_WAIT = 30_000

        // The site's full screen goes to the app (OverfinFullscreen): the
        // WebView's own draws the page in a view of its own, over
        // everything, which hides the picture underneath.
        const val FULLSCREEN = """(() => {
  if (window.__appFullscreen) return;
  let on = false;
  Object.defineProperty(Document.prototype, 'fullscreenElement', { configurable: true, get() { return on ? document.documentElement : null; } });
  Element.prototype.requestFullscreen = function () { OverfinFullscreen.set(true); return Promise.resolve(); };
  Document.prototype.exitFullscreen = function () { OverfinFullscreen.set(false); return Promise.resolve(); };
  window.__appFullscreen = (v) => { if (on === v) return; on = v; document.dispatchEvent(new Event('fullscreenchange')); };
})();"""
    }
}

/** Metadata is a page's Media Session as the SDK passes it on. */
data class Metadata(val title: String, val artist: String, val album: String, val artwork: String) {
    companion object {
        fun parse(json: String): Metadata = try {
            val o = JSONObject(json)
            Metadata(o.optString("title").take(300), o.optString("artist").take(300), o.optString("album").take(300), o.optString("artwork").take(2000))
        } catch (_: org.json.JSONException) {
            Metadata("", "", "", "")
        }
    }
}

/** run has the WebView's page run a script. */
fun WebView.run(script: String) = evaluateJavascript(script, null)
