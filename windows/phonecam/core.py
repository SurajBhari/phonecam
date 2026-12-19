"""The PhoneCam engine: discovery, the phone link, the webcam feed and the preview. No UI code here."""
import io
import json
import os
import threading
import time

from PIL import Image

from . import VERSION
from .client import BeaconListener, PhoneConnection, discover, TCP_PORT
from .vcam import VirtualCamera

SETTINGS = os.path.join(os.environ.get("APPDATA", "."), "PhoneCam", "settings.json")
PREVIEW_W, PREVIEW_H = 960, 540
_ROTATE = {90: Image.Transpose.ROTATE_270, 180: Image.Transpose.ROTATE_180, 270: Image.Transpose.ROTATE_90}


def output_size(phone_state: dict):
    res = (phone_state.get("settings") or {}).get("res")
    return (1920, 1080) if res == "1080p" else (1280, 720)


def fit(img: Image.Image, w: int, h: int):
    """Letterbox any frame into w x h. Returns the canvas and the content rectangle."""
    scale = min(w / img.width, h / img.height)
    cw, ch = max(1, round(img.width * scale)), max(1, round(img.height * scale))
    x, y = (w - cw) // 2, (h - ch) // 2
    if (cw, ch) == (w, h):
        return (img if img.size == (w, h) else img.resize((w, h), Image.Resampling.BILINEAR)), (0, 0, w, h)
    canvas = Image.new("RGB", (w, h), (0, 0, 0))
    canvas.paste(img.resize((cw, ch), Image.Resampling.BILINEAR), (x, y))
    return canvas, (x, y, cw, ch)


def unrotate(u: float, v: float, rot: int):
    """(u, v) in an image rotated clockwise by rot back to the camera's own coordinates."""
    if rot == 90:
        return v, 1 - u
    if rot == 180:
        return 1 - u, 1 - v
    if rot == 270:
        return 1 - v, u
    return u, v


