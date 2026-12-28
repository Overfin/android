package io.github.overfin.android

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest

// What the app keeps of its downloads, and the rules it follows with them
// (MSFP Media playing 6, through the server's POST /playback with purpose
// download). Nothing here touches Android, so it's tested as it is.

/** Ask is what a download asks of the server: a title's copy, and the delivery chosen in the site's dialog. */
data class Ask(
    val titleId: String,
    val versionId: String,
    // "file" (the copy as it is) or "transcode".
    val delivery: String,
    // A conversion's size: its height (optional) and bitrate (required: the space it takes is reckoned from it).
    val maxHeight: Int? = null,
    val maxBitrateKbps: Int? = null,
    val audioTrack: String? = null,
) {
    val converted: Boolean get() = delivery == TRANSCODE

    /** sameExceptVersion says whether o asks the same as this but for the copy's id (its server gave it a new one). */
    fun sameExceptVersion(o: Ask): Boolean = copy(versionId = o.versionId) == o

    /** playBody is the play request for a profile: MSFP's, with Overfin's titleId and the profile it's for. */
    fun playBody(profileId: String): JSONObject {
        val body = JSONObject()
            .put("titleId", titleId)
            .put("purpose", "download")
            .put("versionId", versionId)
            .put("delivery", delivery)
            .put("device", "Overfin for Android")
            .put("profileId", profileId)
        audioTrack?.let { body.put("audioTrack", it) }
        if (converted) {
            val t = JSONObject()
            maxHeight?.let { t.put("maxHeight", it) }
            maxBitrateKbps?.let { t.put("maxBitrateKbps", it) }
            body.put("transcode", t)
        }
        return body
    }

    fun toJson(): JSONObject = JSONObject()
        .put("titleId", titleId).put("versionId", versionId).put("delivery", delivery)
        .putOpt("maxHeight", maxHeight).putOpt("maxBitrateKbps", maxBitrateKbps).putOpt("audioTrack", audioTrack)

    companion object {
        const val FILE = "file"
        const val TRANSCODE = "transcode"
        private val HEIGHTS = setOf(480, 720, 1080, 1440, 2160, 4320)

        /** parse reads an ask from the site (or the store), null when any of it isn't of its form. */
        fun parse(o: JSONObject): Ask? {
            val titleId = o.optString("titleId")
            val versionId = o.optString("versionId")
            val delivery = o.optString("delivery")
            if (!Ids.title(titleId) || !Ids.opaque(versionId)) return null
            val audio = if (o.has("audioTrack") && !o.isNull("audioTrack")) o.optString("audioTrack") else null
            if (audio != null && !Ids.audio(audio)) return null
            return when (delivery) {
                FILE -> if (o.has("maxHeight") || o.has("maxBitrateKbps")) null else Ask(titleId, versionId, FILE, audioTrack = audio)
                TRANSCODE -> {
                    val height = if (o.has("maxHeight")) o.optInt("maxHeight", -1) else null
                    val kbps = o.optInt("maxBitrateKbps", -1)
                    if (height != null && height !in HEIGHTS) return null
                    if (kbps < 1000 || kbps % 1000 != 0 || kbps > 1_000_000) return null
                    Ask(titleId, versionId, TRANSCODE, height, kbps, audio)
                }
                else -> null
            }
        }
    }
}

/** Facts are what the server made for a download, from the play's answer: the store keys its pieces by them. */
data class Facts(
    val etag: String,
    val method: String,
    val protocol: String,
    val audioTrack: String?,
    val maxBitrateKbps: Int?,
) {
    val hls: Boolean get() = protocol == "hls"

    /** source is the first piece's name: the playlist, or the file. */
    val source: String get() = if (hls) "master.m3u8" else "file"

    fun toJson(): JSONObject = JSONObject().put("etag", etag).put("method", method).put("protocol", protocol)
        .putOpt("audioTrack", audioTrack).putOpt("maxBitrateKbps", maxBitrateKbps)

    companion object {
        fun fromJson(o: JSONObject) = Facts(
            o.getString("etag"), o.getString("method"), o.getString("protocol"),
            o.optStringOrNull("audioTrack"), o.optIntOrNull("maxBitrateKbps"),
        )
    }
}

/** Answer is a play's answer, as far as a download reads it (MSFP Media playing 2.3, checked as it says). */
data class PlayAnswer(
    val id: String,
    val ticket: String,
    val facts: Facts,
    // The subtitle tracks served apart: id to form ("text" or "picture").
    val subtitles: Map<String, String>,
    val title: JSONObject?,
) {
    companion object {
        /** parse reads an answer to ask; null when it breaks one of MSFP's musts (the caller then stops it and gives up). */
        fun parse(text: String, ask: Ask): PlayAnswer? = try {
            val o = Json.obj(text) ?: throw JSONException("not plain JSON")
            val id = o.getString("id")
            val ticket = o.getString("ticket")
            val protocol = o.getString("protocol")
            val method = o.getString("method")
            val etag = o.getString("etag")
            val ok = Ids.opaque(id) && Ids.opaque(ticket) && Ids.opaque(etag) &&
                (if (ask.converted) protocol == "hls" && method == "transcode" else protocol == "file" && method == "direct")
            if (!ok) {
                null
            } else {
                val audio = o.opt("audioTrack")
                if (audio != null && audio != JSONObject.NULL && audio !is String) throw JSONException("audioTrack")
                val kbps = o.opt("maxBitrateKbps")
                if (kbps != null && kbps != JSONObject.NULL && kbps !is Int) throw JSONException("maxBitrateKbps")
                val subs = LinkedHashMap<String, String>()
                o.optJSONArray("subtitles")?.let { list ->
                    for (i in 0 until list.length()) {
                        val s = list.optJSONObject(i) ?: continue
                        val sid = s.optString("id")
                        val form = s.optString("form")
                        if (Ids.subtitle(sid) && (form == "text" || form == "picture")) subs[sid] = form
                    }
                }
                PlayAnswer(
                    id, ticket,
                    Facts(etag, method, protocol, (audio as? String)?.takeIf { Ids.audio(it) }, (kbps as? Int)?.takeIf { it in 0..10_000_000 }),
                    subs, o.optJSONObject("title"),
                )
            }
        } catch (_: JSONException) {
            null
        }
    }
}

/** Report is a progress or a stop of a viewing of a stored copy, with its time (Unix seconds). */
data class Report(val stop: Boolean, val positionMs: Long, val at: Long, val paused: Boolean = false) {
    fun body(): JSONObject = JSONObject().put("positionMs", positionMs.coerceIn(0, 8_640_000_000)).put("at", at)
        .apply { if (!stop && paused) put("paused", true) }

    fun toJson(): JSONObject = JSONObject().put("stop", stop).put("positionMs", positionMs).put("at", at).put("paused", paused)

