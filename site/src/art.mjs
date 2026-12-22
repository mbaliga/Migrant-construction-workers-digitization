// Ankita's drawings: the stepladder mark, the building-site scene and one picture for each thing the site says.
// Flat colour, no outlines, no faces. People have different skin tones and clothes, women and men.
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

/* People: head and shoulders */
const hat = (x, y, f = M) => p(`M${x - 9} ${y}a9 9.5 0 0 1 18 0h2.5v3h-23v-3z`, f);
const hair = (x, y) => p(`M${x - 8} ${y + 1}a8 8 0 0 1 16 0l-1.5 1.5c-3-3.5-9-4-13 0z`, H);
function bust(x, y, { skin = K, top = P, head = 'hat', s = 1, drape, vest } = {}) {
  let o = '';
  if (head === 'long') o += p('M-9.5-13a9.5 9.5 0 0 1 19 0V2h-19z', H);
  o += p('M-15 18V9C-15 2-9-1 0-1S15 2 15 9v9z', top) + p('M-3.5-6h7V1a3.5 3 0 0 1-7 0z', skin) + c(0, -12, 7.5, skin);
  if (drape) o += p('M-8 0C-2 5 8 10 10 18H-1C-4 11-10 6-13 3z', drape);
  if (vest) o += p('M-8-.300-3 18h-7V1zM8-.300 3 18h7V1z', vest);
  if (head === 'hat') o += hat(0, -14);
  if (head === 'hair') o += hair(0, -14);
  if (head === 'grey') o += p('M-8-13a8 8 0 0 1 16 0l-1.5 1.5c-3-3.5-9-4-13 0z', '#b9c4c4');
  if (head === 'long') o += p('M-8-11.5c1-7 5-8 8-8s7 1 8 8c-4-1-6-3-8-5.5-2 2.5-4 4.5-8 5.5z', H);
  return g(`translate(${x} ${y}) scale(${s})`, o);
}

/* Small parts */
const rupee = (x, y, s, f) => g(`translate(${x} ${y}) scale(${s})`, cut('M-6-8H6.5M-6-3.5H6.5M-6-8h3.5a4.5 4.5 0 0 1 0 9H-6L2.5 9.5', f, 2.4));
const coin = (x, y, r) => c(x, y, r, M) + rupee(x, y, r / 13, D);
const tick = (x, y, s = 1, f = W) => line(`M${x - 5 * s} ${y}l${r1(3.6 * s)} ${r1(4 * s)} ${r1(7 * s)}-${r1(8.5 * s)}`, f, r1(3.2 * s));
const lines = (x, y, ws, f, gap = 6) => ws.map((w, i) => b(x, y + i * gap, w, 2.8, f)).join('');
const card = (x, y, w, h, f = P) => b(x, y, w, h, f, 3.5);
const paper = (x, y, w, h, f = W) => p(`M${x} ${y}h${w - 9}l9 9v${h - 9}h-${w}z`, f) + p(`M${x + w - 9} ${y}l9 9h-9z`, '#9fc4c4');
const phone = (x, y, w, h, body = '') => b(x, y, w, h, D, 4) + b(x + 3, y + 5, w - 6, h - 12, T) + c(x + w / 2, y + h - 3.6, 1.6, W) + body;
const office = (x, y, s = 1) => g(`translate(${x} ${y}) scale(${s})`, p('M0 17 25 2l25 15v4H0z', P) + b(3, 46, 44, 5, P) + [7, 17, 27, 37].map((v) => b(v, 23, 6, 21, P)).join('') + c(25, 13, 3, M));
const thumb = (x, y, s, f) => g(`translate(${x} ${y}) scale(${s})`, `<ellipse rx="10" ry="13" fill="${f}"/>` + cut('M-6 9C-7-3-5-8 0-8S7-3 6 9M-2.8 10C-3.5 1-3-4 0-4S3.5 1 2.8 10M0 0v10', W, 1.6));
const hand = (y) => p(`M4 ${y + 6}h9c5-5 11-5 15-2l8 3c4 1 4 6 0 6h-9 11l12-6c5-2 7 3 4 6L39 ${y + 25}c-3 2-6 2-10 2H4z`, K);

