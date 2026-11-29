#!/usr/bin/env python3
"""Regenerate family/res: upstream launcher icons and TV banners with a small "family" corner badge.

Run from the repo root after upstream changes its icons:  python3 family/badge-res.py
Needs Pillow and DejaVu Sans Bold. The release workflow copies family/res over app/src/main/res.
"""
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

SRC = Path("app/src/main/res")
OUT = Path("family/res")
FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
AMBER = (255, 176, 32, 255)
INK = (14, 17, 28, 255)  # the icons' own near-black background, used as the badge ring
SS = 4  # supersampling factor


def house(draw, cx, cy, s, fill):
    """A simple house glyph of half-size s centred at (cx, cy)."""
    roof = [(cx - s, cy - 0.05 * s), (cx, cy - s), (cx + s, cy - 0.05 * s)]
    draw.polygon(roof, fill=fill)
    draw.rectangle([cx - 0.68 * s, cy - 0.1 * s, cx + 0.68 * s, cy + 0.85 * s], fill=fill)
    draw.rectangle([cx - 0.2 * s, cy + 0.3 * s, cx + 0.2 * s, cy + 0.85 * s], fill=AMBER)


def badge_icon(src, dst):
    img = Image.open(src).convert("RGBA")
    w, h = img.size
    layer = Image.new("RGBA", (w * SS, h * SS), (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    r = 0.14 * w * SS  # badge radius, ~0.28 of the icon wide
    cx, cy = w * SS - 0.2 * w * SS, 0.2 * h * SS
    ring = 0.025 * w * SS
    d.ellipse([cx - r - ring, cy - r - ring, cx + r + ring, cy + r + ring], fill=INK)
    d.ellipse([cx - r, cy - r, cx + r, cy + r], fill=AMBER)
    house(d, cx, cy + 0.04 * r, 0.55 * r, INK)
    img.alpha_composite(layer.resize((w, h), Image.LANCZOS))
    save(img, dst)


def badge_banner(src, dst):
    img = Image.open(src).convert("RGBA")
    w, h = img.size
    layer = Image.new("RGBA", (w * SS, h * SS), (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    font = ImageFont.truetype(FONT, int(0.075 * h * SS))
    text = "FAMILY"
    tb = d.textbbox((0, 0), text, font=font)
    tw, th = tb[2] - tb[0], tb[3] - tb[1]
    pad_x, pad_y = 0.05 * h * SS, 0.035 * h * SS
    pw, ph = tw + 2 * pad_x, th + 2 * pad_y
    x1, y0 = w * SS - 0.06 * h * SS, 0.06 * h * SS
    x0, y1 = x1 - pw, y0 + ph
    d.rounded_rectangle([x0, y0, x1, y1], radius=ph / 2, fill=AMBER)
    d.text((x0 + pad_x - tb[0], y0 + pad_y - tb[1]), text, font=font, fill=INK)
    img.alpha_composite(layer.resize((w, h), Image.LANCZOS))
    save(img, dst)


def save(img, dst):
    dst.parent.mkdir(parents=True, exist_ok=True)
    img.convert("RGB").save(dst, optimize=True)  # upstream's PNGs are opaque RGB
    print(dst)


for src in sorted(SRC.glob("mipmap-*/ic_launcher*.png")):
    badge_icon(src, OUT / src.relative_to(SRC))
for src in sorted(SRC.glob("mipmap-*/banner*.png")):
    badge_banner(src, OUT / src.relative_to(SRC))