    companion object {
        fun fromJson(o: JSONObject) = Report(o.getBoolean("stop"), o.getLong("positionMs"), o.getLong("at"), o.optBoolean("paused"))
    }
}

/**
 * Holder is a profile holding a stored copy: its own download playback (MSFP's, for its reports), and what it
 * still has to report. A profile other than the one that downloaded makes a play then a stop at once.
 */
data class Holder(
    val profileId: String,
    val state: String,
    // Its download playback, and when it was played (Unix seconds): late reports are taken for 30 days after.
    val playbackId: String? = null,
    val playAt: Long = 0,
    // Why it waits or was refused (Refusal's reasons), for the list.
    val reason: String? = null,
    // The other server's doing (a paired server's copy).
    val peer: Boolean = false,
    // When to try again (milliseconds), while it waits.
    val retryAt: Long = 0,
    val reports: List<Report> = emptyList(),
    // Where its last viewing here was, to start from.
    val positionMs: Long = 0,
    // The subtitle tracks this profile asked for (forced ones added): shown first in its player; null in a state
    // kept from before, where the copy's are.
    val subtitles: List<String>? = null,
) {
    /** visible says whether the profile sees the copy: not when it deleted it (kept until its reports are sent). */
    val visible: Boolean get() = state != REMOVED

    fun toJson(): JSONObject = JSONObject().put("profileId", profileId).put("state", state)
        .putOpt("playbackId", playbackId).put("playAt", playAt).putOpt("reason", reason).put("peer", peer)
        .put("retryAt", retryAt).put("positionMs", positionMs)
        .put("reports", JSONArray().apply { reports.forEach { put(it.toJson()) } })
        .putOpt("subtitles", subtitles?.let { JSONArray(it) })

    companion object {
        /** HOLDING: the profile has the copy (or will, once it's downloaded). */
        const val HOLDING = "holding"

        /** WAITING: another profile's copy, which this one gets once its own play is answered. */
        const val WAITING = "waiting"

        /** REFUSED: the server refused this profile the copy; the list says why; no retry. */
        const val REFUSED = "refused"

        /** REMOVED: the profile deleted it; kept only until its reports are sent. */
        const val REMOVED = "removed"

        fun fromJson(o: JSONObject) = Holder(
            o.getString("profileId"), o.getString("state"), o.optStringOrNull("playbackId"), o.optLong("playAt"),
            o.optStringOrNull("reason"), o.optBoolean("peer"), o.optLong("retryAt"),
            o.optJSONArray("reports")?.let { a -> (0 until a.length()).map { Report.fromJson(a.getJSONObject(it)) } } ?: emptyList(),
            o.optLong("positionMs"),
            o.optJSONArray("subtitles")?.let { a -> (0 until a.length()).map { a.getString(it) }.filter { Ids.subtitle(it) } },
        )
    }
}

/** Live is a download under way: its playback, its ticket (never logged), the profile that made it, and when. */
// fromBytes: what the device had of the copy when the play was made, to tell whether the play brings it further (a
// conversion starts over: what the one before it had brought).
data class Live(val playbackId: String, val ticket: String, val profileId: String, val playAt: Long, val fromBytes: Long = 0) {
    fun toJson(): JSONObject = JSONObject().put("playbackId", playbackId).put("ticket", ticket).put("profileId", profileId).put("playAt", playAt)
        .put("fromBytes", fromBytes)

    companion object {
        fun fromJson(o: JSONObject) = Live(o.getString("playbackId"), o.getString("ticket"), o.getString("profileId"), o.getLong("playAt"), o.optLong("fromBytes"))
    }
}

/** TitleInfo is what the native screens show of a title: kept with its copy, for offline. */
data class TitleInfo(
    val name: String,
    val kind: String,
    val seriesName: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val durationMs: Long = 0,
    // The picture's address on the server, fetched once and kept beside the copy.
    val image: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("kind", kind).putOpt("seriesName", seriesName)
        .putOpt("seasonNumber", seasonNumber).putOpt("episodeNumber", episodeNumber).put("durationMs", durationMs).putOpt("image", image)

    companion object {
        fun fromJson(o: JSONObject) = TitleInfo(
            o.optString("name"), o.optString("kind"), o.optStringOrNull("seriesName"), o.optIntOrNull("seasonNumber"),
            o.optIntOrNull("episodeNumber"), o.optLong("durationMs"), o.optStringOrNull("image"),
        )

        /** of reads a TitleSummary of the API (a title's page, or a play's answer's title). */
        fun of(o: JSONObject, durationMs: Long): TitleInfo {
            val images = o.optJSONObject("images")
            val episode = o.optString("kind") == "episode"
            val picture = (if (episode) images?.optJSONObject("thumb") ?: images?.optJSONObject("primary") else images?.optJSONObject("primary"))
                ?.optString("url")?.takeIf { it.startsWith("/") && !it.startsWith("//") }
            return TitleInfo(
                o.optString("name").take(300), o.optString("kind").take(20), o.optJSONObject("series")?.optString("name")?.take(300),
                o.optIntOrNull("seasonNumber"), o.optIntOrNull("episodeNumber"),
                if (durationMs > 0) durationMs else o.optLong("durationMs"), picture,
            )
        }
    }
}

/** SubTrack is a subtitle track kept with a copy: the copy's own description (as MSFP gives it), and how it's served. */
data class SubTrack(val id: String, val form: String, val track: JSONObject, val parts: Int, val stored: Boolean = false) {
    val forced: Boolean get() = track.optBoolean("forced")

    fun toJson(): JSONObject = JSONObject().put("id", id).put("form", form).put("track", track).put("parts", parts).put("stored", stored)

    companion object {
        fun fromJson(o: JSONObject) = SubTrack(o.getString("id"), o.getString("form"), o.getJSONObject("track"), o.getInt("parts"), o.optBoolean("stored"))
    }
}

