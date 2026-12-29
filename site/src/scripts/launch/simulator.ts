// Plays back runs recorded by the Mesh simulator (`./gradlew :hawk-net:venueReplays`). Nothing is simulated here:
// the page only draws where people were and which report was handed to whom, and when.
import summary from '../../data/simulator/summary.json';

interface Recording {
  relays: number;
  seconds: number;
  sample: number;
  /** [kind, team number from 1, or 0 for Relay phones] */
  peers: [string, number][];
  /** Decimetres: [x, y] then one step per sample for people who move. */
  tracks: number[][];
  /** [team, tenths of a second, publisher] */
  reports: [number, number, number][];
  /** [tenths of a second, report, from, to] in time order */
  handOffs: [number, number, number, number][];
}
interface Leg { at: number; from: number; to: number; since: number }
interface Run { rec: Recording; paths: Float32Array[]; arrived: number[]; routes: Leg[][] }

const RATE = 10; // simulated seconds per real second
const VIEW = { x: 2, y: 6, w: 126, h: 53 }; // metres
const C = { red: '#BA0C2F', charcoal: '#333333', floor: '#1C1C1C', grey: '#A3A19E', white: '#FFFFFF', sky: '#35B7EA' };
const files = import.meta.glob<{ default: unknown }>('../../data/simulator/relays-*.json');

function prepare(rec: Recording): Run {
  const paths = rec.tracks.map((steps) => {
    const out = new Float32Array(steps.length);
    for (let i = 0, x = 0, y = 0; i < steps.length; i += 2) {
      out[i] = (x += steps[i]) / 10;
      out[i + 1] = (y += steps[i + 1]) / 10;
    }
    return out;
  });
  const arrived: number[] = [];
  const routes = rec.reports.map(([team, , publisher], no) => {
    const mine = rec.handOffs.filter((h) => h[1] === no);
    const pit = rec.peers.findIndex(([kind, t]) => kind === 'pit' && t === team);
    let step = mine.find((h) => h[3] === pit);
    arrived.push(step ? step[0] / 10 : Infinity);
    // Walk back from the pit to the scout: whoever handed it over got it from someone earlier.
    const legs: Leg[] = [];
    while (step) {
      const [at, , from, to]: number[] = step;
      const before = from === publisher ? undefined : mine.findLast((h) => h[3] === from && h[0] <= at && h !== step);
      legs.unshift({ at: at / 10, from, to, since: (before ? before[0] : rec.reports[no][1]) / 10 });
      if (legs.length > 60) break;
      step = before;
    }
    return legs;
  });
  return { rec, paths, arrived, routes };
}

