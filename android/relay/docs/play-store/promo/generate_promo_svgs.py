#!/usr/bin/env python3
"""Generate Google Play Store promotional SVGs and PNGs for HawkNet Relay.

Composites up-to-date Android emulator screenshots from docs/play-store/screenshots/
into Red Hawk Robotics (FRC Team 2713) motorsport-styled Play Store assets.

Follows FRC2713/hawk-brand (pinned commit 5e7e99ed61cb263f0626428bae1e26e73598a6c0):
- Exact palette from brand/tokens.json + dark surface ramp from docs/BRANDING.md
- Unmodified vector marks (2713-white.svg, wing-single-white.svg) with >= 0.5H clear space
- Self-hosted @font-face WOFF2 data URIs (zero network requests)
- 10-degree right-leaning motorsport angled cuts
- Canonical vocabulary from GLOSSARY.md
"""

from __future__ import annotations

import base64
import math
import subprocess
from pathlib import Path
from xml.sax.saxutils import escape

PROMO_DIR = Path(__file__).resolve().parent
PLAY_STORE_DIR = PROMO_DIR.parent
SCREENSHOTS_DIR = PLAY_STORE_DIR / "screenshots"
RELAY_DIR = PROMO_DIR.parents[2]
# hawk-brand is a sibling checkout of the hawk-net repo root.
HAWK_BRAND_DIR = PROMO_DIR.parents[5] / "hawk-brand"
FONTS_DIR = HAWK_BRAND_DIR / "assets" / "fonts"
CHROME_BIN = Path("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome")

# Palette tokens (hawk-brand/brand/tokens.json + docs/BRANDING.md)
TRUE_RED = "#BA0C2F"
TONE_RED = "#C91F43"
CHARCOAL = "#333333"
BLACK = "#000000"
COOL_GREY_7 = "#A3A19E"
LIGHT_GREY = "#F2F2F2"
WHITE = "#FFFFFF"
LIGHT_TEAL = "#5FC7BA"

# Approved dark-mode surface ramp (docs/BRANDING.md)
DARK_PAGE = "#141414"
DARK_CARD = "#1E1E1E"
DARK_CALLOUT = "#2A2A2A"

# 10-degree right-leaning cut slope: dx = dy * tan(10 deg)
TAN_10 = math.tan(math.radians(10.0))

# Exact unmodified artwork paths from hawk-brand/assets/logos/2713-white.svg
# Original viewBox="0 0 849.61 247.09"
MARK_2713_VIEWBOX = "0 0 849.61 247.09"
MARK_2713_PATHS = """
  <g>
    <path d="M825.12,192.3c-5.11,27.91-33.56,52.63-62.64,54.78l-173.86-.02,13.14-73.86,152.44.02,3.74-20.38h-70.04s9.89-57.74,9.89-57.74l144.27.02c-1.77,11.41-11.97,21.13-20.72,28.66,7.27,9.51,13.03,18,10.88,29.73l-7.1,38.79Z"/>
    <path d="M849.39,51.38l-3.5,22.51-226.77-.02L632.25,0l174.28.04c26.64,2.3,45.31,24.48,42.86,51.35Z"/>
  </g>
  <g>
    <polygon points="568.66 247.09 494.26 247.05 521.18 94.7 595.6 94.71 568.66 247.09"/>
    <polygon points="598.86 73.86 524.42 73.89 537.92 .01 612.32 .02 598.86 73.86"/>
  </g>
  <g>
    <polygon points="463.78 73.87 277.31 73.88 290.49 0 517.2 .03 463.78 73.87"/>
    <polygon points="337.69 247.09 246.84 247.03 357.22 94.67 448.53 94.8 337.69 247.09"/>
  </g>
  <g>
    <path d="M0,247.07l.22-4.18,16.53-92.78c5.11-28.69,35.89-54.76,62.43-54.8l173.88-.24c-3.88,29.4-35.24,57.46-63.48,57.53l-99.06.24-3.48,20.35h152.43s-13.17,73.87-13.17,73.87H0Z"/>
    <path d="M260.4,49.68c-.49,8.59-2.22,16.13-3.7,24.2H30.13S43.11.03,43.11.03h173.52c26.17,1.71,45.28,23.13,43.78,49.65Z"/>
  </g>
""".strip()

# Exact unmodified artwork paths from hawk-brand/assets/logos/wing-single-white.svg
# Original viewBox="0 0 1041.46 331.42"
MARK_WING_VIEWBOX = "0 0 1041.46 331.42"
MARK_WING_PATHS = """
  <path d="M0,.02c126.56,108.48,334.91,99.9,495.88,99.9h540.53l3.92-22.22c.75-4.38,1.13-8.81,1.12-13.26.36-17.17-5.84-33.18-18.11-45.2C1011.08,6.87,991.89-.44,974.48.02H0Z"/>
  <path d="M245.42,125.2c90.87,77.91,193.93,77.91,324.29,78.24h81.73l14.37-78.24H245.42Z"/>
  <path d="M450.8,231.89c85,59.87,148.97,83.71,177.98,93.07l17.09-91.26-195.07-1.81Z"/>
  <path d="M660.77,331.42h108.57l22.59-126.23h115.98l-21.85,126.23h108.57l21.66-126.23v-5.6c-1.12-12.35-6.31-23.97-14.75-33.05,13.45-9.34,25.13-25.56,29.82-41.25h-332.74l-37.85,206.13h0Z"/>
""".strip()