/** StoredCopy is a copy on this device (or on its way), and the profiles holding it. */
data class StoredCopy(
    val id: String,
    val origin: String,
    val ask: Ask,
    // The subtitle tracks asked for (forced ones are added).
    val subtitlesAsked: List<String>,
    val title: TitleInfo,
    // The copy as the title's page lists it, for its size, length and tracks.
    val copy: JSONObject,
    val state: String,
    val addedAt: Long,
    // The pieces' key (Store.key), once the server answered; with the facts it's made of.
    val key: String? = null,
    val facts: Facts? = null,
    val live: Live? = null,
    val holders: List<Holder> = emptyList(),
    val subtitles: List<SubTrack> = emptyList(),
    val subtitlesDone: Boolean = false,
    // Why it's paused: by hand (USER), or for want of space (SPACE).
    val pause: String? = null,
    // Why it waits (Refusal's reasons), or why it was refused; with whose doing.
    val reason: String? = null,
    val peer: Boolean = false,
    val retryAt: Long = 0,
    val tries: Int = 0,
    // Plays in a row whose ticket brought nothing before the download failed (Failures).
    val failures: Int = 0,
    // What it takes on the device: reckoned before, measured once complete.
    val expectedBytes: Long = 0,
    val bytes: Long = 0,
) {
    val complete: Boolean get() = state == COMPLETE
    val visibleHolders: List<Holder> get() = holders.filter { it.visible }

    fun holder(profileId: String): Holder? = holders.firstOrNull { it.profileId == profileId }

    fun withHolder(h: Holder): StoredCopy =
        copy(holders = if (holders.any { it.profileId == h.profileId }) holders.map { if (it.profileId == h.profileId) h else it } else holders + h)

    /** audioTracks are the copy's audio tracks this download holds: every one of a file, the one converted. */
    fun audioTracks(): List<JSONObject> {
        val all = copy.optJSONArray("audioTracks")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } } ?: emptyList()
        if (!ask.converted) return all
        val id = facts?.audioTrack ?: ask.audioTrack
        return listOfNotNull(all.firstOrNull { it.optString("id") == id } ?: all.firstOrNull { it.optBoolean("default") } ?: all.firstOrNull())
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("origin", origin).put("ask", ask.toJson())
        .put("subtitlesAsked", JSONArray(subtitlesAsked)).put("title", title.toJson()).put("copy", copy)
        .put("state", state).put("addedAt", addedAt).putOpt("key", key).putOpt("facts", facts?.toJson())
        .putOpt("live", live?.toJson())
        .put("holders", JSONArray().apply { holders.forEach { put(it.toJson()) } })
        .put("subtitles", JSONArray().apply { subtitles.forEach { put(it.toJson()) } })
        .put("subtitlesDone", subtitlesDone).putOpt("pause", pause).putOpt("reason", reason).put("peer", peer)
        .put("retryAt", retryAt).put("tries", tries).put("failures", failures).put("expectedBytes", expectedBytes).put("bytes", bytes)

    companion object {
        const val QUEUED = "queued"
        const val DOWNLOADING = "downloading"
        const val COMPLETE = "complete"
        const val REFUSED = "refused"

        // GONE: its media deleted, kept for its profiles' reports still to send.
        const val GONE = "gone"

        const val USER = "user"
        const val SPACE = "space"

        fun fromJson(o: JSONObject): StoredCopy? {
            val ask = Ask.parse(o.getJSONObject("ask")) ?: return null
            return StoredCopy(
                o.getString("id"), o.getString("origin"), ask,
                o.optJSONArray("subtitlesAsked")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
                TitleInfo.fromJson(o.getJSONObject("title")), o.getJSONObject("copy"),
                o.getString("state"), o.getLong("addedAt"), o.optStringOrNull("key"),
                o.optJSONObject("facts")?.let { Facts.fromJson(it) }, o.optJSONObject("live")?.let { Live.fromJson(it) },
                o.optJSONArray("holders")?.let { a -> (0 until a.length()).map { Holder.fromJson(a.getJSONObject(it)) } } ?: emptyList(),
                o.optJSONArray("subtitles")?.let { a -> (0 until a.length()).map { SubTrack.fromJson(a.getJSONObject(it)) } } ?: emptyList(),
                o.optBoolean("subtitlesDone"), o.optStringOrNull("pause"), o.optStringOrNull("reason"), o.optBoolean("peer"),
                o.optLong("retryAt"), o.optInt("tries"), o.optInt("failures"), o.optLong("expectedBytes"), o.optLong("bytes"),
            )
        }

        /** encode writes the whole store; decode reads it back, dropping what it can't read. */
        fun encode(copies: List<StoredCopy>): String =
            JSONObject().put("version", 1).put("copies", JSONArray().apply { copies.forEach { put(it.toJson()) } }).toString()

        fun decode(text: String?): List<StoredCopy> {
            if (text.isNullOrEmpty()) return emptyList()
            return try {
                val a = JSONObject(text).getJSONArray("copies")
                (0 until a.length()).mapNotNull {
                    try {
                        fromJson(a.getJSONObject(it))
                    } catch (_: JSONException) {
                        null
                    }
                }
            } catch (_: JSONException) {
                emptyList()
            }
        }
    }
}

/** Ids checks what comes from the page or the server before it's used in an address or kept. */
object Ids {
    private val OPAQUE = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val TITLE = Regex("^[A-Za-z0-9_-]{1,126}$")
    private val AUDIO = Regex("^a(0|[1-9][0-9]{0,2})$")
    private val SUBTITLE = Regex("^s(0|[1-9][0-9]{0,2})$")

    fun opaque(s: String) = OPAQUE.matches(s)
    fun title(s: String) = TITLE.matches(s)
    fun audio(s: String) = AUDIO.matches(s)
    fun subtitle(s: String) = SUBTITLE.matches(s)
}

/** Store names the pieces of stored copies: by what they are, never by the address they came from. */
object Store {
    /** SCHEME is the stored pieces' addresses' (overfin-store://<key>/<piece>), which the player and the downloader read. */
    const val SCHEME = "overfin-store"
    private val KEY = Regex("^[0-9a-f]{32}$")
    private val PIECE = Regex("^[A-Za-z0-9._-]{1,64}$")

    /**
     * key is the stored copy's key: its server, the copy's etag and the delivery the server made (the answer's
     * method, protocol, audio and bitrate cap, the height asked: the answer doesn't say it), then what sets it apart
     * (keyOf). An answer whose facts differ gives another key.
     */
    fun key(origin: String, facts: Facts, ask: Ask, vararg apart: String): String {
        val text = (listOf(origin, facts.etag, facts.method, facts.protocol, facts.audioTrack ?: "", effectiveCap(ask, facts)?.toString() ?: "", ask.maxHeight?.toString() ?: "") + apart)
            .joinToString("\n")
        val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        return hash.take(16).joinToString("") { "%02x".format(it) }
    }

    /**
     * keyOf is the key of copy c's pieces, made as facts say by the play playbackId. A conversion's is that play's
     * alone: a second conversion need not give the same bytes, so a new play (past 24 hours, after a restart or a
     * pause) starts over, and pieces of two are never mixed (OMLP playing 6). A file's stays the same from one play
     * to the next, and it goes on where it was: key, unless another title's copy here has that key (one
     * file in two titles, one etag): then one of this title's own, kept from then on. Else the two were one copy,
     * the second title's profiles that copy's, and their title showed nothing. Copies of their own keep their key.
     */
    fun keyOf(c: StoredCopy, facts: Facts, playbackId: String, copies: List<StoredCopy>): String {
        if (facts.hls) return key(c.origin, facts, c.ask, c.ask.titleId, playbackId)
        val base = key(c.origin, facts, c.ask)
        val own = key(c.origin, facts, c.ask, c.ask.titleId)
        return if (c.key == own || copies.any { it.id != c.id && it.key == base && it.ask.titleId != c.ask.titleId }) own else base
    }