export const ART = {
  // what do you need
  register: card(4, 18, 50, 34) + b(10, 25, 15, 19, W) + bust(17.5, 38, { s: .42, skin: K3, top: B }) + lines(30, 27, [18, 18, 11], W) + c(52, 17, 11, M) + cut('M52 11v12M46 17h12', D, 3.4),
  renew: b(6, 12, 44, 44, P, 4) + b(6, 12, 44, 11, D, 4) + b(14, 7, 5, 10, M) + b(37, 7, 5, 10, M) + b(12, 28, 32, 22, W) + tick(27, 39, 1.3, B) + c(50, 48, 12.5, M) + cut('M55.5 44.5a6.5 6.5 0 1 0 1 5', D, 3) + p('M58.5 39.5v7.5h-7.5z', D),
  benefits: coin(33, 19, 15) + hand(32) + b(0, 36, 7, 26, P),
  accident: p('M3 20h34v30H3z', W) + p('M3 20h34v30H3z', '#eef6f5') + p('M37 27h12l11 12v11H37z', P) + p('M41 31h7l6 7H41z', T) + b(3, 44, 57, 6, B) + p('M16 25h7v5h5v7h-5v5h-7v-5h-5v-7h5z', B) + b(30, 14, 9, 6, M, 2) + c(16, 51, 6.5, D) + c(47, 51, 6.5, D) + c(16, 51, 2.5, W) + c(47, 51, 2.5, W),
  help: bust(24, 44, { head: 'long', skin: K, top: B, s: 1.1 }) + line('M34 38l5-8', K, 6) + b(33, 20, 7, 14, D, 2) + line('M46 20a9 9 0 0 1 0 14M51 15a16 16 0 0 1 0 24', M, 3.6),
  // trades
  mason: b(4, 44, 26, 12, B) + b(33, 44, 27, 12, B) + b(16, 30, 28, 11, B) + p('M30 26 52 4l6 14c-6 7-16 10-28 8z', '#8fa9ab') + line('M55 9l5-6', D, 6),
  carpenter: p('M4 34 46 16l4 10L8 44z', '#8fa9ab') + p('M8 44l3-5 2 3 3-5 2 3 3-5 2 3 3-5 2 3 3-5 2 3 3-5 2 3 3-5 2 3 3-5 2 3 1-4 2 2-42 18z', '#8fa9ab') + p('M44 14l10-5c5-1 8 6 6 12l-4 9-9 1z', M) + c(53, 19, 3.5, W) + b(4, 48, 56, 9, K3),
  painter: b(8, 8, 40, 16, M, 3) + cut('M48 16h8v14H32v8', D, 4) + b(27.5, 37, 9, 21, P, 3) + p('M8 24h12v9a3 3 0 0 1-6 0v-3a3 3 0 0 1-6 0z', M),
  electrician: p('M32 4a19 19 0 0 1 11 34c-2 2-3 4-3 7H24c0-3-1-5-3-7A19 19 0 0 1 32 4z', M) + p('M34 11 23 27h7l-2 12 12-17h-8z', D) + b(24, 47, 16, 4, P) + b(24, 53, 16, 4, P) + b(28, 58, 8, 3, P),
  plumber: p('M8 24h26c12 0 18 6 18 17H40c0-4-2-6-6-6H8z', P) + b(4, 20, 7, 19, D) + b(22, 13, 7, 11, D) + b(13, 7, 25, 7, M, 3) + p('M46 46c4 6 5 8 5 10a5 5 0 0 1-10 0c0-2 1-4 5-10z', '#3d95a8'),
  labourer: p('M6 26h52l-8 17H14z', '#56757a') + p('M11 26C15 13 24 17 28 11c7-6 21 1 25 15z', K3) + b(4, 23, 56, 5, D, 2) + line('M18 60 34 47', K2, 5) + p('M30 42l12 4-6 9z', D),
  place: p('M32 4a20 20 0 0 1 20 20c0 14-20 36-20 36S12 38 12 24A20 20 0 0 1 32 4z', B) + b(22, 17, 9, 17, W) + b(33, 12, 9, 22, W) + b(24.5, 20, 4, 3.5, B) + b(24.5, 26, 4, 3.5, B) + b(35.5, 15.5, 4, 3.5, B) + b(35.5, 21.5, 4, 3.5, B) + b(35.5, 27.5, 4, 3.5, B),
  // papers
  photos: g('rotate(-8 24 32)', b(6, 12, 28, 36, P, 2) + b(9, 15, 22, 30, T) + bust(20, 35, { s: .7, top: B, head: 'hair' })) + g('rotate(7 44 34)', b(30, 16, 28, 36, D, 2) + b(33, 19, 22, 30, W) + bust(44, 39, { s: .7, top: B, head: 'hair' })),
  aadhaar: card(3, 14, 58, 38, D) + b(6, 17, 52, 32, W) + b(10, 22, 14, 17, T) + bust(17, 33.5, { s: .4, top: P, head: 'hair' }) + lines(28, 23, [25, 18, 22], P) + [10, 24, 38].map((x) => b(x, 43, 11, 3.2, D)).join(''),
  ration: b(10, 6, 44, 52, B, 3) + b(10, 6, 7, 52, '#8f2e1b', 3) + p('M35 48V20', B) + cut('M35 50V20', M, 2.6) + [22, 29, 36].map((y) => p(`M35 ${y}c-9-1-9-7-9-7 6-1 9 2 9 7zM35 ${y}c9-1 9-7 9-7-6-1-9 2-9 7z`, M)).join(''),
  voter: card(4, 20, 42, 32) + b(9, 26, 13, 17, W) + bust(15.5, 37.5, { s: .37, top: M, head: 'hair', skin: K3 }) + lines(26, 28, [15, 15, 9], W) + p('M46 60V24a5 5 0 0 1 10 0v36z', K) + p('M48 22a3 3.5 0 0 1 6 0v5h-6z', '#f1d3bd') + cut('M51 20v10', '#3b1d63', 2.8),
  bank: p('M6 12h24v42H6z', P) + p('M34 12h24v42H34z', P) + b(30, 12, 4, 42, D) + lines(11, 20, [14, 14, 14, 9], W) + coin(46, 32, 9.5),
  family: bust(18, 30, { s: .95, top: P, head: 'hair', skin: K2 }) + bust(45, 32, { s: .92, top: B, head: 'long', drape: M, skin: K3 }) + bust(31, 47, { s: .8, top: M, head: 'hair' }),
  nominee: bust(17, 38, { top: P, skin: K2, s: 1 }) + bust(48, 38, { top: B, head: 'long', drape: M, skin: K, s: 1 }) + coin(33, 17, 10) + line('M27 40h9M32 35.5l4.5 4.5-4.5 4.5', D, 3),
  // steps
  form: b(8, 8, 38, 50, P, 3) + b(12, 14, 30, 40, W) + b(19, 4, 16, 9, D, 2) + lines(17, 21, [20, 20, 12, 20], P, 8) + g('rotate(38 49 34)', b(45.5, 14, 7, 30, M) + p('M45.5 44h7L49 52z', D)),
  agree: paper(6, 6, 38, 50, T) + lines(12, 16, [19, 25, 25], P, 7) + b(12, 38, 26, 2, D) + thumb(43, 43, 1.1, B),
  board: office(3, 5, 1.16),
  card: card(3, 16, 52, 36) + b(9, 23, 16, 20, W) + bust(17, 37, { s: .46, skin: K, top: B }) + lines(30, 25, [19, 19, 12], W) + c(51, 49, 11.5, '#2c8a4b') + tick(51, 49, 1.15),
  calendar: b(8, 12, 48, 46, P, 4) + b(8, 12, 48, 12, B, 4) + b(17, 6, 6, 11, D) + b(41, 6, 6, 11, D) + b(14, 28, 36, 24, W) + [0, 1, 2, 3, 4, 5, 6, 7].map((i) => b(18 + (i % 4) * 8, 32 + (i > 3 ? 9 : 0), 5, 5, i === 6 ? M : '#a9cccb')).join('') + cut('M32 38.5h9v8.5h-9z', B, 2.2),
  pay: b(4, 18, 48, 28, '#2c8a4b', 2) + c(28, 32, 8.5, W) + rupee(28, 32, .62, '#2c8a4b') + b(8, 22, 5, 3, W) + b(43, 39, 5, 3, W) + coin(50, 47, 11),
  receipt: p('M10 5h36v52l-6-4-6 4-6-4-6 4-6-4-6 4z', T) + rupee(28, 17, .85, B) + lines(17, 29, [22, 22, 13], P, 6.5) + c(47, 43, 11, '#2c8a4b') + tick(47, 43, 1.1),
  late: c(32, 34, 25, D) + c(32, 34, 19, W) + line('M32 22v13l8 5', B, 4) + b(28, 3, 8, 6, D),
  // benefits
  marriage: bust(18, 42, { top: '#f3ead7', skin: K2, head: 'hair', s: 1.05 }) + bust(46, 42, { top: B, head: 'long', skin: K3, s: 1.05 }) + cut('M10 41c0 16 16 16 16 0M38 41c0 16 16 16 16 0', M, 5),
  birth: bust(25, 36, { top: P, head: 'long', drape: B, skin: K, s: 1.35 }) + p('M22 52c0-9 9-13 19-13 9 0 15 4 15 10s-7 9-15 9H30c-5 0-8-2-8-6z', M) + c(48, 47, 6, K3) + line('M12 58c6 2 14 2 20 1', K, 7),
  hospital: b(3, 14, 5, 42, D) + b(56, 32, 5, 24, D) + b(3, 40, 58, 7, P) + p('M28 40c0-8 5-11 12-11h12c3 0 4 2 4 5v6z', M) + c(18, 33, 7, K) + b(10, 37, 18, 4, T) + c(47, 13, 11, B) + p('M44.5 6.5h5v4h4v5h-4v4h-5v-4h-4v-5h4z', W),
  disability: c(30, 11, 7, K) + hair(30, 9.5) + p('M20 21h20l2 20H22z', P) + line('M25 40v18', D, 7.5) + line('M37 40v7', D, 7.5) + line('M40 25l8 9', K, 5.5) + line('M53 24 48 59M47 25l10-2', K2, 3.6),
  aids: cut('M14 8h7l5 28h20l6 16h6', D, 4.5) + b(23, 26, 21, 5, B, 2) + c(28, 45, 14.5, P) + c(28, 45, 10, W) + c(28, 45, 3, P) + c(50, 55, 5, P) + b(20, 11, 5, 20, B, 2),
  death: p('M32 4c7 9 9 12 9 17a9 9 0 0 1-18 0c0-5 2-8 9-17z', M) + p('M32 14c3 4 4 6 4 8a4 4 0 0 1-8 0c0-2 1-4 4-8z', B) + b(30.5, 27, 3, 6, D) + b(23, 32, 18, 22, '#f3ead7') + p('M23 32h18v5c-3 5-4 0-6 3-3 4-4-3-7-2-2 1-3 3-5-1z', W) + b(12, 53, 40, 6, P, 3),
  funeral: [[18, 20], [33, 14], [47, 22]].map(([x, y], i) => cut(`M${x} ${y}C${x} ${y + 18} 32 34 32 56`, '#2c8a4b', 3) + [0, 1, 2, 3, 4, 5].map((k) => c(r1(x + 6 * Math.cos(k * 1.047)), r1(y + 6 * Math.sin(k * 1.047)), 4.6, i === 1 ? B : M)).join('') + c(x, y, 4, i === 1 ? M : B)).join('') + p('M20 42h24l-7 18H27z', P),
  training: p('M4 30c10-4 20-3 28 2 8-5 18-6 28-2v26c-10-4-20-3-28 2-8-5-18-6-28-2z', P) + p('M8 33c8-3 16-2 22 2v18c-7-4-14-5-22-3zM56 33c-8-3-16-2-22 2v18c7-4 14-5 22-3z', W) + g('translate(32 22) scale(1.45)', hat(0, 0)),
  pension: bust(24, 44, { top: P, head: 'grey', skin: K, s: 1.25 }) + line('M50 60V30c0-6-9-6-9 0', K2, 4) + coin(49, 15, 11),
  // accident
  clinic: b(8, 16, 48, 42, P) + b(4, 56, 56, 4, D) + c(32, 16, 12.5, B) + p('M29.5 9h5v4.5H39v5h-4.5V23h-5v-4.5H25v-5h4.5z', W) + [13, 43].map((x) => b(x, 34, 8, 7, T) + b(x, 45, 8, 7, T)).join('') + b(26, 40, 12, 18, M),
  police: bust(32, 44, { top: '#b08d57', skin: K, head: '', s: 1.35 }) + p('M18 24c0-9 7-14 14-14s14 5 14 14c-9-4-19-4-28 0z', '#8c6a38') + p('M19 23c8-4 18-4 26 0v4c-8-3-18-3-26 0z', D) + c(32, 17, 3, M) + b(22, 50, 7, 3, M) + b(36, 50, 7, 3, M),
  papers: paper(4, 10, 32, 42, T) + paper(11, 5, 32, 42, '#bfdcdb') + lines(17, 18, [18, 20, 20, 12], P, 6.5) + phone(37, 24, 22, 38) + b(42, 34, 12, 12, W) + lines(44, 36, [8, 8, 5], P, 3.4),
  // help
  ambulance: '', woman: bust(27, 44, { head: 'long', skin: K, top: P, drape: M, s: 1.3 }) + b(45, 12, 13, 24, D, 3) + b(47, 15, 9, 15, T),
  cheat: phone(16, 4, 32, 56) + p('M32 14 44 36H20z', B) + b(30.5, 21, 3, 8, W) + b(30.5, 31, 3, 3, W),
  web: c(32, 32, 25, P) + cut('M32 7c-14 14-14 36 0 50 14-14 14-36 0-50zM8 24h48M8 40h48', W, 2.6),
  complaint: p('M5 8h54v36H30L17 57V44H5z', P) + b(29.5, 15, 5, 14, M) + b(29.5, 32, 5, 5, M),
  phonecall: p('M14 5c4-2 7-1 9 3l4 9c1 3 0 5-3 7l-3 2c3 7 9 13 16 16l3-4c2-2 4-3 7-1l8 5c4 2 4 5 2 9-4 7-11 9-19 6C21 51 10 38 6 22 4 14 7 8 14 5z', P) + line('M39 6a19 19 0 0 1 19 19M39 15a10 10 0 0 1 10 10', M, 4),
  // staying safe, sign-in, joining, details
  secret: b(10, 27, 44, 32, P, 4) + cut('M19 28V19a13 13 0 0 1 26 0v9', D, 6) + [20, 28, 36, 44].map((x) => c(x, 43, 3, M)).join(''),
  stop: p('M16 32V16a3.5 3.5 0 0 1 7 0V9a3.5 3.5 0 0 1 7 0V7a3.5 3.5 0 0 1 7 0v5a3.5 3.5 0 0 1 7 0v25l4-6c3-4 8-1 6 3L43 54c-3 5-7 7-13 7-9 0-14-6-14-14z', K) + cut('M23 16v14M30 9v20M37 12v18', K2, 1.6),
  worker: bust(32, 42, { top: B, skin: K2, s: 1.45 }),
  field: bust(32, 42, { top: P, head: 'long', skin: K3, vest: M, s: 1.45 }) + b(38, 42, 18, 21, D, 2) + b(40.5, 46, 13, 14, W) + lines(42.5, 48.5, [9, 9, 6], P, 4),
  desk: b(8, 10, 48, 33, D, 3) + b(12, 14, 40, 25, T) + b(17, 27, 6, 8, P) + b(26, 21, 6, 14, B) + b(35, 24, 6, 11, M) + b(44, 18, 4, 17, P) + b(28, 43, 8, 8, D) + b(18, 51, 28, 5, D, 2),
  getapp: phone(15, 3, 34, 58) + line('M32 14v21M23 27l9 9 9-9', B, 5),
  sms: phone(8, 6, 32, 54) + p('M22 14h38v24H38l-9 9v-9h-7z', M) + lines(28, 21, [26, 17], D, 7),
  code: phone(13, 3, 38, 58) + [0, 1, 2, 3, 4, 5].map((i) => b(19 + (i % 3) * 9, 17 + (i > 2 ? 14 : 0), 7, 10, W) + c(22.5 + (i % 3) * 9, 22 + (i > 2 ? 14 : 0), 1.8, B)).join(''),
  finger: thumb(32, 32, 2.15, P),
  nosale: coin(32, 32, 19) + `<circle cx="32" cy="32" r="25" fill="none" stroke="${B}" stroke-width="6"/>` + cut('M14.5 14.5l35 35', B, 6),
  bin: b(8, 12, 48, 7, D, 2) + b(25, 5, 14, 8, D, 2) + p('M13 22h38l-4 38H17z', P) + cut('M25 28l1.5 26M39 28l-1.5 26', W, 3.4),
  eye: p('M3 32c14-24 44-24 58 0-14 24-44 24-58 0z', P) + c(32, 32, 11.5, W) + c(32, 32, 6.5, D),
  list: b(10, 5, 44, 54, P, 3) + [15, 28, 41].map((y) => c(20, y + 3, 4, M) + b(29, y + 1.5, 18, 3.2, W)).join(''),
};
ART.ambulance = ART.accident;

