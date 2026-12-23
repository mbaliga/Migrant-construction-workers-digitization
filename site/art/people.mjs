// Everyone on the site, in block print. Run: node people.mjs <where to write people.json>
import fs from 'fs';
import { C, tube, blob } from './geo.mjs';
import { head } from './head.mjs';
import { print } from './print.mjs';
const S = { a: '#8a5638', b: '#a9714a', c: '#6b412a' }, D = C.deep, TEAL = '#2f8792', SLEEVE = '#126a7a', WHITE = '#ffffff', GREY = '#33474b', CREAM = '#f3e6cc';
const G = (tr, ...kids) => ({ tr, kids: kids.flat(9) });
const draw = (n, o) => Array.isArray(n) ? n.map((x) => draw(x, o)).join('') : n.kids ? `<g transform="${n.tr}">${draw(n.kids, o)}</g>` : print([n], o);
const raw = (s) => ({ raw: s });
const checks = (x, y, w, h) => () => { const o = []; for (let i = x; i < x + w; i += 17) o.push([[[i - 1.3, y], [i + 1.3, y], [i + 1.3 - 6, y + h], [i - 1.3 - 6, y + h]]]); for (let j = y; j < y + h; j += 17) o.push([[[x - 20, j - 1.3], [x + w, j - 1.3 - 10], [x + w, j + 1.3 - 10], [x - 20, j + 1.3]]]); return o; };
const box = (x, y, w, h, c, o = {}) => ({ d: `M${x} ${y}H${x + w}V${y + h}H${x}Z`, c, k: 'hard', flat: true, ...o });
const brick = (x, y, w, h, i = 0) => box(x, y, w, h, i % 4 ? C.brick : '#b03a24', { flat: false, s: [2, -4] });
const fingers = (n, f, c) => Array.from({ length: n }, (_, i) => ({ d: tube(f(i)), c, k: 'skin', flat: true }));
const coin = (x, y, r) => raw(`<circle cx="${x}" cy="${y}" r="${r}" fill="${C.gold}" stroke="${D}" stroke-width="${+(r * .13).toFixed(1)}"/><path d="M-6-8H6.500M-6-3.500H6.500M-6-8h3.500a4.500 4.500 0 0 1 0 9H-6L2.500 9.500" transform="translate(${x} ${y}) scale(${+(r / 13).toFixed(2)})" fill="none" stroke="${D}" stroke-width="2.400"/>`);

