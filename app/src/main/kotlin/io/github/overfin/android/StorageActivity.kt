package io.github.overfin.android

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.format.Formatter
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/**
 * StorageActivity is what downloads take on this device, for whoever holds it (signed in or not, as the servers
 * page): each server's downloads and their size, the space left, and deleting any of them for every profile.
 * Whether downloads may use mobile data is set here too.
 */
class StorageActivity : Activity() {
    private lateinit var servers: LinearLayout
    private val refresh = Runnable { show() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Downloads.init(this)
        setContentView(R.layout.activity_storage)
        centerColumn()
        servers = findViewById(R.id.servers)
        findViewById<Switch>(R.id.mobile_data).apply {
            isChecked = Downloads.mobileData
            setOnCheckedChangeListener { _, on -> Downloads.mobileData = on }
        }
    }

    override fun onResume() {
        super.onResume()
        Downloads.listen(refresh)
        show()
    }

    override fun onPause() {
        Downloads.unlisten(refresh)
        super.onPause()
    }

    private fun show() {
        findViewById<TextView>(R.id.free).text = getString(R.string.storage_free, Formatter.formatShortFileSize(this, Downloads.free()))
        servers.removeAllViews()
        val names = Server.load(this).entries.associate { it.origin to it.name }
        val byServer = Downloads.copies.filter { it.visibleHolders.isNotEmpty() }.groupBy { it.origin }
        findViewById<View>(R.id.empty).visibility = if (byServer.isEmpty()) View.VISIBLE else View.GONE
        for ((origin, list) in byServer) {
            val total = list.sumOf { Downloads.size(it) }
            servers.addView(TextView(this).apply {
                text = getString(R.string.storage_server, names[origin] ?: origin.removePrefix("https://"), Formatter.formatShortFileSize(this@StorageActivity, total))
                setTextColor(getColor(R.color.muted))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, dp(4), 0, dp(12))
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) isAccessibilityHeading = true
            })
            list.sortedByDescending { it.addedAt }.forEach { servers.addView(row(it)) }
        }
    }

    private fun row(c: StoredCopy): View {
        val view = LayoutInflater.from(this).inflate(R.layout.row_download, servers, false)
        val name = c.title.name.ifEmpty { c.title.seriesName ?: "" }
        val size = Formatter.formatShortFileSize(this, Downloads.size(c))
        val profiles = c.visibleHolders.size
        view.findViewById<TextView>(R.id.name).text = name
        view.findViewById<TextView>(R.id.detail).text = DownloadsActivity.detail(this, c.title)
        view.findViewById<TextView>(R.id.status).text = listOf(size, resources.getQuantityString(R.plurals.profiles, profiles, profiles)).joinToString(" · ")
        view.findViewById<View>(R.id.play).visibility = View.GONE
        view.findViewById<View>(R.id.pause).visibility = View.GONE
        view.findViewById<Button>(R.id.delete).setOnClickListener {
            ConfirmDialog.show(this, getString(R.string.delete_for_everyone, name, size), getString(R.string.delete), true) {
                Downloads.deleteForEveryone(c.id)
            }
        }
        val picture = view.findViewById<ImageView>(R.id.picture)
        val file = Downloads.imageFile(c)
        Downloads.reader.execute {
            val bitmap = if (file.isFile) BitmapFactory.decodeFile(file.path) else null
            if (bitmap != null) runOnUiThread { if (!isDestroyed) picture.setImageBitmap(bitmap) }
        }
        return view
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