export const pic = (name, cls = '') => `<svg class="pic${cls ? ' ' + cls : ''}" viewBox="0 0 64 64" aria-hidden="true">${ART[name]}</svg>`;
export const speaker = '<svg viewBox="0 0 24 24" width="28" height="28" aria-hidden="true"><path fill="currentColor" d="M3 9h4.5L13 4v16l-5.5-5H3z"/><path fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" d="M16.5 8.5a5 5 0 0 1 0 7M19 5.5a9.2 9.2 0 0 1 0 13"/></svg>';
export const stopper = '<svg viewBox="0 0 24 24" width="28" height="28" aria-hidden="true"><path fill="currentColor" d="M5 5h14v14H5z"/></svg>';
export const arrow = '<svg class="go" viewBox="0 0 24 24" width="24" height="24" aria-hidden="true"><path fill="none" stroke="currentColor" stroke-width="3" stroke-linecap="round" stroke-linejoin="round" d="M8 4l8 8-8 8"/></svg>';

/* The scene: a site in Hyderabad in the morning. Everyone stands on the same ground line, y = 500. */
function person(x, y, s, o) {
  const { skin = K, shirt = P, legs = D, hat: h = M, arms = '', back = '', vest, hairdo } = o;
  let q = back + line('M-6-46-8-3M6-46 9-3', legs, 11.5) + b(-15, -5, 13, 5, H, 2) + b(3, -5, 13, 5, H, 2) + p('M-14-88c0-5 4-7 14-7s14 2 14 7l-2 44h-24z', shirt);
  if (vest) q += p('M-13-90l7-4 3 50h-9zM13-90l-7-4-3 50h9z', vest) + b(-12, -62, 24, 5, W);
  q += b(-4, -102, 8, 10, skin, 3) + c(0, -110, 10, skin);
  q += h ? g('translate(0 -113) scale(1.25)', hat(0, 0, h)) : hairdo === 'bun' ? p('M-11-108c-1-9 5-14 11-14s12 5 11 14c-6-1-9-4-11-7-2 3-5 6-11 7z', H) + c(-10, -114, 5.5, H) : p('M-10.5-109c0-8 5-12 10.5-12s10.5 4 10.5 12c-6-6-15-6-21 0z', H);
  return g(`translate(${x} ${y}) scale(${s})`, q + arms);
}
function sari(x, y, s, { skin, cloth, drape, arms = '', top = '' }) {
  return g(`translate(${x} ${y}) scale(${s})`, b(-11, -5, 10, 5, skin, 2) + b(3, -5, 10, 5, skin, 2) + p('M-11-60h22L19-5h-38z', cloth) + p('M-12-88c0-5 4-7 12-7s12 2 12 7l-1 30h-22z', drape) + p('M-12-90c10 6 21 22 24 42l6 42H7C5-40-3-60-13-72z', cloth) + b(-3.5, -102, 7, 10, skin, 3) + c(0, -110, 9.5, skin) + p('M-10.5-108c-1-9 5-13.5 10.5-13.5s11.5 4.5 10.5 13.5c-6-1-9-3-10.5-6-1.5 3-4.5 5-10.5 6z', H) + c(-10, -106, 5.5, H) + arms + top);
}

