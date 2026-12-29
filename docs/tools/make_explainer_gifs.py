"""Renders the GIFs in docs/images/explainer/ (needs Pillow and macOS Avenir Next).

Usage: uv run --with pillow python docs/tools/make_explainer_gifs.py docs/images/explainer
"""
import math
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

OUT = Path(sys.argv[1])
OUT.mkdir(parents=True, exist_ok=True)

S = 2  # supersample factor
W, H = 800, 450
BG = (22, 22, 26)
PANEL = (34, 34, 40)
RED = (214, 32, 62)
RED_DIM = (110, 30, 44)
GREEN = (46, 204, 113)
BLUE = (52, 152, 219)
GRAY = (120, 120, 132)
DARK_GRAY = (70, 70, 80)
WHITE = (243, 243, 245)
MUTED = (170, 170, 182)
GOLD = (243, 156, 18)

FONT_PATH = "/System/Library/Fonts/Avenir Next.ttc"


def font(size, bold=False):
    # Avenir Next.ttc: index 0 = Bold, 7 = Regular, 2 = Demi Bold
    return ImageFont.truetype(FONT_PATH, size * S, index=2 if bold else 7)


def ease(t):
    t = max(0.0, min(1.0, t))
    return t * t * (3 - 2 * t)


def prog(f, start, end):
    return ease((f - start) / (end - start))


def lerp(a, b, t):
    return a + (b - a) * t


def mix(c1, c2, t):
    return tuple(int(lerp(a, b, t)) for a, b in zip(c1, c2))


