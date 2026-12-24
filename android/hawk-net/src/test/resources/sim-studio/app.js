// Tools, panels and playback controls. The simulator owns the scene; this page sends commands and draws the result.
import { model, send, connect, audience, carriers, chainTo, firstArrivals, waiting, areaName, teamName, ROLE_NAMES, SUBSCRIBED } from './model.js';
import { View } from './view.js';

const $ = (id) => document.getElementById(id);
const canvas = $('floor');
const view = new View(canvas);
const sel = view.selection;

const HINTS = {
  select: 'Click to edit, drag to move, double-click a Peer to publish.',
  peers: 'Click the floor to place Peers. Escape when you are done.',
  path: 'Drag to draw the route people walk. End where you started to make a loop.',
  area: 'Drag out a rectangle to label part of the floor. Try Stands, Pits or Field.',
  stop: 'Click the path where people should pause.',
};
const IDEAS = {
  'Regional event': ['Delete the “Stands to pits” path, then publish again. Does the pit crew still get it?', 'Place a Backbone relay halfway to the pits, then restart and let the match end by itself. Is it faster than last run?', 'End the match now. Which gets to the pits first, the crowd or a drive team?'],
  'Two rooms, one courier': ['Put 4 people on the Courier path, then restart and let the match end by itself. Is it faster than last run?', 'Raise the courier’s average pause to 200 seconds, then publish again.', 'Place Relay Peers in a line between the rooms until radio alone can cross.'],
};
const OWN_IDEAS = ['Place two groups far apart, then join them with a path.', 'Publish with 1 walker on the path, then with 5.', 'Place Relay Peers in the gap until radio alone can cross it.'];
/** What each experimental option changes; docs/simulation.md has the detail. */
const ROUTING = {
  'member-sync': 'Teammates pass their own Records on with no hop limit.',
  'hop-reset': 'Each subscriber restarts the hop count at 3, so Records travel further.',
  'hop-reset-0': 'Each subscriber restarts the hop count at 0, so Records also spread widely again.',
  'focus-ranked': 'Prefer relays closer to a subscriber, with at most three others per Record.',
  'focus-adaptive': 'Only relays closer to a subscriber, unless new Peers have just appeared.',
  'focus-strict': 'Only ever relays closer to a subscriber.',
  'copy-tickets': 'Each Record starts with four copies to hand out, instead of counting hops.',
  'anchors': 'Relays track how far they are from up to four subscribers per Channel.',
  'shared-anchors': 'Nearby subscribers share one anchor. Needs anchors.',
  'compact-manifest': 'Smaller lists of what each Peer holds.',
  'compact-want': 'Smaller requests for missing Records.',
  'coalesce-sync': 'Wait 30 seconds before syncing again with the same Peer, unless they share a team.',
};
let tool = 'select';
let addingStop = false;
const place = { role: 'SCOUT', channel: 1, count: 5, motion: 'STILL' };
let pathPeople = 6;
let alwaysNewest = false;
let tipHidden = false;
try { tipHidden = localStorage.getItem('sim-studio-tip') === 'hidden'; } catch { /* storage is off */ }

// ---- small helpers ----

let toastTimer;
function toast(text) {
  $('toast').textContent = text;
  $('toast').hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => ($('toast').hidden = true), 5000);
}
const act = (type, body) => send(type, body).catch((e) => { toast(e.message); return null; });

