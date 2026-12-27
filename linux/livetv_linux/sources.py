"""Channel source loaders matching the Android LiveTV feeds (zero external HTTP dependencies)."""

from __future__ import annotations

import gzip
import json
import re
import time
import urllib.request
from pathlib import Path
from typing import Dict, List

from .classifier import LanguageClassifier, is_hd_name, normalize_category, normalize_key
from .models import Channel, PlaylistConfig, StreamSource, StreamSpec
from .settings import Settings, default_cache_dir

USER_AGENT = "LiveTV/1.4 (Linux)"
CACHE_TTL_S = 12 * 3600

SAMSUNG_URLS = [
    "https://i.mjh.nz/SamsungTVPlus/.channels.json.gz",
    "https://raw.githubusercontent.com/matthuisman/i.mjh.nz/master/SamsungTVPlus/.channels.json.gz",
]
XIAOMI_M3U_URL = "https://www.apsattv.com/xiaomi.m3u"
TCL_M3U_URL = "https://www.apsattv.com/tclplus.m3u"
ZEE_M3U_URL = "https://raw.githubusercontent.com/rathee-ashish/zee-playlist/main/zee.m3u"
SONY_M3U_URL = "https://vk-playlist.pages.dev/sony.m3u"

_ATTR_RE = re.compile(r'([a-zA-Z0-9_-]+)="([^"]*)"')


def _http_get_bytes(url: str, timeout: int = 20) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        data = resp.read()
        if resp.headers.get("Content-Encoding", "").lower() == "gzip" or url.endswith(".gz"):
            try:
                return gzip.decompress(data)
            except Exception:
                return data
        return data


def _cached_fetch(cache_file: Path, urls: List[str], force: bool = False) -> bytes | None:
    if not force and cache_file.exists() and cache_file.stat().st_size > 0:
        age = time.time() - cache_file.stat().st_mtime
        if age < CACHE_TTL_S:
            return cache_file.read_bytes()
    for url in urls:
        try:
            data = _http_get_bytes(url)
            if data:
                cache_file.parent.mkdir(parents=True, exist_ok=True)
                cache_file.write_bytes(data)
                return data
        except Exception:
            continue
    if cache_file.exists() and cache_file.stat().st_size > 0:
        return cache_file.read_bytes()
    return None


def parse_m3u(
    text: str,
    provider: str,
    classifier: LanguageClassifier,
    start_number: int = 1001,
) -> List[Channel]:
    channels: List[Channel] = []
    cur_name = ""
    cur_logo = ""
    cur_group = ""
    cur_lang = ""
    cur_ua = ""
    cur_ref = ""
    cur_origin = ""
    cur_cookie = ""
    cur_kid = ""
    cur_key = ""
    num = start_number

    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        if line.startswith("#EXTINF:"):
            attrs = dict(_ATTR_RE.findall(line))
            cur_logo = attrs.get("tvg-logo", "")
            cur_group = attrs.get("group-title", "")
            cur_lang = attrs.get("tvg-language", "")
            cur_name = line.rsplit(",", 1)[-1].strip() if "," in line else attrs.get("tvg-name", "")
        elif line.startswith("#EXTVLCOPT:"):
            opt = line[len("#EXTVLCOPT:") :].strip()
            low = opt.lower()
            if low.startswith("http-user-agent="):
                cur_ua = opt.split("=", 1)[1].strip()
            elif low.startswith("http-referrer="):
                cur_ref = opt.split("=", 1)[1].strip()
            elif low.startswith("http-origin="):
                cur_origin = opt.split("=", 1)[1].strip()
        elif line.startswith("#KODIPROP:"):
            prop = line[len("#KODIPROP:") :].strip()
            if prop.startswith("inputstream.adaptive.license_key="):
                val = prop.split("=", 1)[1].strip()
                if ":" in val and not val.startswith("http"):
                    kid, key = val.split(":", 1)
                    cur_kid, cur_key = kid.strip(), key.strip()
        elif line.startswith("#EXTHTTP:"):
            try:
                hdr = json.loads(line[len("#EXTHTTP:") :].strip())
                if isinstance(hdr, dict):
                    cur_cookie = str(hdr.get("cookie", hdr.get("Cookie", cur_cookie)))
                    cur_ua = str(hdr.get("user-agent", hdr.get("User-Agent", cur_ua)))
            except Exception:
                pass
        elif line.startswith("http://") or line.startswith("https://"):
            url = line
            if "|" in url:
                url, pipe_part = url.split("|", 1)
                for part in pipe_part.split("&"):
                    if "=" in part:
                        k, v = part.split("=", 1)
                        kl = k.strip().lower()
                        if kl == "user-agent":
                            cur_ua = v.strip()
                        elif kl == "referer":
                            cur_ref = v.strip()
                        elif kl == "origin":
                            cur_origin = v.strip()
                        elif kl == "cookie":
                            cur_cookie = v.strip()
            name = cur_name or f"{provider} {num}"
            category = normalize_category(cur_group)
            langs = classifier.classify(name, category, cur_lang)
            spec = StreamSpec(
                url=url.strip(),
                title=name,
                user_agent=cur_ua,
                referer=cur_ref,
                origin=cur_origin,
                cookie=cur_cookie,
                clearkey_kid=cur_kid,
                clearkey_key=cur_key,
            )
            channels.append(
                Channel(
                    number=num,
                    name=name,
                    normalized_name=normalize_key(name),
                    category=category,
                    languages=langs,
                    is_hd=is_hd_name(name),
                    poster=cur_logo,
                    sources=[StreamSource(provider=provider, streams=[spec])],
                )
            )
            num += 1
            cur_name = cur_logo = cur_group = cur_lang = ""
            cur_ua = cur_ref = cur_origin = cur_cookie = cur_kid = cur_key = ""
    return channels


