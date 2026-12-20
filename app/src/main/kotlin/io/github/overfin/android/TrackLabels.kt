package io.github.overfin.android

import org.json.JSONObject
import java.util.Locale

/**
 * TrackLabels names audio and subtitle tracks from their facts, as the site's SDK does (audioLabel,
 * subtitleLabel): the language in itself, the channels, forced, SDH, the role. French or English, by the
 * device's language.
 */
object TrackLabels {
    private class Words(
        val unknown: String, val mono: String, val stereo: String, val channels: String, val original: String,
        val forced: String, val sdh: String, val roles: Map<String, String>, val subtitleRoles: Map<String, String>,
    )

    private val EN = Words(
        "Unknown language", "mono", "stereo", "{n} ch", "original", "forced", "SDH",
        mapOf(
            "commentary" to "commentary", "description" to "audio description", "dub" to "dubbed", "easyreader" to "easy reader",
            "enhanced-audio-intelligibility" to "clear dialogue", "karaoke" to "karaoke",
        ),
        mapOf("commentary" to "commentary", "description" to "described", "easyreader" to "easy reader"),
    )

    private val FR = Words(
        "Langue inconnue", "mono", "stéréo", "{n} canaux", "VO", "forcés", "SME",
        mapOf(
            "commentary" to "commentaire", "description" to "audiodescription", "dub" to "doublage", "easyreader" to "lecture facile",
            "enhanced-audio-intelligibility" to "dialogues clairs", "karaoke" to "karaoké",
        ),
        mapOf("commentary" to "commentaire", "description" to "descriptifs", "easyreader" to "lecture facile"),
    )

    private fun words(lang: String) = if (lang.lowercase().startsWith("fr")) FR else EN

    /** languageName is a language's name in itself ("Français (Canada)"), from its tag. */
    fun languageName(tag: String?, lang: String): String {
        val w = words(lang)
        if (tag.isNullOrEmpty() || tag == "und" || tag == "zxx" || tag == "mul") return w.unknown
        val locale = Locale.forLanguageTag(tag)
        val name = locale.getDisplayName(locale)
        if (name.isEmpty() || name.equals(tag, ignoreCase = true) || locale.language.isEmpty()) return w.unknown
        return name.substring(0, 1).uppercase(locale) + name.substring(1)
    }

    /** channelsName is how people say channels: mono, stereo, 5.1, 7.1. */
    fun channelsName(n: Int, lang: String): String {
        val w = words(lang)
        if (n <= 0) return ""
        return mapOf(1 to w.mono, 2 to w.stereo, 3 to "2.1", 6 to "5.1", 7 to "6.1", 8 to "7.1")[n] ?: w.channels.replace("{n}", n.toString())
    }

    private fun mainRole(role: String) = role.isEmpty() || role in setOf("main", "dub", "alternate", "supplementary", "subtitle")

    /** audio is an audio track's label: language, channels, Atmos or DTS:X, role, original. */
    fun audio(track: JSONObject, lang: String): String {
        val w = words(lang)
        val objects = mapOf("dolby-atmos" to "Atmos", "dts-x" to "DTS:X")[track.optString("objects")] ?: ""
        val role = track.optString("role")
        val roleWord = if (mainRole(role) && role != "dub") "" else w.roles[role] ?: ""
        return listOf(
            languageName(track.optString("language"), lang), channelsName(track.optInt("channels"), lang), objects, roleWord,
            if (track.optBoolean("original")) w.original else "",
        ).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    /** subtitle is a subtitle track's label: language, forced, SDH, role. */
    fun subtitle(track: JSONObject, lang: String): String {
        val w = words(lang)
        return listOf(
            languageName(track.optString("language"), lang), if (track.optBoolean("forced")) w.forced else "",
            if (track.optBoolean("hearingImpaired")) w.sdh else "", w.subtitleRoles[track.optString("role")] ?: "",
        ).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    /** clock is a position as the site writes it: "1:02:03" or "2:03". */
    fun clock(ms: Long): String {
        val s = maxOf(ms, 0) / 1000
        val h = s / 3600
        val m = s / 60 % 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }
}
