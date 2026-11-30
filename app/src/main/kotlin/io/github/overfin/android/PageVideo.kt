package io.github.overfin.android

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView

// The site's video, for the app's own controls (the notification, the lock
// screen, headphones, the picture-in-picture window): WebView keeps a
// page's media to itself. A small script, put in each of the server's
// pages (SCRIPT), tells what plays as it changes; the controls act on the
// video itself, and the site's player follows its video's events as it
// does for its own buttons.
class PageVideo(private val heard: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())

    // Called by the page, off the main thread.
    @JavascriptInterface
    fun state(json: String) {
        main.post { heard(json) }
    }

    companion object {
        /** NAME is what the page calls it. */
        const val NAME = "OverfinPlayback"

        // In each page once: reports on the video's events (they don't
        // bubble, so they're caught on the way down) and every 2 s while
        // a video is there, for the place and the Media Session's title,
        // which come without events. An empty report: no video.
        const val SCRIPT = """(() => {
  if (window.__overfinVideo) return;
  const video = () => document.querySelector('video, overfin-video');
  let last = '';
  const send = () => {
    const v = video();
    let state = {};
    if (v) {
      const m = navigator.mediaSession && navigator.mediaSession.metadata;
      const art = m && m.artwork && m.artwork[0];
      state = {
        playing: !v.paused && !v.ended,
        position: Math.round((v.currentTime || 0) * 1000),
        duration: isFinite(v.duration) ? Math.round(v.duration * 1000) : 0,
        width: v.videoWidth, height: v.videoHeight,
        title: m ? m.title : document.title, artist: m ? m.artist : '', album: m ? m.album : '',
        artwork: art ? art.src : '',
      };
    }
    const json = JSON.stringify(state);
    if (json !== last || v) OverfinPlayback.state(json);
    last = json;
  };
  for (const e of ['play', 'pause', 'playing', 'ended', 'seeked', 'loadedmetadata', 'durationchange', 'emptied', 'resize']) {
    document.addEventListener(e, send, true);
  }
  setInterval(() => { if (video() || last !== '{}') send(); }, 2000);
  window.__overfinVideo = {
    run(what, ms) {
      const v = video();
      if (!v) return;
      if (what === 'play') v.play().catch(() => {});
      else if (what === 'pause') v.pause();
      else if (what === 'jump') v.currentTime = Math.max(0, v.currentTime + ms / 1000);
      else if (what === 'seek') v.currentTime = Math.max(0, ms / 1000);
    },
  };
  send();
})();"""

        /** command is the script that has the page's video do something: play, pause, jump (ms ahead, or back when negative), seek (to ms). */
        fun command(what: String, ms: Long = 0): String =
            "window.__overfinVideo && window.__overfinVideo.run('$what', $ms);"

        /** pip is the script that marks the page as in a picture-in-picture window, or no more. */
        fun pip(on: Boolean): String = "document.documentElement.classList.toggle('pip', $on);"
    }
}

/** run has the WebView's page run a script. */
fun WebView.run(script: String) = evaluateJavascript(script, null)