FONT_SPECS = {
    "barlow-condensed-700i": (
        "Barlow Condensed",
        700,
        "italic",
        "barlow-condensed-latin-700-italic.woff2",
    ),
    "barlow-700i": ("Barlow", 700, "italic", "barlow-latin-700-italic.woff2"),
    "barlow-700": ("Barlow", 700, "normal", "barlow-latin-700-normal.woff2"),
    "barlow-600": ("Barlow", 600, "normal", "barlow-latin-600-normal.woff2"),
    "open-sans-400": ("Open Sans", 400, "normal", "open-sans-latin-400-normal.woff2"),
    "open-sans-600": ("Open Sans", 600, "normal", "open-sans-latin-600-normal.woff2"),
    "roboto-mono-400": (
        "Roboto Mono",
        400,
        "normal",
        "roboto-mono-latin-400-normal.woff2",
    ),
    "roboto-mono-700": (
        "Roboto Mono",
        700,
        "normal",
        "roboto-mono-latin-700-normal.woff2",
    ),
}


def build_font_css(keys: list[str]) -> str:
    rules: list[str] = []
    for key in keys:
        family, weight, style, filename = FONT_SPECS[key]
        font_path = FONTS_DIR / filename
        if font_path.exists():
            b64 = base64.b64encode(font_path.read_bytes()).decode("ascii")
            src = f"url('data:font/woff2;base64,{b64}') format('woff2')"
            rules.append(
                f"@font-face {{ font-family: '{family}'; font-weight: {weight}; "
                f"font-style: {style}; src: {src}; }}"
            )
    return "\n    ".join(rules)


def png_data_uri(path: Path) -> str:
    b64 = base64.b64encode(path.read_bytes()).decode("ascii")
    return f"data:image/png;base64,{b64}"


def mark_2713(x: float, y: float, height: float, fill: str = WHITE) -> str:
    """Place the unmodified 2713 numeral mark at (x, y) with given height."""
    width = height * (849.61 / 247.09)
    return (
        f'<svg x="{x:.2f}" y="{y:.2f}" width="{width:.2f}" height="{height:.2f}" '
        f'viewBox="{MARK_2713_VIEWBOX}" fill="{fill}">\n'
        f"{MARK_2713_PATHS}\n"
        f"</svg>"
    )


def mark_wing(x: float, y: float, width: float, fill: str = WHITE) -> str:
    """Place the unmodified single-wing R mark at (x, y) with given width."""
    height = width * (331.42 / 1041.46)
    return (
        f'<svg x="{x:.2f}" y="{y:.2f}" width="{width:.2f}" height="{height:.2f}" '
        f'viewBox="{MARK_WING_VIEWBOX}" fill="{fill}">\n'
        f"{MARK_WING_PATHS}\n"
        f"</svg>"
    )


def relay_emblem(cx: float, cy: float, scale: float = 1.0) -> str:
    """HawkNet Relay emblem: unmodified white wing-single R + Light Teal mesh constellation."""
    wing_w = 420.0
    wing_x = -wing_w / 2.0
    wing_y = 22.0

    p_left = (-114, -76)
    p_top = (-12, -142)
    p_bot = (12, -32)
    p_right = (102, -110)

    edges = [
        (p_left, p_top),
        (p_left, p_bot),
        (p_top, p_bot),
        (p_top, p_right),
        (p_bot, p_right),
    ]
    edge_svg = "\n    ".join(
        f'<line x1="{a[0]}" y1="{a[1]}" x2="{b[0]}" y2="{b[1]}" '
        f'stroke="{LIGHT_TEAL}" stroke-width="14" stroke-linecap="round"/>'
        for a, b in edges
    )
    return f"""
  <g transform="translate({cx:.2f}, {cy:.2f}) scale({scale:.4f})">
    {edge_svg}
    <circle cx="{p_left[0]}" cy="{p_left[1]}" r="22" fill="{LIGHT_TEAL}"/>
    <circle cx="{p_top[0]}" cy="{p_top[1]}" r="22" fill="{LIGHT_TEAL}"/>
    <circle cx="{p_bot[0]}" cy="{p_bot[1]}" r="22" fill="{LIGHT_TEAL}"/>
    <circle cx="{p_right[0]}" cy="{p_right[1]}" r="26" fill="{LIGHT_TEAL}"/>
    <circle cx="{p_right[0]}" cy="{p_right[1]}" r="11" fill="{WHITE}"/>
    {mark_wing(wing_x, wing_y, wing_w, WHITE)}
  </g>
""".strip()


