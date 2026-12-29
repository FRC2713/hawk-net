// A small gossip simulation: the arena from above. Devices pass the report to neighbours in
// range. The stands and pits are out of range of each other, so someone has to walk it over.
// That someone is the visitor's pointer, or a scout on a loop when the pointer is elsewhere.
interface Device { x: number; y: number; pit: boolean; has: boolean; glow: number; busy: boolean }
interface Transfer { from: Device; to: Device; t: number; dur: number }

const VW = 1000;
const VH = 800;
const TOP = 42; // empty space above the back row
const RANGE = 92;
const WALK_RANGE = 104;
const RED = '#BA0C2F';
const TONE = '#C91F43';

function random(seed: number) {
  return () => {
    seed = (seed * 1664525 + 1013904223) >>> 0;
    return seed / 4294967296;
  };
}

export function initArena(reduced: boolean) {
  const canvas = document.querySelector<HTMLCanvasElement>('#arena');
  const readout = document.querySelector<HTMLElement>('#arena-count');
  const total = document.querySelector<HTMLElement>('#arena-total');
  const ctx = canvas?.getContext('2d');
  if (!canvas || !ctx || !readout || !total) return;

  const rnd = random(2713);
  const seats: [number, number][] = [];
  const devices: Device[] = [];
  const add = (x: number, y: number, pit: boolean) => devices.push({ x, y, pit, has: false, glow: 0, busy: false });

  // Stands: eight curved rows wrapped over the field
  for (let row = 0; row < 8; row++) {
    const r = 470 + row * 45;
    const n = Math.round(r / 24);
    for (let i = 0; i <= n; i++) {
      const a = (-137 + (94 * i) / n) * (Math.PI / 180);
      const x = 500 + Math.cos(a) * r * 0.86;
      const y = 740 + Math.sin(a) * r * 0.86;
      if (Math.abs(i - n / 2) < 0.8) continue; // aisle
      // Keep phones spread out, so no pocket of the stands ends up out of range
      if (rnd() < 0.55 && devices.every((d) => Math.hypot(d.x - x, d.y - y) > 42)) add(x, y, false);
      else seats.push([x, y]);
    }
  }
  // Pits: two rows of booths
  const booths: [number, number][] = [];
  for (let row = 0; row < 2; row++) {
    for (let i = 0; i < 8; i++) {
      const x = 218 + i * 74 - row * 16;
      const y = 676 + row * 78;
      booths.push([x, y]);
      add(x + 10 + rnd() * 34, y + 22 + rnd() * 14, true);
    }
  }
  total.textContent = String(devices.length).padStart(3, '0');

  const walker: Device = { x: 500, y: 330, pit: false, has: false, glow: 0, busy: false };
  let transfers: Transfer[] = [];
  let pointer: { x: number; y: number; at: number } | null = null;
  let count = -1;
  let doneFor = 0;
  let clock = 0;
  // The scout's walk once they hold the report: the far stands, then around the field to the pits
  const route: [number, number][] = [[640, 300], [800, 440], [780, 640], [660, 745], [340, 745]];
  let leg = 0;

  const reset = () => {
    transfers = [];
    for (const d of [...devices, walker]) { d.has = false; d.busy = false; }
    const stands = devices.filter((d) => !d.pit && d.y < 300 && d.x < 420);
    const first = stands[Math.floor(rnd() * stands.length)];
    first.has = true;
    doneFor = 0;
    clock = 0;
    leg = 0;
  };

  const box = { scale: 1, dx: 0, dy: 0, dpr: 1 };
  const resize = () => {
    const { clientWidth: w, clientHeight: h } = canvas;
    box.dpr = Math.min(2, devicePixelRatio || 1);
    canvas.width = w * box.dpr;
    canvas.height = h * box.dpr;
    box.scale = Math.min(w / VW, h / VH);
    box.dx = (w - VW * box.scale) / 2;
    box.dy = (h - VH * box.scale) / 2 - TOP * box.scale;
  };

  const phone = (x: number, y: number, s: number, fill: string, line: string) => {
    // A phone leaning at the brand's 10 degree angle
    ctx.beginPath();
    ctx.moveTo(x - 5 * s + 1.6 * s, y - 9 * s);
    ctx.lineTo(x + 5 * s + 1.6 * s, y - 9 * s);
    ctx.lineTo(x + 5 * s - 1.6 * s, y + 9 * s);
    ctx.lineTo(x - 5 * s - 1.6 * s, y + 9 * s);
    ctx.closePath();
    ctx.fillStyle = fill;
    ctx.fill();
    ctx.strokeStyle = line;
    ctx.lineWidth = 2.2;
    ctx.stroke();
  };

  const draw = () => {
    ctx.setTransform(box.dpr * box.scale, 0, 0, box.dpr * box.scale, box.dx * box.dpr, box.dy * box.dpr);
    ctx.clearRect(-box.dx / box.scale, -box.dy / box.scale, canvas.width / box.scale, canvas.height / box.scale);

    ctx.fillStyle = '#D9415F';
    for (const [x, y] of seats) {
      ctx.beginPath();
      ctx.arc(x, y, 4.2, 0, 7);
      ctx.fill();
    }

    // Field
    ctx.strokeStyle = 'rgba(255,255,255,.75)';
    ctx.lineWidth = 3;
    ctx.fillStyle = TONE;
    ctx.fillRect(296, 428, 408, 190);
    ctx.strokeRect(296, 428, 408, 190);
    ctx.lineWidth = 2;
    ctx.beginPath();
    ctx.moveTo(500, 428); ctx.lineTo(500, 618);
    ctx.moveTo(376, 428); ctx.lineTo(376, 618);
    ctx.moveTo(624, 428); ctx.lineTo(624, 618);
    ctx.stroke();
    // Booths
    ctx.lineWidth = 1.6;
    ctx.strokeStyle = 'rgba(255,255,255,.5)';
    for (const [x, y] of booths) ctx.strokeRect(x, y, 58, 58);

    for (const tr of transfers) {
      const k = tr.t / tr.dur;
      ctx.strokeStyle = 'rgba(255,255,255,.9)';
      ctx.lineWidth = 2.4;
      ctx.beginPath();
      ctx.moveTo(tr.from.x, tr.from.y);
      ctx.lineTo(tr.to.x, tr.to.y);
      ctx.stroke();
      const x = tr.from.x + (tr.to.x - tr.from.x) * k;
      const y = tr.from.y + (tr.to.y - tr.from.y) * k;
      ctx.fillStyle = '#fff';
      ctx.fillRect(x - 8, y - 5.5, 16, 11);
      ctx.strokeStyle = RED;
      ctx.lineWidth = 1.6;
      ctx.beginPath();
      ctx.moveTo(x - 7, y - 4.5); ctx.lineTo(x, y + 1.5); ctx.lineTo(x + 7, y - 4.5);
      ctx.stroke();
    }

    for (const d of devices) {
      const g = d.glow;
      phone(d.x, d.y, 1.45 + g * 0.35, g > 0.5 ? '#fff' : RED, `rgba(255,255,255,${0.7 + g * 0.3})`);
    }

    // The walker and their Bluetooth range
    const pulse = reduced ? 0.6 : (clock % 1.9) / 1.9;
    ctx.strokeStyle = `rgba(255,255,255,${0.85 * (1 - pulse)})`;
    ctx.lineWidth = 2.4;
    ctx.beginPath();
    ctx.arc(walker.x, walker.y, 20 + pulse * (WALK_RANGE - 20), 0, 7);
    ctx.stroke();
    phone(walker.x, walker.y, 2.9, walker.has ? '#fff' : '#333333', '#fff');
  };

  const connect = (from: Device, to: Device) => {
    from.busy = true;
    to.busy = true;
    const d = Math.hypot(from.x - to.x, from.y - to.y);
    transfers.push({ from, to, t: 0, dur: 0.2 + d / 420 + rnd() * 0.2 });
  };

  const step = (dt: number) => {
    clock += dt;
    const everyone = [...devices, walker];

    // Walk: follow the pointer, or carry the report over once we have it
    const mine = pointer && performance.now() - pointer.at < 3500;
    let goal: [number, number];
    let speed = 215;
    if (mine && pointer) { goal = [pointer.x, pointer.y]; speed = 1500; }
    else if (!walker.has) {
      // Wait at the foot of the stands, on the side where the report started
      goal = [430, 330];
    } else {
      goal = route[leg];
      if (leg < route.length - 1 && Math.hypot(goal[0] - walker.x, goal[1] - walker.y) < 6) leg++;
    }
    const gx = goal[0] - walker.x;
    const gy = goal[1] - walker.y;
    const dist = Math.hypot(gx, gy);
    if (dist > 2) {
      const move = Math.min(dist, speed * dt);
      walker.x += (gx / dist) * move;
      walker.y += (gy / dist) * move;
    }

    for (const tr of transfers) {
      tr.t += dt;
      if (tr.t >= tr.dur) { tr.to.has = true; tr.to.busy = false; tr.from.busy = false; }
    }
    transfers = transfers.filter((tr) => tr.t < tr.dur);

    for (const from of everyone) {
      if (!from.has || from.busy) continue;
      let best: Device | null = null;
      let bestD = Infinity;
      for (const to of everyone) {
        if (to.has || to.busy) continue;
        const d = Math.hypot(from.x - to.x, from.y - to.y);
        const range = from === walker || to === walker ? WALK_RANGE : RANGE;
        if (d < range && d < bestD) { best = to; bestD = d; }
      }
      if (best && rnd() < dt * 9) connect(from, best);
    }

    for (const d of everyone) d.glow += ((d.has ? 1 : 0) - d.glow) * Math.min(1, dt * 9);

    const n = devices.filter((d) => d.has).length;
    if (n !== count) { count = n; readout.textContent = String(n).padStart(3, '0'); }
    if (n >= devices.length - 2) doneFor += dt;
    // Stragglers in a quiet corner shouldn't hold the loop forever
    if (doneFor > 3.2 || clock > 32) reset();
  };

  resize();
  new ResizeObserver(() => { resize(); draw(); }).observe(canvas);

  if (reduced) {
    for (const d of devices) { d.has = !d.pit; d.glow = d.has ? 1 : 0; }
    walker.has = true;
    walker.x = 790;
    walker.y = 560;
    readout.textContent = String(devices.filter((d) => d.has).length).padStart(3, '0');
    draw();
    return;
  }

  const hero = canvas.closest('section') ?? canvas;
  hero.addEventListener('pointermove', (e) => {
    const ev = e as PointerEvent;
    if (ev.pointerType !== 'mouse') return;
    const r = canvas.getBoundingClientRect();
    const x = (ev.clientX - r.left - box.dx) / box.scale;
    const y = (ev.clientY - r.top - box.dy) / box.scale;
    if (x > -20 && x < VW + 20 && y > TOP - 20 && y < TOP + VH + 20) pointer = { x, y, at: performance.now() };
  });

  reset();
  let running = false;
  let before = 0;
  const loop = (now: number) => {
    if (!running) return;
    step(Math.min(0.05, (now - before) / 1000));
    before = now;
    draw();
    requestAnimationFrame(loop);
  };
  new IntersectionObserver(([entry]) => {
    if (entry.isIntersecting === running) return;
    running = entry.isIntersecting;
    before = performance.now();
    if (running) requestAnimationFrame(loop);
  }).observe(canvas);
}
