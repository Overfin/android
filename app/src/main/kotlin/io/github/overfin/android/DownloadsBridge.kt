package io.github.overfin.android

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject

/**
 * DownloadsBridge is what the server's site calls to have the app download titles and play them from the
 * device (OverfinDownloads; docs/downloads-bridge.md). The page sends a call as JSON (post), the app answers
 * through window.__overfinDownloads, and tells it when downloads change. The bridge is exposed to every page
 * the view loads: each call, and each answer, goes only while the page is the server's own, as the player's
 * load does.
 */
class DownloadsBridge(private val activity: Activity, private val web: WebView, private val origin: () -> String) {
    private val main = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun post(message: String) {
        val call = BridgeCall.parse(message) ?: return
        main.post { if (ours()) handle(call) }
    }

    private fun ours(): Boolean = !activity.isDestroyed && BridgeCall.allowed(web.url, origin())

    // An answer goes to the page only while it's still of the server asked: the app may have opened another
    // server meanwhile (a download's answer comes once the title's page is read).
    private fun ours(asked: String): Boolean = !activity.isDestroyed && BridgeCall.answerable(web.url, origin(), asked)

    /** changed tells the page that downloads changed (state, progress): it asks again what it shows. */
    fun changed() {
        if (ours()) web.evaluateJavascript(BridgeCall.script(JSONObject().put("event", "changed")), null)
    }

    private fun reply(call: BridgeCall, result: JSONObject) {
        main.post { if (ours(call.origin)) web.evaluateJavascript(BridgeCall.script(JSONObject().put("id", call.id).put("result", result)), null) }
    }

    private fun fail(call: BridgeCall, error: String, more: JSONObject = JSONObject()) {
        main.post { if (ours(call.origin)) web.evaluateJavascript(BridgeCall.script(more.put("id", call.id).put("error", error)), null) }
    }

    private fun handle(asked: BridgeCall) {
        val server = origin()
        val call = asked.copy(origin = server)
        val profile = call.profileId
        if (call.method == "info") {
            reply(call, JSONObject().put("version", VERSION).put("wifiOnly", !Downloads.mobileData).put("freeBytes", Downloads.free()))
            return
        }
        if (profile == null) return fail(call, "invalid")
        Downloads.chose(server, profile)
        val args = call.args
        when (call.method) {
            "download" -> {
                val ask = Ask.parse(args) ?: return fail(call, "invalid")
                val list = args.optJSONArray("subtitles") ?: JSONArray()
                val subtitles = (0 until minOf(list.length(), 64)).map { list.optString(it) }
                if (subtitles.any { !Ids.subtitle(it) }) return fail(call, "invalid")
                askNotifications()
                Downloads.enqueue(server, profile, ask, subtitles) { r ->
                    if (r.error == null) reply(call, JSONObject().put("queued", true))
                    else fail(call, r.error, JSONObject().apply { if (r.error == "no-space") put("needBytes", r.needBytes).put("freeBytes", r.freeBytes) })
                }
            }
            "held" -> {
                val ids = args.optJSONArray("titleIds") ?: return fail(call, "invalid")
                val out = JSONObject()
                for (i in 0 until minOf(ids.length(), 500)) {
                    val id = ids.optString(i)
                    if (!Ids.title(id)) continue
                    val c = Downloads.held(server, profile, id) ?: continue
                    out.put(id, DownloadStatus.of(c, profile).toJson())
                }
                reply(call, JSONObject().put("titles", out))
            }
            "open" -> {
                activity.startActivity(DownloadsActivity.intent(activity, server, profile, false))
                reply(call, JSONObject())
            }
            "stored" -> {
                val c = playable(server, profile, args) ?: return fail(call, "not-found")
                reply(call, stored(c, profile))
            }
            "subtitle" -> {
                val c = playable(server, profile, args) ?: return fail(call, "not-found")
                val t = c.subtitles.firstOrNull { it.id == args.optString("track") && it.form == "text" } ?: return fail(call, "not-found")
                Downloads.reader.execute {
                    val file = Downloads.subtitleFile(c, t.id)
                    if (file.isFile) reply(call, JSONObject().put("vtt", file.readText())) else fail(call, "not-found")
                }
            }
            "pictures" -> {
                val c = playable(server, profile, args) ?: return fail(call, "not-found")
                val t = c.subtitles.firstOrNull { it.id == args.optString("track") && it.form == "picture" } ?: return fail(call, "not-found")
                val part = args.optInt("part", -1)
                if (part !in 0 until t.parts) return fail(call, "not-found")
                Downloads.reader.execute {
                    val file = Downloads.picturesFile(c, t.id, part)
                    when {
                        !file.isFile -> fail(call, "not-found")
                        file.length() > PICTURES_MOST -> fail(call, "too-large")
                        else -> reply(call, JSONObject().put("data", Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)))
                    }
                }
            }
            "report" -> {
                val c = playable(server, profile, args) ?: return fail(call, "not-found")
                val kind = args.optString("kind")
                val position = args.optLong("positionMs", -1)
                if (kind != "progress" && kind != "stop" || position < 0) return fail(call, "invalid")
                // Watched from the device online: its at is now (the server orders it with any other).
                Downloads.report(c.id, profile, Report(kind == "stop", position, System.currentTimeMillis() / 1000, args.optBoolean("paused")))
                reply(call, JSONObject())
            }
        }
    }

    // The profile's downloaded copy of the title the call names.
    private fun playable(server: String, profile: String, args: JSONObject): StoredCopy? {
        val titleId = args.optString("titleId")
        if (!Ids.title(titleId)) return null
        return Downloads.held(server, profile, titleId)?.takeIf { it.complete && it.holder(profile)?.state == Holder.HOLDING }
    }

    // What the site's player needs of a stored copy: where Media3 reads it (OverfinNative.load), its tracks.
    private fun stored(c: StoredCopy, profile: String): JSONObject {
        val facts = c.facts!!
        return JSONObject()
            .put("source", Store.uri(c.key!!, facts.source))
            .put("titleId", c.ask.titleId)
            .put("versionId", c.ask.versionId)
            .put("etag", facts.etag)
            .put("delivery", c.ask.delivery)
            .put("durationMs", c.title.durationMs)
            .put("positionMs", c.holder(profile)?.positionMs ?: 0)
            // The profile's download playback: the tracks chosen while it plays are told the server on it.
            .putOpt("playbackId", c.holder(profile)?.playbackId)
            .put("audioTracks", JSONArray().apply { c.audioTracks().forEach { put(it) } })
            .put(
                "subtitles",
                JSONArray().apply {
                    c.subtitles.forEach { put(JSONObject().put("id", it.id).put("form", it.form).put("parts", it.parts).put("track", it.track)) }
                },
            )
    }

    // Android 13 and later ask before the app shows notifications: the downloads' progress is one.
    private fun askNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || asked) return
        asked = true
        if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    companion object {
        /** NAME is what the page calls it. */
        const val NAME = "OverfinDownloads"

        /** VERSION is the bridge's, which info answers: a change the site must know of gives another. */
        const val VERSION = 1

        // A stretch of pictures is 64 MiB at most (MSFP); the page gets up to this much at once.
        private const val PICTURES_MOST = 16L shl 20

        private var asked = false
    }
}

