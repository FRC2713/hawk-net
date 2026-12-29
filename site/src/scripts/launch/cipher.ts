// Slides sample reports through a window where they turn into ciphertext. The ciphertext is
// real: each visit encrypts the samples with a fresh AES-256-GCM key.
export async function initCipher(reduced: boolean) {
  const root = document.querySelector<HTMLElement>('.cipher');
  if (!root) return;
  const rows = [...root.querySelectorAll<HTMLElement>('[data-row]')];

  if (crypto.subtle) {
    const key = await crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, false, ['encrypt']);
    for (const cell of root.querySelectorAll<HTMLElement>('[data-secret]')) {
      const text = cell.dataset.secret ?? '';
      const iv = crypto.getRandomValues(new Uint8Array(12));
      const out = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, key, new TextEncoder().encode(text)));
      cell.textContent = btoa(String.fromCharCode(...out)).slice(0, text.length);
    }
    const note = root.querySelector<HTMLElement>('[data-live]');
    if (note?.dataset.live) note.textContent = note.dataset.live;
  }

  if (reduced) return;
  const window_ = root.querySelector<HTMLElement>('.cipher-window')!;
  const update = () => {
    const r = window_.getBoundingClientRect();
    if (r.bottom < -100 || r.top > innerHeight + 100) return;
    const p = (innerHeight - r.top) / (innerHeight + r.height) - 0.5;
    for (const row of rows) row.style.setProperty('--slide', `${(p * Number(row.dataset.row)).toFixed(2)}vw`);
  };
  addEventListener('scroll', () => requestAnimationFrame(update), { passive: true });
  addEventListener('resize', update);
  update();
}