    /** twin is the title's other copy here that's the same as c made as facts say, whichever play made it; null when there's none. */
    fun twin(c: StoredCopy, facts: Facts, copies: List<StoredCopy>): StoredCopy? {
        val base = key(c.origin, facts, c.ask)
        return copies.firstOrNull { it.id != c.id && it.key != null && it.facts != null && it.ask.titleId == c.ask.titleId && key(it.origin, it.facts, it.ask) == base }
    }

    fun uri(key: String, piece: String) = "$SCHEME://$key/$piece"

    /** parse reads a stored piece's address: its key and piece, null for any other. */
    fun parse(uri: String): Pair<String, String>? {
        if (!uri.startsWith("$SCHEME://")) return null
        val rest = uri.substring(SCHEME.length + 3)
        val key = rest.substringBefore('/')
        val piece = rest.substringAfter('/', "")
        if (!KEY.matches(key) || !PIECE.matches(piece) || piece == "." || piece == "..") return null
        return key to piece
    }

    /** streamUrl is the server's address of a piece under a ticket. */
    fun streamUrl(origin: String, ticket: String, piece: String) = "$origin/api/v1/stream/$ticket/$piece"

    /** effectiveCap is a conversion's bitrate cap: the lower of the one asked and the answer's. */
    fun effectiveCap(ask: Ask, facts: Facts): Int? = listOfNotNull(ask.maxBitrateKbps, facts.maxBitrateKbps).minOrNull()?.takeIf { ask.converted }
}

/**
 * Refusal reads the server's refusals of a play, as MSFP Media playing 2.5 says: busy now (the download waits
 * and tries again), or not available (refused for good: no retry, the list says so).
 */
object Refusal {
    /** Reasons, for the downloads list. */
    const val LIMIT = "limit"
    const val BUSY = "busy"
    const val SIGN_IN = "signin"
    const val UNAVAILABLE = "unavailable"
    const val QUALITY = "quality"
    const val CHANGED = "changed"
    // An operator stopped it on the server (or on the paired server that has it): not asked again.
    const val STOPPED = "stopped"
    // Its plays kept failing with nothing coming (Failures): not asked again.
    const val FAILED = "failed"

    data class Outcome(val retry: Boolean, val reason: String, val peer: Boolean)

    /** of reads a refusal: its status (0, no answer), its problem type and detail. */
    fun of(status: Int, type: String?, detail: String?): Outcome {
        val peer = detail == "peer"
        return when {
            status == 401 -> Outcome(true, SIGN_IN, false)
            // For a profile that isn't on (its PIN, kids mode on the session): tried again later, once it may be.
            status == 403 && (type == "pin-required" || type == "kids-mode") -> Outcome(true, BUSY, false)
            status == 409 && (type == "delivery-refused" || type == "target-refused") -> Outcome(false, QUALITY, peer)
            status == 409 && type == "not-playable" -> Outcome(false, UNAVAILABLE, peer)
            status == 409 && type == "stream-limit-reached" -> Outcome(true, LIMIT, peer)
            status == 409 -> Outcome(true, BUSY, peer) // any other type, or none: busy now
            status == 400 || status == 404 || status == 500 -> Outcome(false, UNAVAILABLE, peer)
            status == 410 && type == "gone" -> Outcome(false, UNAVAILABLE, peer)
            else -> Outcome(true, BUSY, peer) // 410 (ended while it started), 429, 503, no answer
        }
    }

    /** backoff is how long to wait before trying again, after tries failed ones. */
    fun backoff(tries: Int): Long = when {
        tries <= 1 -> 60_000L
        tries <= 3 -> 5 * 60_000L
        else -> 15 * 60_000L
    }
}

/**
 * Failures says what a download does once Media3 gave up on it: its pieces read under the copy's ticket, one
 * failed. A ticket an operator ended (the server says so) stops it for good: a new play would count another
 * download, and undo the stop. A 404 otherwise ends the ticket (the server restarted, the conversion was let go
 * while the download waited), as does a 403 profile-required (the session on its profile picker, the ticket no
 * longer the server's; the new play is refused until a profile is on, and waits as a busy one): a new play, at once when pieces came under the ticket. One that brought nothing
 * counts as a failure, the next play after a wait; MOST in a row and it's given up, so a piece the server never
 * makes doesn't use up the account's downloads of the day. Any other failure (no answer, the server busy past
 * the piece's patience) is tried again on the same ticket later: no play is made.
 */
object Failures {
    sealed interface Next {
        val failures: Int
    }

    /** Stopped: an operator ended it. */
    data class Stopped(override val failures: Int) : Next

    /** GiveUp: too many plays in a row brought nothing. */
    data class GiveUp(override val failures: Int) : Next

    /** Renew: a new play, in delayMs. */
    data class Renew(override val failures: Int, val delayMs: Long) : Next

    /** Retry: the same ticket again, later (as a busy server). */
    data class Retry(override val failures: Int) : Next

    /** MOST is how many plays in a row may bring nothing before the download is given up. */
    const val MOST = 3

    /**
     * next is what follows a failure: its HTTP status (0: none), the problem's type and detail, whether the
     * copy had a ticket, whether pieces came under it, and the failures in a row before.
     */
    fun next(status: Int, type: String?, detail: String?, ticket: Boolean, progressed: Boolean, failures: Int): Next {
        if (status == 404 && type == "ticket-refused" && detail == "ended-by-admin") return Stopped(failures)
        // Its ticket let go here (a title watched meanwhile): not the server's doing.
        if (!ticket) return Renew(failures, 1_000)
        // The session on its profile picker: the server answers a ticket it no longer has 403 profile-required
        // (an own download's works on any profile, or none): that ticket is as ended as a 404's.
        val ended = status == 404 || status == 403 && type == "profile-required"
        if (!ended) return Retry(if (progressed) 0 else failures)
        val now = if (progressed) 0 else failures + 1
        if (now >= MOST) return GiveUp(now)
        return Renew(now, if (now == 0) 1_000 else Refusal.backoff(now))
    }

    /** problem reads a problem's type and detail from an answer's body; nulls when it's none. */
    fun problem(body: ByteArray?): Pair<String?, String?> {
        if (body == null || body.isEmpty() || body.size > 16_384) return null to null
        val o = Json.obj(String(body, Charsets.UTF_8)) ?: return null to null
        return o.optStringOrNull("type") to o.optStringOrNull("detail")
    }
}

/**
 * Pauses says what a copy paused keeps: paused by hand, nothing (its ticket counted among the account's downloads
 * at once, on every device; decided 2026-12-22); for want of space, a file its ticket, a conversion nothing (its
 * transcode freed). Resuming one with no ticket makes a new play: a file goes on from the pieces already
 * stored, a conversion starts over (Store.keyOf).
 */
object Pauses {
    /** stops says whether pausing c for why stops its playback on the server first. */
    fun stops(c: StoredCopy, why: String): Boolean = why == StoredCopy.USER || c.ask.converted

