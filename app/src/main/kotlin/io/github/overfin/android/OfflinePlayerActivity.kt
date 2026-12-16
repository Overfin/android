package io.github.overfin.android

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.util.Locale

/**
 * OfflinePlayerActivity plays a stored copy from the device, online or not, with controls of its own as the
 * site's player has them: Back and the title on top; the seek bar, play and pause, back and forward 10 s, the
 * time, the audio and subtitle menus below; the stored subtitles (text and pictures) drawn over the picture.
 * What's watched goes to the profile's reports (Downloads.report), sent at once online, later otherwise.
 */
@OptIn(UnstableApi::class)
class OfflinePlayerActivity : Activity() {
    private lateinit var copy: StoredCopy
    private lateinit var profileId: String
    private var player: ExoPlayer? = null
    private val main = Handler(Looper.getMainLooper())

    private lateinit var root: FrameLayout
    private lateinit var surface: SurfaceView
    private lateinit var captions: CaptionsView
    private lateinit var controls: View
    private lateinit var seek: SeekBar
    private lateinit var clock: TextView
    private lateinit var toggle: ImageButton
    private lateinit var menu: ScrollView
    private lateinit var menuItems: LinearLayout

    private var subtitles: StoredSubtitles? = null
    private var subtitleId: String? = null
    private var size: VideoSize? = null
    private var dragging = false
    private var reportedAt = 0L
    private var stopped = false
    private var counted = false

    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return
            showTime(p)
            captions.show(subtitles?.at(p.currentPosition * 1000) ?: emptyList(), pictureArea())
            if (p.isPlaying && System.currentTimeMillis() - reportedAt >= REPORT_EVERY) report(false)
            main.postDelayed(this, TICK)
        }
    }
    private val hideLater = Runnable { if (player?.isPlaying == true && menu.visibility != View.VISIBLE) showControls(false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Downloads.init(this)
        val c = intent.getStringExtra(EXTRA_COPY)?.let { Downloads.byId(it) }
        val profile = intent.getStringExtra(EXTRA_PROFILE)
        val key = c?.key
        val facts = c?.facts
        if (c == null || profile == null || key == null || facts == null || !c.complete || c.holder(profile)?.state != Holder.HOLDING) {
            finish()
            return
        }
        copy = c
        profileId = profile
        setContentView(R.layout.activity_player)
        root = findViewById(R.id.root)
        surface = findViewById(R.id.surface)
        captions = findViewById(R.id.captions)
        controls = findViewById(R.id.controls)
        seek = findViewById(R.id.seek)
        clock = findViewById(R.id.clock)
        toggle = findViewById(R.id.toggle)
        menu = findViewById(R.id.menu)
        menuItems = findViewById(R.id.menu_items)
        findViewById<TextView>(R.id.title).text = DownloadsActivity.fullName(this, c.title)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        fullscreen()

        findViewById<View>(R.id.back).setOnClickListener { finish() }
        toggle.setOnClickListener { player?.let { if (it.isPlaying) it.pause() else it.play() } }
        findViewById<View>(R.id.rewind).setOnClickListener { jump(-PlaybackService.STEP) }
        findViewById<View>(R.id.forward).setOnClickListener { jump(PlaybackService.STEP) }
        findViewById<View>(R.id.audio).setOnClickListener { audioMenu() }
        findViewById<View>(R.id.subtitles).apply {
            visibility = if (c.subtitles.isEmpty()) View.GONE else View.VISIBLE
            setOnClickListener { subtitleMenu() }
        }
        root.setOnClickListener {
            if (menu.visibility == View.VISIBLE) menu.visibility = View.GONE else showControls(controls.visibility != View.VISIBLE)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) clock.text = time(progress * 1000L, player?.duration ?: 0)
            }

            override fun onStartTrackingTouch(bar: SeekBar) {
                dragging = true
                main.removeCallbacks(hideLater)
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                player?.seekTo(bar.progress * 1000L)
                hideSoon()
            }
        })
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) size?.let { s -> root.post { fit(s) } } }

        val durationMs = c.title.durationMs
        val from = c.holder(profile)?.positionMs?.takeIf { durationMs <= 0 || it < durationMs - RESTART_NEAR_END } ?: 0
        val item = MediaItem.Builder().setUri(Store.uri(key, facts.source)).apply { if (facts.hls) setMimeType(MimeTypes.APPLICATION_M3U8) }.build()
        player = ExoPlayer.Builder(this, DefaultRenderersFactory(this).setEnableDecoderFallback(true).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON))
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(TfdtFix.Factory(Downloads.readFactory())))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .build().apply {
                // The file's own subtitles aren't shown: those chosen when downloading are, drawn here.
                trackSelectionParameters = trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                setVideoSurfaceView(surface)
                addListener(Listener())
                setMediaItem(item, from)
                playWhenReady = true
                prepare()
            }
        Downloads.watching(true)
        counted = true
        // The subtitles asked for when downloading, else the forced ones.
        val first = c.subtitles.firstOrNull { it.id in c.subtitlesAsked && !it.forced } ?: c.subtitles.firstOrNull { it.forced }
        chooseSubtitles(first?.id)
        main.post(tick)
        hideSoon()
    }

    private inner class Listener : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            toggle.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            toggle.contentDescription = getString(if (isPlaying) R.string.pause else R.string.play)
            if (isPlaying) hideSoon() else showControls(true)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // A pause, a resume: reported at once.
            if (player?.playbackState != Player.STATE_ENDED) report(false)
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED) finish()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) = fit(videoSize)
    }

    private fun report(stop: Boolean) {
        val p = player ?: return
        if (stopped) return
        if (stop) stopped = true
        reportedAt = System.currentTimeMillis()
        val ended = p.playbackState == Player.STATE_ENDED
        val position = if (ended && p.duration != C.TIME_UNSET) p.duration else p.currentPosition
        Downloads.report(copy.id, profileId, Report(stop, position, reportedAt / 1000, !p.playWhenReady))
    }

    private fun jump(ms: Long) {
        val p = player ?: return
        p.seekTo((p.currentPosition + ms).coerceIn(0, if (p.duration == C.TIME_UNSET) Long.MAX_VALUE else p.duration))
        showControls(true)
        hideSoon()
    }

    private fun showTime(p: Player) {
        val duration = if (p.duration == C.TIME_UNSET) copy.title.durationMs else p.duration
        if (!dragging) {
            seek.max = (duration / 1000).toInt().coerceAtLeast(1)
            seek.progress = (p.currentPosition / 1000).toInt()
            clock.text = time(p.currentPosition, duration)
        }
    }

    private fun time(position: Long, duration: Long) = TrackLabels.clock(position) + " / " + TrackLabels.clock(duration)

    private fun showControls(on: Boolean) {
        controls.visibility = if (on) View.VISIBLE else View.GONE
        captions.raised = on
        if (!on) menu.visibility = View.GONE
    }

    private fun hideSoon() {
        main.removeCallbacks(hideLater)
        main.postDelayed(hideLater, HIDE_AFTER)
    }

    // ---- Menus ----

    private fun lang() = Locale.getDefault().language

    private fun audioMenu() {
        val p = player ?: return
        val groups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val described = copy.audioTracks()
        openMenu(R.string.audio, groups.mapIndexed { i, g ->
            val label = described.getOrNull(i)?.takeIf { described.size == groups.size }?.let { TrackLabels.audio(it, lang()) }
                ?: TrackLabels.languageName(g.getTrackFormat(0).language, lang())
            Triple(label, g.isSelected) {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0)).build()
            }
        })
    }

    private fun subtitleMenu() {
        val choices = mutableListOf(Triple(getString(R.string.no_subtitles), subtitleId == null) { chooseSubtitles(null) })
        copy.subtitles.forEach { t -> choices += Triple(TrackLabels.subtitle(t.track, lang()), subtitleId == t.id) { chooseSubtitles(t.id) } }
        openMenu(R.string.subtitles, choices)
    }

    private fun openMenu(heading: Int, choices: List<Triple<String, Boolean, () -> Unit>>) {
        menuItems.removeAllViews()
        menuItems.addView(TextView(this).apply {
            text = getString(heading).uppercase(Locale.getDefault())
            setTextColor(0x99FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            letterSpacing = 0.04f
            setPadding(dp(10), dp(6), dp(10), dp(4))
        })
        choices.forEach { (label, chosen, act) ->
            menuItems.addView(TextView(this).apply {
                text = label
                setTextColor(0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                minHeight = dp(40)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(30), dp(6), dp(10), dp(6))
                isFocusable = true
                setBackgroundResource(R.drawable.button_quiet)
                if (chosen) {
                    this.text = getString(R.string.chosen, label)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                }
                setOnClickListener {
                    act()
                    menu.visibility = View.GONE
                    hideSoon()
                }
            })
        }
        menu.visibility = View.VISIBLE
        main.removeCallbacks(hideLater)
    }

    private fun chooseSubtitles(id: String?) {
        subtitleId = id
        subtitles = null
        val t = copy.subtitles.firstOrNull { it.id == id } ?: return
        Downloads.reader.execute {
            val loaded = StoredSubtitles.load(copy, t)
            runOnUiThread { if (subtitleId == id && !isDestroyed) subtitles = loaded }
        }
    }

    // ---- The picture ----

    private fun fit(videoSize: VideoSize) {
        size = videoSize
        if (videoSize.width == 0 || videoSize.height == 0 || root.width == 0 || root.height == 0) return
        val ratio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
        val (w, h) = if (root.width / ratio <= root.height) root.width to (root.width / ratio).toInt() else (root.height * ratio).toInt() to root.height
        surface.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }

    private fun pictureArea(): Rect {
        val s = size
        if (s == null || s.width == 0 || surface.width == 0) return Rect(0, 0, root.width, root.height)
        return Rect(surface.left, surface.top, surface.right, surface.bottom)
    }

    @SuppressLint("InlinedApi")
    @Suppress("DEPRECATION")
    private fun fullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.hide(WindowInsets.Type.systemBars())
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // Out of sight, it pauses, as the site's player in the app does.
    override fun onStop() {
        player?.pause()
        super.onStop()
    }

    override fun finish() {
        report(true)
        super.finish()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        report(true)
        player?.release()
        player = null
        if (counted) Downloads.watching(false)
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_COPY = "copy"
        private const val EXTRA_PROFILE = "profile"

        // How often the picture's time, its subtitles and the controls are brought up to date.
        private const val TICK = 100L

        // How often a viewing's progress is kept while it plays (the server's progressSeconds).
        private const val REPORT_EVERY = 60_000L

        // How long the controls stay while it plays.
        private const val HIDE_AFTER = 3_500L

        // A copy left this close to its end starts over.
        private const val RESTART_NEAR_END = 30_000L

        fun intent(context: Context, copyId: String, profileId: String): Intent =
            Intent(context, OfflinePlayerActivity::class.java).putExtra(EXTRA_COPY, copyId).putExtra(EXTRA_PROFILE, profileId)
    }
}
