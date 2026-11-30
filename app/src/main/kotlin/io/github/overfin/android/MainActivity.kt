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
import android.net.Uri
import android.os.Build
import android.os.Bundle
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

    // The app's controls act on this page's video (Playback.page).
    private val control: (String, Long) -> Unit = { what, ms ->
        // Played from the controls while out of sight: the view runs again.
        if (what == "play") web.onResume()
        web.run(PageVideo.command(what, ms))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val list = Server.load(this)
        val named = intent.getStringExtra(EXTRA_SERVER)
        // Other apps can start this one too: only a server in the list opens.
        val target = if (named != null) named.takeIf { it in list } else list.last
        if (target == null) {
            startActivity(if (list.entries.isEmpty()) Intent(this, ConnectActivity::class.java) else Intent(this, ServersActivity::class.java))
            finish()
            return
        }
        origin = target
        Server.store(this, list.opened(target))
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
        native = NativePlayer(root, web) { origin }
        web.addJavascriptInterface(native.bridge, NativePlayer.NAME)
        web.addJavascriptInterface(AppFullscreen(), "OverfinFullscreen")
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
        Server.store(this, list.opened(named))
        if (named != origin) {
            closeFullscreen()
            keepScreenOn(false)
            heard("{}")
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
    private fun newWebView() = object : WebView(this) {
        // Out of sight (the screen off, another app), WebView says its page
        // is hidden and the page's video stops, and won't play again: while
        // a video is there, the page is told it's still in view.
        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(if (Playback.now != null && Playback.page === control) VISIBLE else visibility)
        }
    }.apply {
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
        addJavascriptInterface(PageVideo { heard(it) }, PageVideo.NAME)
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
                view.run(PageVideo.SCRIPT)
                view.run(NativePlayer.FULLSCREEN)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode) view.run(PageVideo.pip(true))
            }
            if (forgetHistory) view.clearHistory()
            forgetHistory = false
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            keepScreenOn(Uri.parse(url).path?.startsWith("/play/") == true)
            // The site signs in with a script, not a form Android sees sent:
            // leaving the page is what tells password managers to offer to save.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) getSystemService(AutofillManager::class.java)?.commit()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            // On an outside identity provider's pages, its own trouble isn't
            // the server's: the page says so, and Back returns.
            if (!request.isForMainFrame || away) return
            startActivity(Intent(this@MainActivity, ServersActivity::class.java).putExtra(ServersActivity.EXTRA_UNREACHABLE, true))
            finish()
        }

        // The page's process died (memory, usually): start over, not crash.
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            recreate()
            return true
        }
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

    // What the page's video does (PageVideo): only the server's own pages
    // are heard.
    private fun heard(json: String) {
        if (isDestroyed || Playback.page !== control) return
        val now = if (json == "{}") null else if (Server.sameOrigin(web.url ?: "", origin)) NowPlaying.parse(json) else return
        Playback.origin = origin
        Playback.now = now
        if (now == null) PlaybackService.end() else PlaybackService.update(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) pip(now)
    }

    // ---- Picture in picture (Android 8 and later) ----

    // Leaving the app while a video plays shrinks it to a window: on
    // Android 12 and later by itself (auto-enter), before as the person
    // leaves (onUserLeaveHint).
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setAutoEnterEnabled(playing)
        return builder.build()
    }

    @TargetApi(Build.VERSION_CODES.O)
    private fun remote(icon: Int, label: Int, what: String): RemoteAction =
        RemoteAction(Icon.createWithResource(this, icon), getString(label), getString(label), PlaybackService.pending(this, what))

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return
        val now = Playback.now ?: return
        if (!now.playing || Playback.page !== control) return
        try {
            enterPictureInPictureMode(pipParams(now, shape(now.width, now.height)))
        } catch (_: IllegalStateException) {
            // Turned off for the app in Android's settings.
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (!::web.isInitialized) return
        web.run(PageVideo.pip(isInPictureInPictureMode))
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
    }

    override fun onStop() {
        started = false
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
