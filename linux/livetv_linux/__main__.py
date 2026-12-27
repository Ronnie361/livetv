"""Entry point for LiveTV Linux."""

from __future__ import annotations

import sys

from PyQt6.QtWidgets import QApplication

from .main_window import LiveTvMainWindow


def main() -> int:
    app = QApplication(sys.argv)
    app.setApplicationName("LiveTV")
    app.setDesktopFileName("livetv")
    win = LiveTvMainWindow()
    win.show()
    return app.exec()


if __name__ == "__main__":
    raise SystemExit(main())
