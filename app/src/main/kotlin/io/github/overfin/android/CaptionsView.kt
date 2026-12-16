package io.github.overfin.android

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.text.pgs.PgsParser
import androidx.media3.extractor.text.webvtt.WebvttParser

/**
 * CaptionsView draws a stored copy's subtitles over its picture, as the site's player does: text lines in white
 * on a dark band, at the bottom (or the top, for cues placed there); pictures (PGS) where the track puts them.
 */
@OptIn(UnstableApi::class)
class CaptionsView(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    private var shown: List<Cue> = emptyList()
    private var area = Rect()
    private var lifted = false

    /** raised lifts the lines at the bottom above the player's controls while they show, as the site's player does. */
    var raised: Boolean
        get() = lifted
        set(on) {
            if (on == lifted) return
            lifted = on
            val cues = shown
            shown = emptyList()
            show(cues, area)
        }

    /** show draws cues over the picture's area (in this view's coordinates); the same cues again change nothing. */
    fun show(cues: List<Cue>, picture: Rect) {
        if (cues == shown && picture == area) return
        shown = cues
        area = Rect(picture)
        removeAllViews()
        if (cues.isEmpty() || area.width() <= 0 || area.height() <= 0) return
        val lines = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        var top = false
        // Text lines sit on the player, as the site's do: 5 % from its sides, 4 % from its top or bottom, sized by its width.
        val playerW = if (width > 0) width else area.right
        val playerH = if (height > 0) height else area.bottom
        val size = (playerW * 0.026f).coerceIn(dp(16f), dp(33.6f))
        for (cue in cues) {
            val bitmap = cue.bitmap
            if (bitmap != null) {
                val w = if (cue.size != Cue.DIMEN_UNSET) (cue.size * area.width()).toInt() else bitmap.width
                val h = if (cue.bitmapHeight != Cue.DIMEN_UNSET) (cue.bitmapHeight * area.height()).toInt() else w * bitmap.height / maxOf(bitmap.width, 1)
                val x = if (cue.position != Cue.DIMEN_UNSET) (cue.position * area.width()).toInt() else (area.width() - w) / 2
                val y = if (cue.line != Cue.DIMEN_UNSET && cue.lineType == Cue.LINE_TYPE_FRACTION) (cue.line * area.height()).toInt() else area.height() - h
                addView(
                    ImageView(context).apply { setImageBitmap(bitmap); scaleType = ImageView.ScaleType.FIT_XY },
                    LayoutParams(w, h).apply { leftMargin = area.left + x; topMargin = area.top + y },
                )
                continue
            }
            val text = cue.text ?: continue
            if (cue.line != Cue.DIMEN_UNSET && (cue.lineType == Cue.LINE_TYPE_FRACTION && cue.line < 0.4f || cue.lineType == Cue.LINE_TYPE_NUMBER && cue.line >= 0)) top = true
            // A cue is one box, its lines in it (its italics and bold kept), as the site draws it.
            val line = text.trim()
            if (line.isNotEmpty()) {
                lines.addView(
                    TextView(context).apply {
                        this.text = line
                        setTextColor(0xFFFFFFFF.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
                        setShadowLayer(dp(2f), 0f, dp(1f), 0xFF000000.toInt())
                        setBackgroundResource(R.drawable.caption)
                        setPadding((size * 0.4f).toInt(), (size * 0.05f).toInt(), (size * 0.4f).toInt(), (size * 0.05f).toInt())
                        gravity = Gravity.CENTER
                    },
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = (size * 0.15f).toInt() },
                )
            }
        }
        if (lines.childCount > 0) {
            val margin = (playerH * 0.04f).toInt()
            addView(
                lines,
                LayoutParams(playerW * 9 / 10, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                    leftMargin = playerW / 20
                    topMargin = if (top) margin else 0
                },
            )
            if (!top) {
                lines.measure(MeasureSpec.makeMeasureSpec(playerW * 9 / 10, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                val lift = if (lifted) maxOf(margin, dp(152f).toInt()) else margin
                (lines.layoutParams as LayoutParams).topMargin = playerH - lift - lines.measuredHeight
            }
        }
        visibility = View.VISIBLE
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density
}

/**
 * StoredSubtitles is a stored subtitle track, ready to show: a text track's cues, read once; a picture track's
 * display sets (PgsSets), each decoded when its time comes (all at once would take too much memory).
 */
@OptIn(UnstableApi::class)
class StoredSubtitles private constructor(private val text: List<CuesWithTiming>?, private val sets: List<PgsSets.DisplaySet>?) {
    private val pgs = PgsParser()
    private var set = -1
    private var setCues: List<Cue> = emptyList()

    /** at is what shows at a position, in microseconds. */
    fun at(us: Long): List<Cue> {
        text?.let { list -> return list.filter { it.startTimeUs <= us && (it.endTimeUs == C.TIME_UNSET || us < it.endTimeUs) }.flatMap { it.cues } }
        val s = sets ?: return emptyList()
        var lo = 0
        var hi = s.size - 1
        var i = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (s[mid].ptsUs <= us) {
                i = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (i != set) {
            set = i
            setCues = emptyList()
            if (i >= 0) {
                val data = s[i].data
                try {
                    pgs.parse(data, 0, data.size, SubtitleParser.OutputOptions.allCues()) { setCues = it.cues }
                } catch (_: RuntimeException) {
                    // A set the parser can't read shows nothing.
                }
            }
        }
        return setCues
    }

    companion object {
        /** load reads a stored track (off the main thread); null when it's not there. */
        fun load(c: StoredCopy, t: SubTrack): StoredSubtitles? {
            if (t.form == "text") {
                val file = Downloads.subtitleFile(c, t.id)
                if (!file.isFile) return null
                val list = ArrayList<CuesWithTiming>()
                return try {
                    WebvttParser().parse(file.readBytes(), SubtitleParser.OutputOptions.allCues()) { list.add(it) }
                    StoredSubtitles(list, null)
                } catch (_: RuntimeException) {
                    null
                }
            }
            val parts = (0 until t.parts).mapNotNull { part -> Downloads.picturesFile(c, t.id, part).takeIf { it.isFile }?.readBytes() }
            return StoredSubtitles(null, PgsSets.split(parts))
        }
    }
}