def parse_samsung_json(
    raw_bytes: bytes,
    region: str,
    classifier: LanguageClassifier,
) -> List[Channel]:
    data = json.loads(raw_bytes.decode("utf-8"))
    regions = data.get("regions", {})
    slug = data.get("slug", "stvp-{id}")
    code = region.strip().lower() or "in"
    selected_codes = list(regions.keys()) if code == "all" else ([code] if code in regions else [])

    out: List[Channel] = []
    num = 80_000
    for rcode in selected_codes:
        r_obj = regions.get(rcode) or {}
        ch_map = r_obj.get("channels") or {}
        for key, info in ch_map.items():
            if not isinstance(info, dict):
                continue
            name = str(info.get("name", "")).strip()
            if not name:
                continue
            raw_url = str(info.get("url", "")).strip()
            stream_url = raw_url or f"https://jmp2.uk/{slug.replace('{id}', str(key))}"
            logo = str(info.get("logo", "")).strip()
            group = str(info.get("group", "")).strip()
            chno = info.get("chno")
            try:
                ch_num = int(chno) if chno else num
            except Exception:
                ch_num = num
            category = normalize_category(group)
            langs = classifier.classify(name, category)
            spec = StreamSpec(url=stream_url, title=name, user_agent="okhttp/4.12.0")
            out.append(
                Channel(
                    number=ch_num,
                    name=name,
                    normalized_name=normalize_key(name),
                    category=category,
                    languages=langs,
                    is_hd=is_hd_name(name),
                    poster=logo,
                    sources=[StreamSource(provider="SamsungTV+", streams=[spec])],
                )
            )
            num += 1
    return out


def load_all_channels(
    settings: Settings,
    classifier: LanguageClassifier,
    cache_dir: Path | None = None,
    force_network: bool = False,
) -> List[Channel]:
    cdir = cache_dir or default_cache_dir()
    merged: Dict[str, Channel] = {}

    def ingest(items: List[Channel]) -> None:
        for ch in items:
            key = ch.normalized_name
            if not key:
                continue
            existing = merged.get(key)
            if existing is None:
                merged[key] = ch
            else:
                if not existing.poster and ch.poster:
                    existing.poster = ch.poster
                for lang in ch.languages:
                    if lang not in existing.languages:
                        existing.languages.append(lang)
                existing.sources.extend(ch.sources)

    if settings.samsung_enabled:
        raw = _cached_fetch(cdir / f"samsung_{settings.samsung_region}.json", SAMSUNG_URLS, force_network)
        if raw:
            try:
                ingest(parse_samsung_json(raw, settings.samsung_region, classifier))
            except Exception:
                pass

    if settings.public_iptv_enabled:
        code = settings.public_iptv_region.strip().lower() or "in"
        url = (
            "https://iptv-org.github.io/iptv/index.m3u"
            if code == "all"
            else f"https://iptv-org.github.io/iptv/countries/{code}.m3u"
        )
        raw = _cached_fetch(cdir / f"iptv_org_{code}.m3u", [url], force_network)
        if raw:
            ingest(parse_m3u(raw.decode("utf-8", errors="ignore"), "PublicIPTV", classifier, start_number=50_000))

    if settings.xiaomi_enabled:
        raw = _cached_fetch(cdir / "xiaomi.m3u", [XIAOMI_M3U_URL], force_network)
        if raw:
            ingest(parse_m3u(raw.decode("utf-8", errors="ignore"), "XiaomiTV+", classifier, start_number=60_000))

    if settings.tcl_enabled:
        raw = _cached_fetch(cdir / "tclplus.m3u", [TCL_M3U_URL], force_network)
        if raw:
            ingest(parse_m3u(raw.decode("utf-8", errors="ignore"), "TCLPlus", classifier, start_number=70_000))

    if settings.zee_repo_enabled:
        for idx, (fname, url) in enumerate((("zee.m3u", ZEE_M3U_URL), ("sony.m3u", SONY_M3U_URL))):
            raw = _cached_fetch(cdir / fname, [url], force_network)
            if raw:
                ingest(parse_m3u(raw.decode("utf-8", errors="ignore"), "ZeeRepo", classifier, start_number=20_000 + idx * 1000))

    for idx, pl in enumerate(settings.custom_playlists):
        if not pl.enabled or not pl.url:
            continue
        raw = _cached_fetch(cdir / f"custom_{idx}.m3u", [pl.url], force_network)
        if raw:
            ingest(parse_m3u(raw.decode("utf-8", errors="ignore"), pl.name or "Custom", classifier, start_number=90_000 + idx * 1000))

    result = list(merged.values())
    result.sort(key=lambda c: (c.number, c.name.lower()))
    return result
