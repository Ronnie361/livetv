"""Native libmpv OpenGL video widget for PyQt6 (works natively on Wayland & X11).

Uses libmpv.so.2 from Arch/CachyOS's official `mpv` package via ctypes so no AUR
`python-mpv` dependency is required.
"""

from __future__ import annotations

import ctypes
import ctypes.util
import json
import locale
from typing import Any, Callable, List, Tuple

from PyQt6.QtCore import Qt, pyqtSignal
from PyQt6.QtGui import QOpenGLContext
from PyQt6.QtOpenGLWidgets import QOpenGLWidget

from .models import Channel, StreamSpec, StreamStats

# libmpv constants
_MPV_FORMAT_STRING = 1
_MPV_FORMAT_FLAG = 3
_MPV_FORMAT_INT64 = 4
_MPV_FORMAT_DOUBLE = 5

_MPV_RENDER_PARAM_API_TYPE = 1
_MPV_RENDER_PARAM_OPENGL_INIT_PARAMS = 2
_MPV_RENDER_PARAM_OPENGL_FBO = 3
_MPV_RENDER_PARAM_FLIP_Y = 4


class _MpvRenderParam(ctypes.Structure):
    _fields_ = [("type", ctypes.c_int), ("data", ctypes.c_void_p)]


_GET_PROC_ADDR_CB = ctypes.CFUNCTYPE(ctypes.c_void_p, ctypes.c_void_p, ctypes.c_char_p)
_UPDATE_CB = ctypes.CFUNCTYPE(None, ctypes.c_void_p)


class _MpvOpenglInitParams(ctypes.Structure):
    _fields_ = [
        ("get_proc_address", _GET_PROC_ADDR_CB),
        ("get_proc_address_ctx", ctypes.c_void_p),
    ]


class _MpvOpenglFbo(ctypes.Structure):
    _fields_ = [
        ("fbo", ctypes.c_int),
        ("w", ctypes.c_int),
        ("h", ctypes.c_int),
        ("internal_format", ctypes.c_int),
    ]


def _load_libmpv() -> ctypes.CDLL:
    for name in ("libmpv.so.2", "libmpv.so.1", ctypes.util.find_library("mpv") or "libmpv.so"):
        try:
            lib = ctypes.CDLL(name)
            break
        except OSError:
            continue
    else:
        raise RuntimeError("libmpv not found. Install mpv (`sudo pacman -S mpv`).")

    lib.mpv_create.restype = ctypes.c_void_p
    lib.mpv_initialize.argtypes = [ctypes.c_void_p]
    lib.mpv_initialize.restype = ctypes.c_int
    lib.mpv_terminate_destroy.argtypes = [ctypes.c_void_p]
    lib.mpv_set_option_string.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_char_p]
    lib.mpv_set_option_string.restype = ctypes.c_int
    lib.mpv_set_property_string.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_char_p]
    lib.mpv_set_property_string.restype = ctypes.c_int
    lib.mpv_command.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_char_p)]
    lib.mpv_command.restype = ctypes.c_int
    lib.mpv_get_property.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_int, ctypes.c_void_p]
    lib.mpv_get_property.restype = ctypes.c_int
    lib.mpv_get_property_string.argtypes = [ctypes.c_void_p, ctypes.c_char_p]
    lib.mpv_get_property_string.restype = ctypes.c_void_p
    lib.mpv_free.argtypes = [ctypes.c_void_p]

    lib.mpv_render_context_create.argtypes = [
        ctypes.POINTER(ctypes.c_void_p),
        ctypes.c_void_p,
        ctypes.POINTER(_MpvRenderParam),
    ]
    lib.mpv_render_context_create.restype = ctypes.c_int
    lib.mpv_render_context_set_update_callback.argtypes = [
        ctypes.c_void_p,
        _UPDATE_CB,
        ctypes.c_void_p,
    ]
    lib.mpv_render_context_render.argtypes = [ctypes.c_void_p, ctypes.POINTER(_MpvRenderParam)]
    lib.mpv_render_context_render.restype = ctypes.c_int
    lib.mpv_render_context_free.argtypes = [ctypes.c_void_p]
    return lib


