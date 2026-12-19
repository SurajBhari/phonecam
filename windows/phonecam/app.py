"""PhoneCam for Windows: finds the phone on the LAN, shows a preview, mirrors the phone's
camera list / on-off switch, and feeds frames to the "PhoneCam" virtual webcam."""
import io
import json
import os
import threading
import time
import tkinter as tk
from tkinter import ttk

from PIL import Image, ImageDraw, ImageFont, ImageTk

from .client import BeaconListener, PhoneConnection, discover, TCP_PORT
from .vcam import VirtualCamera

OUT_W, OUT_H = 1280, 720
PREVIEW_W, PREVIEW_H = 512, 288
BG, CARD, TEXT, MUTED, ACCENT, ERROR = "#121417", "#1d2025", "#e8eaed", "#9aa0a6", "#4cc38a", "#f28b82"
HERE = os.path.dirname(os.path.abspath(__file__))
SETTINGS = os.path.join(os.environ.get("APPDATA", "."), "PhoneCam", "settings.json")

_ROTATE = {90: Image.Transpose.ROTATE_270, 180: Image.Transpose.ROTATE_180, 270: Image.Transpose.ROTATE_90}


def _font(size):
    for name in ("segoeui.ttf", "arial.ttf"):
        try:
            return ImageFont.truetype(name, size)
        except OSError:
            pass
    return ImageFont.load_default()