export function initSimulator(reduced: boolean) {
  const root = document.querySelector<HTMLElement>('.sim');
  const canvas = document.querySelector<HTMLCanvasElement>('#venue');
  const ctx = canvas?.getContext('2d');
  if (!root || !canvas || !ctx) return;
  const $ = <T extends HTMLElement>(s: string) => root.querySelector<T>(s)!;
  const copy = JSON.parse(root.dataset.copy!);
  const sizes = root.dataset.sizes!.split(',').map(Number);
  const crowd = $<HTMLInputElement>('#crowd');
  const crowdValue = $('.crowd-value');
  const time = $<HTMLInputElement>('#time');
  const play = $<HTMLButtonElement>('#play');
  const playLabel = play.querySelector('span')!;
  const arrivedOut = $('#arrived');
  const clock = $('#clock');
  const announce = $('#announce');
  const teams = [...root.querySelectorAll<HTMLButtonElement>('.team')];
  const rows = [...document.querySelectorAll<HTMLElement>('.results tbody tr')];

  const cache = new Map<number, Promise<Run>>();
  const load = (size: number) => {
    if (!cache.has(size)) cache.set(size, files[`../../data/simulator/relays-${size}.json`]().then((m) => prepare(m.default as Recording)));
    return cache.get(size)!;
  };

  let run: Run | null = null;
  let t = 0;
  let playing = false;
  let picked = -1; // report followed, or -1 for all
  let popFrom = Infinity; // Relay phones from this index on just joined
  let poppedAt = 0;
  let before = 0;

  const teamOf = (report: number) => run!.rec.reports[report][0] - 1;
  const reportOf = (team: number) => run!.rec.reports.findIndex((r) => r[0] === team + 1);
  const mmss = (s: number) => `${Math.floor(s / 60)}:${String(Math.floor(s % 60)).padStart(2, '0')}`;
  const endOf = (r: Run) => Math.min(r.rec.seconds, Math.max(...r.arrived) + 12);

  // ---- geometry: the venue runs left to right, or top to bottom on narrow screens ----
  const box = { scale: 1, dx: 0, dy: 0, dpr: 1, tall: false };
  const resize = () => {
    const { clientWidth: w, clientHeight: h } = canvas;
    box.dpr = Math.min(2, devicePixelRatio || 1);
    canvas.width = w * box.dpr;
    canvas.height = h * box.dpr;
    box.tall = h > w;
    const vw = box.tall ? VIEW.h : VIEW.w;
    const vh = box.tall ? VIEW.w : VIEW.h;
    const label = 20; // room for the area names above the top edge
    box.scale = Math.min(w / vw, (h - label) / vh);
    box.dx = (w - vw * box.scale) / 2;
    box.dy = label + (h - label - vh * box.scale) / 2;
  };
  const px = (x: number, y: number): [number, number] => box.tall
    ? [box.dx + (y - VIEW.y) * box.scale, box.dy + (x - VIEW.x) * box.scale]
    : [box.dx + (x - VIEW.x) * box.scale, box.dy + (y - VIEW.y) * box.scale];
  const where = (peer: number, at: number): [number, number] => {
    const p = run!.paths[peer];
    if (p.length === 2) return px(p[0], p[1]);
    const f = Math.max(0, Math.min(at / run!.rec.sample, p.length / 2 - 1));
    const i = Math.min(Math.floor(f), p.length / 2 - 2) * 2;
    const k = f - i / 2;
    return px(p[i] + (p[i + 2] - p[i]) * k, p[i + 1] + (p[i + 3] - p[i + 1]) * k);
  };

  // ---- drawing ----
  const phone = (x: number, y: number, s: number, fill: string, line: string) => {
    ctx.beginPath();
    ctx.moveTo(x - 3.4 * s, y - 6 * s);
    ctx.lineTo(x + 5.5 * s, y - 6 * s);
    ctx.lineTo(x + 3.4 * s, y + 6 * s);
    ctx.lineTo(x - 5.5 * s, y + 6 * s);
    ctx.closePath();
    ctx.fillStyle = fill;
    ctx.fill();
    ctx.strokeStyle = line;
    ctx.lineWidth = 1.5;
    ctx.stroke();
  };

  const drawFloor = () => {
    const names = [copy.areas.stands, copy.areas.field, copy.areas.food, copy.areas.pits];
    summary.areas.forEach((a, i) => {
      const [x0, y0] = px(a.x, a.y);
      const [x1, y1] = px(a.x + a.w, a.y + a.h);
      ctx.fillStyle = i === 1 ? C.red : C.floor;
      ctx.fillRect(x0, y0, x1 - x0, y1 - y0);
      if (i === 1) {
        ctx.strokeStyle = C.white;
        ctx.lineWidth = 1.5;
        ctx.strokeRect(x0, y0, x1 - x0, y1 - y0);
        ctx.beginPath();
        if (box.tall) { ctx.moveTo((x0 + x1) / 2, y0); ctx.lineTo((x0 + x1) / 2, y1); }
        else { ctx.moveTo(x0, (y0 + y1) / 2); ctx.lineTo(x1, (y0 + y1) / 2); }
        ctx.stroke();
      }
      ctx.fillStyle = C.grey;
      ctx.font = `italic 700 ${box.tall ? 13 : 16}px Barlow, sans-serif`;
      ctx.textAlign = 'left';
      ctx.textBaseline = 'alphabetic';
      ctx.fillText(names[i].toUpperCase(), x0, y0 - 5);
    });
  };

  const drawRoute = (report: number, alpha: number) => {
    const legs = run!.routes[report];
    ctx.globalAlpha = alpha;
    ctx.strokeStyle = C.white;
    ctx.lineJoin = 'round';
    for (const leg of legs) {
      if (leg.since > t) break;
      // Carried on foot
      const until = Math.min(leg.at, t);
      ctx.lineWidth = 2.5;
      ctx.setLineDash([2, 5]);
      ctx.beginPath();
      ctx.moveTo(...where(leg.from, leg.since));
      for (let s = leg.since; s < until; s += 1) ctx.lineTo(...where(leg.from, s));
      ctx.lineTo(...where(leg.from, until));
      ctx.stroke();
      ctx.setLineDash([]);
      if (leg.at > t) break;
      // Handed over by radio
      ctx.lineWidth = 3;
      ctx.beginPath();
      ctx.moveTo(...where(leg.from, leg.at));
      ctx.lineTo(...where(leg.to, leg.at));
      ctx.stroke();
    }
    ctx.globalAlpha = 1;
  };

  const draw = (now: number) => {
    ctx.setTransform(box.dpr, 0, 0, box.dpr, 0, 0);
    ctx.clearRect(0, 0, canvas.clientWidth, canvas.clientHeight);
    drawFloor();
    if (!run) return;
    const { rec, arrived } = run;
    const holds = new Uint16Array(rec.peers.length);
    rec.reports.forEach(([, at, by], no) => { if (at / 10 <= t) holds[by] |= 1 << no; });
    const mask = picked < 0 ? 0xffff : 1 << picked;
    ctx.lineWidth = 1.5;
    for (const [at, no, from, to] of rec.handOffs) {
      if (at / 10 > t) break;
      holds[to] |= 1 << no;
      const age = t - at / 10;
      if (age > 4 || !(mask & (1 << no))) continue;
      ctx.globalAlpha = 1 - age / 4;
      ctx.strokeStyle = C.sky;
      ctx.beginPath();
      ctx.moveTo(...where(from, t));
      ctx.lineTo(...where(to, t));
      ctx.stroke();
    }
    ctx.globalAlpha = 1;

    if (picked >= 0) drawRoute(picked, 1);
    else arrived.forEach((at, no) => {
      const age = t - at;
      if (age >= 0 && age < 22) drawRoute(no, Math.min(1, (22 - age) / 10));
    });

    const s = Math.max(0.62, Math.min(1.05, box.scale / 7.6));
    rec.peers.forEach(([kind, team], i) => {
      if (kind === 'pit') return;
      const [x, y] = where(i, t);
      const carrying = (holds[i] & mask) !== 0;
      const pop = i >= popFrom ? Math.min(1, (now - poppedAt) / 350) : 1;
      const line = kind === 'relay' ? C.white : carrying ? C.sky : C.grey;
      phone(x, y, s * (carrying ? 1.15 : 1) * (reduced ? 1 : pop), carrying ? C.sky : kind === 'relay' ? '#000000' : C.grey, line);
    });
    // Scouts' team letters go on top, with a dark edge so they read over the phones around them.
    if (!box.tall) rec.peers.forEach(([kind, team], i) => {
      if (kind !== 'scout') return;
      const [x, y] = where(i, t);
      ctx.font = '700 14px Barlow, sans-serif';
      ctx.textAlign = 'right';
      ctx.textBaseline = 'middle';
      ctx.strokeStyle = C.floor;
      ctx.lineWidth = 5;
      ctx.lineJoin = 'round';
      ctx.strokeText(String.fromCharCode(64 + team), x - 10, y);
      ctx.fillStyle = C.white;
      ctx.fillText(String.fromCharCode(64 + team), x - 10, y);
    });

    const half = 2.1 * box.scale;
    rec.peers.forEach(([kind, team], i) => {
      if (kind !== 'pit') return;
      const [x, y] = where(i, 0);
      const report = reportOf(team - 1);
      const done = arrived[report] <= t;
      const dim = picked >= 0 && picked !== report;
      ctx.globalAlpha = dim ? 0.4 : 1;
      ctx.fillStyle = done ? C.red : C.charcoal;
      ctx.fillRect(x - half, y - half, half * 2, half * 2);
      if (done) {
        ctx.strokeStyle = C.white;
        ctx.lineWidth = 2;
        ctx.strokeRect(x - half, y - half, half * 2, half * 2);
      }
      ctx.fillStyle = C.white;
      ctx.font = `italic 700 ${Math.max(12, half * 1.25)}px Barlow, sans-serif`;
      ctx.textAlign = 'center';
      ctx.textBaseline = 'middle';
      ctx.fillText(String.fromCharCode(64 + team), x, y + 1);
      ctx.globalAlpha = 1;
    });
  };

  // ---- the board beside it ----
  const text = (el: Element, value: string) => { if (el.textContent !== value) el.textContent = value; };
  const update = () => {
    if (!run) return;
    text(arrivedOut, String(run.arrived.filter((at) => at <= t).length));
    text(clock, mmss(t));
    time.value = String(Math.round(t));
    time.setAttribute('aria-valuetext', mmss(t));
    run.arrived.forEach((at, no) => {
      const el = teams[teamOf(no)];
      el.classList.toggle('done', at <= t);
      text(el.querySelector('.fig')!, at <= t ? mmss(at) : '');
      el.setAttribute('aria-label', `${copy.board.team.replace('{team}', String.fromCharCode(65 + teamOf(no)))}: ${at <= t ? mmss(at) : copy.board.waiting}`);
      el.setAttribute('aria-pressed', String(picked === no));
    });
  };
  const render = () => { update(); draw(performance.now()); };

  const setPlaying = (on: boolean) => {
    playing = on;
    text(playLabel, on ? copy.controls.pause : run && t >= endOf(run) ? copy.controls.replay : copy.controls.play);
    if (on) { before = performance.now(); requestAnimationFrame(loop); }
  };
  const loop = (now: number) => {
    if (!playing || !run) return;
    t += Math.min(0.1, (now - before) / 1000) * RATE;
    before = now;
    if (t >= endOf(run)) {
      t = endOf(run);
      setPlaying(false);
      announce.textContent = copy.board.done.replace('{phones}', String(run.rec.relays))
        .replace('{count}', arrivedOut.textContent ?? '').replace('{total}', String(teams.length)).replace('{time}', mmss(t));
      render();
      return;
    }
    update();
    draw(now);
    requestAnimationFrame(loop);
  };

  const choose = async () => {
    const i = Number(crowd.value);
    const size = sizes[i];
    crowdValue.textContent = String(size);
    crowd.setAttribute('aria-valuetext', copy.controls.sliderValue.replace('{phones}', String(size)));
    crowd.style.setProperty('--at', `${(i / (sizes.length - 1)) * 100}%`);
    rows.forEach((r, k) => r.classList.toggle('now', k === i));
    const next = await load(size);
    if (sizes[Number(crowd.value)] !== size) return; // moved on while loading
    const old = run;
    const team = old && picked >= 0 ? teamOf(picked) : -1;
    const finished = old !== null && t >= endOf(old);
    run = next;
    time.max = String(Math.ceil(endOf(next)));
    // Reports are listed in the order they were sent, which can differ between runs.
    picked = team >= 0 ? reportOf(team) : -1;
    popFrom = old && old.rec.peers.length < next.rec.peers.length ? old.rec.peers.length : Infinity;
    poppedAt = performance.now();
    if (reduced) t = endOf(next);
    else if (finished) { t = 0; setPlaying(true); }
    else t = Math.min(t, endOf(next));
    render();
  };

  crowd.addEventListener('input', choose);
  play.addEventListener('click', () => {
    if (!run) return;
    if (!playing && t >= endOf(run)) t = 0;
    setPlaying(!playing);
  });
  time.addEventListener('input', () => {
    if (!run) return;
    setPlaying(false);
    t = Math.min(Number(time.value), endOf(run));
    text(playLabel, t >= endOf(run) ? copy.controls.replay : copy.controls.play);
    render();
  });
  teams.forEach((el, i) => el.addEventListener('click', () => {
    if (!run) return;
    const report = reportOf(i);
    picked = picked === report ? -1 : report;
    render();
  }));

  resize();
  new ResizeObserver(() => { resize(); render(); }).observe(canvas);
  document.fonts?.ready.then(render);
  choose().then(() => {
    if (reduced) { text(playLabel, copy.controls.replay); return; }
    let first = true;
    new IntersectionObserver(([e]) => {
      if (e.isIntersecting && first) { first = false; setPlaying(true); }
      else if (!e.isIntersecting && playing) setPlaying(false);
    }, { threshold: 0.35 }).observe(canvas);
    for (const size of sizes) load(size);
  });
}