    /** paused is c paused for why, its playback forgotten when the pause stops it. */
    fun paused(c: StoredCopy, why: String): StoredCopy = c.copy(pause = why, live = if (stops(c, why)) null else c.live)
}

/** Holders says who a copy's download is for, and whether its media stays on the device. */
object Holders {
    private fun wants(h: Holder?) = h != null && (h.state == Holder.HOLDING || h.state == Holder.WAITING)

    /**
     * downloader is the profile a copy's play is for: the one whose play it was, else the first holding it, else
     * the first waiting for it (another profile's copy, which that profile deleted before it came: its own play
     * is then the download's, and it holds the copy). null: nobody wants it any more.
     */
    fun downloader(c: StoredCopy): String? =
        c.live?.profileId?.takeIf { wants(c.holder(it)) }
            ?: c.holders.firstOrNull { it.state == Holder.HOLDING }?.profileId
            ?: c.holders.firstOrNull { it.state == Holder.WAITING }?.profileId

    /**
     * settled is c without the profiles that deleted it and have nothing left to report: kept until then only.
     * Reports dropped for good (the copy changed, the title refused) left such a profile in the state for ever.
     */
    fun settled(c: StoredCopy): StoredCopy =
        if (c.holders.any { !it.visible && it.reports.isEmpty() }) c.copy(holders = c.holders.filter { it.visible || it.reports.isNotEmpty() }) else c

    /** kept says whether a copy's media stays: a profile holds it, or waits for it. One refused it can't play it. */
    fun kept(c: StoredCopy): Boolean = c.holders.any { wants(it) }

    /**
     * waitingFor is c once a profile asks for it that doesn't hold it (or deleted it, or was refused it): waiting
     * for its own play. One that deleted it keeps its download playback while its reports wait: they go on it,
     * not on a fresh one (a play more, a download of the day counted, a conversion started for nothing).
     */
    fun waitingFor(c: StoredCopy, profileId: String, subtitles: List<String>? = null): StoredCopy {
        val h = c.holder(profileId)
        val kept = h?.takeIf { it.state == Holder.REMOVED && it.reports.isNotEmpty() }
        return c.withHolder(
            Holder(profileId, Holder.WAITING, kept?.playbackId, kept?.playAt ?: 0, reports = h?.reports ?: emptyList(), positionMs = h?.positionMs ?: 0,
                subtitles = subtitles ?: h?.subtitles),
        )
    }

    /**
     * askedAgain is a copy refused (or given up) that a profile asks for again: queued once more, the pieces it
     * has kept, the profile holding it. A second copy beside it would be keyed the same (Store.key): both one
     * download for Media3, the second never told it's complete, and holding the queue up for ever.
     */
    /**
     * isCopy says whether c is the copy a profile asks for (ask, the copy's etag now): asked the same, or the same
     * but under a new id of the copy (its server paired again, its file read again) with the same etag. Asked under
     * its old id it would only be refused, and a copy beside it keyed the same.
     */
    fun isCopy(c: StoredCopy, ask: Ask, etag: String): Boolean =
        (c.ask == ask && (c.facts == null || c.facts.etag == etag)) || (c.facts != null && c.facts.etag == etag && c.ask.sameExceptVersion(ask))

    /**
     * heldAlready is c once a profile that holds it (or waits for it) asks for it again: asked as now (the copy's id
     * may be new: its server paired again), so its next plays, its 30-day renewal among them, go under the id the
     * server knows. null when the profile doesn't have it already (it deleted it, or was refused it).
     */
    fun heldAlready(c: StoredCopy, profileId: String, ask: Ask): StoredCopy? {
        val h = c.holder(profileId) ?: return null
        if (!h.visible || h.state == Holder.REFUSED) return null
        return if (c.ask == ask) c else c.copy(ask = ask)
    }

    fun askedAgain(c: StoredCopy, profileId: String, subtitles: List<String>? = null): StoredCopy {
        val h = c.holder(profileId)
        val again = c.copy(state = StoredCopy.QUEUED, live = null, reason = null, peer = false, pause = null, retryAt = 0, tries = 0, failures = 0)
            .withHolder(
                Holder(profileId, Holder.HOLDING, h?.playbackId, h?.playAt ?: 0, reports = h?.reports ?: emptyList(), positionMs = h?.positionMs ?: 0,
                    subtitles = subtitles ?: h?.subtitles),
            )
        // Tracks it asks for that the copy hasn't got: fetched under the copy's next play (Subtitles.chosen), which
        // holds the profile's; done, its subtitles would be passed by, the copy coming without them.
        return if (Subtitles.missing(again, profileId).isNotEmpty()) again.copy(subtitlesDone = false) else again
    }

    /**
     * merged is a copy whose play's answer turned out keyed as another one (into): what the device would get is
     * that one, which the profiles of from wait for, as for any copy the device has (its refusal asked again).
     */
    fun merged(into: StoredCopy, from: StoredCopy): StoredCopy {
        var c = if (into.state == StoredCopy.REFUSED) into.copy(state = StoredCopy.QUEUED, reason = null, peer = false, retryAt = 0, tries = 0, failures = 0) else into
        // The same title's: asked as the server just answered (its copy's id may be new), not as before.
        if (into.ask.titleId == from.ask.titleId) c = c.copy(ask = from.ask)
        for (h in from.holders.filter { wants(it) }) {
            if (wants(c.holder(h.profileId))) continue
            // Its own subtitles stay its own: those the copy lacks are fetched under its play (Subtitles.missing).
            val asked = h.subtitles ?: from.subtitlesAsked
            c = waitingFor(Subtitles.asking(c, asked), h.profileId, asked)
            c = c.holder(h.profileId)!!.let { w -> c.withHolder(w.copy(reports = w.reports + h.reports)) }
        }
        return c
    }
}

/**
 * repaired is a state as version 0.10.1 may have kept it, made right (the rest as it is), with the copies it
 * dropped (their playbacks to stop, their files to delete):
 * - two copies keyed the same (a refused one asked again was a second copy): one, the complete one, else the one
 *   under way, else the first; the others' profiles are that one's, as merged. Else the one Media3 didn't mark
 *   complete stayed under way for ever, the queue held up behind it;
 *   Another title's twin (one file in two titles) stays its title's, to be downloaded again under a key of its own;
 * - a profile waiting for a copy dropped (its first profile deleted it before it came): it waits no more;
 * - a copy 0.10.2 marked gone while a profile still holds it (made otherwise by the server, then paused for want of
 *   space: resumed, it was never tried again): queued, to be downloaded over again.
 */
