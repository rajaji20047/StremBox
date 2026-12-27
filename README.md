<p align="center"><img src="app/src/main/assets/brand-full.webp" alt="StremBox" width="280"></p>

# StremBox

A sleek, lightweight Android streaming client (**arm64-v8a + armeabi-v7a** separate APKs) with a **dark cinematic UI**, **zero bundled catalog**, and **two native players — MPV (default) and Exo (NextLib)**.

> **Disclaimer:** This app does not host, store, or bundle any copyrighted media content. Out of the box, it connects to metadata catalogs (TMDB / Cinemeta) and lets users bring their own Stremio-compatible HTTP addons or direct media URLs.

## Features

- **100% Stremio Addon Driven**: No offline `catalog.json` bundled. Every home shelf, hero banner, genre, search result, movie/series detail, and episode list comes live from your enabled Stremio addons.
- **Default Catalog Addon**: Pre-installs only **Cinemeta** (`https://v3-cinemeta.strem.io/manifest.json`) on first launch. Add your own streaming and catalog addons in **Settings → Stremio Addons**.
- **CS3 Plugins Inbuilt**: CloudStream plugin runtime built in — add your own repos/providers in **Settings → CS3 Plugins** (nothing bundled), catalog rows on Home, Home-button long press switches the active plugin, search/sources/details follow the same rules as Stremio addons, playback in the same player (MPV default, or Exo when selected).
- **Dark Cinematic UI**: Edge-to-edge dark theme (`#070708` / `#ff192b`), Figtree font, hero banner carousel, horizontal shelves, Top 10 numbered rows, detail sheets, seasons/episodes picker, Search, Library (`My List`, `Continue Watching`, `Watched`).
- **Native MPV + Exo Players (Landscape Fullscreen, Cutout `ALWAYS`, PiP)**: MPV is the default player (Stremio's libmpv-android fork, mpv 0.42.0, FFmpeg 9.0.2, native libs renamed in the vendored AAR); Exo (Media3 + NextLib FFmpeg, libs renamed so they never conflict with MPV's) is the second player, selectable in Settings → Playback — AC3/EAC3/DTS/TrueHD, styled ASS/SSA subs, big remuxes, HLS/DASH/RTSP/MP4/MKV/WebM. HW/SW switch in Settings (HW on = mediacodec chain with auto SW fallback, label shows the actual HW+/HW/SW), poster only on first load then the exact stuck frame under the loading logo (never black), reconnect on stream drops, source-only fallback on failure, never auto-close.
- **In-Player Overlay Controls (`player.html`)**:
  - Left vertical **Brightness** bar (real window brightness)
  - Right vertical **Volume** bar connected to Android `AudioManager.STREAM_MUSIC` (synced on open & hardware volume keys)
  - Bottom live buttons (even while buffering): **Zoom** (one-tap cycle `Original` / `Fill` / `Stretch` / `16:9` / `4:3`), **Sources** (switch streams in-player), **Episodes**, **Audio** (audio/language tracks), **Subtitles** (embedded subtitles), **Speed**.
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
