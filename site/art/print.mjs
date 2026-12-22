// The block print. Turns a drawing (a list of parts) into flat SVG paths: shapes, a carved shadow and carved lines.
// Nothing is left for the browser to clip or repeat, so the pictures can sit anywhere, any number of times.
import CL from 'clipper-lib';
// whole-number polygon sums, so shared edges never trip it
const Z = 100, toI = (g) => g.flat().map((q) => q.map(([x, y]) => ({ X: Math.round(x * Z), Y: Math.round(y * Z) })));
const run = (op, a, b) => { const c = new CL.Clipper(), o = new CL.Paths(); c.AddPaths(toI(a), CL.PolyType.ptSubject, true); if (b.length) c.AddPaths(toI(b), CL.PolyType.ptClip, true); c.Execute(op, o, CL.PolyFillType.pftNonZero, CL.PolyFillType.pftNonZero); return o.length ? [o.map((q) => { const r = q.map((p) => [p.X / Z, p.Y / Z]); r.push(r[0]); return r; })] : []; };
const pc = { difference: (a, ...b) => run(CL.ClipType.ctDifference, a, b.flat()), intersection: (a, b) => run(CL.ClipType.ctIntersection, a, b), union: (a, ...b) => run(CL.ClipType.ctUnion, a, b.flat()) };
import { C } from './geo.mjs';
const r = (v) => +v.toFixed(1);
export const mix = (a, b, t) => { const h = (s) => [1, 3, 5].map((i) => parseInt(s.slice(i, i + 2), 16)); const x = h(a), y = h(b); return '#' + x.map((v, i) => Math.round(v + (y[i] - v) * t).toString(16).padStart(2, '0')).join(''); };
const flat = new Map();
function poly(d) { // path -> polygon, for the few commands these drawings use
  if (flat.has(d)) return flat.get(d);
  const t = d.match(/[a-zA-Z]|-?\d*\.?\d+/g); let i = 0, x = 0, y = 0, c = ''; const o = []; const n = () => +t[i++];
  while (i < t.length) {
    if (/[a-zA-Z]/.test(t[i])) c = t[i++];
    if (c === 'Z' || c === 'z') continue;
    if (c === 'M' || c === 'L') { x = n(); y = n(); o.push([x, y]); if (c === 'M') c = 'L'; }
    else if (c === 'l') { x += n(); y += n(); o.push([x, y]); } else if (c === 'H') { x = n(); o.push([x, y]); } else if (c === 'V') { y = n(); o.push([x, y]); }
    else if (c === 'h') { x += n(); o.push([x, y]); } else if (c === 'v') { y += n(); o.push([x, y]); }
    else if (c === 'Q') { const a = n(), b = n(), e = n(), f = n(); for (let k = 1; k <= 3; k++) { const u = k / 3, v = 1 - u; o.push([v * v * x + 2 * v * u * a + u * u * e, v * v * y + 2 * v * u * b + u * u * f]); } x = e; y = f; }
    else throw new Error('path ' + c + ' in ' + d);
  }
  const g = [[[...o.map(([p, q]) => [Math.round(p * 20) / 20, Math.round(q * 20) / 20])]]]; flat.set(d, g); return g;
}
const move = (g, dx, dy) => g.map((p) => p.map((q) => q.map(([x, y]) => [x + dx, y + dy])));
const area = (q) => { let a = 0; for (let i = 0; i < q.length - 1; i++) a += q[i][0] * q[i + 1][1] - q[i + 1][0] * q[i][1]; return Math.abs(a / 2); };
function thin(q, e) { // drop points that hardly bend the line
  const o = [q[0]]; for (let i = 1; i < q.length - 1; i++) { const [ax, ay] = o[o.length - 1], [bx, by] = q[i], [cx, cy] = q[i + 1]; const l = Math.hypot(cx - ax, cy - ay) || 1; if (Math.abs((cx - ax) * (ay - by) - (ax - bx) * (cy - ay)) / l > e) o.push(q[i]); } return o;
}
const out = (g, min, e) => g.map((p) => p.filter((q) => area(q) > min).map((q) => { const s = thin(q, e); let d = '', px, py; s.forEach(([x, y], i) => { x = r(x); y = r(y); d += i ? `l${r(x - px)} ${r(y - py)}` : `M${x} ${y}`; px = i ? r(px + r(x - px)) : x; py = i ? r(py + r(y - py)) : y; }); return d + 'z'; }).join('')).join('').replace(/ -/g, '-');
function stripes(g, gap, w, a) {
  let x0 = 1e9, y0 = 1e9, x1 = -1e9, y1 = -1e9; g.flat(2).forEach(([x, y]) => { x0 = Math.min(x0, x); x1 = Math.max(x1, x); y0 = Math.min(y0, y); y1 = Math.max(y1, y); });
  const cs = Math.cos(a), sn = Math.sin(a), R = Math.hypot(x1 - x0, y1 - y0) / 2 + gap, cx = (x0 + x1) / 2, cy = (y0 + y1) / 2, o = [];
  const base = cx * -sn + cy * cs; for (let v = Math.ceil((base - R) / gap) * gap; v < base + R; v += gap) { const h = v - base; const P = (u, k) => [cx + u * cs - (h + k) * sn, cy + u * sn + (h + k) * cs]; o.push([[P(-R, 0), P(R, 0), P(R, w * .8), P(-R, w)]]); }
  return o;
}
/** k: how heavy the cutting is. Small pictures need a heavier hand. */
export function print(parts, { k = 1, hatch = true } = {}) {
  return parts.map((p) => {
    if (p.raw) return p.raw;
    const dark = p.k === 'hair' || p.c === C.peacock || p.c === C.deep, skin = p.k === 'skin';
    const base = dark ? C.deep : skin ? mix(p.c, '#e08a4a', .45) : p.c, cut = dark ? (p.k === 'hair' ? '#3f7d86' : C.cream) : C.deep;
    const g = poly(p.d), [ax, ay] = p.s || [9, -5]; let o = `<path d="${p.d}" fill="${base}" stroke="${C.deep}" stroke-width="${r((p.kw || 3) * k)}" stroke-linejoin="round"/>`;
    if (p.pat) { const s = p.pat(k); const m = pc.intersection(g, s); o += `<path d="${out(m, 1, .2)}" fill="${p.patc || C.deep}"/>`; }
    if (!p.flat) {
      const e = .22 * k, dir = dark ? -1 : 1, near = pc.difference(g, move(g, dir * ax * (dark ? .55 : .8), dir * ay * (dark ? .55 : .8)));
      if (p.k !== 'hair') o += `<path d="${out(near, 2 * k, e)}" fill="${cut}"/>`;
      if (hatch) { const far = pc.difference(g, move(g, dir * ax * (dark ? 1.45 : 2.1), dir * ay * (dark ? 1.45 : 2.1)), ...(p.k === 'hair' || !near.length ? [] : [near])); if (far.length) o += `<path d="${out(pc.intersection(far, stripes(g, 6 * k, 2.5 * k, -.56)), 1.5 * k, e)}" fill="${cut}"/>`; }
    }
    if (p.ln) o += `<path d="${p.ln.join('')}" fill="none" stroke="${dark ? cut : C.deep}" stroke-width="${r(2.6 * k)}" stroke-linecap="round" stroke-linejoin="round"/>`;
    return o + (p.ft ? p.ft(k) : '');
  }).join('');
}