fun Holders.repaired(copies: List<StoredCopy>): Pair<List<StoredCopy>, List<StoredCopy>> {
    val dropped = ArrayList<StoredCopy>()
    var list = copies
    for ((key, twins) in copies.filter { it.key != null }.groupBy { it.key }) {
        if (key == null || twins.size < 2) continue
        val keeper = twins.firstOrNull { it.complete } ?: twins.firstOrNull { it.live != null } ?: twins.first()
        var kept = keeper
        for (t in twins) {
            if (t.id == keeper.id) continue
            if (t.ask.titleId != keeper.ask.titleId) {
                // Another title's (one file in two titles): its own, downloaded again under a key of its own
                // (Store.keyOf); its playback stopped, its files deleted.
                dropped += t
                val again = t.copy(key = null, facts = null, live = null, subtitles = emptyList(), subtitlesDone = false, bytes = 0, tries = 0, retryAt = 0, failures = 0)
                list = list.map { if (it.id == t.id) (if (t.state == StoredCopy.REFUSED) again else again.copy(state = StoredCopy.QUEUED)) else it }
                continue
            }
            // Merged as it is: one refused stays so (asked again, it's tried again), its new profiles holding it.
            val m = merged(kept, t).copy(ask = kept.ask, state = kept.state, reason = kept.reason, peer = kept.peer, retryAt = kept.retryAt, tries = kept.tries, failures = kept.failures)
            kept = if (kept.state == StoredCopy.REFUSED) m.copy(holders = m.holders.map { if (it.state == Holder.WAITING) it.copy(state = Holder.HOLDING) else it }) else m
        }
        val gone = twins.filter { it.id != keeper.id && it.ask.titleId == keeper.ask.titleId }.map { it.id }.toSet()
        dropped += twins.filter { it.id in gone }
        list = list.filter { it.id !in gone }.map { if (it.id == keeper.id) kept else it }
    }
    list = list.map { c -> if (c.state == StoredCopy.GONE && c.holders.any { it.state == Holder.HOLDING }) c.copy(state = StoredCopy.QUEUED) else c }
    list = list.mapNotNull { c ->
        if (c.state != StoredCopy.GONE || c.holders.none { it.state == Holder.WAITING }) return@mapNotNull c
        val left = c.holders.mapNotNull { h ->
            when {
                h.state != Holder.WAITING -> h
                h.reports.isEmpty() -> null
                else -> h.copy(state = Holder.REMOVED)
            }
        }
        if (left.isEmpty()) null else c.copy(holders = left)
    }
    return list to dropped
}

/**
 * Subtitles says which of a shared copy's subtitle tracks are whose: each profile asks for its own in the dialog, the
 * copy holds them all. Another profile's choice is neither shown first to it nor taken as its own.
 */
object Subtitles {
    /**
     * asking is c with tracks a profile asked for among those it's to fetch (those it has stay). Profiles kept from
     * before had the copy's: those stay theirs, not the newcomer's too.
     */
    fun asking(c: StoredCopy, subtitles: List<String>): StoredCopy =
        c.copy(subtitlesAsked = (c.subtitlesAsked + subtitles).distinct(), holders = c.holders.map { if (it.subtitles == null) it.copy(subtitles = c.subtitlesAsked) else it })

    /** shownFirst is the track the player shows a profile at first: one it asked for, else a forced one, else none. */
    fun shownFirst(c: StoredCopy, profileId: String): String? {
        val asked = c.holder(profileId)?.subtitles ?: c.subtitlesAsked
        return (c.subtitles.firstOrNull { it.id in asked && !it.forced } ?: c.subtitles.firstOrNull { it.forced })?.id
    }

    /**
     * chosen are the subtitle tracks to fetch under a copy's play: those it has, as they are, then those asked for
     * (subtitlesAsked) that the play's answer serves (served: id to form). tracks: the copy's, as its page lists them.
     */
    fun chosen(c: StoredCopy, served: Map<String, String>, tracks: JSONArray?): List<SubTrack> {
        val listed = tracks?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } } ?: emptyList()
        val parts = Stretches.count(c.title.durationMs)
        return c.subtitles + c.subtitlesAsked.filter { id -> c.subtitles.none { it.id == id } }.mapNotNull { id ->
            val form = served[id] ?: return@mapNotNull null
            SubTrack(id, form, listed.firstOrNull { it.optString("id") == id } ?: JSONObject().put("id", id), if (form == "picture") parts else 1)
        }
    }

    /** missing are the tracks a profile asked for that the copy hasn't got: fetched under its own play's ticket. */
    fun missing(c: StoredCopy, profileId: String): List<String> =
        c.holder(profileId)?.subtitles.orEmpty().filter { id -> c.subtitles.none { it.id == id } }
}

/** SubtitleAnswer reads the server's answer to a subtitle track or a stretch of pictures, fetched under a ticket. */
object SubtitleAnswer {
    const val STORED = "stored"

    // The track (or that stretch) isn't served: left out (a stretch with nothing in it).
    const val NOT_SERVED = "not-served"

    // The ticket is over (the server restarted, an operator's stop, the session on its profile picker): not a
    // track missing, which every track and stretch after it would have been taken for.
    const val ENDED = "ended"
    const val LATER = "later"

    fun of(status: Int, type: String?): String = when {
        status == 200 -> STORED
        status == 404 && type == "ticket-refused" || status == 403 && type == "profile-required" -> ENDED
        status == 404 -> NOT_SERVED
        else -> LATER
    }
}

/** Queue says what the downloads do next: one copy at a time, the one under way, else the oldest waiting. */
object Queue {
    /**
     * current is the copy to work on now: under way and not paused, else the first asked of those waiting. A copy
     * waiting to be tried again (busy, a limit) lets the others go meanwhile: it never holds the queue up; once
     * its time comes, it goes after the one under way. One with its play running goes first: one resumed while
     * another downloads (its play ended at its pause) waits for it, rather than make its play at once and hold
     * its ticket (a conversion's transcode) on the server while Media3 fetches the other's pieces.
     */
    fun current(copies: List<StoredCopy>, now: Long): StoredCopy? {
        val due = copies.filter { it.pause == null && it.retryAt <= now }
        return due.firstOrNull { it.state == StoredCopy.DOWNLOADING && it.reason == null && it.live != null }
            ?: due.firstOrNull { it.state == StoredCopy.DOWNLOADING && it.reason == null }
            ?: due.firstOrNull { it.state == StoredCopy.DOWNLOADING }
            ?: due.filter { it.state == StoredCopy.QUEUED }.minByOrNull { it.addedAt }
    }

    /**
     * profileOn is the copies once the site of origin is on profileId: what waits for that profile (refused while
     * it wasn't on: its PIN, kids mode) is due now, not at its next try, up to 15 minutes later, by which time
     * the profile may well be off again.
     */
    fun profileOn(copies: List<StoredCopy>, origin: String, profileId: String): List<StoredCopy> = copies.map { c ->
        if (c.origin != origin) return@map c
        var next = c
        if ((c.state == StoredCopy.QUEUED || c.state == StoredCopy.DOWNLOADING) && c.reason != null && c.retryAt > 0 && Holders.downloader(c) == profileId) {
            next = next.copy(retryAt = 0)
        }
        next.holder(profileId)?.takeIf { it.state == Holder.WAITING && it.retryAt > 0 }?.let { next = next.withHolder(it.copy(retryAt = 0)) }
        next
    }

