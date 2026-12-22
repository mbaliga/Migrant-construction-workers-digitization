// geometry helpers
const f = (v) => +v.toFixed(1);
export const C = { peacock: '#0b5563', deep: '#06343e', gold: '#ffb71b', brick: '#c4432a', mist: '#e4f0ef', cream: '#fbf3e2', ink: '#12272c' };
function spline(p, n = 10) {
  const o = []; const g = (i) => p[Math.max(0, Math.min(p.length - 1, i))];
  for (let i = 0; i < p.length - 1; i++) for (let k = 0; k < n; k++) {
    const t = k / n, a = g(i - 1), b = g(i), c = g(i + 1), d = g(i + 2);
    o.push([0, 1, 2].map((j) => 0.5 * (2 * b[j] + (c[j] - a[j]) * t + (2 * a[j] - 5 * b[j] + 4 * c[j] - d[j]) * t * t + (3 * b[j] - a[j] - 3 * c[j] + d[j]) * t * t * t)));
  }
  o.push(p[p.length - 1]); return o;
}
const smooth = (q, close) => { // polyline -> quadratic smooth path
  let d = `M${f((q[0][0] + q[1][0]) / 2)} ${f((q[0][1] + q[1][1]) / 2)}`;
  const m = q.length; for (let i = 1; i <= (close ? m : m - 2); i++) { const a = q[i % m], b = q[(i + 1) % m]; d += `Q${f(a[0])} ${f(a[1])} ${f((a[0] + b[0]) / 2)} ${f((a[1] + b[1]) / 2)}`; }
  return d + (close ? 'Z' : '');
};
/** a limb: points [x, y, width] ; round ends unless flat */
export function tube(p, { flat0 = false, flat1 = false, n = 4 } = {}) {
  const s = spline(p, n), L = [], R = [];
  s.forEach((q, i) => { const a = s[Math.max(0, i - 1)], b = s[Math.min(s.length - 1, i + 1)]; let dx = b[0] - a[0], dy = b[1] - a[1]; const l = Math.hypot(dx, dy) || 1; dx /= l; dy /= l; const w = q[2] / 2; L.push([q[0] - dy * w, q[1] + dx * w]); R.push([q[0] + dy * w, q[1] - dx * w]); q.push(dx, dy); });
  const cap = (q, sg) => { const w = q[2] / 2, dx = q[3] * sg, dy = q[4] * sg; return [[-0.8, .62], [-.35, .95], [.35, .95], [.8, .62]].map(([u, v]) => [q[0] + dx * w * v * .95 + dy * w * u * sg * -1, q[1] + dy * w * v * .95 - dx * w * u * sg * -1]); };
  const e = s[s.length - 1], st = s[0];
  const c1 = flat1 ? [] : cap(e, 1), c0 = flat0 ? [] : cap(st, -1);
  const near = (pt, arr) => arr.length && Math.hypot(arr[0][0] - pt[0], arr[0][1] - pt[1]) > Math.hypot(arr[arr.length - 1][0] - pt[0], arr[arr.length - 1][1] - pt[1]) ? arr.slice().reverse() : arr;
  return smooth([...L, ...near(L[L.length - 1], c1), ...R.reverse(), ...near(R[R.length - 1], c0)], true);
}
/** closed smooth shape through control points */
export const blob = (p) => smooth(p, true);
export const curve = (p) => smooth([[2 * p[0][0] - p[1][0], 2 * p[0][1] - p[1][1]], ...p, [2 * p[p.length - 1][0] - p[p.length - 2][0], 2 * p[p.length - 1][1] - p[p.length - 2][1]]], false);
