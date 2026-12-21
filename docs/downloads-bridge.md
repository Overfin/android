# The downloads bridge

What the server's site calls to have the app download titles, show its
downloads screen, and play a downloaded title from the device. Android
first; the desktop app is to offer the same calls, with a downloader of
its own.

The app downloads as MSFP Media's downloads say (playing section 6),
through the server's `POST /playback` with `purpose: download`: the site
only asks; the app makes the plays, fetches the pieces, keeps the
copies and sends what's watched of them. A copy belongs to the profile
that downloaded it; another profile downloading the same title (the
same copy, delivery and quality) gets the same file, after its own play
and stop.

Each play the app makes names the profile it's for (`profileId` in the
play request), so the queue, a second profile's play and the fresh
playback after 30 days go on whatever profile the session is on, or
none. The server refuses what switching to that profile would ask more
for: a profile with a PIN that isn't the session's own
(`pin-required`), and, from a kids profile or in kids mode, any profile
but the session's own (`kids-mode`): the app tries again later, until
that profile may be named. A title the profile can't see (`not-found`)
is refused for good: that profile doesn't get the copy.

## Calling it

The app puts `OverfinDownloads` on the page's `window`. A call is one
JSON message:

```js
OverfinDownloads.post(JSON.stringify({ id: 'r1', method: 'held', args: { profileId, titleIds } }));
```

`id` is the caller's (`^[A-Za-z0-9_-]{1,64}$`); the answer comes back
with it, through a function the page sets:

```js
window.__overfinDownloads = (message) => {
  // { id, result } or { id, error, ... }; or an event: { event: 'changed' }
};
```

