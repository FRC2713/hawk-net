// Draws the venue: a top-down floor in metres, people as circles, connections as lines.
import { model, chainTo, deliveredBy, SUBSCRIBED, RELAY, CONTACT_FADE_MS } from './model.js';

const RED = '#BA0C2F', CHARCOAL = '#333333', GREY = '#A3A19E', SURFACE = '#F2F2F2', WHITE = '#FFFFFF', TEAL = '#5FC7BA';
const SYNC_FADE_MS = 450, PULSE_MS = 550;

export class View {
  constructor(canvas) {
    this.canvas = canvas;
    this.ctx = canvas.getContext('2d');
    this.scale = 8; this.ox = 0; this.oy = 0; // screen = metres * scale + offset
    this.fitted = true;
    this.show = { paths: true, contacts: true, journey: true, routes: true, range: false };
    this.selection = { peers: new Set(), path: null, area: null };
    this.follow = null;       // Record being followed
    this.shown = null;        // {to, walker} picked out from the panel
    this.hover = null;        // id of the Peer under the pointer
    this.layer = document.createElement('canvas').getContext('2d'); // for trails, so overlaps stay one flat color
    this.draft = null;        // {kind: 'path'|'area'|'marquee'|'ghost', ...} in metres
    this.pulses = [];
    this.calm = matchMedia('(prefers-reduced-motion: reduce)');
    this.last = performance.now();
    new ResizeObserver(() => this.resize()).observe(canvas);
    this.resize();
    const loop = (t) => { this.draw(t); requestAnimationFrame(loop); };
    requestAnimationFrame(loop);
  }

  resize() {
    const r = this.canvas.getBoundingClientRect();
    this.w = r.width; this.h = r.height;
    this.dpr = devicePixelRatio || 1;
    this.canvas.width = Math.round(r.width * this.dpr);
    this.canvas.height = Math.round(r.height * this.dpr);
    if (this.fitted) this.fit();
  }

  fit() {
    this.fitted = true;
    if (!model.scene || !this.w) return;
    const { width, height } = model.scene;
    const top = 54, pad = 16, foot = 46; // the hint sits above the floor, the scale and zoom below it
    this.scale = Math.min((this.w - pad * 2) / width, (this.h - top - foot) / height);
    this.ox = (this.w - width * this.scale) / 2;
    this.oy = top + (this.h - top - foot - height * this.scale) / 2;
  }

  zoom(f, x = this.w / 2, y = this.h / 2) {
    const next = Math.min(80, Math.max(1.5, this.scale * f));
    f = next / this.scale;
    this.ox = x - (x - this.ox) * f;
    this.oy = y - (y - this.oy) * f;
    this.scale = next;
    this.fitted = false;
  }

  pan(dx, dy) { this.ox += dx; this.oy += dy; this.fitted = false; }
  toFloor(x, y) { return [(x - this.ox) / this.scale, (y - this.oy) / this.scale]; }
  X(x) { return x * this.scale + this.ox; }
  Y(y) { return y * this.scale + this.oy; }
  radius() { return Math.min(14, Math.max(5, this.scale * 0.62)); }

  pulse(from, to, kind) {
    if (this.pulses.length < 300) this.pulses.push({ from, to, kind, at: performance.now() });
  }

  peerAt(x, y) {
    let best = null, bestD = Math.max(12, this.radius() + 4);
    for (const p of model.peers.values()) {
      const d = Math.hypot(this.X(p.dx) - x, this.Y(p.dy) - y);
      if (d < bestD) { best = p; bestD = d; }
    }
    return best;
  }

  /** The nearest path within reach, with how far along it the point is (0..1). */
  pathAt(x, y, only = null, reach = 9) {
    if (!this.show.paths) return null;
    let best = null, bestD = reach;
    for (const path of model.scene.paths) {
      if (only !== null && path.id !== only) continue;
      const line = model.scene.lines[path.id];
      let run = 0, at = 0, d0 = Infinity;
      for (let i = 1; i < line.length; i++) {
        const ax = this.X(line[i - 1][0]), ay = this.Y(line[i - 1][1]), bx = this.X(line[i][0]), by = this.Y(line[i][1]);
        const len = Math.hypot(bx - ax, by - ay);
        const f = len ? Math.min(1, Math.max(0, ((x - ax) * (bx - ax) + (y - ay) * (by - ay)) / (len * len))) : 0;
        const d = Math.hypot(ax + (bx - ax) * f - x, ay + (by - ay) * f - y);
        if (d < d0) { d0 = d; at = run + len * f; }
        run += len;
      }
      if (d0 < bestD) { bestD = d0; best = { path, along: run ? at / run : 0 }; }
    }
    return best;
  }

