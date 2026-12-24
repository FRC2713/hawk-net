// The page's copy of the run: a snapshot, then every change the simulator streams.

export const RELAY = 1;
export const SUBSCRIBED = 2;
/** A connection fades over this long after the pair last synced, but stays drawn while they are in range. */
export const CONTACT_FADE_MS = 120_000;
const HISTORY_POINTS = 1500;

export const model = {
  scene: null,
  now: 0, match: 0, nextMatch: 0, paused: false, speed: 5, actual: 0, canUndo: false,
  venues: [], routingFlags: [], maxChannels: 24,
  peers: new Map(),      // id -> {id, role, channel, motion, pathId, x, y (metres, latest), dx, dy (drawn)}
  records: new Map(),    // no -> {no, channel, from, at, x, y, holders: Map(id -> {kind, hops, at}), arrivals: Map(id -> ms),
                         //        routes: Map(id -> the hand-off that first gave them the Record)}
  contacts: new Map(),   // pair key -> {a, b, at (sim ms), wall (last seen open)}
  inRange: new Set(),    // pair keys within radio range
  history: new Map(),    // id -> [[sim ms, x, y], ...] footsteps of people on paths
};

export const pairKey = (a, b) => (a < b ? a * 1e6 + b : b * 1e6 + a);
export const teamName = (channel) => `Team ${channel}`;

export const ROLE_NAMES = { SCOUT: 'Scout', MEMBER: 'Team member', RELAY: 'Relay Peer', BACKBONE: 'Backbone relay' };

export async function send(type, body = {}) {
  let res;
  try {
    res = await fetch('command', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ type, ...body }) });
  } catch {
    throw new Error('The simulator did not answer.');
  }
  const reply = await res.json();
  if (!res.ok) throw new Error(reply.error || 'The simulator refused that.');
  return reply;
}

function applyScene(scene) {
  model.scene = scene;
  const seen = new Set();
  for (const p of scene.peers) {
    seen.add(p.id);
    const old = model.peers.get(p.id);
    if (old) Object.assign(old, { role: p.role, channel: p.channel ?? null, motion: p.motion, pathId: p.pathId ?? null });
    else model.peers.set(p.id, { id: p.id, role: p.role, channel: p.channel ?? null, motion: p.motion, pathId: p.pathId ?? null, x: p.x, y: p.y, dx: p.x, dy: p.y });
  }
  for (const id of model.peers.keys()) {
    if (seen.has(id)) continue;
    model.peers.delete(id);
    model.history.delete(id);
    for (const [k, c] of model.contacts) if (c.a === id || c.b === id) model.contacts.delete(k);
  }
}

function applyClock(d) {
  for (const k of ['now', 'match', 'nextMatch', 'paused', 'speed', 'actual', 'canUndo', 'focus', 'stats', 'stopAt']) if (d[k] !== undefined) model[k] = d[k];
}

/**
 * Where to draw a footstep: pulled halfway to the middle of the path. People sway and jostle, and a trail that
 * shows it hides the route.
 */
function footstep(p) {
  const line = model.scene.lines[p.pathId];
  let best = null, bestD = 6;
  for (let i = 1; line && i < line.length; i++) {
    const [ax, ay] = line[i - 1], ux = line[i][0] - ax, uy = line[i][1] - ay, len = ux * ux + uy * uy;
    const f = len ? Math.min(1, Math.max(0, ((p.x - ax) * ux + (p.y - ay) * uy) / len)) : 0;
    const x = ax + ux * f, y = ay + uy * f, d = Math.hypot(p.x - x, p.y - y);
    if (d < bestD) { bestD = d; best = [x, y]; }
  }
  return best ? [(p.x + best[0]) / 2, (p.y + best[1]) / 2] : [p.x, p.y];
}

function applyPositions(flat, jump) {
  for (let i = 0; i < flat.length; i += 3) {
    const p = model.peers.get(flat[i]);
    if (!p) continue;
    p.x = flat[i + 1] / 100;
    p.y = flat[i + 2] / 100;
    if (jump) { p.dx = p.x; p.dy = p.y; }
    if (p.pathId === null) continue;
    let h = model.history.get(p.id);
    if (!h) model.history.set(p.id, (h = []));
    const last = h[h.length - 1];
    if (model.focus && last && model.now - last[0] < 1000) continue;
    const [x, y] = footstep(p);
    if (!last || Math.hypot(x - last[1], y - last[2]) > 0.8) h.push([model.now, x, y]);
    if (h.length > HISTORY_POINTS) h.splice(0, h.length - HISTORY_POINTS);
  }
}

function addRecord(r) {
  r = { ...r, x: r.x / 100, y: r.y / 100, holders: new Map(), arrivals: new Map(), routes: new Map() };
  r.holders.set(r.from, { kind: SUBSCRIBED, hops: 0, at: r.at });
  model.records.set(r.no, r);
  return r;
}

/** One hand-off [record, from, to, kind, hops, at, x1, y1, x2, y2] or one removal [record, peer]. */
function applyChange(c) {
  const r = model.records.get(c[0]);
  if (!r) return;
  if (c.length === 2) { r.holders.delete(c[1]); return; }
  r.holders.set(c[2], { kind: c[3], hops: c[4], at: c[5] });
  if (!r.routes.has(c[2]) && c[2] !== r.from) {
    r.routes.set(c[2], { from: c[1], to: c[2], kind: c[3], at: c[5], x1: c[6] / 100, y1: c[7] / 100, x2: c[8] / 100, y2: c[9] / 100 });
  }
  if (c[3] === SUBSCRIBED && !r.arrivals.has(c[2])) r.arrivals.set(c[2], c[5]);
}

