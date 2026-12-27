"""Channel filtering, regional language counts, and preferred-language sorting."""

from __future__ import annotations

from collections import OrderedDict
from typing import Dict, List, Set, Tuple

from .models import Channel

PREFERRED_CATEGORY_ORDER = [
    "Entertainment",
    "News",
    "Movies",
    "Sports",
    "Music",
    "Kids",
    "Infotainment",
    "Lifestyle",
    "Devotional",
    "Business",
    "Educational",
    "Comedy",
    "Shopping",
]


def has_visible_language(channel: Channel, excluded_languages: Set[str]) -> bool:
    return any(lang not in excluded_languages for lang in channel.languages)


def _preferred_rank(preferred_languages: List[str]) -> Dict[str, int]:
    rank: Dict[str, int] = {}
    for lang in preferred_languages:
        key = lang.strip().lower()
        if key and key not in rank:
            rank[key] = len(rank)
    return rank


def primary_sort_language(
    channel: Channel,
    excluded_languages: Set[str],
    preferred_rank: Dict[str, int],
) -> str:
    visible = [l for l in channel.languages if l not in excluded_languages] or list(channel.languages)
    if not visible:
        return "Others"
    if preferred_rank:
        best_lang = None
        best_rank = 10**9
        for lang in visible:
            r = preferred_rank.get(lang.lower(), 10**9)
            if r < best_rank:
                best_rank = r
                best_lang = lang
        if best_lang is not None:
            return best_lang
    non_others = [l for l in visible if l.lower() != "others"]
    if non_others:
        return min(non_others, key=str.lower)
    return "Others"


def sort_channels_by_language(
    channels: List[Channel],
    excluded_languages: Set[str],
    preferred_languages: List[str],
) -> List[Channel]:
    pref_rank = _preferred_rank(preferred_languages)

    def sort_key(ch: Channel) -> Tuple[int, bool, str]:
        lang = primary_sort_language(ch, excluded_languages, pref_rank)
        return (
            pref_rank.get(lang.lower(), 10**9),
            not lang or lang.lower() == "others",
            lang.lower(),
        )

    return sorted(channels, key=sort_key)


def build_categories(channels: List[Channel], excluded_languages: Set[str]) -> List[str]:
    available: Set[str] = set()
    for ch in channels:
        if has_visible_language(ch, excluded_languages):
            available.add(ch.category)
    ordered: List[str] = []
    for pref in PREFERRED_CATEGORY_ORDER:
        if pref in available:
            ordered.append(pref)
            available.remove(pref)
    others = "Others" in available
    available.discard("Others")
    ordered.extend(sorted(available))
    if others:
        ordered.append("Others")
    return ordered


def build_all_languages_with_counts(
    channels: List[Channel],
    excluded_languages: Set[str],
    preferred_languages: List[str] | None = None,
) -> List[Tuple[str, int]]:
    counts: Dict[str, int] = OrderedDict()
    for ch in channels:
        for lang in ch.languages:
            if lang not in excluded_languages:
                counts[lang] = counts.get(lang, 0) + 1
    pref_rank = _preferred_rank(preferred_languages or [])

    def sort_key(item: Tuple[str, int]) -> Tuple[int, bool, int, int, str]:
        lang, count = item
        default_tier = 0 if lang == "Hindi" else (1 if lang == "English" else 2)
        return (
            pref_rank.get(lang.lower(), 10**9),
            lang == "Others",
            default_tier,
            -count,
            lang.lower(),
        )

    return sorted(counts.items(), key=sort_key)


def filter_channels(
    channels: List[Channel],
    mode: str,
    arg: str = "",
    excluded_languages: Set[str] | None = None,
    favourites: Set[str] | None = None,
    recent_names: List[str] | None = None,
    sort_by_language: bool = False,
    preferred_languages: List[str] | None = None,
) -> List[Channel]:
    excluded = excluded_languages or set()
    favs = favourites or set()
    recents = recent_names or []
    preferred = preferred_languages or []

    if mode == "all":
        filtered = [c for c in channels if has_visible_language(c, excluded)]
    elif mode == "hd":
        filtered = [c for c in channels if c.is_hd and has_visible_language(c, excluded)]
    elif mode == "fav":
        filtered = [c for c in channels if c.normalized_name in favs and has_visible_language(c, excluded)]
    elif mode == "recent":
        by_key = {c.normalized_name: c for c in channels}
        return [by_key[k] for k in recents if k in by_key and has_visible_language(by_key[k], excluded)]
    elif mode == "lang":
        if not arg or arg.lower() == "all":
            filtered = [c for c in channels if has_visible_language(c, excluded)]
        else:
            filtered = [
                c
                for c in channels
                if arg not in excluded and any(l.lower() == arg.lower() for l in c.languages)
            ]
    elif mode == "cat":
        filtered = [
            c
            for c in channels
            if c.category.lower() == arg.lower() and has_visible_language(c, excluded)
        ]
    elif mode == "search":
        q = arg.strip().lower()
        filtered = [c for c in channels if q and q in c.name.lower() and has_visible_language(c, excluded)]
    else:
        filtered = [c for c in channels if has_visible_language(c, excluded)]

    if sort_by_language and len(filtered) > 1:
        return sort_channels_by_language(filtered, excluded, preferred)
    return filtered