def status_chiclet(
    x: float,
    y: float,
    text: str,
    width: float,
    height: float = 34.0,
    bg: str = LIGHT_TEAL,
    fg: str = CHARCOAL,
    font_size: float = 16.0,
) -> str:
    """Brand status chiclet: square corners, Barlow Bold uppercase, high-contrast text."""
    safe_text = escape(text)
    return f"""
  <g>
    <rect x="{x:.1f}" y="{y:.1f}" width="{width:.1f}" height="{height:.1f}" fill="{bg}"/>
    <text x="{x + width / 2:.1f}" y="{y + height * 0.68:.1f}" text-anchor="middle"
          font-family="'Barlow', sans-serif" font-weight="700" font-size="{font_size:.1f}"
          letter-spacing="1.4" fill="{fg}">{safe_text}</text>
  </g>
""".strip()


def framed_screenshot(
    screenshot_name: str,
    cx: float,
    y: float,
    screen_w: float,
    clip_id: str,
    bezel: float = 13.0,
    border_color: str = CHARCOAL,
    accent_glow: str | None = None,
) -> tuple[str, float]:
    """Render an authentic Android phone bezel framing a real 1080x2400 emulator screenshot.

    Returns (svg_markup, total_outer_height).
    """
    screen_h = screen_w * (2400.0 / 1080.0)
    outer_w = screen_w + 2 * bezel
    outer_h = screen_h + 2 * bezel
    x = cx - outer_w / 2.0
    sx, sy = x + bezel, y + bezel
    outer_r = max(32.0, screen_w * 0.085)
    inner_r = max(24.0, outer_r - bezel * 0.72)

    img_uri = png_data_uri(SCREENSHOTS_DIR / screenshot_name)
    glow_svg = (
        f'<rect x="{x - 3:.1f}" y="{y - 3:.1f}" width="{outer_w + 6:.1f}" height="{outer_h + 6:.1f}" '
        f'rx="{outer_r + 3:.1f}" fill="none" stroke="{accent_glow}" stroke-width="2" opacity="0.35"/>'
        if accent_glow
        else ""
    )

    markup = f"""
  <defs>
    <clipPath id="{clip_id}">
      <rect x="{sx:.1f}" y="{sy:.1f}" width="{screen_w:.1f}" height="{screen_h:.1f}" rx="{inner_r:.1f}"/>
    </clipPath>
    <filter id="{clip_id}_shadow" x="-18%" y="-8%" width="136%" height="122%">
      <feDropShadow dx="0" dy="24" stdDeviation="26" flood-color="#000000" flood-opacity="0.62"/>
    </filter>
  </defs>
  <g filter="url(#{clip_id}_shadow)">
    {glow_svg}
    <!-- Side hardware buttons -->
    <rect x="{x + outer_w - 1:.1f}" y="{y + outer_h * 0.22:.1f}" width="4" height="72" rx="2" fill="{CHARCOAL}"/>
    <rect x="{x + outer_w - 1:.1f}" y="{y + outer_h * 0.33:.1f}" width="4" height="118" rx="2" fill="{CHARCOAL}"/>
    <!-- Outer device body -->
    <rect x="{x:.1f}" y="{y:.1f}" width="{outer_w:.1f}" height="{outer_h:.1f}" rx="{outer_r:.1f}"
          fill="#090909" stroke="{border_color}" stroke-width="3"/>
    <!-- Live emulator screenshot -->
    <image x="{sx:.1f}" y="{sy:.1f}" width="{screen_w:.1f}" height="{screen_h:.1f}"
           href="{img_uri}" preserveAspectRatio="xMidYMid slice" clip-path="url(#{clip_id})"/>
    <!-- Subtle glass rim -->
    <rect x="{sx:.1f}" y="{sy:.1f}" width="{screen_w:.1f}" height="{screen_h:.1f}" rx="{inner_r:.1f}"
          fill="none" stroke="#FFFFFF" stroke-opacity="0.08" stroke-width="1.5"/>
  </g>
"""
    return markup, outer_h