class Canvas:
    def __init__(self):
        self.im = Image.new("RGB", (W * S, H * S), BG)
        self.d = ImageDraw.Draw(self.im)

    def text(self, x, y, s, size=18, color=WHITE, bold=False, anchor="mm"):
        self.d.text((x * S, y * S), s, font=font(size, bold), fill=color, anchor=anchor)

    def line(self, x1, y1, x2, y2, color, width=3, dash=0):
        if not dash:
            self.d.line([(x1 * S, y1 * S), (x2 * S, y2 * S)], fill=color, width=width * S)
            return
        length = math.hypot(x2 - x1, y2 - y1)
        if length < 1:
            return
        n = int(length // (dash * 2)) + 1
        for i in range(n):
            a = i * 2 * dash / length
            b = min(1.0, (i * 2 + 1) * dash / length)
            if a >= 1:
                break
            self.d.line(
                [(lerp(x1, x2, a) * S, lerp(y1, y2, a) * S), (lerp(x1, x2, b) * S, lerp(y1, y2, b) * S)],
                fill=color, width=width * S,
            )

    def circle(self, x, y, r, outline=None, fill=None, width=3):
        self.d.ellipse([(x - r) * S, (y - r) * S, (x + r) * S, (y + r) * S], outline=outline, fill=fill, width=width * S)

    def rrect(self, x1, y1, x2, y2, r, fill=None, outline=None, width=2):
        self.d.rounded_rectangle([x1 * S, y1 * S, x2 * S, y2 * S], radius=r * S, fill=fill, outline=outline, width=width * S)

    def tablet(self, x, y, color, label=None, w=34, h=46, label_color=MUTED, screen=None):
        self.rrect(x - w / 2, y - h / 2, x + w / 2, y + h / 2, 6, fill=color)
        self.rrect(x - w / 2 + 4, y - h / 2 + 4, x + w / 2 - 4, y + h / 2 - 9, 2, fill=screen or mix(color, BG, 0.55))
        self.circle(x, y + h / 2 - 4.5, 1.6, fill=mix(color, WHITE, 0.4))
        if label:
            self.text(x, y + h / 2 + 14, label, 13, label_color)

    def device(self, kind, x, y, color, label=None, h=46, label_color=MUTED):
        """Draws a "tablet", "phone", "relay" board or pit "display" about h tall, centred on (x, y)."""
        inner = mix(color, BG, 0.55)
        if kind == "tablet":
            self.tablet(x, y, color, w=h * 0.76, h=h)
        elif kind == "phone":
            w = h * 0.52
            self.rrect(x - w / 2, y - h / 2, x + w / 2, y + h / 2, 5, fill=color)
            self.rrect(x - w / 2 + 3, y - h / 2 + 5, x + w / 2 - 3, y + h / 2 - 5, 2, fill=inner)
        elif kind == "relay":
            w, top = h * 0.7, y - h * 0.2
            self.line(x + w / 2 - 4, y - h / 2, x + w / 2 - 4, top + 2, color, 4)
            self.rrect(x - w / 2, top, x + w / 2, y + h / 2, 4, fill=color)
            cy = (top + y + h / 2) / 2
            self.rrect(x - w * 0.24, cy - w * 0.24, x + w * 0.24, cy + w * 0.24, 2, fill=inner)
        elif kind == "display":
            w = h * 1.25
            self.line(x, y + h * 0.2, x, y + h / 2 - 1, color, 5)
            self.line(x - h * 0.25, y + h / 2 - 1, x + h * 0.25, y + h / 2 - 1, color, 3)
            self.rrect(x - w / 2, y - h / 2, x + w / 2, y + h * 0.3, 5, fill=color)
            self.rrect(x - w / 2 + 4, y - h / 2 + 4, x + w / 2 - 4, y + h * 0.3 - 4, 2, fill=inner)
        else:
            raise ValueError(kind)
        if label:
            self.text(x, y + h / 2 + 14, label, 13, label_color)

    def bubble(self, x, y, s, color=PANEL, text_color=WHITE, size=14, bold=False):
        f = font(size, bold)
        tw = f.getlength(s) / S
        self.rrect(x - tw / 2 - 10, y - 15, x + tw / 2 + 10, y + 15, 8, fill=color)
        self.text(x, y, s, size, text_color, bold)

    def envelope(self, x, y, color=RED, locked=True, scale=1.0):
        w, h = 34 * scale, 24 * scale
        self.rrect(x - w / 2, y - h / 2, x + w / 2, y + h / 2, 3, fill=color)
        self.line(x - w / 2 + 2, y - h / 2 + 2, x, y + 1, mix(color, BG, 0.45), 2)
        self.line(x + w / 2 - 2, y - h / 2 + 2, x, y + 1, mix(color, BG, 0.45), 2)
        if locked:
            lx, ly = x + w / 2 - 2, y + h / 2 - 2
            self.d.arc([(lx - 6) * S, (ly - 16) * S, (lx + 6) * S, (ly - 4) * S], 180, 360, fill=GOLD, width=3 * S)
            self.rrect(lx - 8, ly - 9, lx + 8, ly + 5, 2, fill=GOLD)

    def title(self, s, sub=None):
        self.text(W / 2, 30, s, 22, WHITE, bold=True)
        if sub:
            self.text(W / 2, 58, sub, 15, MUTED)

    def frame(self):
        return self.im.resize((W, H), Image.LANCZOS)


def save(name, frames, ms, hold_last=0):
    frames = frames + [frames[-1]] * hold_last
    # Sample across the whole animation so colours that only appear at the start or end are kept.
    picks = [frames[i * (len(frames) - 1) // 5] for i in range(6)]
    sheet = Image.new("RGB", (W, H * len(picks)))
    for i, fr in enumerate(picks):
        sheet.paste(fr, (0, i * H))
    # Keep the theme colours exact, so flat areas aren't tinted by averaging.
    theme = [BG, PANEL, RED, RED_DIM, GREEN, BLUE, GRAY, DARK_GRAY, WHITE, MUTED, GOLD]
    sampled = sheet.quantize(colors=128 - len(theme), method=Image.Quantize.MAXCOVERAGE).getpalette()
    colours = [v for col in theme for v in col] + sampled[: (128 - len(theme)) * 3]
    colours += list(BG) * (256 - len(colours) // 3)
    pal = Image.new("P", (1, 1))
    pal.putpalette(colours)
    q = [f.quantize(palette=pal, dither=Image.Dither.NONE) for f in frames]
    q[0].save(OUT / name, save_all=True, append_images=q[1:], duration=ms, loop=0, optimize=True, disposal=1)
    print(name, len(q), "frames", (OUT / name).stat().st_size // 1024, "KB")


# ---------------------------------------------------------------- 1. BLE advertising
def gif_ble():
    frames = []
    A = (400, 235)
    B = (170, 330)
    C = (630, 330)
    D = (650, 140)
    N = 96
    for f in range(N):
        c = Canvas()
        # rings from A, a new one every 16 frames
        for start in range(0, N, 16):
            t = (f - start) / 40
            if 0 <= t <= 1:
                c.circle(*A, 30 + t * 220, outline=mix(RED, BG, 0.25 + 0.75 * t), width=2)
        c.d.rectangle([0, 0, W * S, 72 * S], fill=BG)
        c.d.rectangle([0, 408 * S, W * S, H * S], fill=BG)
        c.title("1. Bluetooth Low Energy: devices announce themselves",
                "The same low-power radio your earbuds and smartwatch use. No Wi-Fi, no internet.")
        synced = f >= 74
        # dashed connection A-D
        if 44 <= f:
            p = prog(f, 44, 56)
            ex, ey = lerp(A[0], D[0], p), lerp(A[1], D[1], p)
            c.line(A[0], A[1], ex, ey, GOLD if not synced else GREEN, 3, dash=8)
            if 50 <= f < 74:
                # reports flowing
                for k in range(3):
                    t = ((f - 50) / 10 + k / 3) % 1
                    c.envelope(lerp(D[0], A[0], t), lerp(D[1], A[1], t) - 2, RED, False, 0.5)
                    c.envelope(lerp(A[0], D[0], t), lerp(A[1], D[1], t) + 8, RED, False, 0.5)
        c.device("phone", *A, RED, "Phone 7f3a")
        c.bubble(A[0], A[1] - 58, "I'm 7f3a. My data version: 9c21", RED_DIM, WHITE, 14, True)
        heard = f >= 14
        for kind, P, name in (("tablet", B, "Tablet 21c0"), ("relay", C, "Relay b81e")):
            c.device(kind, *P, GREEN if heard else GRAY, name)
            if heard:
                c.bubble(P[0], P[1] - 52, "9c21 too. Nothing to do.", PANEL, GREEN, 13)
        c.device("display", *D, GREEN if synced else (GOLD if heard else GRAY), "Pit display e402")
        if heard and not synced:
            c.bubble(D[0] - 10, D[1] - 52, "I have 5be0. Let's swap!", PANEL, GOLD, 13)
        if synced:
            c.bubble(D[0] - 10, D[1] - 52, "Swapped. Now 9c21.", PANEL, GREEN, 13)
        c.text(W / 2, 425, "Matching versions = radio stays quiet. Different versions = connect and trade reports.", 14, MUTED)
        frames.append(c.frame())
    save("1-ble-advertising.gif", frames, 70, hold_last=20)


# ---------------------------------------------------------------- 2. star vs mesh
def gif_star_vs_mesh():
    frames = []
    N = 100
    hub = (200, 245)
    spokes = [(200 + 115 * math.cos(a), 245 + 115 * math.sin(a)) for a in [i * math.pi / 3 + math.pi / 6 for i in range(6)]]
    mesh = [(520, 170), (610, 140), (700, 190), (560, 260), (660, 280), (530, 350), (730, 340)]
    edges = [(0, 1), (1, 2), (0, 3), (1, 3), (2, 4), (3, 4), (3, 5), (4, 6), (5, 6), (1, 4)]
    spoke_kinds = ["tablet", "phone", "tablet", "display", "phone", "tablet"]
    mesh_kinds = ["phone", "tablet", "display", "tablet", "relay", "phone", "tablet"]
    dead_mesh = 3
    fail_at = 40
    for f in range(N):
        c = Canvas()
        c.title("2. What's a mesh network?", "No center. Every device talks to whoever is nearby and passes things along.")
        c.rrect(30, 80, 380, 405, 14, fill=PANEL)
        c.rrect(420, 80, 770, 405, 14, fill=PANEL)
        c.text(205, 105, "Hub and spoke (Wi-Fi router)", 16, WHITE, True)
        c.text(595, 105, "Mesh (HawkNet)", 16, WHITE, True)
        hub_dead = f >= fail_at
        fade = prog(f, fail_at, fail_at + 10)
        for i, (x, y) in enumerate(spokes):
            col = mix(RED, DARK_GRAY, fade)
            c.line(hub[0], hub[1], x, y, col, 3)
            if not hub_dead:
                t = ((f / 18) + i / 6) % 1
                src, dst = ((x, y), hub) if t < 0.5 else (hub, spokes[(i + 2) % 6])
                tt = (t % 0.5) * 2
                c.circle(lerp(src[0], dst[0], tt), lerp(src[1], dst[1], tt), 5, fill=WHITE)
        for kind, (x, y) in zip(spoke_kinds, spokes):
            c.device(kind, x, y, mix(RED, GRAY, fade), h=36)
        c.rrect(hub[0] - 34, hub[1] - 20, hub[0] + 34, hub[1] + 20, 6, fill=mix(BLUE, DARK_GRAY, fade))
        c.text(hub[0], hub[1], "router", 14, WHITE, True)
        if hub_dead:
            k = prog(f, fail_at, fail_at + 6) * 28
            c.line(hub[0] - k, hub[1] - k, hub[0] + k, hub[1] + k, RED, 6)
            c.line(hub[0] - k, hub[1] + k, hub[0] + k, hub[1] - k, RED, 6)
            c.text(205, 385, "Router off (or not allowed): everyone is stuck.", 13, RED)
        # mesh
        for a, b in edges:
            if hub_dead and dead_mesh in (a, b):
                col = mix(RED, DARK_GRAY, fade)
                if fade >= 1:
                    continue
            else:
                col = RED
            c.line(*mesh[a], *mesh[b], col, 3)
        # packet route 0 -> 1 -> 4 -> 6 (avoids node 3 entirely)
        route = [0, 1, 4, 6] if hub_dead else [0, 3, 4, 6]
        t = (f / 30) % 1
        seg = min(int(t * (len(route) - 1)), len(route) - 2)
        tt = t * (len(route) - 1) - seg
        a, b = mesh[route[seg]], mesh[route[seg + 1]]
        for i, (x, y) in enumerate(mesh):
            if hub_dead and i == dead_mesh:
                c.device(mesh_kinds[i], x, y, mix(RED, DARK_GRAY, fade), h=36)
                k = prog(f, fail_at, fail_at + 6) * 16
                c.line(x - k, y - k, x + k, y + k, RED, 4)
                c.line(x - k, y + k, x + k, y - k, RED, 4)
            else:
                c.device(mesh_kinds[i], x, y, RED, h=36)
        c.circle(lerp(a[0], b[0], tt), lerp(a[1], b[1], tt), 6, fill=WHITE)
        if hub_dead:
            c.text(595, 385, "One device leaves: data takes another path.", 13, GREEN)
        frames.append(c.frame())
    save("2-star-vs-mesh.gif", frames, 70, hold_last=10)


# ---------------------------------------------------------------- 3. gossip across the venue
def gif_venue():
    frames = []
    stands = [(110, 170), (190, 140), (170, 240), (260, 200), (250, 300)]
    pits = [(590, 180), (690, 150), (660, 280)]
    stand_kinds = ["phone", "tablet", "phone", "tablet", "relay"]
    pit_kinds = ["relay", "tablet", "display"]
    walker_start = (305, 250)
    walker_end = (560, 250)
    # (src, dst, start_frame); "W" = walker
    hops = [
        ("s0", "s1", 10), ("s0", "s2", 10),
        ("s1", "s3", 26), ("s2", "s4", 26),
        ("s3", "W", 42),
        ("W", "p0", 104), ("p0", "p1", 120), ("p0", "p2", 120),
    ]
    hop_len = 12
    walk_start, walk_end = 60, 98
    N = 140

    def pos(name, f):
        if name == "W":
            t = prog(f, walk_start, walk_end)
            return lerp(walker_start[0], walker_end[0], t), lerp(walker_start[1], walker_end[1], t)
        return (stands if name[0] == "s" else pits)[int(name[1:])]

    for f in range(N):
        c = Canvas()
        c.title("3. Reports hop device to device, and ride along with people",
                "A scout finishes a match. Nobody presses anything.")
        c.rrect(40, 90, 330, 360, 16, fill=PANEL)
        c.rrect(510, 90, 760, 360, 16, fill=PANEL)
        c.text(185, 112, "Stands", 16, MUTED, True)
        c.text(635, 112, "Pits", 16, MUTED, True)
        c.text(420, 190, "too far apart", 13, DARK_GRAY)
        c.text(420, 208, "for Bluetooth", 13, DARK_GRAY)
        have = {"s0"} if f >= 4 else set()
        for src, dst, start in hops:
            if f >= start + hop_len:
                have.add(dst)
        # links within range
        for i, a in enumerate(stands):
            for b in stands[i + 1:]:
                if math.hypot(a[0] - b[0], a[1] - b[1]) < 125:
                    c.line(*a, *b, DARK_GRAY, 2)
        for i, a in enumerate(pits):
            for b in pits[i + 1:]:
                c.line(*a, *b, DARK_GRAY, 2)
        w = pos("W", f)
        if f < walk_start:
            c.line(*stands[3], *w, DARK_GRAY, 2)
        if f >= walk_end:
            c.line(*pits[0], *w, DARK_GRAY, 2)
        # moving envelopes
        for src, dst, start in hops:
            if start <= f < start + hop_len:
                t = prog(f, start, start + hop_len)
                a, b = pos(src, f), pos(dst, f)
                c.envelope(lerp(a[0], b[0], t), lerp(a[1], b[1], t), RED, True, 0.6)
        for i, p in enumerate(stands):
            c.device(stand_kinds[i], *p, RED if f"s{i}" in have else GRAY, "scout" if i == 0 else None, h=38, label_color=WHITE)
        for i, p in enumerate(pits):
            c.device(pit_kinds[i], *p, RED if f"p{i}" in have else GRAY, "strategy lead" if i == 1 else None, h=38, label_color=WHITE)
        c.device("phone", *w, RED if "W" in have else GRAY, h=38)
        if walk_start - 6 <= f <= walk_end + 4:
            c.text(w[0] + 45, w[1] + 34, "scout walking to the pits", 12, WHITE)
        if "W" in have and f < walk_start:
            c.text(w[0] + 45, w[1] + 34, "now carrying it", 12, WHITE)
        n = len(have)
        c.rrect(288, 382, 512, 416, 10, fill=GREEN if n == 9 else PANEL)
        c.text(400, 399, f"Devices with the report: {n}/9", 15, BG if n == 9 else WHITE, True)
        frames.append(c.frame())
    save("3-reports-hop-across-venue.gif", frames, 70, hold_last=25)


# ---------------------------------------------------------------- 4. encrypted relay
def gif_encrypted():
    frames = []
    L, M, R = (130, 230), (400, 230), (670, 230)
    N = 110
    for f in range(N):
        c = Canvas()
        c.title("4. Other teams' devices can carry your data, but can't read it",
                "Each team's reports are locked with a key only that team's devices have.")
        c.line(*L, *M, DARK_GRAY, 2, dash=7)
        c.line(*M, *R, DARK_GRAY, 2, dash=7)
        c.device("phone", *L, RED, "Your scout (stands)", h=60, label_color=WHITE)
        c.device("tablet", *M, BLUE, "Another team's device", h=60, label_color=WHITE)
        c.device("display", *R, RED, "Your strategy lead (pits)", h=60, label_color=WHITE)
        if f < 28:
            t = prog(f, 4, 28)
            c.envelope(lerp(L[0], M[0], t), lerp(L[1], M[1], t) - 70, RED, True, 1.3)
        elif f < 58:
            c.envelope(M[0], M[1] - 70, RED, True, 1.3)
            c.bubble(M[0], M[1] + 80, "Locked. I'll pass it along anyway.", PANEL, MUTED, 14)
        elif f < 82:
            t = prog(f, 58, 82)
            c.envelope(lerp(M[0], R[0], t), lerp(M[1], R[1], t) - 70, RED, True, 1.3)
        else:
            t = prog(f, 82, 90)
            card_w = lerp(40, 230, t)
            c.rrect(R[0] - card_w / 2 - 50, R[1] - 120, R[0] + card_w / 2 - 50, R[1] - 40, 10, fill=WHITE)
            if t >= 1:
                c.text(R[0] - 50, R[1] - 100, "Match 42 scouting report", 14, BG, True)
                c.text(R[0] - 50, R[1] - 78, "Auto: 18 pts   Climb: yes", 13, (60, 60, 70))
                c.text(R[0] - 50, R[1] - 58, "Unlocked with our team key", 12, GREEN)
        c.text(W / 2, 400, "More devices in the building = more paths, for every team at once.", 15, MUTED)
        frames.append(c.frame())
    save("4-encrypted-relay.gif", frames, 70, hold_last=25)


gif_ble()
gif_star_vs_mesh()
gif_venue()
gif_encrypted()
