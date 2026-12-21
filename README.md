<p align="center"><img src="app/src/main/assets/brand-full.webp" alt="StremBox" width="280"></p>

# StremBox

A sleek, lightweight Android streaming client (**arm64-v8a + armeabi-v7a** separate APKs) with a **dark cinematic UI**, **zero bundled catalog**, and **native MPV + N-MPV + EXO + N-EXO players**.

> **Disclaimer:** This app does not host, store, or bundle any copyrighted media content. Out of the box, it connects to metadata catalogs (TMDB / Cinemeta) and lets users bring their own Stremio-compatible HTTP addons or direct media URLs.

## Features

- **100% Stremio Addon Driven**: No offline `catalog.json` bundled. Every home shelf, hero banner, genre, search result, movie/series detail, and episode list comes live from your enabled Stremio addons.
- **Default Catalog Addon**: Pre-installs only **Cinemeta** (`https://v3-cinemeta.strem.io/manifest.json`) on first launch. Add your own streaming and catalog addons in **Settings → Stremio Addons**.
- **Dark Cinematic UI**: Edge-to-edge dark theme (`#070708` / `#ff192b`), Figtree font, hero banner carousel, horizontal shelves, Top 10 numbered rows, detail sheets, seasons/episodes picker, Search, Library (`My List`, `Continue Watching`, `Watched`).
- **Native MPV + N-MPV + EXO + N-EXO Players (Landscape Fullscreen, Cutout `ALWAYS`, PiP)**: Auto plays MPV first (LibMPV FFmpeg + `libass` — AC3/EAC3/DTS/TrueHD, styled ASS/SSA subs, big remuxes, HLS/DASH/RTSP/MP4/MKV/WebM) and switches to EXO on failure. EXO is Media3 with Jellyfin's FFmpeg decoder for AC3/DTS audio; N-EXO is Media3 with NextLib FFmpeg renderers (native libs renamed so they cannot collide with MPV); N-MPV is Stremio's libmpv-android fork (mpv 0.42.0, FFmpeg 9.0.2) with every native lib renamed so it cannot collide with MPV. Top-bar engine switch (MPV → N-MPV → EXO → N-EXO), HW/SW auto by source (label only), poster only on first load then loading ring on the exact stuck frame (never black), HDR/SDR colour handling, slow-mobile-data optimization, reconnect on stream drops, never auto-close.
- **In-Player Overlay Controls (`player.html`)**:
  - Left vertical **Brightness** bar (real window brightness)
  - Right vertical **Volume** bar connected to Android `AudioManager.STREAM_MUSIC` (synced on open & hardware volume keys)
  - Bottom live buttons (even while buffering): **Zoom** (one-tap cycle `Original` / `Fill` / `Stretch` / `16:9` / `4:3`), **Sources** (switch Stremio streams in-player), **Audio** (audio/language tracks), **Subtitles** (embedded + Stremio addon subtitles), **Speed**.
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
