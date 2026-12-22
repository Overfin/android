# Overfin for Android

The Overfin app for Android phones and Android TV. It asks for a server's address,
checks that it's an Overfin server, then shows that server's own site, locked
to that server. The site comes from the server, so it updates with it: an app
release is only needed when the app's own part changes.

The app adds what a page can't do by itself in a WebView: fullscreen video,
keeping the screen on while playing, the back button, and a player of its
own. Videos play with Android's decoders through Media3, on a surface under
the site's player page, which keeps its controls, subtitles and menus; so
what the phone decodes (HEVC, AV1, Dolby sound, HDR) plays as it is, and the
site learns what the screen shows in HDR, which WebView doesn't tell it.
While a video plays, a media session gives it the lock screen's,
headphones' and Android's media controls, with a notification; picture in
picture opens from the player's button, and a video out of sight pauses. Addresses must use
https, but for a private network's address written as such (as
`192.168.1.10`, a server's gateway on its LAN) or the device's own
(`127.0.0.1`, `[::1]`), which may be plain http.

Titles can be downloaded to watch offline, when the server's operator
allows downloads: the site asks, and the app downloads in the background,
one title at a time, on Wi-Fi unless mobile data is allowed, and pauses
while a title plays. Each profile has its own downloads, in a screen of the
app's own; a title another profile already downloaded isn't downloaded
twice. Online, a downloaded title plays from the device in the site's
player. When the server can't be reached, the app shows the downloads of the
profile last chosen there, which play in a player of its own, with their
subtitles and audio tracks; what's watched reaches the server once it
answers again. The storage page, beside the list of servers, shows what each
server's downloads take and deletes any of them. How the site reaches the
app's downloads is in [docs/downloads-bridge.md](docs/downloads-bridge.md).

It can hold several servers, each with its own account: nothing has to be set
up between them. The app's icon opens its list of servers, to add, open or
remove one. Removing a server erases its sign-in, site data and downloads
from the device. A server is known by its address: one that moves to a new
address is added again, as a new server. Downloads made at the old address
stay under the old entry and still play offline from it, but what's watched
in them no longer reaches the server, and removing that entry deletes them.
A home screen icon opens its own server. A server with its own branding offers
one, with its name and logo, when it's added, and any server can get one from
the list. Android asks before adding it.

On Android TV (since 0.8.0), the same app shows on the TV's home screen, with
a banner of Overfin's mark. On LG TVs, [Overfin for webOS](https://github.com/Overfin/webos)
shows the site the same way, with the same list of servers, and on computers
[Overfin for desktop](https://github.com/Overfin/desktop), being built, will.

## Install

Download the APK from the [latest release](https://github.com/Overfin/android/releases/latest)
and open it on the phone (Android 7 or later, an ARM processor: its
FFmpeg decoders are built for ARM only); Android asks to allow
installing from the browser or file manager the first time. Releases are
signed with the same key, so each one installs over the last; the
certificate's SHA-256 fingerprint is
`bf8a87e53ef1b27c13cad9eae8f9b1f1edb98cb85ba9401060c391567fb269c8`.

Password managers fill the sign-in when they're Android's autofill service
(Settings, Passwords and autofill): a browser's own saved passwords don't
reach apps.

## Third-party software

The app includes [AndroidX Media3](https://github.com/androidx/media) 1.11.1
(Apache License 2.0) as its video player, and FFmpeg's audio decoders (AC3,
E-AC3, DTS, TrueHD/MLP, MP2) through Media3's FFmpeg module, so that sound
a phone doesn't decode plays as it is. [FFmpeg](https://ffmpeg.org) is
licensed under the GNU Lesser General Public License 2.1 or later; it's
unmodified (the head of its release/6.0 branch when built: commit 573f2b8
for the current release) and built as a shared library,
`libffmpegJNI.so`, which can be rebuilt and replaced:
`tools/build-ffmpeg.sh` builds `app/libs/media3-decoder-ffmpeg-1.11.1.aar`
from Media3's and FFmpeg's sources (Android NDK r28c). The app shows these
notices and the licenses' texts under Servers, Licenses.

## Build

With JDK 21 and the Android SDK (`ANDROID_HOME`, or `sdk.dir` in
`local.properties`):

```
./gradlew test lint assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. `assembleRelease`
signs with the key named by the `overfin.signing` property (a properties
file with `storeFile`, `password` and `alias`), else
`~/.config/overfin-android/release.properties`; without one, the release APK
is unsigned.

## How it's made

Overfin for Android's maintainer defines its product vision, architecture, security model and engineering rules, and retains authority over design decisions. Claude (Anthropic's AI) writes most of the code within those rules. Claude's commits carry a `Co-Authored-By: Claude` trailer. The code is checked by its automated tests and Android's lint. It hasn't had an independent security review yet.

## License

Copyright © 2026 The Overfin contributors. Licensed under the [GNU Affero General Public License, version 3](LICENSE) only (AGPL-3.0-only).