def telemetry_strip(y: float, items: list[tuple[str, str, str]]) -> str:
    """Three-column telemetry proof bar at bottom of vertical promo slides."""
    x = 72.0
    w = 936.0
    h = 128.0
    col_w = w / len(items)
    parts = [
        f'<g transform="translate({x:.1f}, {y:.1f})">',
        f'  <rect x="0" y="0" width="{w:.1f}" height="{h:.1f}" rx="14" fill="{DARK_CARD}" stroke="{CHARCOAL}" stroke-width="1.5"/>',
    ]
    for idx, (val, label, color) in enumerate(items):
        cx = col_w * (idx + 0.5)
        if idx > 0:
            dx = col_w * idx
            parts.append(
                f'  <line x1="{dx:.1f}" y1="22" x2="{dx:.1f}" y2="{h - 22:.1f}" stroke="{CHARCOAL}" stroke-width="1.5"/>'
            )
        is_numeric = any(ch.isdigit() for ch in val)
        val_font = "'Roboto Mono', monospace" if is_numeric else "'Barlow', sans-serif"
        parts.append(
            f'  <text x="{cx:.1f}" y="64" text-anchor="middle" font-family="{val_font}" '
            f'font-weight="700" font-size="38" fill="{color}">{escape(val)}</text>'
        )
        parts.append(
            f'  <text x="{cx:.1f}" y="100" text-anchor="middle" font-family="\'Barlow\', sans-serif" '
            f'font-weight="600" font-size="16" letter-spacing="1.2" fill="{COOL_GREY_7}">{escape(label)}</text>'
        )
    parts.append("</g>")
    return "\n".join(parts)


# ---------------------------------------------------------------------------
# 1. App Icon (512 x 512)
# ---------------------------------------------------------------------------
def build_app_icon() -> str:
    return f"""<?xml version="1.0" encoding="UTF-8"?>
<svg xmlns="http://www.w3.org/2000/svg" width="512" height="512" viewBox="0 0 512 512" role="img" aria-label="HawkNet Relay App Icon">
  <rect width="512" height="512" fill="{TRUE_RED}"/>
  {relay_emblem(256, 264, scale=0.98)}
</svg>
"""


# ---------------------------------------------------------------------------
# 2. Feature Graphic (1024 x 500)
# ---------------------------------------------------------------------------
def build_feature_graphic() -> str:
    font_css = build_font_css(
        [
            "barlow-condensed-700i",
            "barlow-700",
            "barlow-600",
            "open-sans-400",
            "open-sans-600",
            "roboto-mono-400",
            "roboto-mono-700",
        ]
    )
    cut_bot_x = 618.0
    cut_top_x = cut_bot_x + 500.0 * TAN_10
    stripe_w = 11.0
    emblem_cx, emblem_cy = 836.0, 250.0

    return f"""<?xml version="1.0" encoding="UTF-8"?>
<svg xmlns="http://www.w3.org/2000/svg" width="1024" height="500" viewBox="0 0 1024 500" role="img" aria-label="HawkNet Relay — Offline BLE Relay Peer for FRC Scouting">
  <defs>
    <style>
    {font_css}
    </style>
    <clipPath id="redPanelClip">
      <polygon points="{cut_top_x:.1f},0 1024,0 1024,500 {cut_bot_x:.1f},500"/>
    </clipPath>
  </defs>

  <rect width="1024" height="500" fill="{DARK_PAGE}"/>
  <polygon points="{cut_top_x:.1f},0 1024,0 1024,500 {cut_bot_x:.1f},500" fill="{TRUE_RED}"/>

  <g clip-path="url(#redPanelClip)" fill="none" stroke="{TONE_RED}" stroke-width="2.5">
    <circle cx="{emblem_cx:.1f}" cy="{emblem_cy:.1f}" r="145"/>
    <circle cx="{emblem_cx:.1f}" cy="{emblem_cy:.1f}" r="205"/>
    <circle cx="{emblem_cx:.1f}" cy="{emblem_cy:.1f}" r="265"/>
  </g>

  <polygon points="{cut_top_x - stripe_w:.1f},0 {cut_top_x:.1f},0 {cut_bot_x:.1f},500 {cut_bot_x - stripe_w:.1f},500" fill="{LIGHT_TEAL}"/>

  {relay_emblem(emblem_cx, emblem_cy + 12, scale=0.66)}

  {mark_2713(60, 44, 34, WHITE)}
  {status_chiclet(204, 46, "OFFLINE BLE RELAY PEER", 224, 30, LIGHT_TEAL, CHARCOAL, 14.5)}

  <text x="58" y="186" font-family="'Barlow Condensed', sans-serif" font-weight="700"
        font-style="italic" font-size="96" letter-spacing="1.5" fill="{WHITE}">HAWKNET RELAY</text>

  <text x="60" y="238" font-family="'Open Sans', sans-serif" font-weight="400"
        font-size="20.5" fill="{LIGHT_GREY}">No internet. No QR codes. Fully automatic. Fully private.</text>

  <g transform="translate(60, 276)">
    <rect x="0" y="0" width="160" height="78" rx="8" fill="{DARK_CARD}" stroke="{CHARCOAL}" stroke-width="1.5"/>
    <rect x="0" y="0" width="4" height="78" rx="2" fill="{TRUE_RED}"/>
    <text x="18" y="38" font-family="'Roboto Mono', monospace" font-weight="700" font-size="24" fill="{WHITE}">0 KB</text>
    <text x="18" y="62" font-family="'Barlow', sans-serif" font-weight="600" font-size="14" letter-spacing="0.8" fill="{COOL_GREY_7}">INTERNET USED</text>

    <rect x="174" y="0" width="186" height="78" rx="8" fill="{DARK_CARD}" stroke="{CHARCOAL}" stroke-width="1.5"/>
    <rect x="174" y="0" width="4" height="78" rx="2" fill="{LIGHT_TEAL}"/>
    <text x="192" y="38" font-family="'Roboto Mono', monospace" font-weight="700" font-size="24" fill="{LIGHT_TEAL}">AES-256</text>
    <text x="192" y="62" font-family="'Barlow', sans-serif" font-weight="600" font-size="14" letter-spacing="0.8" fill="{COOL_GREY_7}">BLIND ENVELOPES</text>

    <rect x="374" y="0" width="150" height="78" rx="8" fill="{DARK_CARD}" stroke="{CHARCOAL}" stroke-width="1.5"/>
    <rect x="374" y="0" width="4" height="78" rx="2" fill="{LIGHT_TEAL}"/>
    <text x="392" y="38" font-family="'Roboto Mono', monospace" font-weight="700" font-size="24" fill="{WHITE}">32 MB</text>
    <text x="392" y="62" font-family="'Barlow', sans-serif" font-weight="600" font-size="14" letter-spacing="0.8" fill="{COOL_GREY_7}">RELAY BUFFER</text>
  </g>

  <g transform="translate(60, 392)">
    <rect x="0" y="0" width="4" height="54" fill="{LIGHT_TEAL}"/>
    <text x="18" y="22" font-family="'Open Sans', sans-serif" font-weight="600" font-size="18" fill="{LIGHT_GREY}">From the makers of QRScout</text>
    <text x="18" y="47" font-family="'Barlow', sans-serif" font-weight="600" font-size="15" letter-spacing="1.2" fill="{COOL_GREY_7}">OPEN SOURCE · RED HAWK ROBOTICS · FRC TEAM 2713</text>
  </g>
</svg>
"""


