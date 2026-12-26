# Live TV

An Android TV and Android phone live television player built with **Kotlin** and **AndroidX Media3 (ExoPlayer)**. Designed for fast D-pad navigation on TV remotes while still supporting portrait browsing, gestures, and Picture-in-Picture on phones.

- **Package ID:** `is.live.tv`
- **Minimum SDK:** Android 7.0 (API 24)
- **Target / Compile SDK:** Android 15 (API 35)

---

## Screenshots (Android TV)

| TV Guide | Channel Banner & EPG |
| :---: | :---: |
| ![TV Guide over live playback](docs/screenshots/tv-guide.png) | ![Channel banner with EPG slots](docs/screenshots/banner-epg.png) |

| Content Sources | Source Priority Order |
| :---: | :---: |
| ![Content sources settings](docs/screenshots/settings-sources.png) | ![Source priority order settings](docs/screenshots/source-order.png) |

---

## Sources & Catalog

All sources are optional and toggleable from **Settings → Content Sources**. Changes reload from local cache right away without restarting the app.

- **JioTV Account** — OTP sign-in, official live streams, EPG, catch-up replay, and optional hiding of channels outside your plan.
- **Zee Repository** — Community Zee and Sony playlists with automatic token freshness selection.
- **Samsung TV+** — Free ad-supported channels and inline EPG across available regions via `i.mjh.nz`, with cached redirect lookups and neighbour prefetching.
- **Xiaomi TV+ *(Experimental)*** — Direct Xiaomi TV+ catalog, live `/mitv/epg/channels` guide, and Pluto bearer token support, with `apsattv.com/xiaomi.m3u` as a fallback.
- **TCL Channel *(Experimental)*** — Direct TCL Channel Waterfall API supplemented by `apsattv.com/tclplus.m3u`. Uses XMLTV feeds (Plex, `epgshare01`, and existing Indian XMLTV guides) for EPG matching.
- **Public IPTV (`iptv-org`)** — Country-specific and global free-to-air playlists.
- **Custom Playlists (M3U / M3U8)** — Up to 10 playlists with ClearKey, Widevine, and custom HTTP header support.
- **CNCVerse Addon** — Optional Stremio-compatible `manifest.json` addon source. Includes **Hide When Unavailable**, which checks reachability in the background and hides only CNCVerse-only channels when offline (channels available on JioTV, FAST sources, or other providers stay visible).

### Source Priority & Merging
- Matching channels from multiple providers merge into one entry with stable numbering.
- **Settings → Source Priority Order** lets you move providers up or down. Higher entries are tried first; CNCVerse sits last by default so official and direct FAST streams take precedence.
- Categories are normalized into 14 standard sections, and duplicate/noisy language tags and SEO suffixes are cleaned up locally.

---

## Playback & Controls

- **Media3 ExoPlayer** with DASH (ClearKey / Widevine), HLS, and bridge fallback.
- **Quality Lock & Audio Memory** — Lock playback to a fixed cap (e.g. `1080p`) or leave on `Auto`, pick stream priority (`DASH` / `HLS`), and remember preferred audio per channel.
- **Live Edge Offset & Buffer Profiles** — Trail behind the live edge (`10s` / `15s` / `25s`) and tune buffer sizes for slower networks.
- **Subtitles (`CC`)** — Deduplicated live cues with configurable size, color, background opacity, and edge outline/shadow.
- **Catch-up Replay** — Play supported past programmes from the banner or timeline EPG grid with D-pad and touch seeking, plus a quick `LIVE` button to jump back.
- **Live HLS Recording** — Records directly to `Movies/cnc_tv/` (MP4 muxing with TS fallback and AES-128 support). Follows CDN redirects so relative variant/segment URLs resolve accurately.
- **Channel Info (`i`)** — Bounded, D-pad-scrollable view showing metadata, active stream details, and all configured sources, with pinned `Copy URL`, `Copy All`, and `Close` buttons.

### TV & Phone UX
- **TV:** Fullscreen playback, translucent TV Guide, horizontal timeline EPG, customizable banner buttons and order (`Captions` and `Record` hidden by default and toggleable in Settings), numeric keypad, and Android TV launcher integration (Favourites and Watch Next deep links via `livetv://channel/...`).
- **STB / JioSTB Color Keys:** Dedicated hardware remote shortcuts during playback — **Red** (Audio Language), **Green** (Video Quality), **Yellow** / **Guide** (TV Guide / EPG Channel List), **Blue** (Switch Source), plus **Info (`i`)** for Channel Info.
- **Phone:** Portrait split browser, fullscreen landscape mode, Picture-in-Picture (Android 8.0+), and swipe gestures for brightness and volume.

---

## Build & Test

### Requirements
- **JDK 17**
- **Android SDK** (`compileSdk 35`, `minSdk 24`, `targetSdk 35`)
- **Gradle Wrapper** (`.\gradlew.bat` / `./gradlew`)

```powershell
# Run unit tests
.\gradlew.bat testDebugUnitTest

# Build debug APK
.\gradlew.bat assembleDebug

# Build minified release APK
.\gradlew.bat assembleRelease
```

---

## Notes & Troubleshooting

- **Black video when taking `adb` screenshots or using `screenrecord` on TV:** `FLAG_SECURE` is disabled and `surfaceView.setSecure(false)` is set explicitly. On many Android TV boxes (including Amlogic `MesonHwc2`), `SurfaceView` uses a hardware video overlay plane that `adb` cannot read back. Open **Settings → Playback & Streaming** and switch **Video Surface** to **TextureView** to capture video frames normally. Switch back to **SurfaceView** if you prefer hardware-overlay playback.
- **Slow first sync after enabling new sources:** Cached channels appear immediately on startup and toggle. Larger XMLTV guides preload in the background a few seconds after launch so navigation stays responsive.
- **TCL Channel EPG:** TCL's own live EPG endpoints require a TV-registered serial (`dnum`) and return errors without one, so this app leaves `dnum` empty and uses XMLTV guides for TCL schedule data instead.
- **Local recordings location:** Saved to `Movies/cnc_tv/` (MediaStore on Android 10+, or app Movies folder if restricted by TV firmware).

---

## License

Released under the [MIT License](LICENSE).

---

## Credits

- **JioTV & JioTV+** — UI inspiration, official live streams, EPG, and catch-up.
- **F-e-n-y-x / JioTV-AndroidTV-** & **habitual69 / livTvee** — Open-source integration references.
- **Samsung TV+ / `i.mjh.nz`**, **Xiaomi TV+**, **TCL Channel**, **`apsattv.com`**, and **`iptv-org`** — Free ad-supported and public channel feeds.
- **`mitthu786/tvepg`**, **`avkb.short.gy`**, **`tsneh-tvepg`**, and **`epgshare01`** — Open XMLTV programme guides.
- **CNCVerse** — Community addon ecosystem.