/** DownloadStatus is where a profile's download of a copy is, as the list and the site show it. */
data class DownloadStatus(val state: String, val reason: String? = null, val peer: Boolean = false, val percent: Float = 0f, val bytes: Long = 0, val totalBytes: Long = 0) {
    fun toJson(): JSONObject = JSONObject().put("state", state).putOpt("reason", reason).put("peer", peer)
        .put("percent", percent.toDouble()).put("bytes", bytes).put("totalBytes", totalBytes)

    companion object {
        const val DOWNLOADED = "downloaded"
        const val DOWNLOADING = "downloading"
        const val QUEUED = "queued"
        const val PAUSED = "paused"
        const val NO_SPACE = "no-space"
        const val WAITING = "waiting"
        const val WIFI = "wifi"
        const val WATCHING = "watching"
        const val REFUSED = "refused"

        /** of is a copy's status for a profile (main thread: it reads Media3's progress). */
        @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
        fun of(c: StoredCopy, profileId: String): DownloadStatus {
            val h = c.holder(profileId)
            val d = Downloads.download(c)
            val bytes = Downloads.size(c)
            val total = if (c.complete) c.bytes else maxOf(d?.contentLength ?: -1, c.copy.optLong("size").takeIf { !c.ask.converted } ?: -1)
            val percent = if (c.complete) 100f else d?.percentDownloaded?.takeIf { it >= 0 } ?: 0f
            fun s(state: String, reason: String? = null, peer: Boolean = false) = DownloadStatus(state, reason, peer, percent, bytes, maxOf(total, 0))
            return when {
                h?.state == Holder.REFUSED -> s(REFUSED, h.reason, h.peer)
                c.state == StoredCopy.REFUSED -> s(REFUSED, c.reason, c.peer)
                h?.state == Holder.WAITING -> s(WAITING, h.reason, h.peer)
                c.complete -> s(DOWNLOADED)
                c.pause == StoredCopy.USER -> s(PAUSED)
                c.pause == StoredCopy.SPACE -> s(NO_SPACE)
                Downloads.pausedForWatching -> s(WATCHING)
                Downloads.waitingForNetwork() -> s(WIFI)
                c.reason != null -> s(WAITING, c.reason, c.peer)
                c.state == StoredCopy.DOWNLOADING -> s(DOWNLOADING)
                else -> s(QUEUED)
            }
        }
    }
}
