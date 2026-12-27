"""Core data models for LiveTV Linux."""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Dict, List


@dataclass
class StreamSpec:
    url: str
    title: str = ""
    user_agent: str = ""
    referer: str = ""
    origin: str = ""
    cookie: str = ""
    headers: Dict[str, str] = field(default_factory=dict)
    clearkey_kid: str = ""
    clearkey_key: str = ""


@dataclass
class StreamSource:
    provider: str
    streams: List[StreamSpec] = field(default_factory=list)


@dataclass
class Channel:
    number: int
    name: str
    normalized_name: str
    category: str
    languages: List[str]
    is_hd: bool = False
    poster: str = ""
    sources: List[StreamSource] = field(default_factory=list)

    def primary_stream(self) -> StreamSpec | None:
        for src in self.sources:
            for spec in src.streams:
                if spec.url:
                    return spec
        return None

    def primary_provider(self) -> str:
        for src in self.sources:
            if src.provider:
                return src.provider
        return ""


@dataclass
class PlaylistConfig:
    id: str
    name: str
    url: str
    enabled: bool = True


@dataclass
class StreamStats:
    channel_name: str = ""
    provider: str = ""
    stream_type: str = ""
    width: int = 0
    height: int = 0
    fps: float = 0.0
    video_bitrate_bps: int = 0
    video_codec: str = ""
    hwdec: str = ""
    audio_bitrate_bps: int = 0
    audio_codec: str = ""
    audio_channels: int = 0
    audio_sample_rate_hz: int = 0
    audio_language: str = ""
    cache_duration_s: float = 0.0
    dropped_frames: int = 0
    state: str = "Idle"

    @staticmethod
    def format_bitrate(bps: int | float) -> str:
        if bps <= 0:
            return "—"
        if bps >= 1_000_000:
            return f"{bps / 1_000_000:.2f} Mbps"
        if bps >= 1_000:
            return f"{int(bps // 1_000)} kbps"
        return f"{int(bps)} bps"

    @staticmethod
    def format_fps(fps: float) -> str:
        if fps <= 0:
            return ""
        rounded = round(fps, 1)
        return f"{int(rounded)}" if rounded == int(rounded) else f"{rounded:.1f}"

    def format_summary_lines(self) -> List[str]:
        res = f"{self.width}×{self.height}" if self.width > 0 and self.height > 0 else (f"{self.height}p" if self.height > 0 else "—")
        fps_txt = f" @ {self.format_fps(self.fps)} fps" if self.fps > 0 else ""
        vcodec_parts = [p for p in (self.video_codec, self.hwdec) if p]
        vcodec_txt = f" ({', '.join(vcodec_parts)})" if vcodec_parts else ""

        audio_parts: List[str] = []
        if self.audio_bitrate_bps > 0:
            audio_parts.append(self.format_bitrate(self.audio_bitrate_bps))
        if self.audio_codec:
            audio_parts.append(self.audio_codec)
        if self.audio_channels > 0:
            audio_parts.append(f"{self.audio_channels}ch")
        if self.audio_sample_rate_hz > 0:
            audio_parts.append(f"{self.audio_sample_rate_hz // 1000} kHz")
        if self.audio_language:
            audio_parts.append(self.audio_language)
        audio_txt = " · ".join(audio_parts) if audio_parts else "—"

        src_txt = " · ".join(p for p in (self.provider, self.stream_type) if p) or "—"
        buf_txt = f"{max(0.0, self.cache_duration_s):.1f}s"

        return [
            f"Source: {src_txt}  [{self.state}]",
            f"Video:  {res}{fps_txt}{vcodec_txt}",
            f"Bitrate: {self.format_bitrate(self.video_bitrate_bps)}",
            f"Audio:  {audio_txt}",
            f"Buffer: {buf_txt}  |  Dropped: {self.dropped_frames}",
        ]
