# Nuvio Family

A small family fork of [NuvioTV](https://github.com/NuvioMedia/NuvioTV): upstream's latest release
(currently on the 1.2.0 beta track) plus faster playback startup, seek preview thumbnails, and
a few household quality-of-life fixes.

## Why this fork exists

We wanted Nuvio to start a stream as quickly as Debrid Stream, the other player on our TVs. On the
official app, pressing a Continue Watching tile or a title's Play/Resume button took about twice as long
before you heard audio. Measuring each stage showed where the time went, and only part of it was the
add-on search that [NuvioMedia/NuvioTV#2290](https://github.com/NuvioMedia/NuvioTV/issues/2290) asks
to prefetch:

| Stage after the press | Time | What we changed |
| --- | --- | --- |
| Add-on stream search | ~0.6 s before the request goes out, then 0.75-1.35 s for the answer | Start the same search while the tile or Play button has focus; the press reuses it |
| Player opens the file | 1.2-1.7 s on a 4K MKV: read the head, then seek to the Matroska Cues at the end of a 14 GB file | Preload the head (2 MB) and the Cues of the stream auto-play would pick; the player reads them from memory and continues on the open connection |
| Frame-rate matching | ~0.7 s HDMI display-mode switch, with the player waiting for it before it was even built | Read the frame rate from the preloaded head; build and prepare the player during the switch, start audio once it is stable |

Prefetching the search alone was worth only about 0.3 s. The other two changes are most of the gain.

### Measured (press to first audio)

| Setup | Official 1.1.1 | Nuvio Family | Debrid Stream |
| --- | --- | --- | --- |
| onn 4K Pro, title page Resume, 4K HDR HEVC MKV (14 GB, debrid), frame-rate matching on, interleaved, median of 3 | 4.45 s | **2.12 s** | 2.13 s |
| Chromecast with Google TV, Continue Watching tiles, search prefetch only (first fork build), 9 plays each | 3.91 s (worst 5.79) | 3.62 s (worst 4.72) | not measured |

The first row is the code in `1.1.1+family.5`. Debrid Stream doesn't switch the display mode, so it
skips the ~0.7 s switch both Nuvio builds pay. The preload needs about 2 s of focus on a title page; a
press sooner than that falls back to the normal path (about 3.3 s in that test).

Cost: one add-on search per focused item (cached 15 min, as upstream already does for next-episode
preloading) and a few MB from the debrid host for the stream auto-play would pick. One item at
a time, dropped a few seconds after focus moves on.

The fork goes away once upstream ships comparable startup speed; the TVs then go back to the official
app. The prefetch is proposed upstream in #2290 and the pieces are written so they can go upstream as
separate PRs. For anything else (features, bugs, docs) see upstream; please don't file issues here.

## What differs from upstream

The `family` branch is an upstream release tag plus a few commits:

1. Playback start-up: prefetch the add-on search on Continue Watching / Next Up focus and on a title
   page's Play button, preload the auto-play stream's head and Cues, and overlap the frame-rate display
   switch with player start-up.
2. On-device seek preview thumbnails above the progress bar while scrubbing (hardware `MediaMetadataRetriever`
   with bundled `nextlib-mediainfo` fallback; lazy on-scrub so startup stays untouched).
3. Play deep link (`nuvio://play/<type>/<id>?profile=<name>`), search empty-cache retry, keyboard return
   focus fix, and opt-in per-TV app-health diagnostics.
4. The in-app updater reads this repository's releases instead of upstream's, with `<upstream>+family.<n>`
   versioning, `.github/workflows/family-release.yml`, and `family/` (daily upstream sync, badged icons,
   and the "Nuvio Family" label).

The build carries Nuvio's own public account, TMDB and Simkl settings, so profiles, add-ons and progress
sync the same as the official app. It has no Trakt keys (Trakt sign-in doesn't work) and sends no crash
reports to Nuvio.

Apart from those commits, upstream files are untouched. The release build copies `family/res*` over the app's resources
right before Gradle runs, so the installed app is called **Nuvio Family** and its launcher icon and TV
banner have a small amber "family" badge. The side-by-side benchmark build is called **Nuvio Test**.

## Releases and updates

- A daily job checks upstream's latest stable release. When there is a new one, it rebases the family
  commits onto that tag, then runs the **Family release** workflow on GitHub Actions. The workflow
  builds the same APK set upstream ships (`app-full-{armeabi-v7a,arm64-v8a,x86,x86_64,universal}-release.apk`),
  signs it with the family key and publishes a GitHub release.
- The app's own updater (Settings > About > Check for updates, or automatic) finds those releases and
  installs the APK for the device's ABI. Releases are signed with a different key than upstream's, so
  switching between the official app and this fork means uninstalling one first.

## Version scheme

`<upstream version>+family.<n>`, for example `1.1.1+family.3`; versionCode is
`<upstream versionCode> * 100 + n`. Updates are ordered like this:

```
1.1.1  <  1.1.1+family.1  <  1.1.1+family.2  <  1.1.2  <  1.1.2+family.1
```

So a family build is always newer than the upstream release it is based on, and a new upstream
release beats every family build of the previous one.

## License

GPL-3.0, like upstream; see [LICENSE](../LICENSE). All credit for the app goes to the
[NuvioTV contributors](https://github.com/NuvioMedia/NuvioTV/graphs/contributors).
