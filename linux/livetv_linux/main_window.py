"""Main PyQt6 desktop window for LiveTV Linux (CachyOS / Arch Linux)."""

from __future__ import annotations

import threading
import uuid
from typing import List

from PyQt6.QtCore import Qt, QTimer, pyqtSignal
from PyQt6.QtGui import QKeySequence, QShortcut
from PyQt6.QtWidgets import (
    QCheckBox,
    QComboBox,
    QDialog,
    QDialogButtonBox,
    QFormLayout,
    QFrame,
    QHBoxLayout,
    QInputDialog,
    QLabel,
    QLineEdit,
    QListWidget,
    QListWidgetItem,
    QMainWindow,
    QMenu,
    QMessageBox,
    QPushButton,
    QSlider,
    QSplitter,
    QTabWidget,
    QVBoxLayout,
    QWidget,
)

from .classifier import LanguageClassifier
from .models import Channel, PlaylistConfig
from .mpv_player import MpvVideoWidget
from .repository import build_all_languages_with_counts, build_categories, filter_channels
from .settings import STANDARD_LANGUAGES, SettingsStore, format_language_label
from .sources import load_all_channels, normalize_manifest_url

DARK_STYLE = """
QMainWindow, QDialog { background-color: #0b0e14; color: #f2f5f8; }
QWidget { color: #f2f5f8; font-family: 'Noto Sans', 'Inter', sans-serif; font-size: 13px; }
QFrame#sidebar, QFrame#channelPane { background-color: #111622; border-right: 1px solid #1e2638; }
QFrame#controlBar { background-color: #101520; border-top: 1px solid #1e2638; }
QLineEdit {
    background-color: #182032; color: #ffffff; border: 1px solid #2b3854;
    border-radius: 8px; padding: 7px 10px;
}
QLineEdit:focus { border: 1px solid #0a84ff; }
QListWidget {
    background-color: transparent; border: none; outline: none;
}
QListWidget::item {
    padding: 8px 10px; border-radius: 7px; margin: 1px 4px;
}
QListWidget::item:selected {
    background-color: #0a84ff; color: #ffffff;
}
QListWidget::item:hover:!selected {
    background-color: #1b2438;
}
QPushButton {
    background-color: #1a2336; color: #f2f5f8; border: 1px solid #29354d;
    border-radius: 7px; padding: 6px 12px;
}
QPushButton:hover { background-color: #24314a; }
QPushButton:checked { background-color: #0a84ff; border-color: #0a84ff; color: #ffffff; }
QComboBox {
    background-color: #182032; border: 1px solid #2b3854; border-radius: 6px; padding: 5px 8px;
}
QTabWidget::pane { border: 1px solid #1e2638; background: #111622; }
QTabBar::tab {
    background: #161d2d; padding: 8px 14px; border-top-left-radius: 6px; border-top-right-radius: 6px;
}
QTabBar::tab:selected { background: #0a84ff; color: #ffffff; }
"""


