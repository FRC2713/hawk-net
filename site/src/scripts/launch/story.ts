// Scrubs the venue scene from scroll position. One unit of `t` is one caption.
const G = 640;
const SKY = '#35B7EA';
const WHITE = '#FFFFFF';

type Pt = [number, number];

const clamp = (v: number, a = 0, b = 1) => Math.min(b, Math.max(a, v));
const ease = (v: number) => v * v * (3 - 2 * v);
const seg = (t: number, a: number, b: number) => ease(clamp((t - a) / (b - a)));
const lerp = (a: number, b: number, t: number) => a + (b - a) * t;

const SCOUT: Pt = [522, 368];
const P1: Pt = [762, 440];
const P2: Pt = [1002, 512];
const START_X = 1190;
const END_X = 2010;
const DISPLAY: Pt = [2168, 490];

// [t, centre x, width shown, height shown above the ground line]
const CAMERA: [number, number, number, number][] = [
  [0, 560, 700, 470],
  [0.9, 610, 760, 460],
  [1.7, 720, 860, 420],
  [2.8, 960, 940, 400],
  [3.3, 1330, 1080, 400],
  [3.9, 2000, 980, 380],
  [4.6, 2170, 720, 370],
  [5, 2180, 700, 370],
];

function camera(t: number) {
  let i = 0;
  while (i < CAMERA.length - 2 && t > CAMERA[i + 1][0]) i++;
  const a = CAMERA[i];
  const b = CAMERA[i + 1];
  const k = ease(clamp((t - a[0]) / (b[0] - a[0])));
  return [1, 2, 3].map((n) => lerp(a[n], b[n], k));
}