  handleAt(x, y) {
    const path = model.scene.paths.find((p) => p.id === this.selection.path);
    if (!path) return -1;
    return path.points.findIndex(([px, py]) => Math.hypot(this.X(px) - x, this.Y(py) - y) < 11);
  }

  areaAt(x, y) {
    const [fx, fy] = this.toFloor(x, y);
    return model.scene.areas.findLast((a) => fx >= a.x && fx <= a.x + a.w && fy >= a.y && fy <= a.y + a.h) ?? null;
  }

  draw(t) {
    if (model.focus && t - this.last < 40) return;
    const dt = Math.min(100, t - this.last);
    this.last = t;
    const c = this.ctx;
    c.setTransform(this.dpr, 0, 0, this.dpr, 0, 0);
    c.fillStyle = SURFACE;
    c.fillRect(0, 0, this.w, this.h);
    if (!model.scene) return;
    // Positions arrive about 20 times a second; ease towards them so walking looks continuous.
    const ease = 1 - Math.exp(-dt / 70);
    for (const p of model.peers.values()) {
      if (Math.hypot(p.x - p.dx, p.y - p.dy) > 25) { p.dx = p.x; p.dy = p.y; }
      p.dx += (p.x - p.dx) * ease;
      p.dy += (p.y - p.dy) * ease;
    }
    this.drawFloor(c);
    const overview = model.focus && this.scale < 4;
    if (overview) this.drawDensity(c);
    if (!overview && this.show.paths) this.drawPaths(c);
    if (!overview && this.show.journey && this.follow) this.drawJourney(c);
    if (!overview) this.drawConnections(c, t);
    if (this.show.routes && this.follow) this.drawRoutes(c);
    if (this.show.paths) this.drawPathNames(c);
    this.drawPeers(c);
    if (this.show.routes) this.drawPulses(c, t);
    this.drawLabels(c);
    this.drawDraft(c);
  }

  drawFloor(c) {
    const { width, height, areas } = model.scene;
    const x = this.X(0), y = this.Y(0), w = width * this.scale, h = height * this.scale;
    c.fillStyle = WHITE;
    c.fillRect(x, y, w, h);
    // A 10 m grid gives distances a feel without a ruler.
    c.beginPath();
    for (let m = 10; m < width; m += 10) { c.moveTo(this.X(m), y); c.lineTo(this.X(m), y + h); }
    for (let m = 10; m < height; m += 10) { c.moveTo(x, this.Y(m)); c.lineTo(x + w, this.Y(m)); }
    c.strokeStyle = SURFACE;
    c.lineWidth = 1;
    c.stroke();
    for (const a of areas) {
      const ax = this.X(a.x), ay = this.Y(a.y), aw = a.w * this.scale, ah = a.h * this.scale;
      c.fillStyle = SURFACE;
      c.fillRect(ax, ay, aw, ah);
      c.save();
      c.beginPath();
      c.rect(ax, ay, aw, ah);
      c.clip();
      this.drawFittings(c, a);
      c.restore();
      c.strokeStyle = this.selection.area === a.id ? CHARCOAL : GREY;
      c.lineWidth = this.selection.area === a.id ? 3 : 1;
      c.strokeRect(ax, ay, aw, ah);
    }
    c.strokeStyle = GREY;
    c.lineWidth = 1;
    c.strokeRect(x, y, w, h);
  }

