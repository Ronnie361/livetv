"""XDG-compliant JSON settings store for LiveTV Linux."""

from __future__ import annotations

import json
import os
from dataclasses import dataclass, field
from pathlib import Path
from typing import List, Set

from .models import PlaylistConfig

STANDARD_LANGUAGES: List[str] = [
    "Hindi",
    "English",
    "Tamil",
    "Telugu",
    "Malayalam",
    "Kannada",
    "Bengali",
    "Marathi",
    "Gujarati",
    "Punjabi",
    "Odia",
    "Bhojpuri",
    "Assamese",
    "Urdu",
    "Japanese",
    "Korean",
    "Others",
]

NATIVE_LANGUAGE_LABELS = {
    "Hindi": "Hindi · हिन्दी",
    "Tamil": "Tamil · தமிழ்",
    "Telugu": "Telugu · తెలుగు",
    "Bengali": "Bengali · বাংলা",
    "Malayalam": "Malayalam · മലയാളം",
    "Kannada": "Kannada · ಕನ್ನಡ",
    "Marathi": "Marathi · मराठी",
    "Gujarati": "Gujarati · ગુજરાતી",
    "Punjabi": "Punjabi · ਪੰਜਾਬੀ",
    "Odia": "Odia · ଓଡ଼ିଆ",
    "Bhojpuri": "Bhojpuri · भोजपुरी",
    "Assamese": "Assamese · অসমীয়া",
    "Urdu": "Urdu · اردو",
}


def format_language_label(lang: str) -> str:
    return NATIVE_LANGUAGE_LABELS.get(lang, lang)


def default_config_dir() -> Path:
    xdg = os.environ.get("XDG_CONFIG_HOME")
    base = Path(xdg) if xdg else Path.home() / ".config"
    return base / "livetv"


def default_cache_dir() -> Path:
    xdg = os.environ.get("XDG_CACHE_HOME")
    base = Path(xdg) if xdg else Path.home() / ".cache"
    return base / "livetv"


@dataclass
class Settings:
    cncverse_enabled: bool = True
    manifest_urls: List[str] = field(default_factory=list)
    samsung_enabled: bool = True
    samsung_region: str = "in"
    xiaomi_enabled: bool = False
    xiaomi_region: str = "in"
    tcl_enabled: bool = False
    tcl_region: str = "in"
    public_iptv_enabled: bool = True
    public_iptv_region: str = "in"
    zee_repo_enabled: bool = False
    custom_playlists: List[PlaylistConfig] = field(default_factory=list)

    excluded_languages: Set[str] = field(default_factory=set)
    sort_by_language: bool = True
    preferred_languages: List[str] = field(default_factory=list)
    favourites: Set[str] = field(default_factory=set)
    recently_viewed: List[str] = field(default_factory=list)
    last_channel: str = ""
    last_mode: str = "all"
    last_arg: str = ""

    hwdec: str = "auto-safe"
    volume: int = 100
    show_stats_hud: bool = False

    def toggle_favourite(self, normalized_name: str) -> bool:
        if normalized_name in self.favourites:
            self.favourites.remove(normalized_name)
            return False
        self.favourites.add(normalized_name)
        return True

    def record_recent(self, normalized_name: str, max_items: int = 30) -> None:
        self.recently_viewed = [k for k in self.recently_viewed if k != normalized_name]
        self.recently_viewed.insert(0, normalized_name)
        del self.recently_viewed[max_items:]
        self.last_channel = normalized_name


class SettingsStore:
    def __init__(self, path: Path | None = None) -> None:
        self.path = path or (default_config_dir() / "settings.json")
        self.settings = self.load()

    def load(self) -> Settings:
        if not self.path.exists():
            return Settings()
        try:
            raw = json.loads(self.path.read_text(encoding="utf-8"))
        except Exception:
            return Settings()
        playlists = [
            PlaylistConfig(
                id=str(p.get("id", "")),
                name=str(p.get("name", "")),
                url=str(p.get("url", "")),
                enabled=bool(p.get("enabled", True)),
            )
            for p in raw.get("custom_playlists", [])
            if isinstance(p, dict) and p.get("url")
        ]
        manifest_urls = [
            str(u).strip()
            for u in raw.get("manifest_urls", [])
            if isinstance(u, str) and u.strip()
        ]
        return Settings(
            cncverse_enabled=bool(raw.get("cncverse_enabled", True)),
            manifest_urls=list(dict.fromkeys(manifest_urls)),
            samsung_enabled=bool(raw.get("samsung_enabled", True)),
            samsung_region=str(raw.get("samsung_region", "in") or "in").lower(),
            xiaomi_enabled=bool(raw.get("xiaomi_enabled", False)),
            xiaomi_region=str(raw.get("xiaomi_region", "in") or "in").lower(),
            tcl_enabled=bool(raw.get("tcl_enabled", False)),
            tcl_region=str(raw.get("tcl_region", "in") or "in").lower(),
            public_iptv_enabled=bool(raw.get("public_iptv_enabled", True)),
            public_iptv_region=str(raw.get("public_iptv_region", "in") or "in").lower(),
            zee_repo_enabled=bool(raw.get("zee_repo_enabled", False)),
            custom_playlists=playlists,
            excluded_languages=set(raw.get("excluded_languages", [])),
            sort_by_language=bool(raw.get("sort_by_language", True)),
            preferred_languages=list(dict.fromkeys(raw.get("preferred_languages", []))),
            favourites=set(raw.get("favourites", [])),
            recently_viewed=list(raw.get("recently_viewed", []))[:30],
            last_channel=str(raw.get("last_channel", "")),
            last_mode=str(raw.get("last_mode", "all") or "all"),
            last_arg=str(raw.get("last_arg", "")),
            hwdec=str(raw.get("hwdec", "auto-safe") or "auto-safe"),
            volume=max(0, min(130, int(raw.get("volume", 100)))),
            show_stats_hud=bool(raw.get("show_stats_hud", False)),
        )

    def save(self) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        s = self.settings
        payload = {
            "cncverse_enabled": s.cncverse_enabled,
            "manifest_urls": list(dict.fromkeys(u.strip() for u in s.manifest_urls if u.strip())),
            "samsung_enabled": s.samsung_enabled,
            "samsung_region": s.samsung_region,
            "xiaomi_enabled": s.xiaomi_enabled,
            "xiaomi_region": s.xiaomi_region,
            "tcl_enabled": s.tcl_enabled,
            "tcl_region": s.tcl_region,
            "public_iptv_enabled": s.public_iptv_enabled,
            "public_iptv_region": s.public_iptv_region,
            "zee_repo_enabled": s.zee_repo_enabled,
            "custom_playlists": [
                {"id": p.id, "name": p.name, "url": p.url, "enabled": p.enabled}
                for p in s.custom_playlists
            ],
            "excluded_languages": sorted(s.excluded_languages),
            "sort_by_language": s.sort_by_language,
            "preferred_languages": list(dict.fromkeys(s.preferred_languages)),
            "favourites": sorted(s.favourites),
            "recently_viewed": s.recently_viewed[:30],
            "last_channel": s.last_channel,
            "last_mode": s.last_mode,
            "last_arg": s.last_arg,
            "hwdec": s.hwdec,
            "volume": s.volume,
            "show_stats_hud": s.show_stats_hud,
        }
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(payload, indent=2), encoding="utf-8")
        tmp.replace(self.path)
