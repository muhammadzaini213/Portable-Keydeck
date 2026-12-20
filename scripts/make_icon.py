#!/usr/bin/env python3
"""Generate KeyDeck icons in the gold (#fed001) and dark (#2d2d2d) palette.

Writes:
  android/res/drawable/ic_launcher.png       (192x192)
  tauri/src-tauri/icons/{32x32,128x128,128x128@2x,icon}.png
  tauri/src-tauri/icons/icon.ico
  tauri/src-tauri/icons/icon.icns
  docs/preview-phone.png, docs/preview-receiver.png
"""
import os
import sys

try:
    from PIL import Image, ImageDraw
except Exception as exc:
    sys.exit(f"Pillow needed: {exc}")

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, ".."))

GOLD = (254, 208, 1, 255)
DARK = (45, 45, 45, 255)
INK = (26, 26, 0, 255)

TARGET = 1024


def rounded(draw, box, radius, fill=None, outline=None, width=1):
    draw.rounded_rectangle(box, radius=radius, fill=fill, outline=outline, width=width)


def build_icon():
    img = Image.new("RGBA", (TARGET, TARGET), DARK)
    d = ImageDraw.Draw(img)

    # Outer gold frame (rounded square) on the dark background.
    rounded(d, (64, 64, TARGET - 64, TARGET - 64), 190, outline=GOLD, width=34)

    # Keyboard panel outline.
    rounded(d, (188, 286, TARGET - 188, 742), 52, outline=GOLD, width=22)

    # Key grid: two full rows, then a row with a wide spacebar.
    key_w, key_h, gap = 74, 66, 28
    x0, y0 = 236, 334
    for row in range(2):
        for col in range(5):
            x = x0 + col * (key_w + gap)
            y = y0 + row * (key_h + gap)
            rounded(d, (x, y, x + key_w, y + key_h), 16, fill=GOLD)
    y3 = y0 + 2 * (key_h + gap)
    for col in (0, 4):
        x = x0 + col * (key_w + gap)
        rounded(d, (x, y3, x + key_w, y3 + key_h), 16, fill=GOLD)
    rounded(d, (x0 + (key_w + gap), y3, x0 + 3 * (key_w + gap) + key_w,
                y3 + key_h), 16, fill=GOLD)

    # Touchpad bar under the keyboard: gold track + dark knob.
    rounded(d, (334, 812, TARGET - 334, 872), 30, fill=GOLD)
    d.ellipse((TARGET // 2 - 44, 796, TARGET // 2 + 44, 884), fill=DARK,
              outline=GOLD, width=18)

    return img


def save_png(img, size, path):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    resized = img.resize((size, size), Image.LANCZOS)
    resized.save(path, "PNG")
    print(f"wrote {path} ({size}x{size})")


def main():
    icon = build_icon()
    save_png(icon, 192, os.path.join(ROOT, "android", "res", "drawable", "ic_launcher.png"))

    tauri_icons = os.path.join(ROOT, "tauri", "src-tauri", "icons")
    save_png(icon, 32, os.path.join(tauri_icons, "32x32.png"))
    save_png(icon, 128, os.path.join(tauri_icons, "128x128.png"))
    save_png(icon, 256, os.path.join(tauri_icons, "128x128@2x.png"))
    save_png(icon, 512, os.path.join(tauri_icons, "icon.png"))

    ico_sizes = [(16, 16), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)]
    ico_path = os.path.join(tauri_icons, "icon.ico")
    icon.save(ico_path, format="ICO", sizes=ico_sizes)
    print(f"wrote {ico_path}")

    # ICNS: Pillow writes the standard 16..1024 set.
    icns_path = os.path.join(tauri_icons, "icon.icns")
    try:
        icon.save(icns_path, format="ICNS")
        print(f"wrote {icns_path}")
    except Exception as exc:
        print(f"warning: ICNS not written ({exc})", file=sys.stderr)

    save_png(icon, 384, os.path.join(ROOT, "docs", "preview-phone.png"))
    save_png(icon, 384, os.path.join(ROOT, "docs", "preview-receiver.png"))


if __name__ == "__main__":
    main()