const time = (ms) => {
  const s = Math.max(0, Math.floor(ms / 1000));
  const h = Math.floor(s / 3600), m = Math.floor(s / 60) % 60;
  return `${h ? `${h}:${String(m).padStart(2, '0')}` : m}:${String(s % 60).padStart(2, '0')}`;
};
const esc = (s) => String(s).replace(/[&<>"']/g, (ch) => `&#${ch.charCodeAt(0)};`);
const setText = (el, text) => { if (el.textContent !== text) el.textContent = text; };

/** Sends at most one command at a time during a drag, always ending with the latest value. */
function streamer(type) {
  let busy = false, next = null;
  const pump = async () => {
    busy = true;
    while (next) { const body = next; next = null; await act(type, body); }
    busy = false;
  };
  return (body) => { next = body; if (!busy) pump(); };
}
const streamMoves = streamer('movePeers');
const streamPath = streamer('updatePath');

// ---- selection and tools ----

function select(what = {}) {
  sel.peers = new Set(what.peers ?? []);
  sel.path = what.path ?? null;
  sel.area = what.area ?? null;
  addingStop = false;
  renderHint();
  renderInspector(true);
}

function setTool(next) {
  tool = next;
  view.draft = null;
  view.hover = null;
  document.querySelectorAll('[data-tool]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.tool === tool)));
  canvas.style.cursor = tool === 'select' ? 'default' : 'crosshair';
  select();
}

function renderHint() {
  const done = model.scene ? [model.peers.size > 0, model.scene.paths.length > 0, model.records.size > 0] : [];
  const steps = model.scene?.name === 'Empty floor' && !startHidden && done.includes(false), blank = steps && !done.includes(true) && tool === 'select';
  $('start').hidden = !steps;
  $('start').classList.toggle('small', !blank);
  document.querySelectorAll('#start li').forEach((li, i) => {
    li.classList.toggle('done', done[i]);
    li.classList.toggle('next', i === done.indexOf(false) && (blank || tool === 'select'));
  });
  const key = addingStop ? 'stop' : tool;
  $('hint').hidden = blank || (key === 'select' && tipHidden);
  $('hint-close').hidden = key !== 'select';
  setText($('hint-text'), HINTS[key]);
  $('hint-more').hidden = key !== 'select';
}
$('hint-close').addEventListener('click', () => {
  tipHidden = true;
  try { localStorage.setItem('sim-studio-tip', 'hidden'); } catch { /* storage is off */ }
  renderHint();
});
let startHidden = false;
$('start-close').addEventListener('click', () => { startHidden = true; renderHint(); });
$('start').addEventListener('click', (e) => {
  const step = e.target.dataset.start;
  if (step === 'publish') $('publish').click(); else if (step) setTool(step);
});

/** Seats for a group placed with one click: close together, like people standing and talking. */
function groupSpots([x, y], n) {
  return Array.from({ length: n }, (_, i) => {
    const r = i === 0 ? 0 : 1.9 * Math.sqrt(i), a = i * 2.39996;
    return [x + r * Math.cos(a), y + r * Math.sin(a)];
  });
}

async function removeSelection() {
  if (sel.peers.size) await act('deletePeers', { ids: [...sel.peers] });
  else if (sel.path !== null) await act('deletePath', { id: sel.path });
  else if (sel.area !== null) await act('deleteArea', { id: sel.area });
  else return;
  select();
}

// ---- pointer ----

let drag = null;
const spot = (e) => { const r = canvas.getBoundingClientRect(); return [e.clientX - r.left, e.clientY - r.top]; };

canvas.addEventListener('contextmenu', (e) => e.preventDefault());
canvas.addEventListener('pointerdown', (e) => {
  if (!model.scene) return;
  const [x, y] = spot(e), at = view.toFloor(x, y);
  canvas.setPointerCapture(e.pointerId);
  canvas.classList.add('quiet');
  $('tip').hidden = true;
  if (e.button !== 0) { drag = { kind: 'pan', x, y }; return; }
  if (addingStop) {
    const hit = view.pathAt(x, y, sel.path, 30);
    const path = model.scene.paths.find((p) => p.id === sel.path);
    if (hit && path) act('updatePath', { id: path.id, stops: [...path.stops, hit.along] });
    addingStop = false;
    renderHint();
    renderInspector(true);
    return;
  }
  if (tool === 'peers') {
    const { role, channel, count, motion } = place;
    act('addPeers', { points: groupSpots(at, count), role, channel, motion });
    return;
  }
  if (tool === 'path') { view.draft = { kind: 'path', points: [at] }; drag = { kind: 'path' }; return; }
  if (tool === 'area') { view.draft = { kind: 'area', x0: at[0], y0: at[1], x1: at[0], y1: at[1] }; drag = { kind: 'area' }; return; }

  const handle = view.handleAt(x, y);
  if (handle >= 0) { drag = { kind: 'handle', index: handle, id: sel.path, points: model.scene.paths.find((p) => p.id === sel.path).points.map((p) => [...p]) }; return; }
  const peer = view.peerAt(x, y);
  if (peer) {
    if (e.shiftKey) {
      const next = new Set(sel.peers);
      if (!next.delete(peer.id)) next.add(peer.id);
      select({ peers: next });
      return;
    }
    if (!sel.peers.has(peer.id)) select({ peers: [peer.id] });
    drag = { kind: 'peers', at, moved: false, start: [...sel.peers].map((id) => model.peers.get(id)).filter(Boolean).map((p) => [p.id, p.x, p.y]) };
    return;
  }
  drag = { kind: 'marquee', at, x, y, moved: false, keep: e.shiftKey ? [...sel.peers] : [] };
});

canvas.addEventListener('pointermove', (e) => {
  if (!model.scene) return;
  const [x, y] = spot(e), at = view.toFloor(x, y);
  if (!drag) {
    if (tool === 'peers') view.draft = { kind: 'ghost', points: groupSpots(at, place.count) };
    showTip(x, y);
    return;
  }
  if (drag.kind === 'pan') { view.pan(x - drag.x, y - drag.y); drag.x = x; drag.y = y; }
  if (drag.kind === 'path') {
    const pts = view.draft.points, last = pts[pts.length - 1];
    if (Math.hypot(at[0] - last[0], at[1] - last[1]) * view.scale > 3) pts.push(at);
  }
  if (drag.kind === 'area') { view.draft.x1 = at[0]; view.draft.y1 = at[1]; }
  if (drag.kind === 'handle') {
    drag.points[drag.index] = at;
    streamPath({ id: drag.id, points: drag.points });
  }
  if (drag.kind === 'peers') {
    const dx = at[0] - drag.at[0], dy = at[1] - drag.at[1];
    if (!drag.moved && Math.hypot(dx, dy) * view.scale < 4) return;
    drag.moved = true;
    streamMoves({ moves: drag.start.map(([id, px, py]) => [id, px + dx, py + dy]) });
  }
  if (drag.kind === 'marquee') {
    if (!drag.moved && Math.hypot(x - drag.x, y - drag.y) < 4) return;
    drag.moved = true;
    view.draft = { kind: 'marquee', x0: drag.at[0], y0: drag.at[1], x1: at[0], y1: at[1] };
  }
});

canvas.addEventListener('pointerup', async (e) => {
  const d = drag, draft = view.draft;
  drag = null;
  if (!d) return;
  if (d.kind === 'path') {
    view.draft = null;
    const made = await act('addPath', { points: draft.points, people: pathPeople });
    if (made) { setTool('select'); select({ path: made.id }); }
  } else if (d.kind === 'area') {
    view.draft = null;
    const w = Math.abs(draft.x1 - draft.x0), h = Math.abs(draft.y1 - draft.y0);
    if (w < 1 || h < 1) return;
    const made = await act('addArea', { name: 'New area', x: Math.min(draft.x0, draft.x1), y: Math.min(draft.y0, draft.y1), w, h });
    if (made) { setTool('select'); select({ area: made.id }); $('area-name')?.select(); }
  } else if (d.kind === 'marquee') {
    view.draft = null;
    if (d.moved) {
      const inside = [...model.peers.values()].filter((p) => p.dx >= Math.min(draft.x0, draft.x1) && p.dx <= Math.max(draft.x0, draft.x1)
        && p.dy >= Math.min(draft.y0, draft.y1) && p.dy <= Math.max(draft.y0, draft.y1)).map((p) => p.id);
      select({ peers: [...d.keep, ...inside] });
    } else {
      const [x, y] = spot(e), hit = view.pathAt(x, y);
      if (hit) select({ path: hit.path.id });
      else { const area = view.areaAt(x, y); select(area ? { area: area.id } : {}); }
    }
  }
});
canvas.addEventListener('pointercancel', () => { drag = null; view.draft = null; });
canvas.addEventListener('pointerleave', () => { if (!drag) { view.draft = null; $('tip').hidden = true; view.hover = null; } });
canvas.addEventListener('dblclick', (e) => {
  if (tool !== 'select' || !model.scene) return;
  const p = view.peerAt(...spot(e));
  if (p) publish(p.id);
});
canvas.addEventListener('wheel', (e) => {
  e.preventDefault();
  if (e.ctrlKey || e.metaKey) view.zoom(Math.exp(-e.deltaY * 0.01), ...spot(e));
  else view.pan(-e.deltaX, -e.deltaY);
}, { passive: false });

function describe(p, how = 'Double-click to publish') {
  const who = p.channel === null ? ROLE_NAMES[p.role] : `${teamName(p.channel)} ${ROLE_NAMES[p.role].toLowerCase()}`;
  const r = view.follow, h = r?.holders.get(p.id), lines = [];
  if (r) {
    const hop = r.routes.get(p.id);
    if (p.id === r.from) lines.push('Published this Record');
    else if (h?.kind === SUBSCRIBED && hop) {
      const n = chainTo(r, p.id).length;
      lines.push(`Got it ${time(hop.at - r.at)} after publishing, from Peer ${hop.from}`, n === 1 ? 'Straight from the publisher' : `${n} hand-offs from the publisher`);
    } else if (h?.kind === SUBSCRIBED) lines.push('Has the Record');
    else if (h) lines.push('Carrying the Record for others');
    else if (p.channel === r.channel) lines.push('Still waiting for the Record');
  }
  if (p.channel !== null) lines.push(how);
  return `<b>${who}</b><span>Peer ${p.id}</span>${lines.map((l) => `<span>${l}</span>`).join('')}`;
}

let tipHtml = '';
function showTip(x, y) {
  const p = tool === 'select' ? view.peerAt(x, y) : null, tip = $('tip');
  view.hover = p?.id ?? null;
  if (tool === 'select' && !addingStop) canvas.style.cursor = p || view.handleAt(x, y) >= 0 || view.pathAt(x, y) ? 'pointer' : 'default';
  tip.hidden = !p;
  if (!p) return;
  const html = describe(p);
  if (html !== tipHtml) { tipHtml = html; tip.innerHTML = html; }
  tip.style.left = `${Math.max(4, Math.min(x + 16, view.w - tip.offsetWidth - 8))}px`;
  tip.style.top = `${y + 18 + tip.offsetHeight > view.h ? y - tip.offsetHeight - 14 : y + 18}px`;
}

document.addEventListener('keydown', (e) => {
  if ($('settings').open) return;
  const typing = e.target.closest('input:not([type=checkbox]):not([type=radio]), select, textarea');
  if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'z' && !typing) { e.preventDefault(); act('undo'); return; }
  if (typing || e.metaKey || e.ctrlKey || e.altKey) return;
  const tools = { v: 'select', n: 'peers', p: 'path', a: 'area' };
  if (tools[e.key.toLowerCase()]) setTool(tools[e.key.toLowerCase()]);
  else if (e.key === 'Escape') setTool('select');
  else if (e.key === 'Delete' || e.key === 'Backspace') { e.preventDefault(); removeSelection(); }
  else if (e.target === canvas && (e.key === '.' || e.key === ',')) stepPeer(e.key === '.' ? 1 : -1);
  else if (e.target === canvas && e.key === 'Enter' && sel.peers.size === 1) publish([...sel.peers][0]);
  else if (e.target === canvas && ARROWS[e.key]) {
    e.preventDefault();
    const [dx, dy] = ARROWS[e.key], m = e.shiftKey ? 5 : 1;
    if (sel.peers.size) streamMoves({ moves: [...sel.peers].map((id) => model.peers.get(id)).filter(Boolean).map((p) => [p.id, p.x + dx * m, p.y + dy * m]) });
    else view.pan(-dx * 40, -dy * 40);
  } else if (e.key === ' ' && !e.target.closest('button, input')) { e.preventDefault(); $('play').click(); }
});

const ARROWS = { ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1] };
function stepPeer(by) {
  const ids = [...model.peers.keys()].sort((a, b) => a - b);
  if (!ids.length) return;
  if (tool !== 'select') setTool('select');
  const at = ids.indexOf([...sel.peers][0]);
  const id = at < 0 ? ids[by > 0 ? 0 : ids.length - 1] : ids[(at + by + ids.length) % ids.length];
  select({ peers: [id] });
  const lines = document.createElement('div');
  lines.innerHTML = describe(model.peers.get(id), 'Enter to publish');
  setText($('spoken'), [...lines.children].map((l) => l.textContent).join('. '));
}

// ---- inspector ----

const options = (pairs, chosen) => pairs.map(([v, label]) => `<option value="${v}"${String(v) === String(chosen) ? ' selected' : ''}>${esc(label)}</option>`).join('');
const teams = () => Array.from({ length: model.maxChannels }, (_, i) => [i + 1, teamName(i + 1)]);
const number = (id, label, value, min, max, step = 1) =>
  `<div class="field"><label for="${id}">${label}</label><input id="${id}" type="number" min="${min}" max="${max}" step="${step}" value="${value}"></div>`;
const choice = (id, label, list) => `<div class="field"><label for="${id}">${label}</label><select id="${id}">${list}</select></div>`;

function publish(id) {
  if (model.peers.get(id)?.channel == null) { toast('Relay Peers have no Channel, so they cannot publish.'); return; }
  act('publish', { id }).then((r) => { if (r) follow(r.no); });
}

const ROLE_HELP = [
  ['SCOUT', 'Team with a scout', 'The first Peer publishes a Record after every match. The rest are subscribed.'],
  ['MEMBER', 'Team members', 'Subscribed to the team’s Channel.'],
  ['RELAY', 'Relay Peers', 'Everyone else. They carry Records they cannot read.'],
  ['BACKBONE', 'Backbone relays', 'Plugged-in tablets that offer to carry more.'],
];

function placePanel() {
  return `<h2>Place Peers</h2>
    <div class="stack" role="radiogroup" aria-label="What to place">${ROLE_HELP.map(([v, name, help]) =>
      `<label class="choice"><input type="radio" name="place-role" id="place-${v}" value="${v}"${place.role === v ? ' checked' : ''}><span><b>${name}</b><br>${help}</span></label>`).join('')}</div>
    ${place.role === 'SCOUT' || place.role === 'MEMBER' ? choice('place-channel', 'Team', options(teams(), place.channel)) : ''}
    ${number('place-count', 'Peers per click', place.count, 1, 30)}
    ${choice('place-motion', 'They', options([['STILL', 'Stay put'], ['MILL', 'Mill about']], place.motion))}`;
}

function peersPanel() {
  const chosen = [...sel.peers].map((id) => model.peers.get(id)).filter(Boolean);
  const same = (f) => (chosen.every((p) => f(p) === f(chosen[0])) ? f(chosen[0]) : '');
  const one = chosen.length === 1 ? chosen[0] : null;
  const role = same((p) => p.role), motion = same((p) => (p.pathId === null ? p.motion : `path-${p.pathId}`));
  const mixed = (v) => (v === '' ? [['', 'Mixed']] : []);
  const channel = same((p) => p.channel ?? '');
  const subscribed = chosen.some((p) => p.channel !== null);
  return `<h2>${one ? `Peer ${one.id}` : `${chosen.length} Peers`}</h2>
    ${choice('peer-role', 'Role', options([...mixed(role), ...Object.entries(ROLE_NAMES)], role))}
    ${subscribed ? choice('peer-channel', 'Team', options([...mixed(channel), ...teams()], channel)) : ''}
    ${choice('peer-motion', 'Movement', options([...mixed(motion), ['STILL', 'Stay put'], ['MILL', 'Mill about'], ...model.scene.paths.map((p) => [`path-${p.id}`, `Walk: ${p.name}`])], motion))}
    <p class="note">A new role or team starts with no stored Records.</p>
    <div class="row">${one && one.channel !== null ? '<button type="button" id="peer-publish">Publish a Record</button>' : ''}
    <button type="button" id="remove">Delete</button></div>`;
}

function pathPanel(path) {
  const people = model.scene.peers.filter((p) => p.pathId === path.id).length;
  return `<h2>Path</h2>
    <div class="field"><label for="path-name">Name</label><input id="path-name" type="text" maxlength="60" value="${esc(path.name)}"></div>
    ${number('path-people', 'People on it', people, 0, 10000)}
    ${number('path-groupSize', 'Walk in groups of', path.groupSize, 1, 12)}
    ${number('path-speedMps', 'Walking speed, m/s', path.speedMps, 0.2, 4, 0.1)}
    ${number('path-spreadM', 'Stray from the line, m', path.spreadM, 0, 10, 0.5)}
    ${number('path-pauseSec', 'Average pause at a stop, s', path.pauseSec, 0, 3600, 5)}
    ${choice('path-departure', 'Leave the ends', options([['ANYTIME', 'After the pause'], ['MATCH', 'After each match']], path.departure))}
    ${path.departure === 'MATCH' ? number('path-groupsPerMatch', 'Groups per match (0 for all)', path.groupsPerMatch, 0, 100) : ''}
    <label class="choice"><input type="checkbox" id="path-loop"${path.loop ? ' checked' : ''}><span>Closed loop</span></label>
    <div class="row"><button type="button" id="path-send">Send everyone now</button>
    <button type="button" id="path-stop" aria-pressed="${addingStop}">Add a stop</button>
    ${path.stops.length ? `<button type="button" id="path-clear">Clear ${path.stops.length} stop${path.stops.length > 1 ? 's' : ''}</button>` : ''}
    <button type="button" id="remove">Delete path</button></div>
    <p class="note">Drag the round handles to reshape it. Deleting the path leaves its people standing where they are.</p>`;
}

const areaPanel = (a) => `<h2>Area</h2>
  <div class="field"><label for="area-name">Name</label><input id="area-name" type="text" maxlength="60" value="${esc(a.name)}"></div>
  <p class="note">Areas are labels. They do not block people or radio.</p>
  <div class="row"><button type="button" id="remove">Delete area</button></div>`;

let inspectorHtml = '';
function renderInspector(force = false) {
  if (!model.scene) return;
  const box = $('inspector');
  const typing = box.contains(document.activeElement) && document.activeElement.matches('input[type=text], input[type=number]');
  if (typing && !force) return;
  sel.peers.forEach((id) => { if (!model.peers.has(id)) sel.peers.delete(id); });
  const path = model.scene.paths.find((p) => p.id === sel.path), area = model.scene.areas.find((a) => a.id === sel.area);
  let html = '';
  if (tool === 'peers') html = placePanel();
  else if (tool === 'path') html = `<h2>Draw a path</h2>${number('new-people', 'People to put on it', pathPeople, 0, 10000)}<p class="note">You can change how they move after drawing.</p>`;
  else if (sel.peers.size) html = peersPanel();
  else if (path) html = pathPanel(path);
  else if (area) html = areaPanel(area);
  if (html === inspectorHtml) return;
  const focused = box.contains(document.activeElement) ? document.activeElement.id : null;
  inspectorHtml = html;
  box.innerHTML = html;
  box.hidden = !html;
  if (focused) $(focused)?.focus();
}

$('inspector').addEventListener('change', (e) => {
  const { id, value } = e.target, ids = [...sel.peers];
  if (!e.target.checkValidity()) { e.target.reportValidity(); return; }
  if (e.target.type === 'number' && value === '') { renderInspector(true); return; }
  if (e.target.name === 'place-role') place.role = value;
  else if (id === 'place-channel') place.channel = Number(value);
  else if (id === 'place-count') place.count = Number(value);
  else if (id === 'place-motion') place.motion = value;
  else if (id === 'new-people') pathPeople = Number(value);
  else if (id === 'peer-role') act('updatePeers', { ids, role: value, channel: place.channel });
  else if (id === 'peer-channel') act('updatePeers', { ids, channel: Number(value) });
  else if (id === 'peer-motion') act('updatePeers', value.startsWith('path-') ? { ids, motion: 'PATH', pathId: Number(value.slice(5)) } : { ids, motion: value });
  else if (id === 'path-people') act('pathPeople', { id: sel.path, count: Number(value) });
  else if (id === 'path-loop') act('updatePath', { id: sel.path, loop: e.target.checked });
  else if (id === 'path-name' || id === 'path-departure') act('updatePath', { id: sel.path, [id.slice(5)]: value });
  else if (id.startsWith('path-')) act('updatePath', { id: sel.path, [id.slice(5)]: Number(value) });
  else if (id === 'area-name') act('updateArea', { ...model.scene.areas.find((a) => a.id === sel.area), name: value });
  renderInspector();
});
$('inspector').addEventListener('click', (e) => {
  const id = e.target.closest('button')?.id;
  if (id === 'remove') removeSelection();
  if (id === 'peer-publish') publish([...sel.peers][0]);
  if (id === 'path-send') act('sendNow', { id: sel.path });
  if (id === 'path-clear') act('updatePath', { id: sel.path, stops: [] });
  if (id === 'path-stop') { addingStop = !addingStop; renderHint(); renderInspector(true); }
});

// ---- Record spread ----

function follow(no) {
  view.follow = model.records.get(no) ?? null;
  view.shown = pinned = null;
  wanted = view.follow ? null : no;
  renderFollow();
}
let pinned = null; // the step of the story clicked in the panel, kept lit on the map
let wanted = null; // a Record just published here whose frame has not arrived yet

function chart(r, firsts) {
  const W = 328, H = 168, L = 30, R = 8, T = 30, B = 26;
  const { total } = audience(r);
  const span = Math.max(60_000, model.now - r.at);
  const times = [...r.arrivals].filter(([id]) => { const p = model.peers.get(id); return p && p.channel === r.channel && r.holders.get(id)?.kind === SUBSCRIBED; }).map(([, at]) => at - r.at).sort((a, b) => a - b);
  const x = (ms) => L + (ms / span) * (W - L - R), y = (n) => H - B - (n / Math.max(1, total)) * (H - T - B);
  let d = `M${x(0)} ${y(0)}`;
  times.forEach((ms, i) => { d += `H${x(ms).toFixed(1)}V${y(i + 1).toFixed(1)}`; });
  const now = x(Math.max(0, model.now - r.at)).toFixed(1);
  d += `H${now}`;
  // Name the moment the Record first turned up somewhere new.
  let marks = '', clear = L + 20;
  for (const f of firsts) {
    const at = x(f.after), wide = f.area.length * 8 + 8;
    if (f.area === areaName(r.x, r.y) || at < clear) continue;
    const left = at + wide > W;
    if (left && at - wide < clear) continue;
    marks += `<path class="mark" d="M${at.toFixed(1)} ${T - 12}V${y(0)}"/><text class="place" x="${(at + (left ? -5 : 5)).toFixed(1)}" y="${T - 8}" text-anchor="${left ? 'end' : 'start'}">${esc(f.area)}</text>`;
    clear = left ? at + 12 : at + wide;
  }
  return `<svg viewBox="0 0 ${W} ${H}" role="img" aria-label="Subscribers reached over time since publishing">
    <path class="fill" d="${d}V${y(0)}Z"/><path class="all" d="M${L} ${y(total)}H${W - R}"/>${marks}<path class="axis" d="M${L} ${y(0)}H${W - R}"/>
    <path class="line" d="${d}"/>
    <text x="${L - 6}" y="${y(total) + 5}" text-anchor="end">${total}</text><text x="${L - 6}" y="${y(0) + 5}" text-anchor="end">0</text>
    <text x="${L}" y="${H - 6}">0:00</text><text x="${W - R}" y="${H - 6}" text-anchor="end">${time(span)}</text></svg>`;
}

// ---- comparing with what happened before ----

let run = { venue: null, now: 0, results: new Map() }, lastRun = null; // results: team -> its first Record's {has, total, last}

const result = (r) => ({ ...audience(r), at: r.at, last: Math.max(0, ...r.arrivals.values()) - r.at });

function noteRun() {
  const results = new Map();
  for (const r of model.records.values()) if (!results.has(r.channel)) results.set(r.channel, result(r));
  run = { venue: model.scene.name, now: model.now, results };
}

/** The same team's Record before this one, or its first in the run before a restart. */
function beforeHtml(r) {
  const earlier = [...model.records.values()].findLast((q) => q.channel === r.channel && q.no < r.no);
  const was = earlier ? result(earlier) : lastRun?.results.get(r.channel);
  if (!was?.total) return '';
  const name = earlier ? `Record ${earlier.no}` : 'Last run';
  const apart = !earlier && Math.abs(was.at - r.at) > 5000 ? ' Published at a different moment, so people were in different places.' : '';
  return `<p class="before">${name}, published at ${time(was.at)}: ${was.has >= was.total ? `everyone in ${time(was.last)}` : `reached ${was.has} of ${was.total}`}.${apart}</p>`;
}

const count = (n, one, many = `${one}s`) => `${n} ${n === 1 ? one : many}`;

function summaryHtml(r) {
  if (!r) {
    return model.peers.size
      ? '<h2>No Records yet</h2><p>A Record is one scouting report. Publish one below, or end the match and every scout publishes within a minute.</p>'
      : '<h2>No Records yet</h2><p>Place some Peers, then publish a Record to watch it spread.</p>';
  }
  const { total, has } = audience(r), n = carriers(r), last = Math.max(0, ...r.arrivals.values()) - r.at;
  const left = waiting(r).map(([place, k]) => `${k} ${place === null ? 'outside any area' : `in ${esc(place)}`}`);
  const story = !total ? 'No one else is on this team, so there is no one to reach.'
    : has >= total ? `Everyone has it, ${time(last)} after publishing.`
    : `Still waiting: ${left.join(', ')}.`;
  return `<h2>${teamName(r.channel)}</h2><p class="from">Record ${r.no}, published at ${time(r.at)}</p>
    <div class="score"><b>${has}/${total}</b><span>other ${teamName(r.channel)} Peers<br>have it</span></div>
    <div class="meter"><i style="width:${total ? (has / total) * 100 : 0}%"></i></div>
    <p>${story} ${n ? `${count(n, 'Peer')} outside the team ${n === 1 ? 'is' : 'are'} carrying it.` : ''}</p>${beforeHtml(r)}`;
}

const chartHtml = (r) => (r ? `<h3>Reached over time</h3><div class="chart">${chart(r, firstArrivals(r))}</div>` : '');

/** Kept apart from the chart, which changes all the time: a button replaced mid-click never gets the click. */
function stepsHtml(r) {
  if (!r) return '';
  const firsts = firstArrivals(r), home = areaName(r.x, r.y);
  const on = (id) => { const p = model.scene.paths.find((q) => q.id === model.peers.get(id)?.pathId); return p ? ` along ${esc(p.name)}` : ''; };
  const steps = firsts.filter((f) => f.area !== home || f.walk).map((f) => `<li><button type="button" id="step-${f.id}" data-to="${f.id}" data-walker="${f.walk?.id ?? ''}" aria-pressed="${pinned === f.id}" title="Show this route on the map"><time>${time(f.after)}</time><span><b>${esc(f.area)}</b>, Peer ${f.id}${f.walk
    ? `<span class="foot">Peer ${f.walk.id} carried it about ${Math.round(f.walk.metres)} m${on(f.walk.id)}</span>` : '<br>By radio, from Peer to Peer'}</span></button></li>`).join('');
  return `<h3>First teammate reached in each place</h3><ol class="steps"><li class="only"><time>0:00</time><span>Published${home === null ? '' : ` in <b>${esc(home)}</b>`} by Peer ${r.from}</span></li>${steps}</ol>`;
}

function recordsHtml(r) {
  if (!model.records.size) return '';
  const rows = [...model.records.values()].slice(-40).reverse().map((q) => {
    const { total, has } = audience(q);
    return `<li><button type="button" data-record="${q.no}" aria-current="${q === r}"><span>${teamName(q.channel)}</span><span class="n">${time(q.at)}</span>
      <span class="meter"><i style="width:${total ? (has / total) * 100 : 0}%"></i></span><span class="n">${has}/${total}</span></button></li>`;
  }).join('');
  return `<div class="stack"><h3>${model.focus ? teamName(model.focus) + ' Records' : 'All Records'}</h3><ul class="records" aria-label="Records">${rows}</ul>
    <label class="choice"><input type="checkbox" id="newest"${alwaysNewest ? ' checked' : ''}><span>Follow each new Record as it is published</span></label></div>`;
}

const drawn = {};
function redraw(id, html) {
  if (drawn[id] === html) return;
  drawn[id] = html;
  const box = $(id), active = document.activeElement, scroll = box.querySelector('.records')?.scrollTop;
  const refocus = box.contains(active) ? (active.dataset.record ? `[data-record="${active.dataset.record}"]` : `#${active.id}`) : null;
  box.innerHTML = html;
  box.hidden = !html;
  if (scroll) box.querySelector('.records')?.scrollTo(0, scroll);
  if (refocus) box.querySelector(refocus)?.focus({ preventScroll: true });
}

const dot = (inner) => `<svg viewBox="0 0 18 18" aria-hidden="true">${inner}</svg>`;
function renderKey() {
  const backbone = model.scene.peers.some((p) => p.role === 'BACKBONE') ? `<li>${dot('<circle cx="9" cy="9" r="4" class="k-none"/><circle cx="9" cy="9" r="7.5" class="k-ring"/>')}<span>Backbone relay</span></li>` : '';
  redraw('key-peers', (view.follow
    ? `<li>${dot('<circle cx="9" cy="9" r="7.5" class="k-pub"/><circle cx="9" cy="9" r="2.8" class="k-core"/>')}<span>Publisher</span></li>
       <li>${dot('<circle cx="9" cy="9" r="7.5" class="k-has"/>')}<span><span class="x">Teammate, has it</span><span class="s">Has it</span></span></li>
       <li>${dot('<circle cx="9" cy="9" r="6.5" class="k-wait"/>')}<span><span class="x">Teammate, waiting</span><span class="s">Waiting</span></span></li>
       <li>${dot('<circle cx="9" cy="9" r="6" class="k-carry"/>')}<span>Carrying<span class="x"> it for them</span></span></li>
       <li>${dot('<circle cx="9" cy="9" r="4.5" class="k-none"/>')}<span>Everyone else</span></li>`
    : `<li>${dot('<circle cx="9" cy="9" r="7.5" class="k-scout"/><circle cx="9" cy="9" r="2.8" class="k-core"/>')}<span>Scout<span class="x">, publishes Records</span></span></li>
       <li>${dot('<circle cx="9" cy="9" r="6.5" class="k-member"/>')}<span>Team member<span class="x">, subscribed</span></span></li>
       <li>${dot('<circle cx="9" cy="9" r="4.5" class="k-none"/>')}<span>Relay Peer<span class="x">, carries for others</span></span></li>`) + backbone);
}

/** Teams that can publish, and the ideas that suit this venue. */
function renderScene() {
  const list = [...new Set(model.scene.peers.map((p) => p.channel).filter((ch) => ch != null))].sort((a, b) => a - b);
  const pick = $('publish-team'), was = pick.value, html = options(list.length ? list.map((ch) => [ch, teamName(ch)]) : [['', 'No teams yet']], was);
  if (drawn.teams !== html) { drawn.teams = html; pick.innerHTML = html; }
  pick.disabled = $('publish').disabled = !list.length;
  const ideas = (IDEAS[model.scene.name] ?? OWN_IDEAS).map((i) => `<li>${i}</li>`).join('');
  if (drawn.ideas !== ideas) { drawn.ideas = ideas; $('ideas').querySelector('ul').innerHTML = ideas; }
  renderHint();
}
$('publish').addEventListener('click', () => {
  const team = [...model.peers.values()].filter((p) => p.channel === Number($('publish-team').value));
  const from = team.find((p) => p.role === 'SCOUT') ?? team[0];
  if (from) publish(from.id);
});

function renderFollow() {
  if (!model.scene) return;
  renderResults();
  redraw('summary', summaryHtml(view.follow));
  redraw('details', chartHtml(view.follow));
  redraw('steps', stepsHtml(view.follow));
  redraw('records', recordsHtml(view.follow));
  noteRun();
  renderHint();
  $('publish').classList.toggle('primary', !model.records.size);
  renderKey();
}
// Rows are redrawn as numbers change, so act on press rather than on a click that may span a redraw.
$('records').addEventListener('pointerdown', (e) => { const b = e.target.closest('[data-record]'); if (b) follow(Number(b.dataset.record)); });
$('records').addEventListener('click', (e) => { const b = e.target.closest('[data-record]'); if (b) follow(Number(b.dataset.record)); });
const showStep = (b) => { view.shown = b ? { to: Number(b.dataset.to), walker: Number(b.dataset.walker) } : null; };
const pinnedStep = () => document.querySelector(`#steps [data-to="${pinned}"]`);
for (const type of ['mouseover', 'focusin']) $('steps').addEventListener(type, (e) => showStep(e.target.closest('[data-to]') ?? pinnedStep()));
for (const type of ['mouseleave', 'focusout']) $('steps').addEventListener(type, () => showStep(pinnedStep()));
$('steps').addEventListener('click', (e) => {
  const b = e.target.closest('[data-to]');
  if (!b) return;
  pinned = pinned === Number(b.dataset.to) ? null : Number(b.dataset.to);
  showStep(b);
  renderFollow();
});
$('records').addEventListener('change', (e) => {
  if (e.target.id !== 'newest') return;
  alwaysNewest = e.target.checked;
  if (alwaysNewest) follow(Math.max(...model.records.keys()));
});

// ---- playback, venue, settings ----

$('play').addEventListener('click', () => act('play', { paused: !model.paused }));
document.querySelectorAll('[data-speed]').forEach((b) => b.addEventListener('click', () => act('play', { speed: Number(b.dataset.speed) })));
$('end-match').addEventListener('click', () => act('endMatch'));
$('restart').addEventListener('click', () => act('restart'));
$('undo').addEventListener('click', () => act('undo'));
$('zoom-in').addEventListener('click', () => view.zoom(1.3));
$('zoom-out').addEventListener('click', () => view.zoom(1 / 1.3));
$('zoom-fit').addEventListener('click', () => view.fit());
document.querySelectorAll('[data-tool]').forEach((b) => b.addEventListener('click', () => setTool(b.dataset.tool)));
for (const k of ['paths', 'contacts', 'journey', 'routes', 'range']) $(`show-${k}`).addEventListener('change', (e) => (view.show[k] = e.target.checked));


$('venue').addEventListener('change', (e) => {
  if (e.target.value) act('venue', { key: e.target.value });
});
$('save').addEventListener('click', () => {
  const { lines, ...scene } = model.scene;
  const a = document.createElement('a');
  a.href = URL.createObjectURL(new Blob([JSON.stringify(scene, null, 1)], { type: 'application/json' }));
  a.download = `${scene.name.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '') || 'venue'}.json`;
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 1000);
});
$('load').addEventListener('click', () => $('load-file').click());
$('load-file').addEventListener('change', async (e) => {
  const file = e.target.files[0];
  e.target.value = '';
  if (!file) return;
  let scene;
  try { scene = JSON.parse(await file.text()); } catch { toast(`${file.name} is not a saved layout.`); return; }
  if (scene?.layout && scene.nowMs != null) {
    $('seconds').value = Math.floor(scene.nowMs / 1000);
    if (await act('load', {scene: scene.layout, pause: true})) $('replay').showModal();
  } else act('load', { scene });
});

