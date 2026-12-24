"""Make a small copy of a tall screen image, so it can be read.

Usage: shrink.py IN.png OUT.png [--top PIXELS] [--scale DIVISOR]
  --top    keep only this many pixels from the top (default: all)
  --scale  divide width and height by this number (default 2.7)
Needs Pillow: uv run --with pillow python -I shrink.py ...
"""

import argparse

from PIL import Image

p = argparse.ArgumentParser()
p.add_argument("src")
p.add_argument("dst")
p.add_argument("--top", type=int)
p.add_argument("--scale", type=float, default=2.7)
a = p.parse_args()
im = Image.open(a.src)
if a.top:
    im = im.crop((0, 0, im.width, min(a.top, im.height)))
im.resize((int(im.width / a.scale), int(im.height / a.scale))).save(a.dst)
print(a.dst, im.size)
