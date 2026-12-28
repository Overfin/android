package io.github.overfin.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class DownloadModelTest {
    private val origin = "https://media.example.org"
    private val file = Ask("title_movie_tmdb_603", "c1", Ask.FILE)
    private val conversion = Ask("title_movie_tmdb_603", "c1", Ask.TRANSCODE, maxHeight = 1080, maxBitrateKbps = 8000, audioTrack = "a1")
    private val facts = Facts("etag1", "transcode", "hls", "a1", 8000)

    // ---- What the site asks ----

    @Test
    fun anAskIsReadOnlyWhenEachPartIsOfItsForm() {
        assertEquals(file, Ask.parse(JSONObject("""{"titleId":"title_movie_tmdb_603","versionId":"c1","delivery":"file"}""")))
        assertEquals(conversion, Ask.parse(conversion.toJson()))
        // A conversion names its bitrate: the space it takes is reckoned from it.
        assertNull(Ask.parse(JSONObject("""{"titleId":"t1","versionId":"c1","delivery":"transcode","maxHeight":720}""")))
        assertNull(Ask.parse(JSONObject("""{"titleId":"t1","versionId":"c1","delivery":"transcode","maxBitrateKbps":1500}""")))
        assertNull(Ask.parse(JSONObject("""{"titleId":"t1","versionId":"c1","delivery":"transcode","maxHeight":700,"maxBitrateKbps":2000}""")))
        // A file is the copy as it is: no size.
        assertNull(Ask.parse(JSONObject("""{"titleId":"t1","versionId":"c1","delivery":"file","maxHeight":720}""")))
        assertNull(Ask.parse(JSONObject("""{"titleId":"t1","versionId":"c1","delivery":"remux"}""")))
        assertNull(Ask.parse(JSONObject("""{"titleId":"../me","versionId":"c1","delivery":"file"}""")))
        assertNull(Ask.parse(JSONObject("""{"titleId":"t1","versionId":"c 1","delivery":"file"}""")))
        assertNull(Ask.parse(JSONObject("""{"titleId":"t1","versionId":"c1","delivery":"file","audioTrack":"x1"}""")))
    }

    @Test
    fun aDownloadsPlayIsMsfpsWithPurposeDownload() {
        val body = conversion.playBody("p1")
        assertEquals("download", body.getString("purpose"))
        assertEquals("transcode", body.getString("delivery"))
        assertEquals(1080, body.getJSONObject("transcode").getInt("maxHeight"))
        assertEquals(8000, body.getJSONObject("transcode").getInt("maxBitrateKbps"))
        assertEquals("a1", body.getString("audioTrack"))
        assertFalse(file.playBody("p1").has("transcode"))
        assertFalse(body.has("startPositionMs"))
        // For the profile named, whatever profile the session is on.
        assertEquals("p1", body.getString("profileId"))
        assertEquals("p2", file.playBody("p2").getString("profileId"))
    }

    // ---- The server's answer ----

    private fun answer(protocol: String, method: String, extra: String = "") =
        """{"id":"play_1","ticket":"T0k3n","protocol":"$protocol","method":"$method","etag":"etag1","positionMs":0,"versionId":"c1"$extra}"""

    @Test
    fun anAnswerIsCheckedAsMsfpSays() {
        val a = PlayAnswer.parse(answer("hls", "transcode", ""","audioTrack":"a1","maxBitrateKbps":8000,"subtitles":[{"id":"s2","form":"text"},{"id":"s3","form":"picture"},{"id":"bad","form":"text"},{"id":"s4","form":"other"}]"""), conversion)!!
        assertEquals("play_1", a.id)
        assertEquals(facts, a.facts)
        assertEquals(mapOf("s2" to "text", "s3" to "picture"), a.subtitles)
        assertNotNull(PlayAnswer.parse(answer("file", "direct"), file))
        // Another delivery than the one asked, or IDs not of their form: refused.
        assertNull(PlayAnswer.parse(answer("hls", "transcode"), file))
        assertNull(PlayAnswer.parse(answer("file", "direct"), conversion))
        assertNull(PlayAnswer.parse(answer("hls", "transcode").replace("play_1", "play/1"), conversion))
        assertNull(PlayAnswer.parse(answer("hls", "transcode", ""","audioTrack":3"""), conversion))
        assertNull(PlayAnswer.parse("not json", conversion))
        // An audio track of another form is only cleared.
        assertNull(PlayAnswer.parse(answer("hls", "transcode", ""","audioTrack":"x""""), conversion)!!.facts.audioTrack)
    }

    // ---- Store keys ----

    @Test
    fun piecesAreKeyedByWhatTheyAreNotWhereTheyCameFrom() {
        val key = Store.key(origin, facts, conversion)
        assertTrue(Regex("^[0-9a-f]{32}$").matches(key))
        // The same facts: the same key.
        assertEquals(key, Store.key(origin, facts.copy(), conversion))
        // Anything the server made otherwise starts over.
        assertNotEquals(key, Store.key(origin, facts.copy(etag = "etag2"), conversion))
        assertNotEquals(key, Store.key(origin, facts.copy(audioTrack = "a2"), conversion))
        assertNotEquals(key, Store.key(origin, facts.copy(maxBitrateKbps = 4000), conversion))
        assertNotEquals(key, Store.key(origin, facts, conversion.copy(maxHeight = 720)))
        assertNotEquals(key, Store.key("https://other.example.org", facts, conversion))
        // A cap above the one asked changes nothing: the lower one applies.
        assertEquals(key, Store.key(origin, facts.copy(maxBitrateKbps = 20000), conversion))
    }

    @Test
    fun storedAddressesAreReadStrictly() {
        val key = Store.key(origin, facts, conversion)
        assertEquals(key to "master.m3u8", Store.parse(Store.uri(key, "master.m3u8")))
        assertEquals(key to "seg-12.mp4", Store.parse(Store.uri(key, "seg-12.mp4")))
        assertNull(Store.parse("https://media.example.org/api/v1/stream/T/file"))
        assertNull(Store.parse("overfin-store://$key/../state.json"))
        assertNull(Store.parse("overfin-store://$key/a/b"))
        assertNull(Store.parse("overfin-store://$key/.."))
        assertNull(Store.parse("overfin-store://NOTAKEY/file"))
        // Whatever a page or a playlist could make of it: encoded, a backslash, a query, another key's form.
        assertNull(Store.parse("overfin-store://$key/%2e%2e"))
        assertNull(Store.parse("overfin-store://$key/..%2fstate.json"))
        assertNull(Store.parse("overfin-store://$key/a\\b"))
        assertNull(Store.parse("overfin-store://$key/file?x=1"))
        assertNull(Store.parse("overfin-store://$key/"))
        assertNull(Store.parse("overfin-store://${key.uppercase()}/file"))
        assertNull(Store.parse("overfin-store://$key"))
        assertNull(Store.parse("OVERFIN-STORE://$key/file"))
        assertNull(Store.parse("overfin-store://$key/" + "a".repeat(65)))
        assertEquals("$origin/api/v1/stream/T0k3n/file", Store.streamUrl(origin, "T0k3n", "file"))
    }

    // ---- Refusals ----

    @Test
    fun refusalsAreReadAsMsfpSays() {
        assertEquals(Refusal.Outcome(true, Refusal.LIMIT, false), Refusal.of(409, "stream-limit-reached", null))
        assertEquals(Refusal.Outcome(true, Refusal.LIMIT, true), Refusal.of(409, "stream-limit-reached", "peer"))
        assertEquals(Refusal.Outcome(true, Refusal.BUSY, false), Refusal.of(503, "server-busy", null))
        assertEquals(Refusal.Outcome(true, Refusal.BUSY, true), Refusal.of(503, "server-busy", "peer"))
        assertEquals(Refusal.Outcome(true, Refusal.BUSY, false), Refusal.of(0, null, null))
        assertEquals(Refusal.Outcome(true, Refusal.BUSY, false), Refusal.of(429, "rate-limited", null))
        assertEquals(Refusal.Outcome(true, Refusal.BUSY, false), Refusal.of(409, "something-new", null))
        assertEquals(Refusal.Outcome(true, Refusal.BUSY, false), Refusal.of(409, null, null))
        assertEquals(Refusal.Outcome(true, Refusal.SIGN_IN, false), Refusal.of(401, "not-authenticated", null))
        assertEquals(Refusal.Outcome(false, Refusal.QUALITY, false), Refusal.of(409, "delivery-refused", "original-file-off"))
        assertEquals(Refusal.Outcome(false, Refusal.QUALITY, true), Refusal.of(409, "target-refused", "peer"))
        assertEquals(Refusal.Outcome(false, Refusal.UNAVAILABLE, false), Refusal.of(409, "not-playable", null))
        assertEquals(Refusal.Outcome(false, Refusal.UNAVAILABLE, false), Refusal.of(404, "not-found", null))
        assertEquals(Refusal.Outcome(false, Refusal.UNAVAILABLE, true), Refusal.of(404, "not-found", "peer"))
        assertEquals(Refusal.Outcome(false, Refusal.UNAVAILABLE, false), Refusal.of(400, "invalid-request", null))
        assertEquals(Refusal.Outcome(false, Refusal.UNAVAILABLE, false), Refusal.of(500, "internal", null))
        assertEquals(Refusal.Outcome(true, Refusal.BUSY, false), Refusal.of(410, "playback-taken-over", null))
        // Another profile's play the session may not make now (a PIN, kids mode): later; one it can't see: never.
        assertEquals(Refusal.Outcome(true, Refusal.BUSY, false), Refusal.of(403, "pin-required", null))
        assertEquals(Refusal.Outcome(true, Refusal.BUSY, false), Refusal.of(403, "kids-mode", null))
        assertTrue(Refusal.backoff(1) < Refusal.backoff(3))
        assertTrue(Refusal.backoff(3) < Refusal.backoff(10))
    }

    // ---- Reports ----

    @Test
    fun reportsGoInTheOrderOfTheirTime() {
        var list = emptyList<Report>()
        list = Reports.added(list, Report(false, 1_000, 100))
        list = Reports.added(list, Report(true, 5_000, 300))
        // Offline ones sent late, older than one already kept: put before it.
        list = Reports.added(list, Report(true, 3_000, 200))
        assertEquals(listOf(100L, 200L, 300L), list.map { it.at })
        // A progress after a progress says only the last.
        list = Reports.added(list, Report(false, 6_000, 400))
        list = Reports.added(list, Report(false, 7_000, 460))
        assertEquals(listOf(100L, 200L, 300L, 460L), list.map { it.at })
        assertEquals(7_000L, list.last().positionMs)
        // Stops are all kept: each ends a viewing.
        list = Reports.added(list, Report(true, 8_000, 500))
        list = Reports.added(list, Report(true, 8_000, 501))
        assertEquals(listOf(100L, 200L, 300L, 460L, 500L, 501L), list.map { it.at })
        // An online one (now) goes after what waits from offline.
        list = Reports.added(list, Report(false, 100, 10_000))
        assertEquals(10_000L, list.last().at)
    }

    @Test
    fun aReportsBodyCarriesItsTime() {
        val body = Report(false, 42_000, 1_700_000_000, paused = true).body()
        assertEquals(1_700_000_000L, body.getLong("at"))
        assertEquals(42_000L, body.getLong("positionMs"))
        assertTrue(body.getBoolean("paused"))
        assertFalse(Report(true, 1, 2, paused = true).body().has("paused"))
    }

    @Test
    fun pastThirtyDaysAFreshDownloadPlaybackComesFirst() {
        val play = 1_700_000_000L
        assertFalse(Reports.renewalDue(play, play))
        assertFalse(Reports.renewalDue(play, play + 29 * 86_400))
        assertTrue(Reports.renewalDue(play, play + 30 * 86_400 - 3_600))
        assertTrue(Reports.renewalDue(play, play + 31 * 86_400))
        // None yet (or forgotten): one is made.
        assertTrue(Reports.renewalDue(0, play))
        assertEquals(Reports.Sent.DONE, Reports.sent(204))
        assertEquals(Reports.Sent.RENEW, Reports.sent(410))
        assertEquals(Reports.Sent.RENEW, Reports.sent(404))
        assertEquals(Reports.Sent.DROP, Reports.sent(400))
        assertEquals(Reports.Sent.LATER, Reports.sent(503))
        assertEquals(Reports.Sent.LATER, Reports.sent(0))
        assertEquals(Reports.Sent.LATER, Reports.sent(401))
    }

    // ---- Space ----

    @Test
    fun aDownloadsSizeIsReckonedBeforeIt() {
        val extra = 8L shl 20
        assertEquals(4_000_000_000L + extra, Space.need(file, 4_000_000_000L, 7_200_000))
        // A conversion's upper bound: its cap and the audio's, for its length, plus the container.
        val two = Space.need(conversion, 0, 7_200_000)
        assertEquals(((8000 + Space.AUDIO_KBPS) * 1000.0 / 8 * 7200 * 1.05).toLong() + extra, two)
        // The answer's cap, when lower, is used instead.
        assertTrue(Space.need(conversion, 0, 7_200_000, 4000) < two)
        assertEquals(two, Space.need(conversion, 0, 7_200_000, 20000))
    }

    // ---- A second profile ----

    @Test
    fun aSecondProfileGetsTheStoredCopyOnlyAsTheServerWouldMakeIt() {
        assertEquals(Reuse.Verdict.SAME, Reuse.verdict(facts, conversion, facts))
        assertEquals(Reuse.Verdict.SAME, Reuse.verdict(facts, conversion, facts.copy(maxBitrateKbps = 20000)))
        assertEquals(Reuse.Verdict.CHANGED, Reuse.verdict(facts, conversion, facts.copy(etag = "etag2")))
        // The cap lowered since: it'd get less, so not the stored copy.
        assertEquals(Reuse.Verdict.LOWER, Reuse.verdict(facts, conversion, facts.copy(maxBitrateKbps = 4000)))
        assertEquals(Reuse.Verdict.LOWER, Reuse.verdict(facts, conversion, facts.copy(audioTrack = "a2")))
        val asIs = Facts("etag1", "direct", "file", null, null)
        assertEquals(Reuse.Verdict.SAME, Reuse.verdict(asIs, file, asIs.copy(maxBitrateKbps = 4000)))
    }

    // ---- Subtitles ----

    @Test
    fun stretchesCoverTheCopy() {
        assertEquals(1, Stretches.count(0))
        assertEquals(1, Stretches.count(120_000))
        assertEquals(2, Stretches.count(120_001))
        assertEquals(60, Stretches.count(7_200_000))
    }

    private fun segment(out: ByteArrayOutputStream, pts90k: Long, type: Int, payload: ByteArray) {
        out.write('P'.code)
        out.write('G'.code)
        for (shift in listOf(24, 16, 8, 0)) out.write((pts90k shr shift).toInt() and 0xff)
        repeat(4) { out.write(0) }
        out.write(type)
        out.write(payload.size shr 8)
        out.write(payload.size and 0xff)
        out.write(payload)
    }

    private fun displaySet(out: ByteArrayOutputStream, pts90k: Long) {
        segment(out, pts90k, 0x16, ByteArray(11))
        segment(out, pts90k, 0x17, ByteArray(1))
        segment(out, pts90k, 0x80, ByteArray(0))
    }

    @Test
    fun pictureStretchesBecomeDisplaySetsOnceEach() {
        val first = ByteArrayOutputStream().apply { displaySet(this, 90_000); displaySet(this, 180_000) }.toByteArray()
        // The next stretch starts a little earlier: the second set comes again.
        val second = ByteArrayOutputStream().apply { displaySet(this, 180_000); displaySet(this, 900_000) }.toByteArray()
        val sets = PgsSets.split(listOf(first, second, ByteArray(0)))
        assertEquals(listOf(1_000_000L, 2_000_000L, 10_000_000L), sets.map { it.ptsUs })
        // Each segment as Matroska has it: its type, its size, its payload.
        val data = sets[0].data
        assertEquals(3 + 11 + 3 + 1 + 3, data.size)
        assertEquals(0x16, data[0].toInt())
        assertEquals(0x80, data[data.size - 3].toInt() and 0xff)
        // What isn't PGS, or is cut short, stops the reading there.
        assertEquals(0, PgsSets.split(listOf("not pgs at all".toByteArray())).size)
        assertEquals(1, PgsSets.split(listOf(first.copyOf(first.size - 2))).size)
    }

    @Test
    fun aTicketEndedIsNoSubtitleMissing() {
        assertEquals(SubtitleAnswer.STORED, SubtitleAnswer.of(200, null))
        // The server serves no such track (or no subtitles in that stretch): left out.
        assertEquals(SubtitleAnswer.NOT_SERVED, SubtitleAnswer.of(404, "not-found"))
        assertEquals(SubtitleAnswer.NOT_SERVED, SubtitleAnswer.of(404, null))
        // Its ticket over (a restart, an operator's stop, the profile picker): each track and stretch after it
        // was taken for one missing, and the copy kept without them for good.
        assertEquals(SubtitleAnswer.ENDED, SubtitleAnswer.of(404, "ticket-refused"))
        assertEquals(SubtitleAnswer.ENDED, SubtitleAnswer.of(403, "profile-required"))
        assertEquals(SubtitleAnswer.LATER, SubtitleAnswer.of(503, "server-busy"))
        assertEquals(SubtitleAnswer.LATER, SubtitleAnswer.of(0, null))
        // The operator's stop then sticks, as for a piece.
        assertTrue(Failures.next(404, "ticket-refused", "ended-by-admin", ticket = true, progressed = false, failures = 0) is Failures.Stopped)
    }

    // ---- A download failing ----

    @Test
    fun anOperatorsStopSticks() {
        val n = Failures.next(404, "ticket-refused", "ended-by-admin", ticket = true, progressed = true, failures = 0)
        assertTrue(n is Failures.Stopped)
        val (type, detail) = Failures.problem("""{"type":"ticket-refused","title":"x","status":404,"detail":"ended-by-admin"}""".toByteArray())
        assertEquals("ticket-refused", type)
        assertEquals("ended-by-admin", detail)
        assertEquals(null to null, Failures.problem("not json".toByteArray()))
        assertEquals(null to null, Failures.problem(null))
    }

    @Test
    fun aTicketEndedAfterPiecesCameIsPlayedAgainAtOnce() {
        // The server restarted, or let a conversion go while the download waited: pieces came under the ticket.
        val n = Failures.next(404, "ticket-refused", null, ticket = true, progressed = true, failures = 2)
        assertEquals(Failures.Renew(0, 1_000), n)
        assertEquals(Failures.Renew(0, 1_000), Failures.next(404, "not-found", null, ticket = true, progressed = true, failures = 0))
    }

    @Test
    fun aPieceNeverMadeIsGivenUpAfterAFewPlays() {
        // The first ticket brought the pieces before the missing one; each new play then brings nothing.
        var failures = 0
        var plays = 1
        var progressed = true
        while (true) {
            val n = Failures.next(404, "not-found", null, ticket = true, progressed = progressed, failures = failures)
            failures = n.failures
            progressed = false
            if (n is Failures.GiveUp) break
            assertTrue(n is Failures.Renew)
            if (failures > 0) assertTrue((n as Failures.Renew).delayMs >= 60_000)
            plays++
            assertTrue("plays: $plays", plays <= 1 + Failures.MOST)
        }
        assertEquals(Failures.MOST, failures)
        assertEquals(1 + Failures.MOST, plays)
    }

    @Test
    fun aTicketRefusedOnTheProfilePickerIsPlayedAgain() {
        // The server lost the ticket while the session sits on its profile picker: 403 profile-required, not a
        // reason to ask that dead ticket again; a new play, for the holder's profile, as for a 404.
        assertEquals(Failures.Renew(0, 1_000), Failures.next(403, "profile-required", null, ticket = true, progressed = true, failures = 0))
        assertEquals(Failures.Renew(1, 60_000), Failures.next(403, "profile-required", null, ticket = true, progressed = false, failures = 0))
        assertEquals(Failures.GiveUp(Failures.MOST), Failures.next(403, "profile-required", null, ticket = true, progressed = false, failures = Failures.MOST - 1))
        // Another 403 (kids mode, a PIN) is no such answer: the same ticket, later.
        assertEquals(Failures.Retry(0), Failures.next(403, "kids-mode", null, ticket = true, progressed = false, failures = 0))
    }

    @Test
    fun otherFailuresTryTheSameTicketAgain() {
        // No answer, the server busy past a piece's patience: no new play, and no failure counted.
        assertEquals(Failures.Retry(1), Failures.next(503, "server-busy", null, ticket = true, progressed = false, failures = 1))
        assertEquals(Failures.Retry(0), Failures.next(0, null, null, ticket = true, progressed = true, failures = 2))
        // A ticket let go on the device (a title watched meanwhile): a new play, nothing counted.
        assertEquals(Failures.Renew(2, 1_000), Failures.next(0, null, null, ticket = false, progressed = false, failures = 2))
    }

    // ---- What's kept ----

    @Test
    fun theStoreReadsBackWhatItWrote() {
        val copy = StoredCopy(
            id = "abc", origin = origin, ask = conversion, subtitlesAsked = listOf("s2"),
            title = TitleInfo("Pilot", "episode", "A Series", 1, 1, 2_400_000, "/api/v1/images/x"),
            copy = JSONObject().put("id", "c1").put("audioTracks", JSONArray().put(JSONObject().put("id", "a0")).put(JSONObject().put("id", "a1"))),
            state = StoredCopy.COMPLETE, addedAt = 5, key = Store.key(origin, facts, conversion), facts = facts,
            holders = listOf(
                Holder("prof_1", Holder.HOLDING, "play_1", 100, reports = listOf(Report(true, 5, 6))),
                Holder("prof_2", Holder.REFUSED, reason = Refusal.QUALITY),
            ),
            subtitles = listOf(SubTrack("s2", "text", JSONObject().put("id", "s2").put("language", "fr"), 1, true)),
            subtitlesDone = true, bytes = 123, failures = 2,
            live = Live("play_1", "T0k3n", "prof_1", 100, 4096),
        )
        val back = StoredCopy.decode(StoredCopy.encode(listOf(copy)))
        assertEquals(1, back.size)
        val b = back[0]
        assertEquals(copy.ask, b.ask)
        assertEquals(copy.facts, b.facts)
        assertEquals(copy.title, b.title)
        assertEquals(copy.holders, b.holders)
        assertEquals("s2", b.subtitles[0].id)
        assertEquals(copy.key, b.key)
        assertEquals(2, b.failures)
        assertEquals(copy.live, b.live)
        // A conversion holds the audio converted only.
        assertEquals(listOf("a1"), b.audioTracks().map { it.optString("id") })
        assertEquals(listOf("a0", "a1"), b.copy(ask = file).audioTracks().map { it.optString("id") })
        assertEquals(emptyList<StoredCopy>(), StoredCopy.decode("garbage"))
        assertEquals(emptyList<StoredCopy>(), StoredCopy.decode(null))
    }

    @Test
    fun aTitlesPictureIsOnlyOneOfTheServers() {
        val episode = JSONObject("""{"name":"Pilot","kind":"episode","series":{"id":"s","name":"A Series"},"seasonNumber":1,"episodeNumber":2,
            "images":{"primary":{"url":"/api/v1/images/p"},"thumb":{"url":"/api/v1/images/t"}}}""")
        assertEquals("/api/v1/images/t", TitleInfo.of(episode, 0).image)
        assertEquals("A Series", TitleInfo.of(episode, 0).seriesName)
        val film = JSONObject("""{"name":"A Film","kind":"movie","durationMs":5000,"images":{"primary":{"url":"//elsewhere.example/x"}}}""")
        assertNull(TitleInfo.of(film, 0).image)
        assertEquals(5000L, TitleInfo.of(film, 0).durationMs)
    }

    // ---- The bridge ----

    @Test
    fun onlyTheServersOwnPagesReachTheBridge() {
        assertTrue(BridgeCall.allowed("https://media.example.org/titles/x", origin))
        assertTrue(BridgeCall.allowed("https://MEDIA.example.org:443/", origin))
        assertFalse(BridgeCall.allowed("https://login.example.com/authorize", origin))
        assertFalse(BridgeCall.allowed("https://media.example.org.evil.example/", origin))
        assertFalse(BridgeCall.allowed("http://media.example.org/", origin))
        assertFalse(BridgeCall.allowed("https://media.example.org:8443/", origin))
        assertFalse(BridgeCall.allowed("about:blank", origin))
        assertFalse(BridgeCall.allowed("data:text/html,hi", origin))
        assertFalse(BridgeCall.allowed(null, origin))
    }

    @Test
    fun anAnswerGoesOnlyToThePageOfTheServerAsked() {
        // A download asked of one server answers once its title's page is read: the app may have opened another
        // server meanwhile, whose page would have heard what the first one's asked (a subtitle, a copy's tracks).
        val other = "https://other.example.org"
        assertTrue(BridgeCall.answerable("https://media.example.org/titles/x", origin, origin))
        assertFalse(BridgeCall.answerable("$other/", other, origin))
        assertFalse(BridgeCall.answerable("https://login.example.com/", origin, origin))
    }

    @Test
    fun bridgeCallsAreReadStrictly() {
        val call = BridgeCall.parse("""{"id":"r1","method":"held","args":{"profileId":"prof_1","titleIds":["t1"]}}""")!!
        assertEquals("held", call.method)
        assertEquals("prof_1", call.profileId)
        assertNull(BridgeCall.parse("""{"id":"r1","method":"eval","args":{}}"""))
        assertNull(BridgeCall.parse("""{"id":"r 1","method":"info"}"""))
        assertNull(BridgeCall.parse("not json"))
        assertNull(BridgeCall.parse("""{"id":"r1","method":"info","pad":"${"x".repeat(70_000)}"}"""))
        assertNull(BridgeCall.parse("""{"id":"r1","method":"held","args":{"profileId":"x/y"}}""")!!.profileId)
        // Answers reach the page as a script: what old engines take as a line's end is escaped.
        val script = BridgeCall.script(JSONObject().put("id", "r1").put("result", JSONObject().put("vtt", "a b")))
        assertFalse(script.contains(" "))
        assertTrue(script.startsWith("window.__overfinDownloads && window.__overfinDownloads({"))
    }

    @Test
    fun aPageNestingDeepIsNotReadAtAll() {
        // Android's org.json reads nesting by recursion, without a bound: a page's 64 KiB of brackets would
        // overflow the bridge thread's stack and end the app. Nothing that deep is read.
        val deep = "[".repeat(40) + "]".repeat(40)
        assertNull(BridgeCall.parse("""{"id":"r1","method":"info","args":{"x":$deep}}"""))
        assertNull(BridgeCall.parse("[".repeat(30_000)))
        assertNull(PlayAnswer.parse("""{"id":"play_1","ticket":"T","protocol":"file","method":"direct","etag":"e","x":$deep}""", file))
        assertEquals(null to null, Failures.problem("""{"type":"ticket-refused","x":$deep}""".toByteArray()))
        // Brackets in strings are text; what org.json would take leniently (comments, single quotes, words
        // without quotes) could hide where a string is, and isn't read either.
        assertTrue(Json.plain("""{"name":"[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[\"]]","list":[1,-2.5e3,true,null,{"a":"b"}]}"""))
        assertFalse(Json.plain("""["x", """ + "[".repeat(40)))
        assertFalse(Json.plain("""[x", """ + "[".repeat(40) + "]".repeat(40) + """, "y"]"""))
        assertFalse(Json.plain("""['"', """ + "[".repeat(40) + "]".repeat(40) + """, '"']"""))
        assertFalse(Json.plain("""[/* " */ """ + "[".repeat(40) + "]".repeat(40) + """ /* " */]"""))
        assertFalse(Json.plain("""{a: 1}""".replace("a", "a\\")))
        assertNotNull(BridgeCall.parse("""{"id":"r1","method":"held","args":{"profileId":"p","titleIds":["t1","t2"]}}"""))
    }

    @Test
    fun aTaskThatThrowsEndsOnlyItself() {
        // Android ends the app on an exception no one catches, on any thread: the downloads' tasks (a state
        // written with the storage full) never reach the thread's handler, and the next task runs.
        val reached = java.util.concurrent.atomic.AtomicBoolean(false)
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> reached.set(true) }
        try {
            val lane = Lane("test")
            val next = java.util.concurrent.CountDownLatch(1)
            lane.execute { throw java.io.IOException("No space left on device") }
            lane.execute { throw IllegalStateException("x") }
            lane.execute { next.countDown() }
            assertTrue(next.await(5, java.util.concurrent.TimeUnit.SECONDS))
            Thread.sleep(100)
            assertFalse(reached.get())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    // ---- Labels ----

    @Test
    fun tracksAreNamedAsTheSiteNamesThem() {
        assertEquals("English · 5.1", TrackLabels.audio(JSONObject("""{"id":"a0","language":"en","channels":6}"""), "en"))
        assertEquals("English · stereo · commentary", TrackLabels.audio(JSONObject("""{"id":"a1","language":"en","channels":2,"role":"commentary"}"""), "en"))
        assertEquals("Français · forcés", TrackLabels.subtitle(JSONObject("""{"id":"s1","language":"fr","forced":true}"""), "fr"))
        assertEquals("Unknown language · SDH", TrackLabels.subtitle(JSONObject("""{"id":"s2","hearingImpaired":true}"""), "en"))
        assertEquals("1:02:03", TrackLabels.clock(3_723_000))
        assertEquals("2:03", TrackLabels.clock(123_000))
    }
}

class QueueTest {
    private val ask = Ask("t1", "c1", Ask.FILE)
    private fun copy(id: String, state: String, addedAt: Long, pause: String? = null, retryAt: Long = 0, holders: List<Holder> = listOf(Holder("p1", Holder.HOLDING))) =
        StoredCopy(id, "https://media.example.org", ask, emptyList(), TitleInfo("x", "movie"), JSONObject(), state, addedAt, pause = pause, retryAt = retryAt, holders = holders)

    @Test
    fun oneCopyAtATimeTheOneUnderWayFirst() {
        val a = copy("a", StoredCopy.QUEUED, 1)
        val b = copy("b", StoredCopy.DOWNLOADING, 5)
        val c = copy("c", StoredCopy.QUEUED, 3)
        assertEquals("b", Queue.current(listOf(a, b, c), 10)?.id)
        // Paused by hand, or out of space: the next waiting goes.
        assertEquals("a", Queue.current(listOf(a, b.copy(pause = StoredCopy.USER), c), 10)?.id)
        assertEquals("c", Queue.current(listOf(a.copy(pause = StoredCopy.SPACE), c), 10)?.id)
        // Done, refused: nothing left.
        assertNull(Queue.current(listOf(copy("d", StoredCopy.COMPLETE, 1), copy("e", StoredCopy.REFUSED, 2)), 10))
    }

    @Test
    fun aBusyCopyNeverHoldsTheQueueUp() {
        // Under way, then busy (a 503): it waits for its next try, and the next one asked goes meanwhile.
        val busy = copy("a", StoredCopy.DOWNLOADING, 1, retryAt = 100).copy(reason = Refusal.BUSY, tries = 1)
        val next = copy("b", StoredCopy.QUEUED, 2)
        assertEquals("b", Queue.current(listOf(busy, next), 10)?.id)
        // Refused for a limit while it starts: the same.
        val limited = copy("c", StoredCopy.QUEUED, 0, retryAt = 100).copy(reason = Refusal.LIMIT)
        assertEquals("b", Queue.current(listOf(limited, next), 10)?.id)
        // Its time come while the next is under way: the one under way goes on; the busy one after it.
        val going = next.copy(state = StoredCopy.DOWNLOADING)
        assertEquals("b", Queue.current(listOf(busy, going), 200)?.id)
        assertEquals("a", Queue.current(listOf(busy, going.copy(state = StoredCopy.COMPLETE)), 200)?.id)
        // Nothing due: nothing now, the next try then.
        assertNull(Queue.current(listOf(busy, limited), 10))
        assertEquals(100L, Queue.nextTry(listOf(busy, limited), 10))
    }

    @Test
    fun aCopyRefusedAtItsTryLetsTheNextGoAtOnce() {
        // Anna's (a PIN profile's, refused pin-required each time) was asked first; Ben's after. The queue is
        // looked at when Anna's time comes: hers is tried, refused again, and Ben's goes then, not at some later look.
        val now = 1_000L
        val anna = copy("a", StoredCopy.QUEUED, 1)
        val ben = copy("b", StoredCopy.QUEUED, 2, holders = listOf(Holder("p2", Holder.HOLDING)))
        assertEquals("a", Queue.current(listOf(anna, ben), now)?.id)
        val refused = anna.copy(reason = Refusal.BUSY, tries = 1, retryAt = now + Refusal.backoff(1))
        assertTrue(Queue.movesOn(refused, now))
        assertEquals("b", Queue.current(listOf(refused, ben).filter { it.id != "a" }, now)?.id)
        // Refused for good, paused for want of space, deleted: the same.
        assertTrue(Queue.movesOn(anna.copy(state = StoredCopy.REFUSED), now))
        assertTrue(Queue.movesOn(anna.copy(pause = StoredCopy.SPACE), now))
        assertTrue(Queue.movesOn(null, now))
        // Under way: one at a time. Complete: its end looked at the queue already.
        assertFalse(Queue.movesOn(anna.copy(state = StoredCopy.DOWNLOADING), now))
        assertFalse(Queue.movesOn(anna.copy(state = StoredCopy.COMPLETE), now))
    }

    @Test
    fun aCopyDeletedBeforeItCameIsTheWaitingProfilesOwn() {
        // Anna asked first, Ben the same copy after (waiting for it); Anna deleted hers before its play was made.
        // The download goes on for Ben: his play is the download's. It was dropped, Ben's left waiting for ever.
        val ben = Holder("p2", Holder.WAITING)
        val left = copy("a", StoredCopy.QUEUED, 1, holders = listOf(ben))
        assertEquals("p2", Holders.downloader(left))
        assertTrue(Holders.kept(left))
        // The one whose play it was, while it still wants it; else the first holding it.
        val both = copy("b", StoredCopy.DOWNLOADING, 1, holders = listOf(Holder("p1", Holder.HOLDING), Holder("p3", Holder.HOLDING), ben))
            .copy(live = Live("play_1", "T", "p3", 1))
        assertEquals("p3", Holders.downloader(both))
        assertEquals("p1", Holders.downloader(both.copy(holders = both.holders.filter { it.profileId != "p3" })))
        // Only a profile refused it (it can't play it), or one that deleted it with reports still to send: the
        // media goes, and nobody's play is made.
        val refused = copy("c", StoredCopy.COMPLETE, 1, holders = listOf(Holder("p2", Holder.REFUSED, reason = Refusal.QUALITY), Holder("p1", Holder.REMOVED, reports = listOf(Report(true, 1, 2)))))
        assertFalse(Holders.kept(refused))
        assertNull(Holders.downloader(refused))
    }

    @Test
    fun aCopyRefusedAndAskedAgainIsTheSameCopyTriedAgain() {
        // An operator stopped Anna's download (refused, its pieces kept); she asks for it again from the site.
        val key = "0".repeat(32)
        val facts = Facts("e", "direct", "file", null, null)
        val stopped = copy("a", StoredCopy.REFUSED, 1, holders = listOf(Holder("p1", Holder.HOLDING, "play_1", 50, positionMs = 7)))
            .copy(key = key, facts = facts, reason = Refusal.STOPPED, failures = 2, tries = 3, retryAt = 99)
        val again = Holders.askedAgain(stopped, "p1")
        assertEquals(StoredCopy.QUEUED, again.state)
        assertNull(again.reason)
        assertEquals(0, again.failures)
        assertEquals(0L, again.retryAt)
        assertEquals(key, again.key)
        assertEquals(Holder.HOLDING, again.holder("p1")?.state)
        assertEquals(7L, again.holder("p1")?.positionMs)
        assertEquals("a", Queue.current(listOf(again), 10)?.id)
        // Another profile asking it holds it too.
        assertEquals(Holder.HOLDING, Holders.askedAgain(stopped, "p2").holder("p2")?.state)
        // A refused copy is no copy for a second profile to get: no play of it (a download of the day counted).
        val waiting = stopped.withHolder(Holder("p2", Holder.WAITING))
        assertTrue(Queue.reusing(listOf(waiting), 10).isEmpty())
        // An answer keyed as another copy here: that copy is the profiles', the second entry goes.
        val other = copy("b", StoredCopy.QUEUED, 2, holders = listOf(Holder("p3", Holder.HOLDING, reports = listOf(Report(true, 1, 2)))))
        val merged = Holders.merged(stopped, other)
        assertEquals(StoredCopy.QUEUED, merged.state)
        assertEquals(Holder.WAITING, merged.holder("p3")?.state)
        assertEquals(1, merged.holder("p3")?.reports?.size)
        assertEquals(Holder.HOLDING, merged.holder("p1")?.state)
    }

    @Test
    fun aDownloadStartingLeavesRoomOnlyForThoseUnderWay() {
        // Two films asked while both fit; then the device's space shrank (another app): room for one. The first
        // to start doesn't leave room for the second, queued after it, nor the second for the first, paused.
        val a = copy("a", StoredCopy.QUEUED, 1).copy(expectedBytes = 3)
        val b = copy("b", StoredCopy.QUEUED, 2).copy(expectedBytes = 3)
        assertTrue(Space.ahead(listOf(a, b), "a").isEmpty())
        assertTrue(Space.ahead(listOf(a.copy(pause = StoredCopy.SPACE), b), "b").isEmpty())
        // One under way that waits for its next try goes on later: room is left for it.
        val busy = a.copy(state = StoredCopy.DOWNLOADING, reason = Refusal.BUSY, retryAt = 50)
        assertEquals(listOf("a"), Space.ahead(listOf(busy, b), "b").map { it.id })
        // A new ask leaves room for all those waiting or under way.
        assertEquals(listOf("a", "b"), Space.reserving(listOf(a.copy(pause = StoredCopy.SPACE), b, copy("c", StoredCopy.COMPLETE, 3))).map { it.id })
    }

    @Test
    fun aConversionPausedForWantOfSpaceHoldsNoTranscode() {
        // Paused by hand or out of space, alike: a conversion's playback is stopped (the server's transcode
        // freed until it goes on, with a new play); a file's keeps its ticket.
        val live = Live("play_1", "T", "p1", 1)
        val converting = copy("a", StoredCopy.DOWNLOADING, 1).copy(ask = Ask("t1", "c1", Ask.TRANSCODE, 1080, 8000), live = live)
        assertNull(Pauses.paused(converting, StoredCopy.SPACE).live)
        assertEquals(StoredCopy.SPACE, Pauses.paused(converting, StoredCopy.SPACE).pause)
        assertNull(Pauses.paused(converting, StoredCopy.USER).live)
        val file = copy("b", StoredCopy.DOWNLOADING, 1).copy(live = live)
        assertEquals(live, Pauses.paused(file, StoredCopy.SPACE).live)
        // By hand, a file's ticket goes too (decided 2026-12-22): it counted among the account's downloads at once.
        assertNull(Pauses.paused(file, StoredCopy.USER).live)
        assertTrue(Pauses.stops(file, StoredCopy.USER))
        assertFalse(Pauses.stops(file, StoredCopy.SPACE))
        assertTrue(Pauses.stops(converting, StoredCopy.SPACE))
    }

    @Test
    fun aPinProfilesDownloadIsTriedOnceItsOn() {
        // Anna's profile has a PIN: her download's play was refused (pin-required) while the session was on Ben's,
        // and its next try is 15 minutes away. Anna comes on: it's tried now, while she is.
        val o = "https://media.example.org"
        val anna = copy("a", StoredCopy.QUEUED, 1).copy(reason = Refusal.BUSY, tries = 4, retryAt = 900_000)
        val bens = copy("b", StoredCopy.QUEUED, 2, holders = listOf(Holder("p2", Holder.HOLDING))).copy(reason = Refusal.LIMIT, retryAt = 900_000)
        val shared = copy("c", StoredCopy.COMPLETE, 3, holders = listOf(Holder("p2", Holder.HOLDING), Holder("p1", Holder.WAITING, retryAt = 900_000)))
            .copy(key = "0".repeat(32), facts = Facts("e", "direct", "file", null, null))
        val after = Queue.profileOn(listOf(anna, bens, shared), o, "p1")
        assertEquals("a", Queue.current(after, 10)?.id)
        assertEquals(0L, after[0].retryAt)
        // Another profile's waits as it did; Anna's play for a copy the device has is due too.
        assertEquals(900_000L, after[1].retryAt)
        assertEquals(0L, after[2].holder("p1")?.retryAt)
        assertEquals(listOf("p1"), Queue.reusing(after, 10).map { it.second.profileId })
        // Another server's are its own.
        assertEquals(listOf(anna), Queue.profileOn(listOf(anna), "https://other.example.org", "p1"))
    }

    @Test
    fun aProfileThatDeletedACopyGoesOnceItsReportsAreDone() {
        // Ben deleted his with a report still to send; its fresh playback was refused for good (the copy changed),
        // the report dropped: nothing keeps Ben's entry, nor the copy once nobody else holds it.
        val ben = Holder("p2", Holder.REMOVED)
        val c = copy("a", StoredCopy.COMPLETE, 1, holders = listOf(Holder("p1", Holder.HOLDING), ben))
        assertEquals(listOf("p1"), Holders.settled(c).holders.map { it.profileId })
        assertTrue(Holders.settled(c.copy(holders = listOf(ben))).holders.isEmpty())
        // With its report still to send, it stays.
        val waiting = c.withHolder(ben.copy(reports = listOf(Report(true, 1, 2))))
        assertEquals(waiting, Holders.settled(waiting))
    }

    @Test
    fun aProfileAskingAgainForACopyItDeletedKeepsItsPlaybackForItsReports() {
        // Ben deleted his copy (Anna still has it) with a report still to send, then downloads it again.
        val report = Report(true, 5_000, 200)
        val c = copy("a", StoredCopy.COMPLETE, 1, holders = listOf(Holder("p1", Holder.HOLDING), Holder("p2", Holder.REMOVED, "play_2", 100, reports = listOf(report), positionMs = 5_000)))
        val again = Holders.waitingFor(c, "p2").holder("p2")!!
        assertEquals(Holder.WAITING, again.state)
        // The report goes on his download playback, still within its 30 days: no fresh one first.
        assertEquals("play_2", again.playbackId)
        assertEquals(100L, again.playAt)
        assertEquals(listOf(report), again.reports)
        assertFalse(Reports.renewalDue(again.playAt, 100 + 86_400))
        // One refused before, or new: nothing of its own yet.
        assertNull(Holders.waitingFor(c.withHolder(Holder("p2", Holder.REFUSED, reason = Refusal.QUALITY)), "p2").holder("p2")!!.playbackId)
        assertEquals(Holder.WAITING, Holders.waitingFor(c, "p3").holder("p3")?.state)
    }

    @Test
    fun aPieceNotReadyIsAskedAgainInPlace() {
        // The server's Retry-After, else a few seconds; within a minute either way.
        assertEquals(5_000L, Queue.segmentWait(503, "5", 0))
        assertEquals(Queue.SEGMENT_RETRY, Queue.segmentWait(503, null, 0))
        assertEquals(Queue.SEGMENT_RETRY, Queue.segmentWait(503, "Wed, 21 Oct 2026 07:28:00 GMT", 0))
        assertEquals(60_000L, Queue.segmentWait(429, "3600", 0))
        assertEquals(1_000L, Queue.segmentWait(502, "0", 0))
        assertEquals(Queue.SEGMENT_RETRY, Queue.segmentWait(504, null, 0))
        // Anything else fails the piece as before: a ticket ended (404), refused (403).
        assertNull(Queue.segmentWait(404, "5", 0))
        assertNull(Queue.segmentWait(403, null, 0))
        // Asked again for long enough: the download waits as a busy one.
        assertNull(Queue.segmentWait(503, "30", Queue.SEGMENT_PATIENCE - 10_000))
        assertEquals(10_000L, Queue.segmentWait(503, "10", Queue.SEGMENT_PATIENCE - 10_000))
    }

    @Test
    fun aSecondProfilesPlayWaitsForTheFirstAnswer() {
        val waiting = Holder("p2", Holder.WAITING)
        val unanswered = copy("a", StoredCopy.QUEUED, 1, holders = listOf(Holder("p1", Holder.HOLDING), waiting))
        assertTrue(Queue.reusing(listOf(unanswered), 10).isEmpty())
        val answered = unanswered.copy(key = "0".repeat(32), facts = Facts("e", "direct", "file", null, null))
        assertEquals(listOf("p2"), Queue.reusing(listOf(answered), 10).map { it.second.profileId })
        // Refused for a limit: tried again later, not before.
        val later = answered.withHolder(waiting.copy(retryAt = 100))
        assertTrue(Queue.reusing(listOf(later), 10).isEmpty())
        assertEquals(100L, Queue.nextTry(listOf(later), 10))
        assertEquals(50L, Queue.nextTry(listOf(later, copy("b", StoredCopy.QUEUED, 2, retryAt = 50)), 10))
        assertNull(Queue.nextTry(listOf(copy("c", StoredCopy.COMPLETE, 2, retryAt = 50)), 10))
    }

    @Test
    fun eachProfilesPlayGoesWhateverProfileIsOn() {
        // The queue goes by its order alone: Anna's first, then Ben's, a second profile's reuse beside them.
        val anna = copy("a", StoredCopy.QUEUED, 1)
        val ben = copy("b", StoredCopy.QUEUED, 2, holders = listOf(Holder("p2", Holder.HOLDING)))
        assertEquals("a", Queue.current(listOf(ben, anna), 10)?.id)
        assertEquals("b", Queue.current(listOf(anna.copy(state = StoredCopy.COMPLETE), ben), 10)?.id)
        val shared = copy("c", StoredCopy.COMPLETE, 3, holders = listOf(Holder("p1", Holder.HOLDING), Holder("p2", Holder.WAITING), Holder("p3", Holder.WAITING)))
            .copy(key = "0".repeat(32), facts = Facts("e", "direct", "file", null, null))
        assertEquals(listOf("p2", "p3"), Queue.reusing(listOf(shared), 10).map { it.second.profileId })
    }

    // ---- Subtitles of a copy two profiles share ----

    private fun sub(id: String, forced: Boolean = false) =
        SubTrack(id, "text", JSONObject().put("id", id).put("forced", forced), 1, stored = true)

    @Test
    fun aProfileSeesTheSubtitlesItAskedForNotAnothersOnTheSameCopy() {
        // Main asked French and German (the forced English comes along); Teen then asked for none.
        val c0 = StoredCopy("a", "https://media.example.org", Ask("t1", "c1", Ask.FILE), listOf("s3", "s6", "s5"), TitleInfo("x", "movie"), JSONObject(), StoredCopy.COMPLETE, 1,
            subtitles = listOf(sub("s3"), sub("s6"), sub("s5", forced = true)), subtitlesDone = true,
            holders = listOf(Holder("main", Holder.HOLDING, subtitles = listOf("s3", "s6", "s5"))))
        val c = Holders.waitingFor(Subtitles.asking(c0, listOf("s5")), "teen", listOf("s5"))
        assertEquals("s3", Subtitles.shownFirst(c, "main"))
        assertEquals("s5", Subtitles.shownFirst(c, "teen"))
        // Kept from before profiles had their own (no list): the copy's, as before.
        assertEquals("s3", Subtitles.shownFirst(c.withHolder(Holder("old", Holder.HOLDING)), "old"))
    }

    @Test
    fun aProfileJoiningACopyGetsTheSubtitlesItLacks() {
        val c0 = StoredCopy("a", "https://media.example.org", Ask("t1", "c1", Ask.FILE), listOf("s5"), TitleInfo("x", "movie"), JSONObject(), StoredCopy.COMPLETE, 1,
            subtitles = listOf(sub("s5", forced = true)), subtitlesDone = true, holders = listOf(Holder("main", Holder.HOLDING, subtitles = listOf("s5"))))
        val c = Holders.waitingFor(Subtitles.asking(c0, listOf("s3", "s5")), "teen", listOf("s3", "s5"))
        assertEquals(listOf("s5", "s3"), c.subtitlesAsked)
        assertEquals(listOf("s3"), Subtitles.missing(c, "teen"))
        assertEquals(emptyList<String>(), Subtitles.missing(c, "main"))
        // A profile kept from before (no list of its own) keeps the copy's, not the newcomer's French.
        val old = c0.copy(holders = listOf(Holder("main", Holder.HOLDING)))
        val joined = Holders.waitingFor(Subtitles.asking(old, listOf("s3", "s5")), "teen", listOf("s3", "s5"))
        assertEquals("s5", Subtitles.shownFirst(joined.copy(subtitles = joined.subtitles + sub("s3")), "main"))
        assertEquals("s3", Subtitles.shownFirst(joined.copy(subtitles = joined.subtitles + sub("s3")), "teen"))
        // Asked again after a refusal: the same.
        assertEquals(listOf("s3", "s5"), Holders.askedAgain(c0, "teen", listOf("s3", "s5")).holder("teen")?.subtitles)
        // What a profile asked is kept in the state.
        val h = Holder.fromJson(c.holder("teen")!!.toJson())
        assertEquals(listOf("s3", "s5"), h.subtitles)
        assertNull(Holder.fromJson(Holder("p", Holder.HOLDING).toJson()).subtitles)
    }

    @Test
    fun aProfileMergedIntoAnotherCopyKeepsTheSubtitlesItAsked() {
        // Main's copy has forced English only. Teen asked otherwise (another bitrate) with French; the server made
        // the same, so Teen's entry is merged into Main's: Teen still wants French, fetched under its own play.
        val main = StoredCopy("a", "https://media.example.org", Ask("t1", "c1", Ask.FILE), listOf("s5"), TitleInfo("x", "movie"), JSONObject(), StoredCopy.COMPLETE, 1,
            subtitles = listOf(sub("s5", forced = true)), subtitlesDone = true, holders = listOf(Holder("main", Holder.HOLDING, subtitles = listOf("s5"))))
        val teens = main.copy(id = "b", state = StoredCopy.QUEUED, subtitlesAsked = listOf("s3", "s5"), subtitles = emptyList(), subtitlesDone = false,
            holders = listOf(Holder("teen", Holder.HOLDING, subtitles = listOf("s3", "s5"))))
        val merged = Holders.merged(main, teens)
        assertEquals(Holder.WAITING, merged.holder("teen")?.state)
        assertEquals(listOf("s3"), Subtitles.missing(merged, "teen"))
        assertEquals(emptyList<String>(), Subtitles.missing(merged, "main"))
        assertEquals("s5", Subtitles.shownFirst(merged, "main"))
        // Merged into one not made yet: its play fetches them all.
        val queued = Holders.merged(main.copy(state = StoredCopy.QUEUED, subtitles = emptyList(), subtitlesDone = false), teens)
        assertTrue("s3" in queued.subtitlesAsked)
    }

    @Test
    fun aRefusedCopyAskedAgainWithOtherSubtitlesFetchesThem() {
        // Main's download got its subtitles (forced English), then an operator stopped it. Teen asks for it with
        // French: the copy is tried again, and its French fetched under that play, with what it has kept.
        val stopped = StoredCopy("a", "https://media.example.org", Ask("t1", "c1", Ask.FILE), listOf("s5"), TitleInfo("x", "movie"), JSONObject(), StoredCopy.REFUSED, 1,
            subtitles = listOf(sub("s5", forced = true)), subtitlesDone = true, reason = Refusal.STOPPED,
            holders = listOf(Holder("main", Holder.HOLDING, subtitles = listOf("s5"))))
        val again = Holders.askedAgain(Subtitles.asking(stopped, listOf("s3", "s5")), "teen", listOf("s3", "s5"))
        assertFalse(again.subtitlesDone)
        val answered = mapOf("s3" to "text", "s5" to "text")
        val chosen = Subtitles.chosen(again, answered, again.copy.optJSONArray("subtitleTracks"))
        assertEquals(listOf("s5", "s3"), chosen.map { it.id })
        // What it has stays stored; only the new one is fetched.
        assertEquals(listOf(true, false), chosen.map { it.stored })
        // Asked again with nothing new: its subtitles are done.
        assertTrue(Holders.askedAgain(stopped, "main", listOf("s5")).subtitlesDone)
    }

    @Test
    fun oneFileInTwoTitlesIsTwoCopiesHere() {
        // Sintel and Tears of Steel hold the same file (one etag): Main downloaded Sintel; Teen asks Tears of Steel.
        // Keyed the same, Teen's was merged into Sintel's, and Tears of Steel showed nothing.
        val facts = Facts("e", "direct", "file", null, null)
        val sintel = copy("a", StoredCopy.COMPLETE, 1).copy(ask = Ask("t_sintel", "v1", Ask.FILE))
        val withKey = sintel.copy(key = Store.keyOf(sintel, facts, "play_1", emptyList()), facts = facts)
        // Keys as before for a copy of its own: what the device has stays as it is.
        assertEquals(Store.key("https://media.example.org", facts, sintel.ask), withKey.key)
        val tears = copy("b", StoredCopy.QUEUED, 2, holders = listOf(Holder("teen", Holder.HOLDING))).copy(ask = Ask("t_tears", "v2", Ask.FILE))
        val tearsKey = Store.keyOf(tears, facts, "play_1", listOf(withKey, tears))
        assertNotEquals(withKey.key, tearsKey)
        // Its next play keeps its key, whether or not Sintel's is still here.
        val keyed = tears.copy(key = tearsKey, facts = facts)
        assertEquals(tearsKey, Store.keyOf(keyed, facts, "play_1", listOf(withKey, keyed)))
        assertEquals(tearsKey, Store.keyOf(keyed, facts, "play_1", listOf(keyed)))
        // The same title asked otherwise and made the same is still that copy (merged).
        val again = copy("c", StoredCopy.QUEUED, 3).copy(ask = Ask("t_sintel", "v1", Ask.FILE, audioTrack = "a1"))
        assertEquals(withKey.key, Store.keyOf(again, facts, "play_1", listOf(withKey, keyed, again)))
        // And another ask of Tears of Steel is Teen's copy's.
        val tears2 = copy("d", StoredCopy.QUEUED, 4).copy(ask = Ask("t_tears", "v2", Ask.FILE, audioTrack = "a1"))
        assertEquals(tearsKey, Store.keyOf(tears2, facts, "play_1", listOf(withKey, keyed, tears2)))
    }

    @Test
    fun aSecondConversionStartsOver() {
        val conversion = Ask("t_sintel", "v1", Ask.TRANSCODE, maxHeight = 1080, maxBitrateKbps = 8000)
        val facts = Facts("etag1", "transcode", "hls", "a1", 8000)
        // A second conversion need not give the same bytes: its pieces never join the first one's.
        val c = copy("a", StoredCopy.DOWNLOADING, 1).copy(ask = conversion)
        val first = c.copy(key = Store.keyOf(c, facts, "play_1", listOf(c)), facts = facts)
        assertNotEquals(first.key, Store.keyOf(first, facts, "play_2", listOf(first)))
        assertEquals(first.key, Store.keyOf(first, facts, "play_1", listOf(first)))
        // A file goes on where it was.
        val direct = Facts("etag1", "direct", "file", null, null)
        val f = copy("b", StoredCopy.DOWNLOADING, 2)
        val kept = f.copy(key = Store.keyOf(f, direct, "play_1", listOf(f)), facts = direct)
        assertEquals(kept.key, Store.keyOf(kept, direct, "play_2", listOf(kept)))
    }

    @Test
    fun aConversionMadeTheSameIsStillOneCopy() {
        val conversion = Ask("t_sintel", "v1", Ask.TRANSCODE, maxHeight = 1080, maxBitrateKbps = 8000)
        val facts = Facts("etag1", "transcode", "hls", "a1", 8000)
        // Keyed by their plays, two asks the server makes the same are found by what they are.
        val c = copy("a", StoredCopy.COMPLETE, 1).copy(ask = conversion)
        val held = c.copy(key = Store.keyOf(c, facts, "play_1", listOf(c)), facts = facts)
        val again = copy("b", StoredCopy.QUEUED, 2).copy(ask = conversion)
        assertEquals("a", Store.twin(again, facts, listOf(held, again))?.id)
        // One kept by an earlier version, keyed without its play, too.
        assertEquals("a", Store.twin(again, facts, listOf(held.copy(key = Store.key(held.origin, facts, conversion)), again))?.id)
        // Not itself, nor another title's, nor one made otherwise.
        assertNull(Store.twin(held, facts, listOf(held)))
        assertNull(Store.twin(again.copy(ask = conversion.copy(titleId = "t_other")), facts, listOf(held, again)))
        assertNull(Store.twin(again, facts.copy(audioTrack = "a2"), listOf(held, again)))
    }

    @Test
    fun aStoredCopyGoneBeforeItsLoadIsAnErrorThePageHears() {
        // The site read the copy (stored), then it left the device before the player's load: the page hears an
        // error, as for a copy that fails to play, and streams instead. It heard nothing, and waited for ever.
        val heard = NativeReport.storeGone("overfin-store://0123456789abcdef0123456789abcdef/file")!!
        assertEquals(4, heard.getJSONObject("state").getInt("error"))
        assertEquals("error", heard.getJSONArray("events").getString(0))
        // Any other address the player won't load stays unanswered, as before.
        assertNull(NativeReport.storeGone("https://elsewhere.example.org/video.mp4"))
        assertNull(NativeReport.storeGone("overfin-store://../file"))
    }

    @Test
    fun aProfileHoldingACopyAskedUnderItsNewIdKeepsTheNewId() {
        // Main holds the copy, downloaded under its old id; the paired server gave it a new one, and Main asks again.
        // Its 30-day renewal played under the old id, refused, its reports dropped.
        val facts = Facts("e", "direct", "file", null, null)
        val held = copy("a", StoredCopy.COMPLETE, 1).copy(ask = Ask("t1", "v-old", Ask.FILE), facts = facts)
        val now = Ask("t1", "v-new", Ask.FILE)
        val again = Holders.heldAlready(held, "p1", now)!!
        assertEquals(now, again.ask)
        assertEquals("v-new", again.ask.playBody("p1").getString("versionId"))
        // Asked the same: as it is.
        assertEquals(held, Holders.heldAlready(held, "p1", held.ask))
        // A profile not holding it (or refused it) isn't one that has it already.
        assertNull(Holders.heldAlready(held, "p2", now))
        assertNull(Holders.heldAlready(held.withHolder(Holder("p1", Holder.REFUSED)), "p1", now))
    }

    // ---- A state kept by version 0.10.1 ----

    @Test
    fun twoCopiesKeyedTheSameBy0101AreOneOnceRead() {
        // 0.10.1 made a second copy of a refused one asked again, keyed the same. Media3 completed the key: the first
        // was marked complete, the second stayed downloading for ever, holding the queue up.
        val key = "0".repeat(32)
        val facts = Facts("e", "direct", "file", null, null)
        val first = copy("a", StoredCopy.COMPLETE, 1, holders = listOf(Holder("p1", Holder.HOLDING, "play_1", 10))).copy(key = key, facts = facts)
        val second = copy("b", StoredCopy.DOWNLOADING, 2, holders = listOf(Holder("p1", Holder.HOLDING, "play_2", 20), Holder("p2", Holder.HOLDING, subtitles = listOf("s3"))))
            .copy(key = key, facts = facts, live = Live("play_2", "T", "p1", 20))
        val other = copy("c", StoredCopy.QUEUED, 3)
        val (list, dropped) = Holders.repaired(listOf(first, second, other))
        assertEquals(listOf("a", "c"), list.map { it.id })
        assertEquals(listOf("b"), dropped.map { it.id })
        val kept = list[0]
        assertEquals(StoredCopy.COMPLETE, kept.state)
        assertEquals(Holder.HOLDING, kept.holder("p1")?.state)
        assertEquals("play_1", kept.holder("p1")?.playbackId)
        // Another profile of the second gets the copy through its own play, with its own subtitles.
        assertEquals(Holder.WAITING, kept.holder("p2")?.state)
        assertEquals(listOf("s3"), Subtitles.missing(kept, "p2"))
        // The queue goes on to the next.
        assertEquals("c", Queue.current(list, 10)?.id)
        // Neither complete: the one under way is kept.
        val refused = first.copy(state = StoredCopy.REFUSED, reason = Refusal.STOPPED)
        assertEquals(listOf("b", "c"), Holders.repaired(listOf(refused, second, other)).first.map { it.id })
        // Both refused: one, refused still, held by the profiles of both.
        val both = Holders.repaired(listOf(refused, second.copy(state = StoredCopy.REFUSED, live = null, reason = Refusal.FAILED))).first.single()
        assertEquals(StoredCopy.REFUSED, both.state)
        assertEquals(listOf(Holder.HOLDING, Holder.HOLDING), both.holders.map { it.state })
        // Another title's (one file in two titles): its own, downloaded again under a key of its own.
        val tears = second.copy(ask = Ask("t_tears", "v2", Ask.FILE))
        val (split, stop) = Holders.repaired(listOf(first, tears))
        assertEquals(listOf("a", "b"), split.map { it.id })
        assertEquals(StoredCopy.QUEUED, split[1].state)
        assertNull(split[1].key)
        assertNull(split[1].live)
        assertEquals(listOf("b"), stop.map { it.id })
        assertEquals(listOf("p1", "p2"), split[1].holders.map { it.profileId })
        assertEquals(listOf("p1"), split[0].holders.map { it.profileId })
        // A state without twins is read as it is.
        assertEquals(listOf(first, other), Holders.repaired(listOf(first, other)).first)
    }

    @Test
    fun aProfileLeftWaitingFor0101sDroppedCopyWaitsNoMore() {
        // 0.10.1 dropped a copy its first profile deleted before it came, the second left waiting for it for ever.
        val gone = copy("a", StoredCopy.GONE, 1, holders = listOf(Holder("p2", Holder.WAITING)))
        assertTrue(Holders.repaired(listOf(gone)).first.isEmpty())
        // With reports still to send, they are, then it goes.
        val reporting = gone.copy(holders = listOf(Holder("p2", Holder.WAITING, reports = listOf(Report(true, 1, 2)))))
        assertEquals(Holder.REMOVED, Holders.repaired(listOf(reporting)).first.single().holder("p2")?.state)
    }

    @Test
    fun aCopyResumedWhileAnotherDownloadsWaitsForIt() {
        // a was paused by hand (its play ended), b went on meanwhile; a resumed waits for b, its ticket not made yet.
        val resumed = copy("a", StoredCopy.DOWNLOADING, 1)
        val running = copy("b", StoredCopy.DOWNLOADING, 2).copy(live = Live("play_b", "T", "p1", 20))
        assertEquals("b", Queue.current(listOf(resumed, running), 10)?.id)
        // b done, a goes on.
        assertEquals("a", Queue.current(listOf(resumed, running.copy(state = StoredCopy.COMPLETE, live = null)), 10)?.id)
        // Neither with its play running (the app started again): the first, as before.
        assertEquals("a", Queue.current(listOf(resumed, running.copy(live = null)), 10)?.id)
    }

    @Test
    fun a0102CopyGoneWhileHeldIsQueuedAgain() {
        // 0.10.2 marked gone a copy the server made otherwise, then paused it for want of space: resumed, the queue
        // never took it again.
        val stuck = copy("a", StoredCopy.GONE, 1, pause = StoredCopy.SPACE)
        val read = Holders.repaired(listOf(stuck)).first.single()
        assertEquals(StoredCopy.QUEUED, read.state)
        assertEquals(Holder.HOLDING, read.holder("p1")?.state)
        assertNull(Queue.current(listOf(read), 10))
        assertEquals("a", Queue.current(listOf(read.copy(pause = null)), 10)?.id)
        // One gone for its reports only (its profile deleted it) stays gone.
        val reporting = copy("b", StoredCopy.GONE, 1, holders = listOf(Holder("p1", Holder.REMOVED, reports = listOf(Report(true, 1, 2)))))
        assertEquals(StoredCopy.GONE, Holders.repaired(listOf(reporting)).first.single().state)
    }

    // ---- A copy whose id changed on its server (a paired server paired again, a file read again) ----

    @Test
    fun aCopyAskedUnderItsNewIdIsTheOneTheDeviceHas() {
        val before = Ask("t1", "v-old", Ask.FILE)
        val now = Ask("t1", "v-new", Ask.FILE)
        assertTrue(before.sameExceptVersion(now))
        assertFalse(before.sameExceptVersion(Ask("t2", "v-new", Ask.FILE)))
        assertFalse(before.sameExceptVersion(Ask("t1", "v-new", Ask.TRANSCODE, maxHeight = 480, maxBitrateKbps = 2000)))
        // The copy refused under its old id (the pairing ended) is found by the new one, with the same etag, and asked
        // under it from then on: its old id would only be refused again.
        val old = StoredCopy("a", "https://media.example.org", before, emptyList(), TitleInfo("x", "movie"), JSONObject(), StoredCopy.REFUSED, 1,
            facts = Facts("etag1", "direct", "file", null, null), holders = listOf(Holder("p1", Holder.HOLDING)))
        assertTrue(Holders.isCopy(old, now, "etag1"))
        assertFalse(Holders.isCopy(old, now, "etag2"))
        assertTrue(Holders.isCopy(old.copy(facts = null), before, "etag2"))
        assertFalse(Holders.isCopy(old.copy(facts = null), now, "etag1"))
        assertEquals(now, Holders.askedAgain(old.copy(ask = now), "p1").ask)
        // An answer keyed as that copy, asked under the new id: the copy kept is asked under the new id.
        val fresh = old.copy(id = "b", ask = now, state = StoredCopy.QUEUED, holders = listOf(Holder("p1", Holder.HOLDING)))
        assertEquals(now, Holders.merged(old, fresh).ask)
        // Another title's copy keyed the same (one file in two titles) keeps its own.
        assertEquals(before, Holders.merged(old, fresh.copy(ask = Ask("t2", "v-new", Ask.FILE))).ask)
    }
}
