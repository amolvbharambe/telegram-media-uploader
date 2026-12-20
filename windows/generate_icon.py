"""Generates a crisp multi-resolution Windows AppIcon.ico matching the macOS upload icon."""
import sys
from pathlib import Path

from PIL import Image, ImageDraw


def render_base_icon(size: int = 1024) -> Image.Image:
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)

    # Rounded dark squircle background
    inset = int(size * 0.08)
    box = [inset, inset, size - inset, size - inset]
    radius = int((size - inset * 2) * 0.225)
    draw.rounded_rectangle(box, radius=radius, fill=(14, 24, 48, 255))

    # Inner vertical blue gradient circle
    circle_d = int((size - inset * 2) * 0.66)
    cx = size // 2
    cy = size // 2
    c_left = cx - circle_d // 2
    c_top = cy - circle_d // 2
    c_right = c_left + circle_d
    c_bottom = c_top + circle_d

    grad = Image.new("RGBA", (circle_d, circle_d), (0, 0, 0, 0))
    gdraw = ImageDraw.Draw(grad)
    top_rgb = (56, 184, 245)
    bot_rgb = (31, 133, 219)
    for y in range(circle_d):
        t = y / max(1, circle_d - 1)
        r = int(top_rgb[0] + (bot_rgb[0] - top_rgb[0]) * t)
        g = int(top_rgb[1] + (bot_rgb[1] - top_rgb[1]) * t)
        b = int(top_rgb[2] + (bot_rgb[2] - top_rgb[2]) * t)
        gdraw.line([(0, y), (circle_d, y)], fill=(r, g, b, 255))

    mask = Image.new("L", (circle_d, circle_d), 0)
    mdraw = ImageDraw.Draw(mask)
    mdraw.ellipse([0, 0, circle_d - 1, circle_d - 1], fill=255)
    img.paste(grad, (c_left, c_top), mask)

    # Crisp white upward upload arrow
    stroke = max(6, int(size * 0.075))
    arrow_top = int(size * 0.34)
    arrow_bot = int(size * 0.66)
    wing = int(size * 0.15)
    wing_y = arrow_top + int(wing * 0.95)

    draw.line([(cx, arrow_bot), (cx, arrow_top)], fill=(255, 255, 255, 255), width=stroke)
    draw.line([(cx - wing, wing_y), (cx, arrow_top)], fill=(255, 255, 255, 255), width=stroke)
    draw.line([(cx + wing, wing_y), (cx, arrow_top)], fill=(255, 255, 255, 255), width=stroke)

    # Round line caps/joins
    cap_r = stroke // 2
    for px, py in [(cx, arrow_bot), (cx, arrow_top), (cx - wing, wing_y), (cx + wing, wing_y)]:
        draw.ellipse([px - cap_r, py - cap_r, px + cap_r, py + cap_r], fill=(255, 255, 255, 255))

    return img


def main():
    out_path = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).parent / "AppIcon.ico"
    out_path.parent.mkdir(parents=True, exist_ok=True)
    base = render_base_icon(1024)
    sizes = [(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)]
    base.save(out_path, format="ICO", sizes=sizes)
    print(f"Generated Windows icon: {out_path}")


if __name__ == "__main__":
    main()
