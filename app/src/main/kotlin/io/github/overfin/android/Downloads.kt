package io.github.overfin.android

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Requirements
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Downloads keeps titles on the device to watch offline (MSFP Media playing 6, through the server's POST
 * /playback with purpose download): a queue worked through one copy at a time by Media3's download manager in
 * a background service (DownloadsService), paused while a title plays. Media3's store keys every piece by the
 * copy's etag, the delivery made and the piece's name (Store), never by its address: each new play gives new
 * addresses for the same pieces, which Upstream turns the stored names into, with the sign-in cookies as they
 * are at that moment. A copy belongs to the profiles holding it (Holder), each with its own download playback
 * for its reports, sent in order, offline ones first.
 *
 * Its state changes on one thread (worker); the screens read copies, a snapshot, and hear changes (listen).
 */
@OptIn(UnstableApi::class)
object Downloads {
    private const val PREFS = "downloads"
    private const val MOBILE_DATA = "mobileData"
    private const val PROFILE = "profile:"
    private const val PROFILE_NAME = "profileName:"

    const val CHANNEL = "downloads"
    const val NOTIFICATION = 2
    private const val SPACE_NOTIFICATION = 3

    // Media3's stop reason for a download that mustn't run now: no ticket, paused, out of space.
    private const val HELD = 1

    // A ticket's life (MSFP: 24 hours), less a margin: past it, a new play.
    private const val TICKET_FOR = 24 * 3600L - 600

    // What a subtitle track can be (MSFP Media fetching 2.4): text whole, a picture stretch.
    private const val TEXT_MOST = 16 shl 20
    private const val PICTURES_MOST = 64 shl 20

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val worker = Lane("downloads")

    /** reader reads stored subtitles for the screens and the site, apart from the worker's network calls. */
    val reader = Lane("downloads-read")

    /** copies is what the device keeps, as last saved. */
    @Volatile
    var copies: List<StoredCopy> = emptyList()
        private set

    lateinit var cache: SimpleCache
        private set
    lateinit var manager: DownloadManager
        private set

    private val listeners = CopyOnWriteArrayList<Runnable>()
    private var started = false

    // How many players play now (main thread): downloads wait while one does.
    private var watching = 0

    @Volatile
    private var watchingNow = false
    private val pumpLater = Runnable {
        pumpAt = 0
        worker.execute { pump() }
    }

    // When the queue's next look is due (uptime, main thread); 0, none.
    private var pumpAt = 0L