class MpvVideoWidget(QOpenGLWidget):
    """Hardware-accelerated libmpv OpenGL video widget for PyQt6."""

    frame_ready = pyqtSignal()
    double_clicked = pyqtSignal()

    def __init__(self, parent=None, hwdec: str = "auto-safe", volume: int = 100) -> None:
        super().__init__(parent)
        self.setAttribute(Qt.WidgetAttribute.WA_OpaquePaintEvent)
        self.setMouseTracking(True)

        # libmpv requires C numeric locale
        locale.setlocale(locale.LC_NUMERIC, "C")

        self._lib = _load_libmpv()
        self._mpv = self._lib.mpv_create()
        if not self._mpv:
            raise RuntimeError("Failed to create libmpv instance")

        self._render_ctx = ctypes.c_void_p()
        self._current_channel: Channel | None = None
        self._current_spec: StreamSpec | None = None
        self._proc_addr_cb = None
        self._update_cb = None

        self._set_opt("vo", "libmpv")
        self._set_opt("hwdec", hwdec or "auto-safe")
        self._set_opt("keep-open", "no")
        self._set_opt("cache", "yes")
        self._set_opt("demuxer-max-bytes", "64MiB")
        self._set_opt("demuxer-readahead-secs", "20")
        self._set_opt("volume", str(max(0, min(130, volume))))
        self._set_opt("ytdl", "no")

        if self._lib.mpv_initialize(self._mpv) < 0:
            raise RuntimeError("Failed to initialize libmpv")

        self.frame_ready.connect(self.update, Qt.ConnectionType.QueuedConnection)

    def _set_opt(self, key: str, value: str) -> None:
        self._lib.mpv_set_option_string(self._mpv, key.encode("utf-8"), value.encode("utf-8"))

    def set_prop(self, key: str, value: str) -> None:
        if self._mpv:
            self._lib.mpv_set_property_string(self._mpv, key.encode("utf-8"), value.encode("utf-8"))

    def command(self, *args: str) -> int:
        if not self._mpv:
            return -1
        c_args = (ctypes.c_char_p * (len(args) + 1))(*[a.encode("utf-8") for a in args], None)
        return self._lib.mpv_command(self._mpv, c_args)

    def get_prop_str(self, key: str) -> str:
        if not self._mpv:
            return ""
        ptr = self._lib.mpv_get_property_string(self._mpv, key.encode("utf-8"))
        if not ptr:
            return ""
        try:
            return ctypes.string_at(ptr).decode("utf-8", errors="ignore")
        finally:
            self._lib.mpv_free(ptr)

    def get_prop_int(self, key: str, default: int = 0) -> int:
        if not self._mpv:
            return default
        val = ctypes.c_int64()
        if self._lib.mpv_get_property(self._mpv, key.encode("utf-8"), _MPV_FORMAT_INT64, ctypes.byref(val)) >= 0:
            return int(val.value)
        return default

    def get_prop_double(self, key: str, default: float = 0.0) -> float:
        if not self._mpv:
            return default
        val = ctypes.c_double()
        if self._lib.mpv_get_property(self._mpv, key.encode("utf-8"), _MPV_FORMAT_DOUBLE, ctypes.byref(val)) >= 0:
            return float(val.value)
        return default

    def get_prop_flag(self, key: str, default: bool = False) -> bool:
        if not self._mpv:
            return default
        val = ctypes.c_int()
        if self._lib.mpv_get_property(self._mpv, key.encode("utf-8"), _MPV_FORMAT_FLAG, ctypes.byref(val)) >= 0:
            return bool(val.value)
        return default

    def initializeGL(self) -> None:
        ctx = QOpenGLContext.currentContext()
        if ctx is None:
            return

        def _get_proc(_ctx: int, name: bytes) -> int:
            addr = ctx.getProcAddress(name)
            return int(addr) if addr else 0

        self._proc_addr_cb = _GET_PROC_ADDR_CB(_get_proc)
        self._update_cb = _UPDATE_CB(lambda _ctx: self.frame_ready.emit())

        api_type = ctypes.create_string_buffer(b"opengl")
        init_params = _MpvOpenglInitParams(self._proc_addr_cb, None)
        params = (_MpvRenderParam * 3)(
            _MpvRenderParam(_MPV_RENDER_PARAM_API_TYPE, ctypes.cast(api_type, ctypes.c_void_p)),
            _MpvRenderParam(_MPV_RENDER_PARAM_OPENGL_INIT_PARAMS, ctypes.cast(ctypes.byref(init_params), ctypes.c_void_p)),
            _MpvRenderParam(0, None),
        )
        res = self._lib.mpv_render_context_create(ctypes.byref(self._render_ctx), self._mpv, params)
        if res >= 0 and self._render_ctx:
            self._lib.mpv_render_context_set_update_callback(self._render_ctx, self._update_cb, None)

    def paintGL(self) -> None:
        if not self._render_ctx:
            return
        dpr = self.devicePixelRatioF()
        w = max(1, int(self.width() * dpr))
        h = max(1, int(self.height() * dpr))
        fbo = _MpvOpenglFbo(int(self.defaultFramebufferObject()), w, h, 0)
        flip_y = ctypes.c_int(1)
        params = (_MpvRenderParam * 3)(
            _MpvRenderParam(_MPV_RENDER_PARAM_OPENGL_FBO, ctypes.cast(ctypes.byref(fbo), ctypes.c_void_p)),
            _MpvRenderParam(_MPV_RENDER_PARAM_FLIP_Y, ctypes.cast(ctypes.byref(flip_y), ctypes.c_void_p)),
            _MpvRenderParam(0, None),
        )
        self._lib.mpv_render_context_render(self._render_ctx, params)

    def mouseDoubleClickEvent(self, event) -> None:
        self.double_clicked.emit()
        super().mouseDoubleClickEvent(event)

    def play_channel(self, channel: Channel) -> None:
        spec = channel.primary_stream()
        if spec is None:
            return
        self._current_channel = channel
        self._current_spec = spec

        self.set_prop("user-agent", spec.user_agent or "LiveTV/1.4 (Linux)")
        hdrs: List[str] = []
        if spec.referer:
            hdrs.append(f"Referer: {spec.referer}")
        if spec.origin:
            hdrs.append(f"Origin: {spec.origin}")
        if spec.cookie:
            hdrs.append(f"Cookie: {spec.cookie}")
        for k, v in spec.headers.items():
            if k and v:
                hdrs.append(f"{k}: {v}")
        self.set_prop("http-header-fields", ",".join(hdrs))

        if spec.clearkey_key:
            self.set_prop("demuxer-lavf-o", f"decryption_key={spec.clearkey_key}")
        else:
            self.set_prop("demuxer-lavf-o", "")

        self.set_prop("pause", "no")
        self.command("loadfile", spec.url, "replace")

    def toggle_pause(self) -> bool:
        paused = self.get_prop_flag("pause", False)
        self.set_prop("pause", "no" if paused else "yes")
        return not paused

    def set_volume(self, volume: int) -> None:
        self.set_prop("volume", str(max(0, min(130, volume))))

    def set_hwdec(self, mode: str) -> None:
        self.set_prop("hwdec", mode or "auto-safe")

    def get_tracks(self, track_type: str) -> List[Tuple[int, str, bool]]:
        raw = self.get_prop_str("track-list")
        if not raw:
            return []
        try:
            tracks = json.loads(raw)
        except Exception:
            return []
        out: List[Tuple[int, str, bool]] = []
        for t in tracks:
            if t.get("type") != track_type:
                continue
            tid = int(t.get("id", 0))
            selected = bool(t.get("selected", False))
            if track_type == "video":
                w = t.get("demux-w", 0)
                h = t.get("demux-h", 0)
                br = t.get("demux-bitrate", 0)
                label = f"{h}p ({w}×{h})" if h else f"Track {tid}"
                if br:
                    label += f" · {StreamStats.format_bitrate(int(br))}"
            else:
                lang = t.get("lang") or ""
                title = t.get("title") or ""
                codec = t.get("codec") or ""
                parts = [p for p in (title, lang.upper() if lang else "", codec.upper() if codec else "") if p]
                label = " · ".join(parts) or f"Audio {tid}"
            out.append((tid, label, selected))
        return out

    def set_audio_track(self, track_id: int) -> None:
        self.set_prop("aid", "auto" if track_id <= 0 else str(track_id))

    def set_video_track(self, track_id: int) -> None:
        self.set_prop("vid", "auto" if track_id <= 0 else str(track_id))

    def get_stream_stats(self) -> StreamStats:
        url = self._current_spec.url if self._current_spec else ""
        stream_type = (
            "HLS"
            if ".m3u8" in url.lower()
            else ("DASH" if ".mpd" in url.lower() else ("Stream" if url else ""))
        )
        paused = self.get_prop_flag("pause", False)
        buffering = self.get_prop_flag("paused-for-cache", False)
        idle = self.get_prop_flag("core-idle", True)
        state = "Buffering" if buffering else ("Paused" if paused else ("Idle" if idle else "Playing"))

        return StreamStats(
            channel_name=self._current_channel.name if self._current_channel else "",
            provider=self._current_channel.primary_provider() if self._current_channel else "",
            stream_type=stream_type,
            width=self.get_prop_int("video-params/w", 0),
            height=self.get_prop_int("video-params/h", 0),
            fps=self.get_prop_double("estimated-vf-fps", 0.0) or self.get_prop_double("container-fps", 0.0),
            video_bitrate_bps=int(self.get_prop_double("video-bitrate", 0.0)),
            video_codec=self.get_prop_str("video-codec-name").upper(),
            hwdec=self.get_prop_str("hwdec-current"),
            audio_bitrate_bps=int(self.get_prop_double("audio-bitrate", 0.0)),
            audio_codec=self.get_prop_str("audio-codec-name").upper(),
            audio_channels=self.get_prop_int("audio-params/channel-count", 0),
            audio_sample_rate_hz=self.get_prop_int("audio-params/samplerate", 0),
            audio_language=self.get_prop_str("current-tracks/audio/lang"),
            cache_duration_s=self.get_prop_double("demuxer-cache-duration", 0.0),
            dropped_frames=self.get_prop_int("frame-drop-count", 0),
            state=state,
        )

    def shutdown(self) -> None:
        if self._render_ctx:
            self.makeCurrent()
            self._lib.mpv_render_context_free(self._render_ctx)
            self._render_ctx = ctypes.c_void_p()
            self.doneCurrent()
        if self._mpv:
            self._lib.mpv_terminate_destroy(self._mpv)
            self._mpv = None