/** Head and shoulders, looking right. The head sits at 150, 166. */
function bust({ skin = S.a, top = WHITE, collar, towel, scarf, sari, garland, wide = 1, small, tilt = 6, hs = 1.42, hx = 0, hy = 0, bot = 0, ...h }) {
  const fem = h.sex === 'f', T = [], body = blob([[92, 226], [120, 240], [152, 236], [184, 250], [212, 270], [222, 320], ...(bot ? [] : [[214, 400]]), ...(bot ? [[214, bot], [212, bot + 6], [22, bot + 6], [20, bot]] : [[212, 640], [20, 640], [22, 440]]), [18, 350], [26, 280], [54, 246]]);
  T.push({ d: tube([[128, 184, 44], [130, 205, 44], [134, 236, 52]], { flat0: true }), c: skin, k: 'skin', ln: small ? null : ['M146 208Q142 220 150 234'] });
  if (h.hair === 'braid' && !small) T.unshift();
  T.push({ d: body, c: top, k: 'cloth', s: [14, -5], ln: small ? null : ['M62 304Q48 360 56 460', ...(fem ? [] : ['M170 290Q166 400 172 500'])] });
  T.push({ d: blob([[96, 236], [112, 258], [132, 274], [150, 260], [160, 242], [140, 250], [118, 249]]), c: skin, k: 'skin', flat: true });
  if (collar) T.push({ d: blob([[98, 226], [112, 220], [130, 246], [142, 268], [134, 284], [118, 268], [102, 246]]), c: top, k: 'cloth', flat: true }, { d: blob([[166, 230], [156, 234], [146, 260], [156, 280], [172, 254]]), c: top, k: 'cloth', flat: true });
  if (towel) T.push({ d: blob([[36, 262], [66, 236], [98, 232], [106, 262], [100, 330], [104, 440], [66, 446], [48, 440], [50, 340]]), c: C.brick, k: 'cloth', pat: checks(20, 210, 110, 250) });
  if (sari) T.push({ d: blob([[30, 280], [66, 240], [94, 232], [116, 262], [160, 318], [222, 380], [230, 640], [16, 640], [20, 400]]), c: sari, k: 'cloth', s: [10, -7], ln: ['M56 256Q100 340 190 420', 'M78 246Q120 316 216 396'] });
  if (scarf) T.push({ d: blob([[72, 250], [98, 236], [116, 262], [140, 292], [158, 252], [184, 254], [182, 290], [156, 326], [126, 322], [86, 284]]), c: C.gold, k: 'cloth', s: [8, -6], ln: ['M84 254Q112 296 140 310', 'M172 262Q164 296 146 312'] }, { d: blob([[124, 312], [152, 316], [158, 380], [150, 452], [128, 450], [130, 380]]), c: C.gold, k: 'cloth', s: [7, -4] });
  if (garland) T.push(raw(`<path d="M82 244Q84 372 134 384Q184 372 178 256" fill="none" stroke="${D}" stroke-width="37" stroke-linecap="round"/><path d="M82 244Q84 372 134 384Q184 372 178 256" fill="none" stroke="${C.gold}" stroke-width="28" stroke-linecap="round"/><path d="M82 244Q84 372 134 384Q184 372 178 256" fill="none" stroke="${C.brick}" stroke-width="11" stroke-dasharray="1 24" stroke-linecap="round"/>`));
  if (h.hair === 'braid' && !small) T.push({ d: tube([[90, 196, 30], [74, 240, 32], [68, 296, 28], [72, 350, 20], [74, 384, 10]]), c: '#1d1513', k: 'hair', ln: ['M62 218L86 234L60 252L82 270L56 288L78 306L58 324L78 340'] });
  return [G(`translate(${wide < 1 ? +(134 * (1 - wide)).toFixed(1) : 0} 0) scale(${wide} 1)`, T), G(`translate(${146 + hx} ${170 + hy}) scale(${hs}) rotate(${tilt})`, head({ skin, small, ...h }))];
}
const man = (o = {}) => bust({ skin: S.a, hair: 'helmet', tache: true, top: WHITE, collar: true, ...o });
const woman = (o = {}) => bust({ skin: S.b, sex: 'f', hair: 'bun', bindi: true, top: C.gold, sari: C.brick, wide: .92, ...o });
const field = (o = {}) => bust({ skin: S.b, sex: 'f', hair: 'braid', bindi: true, top: C.peacock, scarf: true, wide: .94, ...o });
const flip = (x, ...k) => G(`translate(${x} 0) scale(-1 1)`, ...k);
const ph = (x, y, a = 0, w = 40, h = 74) => G(`translate(${x} ${y}) rotate(${a})`, { d: `M-${w / 2}-${h / 2}H${w / 2}V${h / 2}H-${w / 2}Z`, c: D, k: 'hard', flat: true }, raw(`<path d="M-${w / 2 - 5}-${h / 2 - 8}H${w / 2 - 5}V${h / 2 - 12}H-${w / 2 - 5}Z" fill="${C.mist}"/>`));