# ---------------------------------------------------------------------------
# Shared vertical slide chrome (1080 x 1920)
# ---------------------------------------------------------------------------
def slide_shell(
    aria_label: str,
    step_chiclet: str,
    chiclet_w: float,
    headline_1: str,
    headline_2: str,
    subhead_1: str,
    subhead_2: str,
    body_svg: str,
) -> str:
    font_css = build_font_css(
        [
            "barlow-condensed-700i",
            "barlow-700i",
            "barlow-700",
            "barlow-600",
            "open-sans-400",
            "open-sans-600",
            "roboto-mono-400",
            "roboto-mono-700",
        ]
    )
    cut_x1 = 760.0
    cut_x2 = cut_x1 + 110.0 * TAN_10
    return f"""<?xml version="1.0" encoding="UTF-8"?>
<svg xmlns="http://www.w3.org/2000/svg" width="1080" height="1920" viewBox="0 0 1080 1920" role="img" aria-label="{escape(aria_label)}">
  <defs>
    <style>
    {font_css}
    </style>
  </defs>

  <rect width="1080" height="1920" fill="{DARK_PAGE}"/>

  <!-- Subtle architectural backdrop accent -->
  <circle cx="540" cy="1080" r="460" fill="none" stroke="{CHARCOAL}" stroke-width="1.5" opacity="0.28"/>
  <circle cx="540" cy="1080" r="340" fill="none" stroke="{CHARCOAL}" stroke-width="1.5" opacity="0.22"/>

  <!-- Top motorsport accent bar -->
  <rect x="0" y="0" width="1080" height="16" fill="{TRUE_RED}"/>
  <polygon points="{cut_x2:.1f},0 1080,0 1080,108 {cut_x1:.1f},108" fill="{TRUE_RED}"/>
  <polygon points="{cut_x2 - 10:.1f},0 {cut_x2:.1f},0 {cut_x1:.1f},108 {cut_x1 - 10:.1f},108" fill="{LIGHT_TEAL}"/>

  <!-- Top-right 2713 mark on flat True Red tab -->
  {mark_2713(868, 37, 34, WHITE)}

  <!-- Step chiclet -->
  {status_chiclet(72, 84, step_chiclet, chiclet_w, 40, LIGHT_TEAL, CHARCOAL, 18.0)}

  <!-- Display headline -->
  <text x="70" y="218" font-family="'Barlow Condensed', sans-serif" font-weight="700"
        font-style="italic" font-size="94" letter-spacing="1.5" fill="{WHITE}">{escape(headline_1)}</text>
  <text x="70" y="310" font-family="'Barlow Condensed', sans-serif" font-weight="700"
        font-style="italic" font-size="94" letter-spacing="1.5" fill="{WHITE}">{escape(headline_2)}</text>

  <!-- Subhead -->
  <text x="72" y="370" font-family="'Open Sans', sans-serif" font-weight="400"
        font-size="29" fill="{LIGHT_GREY}">{escape(subhead_1)}</text>
  <text x="72" y="410" font-family="'Open Sans', sans-serif" font-weight="400"
        font-size="29" fill="{COOL_GREY_7}">{escape(subhead_2)}</text>

  <!-- Main visual content -->
  {body_svg}

  <!-- Bottom footer bar -->
  <line x1="72" y1="1818" x2="1008" y2="1818" stroke="{CHARCOAL}" stroke-width="2"/>
  <text x="72" y="1868" font-family="'Barlow', sans-serif" font-weight="700" font-size="22"
        letter-spacing="1.2" fill="{LIGHT_GREY}">HAWKNET RELAY</text>
  <text x="1008" y="1868" text-anchor="end" font-family="'Open Sans', sans-serif" font-weight="600"
        font-size="20" fill="{COOL_GREY_7}">From the makers of QRScout · Red Hawk Robotics (FRC 2713)</text>
</svg>
"""


