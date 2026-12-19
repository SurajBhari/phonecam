"""Headless check of the phone link: python -m tools.test_link [ip]  (run from windows/)."""
import io
import sys
import threading
import time

from PIL import Image

from phonecam.client import PhoneConnection

ip = next((a for a in sys.argv[1:] if not a.startswith("--")), "127.0.0.1")
states, frames = [], []
closed = threading.Event()
conn = PhoneConnection(ip, 5757, states.append, lambda j, r: frames.append((j, r)),
                       lambda why: (print("closed:", why), closed.set()))
conn.start()


def wait(cond, timeout=8):
    end = time.time() + timeout
    while time.time() < end:
        if cond():
            return True
        time.sleep(0.05)
    return False


def check(name, ok):
    print(("PASS " if ok else "FAIL ") + name)
    if not ok:
        sys.exit(1)


check("received state", wait(lambda: states))
st = states[-1]
print("  device:", st["device"], "| cameras:", [c["label"] for c in st["cameras"]], "| on:", st["on"])
check("received frames", wait(lambda: len(frames) >= 10))
img = Image.open(io.BytesIO(frames[-1][0]))
print("  frame:", img.size, "rotation:", frames[-1][1])
t0, n0 = time.time(), len(frames)
time.sleep(2)
print("  fps: %.1f" % ((len(frames) - n0) / (time.time() - t0)))

conn.send({"cmd": "power", "on": False})
check("PC turned camera off", wait(lambda: states[-1]["on"] is False))
time.sleep(0.5)
n = len(frames)
time.sleep(1.5)
check("no frames while off", len(frames) == n)
check("link kept alive while off (12s)", not closed.wait(12))
conn.send({"cmd": "power", "on": True})
check("PC turned camera on", wait(lambda: states[-1]["on"] is True))
check("frames resume", wait(lambda: len(frames) > n + 5))

if len(st["cameras"]) > 1:
    other = st["cameras"][1]["id"]
    conn.send({"cmd": "select", "camera": other})
    check("PC switched camera to " + other, wait(lambda: states[-1]["camera"] == other))
    n = len(frames)
    check("frames from new camera", wait(lambda: len(frames) > n + 5))
    print("  error:", states[-1]["error"])
    conn.send({"cmd": "select", "camera": st["cameras"][0]["id"]})

# camera controls: every setting the phone advertises must round-trip
time.sleep(1)
caps, cur = states[-1]["caps"], states[-1]["settings"]
print("  caps:", caps)


def setting(key, value, expect=None):
    conn.send({"cmd": "set", "key": key, "value": value})
    want = value if expect is None else expect
    check(f"set {key}={value}", wait(lambda: states[-1]["settings"].get(key) == want, 4))


if caps.get("ae_comp"):
    setting("ae_comp", caps["ae_comp"][1])
    setting("ae_lock", True)
    setting("ae_lock", False)
    setting("ae_comp", 0)
if caps.get("iso"):
    setting("exposure", "manual")
    setting("iso", caps["iso"][0])
    setting("shutter_ns", 10_000_000)
    setting("exposure", "auto")
if caps.get("awb"):
    setting("awb", caps["awb"][-1])
    setting("awb", "auto")
if caps.get("antiband"):
    setting("antiband", caps["antiband"][-1])
    setting("antiband", "auto")
if caps.get("low_light"):
    setting("low_light", True)
    setting("low_light", False)
if caps.get("zoom") and caps["zoom"][1] > 1:
    setting("zoom", 2.0)
    setting("zoom", 1.0)
if caps.get("focus_min", 0) > 0:
    setting("focus_distance", caps["focus_min"] / 2)
    check("manual focus mode", states[-1]["settings"]["focus"] == "manual")
    setting("focus", "auto")
conn.send({"cmd": "focus_at", "x": 0.3, "y": 0.6})
check("focus_at locks focus on a point", wait(lambda: states[-1]["settings"]["focus"] == "point"))
conn.send({"cmd": "reset_focus"})
check("reset_focus returns to auto", wait(lambda: states[-1]["settings"]["focus"] == "auto"))
conn.send({"cmd": "set", "key": "bogus", "value": 1})
conn.send({"cmd": "tally", "on": True})
n = len(frames)
check("bad commands don't break the stream", wait(lambda: len(frames) > n + 5))
if "1080p" in (caps.get("res") or []):
    setting("res", "1080p")
    check("1080p stream", wait(lambda: states[-1]["size"].startswith("19"), 6))
    n = len(frames)
    check("1080p frames", wait(lambda: len(frames) > n + 5))
    print("  1080p frame:", Image.open(io.BytesIO(frames[-1][0])).size)
    setting("res", "720p")
check("no camera error", wait(lambda: states[-1]["error"] is None, 4))

if "--watch" in sys.argv:
    print("watching state changes made on the phone for 40s...")
    last = None
    end = time.time() + 40
    while time.time() < end:
        s = states[-1]
        cur = (s["on"], s["camera"])
        if cur != last:
            print("  phone state: on=%s camera=%s" % cur)
            last = cur
        time.sleep(0.2)
conn.close()
print("done")