  /** Faint furniture so an area reads as what its name says: rows of seats, pit booths, field lines. */
  drawFittings(c, a) {
    const line = (x0, y0, x1, y1) => { c.moveTo(this.X(x0), this.Y(y0)); c.lineTo(this.X(x1), this.Y(y1)); };
    c.beginPath();
    c.strokeStyle = WHITE;
    c.lineWidth = Math.max(1, this.scale * 0.18);
    if (/stand|seat|bleacher/i.test(a.name)) {
      for (let y = a.y + 2; y < a.y + a.h; y += 2) line(a.x, y, a.x + a.w, y);
    } else if (/pit(?!ch)/i.test(a.name)) {
      const bays = Math.max(1, Math.round(a.w / 5)), rows = Math.max(1, Math.round(a.h / 5));
      for (let i = 1; i < bays; i++) line(a.x + (a.w * i) / bays, a.y, a.x + (a.w * i) / bays, a.y + a.h);
      for (let i = 1; i < rows; i++) line(a.x, a.y + (a.h * i) / rows, a.x + a.w, a.y + (a.h * i) / rows);
    } else if (/field/i.test(a.name)) {
      const wide = a.w >= a.h;
      for (const f of [0.22, 0.5, 0.78]) wide ? line(a.x + a.w * f, a.y, a.x + a.w * f, a.y + a.h) : line(a.x, a.y + a.h * f, a.x + a.w, a.y + a.h * f);
      c.stroke();
      c.beginPath();
      c.strokeStyle = CHARCOAL;
      c.lineWidth = Math.max(3, this.scale * 0.7);
      if (wide) { line(a.x, a.y, a.x, a.y + a.h); line(a.x + a.w, a.y, a.x + a.w, a.y + a.h); } else { line(a.x, a.y, a.x + a.w, a.y); line(a.x, a.y + a.h, a.x + a.w, a.y + a.h); }
    }
    c.stroke();
  }

  /** The Peer whose route is picked out: under the pointer, from the panel, or the only one selected. */
  focus() { return this.hover ?? this.shown?.to ?? (this.selection.peers.size === 1 ? [...this.selection.peers][0] : null); }

  plate(c, text, x, y, back = WHITE, ink = CHARCOAL) {
    c.textAlign = 'left';
    c.textBaseline = 'middle';
    const w = c.measureText(text).width;
    x = Math.max(4, Math.min(x, this.w - w - 10));
    c.globalAlpha = 0.85;
    c.fillStyle = back;
    c.fillRect(x - 4, y - 9, w + 8, 18);
    c.globalAlpha = 1;
    c.fillStyle = ink;
    c.fillText(text, x, y + 1);
  }

  /** Beside each path, under people but over routes, wherever along it there is clear floor. */
  drawPathNames(c) {
    if (this.scale < 4) return;
    c.font = '600 14px Barlow, Arial, sans-serif';
    const { areas, paths, lines, width, height, peers } = model.scene;
    if (this.names?.scene !== model.scene || this.names.scale !== this.scale) {
      this.names = { scene: model.scene, scale: this.scale, at: [] };
      const still = peers.filter((p) => p.motion !== 'PATH');
      for (const p of paths) {
        const line = lines[p.id], w = c.measureText(p.name).width / this.scale, h = 18 / this.scale, gap = p.spreadM * 0.8 + 6 / this.scale;
        const clear = (x, y) => x > 0 && y > 0 && x + w < width && y + h < height
          && !areas.some((a) => { const top = a.y - 22 / this.scale; return x < a.x + a.w && x + w > a.x && y < a.y + a.h && y + h > top && !(x > a.x && x + w < a.x + a.w && y > a.y && y + h < a.y + a.h); })
          && !still.some((q) => q.x > x - 1 && q.x < x + w + 1 && q.y > y - 1 && q.y < y + h + 1)
          && !paths.some((q) => lines[q.id].some(([px, py]) => px > x - q.spreadM * 0.6 && px < x + w + q.spreadM * 0.6 && py > y - q.spreadM * 0.6 && py < y + h + q.spreadM * 0.6));
        let at = null;
        for (const f of [0.5, 0.42, 0.58, 0.35, 0.65, 0.27, 0.73, 0.2, 0.8, 0.12, 0.88]) {
          const [x, y] = this.along(line, f);
          at = [[x + gap, y], [x - gap - w, y - h], [x - w / 2, y + gap], [x - w / 2, y - gap - h]].find(([ax, ay]) => clear(ax, ay)) ?? null;
          if (at) break;
        }
        if (at) this.names.at.push([p.name, at]);
      }
    }
    for (const [name, at] of this.names.at) this.plate(c, name, this.X(at[0]), this.Y(at[1]) + 9);
  }

