package io.github.overfin.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * DownloadsActivity is a profile's downloads on a server: each one's state (waiting, coming, paused, here),
 * with Play, Pause or Resume and Delete. Online, the site opens it; offline (the server out of reach), it shows
 * instead of the site, for the profile last chosen there, until the server answers again: by itself when the
 * network comes back or the app comes to the front, or with Try again.
 */
class DownloadsActivity : Activity() {
    private lateinit var origin: String
    private var profileId: String? = null
    private var offline = false
    private lateinit var rows: LinearLayout
    private val main = Handler(Looper.getMainLooper())
    private val refresh = Runnable { show() }
    private var resumed = false
    private var network: ConnectivityManager.NetworkCallback? = null

    // Each row's parts, by copy, to bring progress up to date without building them again.
    private val shown = HashMap<String, Row>()
    private var shownState: List<Any> = emptyList()

    private class Row(val status: TextView, val progress: ProgressBar, val play: Button, val pause: Button)

    private val tick = object : Runnable {
        override fun run() {
            show()
            main.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val server = intent.getStringExtra(EXTRA_SERVER)
        if (server == null || server !in Server.load(this)) {
            finish()
            return
        }
        Downloads.init(this)
        origin = server
        profileId = intent.getStringExtra(EXTRA_PROFILE)?.takeIf { Ids.opaque(it) }
        offline = intent.getBooleanExtra(EXTRA_OFFLINE, false)
        setContentView(R.layout.activity_downloads)
        centerColumn()
        rows = findViewById(R.id.rows)
        val entry = Server.load(this).entries.first { it.origin == origin }
        val profileName = Downloads.profile(origin)?.takeIf { it.first == profileId }?.second.orEmpty()
        findViewById<TextView>(R.id.who).text = listOf(profileName, entry.name).filter { it.isNotEmpty() }.joinToString(" · ")
        if (offline) {
            findViewById<View>(R.id.offline).visibility = View.VISIBLE
            findViewById<TextView>(R.id.offline_text).text = getString(R.string.offline_notice, entry.name)
            findViewById<Button>(R.id.try_again).setOnClickListener { tryServer(true) }
            findViewById<Button>(R.id.servers).apply {
                visibility = View.VISIBLE
                setOnClickListener {
                    startActivity(Intent(this@DownloadsActivity, ServersActivity::class.java))
                    finish()
                }
            }
            network = object : ConnectivityManager.NetworkCallback() {
                // Back: tried at once if this screen is in front; else when it is (a title playing from the
                // device isn't interrupted).
                override fun onAvailable(network: Network) {
                    main.postDelayed({ if (resumed) tryServer(false) }, 2_000)
                }
            }.also { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(it) }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::origin.isInitialized) return
        resumed = true
        Downloads.listen(refresh)
        shownState = emptyList()
        main.post(tick)
        if (offline) tryServer(false)
    }

    override fun onPause() {
        resumed = false
        if (::origin.isInitialized) Downloads.unlisten(refresh)
        main.removeCallbacks(tick)
        super.onPause()
    }

    override fun onDestroy() {
        network?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // The server tried: once it answers, the site again, the queue and the reports going on.
    private fun tryServer(byHand: Boolean) {
        val error = findViewById<TextView>(R.id.offline_error)
        if (byHand) error.visibility = View.GONE
        thread {
            val reached = ServerApi(origin).get("/info").status == 200
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                when {
                    reached && resumed -> {
                        Downloads.backOnline()
                        startActivity(MainActivity.intent(this, origin))
                        finish()
                    }
                    byHand && !reached -> error.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun show() {
        val profile = profileId
        val copies = if (profile != null) Downloads.of(origin, profile) else emptyList()
        val note = findViewById<TextView>(R.id.note)
        when {
            profile == null -> {
                note.setText(R.string.no_profile)
                note.visibility = View.VISIBLE
            }
            Downloads.waitingForNetwork() && copies.any { !it.complete } -> {
                note.setText(if (Downloads.mobileData) R.string.status_network else R.string.status_wifi)
                note.visibility = View.VISIBLE
            }
            else -> note.visibility = View.GONE
        }
        findViewById<View>(R.id.empty).visibility = if (profile != null && copies.isEmpty()) View.VISIBLE else View.GONE
        // Built again when what's listed changes; else only the progress and the state.
        val state = copies.map { listOf(it.id, it.state, it.pause, it.reason, it.holder(profile!!)?.state) }
        if (state != shownState) {
            shownState = state
            rows.removeAllViews()
            shown.clear()
            copies.forEach { rows.addView(row(it, profile!!)) }
        }
        copies.forEach { c -> shown[c.id]?.let { update(it, c, profile!!) } }
    }

    private fun row(c: StoredCopy, profile: String): View {
        val view = LayoutInflater.from(this).inflate(R.layout.row_download, rows, false)
        view.findViewById<TextView>(R.id.name).text = c.title.name.ifEmpty { c.title.seriesName ?: "" }
        view.findViewById<TextView>(R.id.detail).text = detail(this, c.title)
        picture(view.findViewById(R.id.picture), c)
        val row = Row(view.findViewById(R.id.status), view.findViewById(R.id.progress), view.findViewById(R.id.play), view.findViewById(R.id.pause))
        row.play.setOnClickListener { startActivity(OfflinePlayerActivity.intent(this, c.id, profile)) }
        view.findViewById<View>(R.id.open).setOnClickListener { if (row.play.visibility == View.VISIBLE) row.play.performClick() }
        view.findViewById<Button>(R.id.delete).setOnClickListener {
            ConfirmDialog.show(this, getString(R.string.delete_question, c.title.name.ifEmpty { c.title.seriesName ?: "" }), getString(R.string.delete), true) {
                Downloads.delete(c.id, profile)
            }
        }
        shown[c.id] = row
        return view
    }

    private fun update(row: Row, c: StoredCopy, profile: String) {
        val s = DownloadStatus.of(c, profile)
        row.status.text = statusText(this, s)
        row.status.setTextColor(getColor(if (s.state == DownloadStatus.REFUSED || s.state == DownloadStatus.NO_SPACE) R.color.danger else R.color.muted))
        row.progress.visibility = if (s.state == DownloadStatus.DOWNLOADING && s.totalBytes > 0) View.VISIBLE else View.GONE
        row.progress.progress = (s.percent * 10).toInt()
        row.play.visibility = if (s.state == DownloadStatus.DOWNLOADED) View.VISIBLE else View.GONE
        val pausable = !c.complete && c.state != StoredCopy.REFUSED && c.holder(profile)?.state == Holder.HOLDING
        row.pause.visibility = if (pausable) View.VISIBLE else View.GONE
        if (c.pause != null) {
            row.pause.setText(R.string.resume)
            row.pause.setOnClickListener { Downloads.resume(c.id) }
        } else {
            row.pause.setText(R.string.pause)
            row.pause.setOnClickListener { Downloads.pause(c.id) }
        }
    }

    private fun picture(view: ImageView, c: StoredCopy) {
        val file = Downloads.imageFile(c)
        Downloads.reader.execute {
            val bitmap = if (file.isFile) BitmapFactory.decodeFile(file.path) else null
            if (bitmap != null) runOnUiThread { if (!isDestroyed) view.setImageBitmap(bitmap) }
        }
    }

    companion object {
        private const val EXTRA_SERVER = "server"
        private const val EXTRA_PROFILE = "profile"
        private const val EXTRA_OFFLINE = "offline"

        fun intent(context: Context, origin: String, profileId: String?, offline: Boolean): Intent =
            Intent(context, DownloadsActivity::class.java).putExtra(EXTRA_SERVER, origin).putExtra(EXTRA_PROFILE, profileId)
                .putExtra(EXTRA_OFFLINE, offline)
                .apply { if (offline) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK) }

        /** detail is a title's second line: an episode's series and numbers, and its length. */
        fun detail(context: Context, t: TitleInfo): String {
            val parts = mutableListOf<String>()
            if (t.kind == "episode") {
                t.seriesName?.takeIf { it.isNotEmpty() && t.name.isNotEmpty() }?.let { parts += it }
                if (t.seasonNumber != null && t.episodeNumber != null) parts += context.getString(R.string.episode_numbers, t.seasonNumber, t.episodeNumber)
            }
            if (t.durationMs > 0) parts += duration(context, t.durationMs)
            return parts.joinToString(" · ")
        }

        /** fullName is a title's name as the player's top bar shows it: an episode's with its series and numbers. */
        fun fullName(context: Context, t: TitleInfo): String {
            if (t.kind != "episode") return t.name
            val numbers = if (t.seasonNumber != null && t.episodeNumber != null) context.getString(R.string.episode_numbers, t.seasonNumber, t.episodeNumber) else null
            return listOfNotNull(t.seriesName?.takeIf { it.isNotEmpty() }, numbers, t.name.takeIf { it.isNotEmpty() }).joinToString(" · ")
        }

        private fun duration(context: Context, ms: Long): String {
            val minutes = ((ms + 30_000) / 60_000).toInt()
            return if (minutes >= 60) context.getString(R.string.time_hours_minutes, minutes / 60, minutes % 60) else context.getString(R.string.time_minutes, minutes)
        }

        /** statusText says where a download is, in words. */
        fun statusText(context: Context, s: DownloadStatus): String {
            fun size(b: Long) = Formatter.formatShortFileSize(context, b)
            return when (s.state) {
                DownloadStatus.DOWNLOADED -> context.getString(R.string.status_downloaded, size(s.bytes))
                DownloadStatus.DOWNLOADING ->
                    if (s.totalBytes > 0) context.getString(R.string.status_downloading, size(s.bytes), size(s.totalBytes))
                    else context.getString(R.string.status_downloading_some, size(s.bytes))
                DownloadStatus.PAUSED -> context.getString(R.string.status_paused)
                DownloadStatus.NO_SPACE -> context.getString(R.string.status_no_space)
                DownloadStatus.WATCHING -> context.getString(R.string.status_watching)
                DownloadStatus.WIFI -> context.getString(if (Downloads.mobileData) R.string.status_network else R.string.status_wifi)
                DownloadStatus.WAITING -> context.getString(
                    when (s.reason) {
                        Refusal.LIMIT -> if (s.peer) R.string.waiting_limit_peer else R.string.waiting_limit
                        Refusal.SIGN_IN -> R.string.waiting_signin
                        else -> if (s.peer) R.string.waiting_busy_peer else R.string.waiting_busy
                    },
                )
                DownloadStatus.REFUSED -> context.getString(
                    when (s.reason) {
                        Refusal.QUALITY -> if (s.peer) R.string.refused_quality_peer else R.string.refused_quality
                        Refusal.CHANGED -> R.string.refused_changed
                        Refusal.STOPPED -> R.string.refused_stopped
                        Refusal.FAILED -> R.string.refused_failed
                        else -> if (s.peer) R.string.refused_unavailable_peer else R.string.refused_unavailable
                    },
                )
                else -> context.getString(R.string.status_queued)
            }
        }
    }
}
