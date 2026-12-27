# LiveTV for CachyOS / Arch Linux

A lightweight native Linux desktop port of **LiveTV** built with **Python + PyQt6 + libmpv (OpenGL)**.

- **Native Wayland & X11** (KDE Plasma 6, Hyprland, GNOME, Sway) using `libmpv` OpenGL rendering (`hwdec=auto-safe` for VA-API / NVDEC / Vulkan)
- **Zero AUR dependencies** — uses only official CachyOS / Arch packages (`python`, `python-pyqt6`, `mpv`)
- **Same features as Android LiveTV:**
  - Top-level **Languages (Regional)** picker with native scripts (`Hindi · हिन्दी`, `Tamil · தமிழ்`, `Bengali · বাংলা`, etc.) and channel counts
  - **Sort Channels by Language** with **Preferred Languages** pinned & reorderable at the top
  - **Instant Search** (`/` or `Ctrl+F`)
  - **Live Stream Stats HUD** (`I` or **Stats** button) showing resolution, FPS, codec, hwdec, video/audio bitrate, buffer duration, and dropped frames
  - **Feeds:** Samsung TV+, Public IPTV (`iptv-org`), Xiaomi TV+, TCL Channel, Zee/Sony M3U, and Custom M3U/M3U8 playlists (with HLS/DASH + ClearKey support)

## Install on CachyOS / Arch Linux

### Option 1: Install the prebuilt package from GitHub Releases
Download `livetv-linux-*.pkg.tar.zst` from the [Releases](https://github.com/Ronnie361/livetv/releases) page, then run:

```bash
sudo pacman -U livetv-linux-*.pkg.tar.zst
```

### Option 2: Build locally with `makepkg`
```bash
git clone https://github.com/Ronnie361/livetv.git
cd livetv/linux
makepkg -si
```

### Option 3: Run directly from source
```bash
sudo pacman -S --needed python python-pyqt6 mpv
cd livetv/linux
python3 -m livetv_linux
```

## Keyboard Shortcuts
- `/` or `Ctrl+F` — Focus Search
- `G` — Toggle TV Guide & Channel List
- `F` or Double-click video — Toggle Fullscreen
- `I` — Toggle Live Stream Stats HUD
- `Space` — Play / Pause
- `PageUp` / `PageDown` — Previous / Next Channel
- `Esc` — Exit Fullscreen or return from Languages picker
