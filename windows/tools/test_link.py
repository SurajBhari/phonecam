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
