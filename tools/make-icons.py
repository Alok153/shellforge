"""Renders ShellForge's launcher assets from the same geometry as the vector drawables.

The canonical icon lives in app/src/main/res/drawable/ic_launcher_{background,foreground,
monochrome}.xml. Android 8+ uses those vectors for the adaptive icon; this script keeps the
density-specific PNG fallbacks in sync for older launchers, icon packs and README tooling:

  - mipmap-*/ic_launcher_foreground.png   transparent adaptive foreground (108dp canvas)
  - mipmap-*/ic_launcher_monochrome.png   themed silhouette, prompt carved out
  - mipmap-*/ic_launcher.png              legacy square icon
  - mipmap-*/ic_launcher_round.png        legacy round icon
  - tools/brand/icon-512.png              store/README preview

Art direction: obsidian field, amber top plate, orange anvil, a spark off the strike, and a
carved >_ prompt. Keep the geometry in sync with the vectors if the mark changes.

    python3 tools/make-icons.py
"""
import os

from PIL import Image, ImageDraw

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "app", "src", "main", "res")
BRAND = os.path.join(ROOT, "tools", "brand")

DENSITIES = {"mdpi": 1.0, "hdpi": 1.5, "xhdpi": 2.0, "xxhdpi": 3.0, "xxxhdpi": 4.0}
LEGACY_DP = 48
CANVAS_DP = 108
SS = 4  # supersampling for clean edges

OBSIDIAN = (11, 11, 13, 255)
PLATE = (255, 159, 67, 255)
BODY = (255, 107, 26, 255)
WHITE = (255, 255, 255, 255)

# Geometry from ic_launcher_foreground.xml (108x108 viewport).
PLATE_POLY = [(21, 38), (29, 33), (74, 33), (77, 36), (77, 41), (39, 41), (31, 43)]
BODY_TOP_POLY = [(34, 41), (70, 41), (70, 55), (64, 55), (64, 56), (40, 56),
                 (40, 55), (34, 55)]
BODY_LOWER_POLY = [(40, 56), (64, 56), (62, 62), (64, 65), (66, 66), (75, 66),
                   (75, 76), (33, 76), (33, 66), (42, 66), (44, 65), (46, 62)]
SCREEN = (39, 43, 64, 53)
SCREEN_RADIUS = 1.2
STAR = [(70, 24), (73, 28), (78, 29), (73, 30), (70, 35), (67, 30), (62, 29), (67, 28)]
CHIP_SMALL = [(61, 27), (63, 29), (61, 31), (59, 29)]
CHIP_TINY = [(80, 39), (82, 41), (80, 43), (78, 41)]

PROMPT = ([(46, 45), (50, 48), (46, 51)], [(52, 51), (59, 51)])
PROMPT_WIDTH = 2.8


def scaled(points, factor):
    return [(x * factor, y * factor) for x, y in points]


def thick_line(draw, points, factor, colour):
    width = max(1, round(PROMPT_WIDTH * factor))
    draw.line(scaled(points, factor), fill=colour, width=width, joint="curve")
    radius = width / 2
    for x, y in points:
        cx, cy = x * factor, y * factor
        draw.ellipse((cx - radius, cy - radius, cx + radius, cy + radius), fill=colour)


def draw_foreground(size, factor):
    image = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)
    draw.polygon(scaled(STAR, factor), fill=PLATE)
    draw.polygon(scaled(CHIP_SMALL, factor), fill=BODY)
    draw.polygon(scaled(CHIP_TINY, factor), fill=PLATE)
    draw.polygon(scaled(PLATE_POLY, factor), fill=PLATE)
    draw.polygon(scaled(BODY_TOP_POLY, factor), fill=BODY)
    draw.polygon(scaled(BODY_LOWER_POLY, factor), fill=BODY)
    left, top, right, bottom = (v * factor for v in SCREEN)
    draw.rounded_rectangle(
        (left, top, right, bottom),
        radius=max(1, round(SCREEN_RADIUS * factor)),
        fill=OBSIDIAN,
    )
    for points in PROMPT:
        thick_line(draw, points, factor, PLATE)
    return image


def monochrome_mask(size, factor):
    mask = Image.new("L", (size, size), 0)
    draw = ImageDraw.Draw(mask)
    draw.polygon(scaled(STAR, factor), fill=255)
    draw.polygon(scaled(CHIP_SMALL, factor), fill=255)
    draw.polygon(scaled(CHIP_TINY, factor), fill=255)
    draw.polygon(scaled(PLATE_POLY, factor), fill=255)
    draw.polygon(scaled(BODY_TOP_POLY, factor), fill=255)
    draw.polygon(scaled(BODY_LOWER_POLY, factor), fill=255)
    for points in PROMPT:
        thick_line(draw, points, factor, 0)
    return mask


def downsample(image, size):
    return image.resize((size, size), Image.LANCZOS)


def legacy_icon(px, round_mask):
    big = round(px * SS)
    factor = big / CANVAS_DP
    canvas = Image.new("RGBA", (big, big), OBSIDIAN)
    canvas.alpha_composite(draw_foreground(big, factor))
    if round_mask:
        mask = Image.new("L", (big, big), 0)
        ImageDraw.Draw(mask).ellipse((0, 0, big - 1, big - 1), fill=255)
        canvas.putalpha(mask)
    return downsample(canvas, px)


def main():
    os.makedirs(BRAND, exist_ok=True)
    for density, scale in DENSITIES.items():
        folder = os.path.join(RES, f"mipmap-{density}")
        os.makedirs(folder, exist_ok=True)

        layer_px = round(CANVAS_DP * scale)
        big = layer_px * SS
        factor = big / CANVAS_DP

        foreground = downsample(draw_foreground(big, factor), layer_px)
        foreground.save(os.path.join(folder, "ic_launcher_foreground.png"), optimize=True)

        mask = monochrome_mask(big, factor)
        alpha = downsample(mask, layer_px)
        mono = Image.merge("RGBA", (
            Image.new("L", (layer_px, layer_px), 255),
            Image.new("L", (layer_px, layer_px), 255),
            Image.new("L", (layer_px, layer_px), 255),
            alpha,
        ))
        mono.save(os.path.join(folder, "ic_launcher_monochrome.png"), optimize=True)

        legacy_px = round(LEGACY_DP * scale)
        legacy_icon(legacy_px, round_mask=False).save(
            os.path.join(folder, "ic_launcher.png"), optimize=True)
        legacy_icon(legacy_px, round_mask=True).save(
            os.path.join(folder, "ic_launcher_round.png"), optimize=True)
        print(f"  mipmap-{density}: {layer_px}px layers, {legacy_px}px legacy")

    preview = legacy_icon(512, round_mask=False)
    preview.save(os.path.join(BRAND, "icon-512.png"), optimize=True)
    print("  tools/brand/icon-512.png: 512px")


if __name__ == "__main__":
    main()
