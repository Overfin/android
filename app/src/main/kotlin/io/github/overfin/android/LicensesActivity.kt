package io.github.overfin.android

import android.app.Activity
import android.os.Bundle
import android.util.TypedValue
import android.widget.ScrollView
import android.widget.TextView

// What the app includes and under which licenses (FFmpeg's LGPL, Media3's
// Apache License), with their full texts.
class LicensesActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = listOf(R.raw.notices, R.raw.lgpl_2_1, R.raw.apache_2_0)
            .joinToString("\n\n————————\n\n") { id -> resources.openRawResource(id).bufferedReader().use { it.readText() } }
        val pad = (24 * resources.displayMetrics.density).toInt()
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(TextView(this@LicensesActivity).apply {
                setPadding(pad, pad, pad, pad)
                setTextColor(getColor(R.color.text))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextIsSelectable(true)
                this.text = text
            })
        })
    }
}
