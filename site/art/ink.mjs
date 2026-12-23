// Flat ink with grain. A shape has no outline: one solid colour, short light dashes where the ink missed the paper, and dark ones for shade.
// The grain is a handful of dashed rows cut to the shape, so it costs a few hundred bytes and needs no filter, clip or bitmap.
import { poly } from './solid.mjs';
let seed = 7; const rnd = () => { seed = (seed * 16807) % 2147483647; return seed / 2147483647; };
export const reseed = (n) => { seed = n; };
const spans = (g, y) => { const x = []; for (const q of g[0]) for (let i = 0; i < q.length; i++) { const [ax, ay] = q[i], [bx, by] = q[(i + 1) % q.length]; if ((ay > y) !== (by > y)) x.push(ax + (y - ay) / (by - ay) * (bx - ax)); } return x.sort((a, b) => a - b); };
const dashes = (lo, hi) => Array.from({ length: 11 }, () => [+(.6 + rnd() * 1.9).toFixed(1), +(lo + rnd() * (hi - lo)).toFixed(1)]).flat().join(' ');
/** size: one grain, in the units of the drawing. light: colour of the misses. dark: [colour, how far the shade reaches across, from which side] */
export function ink({ d, c, light = '#fff', a = .34, dark, size = 1, grain = true, tile }) {
  let o = `<path d="${d}" fill="${c}"/>`; if (!grain) return o;
  const g = poly(d), ys = g[0].flat().map((p) => p[1]), top = Math.min(...ys), bot = Math.max(...ys), f = (v) => +v.toFixed(1), n = (v) => Math.round(v);
  const layer = (col, alpha, gap, lo, hi, cutTo) => {
    const rows = [[], [], [], []];
    for (let y = top + rnd() * gap; y < bot; y += gap * (.7 + rnd() * .6)) { const x = spans(g, y); for (let i = 0; i + 1 < x.length; i += 2) { let [l, r] = [x[i], x[i + 1]]; if (cutTo) [l, r] = cutTo(l, r, (y - top) / (bot - top)); l += rnd() * 5 * size; if (r - l > 2 * size) rows[rnd() * 4 | 0].push(`M${n(l)} ${f(y)}H${n(r)}`); } }
    return rows.filter((r) => r.length).map((r) => `<path d="${r.join('')}" stroke="${col}" stroke-opacity="${alpha}" stroke-width="${f(1.15 * size)}" stroke-dasharray="${dashes(lo, hi).split(' ').map((v) => f(v * size)).join(' ')}" fill="none"/>`).join('');
  };
  if (dark) { const [col, reach, side = 'l'] = dark; const cut = (k) => (l, r, v) => { const w = (r - l) * reach * k * Math.sqrt(rnd()); return side === 'l' ? [l, l + w] : side === 'r' ? [r - w, r] : v > 1 - reach * k * Math.sqrt(rnd()) ? [l, r] : [0, 0]; }; o += layer(col, .8, 2.3 * size, .8, 3.2, cut(1)) + layer(col, .8, 2.6 * size, .5, 1.8, cut(.5)); }
  return o + (tile ? `<path d="${d}" fill="url(#${tile})"/>` : layer(light, a, 3 * size, 1.4, 8));
}
/** For the one big picture: loose specks on a tile, used by every shape in it. */
export function specks(id, col, a, w, n) {
  let d = ''; for (let i = 0; i < n; i++) d += `M${Math.round(rnd() * w * 10) / 10} ${Math.round(rnd() * w * 10) / 10}h${(.5 + rnd() * 2.2).toFixed(1)}`;
  return `<pattern id="${id}" width="${w}" height="${w}" patternUnits="userSpaceOnUse"><path d="${d}" stroke="${col}" stroke-opacity="${a}" stroke-width="1" fill="none"/></pattern>`;
}