# ---------------------------------------------------------------------------
# 3. Slide 01: Venue Mesh + Live Dashboard Screenshot (1080 x 1920)
# ---------------------------------------------------------------------------
def build_slide_01() -> str:
    phone_svg, _ = framed_screenshot(
        "01-dashboard.png",
        cx=540.0,
        y=462.0,
        screen_w=516.0,
        clip_id="slide1LivePhone",
        accent_glow=TRUE_RED,
    )
    strip_svg = telemetry_strip(
        1654.0,
        [
            ("BLE 5", "OFFLINE MESH", WHITE),
            ("AES-256", "END-TO-END", LIGHT_TEAL),
            ("32 MB", "RELAY BUFFER", WHITE),
        ],
    )
    return slide_shell(
        aria_label="HawkNet Relay — Expand the Venue Mesh",
        step_chiclet="01 · OFFLINE BLE MESH",
        chiclet_w=246,
        headline_1="EXPAND THE",
        headline_2="VENUE MESH",
        subhead_1="No internet. No QR codes. Fully automatic. Fully private.",
        subhead_2="Turn mentor phones or pit tablets into offline BLE Relay Peers.",
        body_svg=phone_svg + "\n" + strip_svg,
    )


# ---------------------------------------------------------------------------
# 4. Slide 02: Zero-Knowledge Privacy + Live Privacy Sheet Screenshot
# ---------------------------------------------------------------------------
def build_slide_02() -> str:
    phone_svg, _ = framed_screenshot(
        "02-privacy-sheet.png",
        cx=540.0,
        y=462.0,
        screen_w=516.0,
        clip_id="slide2LivePhone",
        accent_glow=LIGHT_TEAL,
    )
    strip_svg = telemetry_strip(
        1654.0,
        [
            ("0", "INTERNET ACCESS", WHITE),
            ("0", "CHANNEL KEYS", LIGHT_TEAL),
            ("24h", "AUTO EXPIRY", WHITE),
        ],
    )
    return slide_shell(
        aria_label="HawkNet Relay — Zero Internet, Zero Keys",
        step_chiclet="02 · ZERO-KNOWLEDGE PRIVACY",
        chiclet_w=320,
        headline_1="ZERO INTERNET.",
        headline_2="ZERO KEYS.",
        subhead_1="Holds and forwards opaque AES-256-GCM Envelopes.",
        subhead_2="Your phone helps every team without reading any team's data.",
        body_svg=phone_svg + "\n" + strip_svg,
    )


# ---------------------------------------------------------------------------
# 5. Slide 03: Pocket Mode & Controls + Live Settings Screenshot
# ---------------------------------------------------------------------------
def build_slide_03() -> str:
    phone_svg, _ = framed_screenshot(
        "05-settings-sheet.png",
        cx=540.0,
        y=462.0,
        screen_w=516.0,
        clip_id="slide3LivePhone",
        accent_glow=LIGHT_TEAL,
    )
    strip_svg = telemetry_strip(
        1654.0,
        [
            ("20%", "BATTERY FLOOR", WHITE),
            ("0", "WAKE LOCKS", LIGHT_TEAL),
            ("1-TAP", "STOP CONTROL", WHITE),
        ],
    )
    return slide_shell(
        aria_label="HawkNet Relay — Built for Your Pocket",
        step_chiclet="03 · POCKET MODE",
        chiclet_w=204,
        headline_1="BUILT FOR",
        headline_2="YOUR POCKET",
        subhead_1="Lock your phone and watch the matches—relaying runs quietly.",
        subhead_2="Smart battery protection pauses and resumes automatically.",
        body_svg=phone_svg + "\n" + strip_svg,
    )


