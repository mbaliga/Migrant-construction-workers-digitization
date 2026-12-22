// The wall: a registration, built course by course. Cells with leaning shared walls, laid like brickwork.
// Same corner and wall logic as the Hyle cell buttons in the 8 Dec design. Seeded, so every build draws the same wall.
const G = 5;

function rng(seed) {
  let s = seed >>> 0;
  return (a, b) => { s = (s * 1664525 + 1013904223) >>> 0; return a + (s / 4294967296) * (b - a); };
}
const n = (v) => +v.toFixed(1);

function cell(tl, tr, bl, br, y, h, q) {
  const [a, c, d, e] = q;
  return `M${n(tl + a)} ${n(y)}L${n(tr - d)} ${n(y)}Q${n(tr)} ${n(y)} ${n(tr)} ${n(y + d)}L${n(br)} ${n(y + h - e)}Q${n(br)} ${n(y + h)} ${n(br - e)} ${n(y + h)}L${n(bl + c)} ${n(y + h)}Q${n(bl)} ${n(y + h)} ${n(bl)} ${n(y + h - c)}L${n(tl)} ${n(y + a)}Q${n(tl)} ${n(y)} ${n(tl + a)} ${n(y)}Z`;
}

function course(cuts, y, h, W, r) {
  const lean = cuts.map((_, i) => (i === 0 || i === cuts.length - 1 ? [0, 0] : [r(-4.5, 4.5), r(-4.5, 4.5)]));
  const out = [];
  for (let i = 0; i < cuts.length - 1; i++) {
    const L = cuts[i] * W, R = cuts[i + 1] * W, gl = i === 0 ? 0 : G / 2, gr = i === cuts.length - 2 ? 0 : G / 2;
    const q = [0, 0, 0, 0].map(() => h * 0.14 + r(0, 9));
    out.push({ d: cell(L + lean[i][0] + gl, R + lean[i + 1][0] - gr, L + lean[i][1] + gl, R + lean[i + 1][1] - gr, y, h, q), x: L + gl, w: R - L });
  }
  return out;
}

const TICK = (x, y) => `<path class="tick" d="M${x} ${y}l5 5 9-10"/>`;
const RING = (x, y) => `<circle class="ring" cx="${x + 7}" cy="${y}" r="5.5"/>`;

export function wall() {
  const W = 400, H = 74, r = rng(74);
  // top course first; built from the bottom up
  const rows = [
    { cuts: [0, 0.3, 0.86], label: 1, text: 'Card issued', state: 'todo' },
    { cuts: [0, 0.62, 1], label: 0, text: 'The board checks it', state: 'now' },
    { cuts: [0, 0.22, 0.74, 1], label: 1, text: 'You agree', state: 'done' },
    { cuts: [0, 0.52, 0.83, 1], label: 0, text: 'Form filled', state: 'done' },
  ];
  const TH = rows.length * H + (rows.length - 1) * G;
  let s = '';
  rows.forEach((row, i) => {
    const y = i * (H + G);
    s += `<g class="course ${row.state}" style="--i:${rows.length - 1 - i}">`;
    course(row.cuts, y, H, W, r).forEach((c, k) => {
      const main = k === row.label;
      s += `<path class="${main ? 'main' : 'side'}" d="${c.d}"/>`;
      if (main) {
        const x = n(c.x + 20), cy = y + H / 2;
        s += (row.state === 'done' ? TICK(x, cy) : row.state === 'now' ? `<circle class="dot" cx="${x + 7}" cy="${cy}" r="5.5"/>` : RING(x, cy));
        s += `<text x="${x + 26}" y="${cy + 6}">${row.text}</text>`;
      }
    });
    s += '</g>';
  });
  return `<svg class="wall" viewBox="-1 -1 ${W + 2} ${TH + 2}" role="img" aria-label="A registration drawn as a wall, built from the bottom up. Form filled: done. You agree: done. The board checks it: happening now. Card issued: still to come.">${s}</svg>`;
}

export function mark(fill = 'var(--accent)', nucleus = 'var(--on-accent)') {
  return `<svg viewBox="0 0 28 24" width="28" height="24" aria-hidden="true"><path fill="${fill}" d="${cell(1, 25, 3, 27, 1, 22, [7, 6, 5, 8])}"/><circle fill="${nucleus}" cx="18" cy="13" r="3.6"/></svg>`;
}
