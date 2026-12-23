// Solid shapes: a flat front, two darker sides and a hard shadow, all lit from the top left.
import CL from 'clipper-lib';
import svgpath from 'svgpath';
const Z = 100, toI = (qs) => qs.map((q) => q.map(([x, y]) => ({ X: Math.round(x * Z), Y: Math.round(y * Z) })));
const f = (v) => +v.toFixed(1);
const flat = new Map();
export function poly(d) { // path -> polygon; curves become short straight pieces
  if (flat.has(d)) return flat.get(d);
  const rings = []; let o; const add = (x, y) => o.push([Math.round(x * 20) / 20, Math.round(y * 20) / 20]);
  svgpath(d).abs().unshort().unarc().iterate((s, i, x, y) => {
    const [t, ...v] = s;
    if (t === 'M') { o = []; rings.push(o); add(v[0], v[1]); } else if (t === 'L') add(v[0], v[1]); else if (t === 'H') add(v[0], y); else if (t === 'V') add(x, v[0]);
    else if (t === 'Q') for (let k = 1; k <= 4; k++) { const u = k / 4, w = 1 - u; add(w * w * x + 2 * w * u * v[0] + u * u * v[2], w * w * y + 2 * w * u * v[1] + u * u * v[3]); }
    else if (t === 'C') for (let k = 1; k <= 8; k++) { const u = k / 8, w = 1 - u; add(w ** 3 * x + 3 * w * w * u * v[0] + 3 * w * u * u * v[2] + u ** 3 * v[4], w ** 3 * y + 3 * w * w * u * v[1] + 3 * w * u * u * v[3] + u ** 3 * v[5]); }
  });
  const g = [rings.filter((q) => q.length > 2)]; flat.set(d, g); return g;
}
/** Joins polygons into one outline, so the parts never show a seam. */
function join(qs) {
  const c = new CL.Clipper(), o = new CL.Paths(), I = toI(qs).map((q) => (CL.Clipper.Orientation(q) ? q : q.slice().reverse()));
  c.AddPaths(I, CL.PolyType.ptSubject, true); c.Execute(CL.ClipType.ctUnion, o, CL.PolyFillType.pftNonZero, CL.PolyFillType.pftNonZero);
  return CL.Clipper.CleanPolygons(o, 12).filter((q) => q.length > 2).map((q) => { let d = '', px, py; q.forEach((p, i) => { const x = f(p.X / Z), y = f(p.Y / Z); d += i ? `l${f(x - px)} ${f(y - py)}` : `M${x} ${y}`; px = i ? f(px + f(x - px)) : x; py = i ? f(py + f(y - py)) : y; }); return d + 'z'; }).join('').replace(/ -/g, '-');
}
const area = (q) => { let a = 0; for (let i = 0; i < q.length; i++) { const [x, y] = q[i], [u, v] = q[(i + 1) % q.length]; a += x * v - u * y; } return a / 2; };
/** Moves a path: the same words as an SVG transform. */
export const at = (d, tr) => svgpath(d).transform(tr).round(2).toString();
/** The sides you see when a shape is given depth (dx, dy). Returns [right-hand sides, undersides]. */
export function sides(ds, dx, dy) {
  const lit = [], dark = [];
  for (const d of ds) for (const q0 of poly(d)[0]) {
    const q = area(q0) > 0 ? q0 : q0.slice().reverse();   // clockwise on screen, so the outside is on the left
    for (let i = 0; i < q.length; i++) {
      const [ax, ay] = q[i], [bx, by] = q[(i + 1) % q.length], nx = by - ay, ny = ax - bx, l = Math.hypot(nx, ny); if (l < .05 || (nx * dx + ny * dy) / l < .01) continue;
      (ny / l > .55 ? dark : lit).push([[ax, ay], [bx, by], [bx + dx, by + dy], [ax + dx, ay + dy]]);
    }
  }
  return [lit.length ? join(lit) : '', dark.length ? join(dark) : ''];
}
/** Everything a shape sweeps over on its way to (dx, dy): the hard shadow. */
export function sweep(ds, dx, dy) {
  const o = [];
  for (const d of ds) for (const q of poly(d)[0]) { o.push(q, q.map(([x, y]) => [x + dx, y + dy])); for (let i = 0; i < q.length; i++) { const [ax, ay] = q[i], [bx, by] = q[(i + 1) % q.length]; o.push([[ax, ay], [bx, by], [bx + dx, by + dy], [ax + dx, ay + dy]]); } }
  return join(o);
}

export const points = (d) => poly(d)[0].flat();
