#!/usr/bin/env python3
"""
Generate the raster app icons from the vector logo.

Usage:
  python3 scripts/gen_icons.py         desktop installer icons (logo.png, logo.ico, logo.icns)
  python3 scripts/gen_icons.py --all   those plus the in-app, Android TV, store and iOS images

Inputs:
  desktopApp/src/desktopMain/resources/logo.svg   the symbol, centred in a 1000 x 1000 view box
  assets/logo/wordmark.svg                        the name, for wide images

Only absolute M, C and Z path commands and circles are supported, so Pillow is the only dependency.
The Android vector drawables hold the same paths and are not generated here.
"""

import re
import sys
from pathlib import Path
from xml.etree import ElementTree

REPO_ROOT = Path(__file__).parent.parent
RESOURCES = REPO_ROOT / "desktopApp" / "src" / "desktopMain" / "resources"
SYMBOL = RESOURCES / "logo.svg"
WORDMARK = REPO_ROOT / "assets" / "logo" / "wordmark.svg"

BACKGROUND = (0x13, 0x10, 0x16, 255)
ICO_SIZES = [16, 32, 48, 64, 128, 256]
SUPERSAMPLING = 4


def flatten(path_data: str) -> list:
    """Turn M/C/Z path data into polygons."""
    polygons = []
    for command, arguments in re.findall(r"([MCZ])([^MCZ]*)", path_data):
        numbers = [float(value) for value in re.findall(r"-?[\d.]+", arguments)]
        points = list(zip(numbers[::2], numbers[1::2]))
        if command == "M":
            polygons.append(points)
        for index in range(0, len(points) - 2, 3) if command == "C" else ():
            start, (first, second, end) = polygons[-1][-1], points[index:index + 3]
            for step in range(1, 33):
                t = step / 32
                weights = (1 - t) ** 3, 3 * t * (1 - t) ** 2, 3 * t * t * (1 - t), t ** 3
                polygons[-1].append(tuple(
                    sum(weight * point[axis] for weight, point in zip(weights, (start, first, second, end)))
                    for axis in (0, 1)
                ))
    return polygons


def draw_svg(image, path: Path, left: float, top: float, width: float) -> None:
    """Composite an SVG onto an RGBA image, scaled to the given width."""
    from PIL import Image, ImageChops, ImageColor, ImageDraw

    root = ElementTree.parse(path).getroot()
    scale = width / float(root.get("viewBox").split()[2]) * SUPERSAMPLING
    offset_x, offset_y = left * SUPERSAMPLING, top * SUPERSAMPLING
    large = (image.width * SUPERSAMPLING, image.height * SUPERSAMPLING)
    for element in root:
        mask = Image.new("1", large)
        if element.tag.endswith("circle"):
            x, y, radius = (float(element.get(name)) for name in ("cx", "cy", "r"))
            box = [(x - radius) * scale + offset_x, (y - radius) * scale + offset_y,
                   (x + radius) * scale + offset_x, (y + radius) * scale + offset_y]
            ImageDraw.Draw(mask).ellipse(box, fill=1)
        else:
            for polygon in flatten(element.get("d")):
                layer = Image.new("1", large)
                points = [(x * scale + offset_x, y * scale + offset_y) for x, y in polygon]
                ImageDraw.Draw(layer).polygon(points, fill=1)
                mask = ImageChops.logical_xor(mask, layer)
        coverage = mask.convert("L").resize(image.size, Image.Resampling.BOX)
        colour = Image.new("RGBA", image.size, ImageColor.getrgb(element.get("fill")) + (255,))
        colour.putalpha(coverage)
        image.alpha_composite(colour)


def make_icon(canvas: int, shape: str = "circle", symbol: float = 0.84):
    """The symbol on a dark circle, a full-bleed square, or nothing. `symbol` is its view box size as a share of the canvas."""
    from PIL import Image, ImageDraw

    icon = Image.new("RGBA", (canvas, canvas), BACKGROUND if shape == "square" else (*BACKGROUND[:3], 0))
    if shape == "circle":
        large = canvas * SUPERSAMPLING
        mask = Image.new("L", (large, large))
        ImageDraw.Draw(mask).ellipse([0, 0, large - 1, large - 1], fill=255)
        icon.paste(BACKGROUND, (0, 0), mask.resize(icon.size, Image.Resampling.BOX))
    size = canvas * symbol
    draw_svg(icon, SYMBOL, (canvas - size) / 2, (canvas - size) / 2, size)
    return icon


def make_banner(width: int, height: int):
    """The symbol above the name, for launchers that show a wide tile."""
    from PIL import Image

    banner = Image.new("RGBA", (width, height), BACKGROUND)
    symbol, wordmark = height * 0.68, width * 0.46
    draw_svg(banner, SYMBOL, (width - symbol) / 2, height * 0.04, symbol)
    draw_svg(banner, WORDMARK, (width - wordmark) / 2, height * 0.73, wordmark)
    return banner


def write_desktop_icons() -> None:
    make_icon(512).save(RESOURCES / "logo.png")
    # Each size is drawn on its own: scaling the largest one down blurs the taskbar and tray sizes.
    icons = [make_icon(size, symbol=0.98 if size <= 32 else 0.84) for size in ICO_SIZES]
    icons[-1].save(RESOURCES / "logo.ico", sizes=[icon.size for icon in icons], append_images=icons[:-1])
    make_icon(1024).save(RESOURCES / "logo.icns")


def write_other_images() -> None:
    make_icon(512, "none", 1).save(RESOURCES / "logo_dark.png")
    make_icon(512, "none", 1).save(REPO_ROOT / "shared/src/commonMain/composeResources/drawable/logo.png")
    make_banner(320, 180).convert("RGB").save(REPO_ROOT / "androidApp/src/main/res/mipmap-xhdpi/tv_banner.png")
    for path in ("assets/ic_launcher-playstore.png", "fastlane/metadata/android/en-US/images/icon.png"):
        make_icon(512, "square").save(REPO_ROOT / path)
    make_icon(1024, "square").convert("RGB").save(REPO_ROOT / "iosApp/Assets.xcassets/AppIcon.appiconset/AppIcon.png")


def main() -> None:
    try:
        import PIL  # noqa: F401
    except ImportError as error:
        raise SystemExit("Pillow is required; install the pinned icon-generation dependency first") from error

    write_desktop_icons()
    if "--all" in sys.argv[1:]:
        write_other_images()


if __name__ == "__main__":
    main()