function applyLinks(flat) {
  model.inRange.clear();
  for (let i = 0; i < flat.length; i += 2) model.inRange.add(pairKey(flat[i], flat[i + 1]));
  // A pair that walked apart has to sync again to count as connected. Range arrives twice a second, so allow for lag.
  const wall = performance.now();
  for (const [k, c] of model.contacts) if (!model.inRange.has(k) && wall - c.wall > 1000) model.contacts.delete(k);
}

function applySessions(list, wall) {
  for (const [a, b] of list) model.contacts.set(pairKey(a, b), { a, b, at: model.now, wall });
}

/** Subscribers a Record still has to reach or has reached, not counting its publisher. */
export function audience(r) {
  let total = 0, has = 0;
  for (const p of model.peers.values()) {
    if (p.channel !== r.channel || p.id === r.from) continue;
    total++;
    if (r.holders.get(p.id)?.kind === SUBSCRIBED) has++;
  }
  return { total, has };
}

export function carriers(r) {
  let n = 0;
  for (const h of r.holders.values()) if (h.kind === RELAY) n++;
  return n;
}

// ---- how a Record travelled ----

/** Walking at least this far between getting a Record and passing it on counts as carrying it on foot. */
const CARRY_M = 15;

/** The hand-offs that brought the Record to one Peer, publisher first. */
export function chainTo(r, id) {
  const chain = [], seen = new Set();
  for (let hop = r.routes.get(id); hop && !seen.has(hop.to); hop = r.routes.get(hop.from)) { seen.add(hop.to); chain.unshift(hop); }
  return chain;
}

/** The hand-offs on the way to any subscriber, and until when each holder was carrying it along such a route. */
export function deliveredBy(r) {
  const size = r.arrivals.size + r.routes.size;
  if (r.delivered?.size === size) return r.delivered;
  const used = new Set(), until = new Map();
  for (const id of r.arrivals.keys()) {
    for (const hop of chainTo(r, id)) {
      used.add(hop.to);
      until.set(hop.from, Math.max(until.get(hop.from) ?? 0, hop.at));
    }
  }
  return (r.delivered = { size, used, until });
}

export function areaName(x, y) {
  return model.scene.areas.findLast((a) => x >= a.x && x <= a.x + a.w && y >= a.y && y <= a.y + a.h)?.name ?? null;
}

/** The longest walk with the Record on the way to one Peer: {id, metres}, or null if it came by radio alone. */
function walkTo(r, id) {
  let best = null;
  for (const hop of chainTo(r, id)) {
    const got = r.routes.get(hop.from), [x, y] = got ? [got.x2, got.y2] : hop.from === r.from ? [r.x, r.y] : [hop.x1, hop.y1];
    const metres = Math.hypot(hop.x1 - x, hop.y1 - y);
    if (metres >= CARRY_M && metres > (best?.metres ?? 0)) best = { id: hop.from, metres };
  }
  return best;
}

/** The first subscriber reached in each area, in order: {area, id, after (ms), walk}. */
export function firstArrivals(r) {
  const found = new Map();
  for (const [id, at] of [...r.arrivals].sort((a, b) => a[1] - b[1])) {
    const hop = r.routes.get(id);
    if (!hop) continue;
    const area = areaName(hop.x2, hop.y2);
    if (area !== null && !found.has(area)) found.set(area, { area, id, after: at - r.at, walk: walkTo(r, id) });
  }
  return [...found.values()];
}

/** Where the subscribers still waiting are standing: [[place or null, how many], ...], most first. */
export function waiting(r) {
  const places = new Map();
  for (const p of model.peers.values()) {
    if (p.channel !== r.channel || r.holders.get(p.id)?.kind === SUBSCRIBED || p.id === r.from) continue;
    const place = areaName(p.x, p.y);
    places.set(place, (places.get(place) ?? 0) + 1);
  }
  return [...places].sort((a, b) => b[1] - a[1]);
}

export function connect(on) {
  const source = new EventSource('events');
  source.addEventListener('snapshot', (e) => {
    const d = JSON.parse(e.data);
    for (const m of [model.peers, model.records, model.contacts, model.history]) m.clear();
    applyClock(d);
    model.trimmed = d.trimmed;
    model.venues = d.venues;
    model.routingFlags = d.routingFlags;
    model.maxChannels = d.maxChannels;
    applyScene(d.scene);
    applyPositions(d.p, true);
    applyLinks(d.links);
    d.records.forEach(addRecord);
    d.handoffs.forEach(applyChange);
    // The hand-off list may be trimmed and lacks removals, so who holds what comes from the snapshot itself.
    const held = new Set(d.holds.map(([no, id]) => `${no}/${id}`));
    for (const r of model.records.values()) for (const id of r.holders.keys()) if (!held.has(`${r.no}/${id}`)) r.holders.delete(id);
    for (const [no, id, kind] of d.holds) {
      const r = model.records.get(no);
      if (!r.holders.has(id)) r.holders.set(id, { kind, hops: null, at: r.at });
    }
    on.snapshot();
  });
  source.addEventListener('scene', (e) => { applyScene(JSON.parse(e.data)); on.scene(); });
  source.addEventListener('frame', (e) => {
    const d = JSON.parse(e.data);
    const wall = performance.now();
    applyClock(d);
    applyPositions(d.p, false);
    if (d.links) applyLinks(d.links);
    if (model.focus) model.contacts.clear();
    applySessions(d.open, wall);
    if (d.sessions) applySessions(d.sessions, wall);
    const published = (d.records ?? []).map(addRecord);
    (d.changes ?? []).forEach(applyChange);
    on.frame(published, d.changes ?? []);
  });
  source.addEventListener('open', () => on.online(true));
  source.addEventListener('error', () => on.online(false));
}
