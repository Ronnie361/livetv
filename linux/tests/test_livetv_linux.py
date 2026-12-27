"""Unit tests for the LiveTV Linux port backend."""

from __future__ import annotations

import base64
import json
import tempfile
import unittest
from pathlib import Path

from livetv_linux.classifier import LanguageClassifier, normalize_category, normalize_key
from livetv_linux.models import Channel, PlaylistConfig, StreamStats
from livetv_linux.repository import build_all_languages_with_counts, build_categories, filter_channels
from livetv_linux.settings import SettingsStore, format_language_label
from livetv_linux.sources import decode_cnc_payload, normalize_manifest_url, parse_m3u, parse_samsung_json


class LiveTvLinuxTests(unittest.TestCase):
    def setUp(self) -> None:
        self.classifier = LanguageClassifier(
            {
                "star plus": ["Hindi"],
                "sun tv": ["Tamil"],
                "discovery channel": ["Hindi", "English", "Tamil"],
            }
        )

    def test_m3u_parsing_with_headers_and_clearkey(self) -> None:
        m3u = """#EXTM3U
#EXTINF:-1 tvg-logo="https://img/sun.png" group-title="Entertainment" tvg-language="Tamil",Sun TV HD
#EXTVLCOPT:http-user-agent=CustomUA/1.0
#EXTVLCOPT:http-referrer=https://example.com/
#KODIPROP:inputstream.adaptive.license_key=00112233:44556677
https://cdn.example/sun.mpd|Origin=https://example.com
"""
        channels = parse_m3u(m3u, "Custom", self.classifier, start_number=500)
        self.assertEqual(len(channels), 1)
        ch = channels[0]
        self.assertEqual(ch.number, 500)
        self.assertEqual(ch.name, "Sun TV HD")
        self.assertTrue(ch.is_hd)
        self.assertEqual(ch.category, "Entertainment")
        self.assertEqual(ch.languages, ["Tamil"])
        spec = ch.primary_stream()
        assert spec is not None
        self.assertEqual(spec.url, "https://cdn.example/sun.mpd")
        self.assertEqual(spec.user_agent, "CustomUA/1.0")
        self.assertEqual(spec.referer, "https://example.com/")
        self.assertEqual(spec.origin, "https://example.com")
        self.assertEqual(spec.clearkey_kid, "00112233")
        self.assertEqual(spec.clearkey_key, "44556677")

    def test_samsung_json_parsing(self) -> None:
        payload = {
            "slug": "stvp-{id}",
            "regions": {
                "in": {
                    "channels": {
                        "IN1001": {
                            "name": "Aaj Tak",
                            "group": "Hindi News",
                            "chno": 173,
                            "logo": "https://img/aajtak.png",
                        }
                    }
                }
            },
        }
        channels = parse_samsung_json(json.dumps(payload).encode("utf-8"), "in", self.classifier)
        self.assertEqual(len(channels), 1)
        self.assertEqual(channels[0].name, "Aaj Tak")
        self.assertEqual(channels[0].number, 173)
        self.assertEqual(channels[0].category, "News")
        self.assertEqual(channels[0].languages, ["Hindi"])
        self.assertEqual(channels[0].primary_stream().url, "https://jmp2.uk/stvp-IN1001")

    def test_language_sorting_preferred_pinning_and_regional_picker(self) -> None:
        def ch(num: int, name: str, langs: list[str], cat: str = "Entertainment") -> Channel:
            return Channel(
                number=num,
                name=name,
                normalized_name=normalize_key(name),
                category=cat,
                languages=langs,
            )

        channels = [
            ch(1, "Mystery TV", ["Others"]),
            ch(2, "Star Plus", ["Hindi"]),
            ch(3, "Zee Bangla", ["Bengali"]),
            ch(4, "Sun TV", ["Tamil"]),
            ch(5, "Discovery", ["Hindi", "English", "Tamil"]),
            ch(6, "BBC", ["English"], cat="News"),
        ]

        sorted_all = filter_channels(
            channels,
            mode="all",
            sort_by_language=True,
            preferred_languages=["Tamil", "English"],
        )
        self.assertEqual(
            [c.name for c in sorted_all],
            ["Sun TV", "Discovery", "BBC", "Zee Bangla", "Star Plus", "Mystery TV"],
        )

        # Regional language filter
        tamil = filter_channels(channels, mode="lang", arg="Tamil")
        self.assertEqual([c.name for c in tamil], ["Sun TV", "Discovery"])

        # RecentlyViewed keeps recency order even when sort_by_language=True
        recent = filter_channels(
            channels,
            mode="recent",
            recent_names=[normalize_key("Mystery TV"), normalize_key("Sun TV")],
            sort_by_language=True,
            preferred_languages=["Tamil"],
        )
        self.assertEqual([c.name for c in recent], ["Mystery TV", "Sun TV"])

        # Regional language picker counts & pinning
        counts = build_all_languages_with_counts(channels, set(), preferred_languages=["Bengali", "Tamil"])
        self.assertEqual(counts[0], ("Bengali", 1))
        self.assertEqual(counts[1], ("Tamil", 2))
        self.assertEqual(counts[-1], ("Others", 1))
        self.assertEqual(format_language_label("Tamil"), "Tamil · தமிழ்")
        self.assertEqual(build_categories(channels, set()), ["Entertainment", "News"])
        self.assertEqual(normalize_category("Hindi News"), "News")

    def test_stream_stats_formatting(self) -> None:
        stats = StreamStats(
            channel_name="Sun TV HD",
            provider="SamsungTV+",
            stream_type="HLS",
            width=1920,
            height=1080,
            fps=50.0,
            video_bitrate_bps=4_500_000,
            video_codec="H264",
            hwdec="vaapi",
            audio_bitrate_bps=128_000,
            audio_codec="AAC",
            audio_channels=2,
            audio_sample_rate_hz=48_000,
            audio_language="ta",
            cache_duration_s=12.3,
            dropped_frames=1,
            state="Playing",
        )
        lines = stats.format_summary_lines()
        self.assertEqual(lines[0], "Source: SamsungTV+ · HLS  [Playing]")
        self.assertEqual(lines[1], "Video:  1920×1080 @ 50 fps (H264, vaapi)")
        self.assertEqual(lines[2], "Bitrate: 4.50 Mbps")
        self.assertEqual(lines[3], "Audio:  128 kbps · AAC · 2ch · 48 kHz · ta")
        self.assertEqual(lines[4], "Buffer: 12.3s  |  Dropped: 1")

    def test_settings_store_roundtrip(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "settings.json"
            store = SettingsStore(path)
            store.settings.preferred_languages = ["Tamil", "Hindi"]
            store.settings.custom_playlists = [PlaylistConfig("1", "Test", "https://example.com/a.m3u", True)]
            store.settings.toggle_favourite("sun tv")
            store.settings.record_recent("sun tv")
            store.save()

            reloaded = SettingsStore(path).settings
            self.assertEqual(reloaded.preferred_languages, ["Tamil", "Hindi"])
            self.assertEqual(len(reloaded.custom_playlists), 1)
            self.assertIn("sun tv", reloaded.favourites)
            self.assertEqual(reloaded.last_channel, "sun tv")

    def test_cnc_manifest_url_and_payload_decoding(self) -> None:
        self.assertEqual(
            normalize_manifest_url("stremio://addon.example.org/u/tok"),
            "https://addon.example.org/u/tok/manifest.json",
        )
        self.assertEqual(
            normalize_manifest_url("https://addon.example.org/u/tok/manifest.json"),
            "https://addon.example.org/u/tok/manifest.json",
        )
        raw_payload = 'JioTvPlus::[{"url":"https://cdn.example/star.mpd","nation":"Entertainment","userAgent":"UA","drmKeys":{"00112233":"44556677"}}]'
        raw_id = "cnc:" + base64.urlsafe_b64encode(raw_payload.encode("utf-8")).decode("ascii").rstrip("=")
        decoded = decode_cnc_payload(raw_id)
        assert decoded is not None
        provider, specs, nation = decoded
        self.assertEqual(provider, "JioTvPlus")
        self.assertEqual(nation, "Entertainment")
        self.assertEqual(len(specs), 1)
        self.assertEqual(specs[0].url, "https://cdn.example/star.mpd")
        self.assertEqual(specs[0].clearkey_kid, "00112233")
        self.assertEqual(specs[0].clearkey_key, "44556677")


if __name__ == "__main__":
    unittest.main()