class SettingsDialog(QDialog):
    def __init__(self, store: SettingsStore, discovered_languages: List[str], parent=None) -> None:
        super().__init__(parent)
        self.setWindowTitle("LiveTV Settings")
        self.resize(600, 560)
        self.store = store
        self.sources_changed = False
        s = store.settings

        root = QVBoxLayout(self)
        tabs = QTabWidget()
        root.addWidget(tabs)

        # --- Tab 1: Sources ---
        src_tab = QWidget()
        src_form = QFormLayout(src_tab)

        self.chk_cnc = QCheckBox("Enable CNCVerse / Stremio Manifest Addon")
        self.chk_cnc.setChecked(s.cncverse_enabled)
        src_form.addRow(self.chk_cnc)

        self.manifest_list = QListWidget()
        self.manifest_list.setMaximumHeight(90)
        for u in s.manifest_urls:
            self.manifest_list.addItem(QListWidgetItem(u))
        src_form.addRow(self.manifest_list)

        mf_btns = QHBoxLayout()
        btn_add_mf = QPushButton("Add Manifest URL")
        btn_del_mf = QPushButton("Remove Manifest")
        btn_add_mf.clicked.connect(self._add_manifest)
        btn_del_mf.clicked.connect(self._remove_manifest)
        mf_btns.addWidget(btn_add_mf)
        mf_btns.addWidget(btn_del_mf)
        src_form.addRow(mf_btns)

        self.chk_samsung = QCheckBox("Enable Samsung TV+ (i.mjh.nz)")
        self.chk_samsung.setChecked(s.samsung_enabled)
        self.cmb_samsung_region = QComboBox()
        self.cmb_samsung_region.addItems(["in", "us", "gb", "ca", "de", "fr", "es", "it", "kr", "all"])
        self.cmb_samsung_region.setCurrentText(s.samsung_region)
        src_form.addRow(self.chk_samsung, self.cmb_samsung_region)

        self.chk_iptv = QCheckBox("Enable Public IPTV (iptv-org)")
        self.chk_iptv.setChecked(s.public_iptv_enabled)
        self.cmb_iptv_region = QComboBox()
        self.cmb_iptv_region.addItems(["in", "us", "gb", "ca", "au", "all"])
        self.cmb_iptv_region.setCurrentText(s.public_iptv_region)
        src_form.addRow(self.chk_iptv, self.cmb_iptv_region)

        self.chk_xiaomi = QCheckBox("Enable Xiaomi TV+")
        self.chk_xiaomi.setChecked(s.xiaomi_enabled)
        src_form.addRow(self.chk_xiaomi)

        self.chk_tcl = QCheckBox("Enable TCL Channel")
        self.chk_tcl.setChecked(s.tcl_enabled)
        src_form.addRow(self.chk_tcl)

        self.chk_zee = QCheckBox("Enable Zee / Sony Community M3U")
        self.chk_zee.setChecked(s.zee_repo_enabled)
        src_form.addRow(self.chk_zee)

        # Custom M3U playlists
        src_form.addRow(QLabel("Custom M3U/M3U8 Playlists:"))
        self.playlist_list = QListWidget()
        self.playlist_list.setMaximumHeight(90)
        for pl in s.custom_playlists:
            item = QListWidgetItem(f"{pl.name} — {pl.url}")
            item.setData(Qt.ItemDataRole.UserRole, pl)
            self.playlist_list.addItem(item)
        src_form.addRow(self.playlist_list)

        pl_btns = QHBoxLayout()
        btn_add_pl = QPushButton("Add Playlist URL")
        btn_del_pl = QPushButton("Remove Selected")
        btn_add_pl.clicked.connect(self._add_playlist)
        btn_del_pl.clicked.connect(self._remove_playlist)
        pl_btns.addWidget(btn_add_pl)
        pl_btns.addWidget(btn_del_pl)
        src_form.addRow(pl_btns)
        tabs.addTab(src_tab, "Sources")

        # --- Tab 2: Languages ---
        lang_tab = QWidget()
        lang_layout = QVBoxLayout(lang_tab)
        self.chk_sort_lang = QCheckBox("Sort channels by language (with preferred languages pinned at the top)")
        self.chk_sort_lang.setChecked(s.sort_by_language)
        lang_layout.addWidget(self.chk_sort_lang)

        lang_layout.addWidget(QLabel("Preferred Languages (checked = pinned at top; use Move Up / Down to set order):"))
        self.pref_lang_list = QListWidget()
        all_langs = list(dict.fromkeys(s.preferred_languages + STANDARD_LANGUAGES + discovered_languages))
        for lang in all_langs:
            item = QListWidgetItem(format_language_label(lang))
            item.setData(Qt.ItemDataRole.UserRole, lang)
            item.setFlags(item.flags() | Qt.ItemFlag.ItemIsUserCheckable)
            item.setCheckState(Qt.CheckState.Checked if lang in s.preferred_languages else Qt.CheckState.Unchecked)
            self.pref_lang_list.addItem(item)
        lang_layout.addWidget(self.pref_lang_list)

        order_btns = QHBoxLayout()
        btn_up = QPushButton("Move Up ▲")
        btn_down = QPushButton("Move Down ▼")
        btn_up.clicked.connect(lambda: self._move_pref_lang(-1))
        btn_down.clicked.connect(lambda: self._move_pref_lang(+1))
        order_btns.addWidget(btn_up)
        order_btns.addWidget(btn_down)
        lang_layout.addLayout(order_btns)
        tabs.addTab(lang_tab, "Languages")

        # --- Tab 3: Playback ---
        pb_tab = QWidget()
        pb_form = QFormLayout(pb_tab)
        self.cmb_hwdec = QComboBox()
        self.cmb_hwdec.addItems(["auto-safe", "vaapi", "nvdec", "vulkan", "no"])
        self.cmb_hwdec.setCurrentText(s.hwdec)
        pb_form.addRow("Hardware Decoding (mpv hwdec):", self.cmb_hwdec)
        tabs.addTab(pb_tab, "Playback")

        buttons = QDialogButtonBox(QDialogButtonBox.StandardButton.Save | QDialogButtonBox.StandardButton.Cancel)
        buttons.accepted.connect(self._save_and_accept)
        buttons.rejected.connect(self.reject)
        root.addWidget(buttons)

    def _add_manifest(self) -> None:
        url, ok = QInputDialog.getText(
            self,
            "Add Manifest URL",
            "Stremio / CNCVerse manifest URL (https://.../manifest.json or stremio://...):",
        )
        if not ok or not url.strip():
            return
        norm = normalize_manifest_url(url)
        if norm:
            self.manifest_list.addItem(QListWidgetItem(norm))
            self.chk_cnc.setChecked(True)

    def _remove_manifest(self) -> None:
        row = self.manifest_list.currentRow()
        if row >= 0:
            self.manifest_list.takeItem(row)

    def _add_playlist(self) -> None:
        url, ok = QInputDialog.getText(self, "Add M3U Playlist", "Playlist URL (http/https):")
        if not ok or not url.strip():
            return
        name, ok2 = QInputDialog.getText(self, "Playlist Name", "Display name:", text="My Playlist")
        if not ok2:
            return
        pl = PlaylistConfig(id=uuid.uuid4().hex[:8], name=name.strip() or "Custom", url=url.strip(), enabled=True)
        item = QListWidgetItem(f"{pl.name} — {pl.url}")
        item.setData(Qt.ItemDataRole.UserRole, pl)
        self.playlist_list.addItem(item)

    def _remove_playlist(self) -> None:
        row = self.playlist_list.currentRow()
        if row >= 0:
            self.playlist_list.takeItem(row)

    def _move_pref_lang(self, delta: int) -> None:
        row = self.pref_lang_list.currentRow()
        target = row + delta
        if row < 0 or not (0 <= target < self.pref_lang_list.count()):
            return
        item = self.pref_lang_list.takeItem(row)
        self.pref_lang_list.insertItem(target, item)
        self.pref_lang_list.setCurrentRow(target)

    def _save_and_accept(self) -> None:
        s = self.store.settings
        old_src_state = (
            s.cncverse_enabled,
            list(s.manifest_urls),
            s.samsung_enabled,
            s.samsung_region,
            s.public_iptv_enabled,
            s.public_iptv_region,
            s.xiaomi_enabled,
            s.tcl_enabled,
            s.zee_repo_enabled,
            [(p.url, p.enabled) for p in s.custom_playlists],
        )

        s.cncverse_enabled = self.chk_cnc.isChecked()
        s.manifest_urls = list(
            dict.fromkeys(
                normalize_manifest_url(self.manifest_list.item(i).text())
                for i in range(self.manifest_list.count())
                if self.manifest_list.item(i).text().strip()
            )
        )
        s.samsung_enabled = self.chk_samsung.isChecked()
        s.samsung_region = self.cmb_samsung_region.currentText()
        s.public_iptv_enabled = self.chk_iptv.isChecked()
        s.public_iptv_region = self.cmb_iptv_region.currentText()
        s.xiaomi_enabled = self.chk_xiaomi.isChecked()
        s.tcl_enabled = self.chk_tcl.isChecked()
        s.zee_repo_enabled = self.chk_zee.isChecked()

        playlists: List[PlaylistConfig] = []
        for i in range(self.playlist_list.count()):
            pl = self.playlist_list.item(i).data(Qt.ItemDataRole.UserRole)
            if isinstance(pl, PlaylistConfig):
                playlists.append(pl)
        s.custom_playlists = playlists

        s.sort_by_language = self.chk_sort_lang.isChecked()
        pinned: List[str] = []
        for i in range(self.pref_lang_list.count()):
            it = self.pref_lang_list.item(i)
            if it.checkState() == Qt.CheckState.Checked:
                pinned.append(str(it.data(Qt.ItemDataRole.UserRole)))
        s.preferred_languages = pinned
        s.hwdec = self.cmb_hwdec.currentText()
        self.store.save()

        new_src_state = (
            s.cncverse_enabled,
            list(s.manifest_urls),
            s.samsung_enabled,
            s.samsung_region,
            s.public_iptv_enabled,
            s.public_iptv_region,
            s.xiaomi_enabled,
            s.tcl_enabled,
            s.zee_repo_enabled,
            [(p.url, p.enabled) for p in s.custom_playlists],
        )
        self.sources_changed = old_src_state != new_src_state
        self.accept()