  /** Area names go on last, on a plate, so people and lines never run through them. */
  drawLabels(c) {
    c.font = 'italic 700 16px Barlow, Arial, sans-serif';
    if (!model.focus || this.scale >= 4) for (const a of model.scene.areas) this.plate(c, a.name.toUpperCase(), this.X(a.x) + 4, this.Y(a.y) - 11);
    if (this.shown) {
      c.font = '600 14px "Open Sans", Arial, sans-serif';
      for (const id of [this.shown.to, this.shown.walker]) {
        const p = model.peers.get(id);
        if (p) this.plate(c, `Peer ${id}`, this.X(p.dx) + 16, this.Y(p.dy) - 16, CHARCOAL, WHITE);
      }
    }
    // Scale bar: the longest round distance that stays short.
    const metres = [50, 20, 10, 5, 2, 1].find((m) => m * this.scale <= 130) ?? 1, len = metres * this.scale;
    const sx = 16, sy = this.h - 20;
    c.fillStyle = SURFACE;
    c.fillRect(sx - 8, sy - 13, len + 70, 26);
    c.strokeStyle = c.fillStyle = CHARCOAL;
    c.lineWidth = 2;
    c.beginPath();
    c.moveTo(sx, sy - 5); c.lineTo(sx, sy); c.lineTo(sx + len, sy); c.lineTo(sx + len, sy - 5);
    c.stroke();
    c.textAlign = 'left';
    c.textBaseline = 'middle';
    c.font = '14px "Roboto Mono", monospace';
    c.fillText(`${metres} m`, sx + len + 8, sy - 1);
  }

  trace(c, line, loop = false) {
    c.beginPath();
    line.forEach(([x, y], i) => (i ? c.lineTo(this.X(x), this.Y(y)) : c.moveTo(this.X(x), this.Y(y))));
    if (loop) c.closePath();
  }

  drawPaths(c) {
    c.lineJoin = c.lineCap = 'round';
    for (const p of model.scene.paths) {
      const line = model.scene.lines[p.id];
      const chosen = this.selection.path === p.id;
      this.trace(c, line, p.loop);
      c.globalAlpha = 0.16;
      c.strokeStyle = GREY;
      c.lineWidth = Math.max(8, p.spreadM * 1.6 * this.scale);
      c.stroke();
      c.globalAlpha = 1;
      c.strokeStyle = CHARCOAL;
      c.globalAlpha = chosen ? 1 : 0.55;
      c.lineWidth = chosen ? 2.5 : 1.25;
      c.setLineDash([6, 6]);
      c.stroke();
      c.setLineDash([]);
      const stops = p.stops.map((f) => this.along(line, f));
      if (!p.loop && !chosen) stops.push(line[0], line[line.length - 1]);
      else if (p.departure === 'MATCH') stops.push(line[0]);
      c.lineWidth = 1.5;
      for (const [x, y] of stops) {
        const px = this.X(x), py = this.Y(y);
        c.beginPath();
        c.moveTo(px, py - 7); c.lineTo(px + 7, py); c.lineTo(px, py + 7); c.lineTo(px - 7, py);
        c.closePath();
        c.fillStyle = WHITE;
        c.fill();
        c.stroke();
      }
      c.globalAlpha = 1;
      if (chosen) {
        c.fillStyle = WHITE;
        c.lineWidth = 3;
        for (const [x, y] of p.points) {
          c.beginPath();
          c.arc(this.X(x), this.Y(y), 6, 0, 7);
          c.fill();
          c.stroke();
        }
      }
    }
  }

  along(line, f) {
    let total = 0;
    for (let i = 1; i < line.length; i++) total += Math.hypot(line[i][0] - line[i - 1][0], line[i][1] - line[i - 1][1]);
    let left = f * total;
    for (let i = 1; i < line.length; i++) {
      const d = Math.hypot(line[i][0] - line[i - 1][0], line[i][1] - line[i - 1][1]);
      if (left <= d && d > 0) return [line[i - 1][0] + ((line[i][0] - line[i - 1][0]) * left) / d, line[i - 1][1] + ((line[i][1] - line[i - 1][1]) * left) / d];
      left -= d;
    }
    return line[line.length - 1];
  }

  /** A walked track in screen pixels: averaged over a few steps, because people jostle and the story is the route. */
  footTrail(c, track, from, to, end) {
    c.beginPath();
    for (let i = from; i <= to; i += 3) {
      let x = 0, y = 0, n = 0;
      for (let k = Math.max(from, i - 5); k <= Math.min(to, i + 5); k++) { x += track[k][1]; y += track[k][2]; n++; }
      if (i === from) { x = track[from][1]; y = track[from][2]; n = 1; }
      c.lineTo(this.X(x / n), this.Y(y / n));
    }
    if (end) c.lineTo(this.X(end.dx), this.Y(end.dy)); else c.lineTo(this.X(track[to][1]), this.Y(track[to][2]));
    c.stroke();
  }