# ---------------------------------------------------------------------------
# 6. Slide 04: Dedicated Station Mode + Live OLED Ambient Screenshot
# ---------------------------------------------------------------------------
def build_slide_04() -> str:
    phone_svg, _ = framed_screenshot(
        "04-station-mode.png",
        cx=540.0,
        y=462.0,
        screen_w=516.0,
        clip_id="slide4LivePhone",
        border_color=COOL_GREY_7,
        accent_glow=LIGHT_TEAL,
    )
    strip_svg = telemetry_strip(
        1654.0,
        [
            ("BACKBONE", "RELAY ROLE", LIGHT_TEAL),
            ("#000000", "OLED AMBIENT", WHITE),
            ("ALL DAY", "BURN-IN SAFE", WHITE),
        ],
    )
    return slide_shell(
        aria_label="HawkNet Relay — Dedicated Station Mode",
        step_chiclet="04 · PIT & STANDS BACKBONE",
        chiclet_w=296,
        headline_1="DEDICATED",
        headline_2="STATION MODE",
        subhead_1="Turn a spare plugged-in phone or tablet into a venue backbone.",
        subhead_2="Glanceable OLED telemetry engineered for full competition days.",
        body_svg=phone_svg + "\n" + strip_svg,
    )


# ---------------------------------------------------------------------------
# 7. Landscape / Tablet Promo Banner (1920 x 1080) with Live App Screens
# ---------------------------------------------------------------------------
def build_tablet_banner() -> str:
    font_css = build_font_css(
        [
            "barlow-condensed-700i",
            "barlow-700i",
            "barlow-700",
            "barlow-600",
            "open-sans-400",
            "open-sans-600",
            "roboto-mono-400",
            "roboto-mono-700",
        ]
    )
    cut_bot_x = 1040.0
    cut_top_x = cut_bot_x + 1080.0 * TAN_10
    stripe_w = 18.0

    # Two real emulator screenshots framed on the right True Red panel
    back_phone, _ = framed_screenshot(
        "04-station-mode.png",
        cx=1654.0,
        y=190.0,
        screen_w=334.0,
        clip_id="bannerBackPhone",
        bezel=10.0,
        border_color=CHARCOAL,
    )
    front_phone, _ = framed_screenshot(
        "01-dashboard.png",
        cx=1380.0,
        y=110.0,
        screen_w=368.0,
        clip_id="bannerFrontPhone",
        bezel=11.0,
        border_color=CHARCOAL,
    )

    return f"""<?xml version="1.0" encoding="UTF-8"?>
<svg xmlns="http://www.w3.org/2000/svg" width="1920" height="1080" viewBox="0 0 1920 1080" role="img" aria-label="HawkNet Relay — Offline BLE Venue Mesh Banner">
  <defs>
    <style>
    {font_css}
    </style>
    <clipPath id="bannerRedClip">
      <polygon points="{cut_top_x:.1f},0 1920,0 1920,1080 {cut_bot_x:.1f},1080"/>
    </clipPath>
  </defs>

  <rect width="1920" height="1080" fill="{DARK_PAGE}"/>
  <polygon points="{cut_top_x:.1f},0 1920,0 1920,1080 {cut_bot_x:.1f},1080" fill="{TRUE_RED}"/>

  <g clip-path="url(#bannerRedClip)" fill="none" stroke="{TONE_RED}" stroke-width="3">
    <circle cx="1520" cy="540" r="220"/>
    <circle cx="1520" cy="540" r="340"/>
    <circle cx="1520" cy="540" r="460"/>
    <circle cx="1520" cy="540" r="580"/>
  </g>

  <polygon points="{cut_top_x - stripe_w:.1f},0 {cut_top_x:.1f},0 {cut_bot_x:.1f},1080 {cut_bot_x - stripe_w:.1f},1080" fill="{LIGHT_TEAL}"/>

  <!-- Left content block -->
  {mark_2713(96, 84, 56, WHITE)}
  {status_chiclet(336, 92, "OFFLINE BLE RELAY PEER", 258, 42, LIGHT_TEAL, CHARCOAL, 18.0)}

  <text x="92" y="308" font-family="'Barlow Condensed', sans-serif" font-weight="700"
        font-style="italic" font-size="148" letter-spacing="2" fill="{WHITE}">HAWKNET RELAY</text>

  <text x="96" y="380" font-family="'Open Sans', sans-serif" font-weight="400"
        font-size="33" fill="{LIGHT_GREY}">No internet. No QR codes. Fully automatic. Fully private.</text>
  <text x="96" y="426" font-family="'Open Sans', sans-serif" font-weight="400"
        font-size="32" fill="{COOL_GREY_7}">Expand the FRC scouting Mesh from your pocket or pit over BLE.</text>

  <g transform="translate(96, 492)">
    <rect x="0" y="0" width="424" height="160" rx="14" fill="{DARK_CARD}" stroke="{CHARCOAL}" stroke-width="2"/>
    <rect x="0" y="0" width="6" height="160" rx="3" fill="{TRUE_RED}"/>
    <text x="28" y="64" font-family="'Roboto Mono', monospace" font-weight="700" font-size="42" fill="{WHITE}">0 BYTES</text>
    <text x="28" y="106" font-family="'Barlow', sans-serif" font-weight="700" font-size="22" letter-spacing="1" fill="{LIGHT_GREY}">INTERNET PERMISSION</text>
    <text x="28" y="138" font-family="'Open Sans', sans-serif" font-weight="400" font-size="19" fill="{COOL_GREY_7}">Strictly offline Bluetooth Low Energy</text>

    <rect x="452" y="0" width="424" height="160" rx="14" fill="{DARK_CARD}" stroke="{CHARCOAL}" stroke-width="2"/>
    <rect x="452" y="0" width="6" height="160" rx="3" fill="{LIGHT_TEAL}"/>
    <text x="480" y="64" font-family="'Roboto Mono', monospace" font-weight="700" font-size="42" fill="{LIGHT_TEAL}">AES-256</text>
    <text x="480" y="106" font-family="'Barlow', sans-serif" font-weight="700" font-size="22" letter-spacing="1" fill="{LIGHT_GREY}">ZERO-KNOWLEDGE RELAY</text>
    <text x="480" y="138" font-family="'Open Sans', sans-serif" font-weight="400" font-size="19" fill="{COOL_GREY_7}">Opaque Envelopes · Zero Channel keys</text>

    <rect x="0" y="186" width="424" height="160" rx="14" fill="{DARK_CARD}" stroke="{CHARCOAL}" stroke-width="2"/>
    <rect x="0" y="186" width="6" height="160" rx="3" fill="{LIGHT_TEAL}"/>
    <text x="28" y="250" font-family="'Roboto Mono', monospace" font-weight="700" font-size="42" fill="{WHITE}">32 MB / 24h</text>
    <text x="28" y="292" font-family="'Barlow', sans-serif" font-weight="700" font-size="22" letter-spacing="1" fill="{LIGHT_GREY}">SELF-CLEANING BUFFER</text>
    <text x="28" y="324" font-family="'Open Sans', sans-serif" font-weight="400" font-size="19" fill="{COOL_GREY_7}">4 MB per-Channel cap · Auto TTL expiry</text>

    <rect x="452" y="186" width="424" height="160" rx="14" fill="{DARK_CARD}" stroke="{CHARCOAL}" stroke-width="2"/>
    <rect x="452" y="186" width="6" height="160" rx="3" fill="{TRUE_RED}"/>
    <text x="480" y="250" font-family="'Barlow', sans-serif" font-weight="700" font-style="italic" font-size="38" fill="{WHITE}">POCKET + PIT</text>
    <text x="480" y="292" font-family="'Barlow', sans-serif" font-weight="700" font-size="22" letter-spacing="1" fill="{LIGHT_GREY}">DUAL OPERATING MODES</text>
    <text x="480" y="324" font-family="'Open Sans', sans-serif" font-weight="400" font-size="19" fill="{COOL_GREY_7}">Battery guard + OLED Dedicated Station</text>
  </g>

  <g transform="translate(96, 910)">
    <rect x="0" y="0" width="6" height="76" fill="{LIGHT_TEAL}"/>
    <text x="24" y="32" font-family="'Open Sans', sans-serif" font-weight="600" font-size="24" fill="{LIGHT_GREY}">From the makers of QRScout · Android 12+ · MIT Open Source</text>
    <text x="24" y="66" font-family="'Barlow', sans-serif" font-weight="600" font-size="21" letter-spacing="1.4" fill="{COOL_GREY_7}">BUILT BY RED HAWK ROBOTICS · FRC TEAM 2713</text>
  </g>

  <!-- Right side: Live app screenshots in overlapping Android frames -->
  {back_phone}
  {front_phone}
</svg>
"""


