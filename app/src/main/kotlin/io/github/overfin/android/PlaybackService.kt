package io.github.overfin.android

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Playback is what the app's player plays, for its controls: the latest
 * state (NativePlayer), and how to reach the player (set by the activity
 * showing it).
 */
object Playback {
    var now: NowPlaying? = null

    /** origin is the server whose title plays. */
    var origin: String? = null

    /** page has the player do something (NativePlayer.command). */
    var page: ((String, Long) -> Unit)? = null

    fun command(what: String, ms: Long = 0) {
        page?.invoke(what, ms)
    }
}

// While a video plays, the device's controls for it: a media session
// (the lock screen, headphones, Bluetooth, Android's media controls) and
// its notification. Running in the foreground keeps the app on while its
// picture-in-picture window plays (out of sight otherwise, the video
// pauses: MainActivity). Paused, it steps back: the notification can be
// swiped away, and after a while it ends by itself.
class PlaybackService : Service() {
    private lateinit var session: MediaSession
    private val main = Handler(Looper.getMainLooper())
    private val endLater = Runnable { end() }

    // The picture shown, by its address; loading: the one on its way.
    private var art: Pair<String, Bitmap?>? = null
    private var loading: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = this
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.playback), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
            )
        }
        session = MediaSession(this, "Overfin").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = Playback.command("play")
                override fun onPause() = Playback.command("pause")
                override fun onStop() = Playback.command("pause")
                override fun onSeekTo(pos: Long) = Playback.command("seek", pos)
                override fun onFastForward() = Playback.command("jump", STEP)
                override fun onRewind() = Playback.command("jump", -STEP)
                override fun onCustomAction(action: String, extras: Bundle?) {
                    when (action) {
                        ACTION_BACK -> Playback.command("jump", -STEP)
                        ACTION_FORWARD -> Playback.command("jump", STEP)
                    }
                }
            })
            setSessionActivity(openApp())
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> Playback.command(if (Playback.now?.playing == true) "pause" else "play")
            ACTION_BACK -> Playback.command("jump", -STEP)
            ACTION_FORWARD -> Playback.command("jump", STEP)
            ACTION_END -> {
                end()
                return START_NOT_STICKY
            }
        }
        // Started to come to the foreground: Android wants it at once.
        show(mustForeground = intent?.action == ACTION_START)
        return START_NOT_STICKY
    }

    // The app swiped away: its player is gone with it.
    override fun onTaskRemoved(rootIntent: Intent?) = end()

    override fun onDestroy() {
        main.removeCallbacks(endLater)
        session.release()
        if (running === this) running = null
        super.onDestroy()
    }

    // A media session's notification needs no notifications permission.
    @SuppressLint("NotificationPermission")
    private fun show(mustForeground: Boolean = false) {
        val now = Playback.now
        if (now == null) {
            if (mustForeground) foreground(notification(NowPlaying(false, 0, 0, 0, 0, "", "", "", "")))
            end()
            return
        }
        val picture = picture(now.artwork)
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, now.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, now.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, now.album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, now.durationMs)
                .apply { if (picture != null) putBitmap(MediaMetadata.METADATA_KEY_ART, picture) }
                .build(),
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_STOP or PlaybackState.ACTION_SEEK_TO or
                        PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND,
                )
                .setState(
                    if (now.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    now.positionMs, if (now.playing) 1f else 0f, SystemClock.elapsedRealtime(),
                )
                // Android 13 and later draw their media controls from these.
                .addCustomAction(ACTION_BACK, getString(R.string.back_10), R.drawable.ic_back)
                .addCustomAction(ACTION_FORWARD, getString(R.string.forward_10), R.drawable.ic_forward)
                .build(),
        )
        val shown = notification(now, picture)
        if (now.playing || mustForeground) {
            main.removeCallbacks(endLater)
            if (foreground(shown)) {
                if (now.playing) return
            }
        }
        // Paused (or Android wouldn't let it in the foreground): the
        // notification stays, and can be swiped away.
        stopForeground(STOP_FOREGROUND_DETACH)
        getSystemService(NotificationManager::class.java).notify(ID, shown)
        main.removeCallbacks(endLater)
        main.postDelayed(endLater, PAUSED_FOR)
    }

    // Whether Android let it in the foreground: from the background (a
    // headphone's button, long after a pause) it may refuse.
    private fun foreground(shown: Notification): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(ID, shown, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(ID, shown)
        true
    } catch (_: IllegalStateException) {
        false
    }

    private fun end() {
        main.removeCallbacks(endLater)
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(ID)
        stopSelf()
    }

    @Suppress("DEPRECATION")
    private fun notification(now: NowPlaying, picture: Bitmap? = null): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        val toggle = if (now.playing) action(R.drawable.ic_pause, R.string.pause, ACTION_TOGGLE) else action(R.drawable.ic_play, R.string.play, ACTION_TOGGLE)
        return builder
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(now.title)
            .setContentText(listOf(now.artist, now.album).filter { it.isNotEmpty() }.joinToString(" · "))
            .setLargeIcon(picture)
            .setContentIntent(openApp())
            .setDeleteIntent(pending(this, ACTION_END))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(now.playing)
            .setShowWhen(false)
            .addAction(action(R.drawable.ic_back, R.string.back_10, ACTION_BACK))
            .addAction(toggle)
            .addAction(action(R.drawable.ic_forward, R.string.forward_10, ACTION_FORWARD))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    private fun action(icon: Int, label: Int, what: String) =
        Notification.Action.Builder(Icon.createWithResource(this, icon), getString(label), pending(this, what)).build()

    private fun openApp(): PendingIntent {
        val origin = Playback.origin
        val intent = if (origin != null) MainActivity.intent(this, origin) else Intent(this, MainActivity::class.java)
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    // The title's picture: fetched once, from its server only (with the
    // person's sign-in there), then shown again with it.
    private fun picture(url: String): Bitmap? {
        val have = art
        if (have != null && have.first == url) return have.second
        val origin = Playback.origin
        if (url.isEmpty() || origin == null || !Server.sameOrigin(url, origin)) return null
        if (loading == url) return null
        loading = url
        thread(isDaemon = true) {
            val bitmap = fetch(url)
            main.post {
                if (loading != url) return@post
                loading = null
                art = url to bitmap
                if (running === this) show()
            }
        }
        return null
    }

    companion object {
        private const val CHANNEL = "playback"
        private const val ID = 1

        /** STEP is how far back and forward the controls go, as the site's arrow keys. */
        const val STEP = 10_000L

        // Paused this long, the controls end.
        private const val PAUSED_FOR = 10 * 60_000L

        private const val ACTION_START = "start"
        const val ACTION_TOGGLE = "toggle"
        const val ACTION_BACK = "back"
        const val ACTION_FORWARD = "forward"
        private const val ACTION_END = "end"

        private var running: PlaybackService? = null

        /** update shows the player's latest state (Playback.now), starting the controls when a video starts. */
        fun update(context: Context) {
            val service = running
            if (service != null) {
                service.show()
                return
            }
            if (Playback.now?.playing != true) return
            val intent = Intent(context, PlaybackService::class.java).setAction(ACTION_START)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
            } catch (_: IllegalStateException) {
                // Android wouldn't start it now (the app out of sight): the
                // next state tries again.
            }
        }

        /** end removes the controls: no video plays anymore. */
        fun end() {
            running?.end()
        }

        /** pending is what a control does when pressed (ACTION_TOGGLE, ACTION_BACK, ACTION_FORWARD). */
        fun pending(context: Context, what: String): PendingIntent =
            PendingIntent.getService(context, 0, Intent(context, PlaybackService::class.java).setAction(what), PendingIntent.FLAG_IMMUTABLE)

        // At most 4 MB, scaled down to about 512 pixels.
        private fun fetch(url: String): Bitmap? = try {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            CookieManager.getInstance().getCookie(url)?.let { connection.setRequestProperty("Cookie", it) }
            try {
                if (connection.responseCode != 200) null
                else {
                    val bytes = ByteArrayOutputStream()
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            bytes.write(buffer, 0, n)
                            if (bytes.size() > 4 * 1024 * 1024) return null
                        }
                    }
                    decode(bytes.toByteArray())
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            null
        }

        private fun decode(bytes: ByteArray): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 512 && bounds.outHeight / (sample * 2) >= 512) sample *= 2
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }
}
