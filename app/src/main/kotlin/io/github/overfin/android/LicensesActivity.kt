package io.github.overfin.android

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView

// What the app includes and under which licenses (FFmpeg's LGPL, Media3's
// Apache License), with their full texts.
class LicensesActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_licenses)
        // On a tablet or a TV, a column in the middle, as the servers page.
        val width = resources.getDimensionPixelSize(R.dimen.column_width)
        if (width > 0) findViewById<View>(R.id.column).layoutParams = FrameLayout.LayoutParams(width, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL)
        for ((view, text) in listOf(R.id.notices to R.raw.notices, R.id.lgpl to R.raw.lgpl_2_1, R.id.apache to R.raw.apache_2_0)) {
            findViewById<TextView>(view).text = resources.openRawResource(text).bufferedReader().use { it.readText() }.trim('\n')
        }
    }

    // Up and down scroll the page, a third of the screen at a time: a remote
    // has nothing else to do it with, and the selectable texts would take
    // the keys to move their cursor.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val way = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> -1
            KeyEvent.KEYCODE_DPAD_DOWN -> 1
            else -> return super.dispatchKeyEvent(event)
        }
        val scroll = findViewById<ScrollView>(R.id.scroll)
        if (event.action == KeyEvent.ACTION_DOWN) scroll.smoothScrollBy(0, way * scroll.height / 3)
        return true
    }
}