  /** Where people walked with the Record: strong up to the hand-off that led to a subscriber, faint for the rest. */
  drawJourney(c) {
    const r = this.follow, { until } = deliveredBy(r), l = this.layer;
    if (l.canvas.width !== this.canvas.width || l.canvas.height !== this.canvas.height) { l.canvas.width = this.canvas.width; l.canvas.height = this.canvas.height; }
    const id0 = this.focus(), links = id0 !== null && r.routes.has(id0) ? chainTo(r, id0) : null, walks = [];
    for (const [id, track] of model.history) {
      const got = id === r.from ? r.at : r.routes.get(id)?.at;
      if (got === undefined || !track.length) continue;
      const from = track.findIndex((q) => q[0] >= got);
      if (from >= 0) walks.push({ id, track: track.slice(from), used: (links ? links.find((h) => h.from === id)?.at : until.get(id)) ?? -1 });
    }
    for (const strong of [false, true]) {
      l.setTransform(1, 0, 0, 1, 0, 0);
      l.clearRect(0, 0, l.canvas.width, l.canvas.height);
      l.setTransform(this.dpr, 0, 0, this.dpr, 0, 0);
      l.lineJoin = l.lineCap = 'round';
      l.strokeStyle = TEAL;
      l.lineWidth = strong ? Math.min(12, Math.max(6, this.scale)) : Math.min(8, Math.max(4, this.scale * 0.6));
      let any = false;
      for (const { id, track: steps, used } of walks) {
        let track = steps, to = track.length - 1;
        if (strong) {
          if (used < 0) continue;
          // Tie the trail to the two spots where the Record was handed over, so the route has no gaps.
          const got = r.routes.get(id), next = [...r.routes.values()].find((h) => h.from === id && h.at === used);
          track = [got ? [got.at, got.x2, got.y2] : [r.at, r.x, r.y], ...steps.filter((q) => q[0] <= used)];
          if (next) track.push([used, next.x1, next.y1]);
          to = track.length - 1;
          if (to < 1) continue;
        } else if (!r.holders.has(id)) continue;
        if (Math.hypot(track[to][1] - track[0][1], track[to][2] - track[0][2]) < 4) continue; // a shuffle, not a walk
        any = true;
        this.footTrail(l, track, 0, to, strong ? null : model.peers.get(id));
      }
      if (!any) continue;
      c.save();
      c.setTransform(1, 0, 0, 1, 0, 0);
      c.globalAlpha = strong ? 1 : links ? 0.12 : 0.3;
      c.drawImage(l.canvas, 0, 0);
      c.restore();
    }
  }

  /** The hand-offs that brought the followed Record to a subscriber, or to the Peer in focus, where they happened. */
  drawRoutes(c) {
    const r = this.follow, { used } = deliveredBy(r), gap = this.radius() + 2;
    const id = this.focus(), chain = id !== null && r.routes.has(id) ? new Set(chainTo(r, id).map((h) => h.to)) : null;
    // Draw to the Peer itself while they are still about where they stood, else to the spot where it happened.
    const end = (id, x, y) => { const p = model.peers.get(id); return p && Math.hypot(p.dx - x, p.dy - y) < 4 ? [this.X(p.dx), this.Y(p.dy), false] : [this.X(x), this.Y(y), true]; };
    const spots = [];
    c.lineCap = 'butt';
    for (const front of chain ? [false, true] : [true]) {
      for (const h of r.routes.values()) {
        if (!used.has(h.to) && !chain?.has(h.to)) continue;
        if (chain && chain.has(h.to) !== front) continue;
        const [ax, ay, left] = end(h.from, h.x1, h.y1), [bx, by, gone] = end(h.to, h.x2, h.y2);
        if (front && left) spots.push([ax, ay]);
        if (front && gone) spots.push([bx, by]);
        const d = Math.hypot(bx - ax, by - ay);
        c.beginPath();
        c.globalAlpha = front ? 1 : 0.18;
        if (d < gap + 8) continue;
        const ux = (bx - ax) / d, uy = (by - ay) / d, tx = bx - ux * gap, ty = by - uy * gap, back = 9, half = 4.5;
        c.moveTo(ax, ay); c.lineTo(tx - ux * back, ty - uy * back);
        c.strokeStyle = WHITE;
        c.lineWidth = 5;
        c.stroke();
        c.strokeStyle = c.fillStyle = RED;
        c.lineWidth = chain ? 3 : 2;
        c.stroke();
        c.beginPath();
        c.moveTo(tx, ty);
        c.lineTo(tx - ux * back - uy * half, ty - uy * back + ux * half);
        c.lineTo(tx - ux * back + uy * half, ty - uy * back - ux * half);
        c.fill();
      }
    }
    c.globalAlpha = 1;
    // Where a hand-off happened and the person has since walked on.
    for (const [x, y] of spots) {
      c.fillStyle = WHITE;
      c.fillRect(x - 5, y - 5, 10, 10);
      c.fillStyle = RED;
      c.fillRect(x - 3.5, y - 3.5, 7, 7);
    }
  }

