#!/usr/bin/env python3
"""Generate launcher/home icons from Kang's approved v6 master artwork.

Source: ~/workspace/imagine_media/habao-reader-icon-v6-512.png
(black short hair with a slight tuft, black-framed glasses, no stubble,
light-blue shirt, dark-blue suit, holding a book; cream background).

Outputs (all inside the project):
- res/mipmap-{m,h,xh,xxh,xxxh}dpi/ic_launcher.png  legacy launcher icons
- res/drawable-nodpi/ic_launcher_foreground.png    adaptive-icon foreground
  (432px canvas; artwork scaled into the central safe zone on the same
  cream background so circle/squircle masks never crop hair or book)
- res/drawable-nodpi/habao_icon.png                home-screen header image

The dark hair/suit against the cream background keeps the figure
recognisable in e-ink grayscale.
"""
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
SRC = Path.home() / "workspace/imagine_media/habao-reader-icon-v6-512.png"
CREAM = (252, 239, 221, 255)  # sampled from the artwork corners (#FCEFDD)


def save(img, rel):
    path = ROOT / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    img.save(path, optimize=True)
    print(rel, img.size, path.stat().st_size)


def main():
    master = Image.open(SRC).convert("RGBA")
    assert master.size == (512, 512), master.size

    for density, px in [("mdpi", 48), ("hdpi", 72), ("xhdpi", 96),
                        ("xxhdpi", 144), ("xxxhdpi", 192)]:
        save(master.resize((px, px), Image.LANCZOS),
             f"res/mipmap-{density}/ic_launcher.png")

    # Adaptive foreground: 108dp canvas (432px at xxxhdpi), visible
    # viewport is the central 72dp and the guaranteed safe zone 66dp.
    # Artwork at 300px keeps hair/book inside the safe zone under any mask.
    fg = Image.new("RGBA", (432, 432), CREAM)
    art = master.resize((300, 300), Image.LANCZOS)
    fg.alpha_composite(art, ((432 - 300) // 2, (432 - 300) // 2))
    save(fg, "res/drawable-nodpi/ic_launcher_foreground.png")

    # Home header image: shown at 64dp, 256px covers xxxhdpi exactly.
    save(master.resize((256, 256), Image.LANCZOS),
         "res/drawable-nodpi/habao_icon.png")


if __name__ == "__main__":
    main()
