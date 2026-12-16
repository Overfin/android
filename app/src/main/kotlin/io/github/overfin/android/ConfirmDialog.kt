package io.github.overfin.android

import android.app.Activity
import android.app.Dialog
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.TextView

/**
 * ConfirmDialog is the app's own question before what can't be undone (deleting downloads, removing a server),
 * as the site's dialog looks: the question, its action (in the danger colour when it deletes), then Cancel.
 */
object ConfirmDialog {
    fun show(activity: Activity, message: CharSequence, action: String, danger: Boolean, onYes: () -> Unit) {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_confirm)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(0))
            val width = minOf(activity.resources.displayMetrics.widthPixels - dp(activity, 32), dp(activity, 416))
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.72f)
        }
        dialog.findViewById<TextView>(R.id.message).text = message
        dialog.findViewById<Button>(R.id.yes).apply {
            text = action
            setBackgroundResource(if (danger) R.drawable.button_danger else R.drawable.button_primary)
            setTextColor(activity.getColor(if (danger) R.color.danger else R.color.on_accent))
            setOnClickListener {
                dialog.dismiss()
                onYes()
            }
        }
        dialog.findViewById<Button>(R.id.no).setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun dp(activity: Activity, v: Int) = (v * activity.resources.displayMetrics.density).toInt()
}