class Engine:
    def __init__(self):
        self.vcam = VirtualCamera()
        self.beacons = BeaconListener()
        self.conn = None
        self.phone = {}            # last state message from the phone
        self.phones = []
        self.connected_ip = None
        self.status = "Looking for your phone"
        self.user_disconnected = False
        self.settings = self._load()
        self._lock = threading.Lock()
        self._frame_cond = threading.Condition(self._lock)
        self._jpeg, self._rotation, self._jpeg_seq = None, 0, 0
        self.preview_jpeg, self.preview_seq = None, 0
        self._geometry = None      # (out_w, out_h, content rect, rotation, mirror) of the last frame
        self._last_frame = time.monotonic()
        self._restart_sent = False
        self._tally = None
        self._running = True
        threading.Thread(target=self._pump, daemon=True).start()
        threading.Thread(target=self._discovery_loop, daemon=True).start()

    # ---------- persistence ----------

    def _load(self):
        try:
            with open(SETTINGS, encoding="utf-8") as f:
                return json.load(f)
        except (OSError, ValueError):
            return {}

    def save(self):
        try:
            os.makedirs(os.path.dirname(SETTINGS), exist_ok=True)
            with open(SETTINGS, "w", encoding="utf-8") as f:
                json.dump(self.settings, f)
        except OSError:
            pass

    # ---------- state for the UI ----------

    @property
    def live(self):
        return self.connected_ip is not None and bool(self.phone.get("on")) and self._jpeg is not None

    def snapshot(self) -> dict:
        return {
            "version": VERSION,
            "status": self.status,
            "connected": self.connected_ip is not None,
            "connecting": self.conn is not None and self.connected_ip is None,
            "ip": self.connected_ip,
            "phones": self.phones,
            "last_ip": self.settings.get("last_ip", ""),
            "phone": self.phone if self.connected_ip else {},
            "live": self.live,
            "on_air": self.vcam.in_use,
            "mirror": bool(self.settings.get("mirror")),
            "preview_seq": self.preview_seq,
        }

    # ---------- actions ----------

    def connect(self, ip: str, quiet=False):
        ip = ip.strip()
        if not ip:
            return
        if self.conn:
            self.disconnect("Switching phone", user=False)
        self.user_disconnected = False
        self._last_frame = time.monotonic()
        self._restart_sent = False
        if not quiet:
            self.status = f"Connecting to {ip}"
        conn = PhoneConnection(ip, TCP_PORT, self._on_state, self._on_frame,
                               lambda reason: self._on_closed(conn, reason))
        self.conn = conn
        conn.start()

    def disconnect(self, why="Disconnected", user=True):
        if user:
            self.user_disconnected = True
        conn, self.conn = self.conn, None
        self.connected_ip = None
        self.phone = {}
        if conn:
            conn.close()
        self.status = why
        with self._lock:
            self._jpeg = None

    def send(self, obj: dict):
        if self.conn:
            self.conn.send(obj)

    def set_mirror(self, on: bool):
        self.settings["mirror"] = bool(on)
        self.save()

    def focus_at(self, u: float, v: float):
        """u, v: 0..1 position clicked on the preview (which shows exactly the webcam output)."""
        g = self._geometry
        if not g or not self.conn:
            return False
        out_w, out_h, (x, y, cw, ch), rot, mirror = g
        if mirror:
            u = 1 - u
        px, py = u * out_w, v * out_h
        if not (x <= px <= x + cw and y <= py <= y + ch):
            return False  # clicked on the black bars
        rx, ry = unrotate((px - x) / cw, (py - y) / ch, rot)
        self.send({"cmd": "focus_at", "x": rx, "y": ry})
        return True

    # ---------- link callbacks (reader thread) ----------

    def _on_state(self, st):
        if st.get("type") != "state" or self.conn is None:
            return
        first = self.connected_ip is None
        prev = self.phone
        if (prev.get("on"), prev.get("camera")) != (st.get("on"), st.get("camera")):
            self._last_frame = time.monotonic()  # give the new camera time to start
        self.phone = st
        if first:
            self._tally = None  # resend the on-air state to a freshly connected phone
        self.connected_ip = self.conn.ip
        self.status = "Connected"
        if first:
            self.settings["last_ip"] = self.conn.ip
            self.save()
        if not st.get("on"):
            with self._lock:
                self._jpeg = None

    def _on_frame(self, jpeg, rotation):
        self._last_frame = time.monotonic()
        self._restart_sent = False
        with self._lock:
            self._jpeg, self._rotation = jpeg, rotation
            self._jpeg_seq += 1

    def _on_closed(self, conn, reason):
        if conn is not self.conn:
            return
        self.conn = None
        self.connected_ip = None
        self.phone = {}
        with self._lock:
            self._jpeg = None
        if self.user_disconnected:
            self.status = reason
        elif self.settings.get("last_ip") == conn.ip:
            self.status = "Lost the phone. Reconnecting"
        else:
            self.status = f"Couldn't reach {conn.ip}"

    # ---------- background loops ----------

    def _discovery_loop(self):
        """Beacons + broadcast probe + periodic unicast sweep; auto-connect; backoff; stall watchdog."""
        last_sweep = 0.0
        next_direct, backoff = 0.0, 2.0
        while self._running:
            try:
                now = time.monotonic()
                sweep = self.conn is None and now - last_sweep > 15
                if sweep:
                    last_sweep = now
                found = {p["ip"]: p for p in self.beacons.recent()}
                for p in discover(1.0, sweep=sweep):
                    found[p["ip"]] = p
                self.phones = sorted(found.values(), key=lambda p: p["name"])

                if self.connected_ip:
                    backoff = 2.0
                    self._watchdog()
                    on_air = self.vcam.in_use
                    if on_air != self._tally:  # mirror the on-air light on the phone
                        self._tally = on_air
                        self.send({"cmd": "tally", "on": on_air})
                elif self.conn is None and not self.user_disconnected:
                    last = self.settings.get("last_ip")
                    target = next((p for p in self.phones if p["ip"] == last), None)
                    if target is None and len(self.phones) == 1:
                        target = self.phones[0]
                    if target:
                        self.connect(target["ip"])
                    elif last and now >= next_direct:
                        next_direct = now + backoff  # router may drop broadcasts: try the last phone directly
                        backoff = min(backoff * 2, 30.0)
                        self.connect(last, quiet=True)
                    elif self.phones:
                        self.status = "Pick your phone"
                    else:
                        self.status = "Looking for your phone"
            except Exception:
                pass  # never let discovery die
            time.sleep(1.0)

    def _watchdog(self):
        st = self.phone
        if not st.get("on") or st.get("error"):
            self._last_frame = time.monotonic()
            return
        stalled = time.monotonic() - self._last_frame
        if stalled > 15:
            self.disconnect("Video stalled. Reconnecting", user=False)
        elif stalled > 5 and not self._restart_sent:
            self._restart_sent = True
            self.send({"cmd": "restart"})

    def _pump(self):
        """~30 fps: push the live frame to the webcam, or plain black while there is none."""
        last_seq = -1
        frame = None
        black = {}
        while self._running:
            t0 = time.monotonic()
            try:
                out_w, out_h = output_size(self.phone)
                with self._lock:
                    jpeg, rotation, seq = self._jpeg, self._rotation, self._jpeg_seq
                mirror = bool(self.settings.get("mirror"))
                if jpeg is not None and self.connected_ip:
                    if seq != last_seq:
                        last_seq = seq
                        try:
                            img = Image.open(io.BytesIO(jpeg))
                            img.load()
                            if rotation in _ROTATE:
                                img = img.transpose(_ROTATE[rotation])
                            frame, rect = fit(img.convert("RGB"), out_w, out_h)
                            if mirror:
                                frame = frame.transpose(Image.Transpose.FLIP_LEFT_RIGHT)
                            self._geometry = (out_w, out_h, rect, rotation, mirror)
                            self._publish_preview(frame)
                        except OSError:
                            pass  # corrupt frame: keep the previous one
                    out = frame
                else:
                    frame, last_seq = None, -1
                    if (out_w, out_h) not in black:
                        black[(out_w, out_h)] = Image.new("RGB", (out_w, out_h), (0, 0, 0))
                    out = black[(out_w, out_h)]
                if out is not None:
                    rgba = out.transpose(Image.Transpose.FLIP_TOP_BOTTOM).convert("RGBA").tobytes()
                    self.vcam.send(rgba, out.width, out.height)
            except Exception:
                time.sleep(0.2)
            time.sleep(max(0.0, 1 / 30 - (time.monotonic() - t0)))

    def _publish_preview(self, frame):
        buf = io.BytesIO()
        frame.resize((PREVIEW_W, PREVIEW_H), Image.Resampling.BILINEAR).save(buf, "JPEG", quality=78)
        with self._frame_cond:
            self.preview_jpeg = buf.getvalue()
            self.preview_seq += 1
            self._frame_cond.notify_all()

    def wait_preview(self, last_seq, timeout=1.0):
        with self._frame_cond:
            if self.preview_seq == last_seq:
                self._frame_cond.wait(timeout)
            return self.preview_jpeg, self.preview_seq

    def shutdown(self):
        self._running = False
        if self.conn:
            self.conn.close()
        self.vcam.close()