/* The two scenes the look was chosen from */
function pair() {
  const m = [];
  m.push({ d: tube([[150, 250, 60], [196, 300, 58], [214, 380, 50], [206, 440, 44]]), c: WHITE, k: 'cloth' });
  m.push({ d: tube([[128, 170, 46], [130, 200, 46], [134, 232, 52]], { flat0: true }), c: S.a, k: 'skin', ln: ['M146 206Q142 220 150 232'] });
  m.push({ d: blob([[92, 226], [120, 240], [152, 236], [184, 250], [212, 270], [222, 320], [214, 400], [212, 820], [20, 820], [22, 440], [18, 350], [26, 280], [54, 246]]), c: WHITE, k: 'cloth', s: [16, -5], ln: ['M176 300Q170 420 178 560', 'M64 470Q100 480 140 466'] });
  m.push({ d: blob([[100, 226], [112, 218], [134, 244], [152, 262], [146, 282], [128, 268], [108, 246]]), c: WHITE, k: 'cloth', flat: true }, { d: blob([[166, 228], [156, 232], [150, 262], [164, 280], [176, 252]]), c: WHITE, k: 'cloth', flat: true });
  m.push({ d: blob([[36, 262], [66, 236], [98, 232], [106, 262], [100, 330], [104, 430], [66, 438], [48, 432], [50, 340]]), c: C.brick, k: 'cloth', pat: checks(20, 210, 110, 250) });
  m.push({ d: tube([[34, 330, 56], [36, 392, 50], [62, 424, 48], [120, 428, 42], [180, 432, 32], [212, 434, 28]]), c: S.a, k: 'skin', s: [2, -9], ln: ['M50 398Q58 410 72 412'] });
  m.push({ d: blob([[14, 286], [40, 262], [66, 272], [74, 310], [72, 372], [40, 380], [4, 372], [2, 326]]), c: WHITE, k: 'cloth', s: [12, -4], ln: ['M8 360Q40 372 70 360'] });
  const fist = [{ d: tube([[232, 420, 17], [250, 432, 16], [259, 448, 15], [262, 458, 13]]), c: S.a, k: 'skin', s: [2, -4] }, { d: blob([[196, 394], [214, 386], [238, 386], [254, 394], [256, 408], [252, 424], [238, 434], [216, 432], [200, 424]]), c: S.a, k: 'skin', s: [2, -7] }, ...fingers(4, (i) => [[232 - i * 1.5, 392 + i * 11, 14], [250 - i * 2, 394 + i * 11, 14.5], [254 - i * 3, 400 + i * 10, 12], [240 - i * 2, 403 + i * 10, 11]], S.a)];
  const w = [];
  w.push({ d: tube([[262, 300, 52], [288, 380, 46], [300, 450, 40], [330, 506, 32], [352, 530, 28]]), c: C.peacock, k: 'cloth', s: [6, -6] });
  w.push({ d: tube([[176, 178, 38], [180, 210, 38], [186, 240, 46]], { flat0: true }), c: S.b, k: 'skin' });
  w.push({ d: blob([[146, 240], [176, 250], [206, 244], [238, 256], [264, 276], [274, 330], [262, 400], [272, 820], [66, 820], [82, 440], [70, 350], [78, 284], [106, 256]]), c: C.peacock, k: 'cloth', s: [14, -6], ln: ['M176 296Q190 420 180 560', 'M232 420Q240 480 236 560'] });
  w.push({ d: blob([[150, 238], [166, 262], [192, 282], [212, 262], [216, 242], [200, 250], [178, 252]]), c: S.b, k: 'skin', flat: true });
  w.push({ d: blob([[126, 246], [150, 236], [172, 262], [196, 292], [216, 250], [240, 254], [236, 290], [210, 326], [182, 322], [140, 282]]), c: C.gold, k: 'cloth', s: [8, -6], ln: ['M140 252Q168 296 196 310', 'M228 262Q220 296 200 312'] }, { d: blob([[180, 312], [208, 316], [214, 380], [206, 452], [184, 450], [186, 380]]), c: C.gold, k: 'cloth', s: [7, -4] });
  w.push({ d: tube([[132, 176, 30], [118, 230, 32], [112, 290, 28], [116, 350, 20], [118, 384, 10]]), c: '#1d1513', k: 'hair', ln: ['M106 206L130 222L104 240L126 258L100 276L122 294L102 312L122 328L106 342'] });
  w.push({ d: tube([[98, 336, 58], [104, 402, 52], [136, 446, 48], [204, 452, 40], [262, 440, 32]]), c: SLEEVE, k: 'cloth', s: [2, -10], ln: ['M118 404Q126 422 146 428', 'M82 330Q96 350 126 342'] });
  w.push({ d: blob([[256, 424], [264, 422], [270, 456], [262, 458]]), c: C.gold, k: 'cloth', flat: true }, { d: 'M330 486L300 398L307 394L336 483Z', c: C.brick, k: 'hard', flat: true });
  w.push({ d: blob([[264, 426], [284, 418], [304, 420], [316, 432], [314, 448], [300, 458], [278, 458], [266, 452]]), c: S.b, k: 'skin', s: [2, -7] }, ...[[[288, 428, 14], [308, 432, 14], [320, 446, 12], [326, 460, 10]], [[290, 446, 13], [306, 452, 13], [314, 462, 11]], [[278, 424, 15], [292, 424, 14], [308, 432, 12], [318, 444, 10]]].map((t) => ({ d: tube(t), c: S.b, k: 'skin', flat: true })));
  const board = [{ d: 'M300 474L468 452L508 520L322 548Z', c: '#7a4a26', k: 'hard', flat: true }, { d: 'M312 470L462 451L496 509L328 533Z', c: WHITE, k: 'hard', flat: true, ln: ['M334 480l60-8', 'M339 492l84-11', 'M345 504l50-6'] }, { d: 'M348 458L388 453L392 465L353 470Z', c: C.gold, k: 'hard', flat: true }];
  return { man: [flip(700, m), G('translate(552 166) scale(-1.420 1.420) rotate(9)', head({ skin: S.a, hair: 'helmet', tache: true, gaze: 'down' }))], board, fist: G('translate(700 0) scale(-1 1) translate(8 26)', fist), woman: [w, G('translate(196 166) scale(1.420) rotate(9)', head({ skin: S.b, sex: 'f', hair: 'braid', gaze: 'down', bindi: true }))], grip: fingers(4, (i) => [[352 + i * 15, 550 - i * 2, 15], [350 + i * 15, 534 - i * 2, 14], [352 + i * 15, 524 - i * 2, 12]], S.b) };
}
function carrier() {
  const w = [], r = [], load = [];
  w.push({ d: tube([[216, 300, 42], [240, 362, 36], [262, 410, 30], [286, 446, 24]]), c: S.a, k: 'skin' }, ...fingers(3, (i) => [[284 + i * 5, 444 - i * 3, 11], [296 + i * 5, 458 - i * 3, 10.5], [294 + i * 4, 470 - i * 4, 9]], S.a), { d: blob([[276, 436], [292, 434], [304, 446], [300, 458], [286, 460]]), c: S.a, k: 'skin', flat: true }, { d: blob([[266, 414], [280, 406], [290, 424], [276, 432]]), c: C.gold, k: 'cloth', flat: true });
  w.push({ d: blob([[190, 272], [220, 274], [240, 300], [246, 334], [222, 346], [200, 330]]), c: C.gold, k: 'cloth' }, { d: tube([[156, 212, 36], [160, 240, 36], [166, 268, 44]], { flat0: true }), c: S.a, k: 'skin', ln: ['M176 240Q174 254 180 266'] });
  w.push({ d: blob([[120, 274], [160, 282], [196, 272], [226, 284], [232, 330], [216, 392], [120, 396], [100, 340], [98, 296]]), c: C.gold, k: 'cloth', s: [10, -6] }, { d: blob([[128, 272], [152, 296], [176, 296], [192, 272], [176, 280], [150, 282]]), c: S.a, k: 'skin', flat: true });
  w.push({ d: blob([[110, 372], [160, 384], [214, 372], [236, 420], [262, 500], [280, 820], [60, 820], [76, 500], [94, 420]]), c: C.brick, k: 'cloth', s: [14, -4], ln: ['M168 392Q196 470 206 600', 'M184 390Q226 470 246 600', 'M150 396Q160 480 160 600', 'M126 396Q112 480 104 600'] });
  w.push({ d: blob([[104, 286], [130, 268], [150, 286], [184, 330], [222, 372], [232, 396], [208, 404], [150, 398], [112, 396], [100, 340]]), c: C.brick, k: 'cloth', s: [10, -7], ln: ['M112 300Q140 350 196 392', 'M126 288Q160 340 214 384'] });
  load.push({ d: blob([[128, 86], [160, 78], [196, 80], [212, 92], [200, 104], [164, 106], [130, 102]]), c: C.gold, k: 'cloth', flat: true }, box(84, 74, 168, 14, '#8a5a22'), ...[[90, 48], [146, 48], [202, 48], [116, 22], [172, 22]].map(([x, y], i) => brick(x, y, 50, 25, i + 1)));
  r.push({ d: tube([[116, 312, 48], [76, 286, 42], [44, 242, 38], [58, 186, 32], [86, 138, 26]]), c: S.a, k: 'skin', s: [6, -4], ln: ['M60 246Q54 234 58 224'] }, { d: blob([[90, 296], [120, 276], [146, 300], [142, 338], [116, 352], [84, 326]]), c: C.gold, k: 'cloth', s: [8, -4] }, { d: blob([[70, 160], [93, 167], [90, 178], [65, 170]]), c: C.gold, k: 'cloth', flat: true }, { d: blob([[74, 142], [76, 122], [90, 114], [106, 120], [108, 136], [98, 148], [84, 152]]), c: S.a, k: 'skin', s: [4, -4] }, ...fingers(4, (i) => [[80 + i * 9, 126 - i, 11], [82 + i * 9, 110 - i, 11], [86 + i * 9, 100, 10]], S.a));
  return [w, G('translate(170 200) scale(1.360) rotate(-2)', head({ skin: S.a, sex: 'f', hair: 'bun', bindi: true })), G('translate(0 30)', load), r];
}
/** The painter on the stepladder: the A of the mark. Ladder feet on y = 0, 150 wide. */
function painter() {
  const leg = (d) => ({ d, c: GREY, k: 'cloth', s: [6, -3] });
  return [
    { d: 'M-24-196H24L72 0H36L0-150L-36 0H-72Z', c: D, k: 'hard', flat: true }, box(-34, -62, 68, 17, D), box(-26, -112, 52, 17, WHITE),
    leg(tube([[-10, -262, 40], [-14, -200, 34], [-10, -150, 28], [-10, -124, 24]])), leg(tube([[14, -262, 40], [22, -206, 34], [14, -160, 28], [14, -124, 24]])),
    { d: blob([[-26, -124], [-6, -128], [4, -118], [2, -111], [-26, -111]]), c: '#7a4a26', k: 'hard', flat: true }, { d: blob([[2, -124], [20, -128], [34, -118], [32, -111], [2, -111]]), c: '#7a4a26', k: 'hard', flat: true },
    { d: tube([[28, -356, 30], [54, -318, 26], [48, -276, 22]]), c: S.b, k: 'skin' }, box(32, -276, 34, 34, C.brick, { flat: false, s: [4, -3] }),
    { d: tube([[0, -404, 24], [2, -380, 26]], { flat0: true }), c: S.b, k: 'skin', flat: true },
    { d: blob([[-24, -382], [2, -386], [30, -380], [42, -350], [36, -300], [38, -246], [-32, -246], [-30, -300], [-38, -350]]), c: CREAM, k: 'cloth', s: [8, -4], ln: ['M4-360Q8-310 4-262'] },
    { d: tube([[-28, -356, 32], [-58, -374, 28], [-72, -412, 24], [-70, -446, 20]]), c: S.b, k: 'skin', s: [3, -3] }, { d: blob([[-42, -376], [-18, -384], [-6, -358], [-22, -336], [-44, -344]]), c: CREAM, k: 'cloth', s: [5, -3] },
    raw(`<path d="M-70-440V-486H-86" fill="none" stroke="${D}" stroke-width="7"/>`), box(-124, -500, 44, 24, C.gold, { flat: false, s: [3, -5] }), { d: blob([[-82, -458], [-70, -464], [-58, -456], [-58, -440], [-72, -434], [-84, -442]]), c: S.b, k: 'skin', flat: true },
    G('translate(-2 -430) scale(-.720 .720) rotate(-14)', head({ skin: S.b, hair: 'helmet', hat: C.gold })),
  ];
}
export const scenePeople = () => {
  const p = pair();
  return { back: draw(G('translate(652 498) scale(.560)', painter()), { k: 1.15 }), front: draw([G('translate(-6 162) scale(.640)', carrier()), G('translate(132 144) scale(.660)', p.man, p.board, p.fist, p.woman, p.grip)], { k: 1 }) };
};