The bridge works only for the server's own pages: the app checks, on
each call and before each answer, that the page shown is on the server's
origin (its scheme, host and port), as its player's `load` does. A call
from another page (an outside sign-in's) gets no answer, nor does one
whose answer comes once the app has opened another server. A message not
of its form (not plain JSON, an unknown method, an `id` not of its form,
over 64 KiB, nested deeper than 32 levels) gets none either.

Every call but `info` names the profile the site is on (`profileId`, the
active profile's `id` from `GET /me`): downloads are that profile's. The
app also keeps it as the profile last chosen on the server, which it
shows offline.

Errors: `invalid` (arguments not of their form), `not-found` (no such
title or copy, or none this profile has downloaded), `unreachable` (the
server didn't answer), `no-space`, `too-large`.

## The calls

### info

Whether this app downloads, and how. No arguments.

```json
{ "version": 1, "wifiOnly": true, "freeBytes": 51539607552 }
```

The site shows its download dialog and its Downloads button only when
`OverfinDownloads` is there and the account's template allows downloads
(`limits.maxDownloads` in `GET /me`, above 0). `version` changes when a
call changes in a way the site must know of. `wifiOnly`: downloads wait
for Wi-Fi (the device's holder can allow mobile data, on the app's
storage page).

### download

Asks for a download of a title's copy for the profile.

| Argument | |
|----------|--|
| `profileId` | the profile |
| `titleId` | the title (a film or an episode) |
| `versionId` | the copy, from the title's `copies` |
| `delivery` | `file` (the copy as it is) or `transcode` |
| `maxHeight` | `transcode` only, optional: 480, 720, 1080, 1440, 2160 or 4320 |
| `maxBitrateKbps` | `transcode` only, required: at least 1000, a multiple of 1000; the video's (the audio comes on top) |
| `audioTrack` | optional, `a<n>`: the audio a conversion holds (a file holds them all) |
| `subtitles` | the subtitle tracks chosen, `s<n>` (64 at most); forced ones are added by the app |

Answer: `{ "queued": true }`, once the app has it in its queue (or the
profile has it already; one the server refused is tried again, with what
the device has of it). The app reads the title's page first (its
copy's size, length and tracks): an unknown title or copy is
`not-found`; a copy of several parts can only be converted (`file` is
`not-found`). A download that won't fit on the device is `no-space`,
with `needBytes` and `freeBytes`: a file's size, or a conversion's upper
bound (its `maxBitrateKbps` and 512 kb/s of audio over its length, plus
5 %). Nothing is asked of the server's playback yet: the queue does
that, one download at a time, and its refusals show in the downloads
screen (and in `held`).

### held

What the profile has of titles: those it has downloaded, has on its way,
or was refused.

Arguments: `profileId`, `titleIds` (500 at most).

```json
{ "titles": { "title_movie_tmdb_603": { "state": "downloading", "percent": 42.5, "bytes": 1200000000, "totalBytes": 2800000000, "peer": false } } }
```

A title the profile hasn't asked for isn't listed. A title it holds
twice (another quality asked later) is given by the copy on the device,
which `stored` plays, until it's deleted; else by the latest. `state`:

| `state` | |
|---------|--|
| `downloaded` | on the device: it plays from there (`stored`) |
| `downloading` | its pieces are coming (`percent`, `bytes`, `totalBytes`: 0 when unknown, a conversion's) |
| `queued` | waiting its turn |
| `paused` | paused by hand, in the downloads screen |
| `no-space` | paused: the device is out of space |
| `watching` | waiting while a title plays |
| `wifi` | waiting for Wi-Fi (or a network) |
| `waiting` | the server said not now (`reason`: `limit`, `busy`, `signin`); tried again later, the next ones in the queue going meanwhile |
| `refused` | the server won't give it (`reason`: `unavailable`, `quality`, `changed`, `stopped`: its operator stopped it, `failed`: it kept failing); no retry, until it's asked for again (`download`) |

`peer: true`: it's a paired server's copy, and that server is the one
that said so. The app sends `{ "event": "changed" }` when downloads
change; progress isn't evented (ask again).

### open

Opens the app's downloads screen for the profile (its own native
screen: the one shown offline). Arguments: `profileId`. Answer: `{}`.

### stored

What the site's player needs to play a downloaded title from the device
instead of streaming it. Arguments: `profileId`, `titleId`. `not-found`
unless the profile has it downloaded.

```json
{
  "source": "overfin-store://0123456789abcdef0123456789abcdef/file",
  "titleId": "title_movie_tmdb_603", "versionId": "c1", "etag": "…",
  "delivery": "file", "durationMs": 8160000, "positionMs": 0,
  "playbackId": "play_…",
  "audioTracks": [ { "id": "a0", "language": "en", "channels": 6 } ],
  "subtitles": [ { "id": "s2", "form": "text", "parts": 1, "track": { "id": "s2", "language": "fr" } },
                 { "id": "s5", "form": "picture", "parts": 68, "track": { "id": "s5", "language": "en", "forced": true } } ]
}
```

- `source` goes to the app's player as a stream's address does:
  `OverfinNative.load(source, autoplay, startMs)`. The player reads it
  from the device's store; it takes no `overfin-store://` address but
  a downloaded copy of this server's, and only from the server's pages. No `play` is made to the server: there's no stream, and no
  seek-bar previews (none are downloaded).
- `audioTracks`: the copy's tracks it holds, as the title's `copies`
  give them: all of a file's (chosen by index with
  `OverfinNative.audioTrack(n)`, as now), the one of a conversion.
- `subtitles`: the tracks downloaded, as the copy describes them, with
  how they're kept: `text` (WebVTT, whole: `subtitle`) or `picture`
  (PGS by 120-second stretches, `parts` of them: `pictures`).
- `positionMs`: where this profile last stopped watching it from the
  device (the server's `userState` may be newer: another device).
- `playbackId`: the profile's download playback. The audio or subtitles
  chosen while the copy plays are kept for the title on it, as a
  stream's are (`PUT /playback/{id}/tracks`, online, from the site); absent
  before the server answered the profile's play.

### subtitle

A downloaded text track, whole, as the server rebuilt it (WebVTT).
Arguments: `profileId`, `titleId`, `track` (`s<n>`). Answer:
`{ "vtt": "WEBVTT\n\n…" }`.

### pictures

A stretch of a downloaded picture track (PGS), as the server sent it
(`pictures/<id>/<part>`: part *n* covers *n* × 120 s to (*n* + 1) ×
120 s, starting a little earlier), for the site's own PGS drawing.
Arguments: `profileId`, `titleId`, `track`, `part` (from 0, below
`parts`). Answer: `{ "data": "<base64>" }` (empty for a stretch with
no subtitles); a stretch over 16 MiB is `too-large`.

### report

What the profile watched of a downloaded title, played from the device
online: sent as the download playback's live reports, with `at` now
(MSFP Media playing 3 and 6). The app sends them after any the profile
made offline of the same copy, in order, and makes a fresh download
playback first when the last is past its 30 days.

Arguments: `profileId`, `titleId`, `kind` (`progress` or `stop`),
`positionMs`, `paused` (for `progress`). Send `progress` as the
player does for a stream (every `progressSeconds`, at once on a pause
and a resume) and `stop` when the viewing ends. Answer: `{}` once kept
(the app sends it at once when it can, later otherwise).

## Offline

Offline the site isn't shown: the app shows its downloads screen for
the profile last chosen online, and plays from it in a player of its
own. What's watched there is reported the same way when the server
answers again.