$('settings-open').addEventListener('click', () => {
  const s = model.scene, on = new Set(s.routing.split(','));
  $('set-match').value = s.matchMinutes;
  $('set-radio').value = s.radio;
  $('set-seed').value = s.seed;
  $('set-routing').innerHTML = model.routingFlags.map((f) => `<label><input type="checkbox" id="flag-${f}" value="${f}"${on.has(f) ? ' checked' : ''}><span><b>${f}</b><br>${ROUTING[f] ?? ''}</span></label>`).join('');
  countFlags();
  $('routing-box').open = model.routingFlags.some((f) => on.has(f));
  $('settings').returnValue = '';
  $('settings').showModal();
});
function countFlags() {
  const n = document.querySelectorAll('#set-routing input:checked').length;
  setText($('routing-count'), n ? `(${n} on)` : '(all off)');
}
$('set-routing').addEventListener('change', countFlags);
$('settings').addEventListener('close', () => {
  canvas.classList.add('quiet'); // focused by the page, not the keyboard, so no ring
  canvas.focus({ preventScroll: true }); // so Space plays and pauses instead of reopening this
  if ($('settings').returnValue !== 'ok') return;
  const routing = [...document.querySelectorAll('#set-routing input:checked')].map((i) => i.value).join(',');
  act('settings', { matchMinutes: Number($('set-match').value), radio: $('set-radio').value, seed: Number($('set-seed').value), routing });
});

