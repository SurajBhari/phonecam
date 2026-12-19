"""Renders the PhoneCam logo and exports every icon size both apps need.
Mark: a phone outline holding a camera lens, with a signal arc leaving it (phone -> PC over Wi-Fi).
Run: python assets/make_logo.py"""
import os

from PIL import Image, ImageDraw

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BG = (21, 24, 28)
MINT = (76, 195, 138)
MINT_LIGHT = (140, 226, 184)
INK = (232, 234, 237)


def render(size: int, rounded: bool = True) -> Image.Image:
    s = 4 * size  # supersample, then downscale for smooth edges
    u = s / 100.0  # design grid: 100 x 100
    im = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    if rounded:
        d.rounded_rectangle((0, 0, s - 1, s - 1), radius=22 * u, fill=BG)
    else:
        d.rectangle((0, 0, s - 1, s - 1), fill=BG)

    # phone body
    d.rounded_rectangle((22 * u, 18 * u, 60 * u, 84 * u), radius=8 * u, outline=INK, width=round(4.5 * u))
    d.rounded_rectangle((36 * u, 23 * u, 46 * u, 26 * u), radius=1.5 * u, fill=INK)  # earpiece
    # lens
    cx, cy = 41 * u, 52 * u
    for r, col in ((13 * u, MINT), (8.5 * u, BG), (5 * u, MINT_LIGHT)):
        d.ellipse((cx - r, cy - r, cx + r, cy + r), fill=col)
    d.ellipse((cx - 3.2 * u, cy - 3.6 * u, cx - 1 * u, cy - 1.4 * u), fill=INK)  # glint
    # signal arcs leaving the phone to the right
    w = round(4.5 * u)
    for r in (14 * u, 24 * u):
        ax, ay = 62 * u, 40 * u
        d.arc((ax - r, ay - r, ax + r, ay + r), start=-60, end=10, fill=MINT, width=w)
    return im.resize((size, size), Image.Resampling.LANCZOS)


def main():
    assets = os.path.join(ROOT, "assets")
    render(1024).save(os.path.join(assets, "logo.png"))
    # Windows: multi-size .ico for exe, installer and window
    ico = render(256)
    ico.save(os.path.join(ROOT, "windows", "phonecam", "icon.ico"),
             sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
    render(128).save(os.path.join(ROOT, "windows", "phonecam", "ui", "logo.png"))
    # Android launcher icons per density
    for folder, px in (("mdpi", 48), ("hdpi", 72), ("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)):
        out = os.path.join(ROOT, "android", "res", f"mipmap-{folder}")
        os.makedirs(out, exist_ok=True)
        render(px).save(os.path.join(out, "ic_launcher.png"))
    print("logo exported")


if __name__ == "__main__":
    main()