/* Pictures. Each is drawn on 260 x 260 and shown on 64 x 64. */
const PICS = {
  worker: [man({ towel: true })],
  field: [field(), [{ d: 'M150 286L240 272L256 384L168 398Z', c: '#7a4a26', k: 'hard', flat: true }, { d: 'M160 290L234 279L248 378L176 388Z', c: WHITE, k: 'hard', flat: true, ln: ['M178 306l40-6', 'M181 324l44-7'] }], fingers(3, (i) => [[140 + i * 2, 300 + i * 15, 15], [158 + i * 2, 298 + i * 15, 14], [170 + i * 2, 299 + i * 15, 12]], S.b)],
  help: [bust({ skin: S.b, sex: 'f', hair: 'bun', bindi: true, top: TEAL, wide: .92, tilt: 2 }), ph(110, 178, 14), { d: tube([[36, 370, 56], [22, 312, 48], [52, 256, 40], [88, 218, 30]]), c: TEAL, k: 'cloth', s: [6, -5] }, { d: blob([[80, 216], [88, 196], [104, 192], [118, 202], [114, 220], [98, 230]]), c: S.b, k: 'skin', flat: true }, fingers(3, (i) => [[92 + i * 2, 206 - i * 13, 13], [108 + i * 3, 204 - i * 13, 13], [122 + i * 3, 204 - i * 13, 11]], S.b), raw(`<path d="M202 150a40 40 0 0 1 0 60M220 128a72 72 0 0 1 0 104" fill="none" stroke="${D}" stroke-width="17" stroke-linecap="round"/><path d="M202 150a40 40 0 0 1 0 60M220 128a72 72 0 0 1 0 104" fill="none" stroke="${C.gold}" stroke-width="9" stroke-linecap="round"/>`)],
  woman: [G('translate(-14 0)', woman({ skin: S.a }), ph(226, 226, 10, 46, 84), { d: tube([[196, 330, 44], [222, 304, 34], [230, 280, 28]]), c: S.a, k: 'skin' }, fingers(3, (i) => [[250, 256 - i * 14, 13], [234, 254 - i * 14, 13], [216, 252 - i * 14, 11]], S.a))],
  family: [G('translate(-22 26) scale(.700)', man({ hair: 'short', skin: S.c, top: TEAL, collar: false })), G('translate(288 34) scale(-.680 .680)', woman({ skin: S.a })), G('translate(68 150) scale(.500)', bust({ skin: S.a, hair: 'short', top: C.gold, hs: 1.75, hy: -14, tilt: 0 }))],
  nominee: [G('translate(-24 100) scale(.680)', man({ gaze: 'ahead' })), G('translate(288 100) scale(-.680 .680)', woman({})), coin(134, 112, 34), raw(`<path d="M104 292h52M136 270l22 22-22 22" fill="none" stroke="#fff" stroke-width="26" stroke-linecap="round" stroke-linejoin="round"/><path d="M104 292h52M136 270l22 22-22 22" fill="none" stroke="${D}" stroke-width="13" stroke-linecap="round" stroke-linejoin="round"/>`)],
  marriage: [G('translate(-26 48) scale(.740)', bust({ skin: S.c, hair: 'turban', tache: true, top: CREAM, garland: true, gaze: 'down' })), G('translate(292 56) scale(-.740 .740)', woman({ garland: true, gaze: 'down', skin: S.a }))],
  birth: [G('translate(4 -22)', woman({ gaze: 'down', tilt: 16, hy: -4 }), { d: tube([[180, 336, 44], [214, 340, 40]]), c: S.b, k: 'skin' }, { d: blob([[60, 330], [88, 296], [150, 284], [206, 288], [226, 316], [206, 350], [150, 366], [100, 376], [66, 364]]), c: WHITE, k: 'cloth', s: [8, -8], ln: ['M92 318Q124 334 160 310', 'M84 346Q120 354 156 338'] },
    G('translate(206 296) scale(1.050) rotate(14)', { d: blob([[-34, -6], [-32, -30], [-6, -44], [22, -38], [36, -14], [32, 14], [10, 30], [-18, 26], [-32, 12]]), c: WHITE, k: 'cloth', flat: true }, { d: blob([[-22, -6], [-18, -26], [2, -34], [22, -24], [28, -4], [20, 14], [4, 22], [-14, 14]]), c: S.b, k: 'skin', flat: true, ln: ['M-10-4Q-4 2 2-3', 'M12-3Q17 2 22-4', 'M4 11Q9 15 14 10'] }),
    { d: tube([[26, 330, 50], [44, 382, 46], [110, 388, 38], [166, 372, 28]]), c: S.b, k: 'skin', s: [3, -8] }, fingers(3, (i) => [[158 + i * 4, 362 + i * 11, 13], [178 + i * 3, 354 + i * 11, 13], [190 + i * 2, 352 + i * 11, 11]], S.b))],
  pension: [bust({ skin: S.a, hair: 'short', tache: true, age: 2, top: CREAM, towel: true }), raw(`<path d="M194 420V256q0-30 26-30t26 30" fill="none" stroke="${D}" stroke-width="22" stroke-linecap="round"/><path d="M194 420V256q0-30 26-30t26 30" fill="none" stroke="#a86a2c" stroke-width="13" stroke-linecap="round"/>`), G('translate(-12 0)', { d: blob([[180, 262], [198, 252], [222, 254], [230, 274], [220, 292], [194, 294], [180, 282]]), c: S.a, k: 'skin', s: [2, -5] }, fingers(3, (i) => [[190 + i * 1, 264 + i * 11, 13], [212, 262 + i * 11, 13], [226, 266 + i * 11, 11]], S.a)), coin(216, 108, 32)],
  police: [bust({ skin: S.b, hair: 'cap', tache: true, top: '#c49a5c', collar: true, smile: 0 }), box(60, 300, 44, 17, D), raw(`<path d="M52 270l44-20" stroke="${D}" stroke-width="13"/><circle cx="188" cy="312" r="11" fill="${C.gold}" stroke="${D}" stroke-width="4"/>`)],
};
/* Pictures laid out by hand on 64 x 64 */
const small = (x, y, s, o) => draw(G(`translate(${x - 134 * s} ${y - 166 * s}) scale(${s})`, bust({ small: true, bot: 352, ...o })), { k: 3.2, hatch: false });
const at = (s, n, k) => draw(G(`scale(${s})`, n), { k });
const F = 64 / 260;
const pictures = Object.fromEntries(Object.entries(PICS).map(([n, p]) => [n, draw(G(`scale(${F.toFixed(4)}) translate(8 -62)`, p), { k: 1.55 })]));
pictures.hospital = at(.25, [
  box(8, 60, 18, 170, D), box(226, 122, 18, 108, D), { d: blob([[24, 134], [40, 118], [92, 118], [104, 138], [92, 154], [30, 154]]), c: WHITE, k: 'cloth', s: [5, -5] },
  G('translate(74 112) scale(.900) rotate(-78)', head({ skin: S.a, hair: 'short', gaze: 'down', smile: 0 })), { d: blob([[108, 154], [104, 128], [124, 112], [170, 108], [214, 120], [228, 140], [228, 160]]), c: C.gold, k: 'cloth', s: [8, -7], ln: ['M150 116Q146 134 152 150', 'M190 118Q186 134 194 150'] }, box(8, 152, 236, 30, TEAL, { flat: false, s: [2, -6] }),
  raw(`<circle cx="190" cy="50" r="42" fill="${C.brick}" stroke="${D}" stroke-width="6"/><path d="M180 24h20v16h16v20h-16v16h-20V60h-16V40h16z" fill="#fff"/>`)], 1.6);