export function initStory() {
  const section = document.querySelector<HTMLElement>('.story-track');
  const svg = document.querySelector<SVGSVGElement>('#venue');
  if (!section || !svg) return;

  const $ = <T extends SVGElement>(sel: string) => svg.querySelector<T>(sel)!;
  const walker = $('#walker');
  const legA = $('#leg-a');
  const legB = $('#leg-b');
  const envelope = $('#envelope');
  const paper = $('#paper');
  const link = $('#link');
  const trail = $('#trail');
  const opened = $('#opened');
  const ping = $('#ping');
  const copies = [...svg.querySelectorAll<SVGElement>('[data-copy]')];
  const phones = ['#ph-0', '#ph-1', '#ph-2', '#ph-w'].map((s) => $(s));
  const captions = [...section.querySelectorAll<HTMLElement>('.caption')];
  const stage = section.querySelector<HTMLElement>('.story-stage')!;

  const overview = svg.getAttribute('viewBox')!;
  let animated = false;
  let last = -1;
  let size: Pt = [0, 0];

  const render = (t: number) => {
    const [w, h] = size;
    // Camera: keep the ground line at the same height on screen, whatever the shape of the window.
    const groundAt = w < 760 ? 0.62 : 0.66;
    const [cx, wantW, wantH] = camera(t);
    const scale = Math.min(w / (w < 760 ? wantW * 0.66 : wantW), (h * groundAt) / wantH);
    const vw = w / scale;
    const vh = h / scale;
    svg.setAttribute('viewBox', `${cx - vw / 2} ${G - vh * groundAt} ${vw} ${vh}`);

    // Walker
    const walk = clamp((t - 3.08) / 0.86);
    const wx = lerp(START_X, END_X, ease(walk));
    const moving = walk > 0 && walk < 1 ? Math.min(1, walk * 12, (1 - walk) * 12) : 0;
    const swing = Math.sin(wx / 19) * 24 * moving;
    walker.setAttribute('transform', `translate(${wx} ${G - Math.abs(Math.cos(wx / 19)) * 4 * moving})`);
    legA.setAttribute('transform', `rotate(${swing} 0 -78)`);
    legB.setAttribute('transform', `rotate(${-swing} 0 -78)`);
    const W: Pt = [wx + 39, G - 122];

    // The report: paper, then a locked envelope that hops between phones
    const rise = seg(t, 0.08, 0.38);
    const fold = seg(t, 0.62, 0.86);
    paper.setAttribute('opacity', String(rise * (1 - seg(t, 0.74, 0.86))));
    paper.setAttribute('transform', `translate(${lerp(SCOUT[0], SCOUT[0] + 74, rise)} ${lerp(SCOUT[1], SCOUT[1] - 118, rise)}) scale(${lerp(0.15, 1, rise) * lerp(1, 0.32, fold)})`);

    const lift = (p: Pt): Pt => [p[0] + 14, p[1] - 50];
    const hops: [number, number, Pt, Pt][] = [
      [0.86, 1.0, [SCOUT[0] + 74, SCOUT[1] - 118], lift(SCOUT)],
      [1.55, 1.92, lift(SCOUT), lift(P1)],
      [2.12, 2.46, lift(P1), lift(P2)],
      [2.6, 2.92, lift(P2), lift([START_X + 39, G - 122])],
      [4.22, 4.46, lift([END_X + 39, G - 122]), DISPLAY],
    ];
    let at: Pt = hops[0][2];
    hops.forEach(([a, b, from, to], i) => {
      if (t < a) return;
      const k = seg(t, a, b);
      const arc = i === 0 ? 0 : Math.sin(k * Math.PI) * 34;
      at = [lerp(from[0], to[0], k), lerp(from[1], to[1], k) - arc];
    });
    if (t >= 2.92 && t < 4.22) at = lift(W);
    const open = seg(t, 4.46, 4.62);
    envelope.setAttribute('opacity', String(seg(t, 0.76, 0.88) * (1 - open)));
    envelope.setAttribute('transform', `translate(${at[0]} ${at[1]}) scale(${1 + open * 1.4})`);
    opened.setAttribute('opacity', String(open));

    // Everyone who has passed it on keeps a copy
    copies[0].setAttribute('opacity', String(seg(t, 2.12, 2.3)));
    copies[1].setAttribute('opacity', String(seg(t, 2.6, 2.78)));
    [0.86, 1.9, 2.44, 2.9].forEach((when, i) => phones[i].setAttribute('fill', t >= when ? SKY : WHITE));

    // The Bluetooth link between whichever two devices are talking
    const links: [number, number, Pt, Pt][] = [
      [1.3, 1.98, SCOUT, P1],
      [2.04, 2.52, P1, P2],
      [2.52, 2.98, P2, [START_X + 39, G - 122]],
      [4.0, 4.52, W, [2094, 500]],
    ];
    const live = links.find(([a, b]) => t >= a && t < b);
    if (live) {
      const [a, , from, to] = live;
      const k = seg(t, a, a + 0.16);
      link.setAttribute('d', `M${from[0]} ${from[1]} L${lerp(from[0], to[0], k)} ${lerp(from[1], to[1], k)}`);
    }
    link.setAttribute('opacity', live ? '1' : '0');

    // Whoever holds the report is the one announcing it
    const source: Pt | null = t < 1 ? null : t < 1.95 ? SCOUT : t < 2.5 ? P1 : t < 2.95 ? P2 : t < 4.5 ? W : null;
    ping.classList.toggle('on', source !== null);
    if (source) ping.setAttribute('transform', `translate(${source[0]} ${source[1]})`);

    trail.setAttribute('width', String(Math.max(0, at[0] - 480) * seg(t, 0.8, 0.95)));

    const active = Math.min(captions.length - 1, Math.floor(t));
    captions.forEach((c, i) => c.classList.toggle('active', i === active));
  };

  const update = () => {
    if (!animated) return;
    const r = section.getBoundingClientRect();
    const span = r.height - stage.clientHeight;
    if (span <= 0) return;
    const t = clamp(-r.top / span) * captions.length;
    if (Math.abs(t - last) < 0.0004) return;
    last = t;
    render(Math.min(t, captions.length - 0.001));
  };

  const measure = () => {
    // CSS switches to a static overview on small screens.
    animated = getComputedStyle(stage).position === 'sticky';
    if (!animated) {
      svg.setAttribute('viewBox', overview);
      return;
    }
    size = [stage.clientWidth, stage.clientHeight];
    last = -1;
    update();
  };

  new ResizeObserver(measure).observe(stage);
  addEventListener('scroll', () => requestAnimationFrame(update), { passive: true });
  measure();
}
