// Replays the measured test runs at the speed they really happened.
export function initClocks(reduced: boolean) {
  const board = document.querySelector<HTMLElement>('.tower');
  const button = document.querySelector<HTMLButtonElement>('.tower-replay');
  if (!board || reduced) return;
  const rows = [...board.querySelectorAll<HTMLElement>('[data-seconds]')].map((el) => ({
    el,
    seconds: Number(el.dataset.seconds),
    time: el.querySelector<HTMLElement>('.tower-time')!,
    final: el.querySelector<HTMLElement>('.tower-time')!.textContent ?? '',
  }));
  const longest = Math.max(...rows.map((r) => r.seconds));
  let run = 0;

  const play = () => {
    const id = ++run;
    const start = performance.now();
    if (button) button.hidden = true;
    for (const r of rows) r.el.classList.remove('done');
    const tick = (now: number) => {
      if (id !== run) return;
      const t = (now - start) / 1000;
      for (const r of rows) {
        const at = Math.min(t, r.seconds);
        r.el.style.setProperty('--run', String(at / longest));
        if (at >= r.seconds) {
          if (!r.el.classList.contains('done')) { r.el.classList.add('done'); r.time.textContent = r.final; }
        } else r.time.textContent = at.toFixed(1).padStart(4, '0');
      }
      if (t < longest) requestAnimationFrame(tick);
      else if (button) button.hidden = false;
    };
    requestAnimationFrame(tick);
  };

  for (const r of rows) { r.el.style.setProperty('--run', '0'); r.time.textContent = '00.0'; }
  const seen = new IntersectionObserver(([e]) => {
    if (!e.isIntersecting) return;
    seen.disconnect();
    play();
  }, { threshold: 0.5 });
  seen.observe(board);
  button?.addEventListener('click', play);
}