class LiveTvMainWindow(QMainWindow):
    channels_loaded = pyqtSignal(list)

    def __init__(self) -> None:
        super().__init__()
        self.setWindowTitle("LiveTV — CachyOS")
        self.resize(1360, 820)
        self.setStyleSheet(DARK_STYLE)

        self.store = SettingsStore()
        self.classifier = LanguageClassifier()
        self.all_channels: List[Channel] = []
        self.active_channels: List[Channel] = []
        self.current_channel: Channel | None = None
        self.active_mode = self.store.settings.last_mode or "all"
        self.active_arg = self.store.settings.last_arg
        self.showing_language_picker = self.active_mode == "lang"

        self._build_ui()
        self._bind_shortcuts()

        self.channels_loaded.connect(self._on_channels_loaded)
        self.stats_timer = QTimer(self)
        self.stats_timer.setInterval(1000)
        self.stats_timer.timeout.connect(self._refresh_stats_hud)

        if self.store.settings.show_stats_hud:
            self.btn_stats.setChecked(True)
            self._toggle_stats_hud(True)

        self._load_channels_async(force=False)

    def _build_ui(self) -> None:
        central = QWidget()
        self.setCentralWidget(central)
        outer = QVBoxLayout(central)
        outer.setContentsMargins(0, 0, 0, 0)
        outer.setSpacing(0)

        self.splitter = QSplitter(Qt.Orientation.Horizontal)
        outer.addWidget(self.splitter, 1)

        # --- Left Sidebar (TV Guide / Regional Languages) ---
        self.sidebar = QFrame()
        self.sidebar.setObjectName("sidebar")
        self.sidebar.setMinimumWidth(220)
        self.sidebar.setMaximumWidth(300)
        sb_layout = QVBoxLayout(self.sidebar)
        sb_layout.setContentsMargins(10, 12, 10, 10)
        sb_layout.setSpacing(8)

        self.sidebar_header = QLabel("TV Guide")
        self.sidebar_header.setStyleSheet("font-size: 18px; font-weight: bold; padding-left: 4px;")
        sb_layout.addWidget(self.sidebar_header)

        self.search_input = QLineEdit()
        self.search_input.setPlaceholderText("Search channels... (/)")
        self.search_input.textChanged.connect(self._on_search_changed)
        sb_layout.addWidget(self.search_input)

        self.nav_list = QListWidget()
        self.nav_list.itemClicked.connect(self._on_nav_clicked)
        self.nav_list.itemActivated.connect(self._on_nav_clicked)
        sb_layout.addWidget(self.nav_list, 1)

        btn_reload = QPushButton("↻ Reload Feeds")
        btn_reload.clicked.connect(lambda: self._load_channels_async(force=True))
        sb_layout.addWidget(btn_reload)
        self.splitter.addWidget(self.sidebar)

        # --- Middle Channel List ---
        self.channel_pane = QFrame()
        self.channel_pane.setObjectName("channelPane")
        self.channel_pane.setMinimumWidth(260)
        self.channel_pane.setMaximumWidth(380)
        cp_layout = QVBoxLayout(self.channel_pane)
        cp_layout.setContentsMargins(10, 12, 10, 10)
        cp_layout.setSpacing(6)

        self.channel_header = QLabel("Loading channels...")
        self.channel_header.setStyleSheet("font-size: 15px; font-weight: bold; padding-left: 4px;")
        cp_layout.addWidget(self.channel_header)

        self.channel_list = QListWidget()
        self.channel_list.itemClicked.connect(self._on_channel_activated)
        self.channel_list.itemActivated.connect(self._on_channel_activated)
        cp_layout.addWidget(self.channel_list, 1)
        self.splitter.addWidget(self.channel_pane)

        # --- Right Video Area + Floating Stream Stats HUD ---
        self.player_container = QWidget()
        pc_layout = QVBoxLayout(self.player_container)
        pc_layout.setContentsMargins(0, 0, 0, 0)
        pc_layout.setSpacing(0)

        self.player = MpvVideoWidget(
            self.player_container,
            hwdec=self.store.settings.hwdec,
            volume=self.store.settings.volume,
        )
        self.player.double_clicked.connect(self._toggle_fullscreen)
        pc_layout.addWidget(self.player, 1)

        # Floating Stream Stats HUD over video
        self.stats_hud = QLabel(self.player)
        self.stats_hud.setStyleSheet(
            "background-color: rgba(10, 14, 22, 210); color: #f2f5f8; "
            "border: 1px solid rgba(255, 255, 255, 35); border-radius: 10px; "
            "padding: 10px 14px; font-family: monospace; font-size: 12px;"
        )
        self.stats_hud.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents)
        self.stats_hud.move(18, 18)
        self.stats_hud.hide()

        self.splitter.addWidget(self.player_container)
        self.splitter.setSizes([240, 310, 810])

        # --- Bottom Player Controls Bar ---
        self.control_bar = QFrame()
        self.control_bar.setObjectName("controlBar")
        cb = QHBoxLayout(self.control_bar)
        cb.setContentsMargins(12, 8, 12, 8)
        cb.setSpacing(8)

        self.btn_guide = QPushButton("☰ TV Guide")
        self.btn_guide.setCheckable(True)
        self.btn_guide.setChecked(True)
        self.btn_guide.clicked.connect(self._toggle_guide_panes)
        cb.addWidget(self.btn_guide)

        btn_prev = QPushButton("⏮")
        btn_prev.setToolTip("Previous Channel (PageUp)")
        btn_prev.clicked.connect(lambda: self._zap(-1))
        cb.addWidget(btn_prev)

        self.btn_play_pause = QPushButton("⏯")
        self.btn_play_pause.setToolTip("Play / Pause (Space)")
        self.btn_play_pause.clicked.connect(self._toggle_pause)
        cb.addWidget(self.btn_play_pause)

        btn_next = QPushButton("⏭")
        btn_next.setToolTip("Next Channel (PageDown)")
        btn_next.clicked.connect(lambda: self._zap(+1))
        cb.addWidget(btn_next)

        self.now_playing_label = QLabel("Select a channel")
        self.now_playing_label.setStyleSheet("font-weight: bold; padding: 0 10px;")
        cb.addWidget(self.now_playing_label, 1)

        self.btn_fav = QPushButton("☆ Fav")
        self.btn_fav.clicked.connect(self._toggle_favourite)
        cb.addWidget(self.btn_fav)

        self.btn_audio = QPushButton("Audio")
        self.btn_audio.clicked.connect(self._show_audio_menu)
        cb.addWidget(self.btn_audio)

        self.btn_quality = QPushButton("Quality")
        self.btn_quality.clicked.connect(self._show_quality_menu)
        cb.addWidget(self.btn_quality)

        self.btn_stats = QPushButton("📊 Stats")
        self.btn_stats.setCheckable(True)
        self.btn_stats.setToolTip("Toggle Live Stream Stats HUD (I)")
        self.btn_stats.toggled.connect(self._toggle_stats_hud)
        cb.addWidget(self.btn_stats)

        vol_slider = QSlider(Qt.Orientation.Horizontal)
        vol_slider.setRange(0, 130)
        vol_slider.setValue(self.store.settings.volume)
        vol_slider.setFixedWidth(90)
        vol_slider.valueChanged.connect(self._on_volume_changed)
        cb.addWidget(vol_slider)

        btn_fs = QPushButton("⛶ Fullscreen")
        btn_fs.clicked.connect(self._toggle_fullscreen)
        cb.addWidget(btn_fs)

        btn_settings = QPushButton("⚙ Settings")
        btn_settings.clicked.connect(self._open_settings)
        cb.addWidget(btn_settings)

        outer.addWidget(self.control_bar)

    def _bind_shortcuts(self) -> None:
        QShortcut(QKeySequence("F"), self, self._toggle_fullscreen)
        QShortcut(QKeySequence("G"), self, self._toggle_guide_shortcut)
        QShortcut(QKeySequence("I"), self, lambda: self.btn_stats.toggle())
        QShortcut(QKeySequence("Space"), self, self._toggle_pause)
        QShortcut(QKeySequence("PageUp"), self, lambda: self._zap(-1))
        QShortcut(QKeySequence("PageDown"), self, lambda: self._zap(+1))
        QShortcut(QKeySequence("/"), self, self._focus_search)
        QShortcut(QKeySequence("Ctrl+F"), self, self._focus_search)
        QShortcut(QKeySequence("Escape"), self, self._handle_escape)

    def _focus_search(self) -> None:
        if not self.sidebar.isVisible():
            self._set_guide_visible(True)
        self.search_input.setFocus()
        self.search_input.selectAll()

    def _handle_escape(self) -> None:
        if self.isFullScreen():
            self._toggle_fullscreen()
        elif self.showing_language_picker:
            self.showing_language_picker = False
            self._render_nav_list()

    def _toggle_guide_shortcut(self) -> None:
        self._set_guide_visible(not self.sidebar.isVisible())

    def _toggle_guide_panes(self, checked: bool) -> None:
        self._set_guide_visible(checked)

    def _set_guide_visible(self, visible: bool) -> None:
        self.sidebar.setVisible(visible)
        self.channel_pane.setVisible(visible)
        self.btn_guide.blockSignals(True)
        self.btn_guide.setChecked(visible)
        self.btn_guide.blockSignals(False)

    def _toggle_fullscreen(self) -> None:
        if self.isFullScreen():
            self.showNormal()
            self.control_bar.show()
            self._set_guide_visible(True)
        else:
            self._set_guide_visible(False)
            self.control_bar.hide()
            self.showFullScreen()

    def _load_channels_async(self, force: bool) -> None:
        self.channel_header.setText("Syncing channels...")

        def worker() -> None:
            channels = load_all_channels(self.store.settings, self.classifier, force_network=force)
            self.channels_loaded.emit(channels)

        threading.Thread(target=worker, daemon=True).start()

    def _on_channels_loaded(self, channels: List[Channel]) -> None:
        self.all_channels = channels
        self._render_nav_list()
        self._apply_filter(self.active_mode, self.active_arg)
        if self.current_channel is None and self.active_channels:
            last = self.store.settings.last_channel
            initial = next((c for c in self.active_channels if c.normalized_name == last), self.active_channels[0])
            self._tune(initial)

    def _render_nav_list(self) -> None:
        self.nav_list.clear()
        s = self.store.settings
        if self.showing_language_picker:
            self.sidebar_header.setText("← Languages")
            back_item = QListWidgetItem("← Back to TV Guide")
            back_item.setData(Qt.ItemDataRole.UserRole, ("back", ""))
            self.nav_list.addItem(back_item)

            all_item = QListWidgetItem("All Languages")
            all_item.setData(Qt.ItemDataRole.UserRole, ("lang", "All"))
            self.nav_list.addItem(all_item)

            for lang, count in build_all_languages_with_counts(
                self.all_channels, s.excluded_languages, s.preferred_languages
            ):
                it = QListWidgetItem(f"{format_language_label(lang)}  ({count})")
                it.setData(Qt.ItemDataRole.UserRole, ("lang", lang))
                self.nav_list.addItem(it)
            return

        self.sidebar_header.setText("TV Guide")
        fixed = [
            ("Recently Viewed", ("recent", "")),
            ("All Channels", ("all", "")),
            ("My Favourites", ("fav", "")),
            ("HD Channels", ("hd", "")),
            ("🌐 Languages (Regional)", ("open_langs", "")),
        ]
        for label, payload in fixed:
            it = QListWidgetItem(label)
            it.setData(Qt.ItemDataRole.UserRole, payload)
            self.nav_list.addItem(it)

        for cat in build_categories(self.all_channels, s.excluded_languages):
            it = QListWidgetItem(cat)
            it.setData(Qt.ItemDataRole.UserRole, ("cat", cat))
            self.nav_list.addItem(it)

    def _on_nav_clicked(self, item: QListWidgetItem) -> None:
        mode, arg = item.data(Qt.ItemDataRole.UserRole)
        if mode == "open_langs":
            self.showing_language_picker = True
            self._render_nav_list()
            return
        if mode == "back":
            self.showing_language_picker = False
            self._render_nav_list()
            return
        self.search_input.blockSignals(True)
        self.search_input.clear()
        self.search_input.blockSignals(False)
        self._apply_filter(mode, arg)

    def _on_search_changed(self, text: str) -> None:
        q = text.strip()
        if not q:
            self._apply_filter(self.active_mode if self.active_mode != "search" else "all", self.active_arg)
            return
        self._apply_filter("search", q)

    def _apply_filter(self, mode: str, arg: str) -> None:
        self.active_mode = mode
        self.active_arg = arg
        s = self.store.settings
        if mode != "search" and (s.last_mode != mode or s.last_arg != arg):
            s.last_mode = mode
            s.last_arg = arg
            self.store.save()
        self.active_channels = filter_channels(
            self.all_channels,
            mode=mode,
            arg=arg,
            excluded_languages=s.excluded_languages,
            favourites=s.favourites,
            recent_names=s.recently_viewed,
            sort_by_language=s.sort_by_language,
            preferred_languages=s.preferred_languages,
        )
        title_map = {
            "all": "All Channels",
            "recent": "Recently Viewed",
            "fav": "My Favourites",
            "hd": "HD Channels",
            "lang": format_language_label(arg) if arg and arg != "All" else "All Languages",
            "cat": arg,
            "search": f"Search: {arg}",
        }
        self.channel_header.setText(f"{title_map.get(mode, 'Channels')} ({len(self.active_channels)})")

        self.channel_list.clear()
        for ch in self.active_channels:
            star = "★ " if ch.normalized_name in s.favourites else ""
            hd = " [HD]" if ch.is_hd else ""
            langs = ", ".join(ch.languages)
            it = QListWidgetItem(f"{star}{ch.number}  {ch.name}{hd}\n    {ch.category} · {langs}")
            it.setData(Qt.ItemDataRole.UserRole, ch)
            self.channel_list.addItem(it)

    def _on_channel_activated(self, item: QListWidgetItem) -> None:
        ch = item.data(Qt.ItemDataRole.UserRole)
        if isinstance(ch, Channel):
            self._tune(ch)

    def _tune(self, channel: Channel) -> None:
        self.current_channel = channel
        self.store.settings.record_recent(channel.normalized_name)
        self.store.save()
        self.now_playing_label.setText(f"{channel.number}. {channel.name}  ({', '.join(channel.languages)})")
        is_fav = channel.normalized_name in self.store.settings.favourites
        self.btn_fav.setText("★ Fav" if is_fav else "☆ Fav")
        self.player.play_channel(channel)
        if self.stats_hud.isVisible():
            self._refresh_stats_hud()

    def _zap(self, delta: int) -> None:
        if not self.active_channels:
            return
        if self.current_channel is None:
            self._tune(self.active_channels[0])
            return
        idx = next(
            (i for i, c in enumerate(self.active_channels) if c.normalized_name == self.current_channel.normalized_name),
            0,
        )
        nxt = self.active_channels[(idx + delta) % len(self.active_channels)]
        self._tune(nxt)

    def _toggle_pause(self) -> None:
        self.player.toggle_pause()

    def _toggle_favourite(self) -> None:
        if not self.current_channel:
            return
        added = self.store.settings.toggle_favourite(self.current_channel.normalized_name)
        self.store.save()
        self.btn_fav.setText("★ Fav" if added else "☆ Fav")
        self._apply_filter(self.active_mode, self.active_arg)

    def _on_volume_changed(self, value: int) -> None:
        self.store.settings.volume = value
        self.store.save()
        self.player.set_volume(value)

    def _show_audio_menu(self) -> None:
        tracks = self.player.get_tracks("audio")
        menu = QMenu(self)
        if not tracks:
            menu.addAction("No alternate audio tracks").setEnabled(False)
        else:
            for tid, label, selected in tracks:
                act = menu.addAction(f"✓ {label}" if selected else label)
                act.triggered.connect(lambda _=False, t=tid: self.player.set_audio_track(t))
        menu.exec(self.btn_audio.mapToGlobal(self.btn_audio.rect().topLeft()))

    def _show_quality_menu(self) -> None:
        tracks = self.player.get_tracks("video")
        menu = QMenu(self)
        auto_act = menu.addAction("Auto (Best)")
        auto_act.triggered.connect(lambda: self.player.set_video_track(0))
        for tid, label, selected in tracks:
            act = menu.addAction(f"✓ {label}" if selected else label)
            act.triggered.connect(lambda _=False, t=tid: self.player.set_video_track(t))
        menu.exec(self.btn_quality.mapToGlobal(self.btn_quality.rect().topLeft()))

    def _toggle_stats_hud(self, checked: bool) -> None:
        self.store.settings.show_stats_hud = checked
        self.store.save()
        if checked:
            self._refresh_stats_hud()
            self.stats_hud.show()
            self.stats_timer.start()
        else:
            self.stats_timer.stop()
            self.stats_hud.hide()

    def _refresh_stats_hud(self) -> None:
        stats = self.player.get_stream_stats()
        header = f"STREAM STATS · {stats.channel_name}" if stats.channel_name else "STREAM STATS"
        text = header + "\n" + "\n".join(stats.format_summary_lines())
        self.stats_hud.setText(text)
        self.stats_hud.adjustSize()

    def _open_settings(self) -> None:
        discovered = sorted({lang for ch in self.all_channels for lang in ch.languages})
        dlg = SettingsDialog(self.store, discovered, self)
        if dlg.exec() == QDialog.DialogCode.Accepted:
            self.player.set_hwdec(self.store.settings.hwdec)
            if dlg.sources_changed:
                self._load_channels_async(force=True)
            else:
                self._render_nav_list()
                self._apply_filter(self.active_mode, self.active_arg)

    def closeEvent(self, event) -> None:
        self.stats_timer.stop()
        self.player.shutdown()
        super().closeEvent(event)