canvas.addEventListener('blur', () => canvas.classList.remove('quiet'));

function renderClock() {
  $('target').hidden = !model.stopAt;
  if (model.stopAt) setText($('target'), 'Replaying to ' + time(model.stopAt));
  setText($('clock'), time(model.now));
  setText($('match'), String(model.match));
  setText($('next'), time(model.nextMatch - model.now + 999));
  setText($('count'), String(model.peers.size));
  setText($('play').querySelector('span'), model.paused ? 'Play' : 'Pause');
  const icon = model.paused ? 'M3 1l11 7-11 7z' : 'M3 1h3.5v14H3zM9.500 1H13v14H9.500z', shape = $('play').querySelector('path');
  if (shape.getAttribute('d') !== icon) shape.setAttribute('d', icon);
  for (const b of document.querySelectorAll('[data-speed]')) {
    const on = String(Number(b.dataset.speed) === model.speed);
    if (b.getAttribute('aria-pressed') !== on) b.setAttribute('aria-pressed', on);
  }
  if ($('undo').disabled === model.canUndo) $('undo').disabled = !model.canUndo;
  const slow = !model.paused && model.actual > 0 && model.actual < model.speed * 0.7;
  if ($('lagging').hidden === slow) $('lagging').hidden = !slow;
  if (slow) setText($('lagging'), `Only reaching ${model.actual}×`);
}

