"""Window: an HTML UI in a native WebView2 window (pywebview). A localhost-only server serves the page
and the live preview as MJPEG; controls go through the JS bridge (window.pywebview.api)."""
import os
import secrets
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import webview

from . import VERSION
from .core import Engine
from .updater import Updater

HERE = os.path.dirname(os.path.abspath(__file__))
UI_DIR = os.path.join(HERE, "ui")
TYPES = {".html": "text/html; charset=utf-8", ".css": "text/css", ".js": "application/javascript",
         ".png": "image/png", ".ico": "image/x-icon"}


def make_handler(engine: Engine, token: str, port_box: dict):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def do_GET(self):
            # Only our own window may talk to this server: the Host header blocks DNS-rebinding pages,
            # and the secret path prefix (only in our window's URL) blocks everything else on this PC.
            if self.headers.get("Host") != f"127.0.0.1:{port_box['port']}":
                self.send_error(403)
                return
            prefix = f"/{token}/"
            raw = self.path.split("?")[0]
            if not raw.startswith(prefix):
                self.send_error(403)
                return
            path = "/" + raw[len(prefix):]
            if path == "/preview.mjpg":
                return self._mjpeg()
            name = "index.html" if path == "/" else path.lstrip("/")
            full = os.path.normpath(os.path.join(UI_DIR, name))
            if not full.startswith(UI_DIR) or not os.path.isfile(full):
                self.send_error(404)
                return
            with open(full, "rb") as f:
                data = f.read()
            self.send_response(200)
            self.send_header("Content-Type", TYPES.get(os.path.splitext(full)[1], "application/octet-stream"))
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(data)

        def _mjpeg(self):
            self.send_response(200)
            self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            seq = -1
            try:
                while True:
                    jpeg, new_seq = engine.wait_preview(seq)
                    if jpeg is None or new_seq == seq:
                        continue
                    seq = new_seq
                    self.wfile.write(b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                                     + str(len(jpeg)).encode() + b"\r\n\r\n" + jpeg + b"\r\n")
            except (ConnectionError, OSError):
                pass

    return Handler


class Api:
    """Methods callable from JS. Keep names short and arguments plain JSON."""

    def __init__(self, engine: Engine, updater: Updater):
        self._e, self._u = engine, updater

    def state(self):
        s = self._e.snapshot()
        s["update"] = self._u.snapshot()
        return s

    def connect(self, ip):
        self._e.connect(ip)

    def disconnect(self):
        self._e.disconnect()

    def select(self, camera_id):
        self._e.send({"cmd": "select", "camera": camera_id})

    def power(self, on):
        self._e.send({"cmd": "power", "on": bool(on)})

    def set(self, key, value):
        self._e.send({"cmd": "set", "key": key, "value": value})

    def focus(self, u, v):
        return self._e.focus_at(float(u), float(v))

    def reset_focus(self):
        self._e.send({"cmd": "reset_focus"})

    def mirror(self, on):
        self._e.set_mirror(on)

    def check_update(self):
        self._u.check_async(manual=True)

    def install_update(self):
        self._u.install_async()


def main():
    try:
        import ctypes
        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("PhoneCam.PC")
    except Exception:
        pass
    engine = Engine()
    window_box = {}

    def quit_for_update():
        time.sleep(0.8)
        w = window_box.get("w")
        if w:
            w.destroy()

    updater = Updater(on_launch=lambda: threading.Thread(target=quit_for_update, daemon=True).start())
    token, port_box = secrets.token_urlsafe(24), {}
    server = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(engine, token, port_box))
    server.daemon_threads = True
    port_box["port"] = server.server_address[1]
    threading.Thread(target=server.serve_forever, daemon=True).start()
    url = f"http://127.0.0.1:{port_box['port']}/{token}/"

    window = webview.create_window("PhoneCam", url, js_api=Api(engine, updater), width=1280, height=800,
                                   min_size=(980, 640), background_color="#1A1D21")
    window_box["w"] = window

    def background():
        time.sleep(3)
        updater.check_async()
        while True:
            time.sleep(6 * 3600)
            updater.check_async()

    threading.Thread(target=background, daemon=True).start()
    icon = os.path.join(HERE, "icon.ico")
    webview.start(gui="edgechromium", icon=icon if os.path.exists(icon) else None,
                  debug="--debug" in sys.argv)
    engine.shutdown()
    server.shutdown()


__all__ = ["main", "VERSION"]
