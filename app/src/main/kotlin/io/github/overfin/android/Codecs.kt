package io.github.overfin.android

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import java.util.concurrent.ConcurrentHashMap

/**
 * Codecs answers the site's question "does this device play that?" for
 * the app's own player, as a browser answers canPlayType: "probably" when
 * every codec of the type has a decoder on this device (Android's, through
 * Media3), "" otherwise. The site then asks Overfin for what plays as it
 * is, and for the rest converted.
 */
@OptIn(UnstableApi::class)
object Codecs {
    // What the player opens: files (Media3 reads their kind itself) and HLS.
    private val CONTAINERS = setOf(
        "video/mp4", "audio/mp4", "video/x-matroska", "video/matroska", "audio/x-matroska",
        "video/webm", "audio/webm", "video/mp2t",
    )
    private val PLAYLISTS = setOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl")

    private val known = ConcurrentHashMap<String, Boolean>()

    fun canPlay(context: Context, type: String): String {
        val container = type.substringBefore(';').trim().lowercase()
        val codecs = codecsOf(type)
        if (container in PLAYLISTS) return if (codecs == null || codecs.all { decodes(context, it) }) "probably" else ""
        if (container !in CONTAINERS) return ""
        if (codecs == null) return "maybe"
        return if (codecs.isNotEmpty() && codecs.all { decodes(context, it) }) "probably" else ""
    }

    /** codecsOf is a type's codecs parameter as a list; null without one. */
    fun codecsOf(type: String): List<String>? {
        val m = Regex("""codecs\s*=\s*"?([^";]*)"?""", RegexOption.IGNORE_CASE).find(type) ?: return null
        return m.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    // A codecs string's media type: Media3's, and those it doesn't map:
    // TrueHD's (mlpa) and MP2's (no ISO code of its own).
    private fun mimeOf(codec: String): String? = when (codec.lowercase()) {
        "mlpa" -> MimeTypes.AUDIO_TRUEHD
        "mp2" -> MimeTypes.AUDIO_MPEG_L2
        else -> MimeTypes.getMediaMimeType(codec)
    }

    private fun decodes(context: Context, codec: String): Boolean = known.getOrPut(codec) { decoder(context, codec) }

    // Whether a decoder takes the codec: for a picture, its profile and
    // level too (HEVC Main 10, AV1, Dolby Vision…); for sound, the phone's
    // or FFmpeg's (the app's own: DTS, TrueHD, MP2, AC3, E-AC3).
    private fun decoder(context: Context, codec: String): Boolean {
        val mime = mimeOf(codec) ?: return false
        if (MimeTypes.isAudio(mime) && FfmpegLibrary.isAvailable() && FfmpegLibrary.supportsFormat(mime)) return true
        return try {
            val infos = MediaCodecUtil.getDecoderInfos(mime, false, false)
            if (infos.isEmpty()) false
            else if (!MimeTypes.isVideo(mime)) true
            else {
                val format = Format.Builder().setSampleMimeType(mime).setCodecs(codec).build()
                infos.any { it.isFormatSupported(context, format) }
            }
        } catch (_: MediaCodecUtil.DecoderQueryException) {
            false
        }
    }
}