let slowFrameAt = 0;
connect({
  snapshot() {
    // Time going backwards means a restart rather than a reconnect.
    if (run.venue !== model.scene.name) lastRun = null;
    else if (model.now < run.now && run.results.size) lastRun = run;
    $('channel-tools').hidden = !model.focus;
    $('show-range').closest('label').hidden = !!model.focus;
    $('focus').value = model.focus || 1;
    startHidden = !!model.focus;
    $('trimmed').hidden = !model.trimmed;
    view.follow = null;
    view.pulses = [];
    wanted = null;
    select();
    $('venue').innerHTML = options([['', model.scene.name], ...model.venues.filter((v) => v.title !== model.scene.name).map((v) => [v.key, v.title])], '');
    if (model.records.size) follow(Math.max(...model.records.keys()));
    view.fit();
    renderScene();
    if (model.focus) $('publish-team').value = model.focus;
    renderClock();
    renderFollow();
  },
  scene() { renderScene(); renderInspector(); renderFollow(); renderClock(); },
  frame(published, changes) {
    const next = published.find(r => r.no === wanted) ?? (alwaysNewest ? published.at(-1) : !view.follow && published[0]);
    if (next) follow(next.no);
    if (view.follow) for (const c of changes) if (c.length > 2 && c[0] === view.follow.no) view.pulse(c[1], c[2], c[3]);
    renderClock();
    const now = performance.now();
    if (now - slowFrameAt > 400) { slowFrameAt = now; renderFollow(); }
  },
  online(up) { $('offline').hidden = up; },
});
setTool('select');

