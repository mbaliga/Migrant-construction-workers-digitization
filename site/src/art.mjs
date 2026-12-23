// Ankita's drawings: the stepladder mark, the building-site scene and one picture for each thing the site says.
// The pictures are block prints of tools and things. They are drawn in ../art and arrive here ready-made, in pictures.json.
import { readFileSync } from 'node:fs';
const prints = JSON.parse(readFileSync(new URL('pictures.json', import.meta.url), 'utf8'));
const P = '#0b5563', D = '#06343e', M = '#ffb71b', B = '#c4432a', T = '#d8ebea', W = '#fff', K = '#8a5638', K2 = '#5f3a26', K3 = '#a9714a', H = '#241a17';
const r1 = (v) => +v.toFixed(1);
const line = (d, c, w, extra = '') => `<path d="${d}" fill="none" stroke="${c}" stroke-width="${w}" stroke-linecap="round" stroke-linejoin="round"${extra}/>`;
const cut = (d, c, w) => `<path d="${d}" fill="none" stroke="${c}" stroke-width="${w}"/>`;
const p = (d, c) => `<path d="${d}" fill="${c}"/>`;
const c = (x, y, r, f) => `<circle cx="${x}" cy="${y}" r="${r}" fill="${f}"/>`;
const b = (x, y, w, h, f, rx = 0) => `<rect x="${x}" y="${y}" width="${w}" height="${h}" fill="${f}"${rx ? ` rx="${rx}"` : ''}/>`;
const g = (t, s) => `<g transform="${t}">${s}</g>`;

/* The mark: the A of Ankita is a stepladder, the thing a worker stands on to reach further. The top step is marigold. */
export const mark = (leg = P, step = M, size = 40) => `<svg class="mark" viewBox="0 0 48 48" width="${size}" height="${size}" aria-hidden="true">${markPaths(leg, step)}</svg>`;
export const markPaths = (leg, step) => `<path fill="${leg}" d="M17 4h14l15 40H35.5L24 12.2 12.5 44H2z"/><path fill="${leg}" d="M12 31.5h24v6H12z"/><path fill="${step}" d="M16.5 20h15v6h-15z"/>`;
export const icon = () => `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="12" fill="${P}"/><g transform="translate(9 8.5) scale(.96)">${markPaths('#fff', M)}</g></svg>`;

/** Each picture is a file of its own: the phone fetches it once and keeps it for every page. */
export const pictures = Object.fromEntries(Object.entries(prints).filter(([n]) => !n.startsWith('scene-')).map(([n, d]) => [n, [64, 64, d]]));
export const pic = (name, cls = '') => { if (!pictures[name]) throw new Error(`no picture called ${name}`); return `<img class="pic${cls ? ' ' + cls : ''}" src="/pictures/${name}.svg" width="64" height="64" alt="" loading="lazy">`; };
export const speaker = '<svg viewBox="0 0 24 24" width="28" height="28" aria-hidden="true"><path fill="currentColor" d="M3 9h4.5L13 4v16l-5.5-5H3z"/><path fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" d="M16.5 8.5a5 5 0 0 1 0 7M19 5.5a9.2 9.2 0 0 1 0 13"/></svg>';
export const stopper = '<svg viewBox="0 0 24 24" width="28" height="28" aria-hidden="true"><path fill="currentColor" d="M5 5h14v14H5z"/></svg>';
export const arrow = '<svg class="go" viewBox="0 0 24 24" width="24" height="24" aria-hidden="true"><path fill="none" stroke="currentColor" stroke-width="3" stroke-linecap="round" stroke-linejoin="round" d="M8 4l8 8-8 8"/></svg>';

/* The scene: a site in Hyderabad in the morning. */
function drawScene() {
  const O = '#f5a30a', O2 = '#e8930a', BAM = '#8a5a22', C1 = '#0b5563', C2 = '#0d6677';
  let s = '';
  // the old city, far away
  s += g('translate(20 300)', p('M22 200V96h116v104z', O) + [16, 128].map((x) => b(x, 20, 16, 180, O) + p(`M${x} 20a8 13 0 0 1 16 0z`, O) + b(x - 3, 52, 22, 5, O) + b(x - 3, 88, 22, 5, O) + b(x + 7, 0, 2, 9, O)).join('') + p('M52 200v-50a28 30 0 0 1 56 0v50z', M) + b(32, 104, 96, 5, M));
  s += p('M176 500V408h46v-26h40v48h52v70z', O);
  // the building going up
  const X = 372, floors = [500, 392, 284, 176];
  s += b(X + 12, 176, 306, 324, C2) + [0, 1, 2].map((i) => b(X + 20 + i * 101, 184, 88, 316, O)).join('');
  s += [[1, 0], [0, 1]].map(([i, k]) => brickwork(X + 20 + i * 101, floors[k] - 94, 88, 94)).join('');
  floors.slice(1).forEach((y) => { s += b(X, y - 10, 330, 16, C1); });
  s += [0, 1, 2, 3].map((i) => b(X + 6 + i * 101, 176, 16, 324, C1)).join('');
  s += [0, 1, 2, 3].map((i) => [0, 5, 10].map((d) => cut(`M${X + 9 + i * 101 + d} 168v-${20 + d}`, B, 2)).join('')).join('');
  s += brickwork(X + 121, 340, 56, 44);
  // bamboo scaffold
  s += [X - 26, X + 336].map((x) => line(`M${x} 500V120`, BAM, 6)).join('') + [446, 338, 230].map((y) => line(`M${X - 40} ${y}h384`, BAM, 5)).join('') + line(`M${X - 26} 446 ${X + 10} 338M${X + 336} 338l-40-108`, BAM, 4.5);
  s += prints['scene-back'] + b(0, 498, 720, 40, D) + prints['scene-front'];
  return s;
}
function brickwork(x, y, w, h) {
  let d = '';
  for (let r = 1; r * 11 < h; r++) d += `M${x} ${r1(y + h - r * 11)}h${w}`;
  for (let r = 0; r * 11 < h; r++) for (let i = r % 2 ? 11 : 22; i < w; i += 22) d += `M${x + i} ${r1(y + h - r * 11)}v-${Math.min(11, r1(h - r * 11))}`;
  return b(x, y, w, h, B) + cut(d, '#e58a6f', 1.4);
}

pictures.scene = [720, 442, `<g transform="translate(0 -96)">${drawScene()}</g>`];
export const scene = () => '<img class="scene" src="/pictures/scene.svg" width="720" height="442" alt="">';