    /** init starts the downloads (main thread), once; again, it only returns them. */
    fun init(context: Context): Downloads {
        if (started) return this
        started = true
        app = context.applicationContext
        val db = StandaloneDatabaseProvider(app)
        cache = SimpleCache(File(dir(), "media"), NoOpCacheEvictor(), db)
        manager = DownloadManager(app, db, cache, Upstream(), Executors.newFixedThreadPool(2)).apply {
            maxParallelDownloads = 1
            minRetryCount = 3
            requirements = requirements()
            addListener(Media3Listener())
        }
        val (read, dropped) = Holders.repaired(StoredCopy.decode(stateFile().takeIf { it.isFile }?.readText()))
        copies = read
        app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = later(2_000)
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = later(2_000)
        })
        worker.execute {
            // Twins a state of 0.10.1 kept: their playbacks stopped, their own files deleted, never the pieces
            // they shared with the copy kept.
            if (dropped.isNotEmpty()) {
                dropped.forEach { stopLive(it); subtitleDir(it).deleteRecursively(); imageFile(it).delete() }
                save(copies)
            }
            pump()
        }
        return this
    }

    private fun dir() = File(app.filesDir, "downloads")
    private fun stateFile() = File(dir(), "state.json")
    private fun subtitleDir(c: StoredCopy) = File(dir(), "subtitles/${c.id}")
    fun imageFile(c: StoredCopy) = File(dir(), "images/${c.id}")

    /** subtitleFile is a stored text track; picturesFile a stretch of a stored track of pictures. */
    fun subtitleFile(c: StoredCopy, track: String) = File(subtitleDir(c), "$track.vtt")
    fun picturesFile(c: StoredCopy, track: String, part: Int) = File(subtitleDir(c), "$track/$part.pgs")

    // ---- What the screens and the site read ----

    /** listen has the screens hear each change (on the main thread); unlisten stops it. */
    fun listen(r: Runnable) = listeners.add(r)
    fun unlisten(r: Runnable) = listeners.remove(r)

    /** of is a profile's copies of a server, latest first. */
    fun of(origin: String, profileId: String): List<StoredCopy> =
        copies.filter { it.origin == origin && it.holder(profileId)?.visible == true }.sortedByDescending { it.addedAt }

    /**
     * held is the copy of a title a profile holds: the latest it can play (on the device, its own), else the
     * latest. A profile may hold two of a title (another quality asked later): the one on the device plays.
     */
    fun held(origin: String, profileId: String, titleId: String): StoredCopy? {
        val mine = of(origin, profileId).filter { it.ask.titleId == titleId }
        return mine.firstOrNull { it.complete && it.holder(profileId)?.state == Holder.HOLDING } ?: mine.firstOrNull()
    }

    /** byId is a copy by its ID. */
    fun byId(id: String): StoredCopy? = copies.firstOrNull { it.id == id }

    /** has says whether the device keeps anything of a server. */
    fun has(origin: String): Boolean = copies.any { it.origin == origin && it.visibleHolders.isNotEmpty() }

    /** download is Media3's state of a copy's pieces, while they come. */
    fun download(c: StoredCopy): Download? = c.key?.let { key -> manager.currentDownloads.firstOrNull { it.request.id == key } }

    /** size is what a copy takes now, for the screens (main thread). */
    fun size(c: StoredCopy): Long = if (c.complete) c.bytes else download(c)?.bytesDownloaded ?: 0L

    // What a copy's pieces take in the store now (any thread).
    private fun stored(c: StoredCopy): Long {
        val key = c.key ?: return 0
        val prefix = Store.uri(key, "")
        return cache.keys.filter { it.startsWith(prefix) }.sumOf { k -> cache.getCachedSpans(k).sumOf { it.length } }
    }

    /** usage is what a server's downloads take: how many, how much. */
    fun usage(origin: String): Pair<Int, Long> = copies.filter { it.origin == origin && it.state != GONE }.let { list -> list.size to list.sumOf { size(it) + if (it.complete) 0 else subtitleBytes(it) } }

    /** free is the space left for downloads. */
    fun free(): Long = dir().apply { mkdirs() }.usableSpace

    var mobileData: Boolean
        get() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(MOBILE_DATA, false)
        set(on) {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(MOBILE_DATA, on).apply()
            manager.requirements = requirements()
            later(0)
        }

    // Wi-Fi (an unmetered network) by default; storage that isn't low.
    private fun requirements() = Requirements(
        (if (mobileData) Requirements.NETWORK else Requirements.NETWORK_UNMETERED) or Requirements.DEVICE_STORAGE_NOT_LOW,
    )

    /** waitingForNetwork says the downloads wait for Wi-Fi (or any network). */
    fun waitingForNetwork(): Boolean = requirements().getNotMetRequirements(app) and (Requirements.NETWORK or Requirements.NETWORK_UNMETERED) != 0

    /** paused says the downloads wait while a title plays. */
    val pausedForWatching: Boolean get() = watchingNow

    /** profile is the profile last chosen online on a server (its ID and name), which offline shows. */
    fun profile(origin: String): Pair<String, String>? {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = prefs.getString(PROFILE + origin, null) ?: return null
        return id to (prefs.getString(PROFILE_NAME + origin, null) ?: "")
    }

    /** chose keeps the profile a server's site is on (its name when known). */
    fun chose(origin: String, profileId: String, name: String? = null) {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val was = prefs.getString(PROFILE + origin, null)
        if (was == profileId && name == null) return
        prefs.edit().putString(PROFILE + origin, profileId).apply { if (name != null) putString(PROFILE_NAME + origin, name) }.apply()
        // Another profile on: what waited for it (its PIN, kids mode) is tried now.
        if (was != profileId) worker.execute {
            val next = Queue.profileOn(copies, origin, profileId)
            if (next != copies) {
                save(next)
                pump()
            }
        }
    }

    /** learnProfile asks the server which profile its site is on now. */
    fun learnProfile(origin: String) = worker.execute {
        val me = ServerApi(origin).get("/me")
        val p = if (me.status == 200) me.json()?.optJSONObject("activeProfile") else null
        val id = p?.optString("id")
        if (id != null && Ids.opaque(id)) chose(origin, id, p.optString("name").take(100))
    }

    // ---- What the site and the screens ask ----

    /** Result is the answer to a download's request: queued (or held already), or why not. */
    class Result(val error: String? = null, val needBytes: Long = 0, val freeBytes: Long = 0)

    /**
     * enqueue asks for a download for a profile: the title's copy is read from the server first (its tracks,
     * size, length). A copy the device already has (the same copy, etag and delivery asked) is the profile's
     * too, once its own play is answered.
     */
    fun enqueue(origin: String, profileId: String, ask: Ask, subtitles: List<String>, done: (Result) -> Unit) = worker.execute {
        done(
            try {
                enqueueNow(origin, profileId, ask, subtitles)
            } catch (_: IOException) {
                // The device's storage full as the state is written.
                Result("no-space", 0, maxOf(free(), 0))
            },
        )
        notifyChanged()
    }

    private fun enqueueNow(origin: String, profileId: String, ask: Ask, subtitles: List<String>): Result {
        val page = ServerApi(origin).get("/titles/${ask.titleId}")
        if (page.status == 0) return Result("unreachable")
        val title = page.json()
        if (page.status != 200 || title == null) return Result("not-found")
        val copies0 = title.optJSONArray("copies")
        val copy = (0 until (copies0?.length() ?: 0)).mapNotNull { copies0?.optJSONObject(it) }.firstOrNull { it.optString("id") == ask.versionId }
            ?: return Result("not-found")
        // A copy of several parts is never delivered as a file: only converted.
        if (!ask.converted && copy.optInt("parts", 1) > 1) return Result("not-found")
        val etag = copy.optString("etag")
        val forced = copy.optJSONArray("subtitleTracks")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }
            ?.filter { it.optBoolean("forced") }?.map { it.optString("id") } ?: emptyList()
        val asked = (subtitles + forced).distinct().filter { Ids.subtitle(it) }
        val have = copies.firstOrNull { it.origin == origin && it.state != GONE && Holders.isCopy(it, ask, etag) }
        if (have != null && have.state == StoredCopy.REFUSED) {
            // Asked again: tried again, with what it has (under the copy's id now).
            update(have.id) { Holders.askedAgain(Subtitles.asking(it.copy(ask = ask), asked), profileId, asked) }
            later(0)
            return Result()
        }
        if (have != null) {
            val h = have.holder(profileId)
            if (h != null && h.visible && h.state != Holder.REFUSED) {
                // It has it already: asked under the copy's id now, from then on.
                Holders.heldAlready(have, profileId, ask)?.takeIf { it != have }?.let { put(it) }
                return Result()
            }
            // Another profile's copy: this one's subtitles are its own, those the copy lacks fetched with its play.
            update(have.id) { Holders.waitingFor(Subtitles.asking(it.copy(ask = ask), asked), profileId, asked) }
            later(0)
            return Result()
        }
        val durationMs = copy.optLong("durationMs")
        val need = Space.need(ask, copy.optLong("size"), durationMs)
        val free = free() - reserved()
        if (need > free) return Result("no-space", need, maxOf(free, 0))
        val c = StoredCopy(
            id = UUID.randomUUID().toString().replace("-", ""),
            origin = origin, ask = ask, subtitlesAsked = asked,
            title = TitleInfo.of(title, durationMs), copy = copy, state = StoredCopy.QUEUED,
            addedAt = System.currentTimeMillis(), holders = listOf(Holder(profileId, Holder.HOLDING, subtitles = asked)), expectedBytes = need,
        )
        save(copies + c)
        later(0)
        return Result()
    }

    /** pause holds a copy's download by hand; a conversion's playback stops (its transcode freed), a file's keeps its ticket. */
    fun pause(id: String) = worker.execute {
        val c = byId(id) ?: return@execute
        if (c.complete) return@execute
        hold(c)
        if (Pauses.stops(c, StoredCopy.USER)) stopLive(c)
        update(id) { Pauses.paused(it, StoredCopy.USER) }
        // The next one goes on now, not at the queue's next look.
        pump()
    }

    /** resume lets a paused one (by hand, or for want of space) go on. */
    fun resume(id: String) = worker.execute {
        update(id) { it.copy(pause = null, retryAt = 0, tries = 0) }
        cancelSpaceNotice()
        pump()
    }

    /** delete deletes a copy for a profile; the file goes when no profile is left with it. */
    fun delete(id: String, profileId: String) = worker.execute {
        val c = byId(id) ?: return@execute
        val h = c.holder(profileId) ?: return@execute
        var next = if (h.reports.isEmpty()) c.copy(holders = c.holders - h) else c.withHolder(h.copy(state = Holder.REMOVED))
        if (!Holders.kept(next)) next = dropMedia(next)
        put(next)
        pump()
    }

    /** deleteForEveryone deletes a copy from the device, whoever holds it (the storage page). */
    fun deleteForEveryone(id: String) = worker.execute {
        val c = byId(id) ?: return@execute
        val left = c.holders.filter { it.reports.isNotEmpty() }.map { it.copy(state = Holder.REMOVED) }
        put(dropMedia(c.copy(holders = left)))
        pump()
    }

    /** removeServer deletes all a server keeps here (with its waiting reports); then runs on the main thread. */
    fun removeServer(origin: String, then: () -> Unit) = worker.execute {
        copies.filter { it.origin == origin }.forEach { dropMedia(it) }
        save(copies.filter { it.origin != origin })
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(PROFILE + origin).remove(PROFILE_NAME + origin).apply()
        main.post(then)
    }

    /** report keeps a viewing's progress or stop for the profile, then sends what waits, in order. */
    fun report(id: String, profileId: String, r: Report) = worker.execute {
        val c = byId(id) ?: return@execute
        val h = c.holder(profileId) ?: return@execute
        update(id) { it.withHolder(h.copy(reports = Reports.added(h.reports, r), positionMs = r.positionMs)) }
        if (online()) flush(id, profileId)
    }

    /** watching says a title starts (true) or stops playing: the queue waits meanwhile (main thread). */
    fun watching(on: Boolean) {
        if (!started) return
        val was = watching > 0
        watching = maxOf(0, watching + if (on) 1 else -1)
        val now = watching > 0
        if (was == now) return
        watchingNow = now
        if (now) {
            manager.pauseDownloads()
            // A conversion's playback stops: its transcode goes to the viewer. A file's keeps its ticket.
            worker.execute {
                copies.filter { it.live != null && it.ask.converted && !it.complete }.forEach { c ->
                    hold(c)
                    stopLive(c)
                    update(c.id) { it.copy(live = null) }
                }
            }
        } else {
            manager.resumeDownloads()
            later(0)
        }
        notifyChanged()
    }

    /** backOnline is told the app's back online with a server: the queue goes on, the reports go. */
    fun backOnline() = later(0)

    // ---- The queue (worker) ----

    private fun pump() {
        if (!online()) return
        flushAll()
        if (watchingNow) return
        val now = System.currentTimeMillis()
        // Profiles getting a copy the device has: a play, then a stop at once.
        Queue.reusing(copies, now).forEach { (c, h) -> reuse(c, h) }
        if (requirements().getNotMetRequirements(app) != 0) {
            notifyChanged()
            return
        }
        // One copy at a time: the next ones are tried only while those before them wait.
        val tried = HashSet<String>()
        while (true) {
            val c = Queue.current(copies.filter { it.id !in tried }, now) ?: break
            tried += c.id
            go(c)
            if (!Queue.movesOn(byId(c.id), System.currentTimeMillis())) break
        }
        // The next try of what waits.
        Queue.nextTry(copies, System.currentTimeMillis())?.let { schedule(it - System.currentTimeMillis()) }
    }

    // go starts or carries on a copy's download.
    private fun go(c: StoredCopy) {
        val live = c.live
        val nowS = System.currentTimeMillis() / 1000
        val d = c.key?.let {
            try {
                manager.downloadIndex.getDownload(it)
            } catch (_: IOException) {
                null
            }
        }
        if (d?.state == Download.STATE_COMPLETED && c.subtitlesDone) {
            // All here already, its ticket ended meanwhile or not: no new play (a conversion's would start over).
            completed(d.request.id, d.bytesDownloaded)
            return
        }
        if (live == null || nowS - live.playAt > TICKET_FOR) {
            if (live != null) stopLive(c)
            start(c)
            return
        }
        val key = c.key ?: return start(c)
        when (d?.state) {
            Download.STATE_COMPLETED -> completed(key, d.bytesDownloaded)
            // Media3 has it; after the app's restart its manager starts paused, until the service runs.
            Download.STATE_QUEUED, Download.STATE_DOWNLOADING, Download.STATE_RESTARTING -> wake()
            else -> fetchThenRun(c)
        }
    }

    // start makes the download's play, then lets Media3 fetch the pieces.
    private fun start(c0: StoredCopy) {
        var c = c0
        val api = ServerApi(c.origin)
        // The play is for a profile holding the copy (profileId), whatever profile the session is on: the one
        // whose play it was, else the first.
        val profile = Holders.downloader(c)
        if (profile == null) {
            put(dropMedia(c))
            return
        }
        val a = api.post("/playback", c.ask.playBody(profile))
        if (a.status != 201 && a.status != 200) {
            val o = Refusal.of(a.status, a.type, a.detail)
            val tries = c.tries + 1
            put(
                if (o.retry) c.copy(live = null, reason = o.reason, peer = o.peer, tries = tries, retryAt = System.currentTimeMillis() + Refusal.backoff(tries))
                else c.copy(live = null, state = StoredCopy.REFUSED, reason = o.reason, peer = o.peer),
            )
            if (!o.retry) hold(c)
            return
        }
        val answer = PlayAnswer.parse(a.text, c.ask)
        if (answer == null) {
            a.json()?.optString("id")?.takeIf { Ids.opaque(it) }?.let { stop(api, it) }
            put(c.copy(live = null, state = StoredCopy.REFUSED, reason = Refusal.UNAVAILABLE, peer = false))
            return
        }
        val key = Store.keyOf(c, answer.facts, answer.id, copies)
        val twin = Store.twin(c, answer.facts, copies)
        if (twin != null) {
            // What the server makes is another copy's here (asked otherwise, made the same): that one is this one's.
            stop(api, answer.id)
            if (c.key != null && c.key != key) dropMedia(c)
            save(copies.filter { it.id != c.id }.map { if (it.id == twin.id) Holders.merged(it, c) else it })
            later(0)
            return
        }
        // What it has of the same copy, before a conversion's pieces are dropped: their space is free again then.
        val got = if (c.facts == answer.facts) stored(c) else 0L
        if (c.key != null && c.key != key) {
            // The server made something else than the pieces kept (the copy changed, another cap, a second
            // conversion): over again, queued as a new one (not gone: paused for want of space below, it's resumed
            // and goes on).
            c = dropMedia(c).copy(state = StoredCopy.QUEUED, subtitles = emptyList(), subtitlesDone = false, bytes = 0)
        }
        // The space it needs, now its cap is known; what it has already counts.
        val need = Space.need(c.ask, c.copy.optLong("size"), c.title.durationMs, answer.facts.maxBitrateKbps)
        if (need - got > free() - reserved(c.id)) {
            stop(api, answer.id)
            hold(c)
            put(c.copy(live = null, pause = StoredCopy.SPACE, expectedBytes = need))
            spaceNotice()
            return
        }
        val nowS = System.currentTimeMillis() / 1000
        val holder = c.holder(profile)!!
        c = c.copy(
            key = key, facts = answer.facts, live = Live(answer.id, answer.ticket, profile, nowS, got), state = StoredCopy.DOWNLOADING,
            reason = null, peer = false, tries = 0, retryAt = 0, expectedBytes = need,
        ).withHolder(holder.copy(state = Holder.HOLDING, playbackId = answer.id, playAt = nowS, reason = null, peer = false, retryAt = 0))
        if (answer.title != null) c = c.copy(title = TitleInfo.of(answer.title, c.title.durationMs).let { if (it.name.isEmpty()) c.title else it })
        if (!c.subtitlesDone) c = c.copy(subtitles = Subtitles.chosen(c, answer.subtitles, c.copy.optJSONArray("subtitleTracks")))
        put(c)
        fetchImage(c)
        fetchThenRun(c)
    }

    // fetchThenRun fetches the copy's subtitles under its ticket, unless they're in already, then lets Media3
    // fetch its pieces: a copy tried again after its subtitles failed fetches them again first, or it would
    // come without them.
    private fun fetchThenRun(c: StoredCopy) {
        if (!c.subtitlesDone) {
            val failed = fetchSubtitles(c)
            if (failed != null) {
                val now = byId(c.id) ?: return
                if (SubtitleAnswer.of(failed.status, failed.type) == SubtitleAnswer.ENDED) {
                    // The ticket ended (the server restarted, an operator's stop): as for the pieces.
                    after(now, Failures.next(failed.status, failed.type, failed.detail, ticket = true, progressed = false, failures = now.failures))
                    return
                }
                val tries = now.tries + 1
                put(now.copy(tries = tries, retryAt = System.currentTimeMillis() + Refusal.backoff(tries), reason = Refusal.BUSY))
                return
            }
        }
        byId(c.id)?.let { run(it) }
    }

    // run lets Media3 fetch a copy's pieces under its ticket.
    private fun run(c: StoredCopy) {
        val key = c.key ?: return
        val facts = c.facts ?: return
        // Tried again: no longer waiting, whatever kept it (its tries stay, for the next wait).
        if (c.reason != null) update(c.id) { it.copy(reason = null, peer = false) }
        val request = DownloadRequest.Builder(key, Uri.parse(Store.uri(key, facts.source)))
            .setMimeType(if (facts.hls) MimeTypes.APPLICATION_M3U8 else null)
            .build()
        main.post { manager.addDownload(request, Download.STOP_REASON_NONE) }
        wake()
    }

    // wake has Media3 fetch what it has (unless a title plays), in the service that keeps it going.
    private fun wake() = main.post {
        if (watching > 0) manager.pauseDownloads() else manager.resumeDownloads()
        try {
            DownloadService.start(app, DownloadsService::class.java)
        } catch (_: RuntimeException) {
            // Out of sight, Android may refuse to start it: it starts the next time the app's open.
        }
    }

    private fun hold(c: StoredCopy) {
        val key = c.key ?: return
        main.post { manager.setStopReason(key, HELD) }
    }

    // A profile getting the copy the device has: its own play, then its stop at once, no bytes read.
    private fun reuse(c: StoredCopy, h: Holder) {
        val api = ServerApi(c.origin)
        val a = api.post("/playback", c.ask.playBody(h.profileId))
        val now = System.currentTimeMillis()
        if (a.status != 201 && a.status != 200) {
            val o = Refusal.of(a.status, a.type, a.detail)
            update(c.id) {
                it.withHolder(
                    if (o.retry) h.copy(reason = o.reason, peer = o.peer, retryAt = now + Refusal.backoff(2))
                    else h.copy(state = Holder.REFUSED, reason = o.reason, peer = o.peer),
                )
            }
            if (!o.retry) dropUnwanted(c.id)
            return
        }
        val answer = PlayAnswer.parse(a.text, c.ask)
        val id = answer?.id ?: a.json()?.optString("id")?.takeIf { Ids.opaque(it) }
        val stored = c.facts
        if (stored == null) {
            id?.let { stop(api, it) }
            return
        }
        val verdict = answer?.let { Reuse.verdict(stored, c.ask, it.facts) }
        // The subtitles this profile asked for that the copy hasn't got, fetched under its own ticket before its stop.
        if (verdict == Reuse.Verdict.SAME) fetchMissing(c, h.profileId, answer)
        id?.let { stop(api, it) }
        update(c.id) {
            it.withHolder(
                when (verdict) {
                    Reuse.Verdict.SAME -> h.copy(state = Holder.HOLDING, playbackId = answer.id, playAt = now / 1000, reason = null, peer = false)
                    Reuse.Verdict.CHANGED -> h.copy(state = Holder.REFUSED, reason = Refusal.CHANGED)
                    Reuse.Verdict.LOWER -> h.copy(state = Holder.REFUSED, reason = Refusal.QUALITY)
                    null -> h.copy(state = Holder.REFUSED, reason = Refusal.UNAVAILABLE)
                },
            )
        }
        if (verdict != Reuse.Verdict.SAME) dropUnwanted(c.id)
    }

    // dropUnwanted deletes a copy's media once no profile holds it or waits for it: the profile left waiting for a
    // copy another one deleted, then refused it, can't play it (its media stayed, taking room, for nobody).
    private fun dropUnwanted(id: String) {
        val c = byId(id) ?: return
        if (c.state != GONE && !Holders.kept(c)) put(dropMedia(c))
    }

    // The chosen subtitle tracks, fetched under the ticket before the download's stop: text whole, pictures
    // by stretches. A track the server doesn't serve (404 not-found) is left out. null once all are in; else the
    // answer that stopped it (status 0: not written, the storage full), the rest tried again later.
    private fun fetchSubtitles(c: StoredCopy): ServerApi.Answer? {
        val live = c.live ?: return ServerApi.Answer(0)
        val api = ServerApi(c.origin)
        val dir = subtitleDir(c).apply { mkdirs() }
        var tracks = c.subtitles
        for (t in c.subtitles) {
            if (t.stored) continue
            val kept = fetchTrack(api, live.ticket, dir, t).let { (kept, stopped) -> stopped?.let { return it }; kept }
            tracks = tracks.map { if (it.id == t.id) it.copy(stored = kept) else it }
            update(c.id) { it.copy(subtitles = tracks) }
        }
        update(c.id) { it.copy(subtitles = tracks.filter { it.stored }, subtitlesDone = true) }
        return null
    }

    // fetchTrack fetches one subtitle track under a ticket: whether it's kept (false: not served), or the answer
    // that stopped it (status 0: not written, the storage full).
    private fun fetchTrack(api: ServerApi, ticket: String, dir: File, t: SubTrack): Pair<Boolean, ServerApi.Answer?> {
        if (t.form == "text") {
            val a = api.get("/stream/$ticket/subtitles/${t.id}/whole", TEXT_MOST, 120_000)
            return when (SubtitleAnswer.of(a.status, a.type)) {
                SubtitleAnswer.STORED -> if (written(File(dir, "${t.id}.vtt"), a.body)) true to null else false to ServerApi.Answer(0)
                SubtitleAnswer.NOT_SERVED -> false to null
                else -> false to a
            }
        }
        val trackDir = File(dir, t.id).apply { mkdirs() }
        for (part in 0 until t.parts) {
            val file = File(trackDir, "$part.pgs")
            if (file.isFile) continue
            val a = api.get("/stream/$ticket/pictures/${t.id}/$part", PICTURES_MOST, 120_000)
            val got = SubtitleAnswer.of(a.status, a.type)
            if (got == SubtitleAnswer.NOT_SERVED && part == 0) return false to null
            when (got) {
                SubtitleAnswer.STORED -> if (!written(file, a.body)) return false to ServerApi.Answer(0)
                // A stretch with nothing in it.
                SubtitleAnswer.NOT_SERVED -> if (!written(file, ByteArray(0))) return false to ServerApi.Answer(0)
                else -> return false to a
            }
        }
        return true to null
    }

    // fetchMissing fetches, under a profile's own play of a copy the device has, the subtitle tracks it asked for
    // that the copy lacks. One that fails is left out: the profile has the copy without it.
    private fun fetchMissing(c: StoredCopy, profileId: String, answer: PlayAnswer) {
        val missing = Subtitles.missing(c, profileId)
        if (missing.isEmpty()) return
        val api = ServerApi(c.origin)
        val dir = subtitleDir(c).apply { mkdirs() }
        val tracks = c.copy.optJSONArray("subtitleTracks")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } } ?: emptyList()
        val parts = Stretches.count(c.title.durationMs)
        for (id in missing) {
            val form = answer.subtitles[id] ?: continue
            val t = SubTrack(id, form, tracks.firstOrNull { it.optString("id") == id } ?: JSONObject().put("id", id), if (form == "picture") parts else 1)
            val (kept, _) = fetchTrack(api, answer.ticket, dir, t)
            if (kept) update(c.id) { now -> if (now.subtitles.any { it.id == id }) now else now.copy(subtitles = now.subtitles + t.copy(stored = true)) }
        }
    }

    private fun fetchImage(c: StoredCopy) {
        val address = c.title.image ?: return
        val file = imageFile(c)
        if (file.isFile) return
        val a = ServerApi(c.origin).image(address)
        if (a.status == 200 && a.body.isNotEmpty()) written(file, a.body)
    }

    // Media3 has every piece: the download's stop (without at: it has the copy).
    private fun completed(key: String, bytes: Long) {
        val c = copies.firstOrNull { it.key == key } ?: return
        if (c.complete) return
        c.live?.let { stop(ServerApi(c.origin), it.playbackId) }
        put(c.copy(state = StoredCopy.COMPLETE, live = null, reason = null, bytes = bytes + subtitleBytes(c)))
        pump()
    }

    private fun failed(key: String, error: Exception?) {
        val c = copies.firstOrNull { it.key == key } ?: return
        if (c.complete || c.state == GONE) return
        if (noSpace(error)) {
            // Paused as by hand: a conversion's transcode isn't held on the server while it waits for space.
            hold(c)
            if (Pauses.stops(c, StoredCopy.SPACE)) stopLive(c)
            put(Pauses.paused(c, StoredCopy.SPACE))
            spaceNotice()
            // The next one is tried now (it may fit), not at the queue's next look.
            pump()
            return
        }
        val http = httpError(error)
        val (type, detail) = Failures.problem(http?.responseBody)
        val live = c.live
        val progressed = live != null && stored(c) > live.fromBytes
        after(c, Failures.next(http?.responseCode ?: 0, type, detail, live != null, progressed, c.failures))
    }

    // after does what follows a failure under the copy's ticket (Failures).
    private fun after(c: StoredCopy, failure: Failures.Next) {
        val now = System.currentTimeMillis()
        when (val next = failure) {
            is Failures.Stopped, is Failures.GiveUp -> {
                stopLive(c)
                hold(c)
                val reason = if (next is Failures.Stopped) Refusal.STOPPED else Refusal.FAILED
                put(c.copy(live = null, state = StoredCopy.REFUSED, reason = reason, peer = false, failures = next.failures))
                // The queue goes on, after what it's doing now (the copy's own try, maybe).
                later(0)
                return
            }
            // A ticket the server ended (a restart, a conversion let go, its 24 hours): a new play.
            is Failures.Renew -> {
                stopLive(c)
                val wait = next.delayMs > 1_000
                put(c.copy(live = null, failures = next.failures, retryAt = if (wait) now + next.delayMs else 0, reason = if (wait) Refusal.BUSY else c.reason))
            }
            is Failures.Retry -> {
                val tries = c.tries + 1
                put(c.copy(tries = tries, failures = next.failures, retryAt = now + Refusal.backoff(tries), reason = Refusal.BUSY))
            }
        }
        later(1_000)
    }

    private fun httpError(e: Throwable?): androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException? {
        var t = e
        while (t != null) {
            if (t is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) return t
            t = t.cause
        }
        return null
    }

    private fun noSpace(e: Throwable?): Boolean {
        var t = e
        while (t != null) {
            val m = t.message ?: ""
            if ("ENOSPC" in m || "No space" in m) return true
            t = t.cause
        }
        return false
    }

    private fun stop(api: ServerApi, playbackId: String) {
        api.post("/playback/$playbackId/stop", JSONObject())
    }

    private fun stopLive(c: StoredCopy) {
        c.live?.let { stop(ServerApi(c.origin), it.playbackId) }
    }

    // ---- Reports (worker) ----

    private fun flushAll() {
        copies.forEach { c -> c.holders.filter { it.reports.isNotEmpty() }.forEach { flush(c.id, it.profileId) } }
    }

    // flush sends a profile's reports of a copy in order: past the 30 days of its download playback, a fresh
    // one first (a play and a stop, no bytes read); refused for good, the reports are dropped.
    private fun flush(id: String, profileId: String) {
        var renewed = false
        while (true) {
            val c = byId(id) ?: return
            val h = c.holder(profileId) ?: return
            if (h.reports.isEmpty()) {
                if (!h.visible) purge(id, profileId)
                return
            }
            val nowS = System.currentTimeMillis() / 1000
            if (h.playbackId == null || Reports.renewalDue(h.playAt, nowS)) {
                if (renewed || !renew(c, h)) return
                renewed = true
                continue
            }
            val r = h.reports.first()
            val a = ServerApi(c.origin).post("/playback/${h.playbackId}/${if (r.stop) "stop" else "progress"}", r.body())
            when (Reports.sent(a.status)) {
                Reports.Sent.DONE, Reports.Sent.DROP -> dropReport(id, profileId, r)
                Reports.Sent.RENEW -> if (renewed) dropReport(id, profileId, r) else update(id) { it.withHolder(h.copy(playAt = 0)) }
                Reports.Sent.LATER -> return
            }
        }
    }

    private fun dropReport(id: String, profileId: String, r: Report) = update(id) { c ->
        c.holder(profileId)?.let { h -> c.withHolder(h.copy(reports = h.reports - r)) } ?: c
    }

    private fun renew(c: StoredCopy, h: Holder): Boolean {
        val api = ServerApi(c.origin)
        val a = api.post("/playback", c.ask.playBody(h.profileId))
        if (a.status != 201 && a.status != 200) {
            if (!Refusal.of(a.status, a.type, a.detail).retry) update(c.id) { it.withHolder(h.copy(reports = emptyList())) }
            return false
        }
        val answer = PlayAnswer.parse(a.text, c.ask)
        val id = answer?.id ?: a.json()?.optString("id")?.takeIf { Ids.opaque(it) }
        id?.let { stop(api, it) }
        if (answer == null || answer.facts.etag != c.facts?.etag) {
            // The copy changed, or the answer can't be read: those reports will never be taken.
            update(c.id) { it.withHolder(h.copy(reports = emptyList())) }
            return false
        }
        update(c.id) { it.withHolder(h.copy(playbackId = answer.id, playAt = System.currentTimeMillis() / 1000)) }
        return true
    }

    private fun purge(id: String, profileId: String) = update(id) { c -> c.copy(holders = c.holders.filter { it.profileId != profileId }) }

    // ---- Keeping the state ----

    private const val GONE = StoredCopy.GONE

    private fun dropMedia(c: StoredCopy): StoredCopy {
        stopLive(c)
        c.key?.let { key ->
            main.post { manager.removeDownload(key) }
        }
        subtitleDir(c).deleteRecursively()
        imageFile(c).delete()
        return c.copy(state = GONE, live = null, key = null, bytes = 0)
    }

    private fun subtitleBytes(c: StoredCopy): Long = subtitleDir(c).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    // What the downloads waiting or under way still need (a new one's ask); those still to come before the one
    // starting (its play).
    private fun reserved(): Long = Space.reserving(copies).sumOf { maxOf(0L, it.expectedBytes - stored(it)) }

    private fun reserved(starting: String): Long = Space.ahead(copies, starting).sumOf { maxOf(0L, it.expectedBytes - stored(it)) }

    private fun update(id: String, change: (StoredCopy) -> StoredCopy) {
        val c = byId(id) ?: return
        put(change(c))
    }

    private fun put(c0: StoredCopy) {
        // A copy nobody holds any more, and with nothing left to report, goes.
        val c = Holders.settled(c0)
        val drop = c.holders.isEmpty()
        save(if (drop) copies.filter { it.id != c.id } else if (copies.any { it.id == c.id }) copies.map { if (it.id == c.id) c else it } else copies + c)
    }

    @Synchronized
    private fun save(list: List<StoredCopy>) {
        copies = list
        try {
            writeAtomically(stateFile(), StoredCopy.encode(list).toByteArray())
        } catch (_: IOException) {
            // The device's storage full: the state holds on here, and is written with the next change.
        }
        notifyChanged()
    }

    // written writes a file whole, false when it couldn't be (the storage full): tried again later.
    private fun written(file: File, bytes: ByteArray): Boolean = try {
        writeAtomically(file, bytes)
        true
    } catch (_: IOException) {
        false
    }

    private fun writeAtomically(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    private fun notifyChanged() = main.post { listeners.forEach { it.run() } }

    // later has the queue looked at in ms; schedule, unless it will be sooner already.
    private fun later(ms: Long) = at(ms, true)

    private fun schedule(ms: Long) = at(maxOf(ms, 1_000), false)

    private fun at(ms: Long, force: Boolean) {
        main.post { atNow(ms, force) }
    }

    private fun atNow(ms: Long, force: Boolean) {
        val due = android.os.SystemClock.uptimeMillis() + ms
        if (force || pumpAt == 0L || due < pumpAt) {
            main.removeCallbacks(pumpLater)
            main.postAtTime(pumpLater, due)
            pumpAt = due
        }
    }

    private fun online(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    // ---- Media3 ----

    private class Media3Listener : DownloadManager.Listener {
        override fun onDownloadChanged(downloadManager: DownloadManager, download: Download, finalException: Exception?) {
            val key = download.request.id
            when (download.state) {
                Download.STATE_COMPLETED -> worker.execute { completed(key, download.bytesDownloaded) }
                Download.STATE_FAILED -> worker.execute { failed(key, finalException) }
                else -> Unit
            }
            notifyChanged()
        }

        override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
            // What Media3 didn't know of the copy's pieces goes too.
            val prefix = Store.uri(download.request.id, "")
            worker.execute { cache.keys.filter { it.startsWith(prefix) }.forEach { cache.removeResource(it) } }
        }

        override fun onRequirementsStateChanged(downloadManager: DownloadManager, requirements: Requirements, notMetRequirements: Int) {
            notifyChanged()
            if (notMetRequirements == 0) later(0)
        }
    }

    /**
     * Upstream fetches the stored pieces' names (Store.uri) from the server: under the copy's ticket of now,
     * with the sign-in cookies as they are at that moment, keeping those the server sends back. Without a
     * ticket, the read fails (the queue makes a new play).
     */
    private class Upstream : DataSource.Factory {
        override fun createDataSource(): DataSource = Source(
            DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(false)
                .setConnectTimeoutMs(15_000)
                // A conversion's segment may take a while to be made (the server waits a minute at most).
                .setReadTimeoutMs(90_000)
                .createDataSource(),
        )
    }

    private class Source(private val http: DefaultHttpDataSource) : DataSource {
        private var uri: Uri? = null

        override fun addTransferListener(transferListener: TransferListener) = http.addTransferListener(transferListener)

        // A piece the server can't give yet (503: a conversion's segment not made in time) is asked again here,
        // as its Retry-After says, rather than failing the download: Media3 would give up after a few tries.
        override fun open(dataSpec: DataSpec): Long {
            val (key, piece) = Store.parse(dataSpec.uri.toString()) ?: throw IOException("not a stored piece")
            uri = dataSpec.uri
            var waited = 0L
            while (true) {
                val c = copies.firstOrNull { it.key == key } ?: throw IOException("no such copy")
                val live = c.live ?: throw IOException("no ticket now")
                val cookie = ServerApi.cookies(c.origin)
                if (cookie != null) http.setRequestProperty("Cookie", cookie) else http.clearRequestProperty("Cookie")
                try {
                    val length = http.open(dataSpec.buildUpon().setUri(Store.streamUrl(c.origin, live.ticket, piece)).build())
                    ServerApi.keepCookies(c.origin, http.responseHeaders)
                    return length
                } catch (e: HttpDataSource.InvalidResponseCodeException) {
                    val retryAfter = e.headerFields.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }?.value?.firstOrNull()
                    val wait = Queue.segmentWait(e.responseCode, retryAfter, waited) ?: throw e
                    http.close()
                    try {
                        Thread.sleep(wait)
                    } catch (_: InterruptedException) {
                        // Media3 stops the download (a title plays, the user paused it).
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("stopped while waiting for a piece")
                    }
                    waited += wait
                }
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = http.read(buffer, offset, length)

        // The stored name, never the address with its ticket.
        override fun getUri(): Uri? = uri

        override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()

        override fun close() {
            uri = null
            http.close()
        }
    }

    /** readFactory reads stored pieces only, for the players: nothing is fetched. */
    fun readFactory(): DataSource.Factory = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(null).setCacheWriteDataSinkFactory(null)

    /** playable is the stored copy whose first piece an address names, when the server's page may play it. */
    fun playable(url: String, origin: String): StoredCopy? {
        val (key, piece) = Store.parse(url) ?: return null
        return copies.firstOrNull { it.key == key && it.origin == origin && it.complete && it.facts?.source == piece }
    }

    // ---- Notifications ----

    /** notification is the download service's, while it runs. */
    fun notification(context: Context, downloads: List<Download>, notMet: Int): Notification {
        channel(context)
        val first = downloads.firstOrNull()?.request?.id?.let { key -> copies.firstOrNull { it.key == key } }
        return DownloadNotificationHelper(context, CHANNEL).buildProgressNotification(
            context, R.drawable.ic_notification, first?.let { openList(context, it) }, first?.title?.name, downloads, notMet,
        )
    }

    private fun openList(context: Context, c: StoredCopy): PendingIntent? {
        val profile = c.live?.profileId ?: c.visibleHolders.firstOrNull()?.profileId ?: return null
        return PendingIntent.getActivity(
            context, 0, DownloadsActivity.intent(context, c.origin, profile, false),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun channel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.downloads), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
            )
        }
    }

    // Out of space: the downloads pause, and say so.
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun spaceNotice() {
        channel(app)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(app, CHANNEL) else Notification.Builder(app)
        val c = copies.firstOrNull { it.pause == StoredCopy.SPACE }
        val n = builder.setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(app.getString(R.string.downloads_paused))
            .setContentText(app.getString(R.string.downloads_no_space))
            .setContentIntent(c?.let { openList(app, it) })
            .setAutoCancel(true)
            .build()
        try {
            app.getSystemService(NotificationManager::class.java).notify(SPACE_NOTIFICATION, n)
        } catch (_: SecurityException) {
            // Notifications not allowed: the list says it.
        }
    }

    private fun cancelSpaceNotice() = app.getSystemService(NotificationManager::class.java).cancel(SPACE_NOTIFICATION)
}
