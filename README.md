<p align="center"><img src="app/src/main/assets/brand-full.png" alt="StremBox" width="280"></p>

# StremBox

A sleek, lightweight Android streaming client (**arm64-v8a + armeabi-v7a** separate APKs) with a **dark cinematic UI**, **zero bundled catalog**, and a **triple native player engine (Media3 ExoPlayer + LibMPV + LibVLC)**.

## Features

- **100% Stremio Addon Driven**: No offline `catalog.json` bundled. Every home shelf, hero banner, genre, search result, movie/series detail, and episode list comes live from your enabled Stremio addons.
- **Default Catalog Addon**: Pre-installs only **Cinemeta** (`https://v3-cinemeta.strem.io/manifest.json`) on first launch. Add your own streaming and catalog addons in **Settings → Stremio Addons**.
- **Dark Cinematic UI**: Edge-to-edge dark theme (`#070708` / `#ff192b`), Figtree font, hero banner carousel, horizontal shelves, Top 10 numbered rows, detail sheets, seasons/episodes picker, Search, Library (`My List`, `Continue Watching`, `Watched`).
- **Triple Native Player (Landscape Fullscreen, Cutout `ALWAYS`, PiP)**:
  - **Primary**: AndroidX **Media3 ExoPlayer `1.5.1`** (fast-start big-file buffers `1s / 2s / 15s / 50s / 15s`, cross-protocol redirects, cleartext HTTP, HLS/DASH/RTSP/MP4/MKV/WebM).
  - **Fallback 1**: **LibMPV (`dev.jdtech.mpv:libmpv:0.4.1`)** (FFmpeg + `libass` — AC3/EAC3/DTS/TrueHD, styled ASS/SSA anime subs, 128 MiB demuxer cache).
  - **Fallback 2**: **LibVLC `3.6.0`** (AC3, EAC3, DTS, TrueHD, MKV, AVI, large remuxes). Automatically chains `ExoPlayer → LibMPV → LibVLC` on error (toggleable in Settings) and cycles **live inside the player** via the bottom **Engine** button.
- **In-Player Overlay Controls (`player.html`)**:
  - Left vertical **Brightness** bar (real window brightness)
  - Right vertical **Volume** bar connected to Android `AudioManager.STREAM_MUSIC` (synced on open & hardware volume keys)
  - Bottom live buttons (even while buffering): **Zoom** (one-tap cycle `Original` / `Fill` / `Stretch` / `16:9` / `4:3`), **Sources** (switch Stremio streams in-player), **Audio** (audio/language tracks), **Subtitles** (embedded + Stremio addon subtitles), **Speed**, **Engine** (`ExoPlayer` / `LibVLC`).
  - No rating buttons, no `"This option is unavailable"` toast.

## Build via GitHub Actions

Run **Actions → Build StremBox APKs → Run workflow** (or push a `v*` tag).
Download `StremBox-arm64-v8a.apk` or `StremBox-armeabi-v7a.apk` from the workflow artifacts (or from Releases when pushing a `v*` tag).

### Optional Release Signing Secrets
Add these repository secrets if you want a custom release signature:
- `KEYSTORE_BASE64` — base64-encoded `.jks` keystore
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`

Without secrets, GitHub Actions signs with the debug keystore so the APK installs cleanly out of the box.

## Local Build

```bash
gradle assembleRelease
# Output: app/build/outputs/apk/release/app-release.apk
```
