"""Checks GitHub Releases for a newer PhoneCam-Setup.exe, downloads it and launches it."""
import json
import os
import re
import tempfile
import threading
import urllib.request

from . import VERSION

LATEST = "https://api.github.com/repos/SurajBhari/phonecam/releases/latest"
HEADERS = {"User-Agent": "PhoneCam-Windows", "Accept": "application/vnd.github+json"}


def _parts(v: str):
    return [int(re.sub(r"\D", "", p) or 0) for p in re.split(r"[.-]", v.lstrip("vV"))]


def is_newer(candidate: str, current: str) -> bool:
    a, b = _parts(candidate), _parts(current)
    n = max(len(a), len(b))
    return a + [0] * (n - len(a)) > b + [0] * (n - len(b))


class Updater:
    """state: idle | checking | available | downloading | launching | error | latest"""

    def __init__(self, on_launch):
        self.current = os.environ.get("PHONECAM_FAKE_VERSION", VERSION)  # lets you test the flow
        self.on_launch = on_launch
        self.state, self.version, self.url, self.size = "idle", None, None, 0
        self.progress, self.error = 0.0, None

    def snapshot(self):
        return {"state": self.state, "version": self.version, "progress": self.progress, "error": self.error}

    def check_async(self, manual=False):
        threading.Thread(target=self._check, args=(manual,), daemon=True).start()

    def _check(self, manual):
        if self.state in ("downloading", "launching"):
            return
        if manual:
            self.state = "checking"
        try:
            req = urllib.request.Request(LATEST, headers=HEADERS)
            with urllib.request.urlopen(req, timeout=10) as r:
                rel = json.load(r)
            tag = rel.get("tag_name", "")
            asset = next((a for a in rel.get("assets", []) if a["name"].lower().endswith("setup.exe")), None)
            if asset and is_newer(tag, self.current):
                self.state, self.version = "available", tag.lstrip("vV")
                self.url, self.size = asset["browser_download_url"], asset.get("size", 0)
            elif manual or self.state == "checking":
                self.state = "latest"
        except Exception as e:
            if manual:
                self.state, self.error = "error", f"Couldn't check for updates ({e.__class__.__name__})"

    def install_async(self):
        if self.state != "available":
            return
        threading.Thread(target=self._install, daemon=True).start()

    def _install(self):
        self.state, self.progress, self.error = "downloading", 0.0, None
        path = os.path.join(tempfile.gettempdir(), f"PhoneCam-Setup-{self.version}.exe")
        try:
            req = urllib.request.Request(self.url, headers={"User-Agent": HEADERS["User-Agent"]})
            with urllib.request.urlopen(req, timeout=30) as r, open(path + ".part", "wb") as f:
                total = int(r.headers.get("Content-Length") or self.size or 0)
                done = 0
                while chunk := r.read(1 << 16):
                    f.write(chunk)
                    done += len(chunk)
                    if total:
                        self.progress = done / total
            os.replace(path + ".part", path)
        except Exception as e:
            self.state, self.error = "available", f"Download failed ({e.__class__.__name__}). Try again."
            return
        self.state = "launching"
        if os.environ.get("PHONECAM_UPDATE_DRY_RUN"):
            self.error = f"Dry run: downloaded {path}"
            return
        try:
            os.startfile(path)  # Windows asks for admin, then the installer closes and replaces this app
        except OSError as e:
            self.state, self.error = "available", f"Couldn't start the installer ({e.strerror})"
            return
        self.on_launch()