export function scene() {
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
  // brick wall on the first floor with the mason
  s += brickwork(X + 121, 340, 56, 44);
  s += person(X + 205, 383, .74, { skin: K2, shirt: B, legs: '#33474b', arms: line('M-9-84-30-62-44-58', K2, 8.5) + line('M10-84 14-58-14-50', K2, 8.5) + p('M-60-62l16-3 2 7-13 2z', '#d3dfe0') });
  // bamboo scaffold
  s += [X - 26, X + 336].map((x) => line(`M${x} 500V120`, BAM, 6)).join('') + [446, 338, 230].map((y) => line(`M${X - 40} ${y}h384`, BAM, 5)).join('') + line(`M${X - 26} 446 ${X + 10} 338M${X + 336} 338l-40-108`, BAM, 4.5);
  // painter on the stepladder: the mark, at work
  s += g(`translate(${X + 236} 388) scale(2.35)`, markPaths(D, '#fff')) ;
  s += person(X + 292, 436, .86, { skin: K3, shirt: '#f3ead7', legs: P, arms: line('M-9-86-34-104-40-128', K3, 8.5) + line('M10-84 18-60 8-48', K3, 8.5) + b(-56, -140, 30, 11, W, 2) + b(3, -48, 15, 17, B, 2) });
  // ground
  s += b(0, 498, 720, 40, D);
  // a woman carrying mortar
  s += sari(92, 502, 1.62, { skin: K, cloth: B, drape: P, arms: line('M-9-86-26-108-17-131', K, 7.5) + line('M10-84 17-62 12-46', K, 7.5), top: p('M-26-140h52l-8 15h-36z', '#56757a') + p('M-20-140c4-9 11-7 16-10s16 0 23 10z', '#cfc3ad') + b(-28, -142, 56, 4, D, 2) + p('M-9-125h18l-2 5H-7z', M) });
  // the field worker and a worker with his card
  s += person(328, 504, 1.66, { hat: '#fff', skin: K2, shirt: '#e9f3f2', legs: '#33474b', arms: line('M10-85 20-64 4-58', K2, 8.5) + line('M-10-85-22-66-34-74', K2, 8.5) + g('translate(-52 -92) rotate(-8)', card(0, 0, 25, 17, P) + b(3, 4, 7, 9, W) + b(13, 5, 9, 2, W) + b(13, 9, 9, 2, W)) });
  s += person(214, 504, 1.6, { skin: K3, shirt: P, legs: D, hat: '', hairdo: 'bun', vest: '#fff', arms: line('M-10-85-20-62-3-56', K3, 8) + line('M10-85 24-66 14-56', K3, 8) + g('translate(-6 -78) rotate(6)', b(0, 0, 24, 30, H, 2) + b(3, 5, 18, 22, W) + b(6, 9, 12, 2, P) + b(6, 14, 12, 2, P) + b(6, 19, 8, 2, P)) });
  return `<svg class="scene" viewBox="0 96 720 442" preserveAspectRatio="xMidYMax slice" aria-hidden="true">${s}</svg>`;
}
function brickwork(x, y, w, h) {
  let d = '';
  for (let r = 1; r * 11 < h; r++) d += `M${x} ${r1(y + h - r * 11)}h${w}`;
  for (let r = 0; r * 11 < h; r++) for (let i = r % 2 ? 11 : 22; i < w; i += 22) d += `M${x + i} ${r1(y + h - r * 11)}v-${Math.min(11, r1(h - r * 11))}`;
  return b(x, y, w, h, B) + cut(d, '#e58a6f', 1.4);
}
