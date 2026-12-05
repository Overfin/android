package io.github.overfin.android

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout

// The app's own pages (servers, adding one, licenses) are a column: on a
// tablet or a TV, of a set width in the middle (R.dimen.column_width).
fun Activity.centerColumn() {
    val width = resources.getDimensionPixelSize(R.dimen.column_width)
    if (width > 0) findViewById<View>(R.id.column).layoutParams = FrameLayout.LayoutParams(width, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL)
}