def placeholder(message: str) -> Image.Image:
    img = Image.new("RGB", (OUT_W, OUT_H), (18, 20, 23))
    d = ImageDraw.Draw(img)
    big, small = _font(54), _font(30)
    d.text((OUT_W // 2, OUT_H // 2 - 30), "PhoneCam", font=big, fill=(232, 234, 237), anchor="mm")
    d.text((OUT_W // 2, OUT_H // 2 + 40), message, font=small, fill=(154, 160, 166), anchor="mm")
    return img


def fit(img: Image.Image) -> Image.Image:
    """Letterbox any frame (landscape or portrait) into the fixed 1280x720 webcam output."""
    if img.size == (OUT_W, OUT_H):
        return img
    scale = min(OUT_W / img.width, OUT_H / img.height)
    w, h = max(1, round(img.width * scale)), max(1, round(img.height * scale))
    canvas = Image.new("RGB", (OUT_W, OUT_H), (0, 0, 0))
    canvas.paste(img.resize((w, h), Image.Resampling.BILINEAR), ((OUT_W - w) // 2, (OUT_H - h) // 2))
    return canvas


class App:
    def __init__(self, root: tk.Tk):
        self.root = root
        self.vcam = VirtualCamera()
        self.conn = None
        self.state = {}
        self.phones = []
        self.connected_ip = None
        self.status = "Searching for phones…"
        self.user_disconnected = False
        self.settings = self._load_settings()
        self._lock = threading.Lock()
        self._jpeg, self._rotation, self._jpeg_seq = None, 0, 0
        self._preview = None
        self._preview_seq = 0
        self._shown_preview_seq = -1
        self._cam_ids = []
        self._syncing = False
        self._running = True
        self._last_frame = time.monotonic()
        self._restart_sent = False
        self._black = Image.new("RGB", (OUT_W, OUT_H), (0, 0, 0))
        self.beacons = BeaconListener()

        self._build_ui()
        threading.Thread(target=self._pump, daemon=True).start()
        threading.Thread(target=self._discovery_loop, daemon=True).start()
        self.root.after(100, self._refresh_ui)
        self.root.protocol("WM_DELETE_WINDOW", self._quit)

    # ---------- settings ----------

    def _load_settings(self):
        try:
            with open(SETTINGS, encoding="utf-8") as f:
                return json.load(f)
        except (OSError, ValueError):
            return {}

    def _save_settings(self):
        try:
            os.makedirs(os.path.dirname(SETTINGS), exist_ok=True)
            with open(SETTINGS, "w", encoding="utf-8") as f:
                json.dump(self.settings, f)
        except OSError:
            pass

    # ---------- UI ----------

    def _build_ui(self):
        r = self.root
        r.title("PhoneCam")
        r.configure(bg=BG)
        try:
            r.iconbitmap(default=os.path.join(HERE, "icon.ico"))
        except tk.TclError:
            pass
        r.minsize(860, 470)
        st = ttk.Style(r)
        st.theme_use("clam")
        st.configure(".", background=BG, foreground=TEXT, fieldbackground=CARD, font=("Segoe UI", 10))
        st.configure("Card.TFrame", background=CARD)
        st.configure("Card.TLabel", background=CARD, foreground=TEXT)
        st.configure("Muted.TLabel", background=CARD, foreground=MUTED, font=("Segoe UI", 9))
        st.configure("Title.TLabel", background=BG, foreground=TEXT, font=("Segoe UI Semibold", 18))
        st.configure("Status.TLabel", background=BG, foreground=MUTED)
        st.configure("TButton", background="#2a2e35", foreground=TEXT, borderwidth=0, padding=(12, 6))
        st.map("TButton", background=[("active", "#353a42"), ("disabled", "#202328")],
               foreground=[("disabled", "#5f6368")])
        st.configure("Accent.TButton", background=ACCENT, foreground="#0b1f15")
        st.map("Accent.TButton", background=[("active", "#5fd39b")])
        st.configure("Card.TCheckbutton", background=CARD, foreground=TEXT, font=("Segoe UI Semibold", 11))
        st.map("Card.TCheckbutton", background=[("active", CARD)])
        st.configure("TCombobox", fieldbackground="#2a2e35", background="#2a2e35", foreground=TEXT,
                     arrowcolor=TEXT, selectbackground="#2a2e35", selectforeground=TEXT)
        st.map("TCombobox", fieldbackground=[("readonly", "#2a2e35"), ("disabled", "#202328")],
               foreground=[("readonly", TEXT), ("disabled", "#5f6368")],
               selectbackground=[("readonly", "#2a2e35")], selectforeground=[("readonly", TEXT)])
        st.configure("TEntry", fieldbackground="#2a2e35", foreground=TEXT, insertcolor=TEXT)
        r.option_add("*TCombobox*Listbox.background", "#2a2e35")
        r.option_add("*TCombobox*Listbox.foreground", TEXT)

        outer = ttk.Frame(r, padding=18)
        outer.pack(fill="both", expand=True)
        ttk.Label(outer, text="PhoneCam", style="Title.TLabel").grid(row=0, column=0, sticky="w")
        self.status_lbl = ttk.Label(outer, text="", style="Status.TLabel")
        self.status_lbl.grid(row=1, column=0, columnspan=2, sticky="w", pady=(2, 12))

        # left: phones
        left = ttk.Frame(outer, style="Card.TFrame", padding=14)
        left.grid(row=2, column=0, sticky="nsew", padx=(0, 14))
        ttk.Label(left, text="Phones on this network", style="Muted.TLabel").pack(anchor="w")
        self.phone_list = tk.Listbox(left, height=6, bg="#2a2e35", fg=TEXT, selectbackground=ACCENT,
                                     selectforeground="#0b1f15", highlightthickness=0, borderwidth=0,
                                     activestyle="none", font=("Segoe UI", 10))
        self.phone_list.pack(fill="x", pady=(6, 8))
        self.phone_list.bind("<Double-Button-1>", lambda e: self._connect_selected())
        ttk.Label(left, text="Phone not listed? Type its IP once", style="Muted.TLabel").pack(anchor="w", pady=(4, 2))
        self.ip_var = tk.StringVar(value=self.settings.get("last_ip", ""))
        ttk.Entry(left, textvariable=self.ip_var).pack(fill="x")
        self.connect_btn = ttk.Button(left, text="Connect", style="Accent.TButton", command=self._connect_clicked)
        self.connect_btn.pack(fill="x", pady=(10, 0))

        # right: preview + controls
        right = ttk.Frame(outer, style="Card.TFrame", padding=14)
        right.grid(row=2, column=1, sticky="nsew")
        self.canvas = tk.Label(right, bg="black", width=PREVIEW_W, height=PREVIEW_H)
        self.canvas.pack()
        controls = ttk.Frame(right, style="Card.TFrame")
        controls.pack(fill="x", pady=(12, 0))
        self.on_var = tk.BooleanVar(value=False)
        self.on_chk = ttk.Checkbutton(controls, text="Camera on", variable=self.on_var, style="Card.TCheckbutton",
                                      command=self._power_clicked)
        self.on_chk.pack(side="left")
        ttk.Label(controls, text="Camera", style="Card.TLabel").pack(side="left", padx=(24, 6))
        self.cam_combo = ttk.Combobox(controls, state="readonly", width=40)
        self.cam_combo.pack(side="left", fill="x", expand=True)
        self.cam_combo.bind("<<ComboboxSelected>>", self._camera_selected)
        self.info_lbl = ttk.Label(right, text="", style="Muted.TLabel")
        self.info_lbl.pack(anchor="w", pady=(10, 0))
        self.err_lbl = ttk.Label(right, text="", style="Card.TLabel", foreground=ERROR)
        self.err_lbl.pack(anchor="w")

        outer.columnconfigure(1, weight=1)
        outer.rowconfigure(2, weight=1)

    def _refresh_ui(self):
        if not self._running:
            return
        connected = self.connected_ip is not None
        st = self.state if connected else {}
        self.status_lbl.config(text=self.status)
        self.connect_btn.config(text="Disconnect" if connected or self.conn else "Connect",
                                style="TButton" if connected or self.conn else "Accent.TButton")

        names = [f"{p['name']}  ·  {p['ip']}" for p in self.phones]
        if list(self.phone_list.get(0, "end")) != names:
            sel = self.phone_list.curselection()
            self.phone_list.delete(0, "end")
            for n in names:
                self.phone_list.insert("end", n)
            if sel and sel[0] < len(names):
                self.phone_list.selection_set(sel[0])

        self._syncing = True
        cams = st.get("cameras") or []
        ids = [c["id"] for c in cams]
        if ids != self._cam_ids:
            self._cam_ids = ids
            self.cam_combo.config(values=[c["label"] for c in cams])
        cur = st.get("camera")
        if cur in ids:
            if self.cam_combo.current() != ids.index(cur):
                self.cam_combo.current(ids.index(cur))
        else:
            self.cam_combo.set("")
        self.on_var.set(bool(st.get("on")))
        enabled = ["!disabled"] if connected else ["disabled"]
        self.on_chk.state(enabled)
        self.cam_combo.state(["readonly", "!disabled"] if connected else ["disabled"])
        self._syncing = False

        webcam = "in use by an app" if self.vcam.in_use else "not opened by any app yet"
        size = f"  ·  streaming {st['size']}" if st.get("on") and st.get("size") else ""
        self.info_lbl.config(text=f"Webcam \"PhoneCam\": {webcam}{size}")
        self.err_lbl.config(text=st.get("error") or "")

        with self._lock:
            img, seq = self._preview, self._preview_seq
        if img is not None and seq != self._shown_preview_seq:
            self._shown_preview_seq = seq
            self._photo = ImageTk.PhotoImage(img)
            self.canvas.config(image=self._photo, width=PREVIEW_W, height=PREVIEW_H)
        self.root.after(50, self._refresh_ui)

    # ---------- actions ----------

    def _power_clicked(self):
        if self.conn and not self._syncing:
            self.conn.send({"cmd": "power", "on": self.on_var.get()})

    def _camera_selected(self, _event=None):
        i = self.cam_combo.current()
        if self.conn and not self._syncing and 0 <= i < len(self._cam_ids):
            self.conn.send({"cmd": "select", "camera": self._cam_ids[i]})

    def _connect_clicked(self):
        if self.conn:
            self.user_disconnected = True
            self._disconnect("Disconnected")
            return
        sel = self.phone_list.curselection()
        if sel and sel[0] < len(self.phones) and not self.ip_var.get().strip():
            self._connect(self.phones[sel[0]]["ip"])
        else:
            ip = self.ip_var.get().strip()
            if ip:
                self._connect(ip)
            elif self.phones:
                self._connect(self.phones[0]["ip"])
            else:
                self.status = "No phone found yet. Open PhoneCam on the phone, or type its IP address."

    def _connect_selected(self):
        sel = self.phone_list.curselection()
        if sel and sel[0] < len(self.phones):
            if self.conn:
                self._disconnect("Switching phone")
            self._connect(self.phones[sel[0]]["ip"])

    def _connect(self, ip, quiet=False):
        self.user_disconnected = False
        self._last_frame = time.monotonic()
        self._restart_sent = False
        if not quiet:
            self.status = f"Connecting to {ip}…"
        conn = PhoneConnection(ip, TCP_PORT, self._on_state, self._on_frame, lambda reason: self._on_closed(conn, reason))
        self.conn = conn
        conn.start()

    def _disconnect(self, why):
        conn, self.conn = self.conn, None
        self.connected_ip = None
        self.state = {}
        if conn:
            conn.close()
        self.status = why
        with self._lock:
            self._jpeg = None

    # ---------- network callbacks (reader thread) ----------

    def _on_state(self, st):
        if st.get("type") != "state":
            return
        conn = self.conn
        if conn is None:
            return
        first = self.connected_ip is None
        prev = self.state
        if (prev.get("on"), prev.get("camera")) != (st.get("on"), st.get("camera")):
            self._last_frame = time.monotonic()  # give the new camera time to start
        self.state = st
        self.connected_ip = conn.ip
        self.status = f"Connected to {st.get('device', conn.ip)} ({conn.ip})"
        if first:
            self.settings["last_ip"] = conn.ip
            self._save_settings()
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
        self.state = {}
        with self._lock:
            self._jpeg = None
        if self.user_disconnected:
            self.status = reason
        elif self.settings.get("last_ip") == conn.ip:
            self.status = f"Lost the phone ({reason}). Reconnecting automatically…"
        else:
            self.status = f"Could not connect to {conn.ip}: {reason}"

    # ---------- background loops ----------

    def _discovery_loop(self):
        """Finds phones (beacons + broadcast probe + periodic unicast sweep), auto-connects,
        retries the last phone directly with backoff, and restarts stalled video."""
        last_sweep = 0.0
        next_direct, direct_backoff = 0.0, 2.0
        while self._running:
            try:
                now = time.monotonic()
                sweep = self.conn is None and now - last_sweep > 15
                if sweep:
                    last_sweep = now
                found = {p["ip"]: p for p in self.beacons.recent()}
                for p in discover(1.0, sweep=sweep):
                    found[p["ip"]] = p
                phones = sorted(found.values(), key=lambda p: p["name"])
                self.phones = phones

                if self.connected_ip:
                    direct_backoff = 2.0
                    self._watchdog()
                elif self.conn is None and not self.user_disconnected:
                    last = self.settings.get("last_ip")
                    target = next((p for p in phones if p["ip"] == last), None)
                    if target is None and len(phones) == 1:
                        target = phones[0]
                    if target:
                        self._connect(target["ip"])
                    elif last and now >= next_direct:
                        # not announced (router may drop broadcasts): try the last phone directly
                        next_direct = now + direct_backoff
                        direct_backoff = min(direct_backoff * 2, 30.0)
                        self._connect(last, quiet=True)
                    elif phones:
                        self.status = "Several phones found. Double-click one to connect."
                    else:
                        self.status = "Searching for phones… open PhoneCam on your phone (same Wi-Fi)."
            except Exception as e:  # never let discovery die
                self.status = f"Discovery problem: {e}. Retrying…"
            time.sleep(1.0)

    def _watchdog(self):
        st = self.state
        if not st.get("on") or st.get("error"):
            self._last_frame = time.monotonic()
            return
        stalled = time.monotonic() - self._last_frame
        if stalled > 15:
            self._disconnect("Video stalled, reconnecting…")
        elif stalled > 5 and not self._restart_sent and self.conn:
            self._restart_sent = True
            self.conn.send({"cmd": "restart"})

    def _pump(self):
        """~30 fps: push the live frame to the webcam, or plain black while there is none.
        The app preview shows a status card instead of black."""
        last_seq = -1
        frame = None
        cards = {}
        while self._running:
            t0 = time.monotonic()
            try:
                with self._lock:
                    jpeg, rotation, seq = self._jpeg, self._rotation, self._jpeg_seq
                if jpeg is not None:
                    if seq != last_seq:
                        last_seq = seq
                        try:
                            img = Image.open(io.BytesIO(jpeg))
                            img.load()
                            if rotation in _ROTATE:
                                img = img.transpose(_ROTATE[rotation])
                            frame = fit(img.convert("RGB"))
                            self._set_preview(frame)
                            self._preview_msg = None
                        except OSError:
                            pass  # corrupt frame: keep showing the previous one
                    out = frame if frame is not None else self._black
                else:
                    frame, last_seq = None, -1
                    out = self._black
                    msg = self._status_card_text()
                    if self._preview_msg != msg:
                        self._preview_msg = msg
                        if msg not in cards:
                            cards[msg] = placeholder(msg)
                        self._set_preview(cards[msg])
                rgba = out.transpose(Image.Transpose.FLIP_TOP_BOTTOM).convert("RGBA").tobytes()
                self.vcam.send(rgba, OUT_W, OUT_H)
            except Exception:
                time.sleep(0.2)
            time.sleep(max(0.0, 1 / 30 - (time.monotonic() - t0)))

    def _status_card_text(self):
        st = self.state
        if self.connected_ip is None:
            return "Waiting for phone…"
        if not st.get("on"):
            return "Camera is turned off"
        if st.get("error"):
            return "Camera error on phone"
        return "Starting camera…"

    _preview_msg = None

    def _set_preview(self, img):
        small = img.resize((PREVIEW_W, PREVIEW_H), Image.Resampling.BILINEAR)
        with self._lock:
            self._preview = small
            self._preview_seq += 1

    def _quit(self):
        self._running = False
        if self.conn:
            self.conn.close()
        self.vcam.close()
        self.root.destroy()


def main():
    try:
        import ctypes
        ctypes.windll.shcore.SetProcessDpiAwareness(1)
        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("PhoneCam.PC")
    except Exception:
        pass
    root = tk.Tk()
    App(root)
    root.mainloop()