  line(c, a, b) {
    c.moveTo(this.X(a.dx), this.Y(a.dy));
    c.lineTo(this.X(b.dx), this.Y(b.dy));
  }

  drawConnections(c, t) {
    c.lineCap = 'butt';
    const one = this.selection.peers.size === 1 ? [...this.selection.peers][0] : null, near = one ?? this.hover;
    if (this.show.range || one !== null) {
      c.beginPath();
      for (const key of model.inRange) {
        const a = model.peers.get(Math.floor(key / 1e6)), b = model.peers.get(key % 1e6);
        if (!a || !b || (!this.show.range && a.id !== one && b.id !== one)) continue;
        this.line(c, a, b);
      }
      c.strokeStyle = CHARCOAL;
      c.lineWidth = 1;
      c.globalAlpha = this.show.range ? 0.18 : 0.6;
      c.setLineDash([2, 4]);
      c.stroke();
      c.setLineDash([]);
      c.globalAlpha = 1;
    }
    for (const [key, s] of model.contacts) {
      const a = model.peers.get(s.a), b = model.peers.get(s.b);
      const age = model.now - s.at, seen = t - s.wall;
      if (!a || !b) { model.contacts.delete(key); continue; }
      if (!this.show.contacts) continue;
      if (seen < SYNC_FADE_MS) {
        c.beginPath();
        this.line(c, a, b);
        c.strokeStyle = CHARCOAL;
        c.lineWidth = this.follow ? 1.5 : 2.5;
        c.globalAlpha = (this.follow ? 0.5 : 0.85) - 0.4 * Math.max(0, seen / SYNC_FADE_MS);
        c.stroke();
      } else if (model.inRange.has(key)) {
        c.beginPath();
        this.line(c, a, b);
        const mine = near === a.id || near === b.id;
        c.strokeStyle = mine ? CHARCOAL : GREY;
        c.lineWidth = mine ? 1.5 : 1;
        c.globalAlpha = mine ? 0.8 : 0.5 - 0.3 * Math.min(1, age / CONTACT_FADE_MS);
        c.stroke();
      }
    }
    c.globalAlpha = 1;
  }

  drawDensity(c) {
    const cells = new Map();
    const add = (p) => {
      if (!p) return;
      const key = Math.floor(p.dx / 10) * 1024 + Math.floor(p.dy / 10);
      cells.set(key, (cells.get(key) || 0) + 1);
    };
    if (this.density === 'sync') {
      for (const {a} of model.contacts.values()) add(model.peers.get(a));
    } else if (this.density === 'delivery') {
      if (this.follow) for (const id of this.follow.holders.keys()) add(model.peers.get(id));
    } else for (const p of model.peers.values()) add(p);
    const max = Math.max(1, ...cells.values());
    c.fillStyle = CHARCOAL;
    const size = 10 * this.scale;
    for (const [key, count] of cells) {
      c.globalAlpha = .12 + .65 * Math.sqrt(count / max);
      c.fillRect(this.X(Math.floor(key / 1024) * 10), this.Y(key % 1024 * 10), size, size);
    }
    c.globalAlpha = 1;
  }