    /**
     * movesOn says whether the queue goes on to the next copy once it has tried one (after, as it is then; null
     * when it went): not when it's downloading (one at a time), nor once complete (its end looked at the queue
     * already); yes when it waits (refused for now, paused) or won't come. Else a copy refused at each of its tries
     * held the next ones up: the queue is next looked at when its time comes, and it goes first again.
     */
    fun movesOn(after: StoredCopy?, now: Long): Boolean = when {
        after == null -> true
        after.complete -> false
        after.pause != null || after.retryAt > now -> true
        else -> after.state != StoredCopy.QUEUED && after.state != StoredCopy.DOWNLOADING
    }

    /**
     * segmentWait is how long to wait before asking a piece again that the server can't give yet (a conversion's
     * segment not made in time, the server busy or out of reach for a moment): its Retry-After, else a few
     * seconds; null when it's no such answer, or after waited milliseconds already spent on that piece
     * (SEGMENT_PATIENCE): then the download waits as any busy one, and tries again later.
     */
    fun segmentWait(status: Int, retryAfter: String?, waited: Long): Long? {
        if (status != 429 && status != 502 && status != 503 && status != 504) return null
        val asked = retryAfter?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.let { it * 1000 }
        val wait = (asked ?: SEGMENT_RETRY).coerceIn(1_000, 60_000)
        return wait.takeIf { waited + it <= SEGMENT_PATIENCE }
    }

    /** SEGMENT_RETRY is the wait before asking a piece again, when the server names none. */
    const val SEGMENT_RETRY = 3_000L

    /** SEGMENT_PATIENCE is how long one piece is asked again in place, at most (the server waits a minute each time). */
    const val SEGMENT_PATIENCE = 5 * 60_000L

    /** reusing are the profiles to get a copy the device has now: their play is due, and the copy's facts known. */
    fun reusing(copies: List<StoredCopy>, now: Long): List<Pair<StoredCopy, Holder>> =
        copies.filter { it.facts != null && it.key != null && it.state != StoredCopy.REFUSED }.flatMap { c -> c.holders.filter { it.state == Holder.WAITING && it.retryAt <= now }.map { c to it } }

    /** nextTry is when something waiting is to be tried again (milliseconds), null for nothing. */
    fun nextTry(copies: List<StoredCopy>, now: Long): Long? =
        copies.flatMap { c ->
            (if (c.state == StoredCopy.QUEUED || c.state == StoredCopy.DOWNLOADING) listOf(c.retryAt) else emptyList()) +
                c.holders.filter { it.state == Holder.WAITING }.map { it.retryAt }
        }.filter { it > now }.minOrNull()
}

/** Reports orders and keeps what a profile watched of a stored copy until the server has it. */
object Reports {
    /** RENEW_BEFORE is how long before the 30 days are over a fresh download playback is made. */
    const val RENEW_BEFORE = 3_600L

    /** LATE_FOR is how long after a download's play its late reports are taken (MSFP Media playing 6). */
    const val LATE_FOR = 30 * 86_400L

    /**
     * added puts r in order of its time: MSFP keeps the latest of a playback and ignores an older one, so the
     * reports go in the order of their at. Progress between two stops says less than the last: a progress
     * replaces a progress just before it; stops are all kept (each one ends a viewing).
     */
    fun added(reports: List<Report>, r: Report): List<Report> {
        val list = reports.toMutableList()
        var i = list.size
        while (i > 0 && list[i - 1].at > r.at) i--
        if (!r.stop && i > 0 && !list[i - 1].stop) {
            list[i - 1] = r
        } else {
            list.add(i, r)
        }
        return list
    }

    /** renewalDue says whether a playback played at playAt (Unix seconds) needs a fresh one before reports are sent. */
    fun renewalDue(playAt: Long, now: Long): Boolean = playAt <= 0 || now >= playAt + LATE_FOR - RENEW_BEFORE

    /** Sent says what the server's answer to a report means. */
    enum class Sent { DONE, RENEW, DROP, LATER }

    fun sent(status: Int): Sent = when (status) {
        200, 204 -> Sent.DONE
        // Unknown or over: past its 30 days, or forgotten.
        404, 410 -> Sent.RENEW
        // Malformed, or an at out of its bounds: it never will be taken.
        400 -> Sent.DROP
        else -> Sent.LATER
    }
}

/** Space reckons what a download takes on the device. */
object Space {
    /** reserving are the downloads a new one's ask leaves room for: those waiting or under way. */
    fun reserving(copies: List<StoredCopy>): List<StoredCopy> =
        copies.filter { it.state == StoredCopy.QUEUED || it.state == StoredCopy.DOWNLOADING }

    /**
     * ahead are those a download starting leaves room for: the others under way, which go on (one waiting for
     * its next try). Not those queued after it, nor those paused: with them reckoned, two that each fit but not
     * together were each paused for want of space, and a resume paused them again.
     */
    fun ahead(copies: List<StoredCopy>, starting: String): List<StoredCopy> =
        copies.filter { it.id != starting && it.state == StoredCopy.DOWNLOADING && it.pause == null }

    // A conversion's audio comes on top of the video's cap: its most, for any channels.
    const val AUDIO_KBPS = 512

    // The container's share, and what a download needs besides.
    private const val MARGIN = 1.05
    private const val EXTRA = 8L shl 20

    /** need is a download's size: a file's exactly; a conversion's upper bound, from its cap and the title's length. */
    fun need(ask: Ask, copySize: Long, durationMs: Long, answerCapKbps: Int? = null): Long {
        if (!ask.converted) return copySize + EXTRA
        val kbps = listOfNotNull(ask.maxBitrateKbps, answerCapKbps).minOrNull() ?: return Long.MAX_VALUE
        val bytes = (kbps + AUDIO_KBPS).toDouble() * 1000 / 8 * (durationMs / 1000.0) * MARGIN
        return bytes.toLong() + EXTRA
    }
}

/** Facts' comparison for a profile getting a copy the device already has. */
object Reuse {
    /** Verdict: the stored copy is what the server would make now, or it changed, or it'd make less. */
    enum class Verdict { SAME, CHANGED, LOWER }

    fun verdict(stored: Facts, ask: Ask, answer: Facts): Verdict {
        if (answer.etag != stored.etag) return Verdict.CHANGED
        if (answer.method != stored.method || answer.protocol != stored.protocol || answer.audioTrack != stored.audioTrack) return Verdict.LOWER
        if (ask.converted) {
            val had = Store.effectiveCap(ask, stored) ?: Int.MAX_VALUE
            val now = Store.effectiveCap(ask, answer) ?: Int.MAX_VALUE
            if (now < had) return Verdict.LOWER
        }
        return Verdict.SAME
    }
}

