package io.github.overfin.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

// The servers added to this app, the page the app opens on: open one, add
// one, remove one, or give one its home screen icon.
class ServersActivity : Activity() {
    private lateinit var rows: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_servers)
        rows = findViewById(R.id.rows)
        // On a tablet or a TV, a column in the middle.
        val width = resources.getDimensionPixelSize(R.dimen.column_width)
        if (width > 0) findViewById<View>(R.id.column).layoutParams = FrameLayout.LayoutParams(width, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL)
        findViewById<Button>(R.id.add).setOnClickListener { startActivity(Intent(this, ConnectActivity::class.java)) }
        findViewById<Button>(R.id.licenses).setOnClickListener { startActivity(Intent(this, LicensesActivity::class.java)) }
        if (intent.getBooleanExtra(EXTRA_UNREACHABLE, false)) {
            findViewById<TextView>(R.id.error).apply {
                setText(R.string.error_unreachable)
                visibility = View.VISIBLE
            }
        }
    }

    override fun onResume() {
        super.onResume()
        showList()
    }

    private fun showList() {
        rows.removeAllViews()
        for (entry in Server.load(this).entries) {
            val row = LayoutInflater.from(this).inflate(R.layout.row_server, rows, false)
            row.findViewById<TextView>(R.id.name).text = entry.name
            row.findViewById<TextView>(R.id.address).text = entry.origin.removePrefix("https://")
            showLogo(row.findViewById(R.id.logo), entry.origin)
            row.findViewById<View>(R.id.open).setOnClickListener {
                startActivity(MainActivity.intent(this, entry.origin))
                finish()
            }
            row.findViewById<Button>(R.id.icon).apply {
                visibility = if (ServerIcon.available(this@ServersActivity)) View.VISIBLE else View.GONE
                setOnClickListener { ServerIcon.add(this@ServersActivity, entry) }
            }
            row.findViewById<Button>(R.id.remove).setOnClickListener { confirmRemove(entry) }
            rows.addView(row)
        }
    }

    // A server with its own branding shows its logo; another, Overfin's.
    private fun showLogo(view: ImageView, origin: String) {
        logos[origin]?.let {
            it.bitmap?.let(view::setImageBitmap)
            return
        }
        val size = resources.getDimensionPixelSize(R.dimen.server_logo) * 2
        thread {
            val bitmap = ServerIcon.logo(origin, size)
            logos[origin] = Logo(bitmap)
            if (bitmap != null) runOnUiThread { if (!isDestroyed && view.isAttachedToWindow) view.setImageBitmap(bitmap) }
        }
    }

    private fun confirmRemove(entry: ServerEntry) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.remove_question, entry.name))
            .setMessage(R.string.remove_details)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.remove) { _, _ ->
                Server.store(this, Server.load(this).removed(entry.origin))
                Server.forgetData(entry.origin)
                logos.remove(entry.origin)
                ServerIcon.remove(this, entry.origin)
                showList()
            }
            .show()
    }

    // A server's logo as read once while the app runs; bitmap null: it has none.
    private class Logo(val bitmap: Bitmap?)

    companion object {
        /** EXTRA_UNREACHABLE says the server just tried couldn't be reached. */
        const val EXTRA_UNREACHABLE = "unreachable"

        private val logos = ConcurrentHashMap<String, Logo>()
    }
}
