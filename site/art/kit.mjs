// The colours and the tools. A thing is a list of parts: [path, colour] stands up, [path, colour, 0] is flat on the front.
import { ink } from './ink.mjs';
import { at, sides, sweep } from './solid.mjs';
//            front      right side  underside
const TONES = {
  M: ['#ffb71b', '#e28a00', '#b96300'], B: ['#d5402a', '#a32a18', '#7a1b0e'], P: ['#0b5563', '#06343e', '#042730'], D: ['#06343e', '#021e25', '#02161b'],
  W: ['#fff8ea', '#c3d9d6', '#8fb6b8'], G: ['#2f9e69', '#1d7049', '#125236'], K: ['#f48ca8', '#d0607f', '#a94463'], S: ['#9fd8ea', '#66aec7', '#45899f'], T: ['#2c97a4', '#1b6d78', '#114f58'], O: ['#ff8552', '#d95d2c', '#a8431a'], U: ['#2159cf', '#163f9b', '#0f2f78'] };
/** Grounds and the shadow that falls on each. */
export const GROUND = { M: ['#ffb71b', '#e69a00'], P: ['#0b5563', '#063f4a'], D: ['#06343e', '#03222a'], B: ['#c4432a', '#972816'], G: ['#1c7c53', '#115a3a'], U: ['#2159cf', '#163f9b'], K: ['#f9a6bd', '#e27f9c'], S: ['#9fd8ea', '#72bbd2'], W: ['#fff6df', '#e9d6a8'] };
export const col = (k) => (TONES[k] ? TONES[k][0] : k);
export const set = { size: 1.7, tile: false };
export const rect = (x, y, w, h) => `M${x} ${y}H${x + w}V${y + h}H${x}Z`;
export const disc = (x, y, r, b = r) => `M${x - r} ${y}A${r} ${b} 0 1 1 ${x + r} ${y}A${r} ${b} 0 1 1 ${x - r} ${y}Z`;
export const line = (d, w, c) => ['~' + d, c, w];   // a drawn line, flat on the front
/** Puts a thing in the picture. tr: where. deep: how thick. drop: how far the shadow falls; shade: its colour. */
export function put(parts, tr = '', { deep = [12, 14], drop = [26, 30], shade = null, grain = .16 } = {}) {
  if (shade && !drop) return '';
  const P = parts.map(([d, c, fl]) => (d[0] === '~' ? ['~' + (tr ? at(d.slice(1), tr) : d.slice(1)), c, fl] : [tr ? at(d, tr) : d, c, fl]));
  const up = P.filter(([d, , fl]) => d[0] !== '~' && fl === undefined), scale = tr.match(/scale\((-?[\d.]+)/) ? Math.abs(+tr.match(/scale\((-?[\d.]+)/)[1]) : 1;
  let o = shade && drop ? `<path fill="${shade}" d="${sweep(up.map((p) => p[0]), deep[0] + drop[0], deep[1] + drop[1])}"/>` : '';
  if (shade) return o;   // shadows are drawn first, under everything
  if (deep) for (const [d, c] of up) { const [a, b] = sides([d], ...deep); if (a) o += `<path fill="${TONES[c][1]}" d="${a}"/>`; if (b) o += `<path fill="${TONES[c][2]}" d="${b}"/>`; }
  for (const [d, c, w] of P) o += d[0] === '~' ? `<path d="${d.slice(1)}" fill="none" stroke="${col(c)}" stroke-width="${+(w * scale).toFixed(1)}" stroke-linecap="round" stroke-linejoin="round"/>`
    : w === undefined && grain ? ink({ d, c: col(c), size: set.size, a: ['W', 'S'].includes(c) ? grain * 1.3 : grain, light: ['W', 'S'].includes(c) ? '#3f9fa8' : '#fff', tile: set.tile && (['W', 'S'].includes(c) ? 'grain-w' : 'grain') }) : `<path fill="${col(c)}" d="${d}"/>`;
  return o;
}

/* Tools and things, each around its own middle */
export const spade = (blade = 'T', wood = 'M', grip = 'B', l = 'D', long = 0) => [[rect(-15, -160 - long, 30, 176 + long), wood], [rect(-66, -196 - long, 132, 42), grip], ['M-32-14H32V42H-32Z', grip], ['M-96 34H96V120Q94 190 0 246Q-94 190-96 120Z', blade], line('M0 74V176', 10, l), line('M-72 60H-44M44 60H72', 10, l)];
export const trowel = (steel = 'W', wood = 'M', l = 'D') => [[rect(60, -11, 60, 22), wood], ['M-132 0L74-92V92Z', steel], [rect(108, -30, 170, 60), wood], line('M-60 0H36', 10, l), line('M136-24V24', 10, l)];
export const tin = (body = 'P', band = 'W', paint = 'M', wire = 'D') => [['M-88-88C-88-206 88-206 88-88H70C70-180-70-180-70-88Z', wire], [rect(-90, -92, 180, 222), body], ['M-102-108H102V-66C102-32 66-32 66-60C66-76 44-76 44-58V-2C44 28 8 28 8-2V-46C8-64-12-64-12-46V-28C-12-4-46-4-46-28V-54C-46-72-64-72-64-58C-64-38-102-40-102-66Z', paint], [rect(-90, 34, 180, 56), band, 0]];
export const brush = (wood = 'B', steel = 'W', hair = 'M', l = 'D') => [['M-17-190Q0-216 17-190L30-40H-30Z', wood], ['M-50 10H50V92L31 122L16 102L0 132L-16 106L-32 124L-50 92Z', hair], [rect(-52, -48, 104, 62), steel], line('M-36-28H36M-36-6H36', 8, l), line('M-22 34V78M4 34V92M28 34V72', 8, l)];
/** The plain profile picture everybody knows from a phone. */
export const profile = (x, y, w, h, bg = 'S', fg = 'P') => { const u = w / 100, cx = x + w / 2, b = y + h; return [[rect(x, y, w, h), bg, 0], [disc(cx, b - 70 * u, 22 * u), fg, 0], [`M${cx - 41 * u} ${b}C${cx - 41 * u} ${b - 52 * u} ${cx + 41 * u} ${b - 52 * u} ${cx + 41 * u} ${b}Z`, fg, 0]]; };
export const bars = (x, y, ws, c = 'P', gap = 30, h = 16) => ws.map((w, i) => [rect(x, y + i * gap, w, h), c, 0]);
export const card = (body = 'P', rim = 'W', l = 'W') => [[rect(-158, -104, 316, 208), rim], [rect(-144, -90, 288, 180), body, 0], ...profile(-124, -66, 98, 128, 'W', 'B'), ...bars(-6, -58, [130, 130, 82], l, 40, 21)];
export const turban = (c = 'W', fan = 'M', l = 'D') => [['M-52-92L-118-180L-84-194L-60-188L-38-202L-8-192L-22-88Z', fan], ['M84 20C122 24 136 56 138 96L150 176H92L84 96Z', c], ['M-134 34C-150-34-96-106-6-108C86-108 148-44 132 34C74 62-76 62-134 34Z', c],
  line('M-54-110L-84-178M-42-112L-42-186M-32-112L-16-182', 7, l), line('M114 78L122 154', 8, l), line('M-126 6C-70-6-14-52 6-102M-130-24C-90-34-50-64-38-94M-104 40C-24 32 40-20 58-90', 9, l), line('M124 0C100 0 62-18 42-46M126 32C82 30 36 14 10-8M114-42C96-46 76-58 62-74', 9, l)];
export const helmet = (c = 'M', l = 'D') => [['M-104 2C-104-84-54-122 0-122C54-122 104-84 104 2Z', c], ['M-128 0H108C130 0 142 12 142 30H-128Z', c], line('M-34-110C-44-76-44-40-42-10M34-110C44-76 44-40 42-10', 9, l), line('M-104 0H108', 8, l)];
export const brick = (w = 118, h = 54, c = 'B') => [[rect(-w / 2, -h / 2, w, h), c]];
export const plus = (x, y, r, c = 'B', fl) => [`M${x - r * .34} ${y - r}h${r * .68}v${r * .66}h${r * .66}v${r * .68}h${-r * .66}v${r * .66}h${-r * .68}v${-r * .66}h${-r * .66}v${-r * .68}h${r * .66}z`, c, fl];
export const badge = (x, y, r, c, mark, l) => [[disc(x, y, r), c], mark === 'plus' ? line(`M${x} ${y - r * .52}V${y + r * .52}M${x - r * .52} ${y}H${x + r * .52}`, r * .34, l) : line(`M${x - r * .46} ${y + r * .04}l${r * .33} ${r * .34} ${r * .6} ${-r * .74}`, r * .28, l)];
/** Wedges that open out from one point, a little lighter than the ground. */
export const rays = (x, y, n, c, r = 400, turn = 0) => { let d = ''; for (let i = 0; i < n; i++) { const a = (i / n) * 2 * Math.PI + turn, b = a + Math.PI / n; d += `M${x} ${y}L${(x + r * Math.cos(a)).toFixed(0)} ${(y + r * Math.sin(a)).toFixed(0)}L${(x + r * Math.cos(b)).toFixed(0)} ${(y + r * Math.sin(b)).toFixed(0)}Z`; } return `<path fill="${c}" d="${d}"/>`; };