/** Subtitles' stretches (MSFP Media fetching 1): 120 seconds of the copy each, from 0. */
object Stretches {
    const val SECONDS = 120

    fun count(durationMs: Long): Int = maxOf(1, ((durationMs + SECONDS * 1000L - 1) / (SECONDS * 1000L)).toInt())
}

/**
 * PgsSets splits stored PGS stretches into display sets: each segment's 13-byte header (PG, times, type, size)
 * becomes the 3-byte one Matroska's PGS has (type, size), which Media3's parser reads. A set is timed by its
 * presentation segment's time; stretches overlap, so a set already met (by its time) is dropped.
 */
object PgsSets {
    data class DisplaySet(val ptsUs: Long, val data: ByteArray)

    fun split(stretches: List<ByteArray>): List<DisplaySet> {
        val seen = HashSet<Long>()
        val out = ArrayList<DisplaySet>()
        for (part in stretches) {
            var i = 0
            var current: java.io.ByteArrayOutputStream? = null
            var pts = -1L
            while (i + 13 <= part.size) {
                if (part[i] != 'P'.code.toByte() || part[i + 1] != 'G'.code.toByte()) break
                val segPts = ((part[i + 2].toLong() and 0xff) shl 24) or ((part[i + 3].toLong() and 0xff) shl 16) or
                    ((part[i + 4].toLong() and 0xff) shl 8) or (part[i + 5].toLong() and 0xff)
                val type = part[i + 10].toInt() and 0xff
                val size = ((part[i + 11].toInt() and 0xff) shl 8) or (part[i + 12].toInt() and 0xff)
                if (i + 13 + size > part.size) break
                if (type == 0x16) {
                    current = java.io.ByteArrayOutputStream()
                    pts = segPts
                }
                current?.write(part, i + 10, 3 + size)
                if (type == 0x80 && current != null) {
                    val us = pts * 1000 / 90
                    if (seen.add(us)) out.add(DisplaySet(us, current.toByteArray()))
                    current = null
                }
                i += 13 + size
            }
        }
        out.sortBy { it.ptsUs }
        return out
    }
}

/** NativeReport is what the app's player tells the page (window.__overfinNative) other than its own state. */
object NativeReport {
    // A video's MEDIA_ERR_SRC_NOT_SUPPORTED.
    private const val NOT_SUPPORTED = 4

    /**
     * storeGone is what the page hears when it loads a stored copy's address the device no longer has (deleted
     * after the site read it): an error, as for a copy that fails to play, so the site streams it instead. null for
     * any other address, which isn't answered.
     */
    fun storeGone(url: String): JSONObject? {
        if (Store.parse(url) == null) return null
        return JSONObject().put("state", JSONObject().put("error", NOT_SUPPORTED).put("ready", 0)).put("events", JSONArray().put("error"))
    }
}

/** Bridge reads the site's calls to the app's downloads (docs/downloads-bridge.md). */
// origin: the server whose page made the call, once the app has it.
data class BridgeCall(val id: String, val method: String, val args: JSONObject, val origin: String = "") {
    val profileId: String? get() = args.optString("profileId").takeIf { Ids.opaque(it) }

    companion object {
        val METHODS = setOf("info", "download", "held", "open", "stored", "subtitle", "pictures", "report")

        /** parse reads a call; null for one not of its form (then nothing answers). */
        fun parse(text: String): BridgeCall? {
            if (text.length > 64 * 1024) return null
            val o = Json.obj(text) ?: return null
            val id = o.optString("id")
            val method = o.optString("method")
            if (!Ids.opaque(id) || method !in METHODS) return null
            return BridgeCall(id, method, o.optJSONObject("args") ?: JSONObject())
        }

        /**
         * allowed says whether a page may use the bridge: only the server's own (its scheme, host and port), never
         * another site the view went to (an outside sign-in), nor a page of no address.
         */
        fun allowed(pageUrl: String?, origin: String): Boolean = pageUrl != null && Server.sameOrigin(pageUrl, origin)

        /** answerable says whether a call's answer may go to the page: one of the server it was asked of, still. */
        fun answerable(pageUrl: String?, origin: String, asked: String): Boolean = asked == origin && allowed(pageUrl, origin)

        /** script is what has the page hear a message: JSON, with what old engines take as a line's end escaped. */
        fun script(message: JSONObject): String =
            "window.__overfinDownloads && window.__overfinDownloads(" +
                message.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029") + ");"
    }
}

/**
 * Lane runs tasks one after the other on a thread of its own, as a single-thread executor does, but what a task
 * throws ends that task only: on Android an exception no one catches, on any thread, ends the app (the device's
 * storage full while a state or a subtitle is written, a file deleted while it's read).
 */
class Lane(name: String) : java.util.concurrent.Executor {
    private val inner = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, name).apply { isDaemon = true } }

    override fun execute(task: Runnable) = inner.execute {
        try {
            task.run()
        } catch (_: Exception) {
            // Nothing logged: a task's state may hold a ticket or an address. What it was doing is tried again later.
        }
    }
}

/**
 * Json reads JSON from the page or a server only when it's plain JSON nested at most so deep: Android's org.json
 * reads nesting by recursion, with no bound, so 64 KiB of brackets would end the app with a stack overflow. Plain:
 * strings in double quotes, each one where a value or a name starts; nothing of org.json's leniency (comments,
 * single quotes, words without quotes, backslashes outside strings), which would hide where strings are.
 */
object Json {
    /** MOST is how deep what comes from a page or a server may nest. */
    const val MOST = 32

    fun plain(text: String, most: Int = MOST): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        // The last character outside strings (not a space), for where a string may start.
        var last = ' '
        for (ch in text) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> {
                        inString = false
                        last = '"'
                    }
                }
                continue
            }
            when (ch) {
                ' ', '\t', '\n', '\r' -> continue
                '"' -> {
                    if (last != ' ' && last != '{' && last != '[' && last != ',' && last != ':') return false
                    inString = true
                    continue
                }
                '[', '{' -> if (++depth > most) return false
                ']', '}' -> depth--
                '\'', '/', '#', '\\', ';', '=' -> return false
            }
            last = ch
        }
        return true
    }

    /** obj reads an object, null when it isn't one of plain JSON. */
    fun obj(text: String, most: Int = MOST): JSONObject? {
        if (!plain(text, most)) return null
        return try {
            JSONObject(text)
        } catch (_: JSONException) {
            null
        }
    }
}

fun JSONObject.optStringOrNull(name: String): String? = if (has(name) && !isNull(name)) optString(name) else null

fun JSONObject.optIntOrNull(name: String): Int? = if (has(name) && !isNull(name) && opt(name) is Number) optInt(name) else null
