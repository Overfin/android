package io.github.overfin.android

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Activity
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.autofill.AutofillManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.window.OnBackInvokedDispatcher

// The server's own site, in a view locked to that server. Everything the
// site does comes from the server, so it updates with it; this only adds
// what a page can't do by itself in a WebView.
class MainActivity : Activity() {
    private lateinit var origin: String
    private lateinit var web: WebView
    private lateinit var root: FrameLayout

    // The app's own player, under the page (NativePlayer).
    private lateinit var native: NativePlayer

    // What the site calls to download titles and play them from the device.
    private lateinit var downloads: DownloadsBridge
    private val downloadsChanged = Runnable { if (::downloads.isInitialized) downloads.changed() }

    // The network lost while a title played: offline once it stops.
    private var offlineWhenStopped = false
    private val main = Handler(Looper.getMainLooper())
    private var network: ConnectivityManager.NetworkCallback? = null

    // When the server was last asked which profile its site is on.
    private var profileAskedAt = 0L

    // The site's full screen, done by the app (NativePlayer.FULLSCREEN).
    private var appFullscreen = false

    // A server was just switched to: back mustn't lead to the previous one.
    private var forgetHistory = false

    // The element shown fullscreen, and how to tell the page it has left.
    private var fullscreen: View? = null
    private var leaveFullscreen: WebChromeClient.CustomViewCallback? = null

    // Between onStart and onStop: closing the picture-in-picture window
    // stops the activity before it says it left the window.
    private var started = false

    // The picture-in-picture window's settings last given: its shape, and
    // play or pause.
    private var pipSet: Pair<Rational?, Boolean>? = null