  drawPeers(c) {
    const r = this.radius(), rec = this.follow;
    const list = [];
    for (const p of model.peers.values()) {
      if (model.focus) {
        const x = this.X(p.dx), y = this.Y(p.dy);
        if (x < -25 || y < -25 || x > this.w + 25 || y > this.h + 25) continue;
        if (this.scale < 4 && p.channel !== model.focus && !rec?.holders.has(p.id) && !this.selection.peers.has(p.id)) continue;
      }
      list.push({ p, h: rec?.holders.get(p.id), sub: rec ? p.channel === rec.channel : p.channel !== null });
    }
    // Draw what matters on top: idle, then carrying, then subscribers.
    list.sort((a, b) => (a.sub * 2 + !!a.h) - (b.sub * 2 + !!b.h));
    c.textAlign = 'center';
    c.textBaseline = 'middle';
    for (const { p, h, sub } of list) {
      const x = this.X(p.dx), y = this.Y(p.dy), carrying = h?.kind === RELAY;
      const size = sub ? r * 1.15 : carrying ? r * 0.85 : r * 0.65;
      const disc = (radius, fill) => { c.beginPath(); c.arc(x, y, radius, 0, 7); c.fillStyle = fill; c.fill(); };
      const ring = (radius, width, color) => { c.beginPath(); c.arc(x, y, radius, 0, 7); c.strokeStyle = color; c.lineWidth = width; c.stroke(); };
      disc(size + 2, WHITE);
      const has = sub && h?.kind === SUBSCRIBED, source = rec ? p.id === rec.from : p.role === 'SCOUT';
      if (!sub) {
        disc(size, carrying ? TEAL : GREY);
        ring(size, carrying ? 1.5 : 1, CHARCOAL);
      } else if (rec) {
        disc(size, has || source ? RED : WHITE);
        if (!has && !source) ring(size - 1, 2.5, RED);
      } else {
        disc(size, source ? CHARCOAL : WHITE);
        if (!source) ring(size - 1, 2, CHARCOAL);
      }
      if (sub && source) disc(size * 0.38, WHITE);
      else if (sub && size >= 11) {
        c.font = `700 ${Math.round(size * 0.95)}px "Roboto Mono", monospace`;
        c.fillStyle = has ? WHITE : CHARCOAL;
        c.fillText(String(p.channel), x, y + 1);
      }
      if (p.role === 'BACKBONE') ring(size + 4, 1.5, CHARCOAL);
      if (this.selection.peers.has(p.id)) ring(size + 5, 3, CHARCOAL);
      else if (this.hover === p.id || this.shown?.to === p.id || this.shown?.walker === p.id) ring(size + 4, 2, CHARCOAL);
    }
  }

  drawPulses(c, t) {
    this.pulses = this.pulses.filter((u) => t - u.at < PULSE_MS);
    for (const u of this.pulses) {
      const a = model.peers.get(u.from), b = model.peers.get(u.to);
      if (!a || !b) continue;
      const f = Math.max(0, (t - u.at) / PULSE_MS);
      c.beginPath();
      this.line(c, a, b);
      c.strokeStyle = u.kind === SUBSCRIBED ? RED : TEAL;
      c.lineWidth = 4;
      c.globalAlpha = 1 - f;
      c.stroke();
      c.globalAlpha = 1;
      if (this.calm.matches) continue;
      const e = 1 - (1 - f) ** 2;
      c.beginPath();
      c.arc(this.X(a.dx + (b.dx - a.dx) * e), this.Y(a.dy + (b.dy - a.dy) * e), 5, 0, 7);
      c.fillStyle = u.kind === SUBSCRIBED ? RED : TEAL;
      c.fill();
      c.strokeStyle = CHARCOAL;
      c.lineWidth = 1.5;
      c.stroke();
    }
  }

  drawDraft(c) {
    const d = this.draft;
    if (!d) return;
    c.strokeStyle = CHARCOAL;
    c.lineWidth = 2;
    if (d.kind === 'path') {
      c.lineJoin = c.lineCap = 'round';
      c.lineWidth = 3;
      this.trace(c, d.points);
      c.stroke();
    } else if (d.kind === 'ghost') {
      c.globalAlpha = 0.55;
      for (const [x, y] of d.points) {
        c.beginPath();
        c.arc(this.X(x), this.Y(y), this.radius(), 0, 7);
        c.stroke();
      }
      c.globalAlpha = 1;
    } else {
      c.setLineDash([5, 4]);
      c.strokeRect(this.X(Math.min(d.x0, d.x1)), this.Y(Math.min(d.y0, d.y1)), Math.abs(d.x1 - d.x0) * this.scale, Math.abs(d.y1 - d.y0) * this.scale);
      c.setLineDash([]);
    }
  }
}