pictures.disability = at(.25, [
  { d: tube([[146, 142, 38], [148, 176, 32], [146, 200, 28]], { flat1: true }), c: GREY, k: 'cloth', s: [6, -3], ln: ['M134 196L160 200'] }, { d: tube([[116, 140, 40], [112, 188, 32], [110, 236, 25]]), c: GREY, k: 'cloth', s: [6, -3] }, { d: blob([[98, 236], [118, 232], [140, 243], [138, 252], [98, 252]]), c: '#7a4a26', k: 'hard', flat: true },
  raw(`<path d="M186 112L174 248M168 110h36M176 160h20" fill="none" stroke="${D}" stroke-width="18" stroke-linecap="round"/><path d="M186 112L174 248M168 110h36M176 160h20" fill="none" stroke="#c98a45" stroke-width="9" stroke-linecap="round"/>`),
  { d: tube([[128, 66, 22], [130, 86, 24]], { flat0: true }), c: S.b, k: 'skin', flat: true }, { d: blob([[98, 88], [128, 80], [158, 88], [168, 108], [162, 158], [98, 158], [92, 112]]), c: C.brick, k: 'cloth', s: [8, -4], ln: ['M136 96Q140 124 136 150'] },
  { d: tube([[98, 104, 25], [82, 132, 21], [92, 158, 18]]), c: S.b, k: 'skin', s: [4, -3] }, { d: tube([[160, 104, 25], [180, 132, 21], [182, 156, 18]]), c: S.b, k: 'skin', s: [4, -3] }, { d: blob([[172, 152], [186, 147], [197, 156], [194, 170], [178, 171]]), c: S.b, k: 'skin', flat: true },
  G('translate(130 40) scale(.660) rotate(2)', head({ skin: S.b, hair: 'short', tache: true }))], 1.5);