    // The app's controls (the notification, headphones, picture in
    // picture) act on its player (Playback.page).
    // Out of sight (the screen locked, another app), nothing plays: only
    // the picture-in-picture window keeps a video going.
    private val control: (String, Long) -> Unit = { what, ms ->
        if (what != "play" || started || isInPictureInPictureMode) native.command(what, ms)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val list = Server.load(this)
        // A server's home screen icon opens that server (OpenActivity).
        // Other apps can start this one too: only a server in the list
        // opens.
        val target = intent.getStringExtra(EXTRA_SERVER)?.takeIf { it in list }
        if (target == null) {
            startActivity(if (list.entries.isEmpty()) Intent(this, ConnectActivity::class.java) else Intent(this, ServersActivity::class.java))
            finish()
            return
        }
        origin = target
        Downloads.init(this)
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) WebView.setWebContentsDebuggingEnabled(true)
        root = FrameLayout(this)
        // On recent Android the app draws under the system bars: keep the site clear of them.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                // Full screen: the picture takes the whole screen, the cutout's edge too.
                if (appFullscreen) view.setPadding(0, 0, 0, 0)
                else view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        web = newWebView()
        Playback.page = control
        root.addView(web)
        native = NativePlayer(root, web, { origin }, { playing(it) }) { enterPip() }
        web.addJavascriptInterface(native.bridge, NativePlayer.NAME)
        web.addJavascriptInterface(AppFullscreen(), "OverfinFullscreen")
        downloads = DownloadsBridge(this, web) { origin }
        web.addJavascriptInterface(downloads, DownloadsBridge.NAME)
        Downloads.listen(downloadsChanged)
        setContentView(root)
        if (savedInstanceState == null || web.restoreState(savedInstanceState) == null) web.loadUrl(origin)
        if (savedInstanceState == null) offerIcon(intent)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { goBack() }
        }
    }

    // Opening a server while the app is on: another one replaces the page,
    // this one stays where it is.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val named = intent.getStringExtra(EXTRA_SERVER) ?: return
        val list = Server.load(this)
        if (named !in list) {
            startActivity(Intent(this, ServersActivity::class.java))
            return
        }
        if (named != origin) {
            closeFullscreen()
            keepScreenOn(false)
            native.stop()
            setAppFullscreen(false)
            origin = named
            forgetHistory = true
            web.loadUrl(origin)
        }
        offerIcon(intent)
    }

    private fun offerIcon(intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_CONNECTED, false)) ServerIcon.offer(this, origin)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun newWebView() = WebView(this).apply {
        setBackgroundColor(getColor(R.color.page))
        // The site draws its own scrollbar over the page: Android's would
        // make two.
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        // The next episode starts by itself.
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        // Password managers fill the site's sign-in form.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
        webViewClient = Client()
        webChromeClient = Chrome()
        addJavascriptInterface(ScreenHdr(this@MainActivity), ScreenHdr.NAME)
    }

    private inner class Client : WebViewClient() {
        // Whether a redirect took the view off the server: a sign-in at an
        // outside identity provider, which stays here until it comes back.
        private var away = false

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            if (Server.sameOrigin(url, origin)) {
                away = false
                return false
            }
            if (request.isRedirect) away = true
            val scheme = request.url.scheme
            if (away && scheme == "https") return false
            if (scheme == "https" || scheme == "http" || scheme == "mailto") openOutside(request.url)
            return true
        }

        override fun onPageFinished(view: WebView, url: String) {
            // Back on the server, however it came back (Back, a script):
            // the lock holds again.
            if (Server.sameOrigin(url, origin)) {
                away = false
                // The server answers: what waited (the queue, late reports) goes on.
                Downloads.backOnline()
                askProfile(true)
                view.run(NativePlayer.FULLSCREEN)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode) view.run(NativePlayer.pip(true))
            }
            if (forgetHistory) view.clearHistory()
            forgetHistory = false
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            keepScreenOn(Uri.parse(url).path?.startsWith("/play/") == true)
            if (Server.sameOrigin(url, origin)) askProfile(false)
            // The site signs in with a script, not a form Android sees sent:
            // leaving the page is what tells password managers to offer to save.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) getSystemService(AutofillManager::class.java)?.commit()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            // On an outside identity provider's pages, its own trouble isn't
            // the server's: the page says so, and Back returns.
            if (!request.isForMainFrame || away) return
            unreachable()
        }

        // The page's process died (memory, usually): start over, not crash.
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            recreate()
            return true
        }
    }

    // The server out of reach: its downloads, offline, for the profile last
    // chosen there; a server with none here goes back to the list.
    private fun unreachable() {
        if (Downloads.has(origin)) {
            startActivity(DownloadsActivity.intent(this, origin, Downloads.profile(origin)?.first, true))
        } else {
            startActivity(Intent(this, ServersActivity::class.java).putExtra(ServersActivity.EXTRA_UNREACHABLE, true))
        }
        finish()
    }

    // Which profile the site is on, kept for offline (Downloads.profile):
    // asked as pages change, now and then.
    private fun askProfile(now: Boolean) {
        val t = SystemClock.elapsedRealtime()
        if (!now && t - profileAskedAt < PROFILE_EVERY) return
        profileAskedAt = t
        Downloads.learnProfile(origin)
    }

    // The network gone with nothing playing: the server is tried, and its
    // downloads shown if it's out of reach. A title playing goes on (from
    // the device, or as far as it's loaded); the switch waits until it stops.
    private fun lost() {
        if (isDestroyed || !Downloads.has(origin)) return
        if (native.active) {
            offlineWhenStopped = true
            return
        }
        Thread {
            val reached = ServerApi(origin).get("/info").status == 200
            runOnUiThread { if (!reached && !isDestroyed && !native.active) unreachable() }
        }.start()
    }

    private inner class Chrome : WebChromeClient() {
        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (fullscreen != null) {
                callback.onCustomViewHidden()
                return
            }
            fullscreen = view
            leaveFullscreen = callback
            (window.decorView as ViewGroup).addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            showSystemBars(false)
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }

        override fun onHideCustomView() = closeFullscreen()

        // A video waiting to start shows the site's picture, not WebView's grey button.
        override fun getDefaultVideoPoster(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    }

    // What the app's player plays (NativePlayer), or null: the
    // notification, the lock screen and picture in picture follow it.
    private fun playing(now: NowPlaying?) {
        if (isDestroyed || Playback.page !== control) return
        Playback.origin = origin
        Playback.now = now
        if (now == null && offlineWhenStopped) {
            offlineWhenStopped = false
            lost()
        }
        if (now == null) PlaybackService.end() else PlaybackService.update(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) pip(now)
    }

    // ---- Picture in picture (Android 8 and later) ----

    // The video in a small window, when the player's button asks for it
    // (never by itself when leaving the app: that pauses, onStop).
    private fun enterPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val now = Playback.now ?: return
        try {
            enterPictureInPictureMode(pipParams(now, shape(now.width, now.height)))
        } catch (_: IllegalStateException) {
            // Turned off for the app in Android's settings.
        }
    }

    // The window's settings (its shape, its buttons), kept up to date.
    private fun pip(now: NowPlaying?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val shape = now?.let { shape(it.width, it.height) }
        val wanted = shape to (now?.playing == true)
        if (wanted == pipSet) return
        pipSet = wanted
        try {
            setPictureInPictureParams(pipParams(now, shape))
        } catch (_: IllegalStateException) {
            // Android wouldn't take them now.
        }
    }

    @TargetApi(Build.VERSION_CODES.O)
    private fun pipParams(now: NowPlaying?, shape: Rational?): PictureInPictureParams {
        val playing = now?.playing == true
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(shape)
            .setActions(listOf(
                remote(R.drawable.ic_back, R.string.back_10, PlaybackService.ACTION_BACK),
                if (playing) remote(R.drawable.ic_pause, R.string.pause, PlaybackService.ACTION_TOGGLE)
                else remote(R.drawable.ic_play, R.string.play, PlaybackService.ACTION_TOGGLE),
                remote(R.drawable.ic_forward, R.string.forward_10, PlaybackService.ACTION_FORWARD),
            ))
        return builder.build()
    }

    @TargetApi(Build.VERSION_CODES.O)
    private fun remote(icon: Int, label: Int, what: String): RemoteAction =
        RemoteAction(Icon.createWithResource(this, icon), getString(label), getString(label), PlaybackService.pending(this, what))

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (!::web.isInitialized) return
        web.run(NativePlayer.pip(isInPictureInPictureMode))
        // The window closed (not opened back into the app): the video stops.
        if (!isInPictureInPictureMode && !started) control("pause", 0)
    }

    private inner class AppFullscreen {
        @android.webkit.JavascriptInterface
        fun set(on: Boolean) {
            runOnUiThread { setAppFullscreen(on) }
        }
    }

    // Full screen: no system bars, the screen turned to the video, the
    // cutout's edge used; the page is told (fullscreenchange).
    private fun setAppFullscreen(on: Boolean) {
        if (isDestroyed || on == appFullscreen) return
        appFullscreen = on
        showSystemBars(!on)
        requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (on) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            }
        }
        root.requestApplyInsets()
        web.run("window.__appFullscreen && window.__appFullscreen($on);")
    }

    private fun closeFullscreen() {
        val view = fullscreen ?: return
        (window.decorView as ViewGroup).removeView(view)
        fullscreen = null
        leaveFullscreen?.onCustomViewHidden()
        leaveFullscreen = null
        showSystemBars(true)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    private fun keepScreenOn(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    @Suppress("DEPRECATION")
    private fun showSystemBars(show: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (show) window.insetsController?.show(WindowInsets.Type.systemBars())
            else window.insetsController?.hide(WindowInsets.Type.systemBars())
        } else {
            window.decorView.systemUiVisibility = if (show) View.SYSTEM_UI_FLAG_VISIBLE
            else View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    private fun openOutside(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            // Nothing on this device opens it.
        }
    }

    private fun goBack() {
        when {
            fullscreen != null -> closeFullscreen()
            appFullscreen -> setAppFullscreen(false)
            web.canGoBack() -> web.goBack()
            else -> finish()
        }
    }

    @Deprecated("Android 12 and older still call it.")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() = goBack()

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::web.isInitialized) web.saveState(outState)
    }

    override fun onStart() {
        super.onStart()
        started = true
        if (::web.isInitialized && network == null) {
            network = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(gone: Network) {
                    main.postDelayed({ if (getSystemService(ConnectivityManager::class.java).activeNetwork == null) lost() }, LOST_WAIT)
                }
            }.also { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(it) }
        }
    }

    override fun onStop() {
        started = false
        network?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        network = null
        // Out of sight without a picture-in-picture window (the screen
        // locked, another app): the video pauses.
        if (::native.isInitialized && !isInPictureInPictureMode && !isChangingConfigurations) native.command("pause", 0)
        super.onStop()
    }

    override fun onPause() {
        super.onPause()
        if (!::web.isInitialized) return
        // A video playing goes on out of sight, or in its small window.
        if (Playback.now?.playing != true && !isInPictureInPictureMode) web.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onResume() {
        super.onResume()
        if (!::web.isInitialized) return
        // It was removed from the list meanwhile.
        if (origin !in Server.load(this)) {
            startActivity(Intent(this, ServersActivity::class.java))
            finish()
            return
        }
        web.onResume()
    }

    override fun onDestroy() {
        Downloads.unlisten(downloadsChanged)
        main.removeCallbacksAndMessages(null)
        if (Playback.page === control) {
            Playback.page = null
            Playback.now = null
            PlaybackService.end()
        }
        if (::native.isInitialized) native.stop()
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }

    companion object {
        /** EXTRA_SERVER is the origin of the server to open. */
        const val EXTRA_SERVER = "server"

        /** EXTRA_CONNECTED says the person has just added the server. */
        const val EXTRA_CONNECTED = "connected"

        // How often the server is asked which profile its site is on, as pages change.
        private const val PROFILE_EVERY = 10_000L

        // How long a network change is let settle before the server is tried.
        private const val LOST_WAIT = 3_000L

        /** shape is the picture-in-picture window's for a video so wide and high: Android's limits kept; null without a size. */
        fun shape(width: Int, height: Int): Rational? {
            if (width <= 0 || height <= 0) return null
            val ratio = width.toDouble() / height
            return when {
                ratio > 2.39 -> Rational(239, 100)
                ratio < 1 / 2.39 -> Rational(100, 239)
                else -> Rational(width, height)
            }
        }

        fun intent(context: Context, origin: String): Intent =
            Intent(context, MainActivity::class.java).putExtra(EXTRA_SERVER, origin).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