// Venue generator, Channel selection and repeatable runs.
const fields = [
  ['teams', 'Teams (Channels)', 500, 1, 1000],
  ['scouts', 'Scouts per team', 6, 1, 10000],
  ['members', 'Other members per team', 8, 0, 10000],
  ['walkers', 'Walking Relay Peers', 2500, 0, 10000],
  ['backbones', 'Fixed backbone relays', 500, 0, 10000],
  ['fields', 'Fields', 8, 1, 10],
  ['seed', 'Random seed', 1, 0, 2147483647],
];
$('event-fields').innerHTML = fields.map(([key, ...args]) => number('event-' + key, ...args)).join('');
const configuration = () => Object.fromEntries(fields.map(([key]) => [key, Number($('event-' + key).value)]));
function population() {
  const {teams, scouts, members, walkers, backbones} = configuration();
  const total = teams * (scouts + members) + walkers + backbones;
  setText($('population'), total.toLocaleString() + ' / 10,000 Peers');
  $('create-event').disabled = total > 10000;
}
$('generate').onclick = () => { population(); $('generator').showModal(); };
$('cancel-event').onclick = () => $('generator').close();
$('event-form').oninput = population;
$('event-form').onsubmit = async (e) => {
  e.preventDefault();
  $('generator').close();
  toast('Building the venue…');
  if (await act('championship', configuration())) $('toast').hidden = true;
};
$('density').onchange = (e) => { view.density = e.target.value; };
$('focus-form').onsubmit = (e) => {
  e.preventDefault();
  act('focus', {channel: Number($('focus').value)});
};
$('seek').onclick = () => $('replay').showModal();
$('cancel-replay').onclick = () => $('replay').close();
$('replay-form').onsubmit = (e) => {
  e.preventDefault();
  $('replay').close();
  act('replay', {seconds: Number($('seconds').value)});
};
$('report').onclick = async () => {
  const report = await act('report');
  if (!report) return;
  const a = document.createElement('a');
  a.href = URL.createObjectURL(new Blob([JSON.stringify(report)], {type: 'application/json'}));
  a.download = 'studio-' + report.nowMs + '.json';
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 1000);
};