const palm = (c) => [{ d: tube([[2, 214, 46], [44, 206, 42], [80, 196, 40]]), c, k: 'skin', s: [2, -8] }, { d: blob([[70, 172], [104, 160], [150, 172], [196, 172], [206, 184], [196, 198], [150, 214], [96, 220], [70, 208]]), c, k: 'skin', s: [2, -9] }, { d: tube([[92, 176, 22], [118, 158, 20], [146, 156, 18], [160, 162, 15]]), c, k: 'skin', flat: true }, ...[0, 1, 2].map((i) => ({ d: tube([[158 - i * 4, 176 + i * 13, 17], [196 - i * 5, 172 + i * 13, 16], [230 - i * 12, 160 + i * 14, 14]]), c, k: 'skin', flat: true }))];
pictures.benefits = at(.25, [palm(S.a), box(-6, 176, 34, 84, TEAL, { flat: false, s: [3, -6] }), coin(148, 84, 58)], 1.6);
pictures.stop = at(.25, [{ d: tube([[132, 270, 74], [130, 220, 70], [128, 190, 70]]), c: S.a, k: 'skin', s: [8, -3] }, fingers(4, (i) => [[92 + i * 27, 160, 30], [86 + i * 29, 100 - [0, 14, 14, 0][i], 28], [82 + i * 31, 44 - [-14, 14, 14, -10][i], 24]], S.a), { d: tube([[166, 196, 34], [204, 168, 30], [226, 132, 26]]), c: S.a, k: 'skin', s: [2, -4] }, { d: blob([[78, 140], [130, 132], [186, 140], [190, 190], [170, 230], [92, 230], [74, 190]]), c: S.a, k: 'skin', s: [8, -4], ln: ['M98 176Q132 156 168 172', 'M104 206Q116 178 150 186'] }, box(84, 238, 92, 40, TEAL, { flat: false, s: [4, -5] })], 1.6);
pictures.votefinger = at(.25, [{ d: tube([[206, 262, 46], [206, 180, 44], [204, 120, 40], [204, 96, 36]]), c: S.a, k: 'skin', s: [6, -3], ln: ['M190 168Q204 174 218 168'] }, { d: blob([[191, 88], [204, 78], [217, 88], [216, 110], [204, 116], [192, 110]]), c: '#f0cfae', k: 'hard', flat: true }, raw('<path d="M205 88V132" stroke="#3b1d63" stroke-width="12" stroke-linecap="round"/>')], 1.6);
export const mini = { helmet: (x, y, s) => small(x, y, s, { skin: S.a, hair: 'helmet', tache: true, top: C.brick }), man: (x, y, s) => small(x, y, s, { skin: S.a, hair: 'short', tache: true, top: C.brick }), woman: (x, y, s) => small(x, y, s, { skin: S.b, sex: 'f', hair: 'bun', bindi: true, top: C.gold }) };

