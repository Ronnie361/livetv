# Live TV

A D-pad-first live television client for **Android TV** and **Android Phones**, built with **Kotlin** and **AndroidX Media3 (ExoPlayer)**.

- **Package ID:** `is.live.tv`
- **Minimum SDK:** Android 7.0 (API 24)
- **Target / Compile SDK:** Android 15 (API 35)

---

## Features

### Content Sources & Unified Catalog
- **JioTV Account** — OTP sign-in, official live streams, EPG guide, catch-up replay, and plan filtering.
- **CNCVerse Addon** — Optional Stremio-compatible `manifest.json` addon sources.
- **Zee Repository** — Optional Zee and Sony playlist feeds with token freshness checks.
- **Samsung TV+** — Free ad-supported live channels and XMLTV EPG across all 11 available regions (`i.mjh.nz`), with cached redirect resolution and neighbor prefetching for faster channel switching.
- **Xiaomi TV+ & TCL Channel** — Public FAST playlists (`apsattv.com`) with region filtering.
- **Public IPTV (`iptv-org`)** — Country and global free-to-air public playlists (including 800+ Indian channels).
- **Custom Playlists (M3U / M3U8)** — Import up to 10 playlists with ClearKey/Widevine and custom HTTP header support.
- **Smart Local Merging & Stable Numbers** — Merges duplicate channels across providers, collapses multi-language dub families, refines categories and languages locally, and persists stable channel numbers across source toggles.

### Playback, Subtitles & Catch-up
- **Media3 ExoPlayer** with DASH (ClearKey/Widevine), HLS, and bridge fallback.
- **Broadcast-Style Subtitles (`CC`)** — Deduplicated live cues with stale-line auto-clear and dedicated appearance settings (size, color, background opacity, outline/drop shadow).
- **Catch-up Replay & SeekBar** — Replay supported past programmes directly from the banner or EPG timeline with touch and D-pad seeking.
- **Quality Lock, Multi-Audio Memory, Aspect Modes & Live Edge Offset** — Lock resolution cleanly, remember chosen audio per channel, and optionally trail the live edge (`10s` / `15s` / `25s`) on slow connections.
- **Stream Recording** — Records live HLS streams directly to `Movies/` with MP4/TS support.

### Android TV & Mobile Experience
- **TV Banner & Timeline EPG Grid** — Orderable action pills (`TV Guide`, Audio, `CC`, NumPad, Favourite, Record, Info, Source, Quality, PiP), dynamic `LIVE` button during replay, and multi-hour EPG timeline.
- **Android TV Launcher Integration** — Publishes Favourite channels and Watch Next items to the Android TV home screen with `livetv://channel/...` deep links.
- **Phone Features** — Portrait split browser, fullscreen landscape mode, Picture-in-Picture (Android 8.0+), and swipe gestures for brightness and volume.

---

## Building Locally

### Prerequisites
- **JDK 17**
- **Android SDK** (`compileSdk 35`, `minSdk 24`, `targetSdk 35`)
- **Gradle Wrapper** (`./gradlew` or `.\gradlew.bat`)

```powershell
# Run unit tests
.\gradlew.bat testDebugUnitTest

# Build debug APK
.\gradlew.bat assembleDebug

# Build minified release APK
.\gradlew.bat assembleRelease
```

---

## Credits & Acknowledgements
- **JioTV & JioTV+** — UI inspiration, official live streams, EPG, and catch-up.
- **F-e-n-y-x / JioTV-AndroidTV-** & **habitual69 / livTvee** — Open-source integration references.
- **Samsung TV+ / `i.mjh.nz`**, **Xiaomi TV+**, **TCL Channel**, **`apsattv.com`**, and **`iptv-org`** — Free ad-supported and public channel feeds.
- **`mitthu786/tvepg`**, **`avkb.short.gy`**, and **`tsneh-tvepg`** — Open XMLTV programme guides.
- **CNCVerse** — Community addon ecosystem.
