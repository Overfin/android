package io.github.overfin.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle

// What the app's icon and a server's home screen icon start. A server's
// icon passes the server on to the app, which checks it against its list.
// The app's icon opens the servers page, over a server's page if one is
// open (back returns to it), or the Connect page while the list is empty.
class OpenActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val server = intent.getStringExtra(MainActivity.EXTRA_SERVER)
        startActivity(
            when {
                server != null -> MainActivity.intent(this, server)
                Server.load(this).entries.isEmpty() -> Intent(this, ConnectActivity::class.java).addFlags(TO_FRONT)
                else -> Intent(this, ServersActivity::class.java).addFlags(TO_FRONT)
            },
        )
        finish()
    }

    private companion object {
        // Into the app's task, the page already there brought to the front
        // rather than a second one.
        const val TO_FRONT = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
    }
}