import { optimize } from 'svgo';
const tidy = (v, size, precision) => optimize(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${size} ${size}">${v}</svg>`, { multipass: true, floatPrecision: precision, plugins: [{ name: 'preset-default', params: { overrides: { mergePaths: false } } }] }).data.replace(/^<svg[^>]*>|<\/svg>$/g, '');
if (process.argv[2]) {
  const s = scenePeople();
  const all = { ...Object.fromEntries(Object.entries(pictures).map(([n, v]) => [n, tidy(v, 64, 2)])),
    'in-card': tidy(mini.helmet(17.5, 33, .066), 64, 2), 'in-photos': tidy(`<g transform="rotate(-8 24 32)">${mini.man(20, 28, .1)}</g>`, 64, 2), 'in-photos2': tidy(`<g transform="rotate(7 44 34)">${mini.man(44, 32, .1)}</g>`, 64, 2), 'in-aadhaar': tidy(mini.man(17, 28.5, .058), 64, 2), 'in-voter': tidy(mini.woman(15.5, 32, .058), 64, 2),
    'scene-back': tidy(s.back, 720, 1), 'scene-front': tidy(s.front, 720, 1) };
  fs.writeFileSync(process.argv[2], JSON.stringify(all, null, 0).replace(/","/g, '",\n"') + '\n');
}
export { pictures };
