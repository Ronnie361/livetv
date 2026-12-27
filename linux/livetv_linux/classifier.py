"""Channel language and category classification, reusing Android channel_rules.json."""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Dict, List

_NON_ALNUM = re.compile(r"[^a-z0-9]+")
_HD_PATTERN = re.compile(r"(^|[\s\-_(\[])(hd|fhd|uhd|4k|1080p)($|[\s\-_)\]])", re.IGNORECASE)

_LANG_KEYWORDS: List[tuple[str, tuple[str, ...]]] = [
    ("Tamil", ("tamil", "sun tv", "vijay", "kalaignar", "polimer", "puthiya", "thanthi", "jaya ", "raj tv", "makkal", "adithya")),
    ("Telugu", ("telugu", "gemini", "etv ", "maa ", "sakshi", "tv9 telugu", "ntv", "abn", "v6 ", "hmtv", "t news")),
    ("Malayalam", ("malayalam", "asianet", "mazhavil", "manorama", "surya ", "kairali", "amrita", "flowers", "mathrubhumi", "24 news", "reporter")),
    ("Kannada", ("kannada", "udaya", "suvarna", "public tv", "tv9 kannada", "kasturi", "colors kannada", "zee kannada")),
    ("Bengali", ("bengali", "bangla", "jalsha", "ananda", "aakash", "rupashi", "zee bangla", "colors bangla", "sangeet bangla")),
    ("Marathi", ("marathi", "pravah", "abp majha", "lokshahi", "saam", "zee marathi", "colors marathi", "fakt marathi")),
    ("Gujarati", ("gujarati", "sandesh", "vtv ", "gstv", "abp asmita", "colors gujarati", "zee 24 kalak")),
    ("Punjabi", ("punjabi", "ptc ", "mh1", "chardikla", "pitaara", "zee punjabi")),
    ("Odia", ("odia", "oriya", "tarang", "sarthak", "kanak", "otv", "kalinga", "prameya", "argus")),
    ("Bhojpuri", ("bhojpuri", "b4u bhojpuri", "filamchi", "dabangg", "big ganga", "zee bihar")),
    ("Assamese", ("assamese", "prag ", "dy 365", "protidin", "rang ", "ramdhenu", "jonack")),
    ("Urdu", ("urdu", "gulistan", "kashir", "tehzeeb", "zee salaam")),
    ("Hindi", ("hindi", "aaj tak", "abp news", "zee news", "india tv", "ndtv india", "news18 india", "republic bharat", "dd national", "star plus", "sony sab", "colors", "dangal", "shemaroo", "b4u", "goldmines", "sanskar", "aastha")),
    ("English", ("english", "bbc", "cnn", "cnbc", "bloomberg", "al jazeera", "wion", "ndtv 24x7", "times now", "republic tv", "mirror now", "discovery", "nat geo", "animal planet", "hbo", "mnx", "movies now", "star movies", "sony pix", "espn", "euronews", "france 24", "dw ")),
]


def normalize_key(name: str) -> str:
    return _NON_ALNUM.sub(" ", name.lower()).strip()


def is_hd_name(name: str) -> bool:
    return bool(_HD_PATTERN.search(name))


def normalize_category(raw: str) -> str:
    s = raw.strip().lower()
    if not s or s in ("undefined", "unknown", "general", "misc"):
        return "Others"
    if "business" in s:
        return "Business"
    if "news" in s or "legislative" in s:
        return "News"
    if "sport" in s or "cricket" in s or "adventure" in s:
        return "Sports"
    if "movie" in s or "cinema" in s or "film" in s or "horror" in s:
        return "Movies"
    if "music" in s:
        return "Music"
    if "kid" in s or "cartoon" in s or "anime" in s or "children" in s:
        return "Kids"
    if "devotion" in s or "spiritual" in s or "religious" in s:
        return "Devotional"
    if "infotainment" in s or "documentary" in s or "science" in s or "nature" in s:
        return "Infotainment"
    if "comedy" in s:
        return "Comedy"
    if "lifestyle" in s or "travel" in s or "food" in s or "culture" in s:
        return "Lifestyle"
    if "educat" in s or "instruction" in s:
        return "Educational"
    if "shop" in s:
        return "Shopping"
    if "entertain" in s or "drama" in s or "classic" in s or "family" in s or "reality" in s or "tv show" in s or "variety" in s:
        return "Entertainment"
    return raw.strip().title()


def find_channel_rules_file() -> Path | None:
    here = Path(__file__).resolve()
    candidates = [
        here.parent / "data" / "channel_rules.json",
        Path("/usr/share/livetv-linux/channel_rules.json"),
        here.parents[2] / "app" / "src" / "main" / "assets" / "channel_rules.json",
    ]
    for path in candidates:
        if path.exists():
            return path
    return None


class LanguageClassifier:
    def __init__(self, rules: Dict[str, List[str]] | None = None) -> None:
        self._rules: Dict[str, List[str]] = {}
        if rules is not None:
            for k, v in rules.items():
                self._rules[normalize_key(k)] = list(v)
        else:
            rules_file = find_channel_rules_file()
            if rules_file is not None:
                try:
                    raw = json.loads(rules_file.read_text(encoding="utf-8"))
                    if isinstance(raw, dict):
                        for k, v in raw.items():
                            if isinstance(v, list):
                                self._rules[normalize_key(k)] = [str(x) for x in v if x]
                except Exception:
                    pass

    def classify(self, name: str, category: str = "", hint_language: str = "") -> List[str]:
        norm = normalize_key(name)
        if norm in self._rules:
            return list(self._rules[norm])
        stripped = re.sub(r"\b(hd|fhd|uhd|sd|4k)\b", "", norm).strip()
        stripped = re.sub(r"\s+", " ", stripped)
        if stripped in self._rules:
            return list(self._rules[stripped])

        if hint_language:
            cleaned = hint_language.strip().title()
            if cleaned and cleaned not in ("Unknown", "Undefined", "All"):
                return [cleaned]

        hay = f" {name.lower()} {category.lower()} "
        for lang, keywords in _LANG_KEYWORDS:
            if any(kw in hay for kw in keywords):
                return [lang]
        return ["Others"]