def main() -> None:
    PROMO_DIR.mkdir(parents=True, exist_ok=True)
    outputs = [
        ("app-icon-512x512", 512, 512, build_app_icon()),
        ("feature-graphic-1024x500", 1024, 500, build_feature_graphic()),
        ("01-venue-mesh-1080x1920", 1080, 1920, build_slide_01()),
        ("02-zero-knowledge-1080x1920", 1080, 1920, build_slide_02()),
        ("03-pocket-mode-1080x1920", 1080, 1920, build_slide_03()),
        ("04-station-mode-1080x1920", 1080, 1920, build_slide_04()),
        ("tablet-banner-1920x1080", 1920, 1080, build_tablet_banner()),
    ]
    for stem, width, height, content in outputs:
        svg_path = PROMO_DIR / f"{stem}.svg"
        svg_path.write_text(content, encoding="utf-8")
        print(f"Wrote {svg_path.relative_to(RELAY_DIR)} ({len(content.encode('utf-8')):,} bytes)")

        if CHROME_BIN.exists():
            png_path = PROMO_DIR / f"{stem}.png"
            cmd = [
                str(CHROME_BIN),
                "--headless=new",
                "--disable-gpu",
                "--hide-scrollbars",
                "--force-device-scale-factor=1",
                f"--window-size={width},{height}",
                f"--screenshot={png_path}",
                svg_path.as_uri(),
            ]
            subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            print(f"Wrote {png_path.relative_to(RELAY_DIR)} ({png_path.stat().st_size:,} bytes)")


if __name__ == "__main__":
    main()