function renderResults() {
  const s = model.stats;
  if (!s || !$('metrics').open) return;
  const ratio = ({reached, total}) => total ? (100 * reached / total).toFixed(1) + '%' : '—';
  const row = (label, value) => '<p><span>' + esc(label) + '</span><b>' + esc(value) + '</b></p>';
  const slow = s.channels.filter(c => c.total).map(c => row(teamName(c.channel), ratio(c))).join('');
  const losses = s.areas.filter(a => a.adsLost + a.adsDelivered > 0)
    .map(a => ({name: a.name, rate: a.adsLost / (a.adsLost + a.adsDelivered)}))
    .sort((a,b) => b.rate - a.rate).slice(0, 3);
  const areas = s.areas.filter(a => a.sessions).sort((a,b) => b.sessions - a.sessions).slice(0, 3);
  redraw('results', row('Published', s.published.toLocaleString()) +
    row('Subscribers reached', ratio(s)) + row('Stands to pits', ratio({reached: s.pitReached, total: s.pitTotal})) +
    [30,60,300].map(t => row('Within ' + t + ' s', ratio(s['within' + t]))).join('') +
    '<small>Deadlines include only Records old enough to judge. Latency includes delivered copies only.</small>' +
    [50,95,99].map(p => row('p' + p, s['p' + p + 'Ms'] == null ? '—' : (s['p' + p + 'Ms'] / 1000).toFixed(1) + ' s')).join('') +
    row('Bytes per delivery', s.bytesPerDelivery?.toLocaleString() ?? '—') +
    row('Relay Buffer use', ratio({reached: s.relayBytes, total: s.relayCapacity})) +
    row('Relay storage', (s.relayBytes / 1048576).toFixed(1) + ' MiB') + row('Evictions', s.evictions.toLocaleString()) +
    row('Advertisements lost', ratio({reached: s.adsLost, total: s.adsLost + s.adsDelivered})) +
    (losses.length ? '<h3>Highest advertisement loss</h3>' + losses.map(a => row(a.name, (100 * a.rate).toFixed(2) + '%')).join('') : '') +
    (slow ? '<h3>Lowest delivery rates</h3>' + slow : '') +
    (areas.length ? '<h3>Most sessions initiated</h3>' + areas.map(a => row(a.name, a.sessions.toLocaleString())).join('') : ''));
}
$('metrics').ontoggle = renderResults;
