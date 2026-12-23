// Every picture on the site, as a block print of things: tools, clothes, papers. No people, so no hands or faces to get wrong.
// Run: node pictures.mjs <where to write pictures.json>
import fs from 'fs';
import { optimize } from 'svgo';
import { C, tube, blob } from './geo.mjs';
import { print } from './print.mjs';
const D = C.deep, P = C.peacock, M = C.gold, B = C.brick, W = '#ffffff', T = '#d8ebea', TEAL = '#2f8792', STEEL = '#9db7b9', WOOD = '#b9793f', WOOD2 = '#7a4a26', CREAM = '#f6ead2', SAND = '#dca867', GREEN = '#2c8a4b', KHAKI = '#c49a5c';

/* Drawing: a list of parts, groups with a transform, or ready-made svg */
const G = (tr, ...kids) => ({ tr, kids: kids.flat(9) });
const raw = (s) => ({ raw: s });
const draw = (n, o) => Array.isArray(n) ? n.map((x) => draw(x, o)).join('') : n.kids ? `<g transform="${n.tr}">${draw(n.kids, o)}</g>` : print([n], o);
const s = (d, c, o = {}) => ({ d, c, ...o });
const box = (x, y, w, h, c, o = {}) => s(`M${x} ${y}H${x + w}V${y + h}H${x}Z`, c, { flat: true, ...o });
const round = (x, y, w, h, r, c, o = {}) => s(`M${x + r} ${y}H${x + w - r}Q${x + w} ${y} ${x + w} ${y + r}V${y + h - r}Q${x + w} ${y + h} ${x + w - r} ${y + h}H${x + r}Q${x} ${y + h} ${x} ${y + h - r}V${y + r}Q${x} ${y} ${x + r} ${y}Z`, c, o);
const oval = (x, y, a, b, c, o = {}) => s(`M${x - a} ${y}a${a} ${b} 0 1 1 ${2 * a} 0a${a} ${b} 0 1 1 ${-2 * a} 0Z`, c, { flat: true, ...o });
const wire = (d, c, w, e = 10) => raw(`<path d="${d}" fill="none" stroke="${D}" stroke-width="${w + e}" stroke-linecap="round" stroke-linejoin="round"/><path d="${d}" fill="none" stroke="${c}" stroke-width="${w}" stroke-linecap="round" stroke-linejoin="round"/>`);
const ink = (d, c = D, w = 6) => raw(`<path d="${d}" fill="none" stroke="${c}" stroke-width="${w}" stroke-linecap="round" stroke-linejoin="round"/>`);
const bars = (x, y, ws, c = P, gap = 24, h = 10) => raw(ws.map((w, i) => `<path fill="${c}" d="M${x} ${y + i * gap}h${w}v${h}h-${w}z"/>`).join(''));
const checks = (x, y, w, h, n = 17, t = 1.3) => () => { const o = []; for (let i = x; i < x + w; i += n) o.push([[[i - t, y], [i + t, y], [i + t - 6, y + h], [i - t - 6, y + h]]]); for (let j = y; j < y + h; j += n) o.push([[[x - 20, j - t], [x + w, j - t - 10], [x + w, j + t - 10], [x - 20, j + t]]]); return o; };
const rupee = (x, y, k, c = D) => raw(`<path d="M-6-8H6.500M-6-3.500H6.500M-6-8h3.500a4.500 4.500 0 0 1 0 9H-6L2.500 9.500" transform="translate(${x} ${y}) scale(${k})" fill="none" stroke="${c}" stroke-width="2.600"/>`);
const coin = (x, y, r) => [oval(x, y, r, r, M, { flat: r < 24, s: [r * .16, -r * .1] }), rupee(x, y, +(r / 14).toFixed(2))];
const tick = (x, y, r, c = GREEN) => [oval(x, y, r, r, c), ink(`M${x - r * .45} ${y + r * .04}l${r * .32} ${r * .34} ${r * .6}-${r * .72}`, W, r * .26)];
const plus = (x, y, r, c = B) => s(`M${x - r * .33} ${y - r}h${r * .66}v${r * .67}h${r * .67}v${r * .66}h-${r * .67}v${r * .67}h-${r * .66}v-${r * .67}h-${r * .67}v-${r * .66}h${r * .67}z`, c, { flat: true });

/* Things */
const helmet = (c = M) => [s('M-80 0C-80-66-42-98 0-98C44-98 80-66 80 0Z', c, { s: [15, -7] }), s('M-15-99C-20-66-20-30-17 0H17C20-30 20-66 15-99C6-104-6-104-15-99Z', c, { flat: true }), s('M-94 4C-60-14 40-14 84-6C104-2 116 8 110 16C70 8-40 8-82 20C-98 20-102 10-94 4Z', c, { flat: true })];
const turban = (c = B, loose = true) => [...(loose ? [{ d: blob([[58, -24], [86, -14], [104, 34], [116, 84], [98, 98], [78, 88], [74, 44]]), c, s: [7, -4], ln: ['M88 14Q96 48 98 78'] }] : []), { d: tube([[-40, -84, 32], [0, -94, 40], [44, -82, 32]]), c, s: [3, -8] }, { d: tube([[-74, -44, 34], [-10, -76, 46], [70, -58, 38]]), c, s: [3, -9] }, { d: tube([[80, -38, 36], [10, -44, 46], [-84, -18, 38]]), c, s: [3, -9] }, { d: tube([[-86, 0, 34], [-6, -14, 44], [84, -12, 38]]), c, s: [3, -9] }, { d: tube([[82, 10, 28], [0, 18, 38], [-80, 16, 28]]), c, s: [3, -8] }];
const brick = (x, y, w = 92, h = 38, i = 0) => [box(x, y, w, h, i % 3 === 1 ? '#a93622' : B, { flat: false, s: [3, -5] }), box(x + w * .28, y + h * .32, w * .44, h * .34, '#8f2e1b')];
const shovel = () => [s('M-9-190H9V20H-9Z', WOOD, { s: [5, -2] }), s('M-34-226H34V-206H20L9-184H-9L-20-206H-34Z', WOOD2, { flat: true }), s('M-13-10H13V26H-13Z', STEEL, { flat: true }), s('M-46 18C-20 10 20 10 46 18L48 84Q40 128 0 148Q-40 128-48 84Z', STEEL, { s: [13, -6], ln: ['M0 24V96'] })];
const trowel = () => [s('M-66 0L58-52L58 52Z', STEEL, { s: [4, -11] }), wire('M54 0C84 0 74-34 100-34', STEEL, 9), s('M96-50H152Q164-50 164-34Q164-18 152-18H96Z', WOOD, { s: [2, -7] })];
const tin = (paint = M, c = W) => [ink('M-60-66C-70-150 70-150 60-66', D, 8), s('M-62-66V52C-62 76 62 76 62 52V-66Z', c, { s: [13, -4] }), s('M-62-26H62V22H-62Z', P, { flat: true }), oval(0, -66, 62, 18, paint), s('M-60-60C-50-44-34-46-30-30C-26-8-10-10-10-30C-6-46 10-44 14-28C18-14 30-16 32-34C36-50 54-46 60-60C40-46-40-46-60-60Z', paint, { flat: true })];
const brush = (paint = M) => [s('M-8-150Q0-162 8-150L14-52H-14Z', WOOD, { s: [6, -2] }), s('M-26-54H26V-14H-26Z', STEEL, { s: [7, -3] }), s('M-26-14H26C30 20 24 44 0 62C-22 46-30 20-26-14Z', paint, { s: [9, -4], ln: ['M-9-8V30', 'M8-8V34'] })];
const roller = (c = M) => [ink('M70-92H98V-46H0V-8', D, 11), s('M-14-14H14L18 86Q0 100-18 86Z', B, { s: [6, -3] }), round(-86, -122, 156, 60, 10, c, { s: [4, -10] })];
const saw = () => [s('M-120-10L74-58L94 12L-104 38Z', STEEL, { s: [3, -9] }), raw(`<path fill="${D}" d="M-104 38${Array.from({ length: 16 }, (_, i) => `l6 9 6.400-10.700`).join('')}z"/>`), s('M62-72L116-84C140-86 150-50 138-14L122 24L84 26Z', WOOD, { s: [6, -7] }), s('M92-52L114-56C124-54 122-30 112-10L98-8Z', W, { flat: true })];
const pan = () => [{ d: blob([[-84, 0], [-60, -46], [-16, -52], [14, -78], [60, -50], [86, 0]]), c: SAND, s: [6, -9] }, s('M-106-6H106L74 62H-74Z', STEEL, { s: [10, -7] }), round(-114, -16, 228, 22, 10, P, { flat: true })];
const heap = (w, h, c = SAND) => ({ d: `M${-w} 0C${-w * .7}-${h * .3} ${-w * .5}-${h * .9} ${-w * .1}-${h}C${w * .3}-${h * 1.02} ${w * .6}-${h * .4} ${w} 0Z`, c, s: [12, -10] });
const phone = (w = 96, h = 172, screen = T) => [round(-w / 2, -h / 2, w, h, 13, D, { flat: true }), box(-w / 2 + 9, -h / 2 + 15, w - 18, h - 40, screen, { flat: false, s: [6, -4] }), raw(`<circle cx="0" cy="${h / 2 - 12}" r="5" fill="#fff"/>`)];
const bangle = (x, y, a, b, c) => [raw(`<ellipse cx="${x}" cy="${y}" rx="${a}" ry="${b}" fill="none" stroke="${D}" stroke-width="22"/><ellipse cx="${x}" cy="${y}" rx="${a}" ry="${b}" fill="none" stroke="${c}" stroke-width="12"/>`)];
const sandal = (c, st) => [s('M-22-62C-8-76 18-72 26-52C34-28 22-6 20 18C20 44 16 66-2 66C-20 66-22 44-22 20C-22-4-34-40-22-62Z', c, { s: [6, -4] }), wire('M4-50C2-38 0-34 0-30C-8-14-16-6-24 6M0-30C10-18 16-8 21 4', st, 8, 7)];
const pair = (c, st) => [G('translate(-32 0) rotate(-6)', sandal(c, st)), G('translate(32 0) scale(-1 1) rotate(-6)', sandal(c, st))];
const garland = (d) => raw(`<path d="${d}" fill="none" stroke="${D}" stroke-width="42" stroke-linecap="round"/><path d="${d}" fill="none" stroke="${M}" stroke-width="32" stroke-linecap="round"/><path d="${d}" fill="none" stroke="${B}" stroke-width="13" stroke-dasharray="1 25" stroke-linecap="round"/><path d="${d}" fill="none" stroke="${D}" stroke-width="30" stroke-dasharray="2.200 22.800" stroke-dashoffset="12"/>`);
const house = (c = W) => [box(-66, -10, 132, 92, c, { flat: false, s: [12, -4] }), s('M-90-8L0-88L90-8Z', B, { s: [7, -9] }), box(-20, 18, 40, 64, P)];
const envelope = () => [box(-90, -40, 180, 110, CREAM, { flat: false, s: [9, -7] }), ink('M-90-40L0 28L90-40', D, 6)];
const satchel = () => [round(-88, -40, 176, 130, 16, P, { s: [12, -8] }), s('M-88-40H88V-4C70 34-70 34-88-4Z', TEAL, { s: [5, -8] }), box(-13, 8, 26, 34, M)];
const clipboard = () => [round(-58, -80, 116, 160, 8, WOOD, { s: [8, -4] }), box(-46, -62, 92, 130, W), box(-24, -92, 48, 24, STEEL)];
const pen = (c = M) => [s('M-11-90H11V44H-11Z', c, { s: [6, -2] }), s('M-11 44H11L0 72Z', CREAM, { flat: true }), box(-11, -90, 22, 18, B)];
const handset = (c = P, o = {}) => s('M-34-34C-26-40-18-38-14-30L-8-16C-6-10-8-6-13-2C-8 9 1 18 12 23C16 18 20 16 26 19L40 26C47 30 47 36 43 42C36 52 22 52 8 45C-16 34-34 12-40-12C-42-22-41-29-34-34Z', c, { s: [4, -2], ...o });
const card = (x, y, w, h, c = P) => round(x, y, w, h, 12, c, { s: [8, -7] });
/** The photo on a card: a shirt and a helmet or turban, with nobody in them. */
const photo = (x, y, w, h, hat = 'helmet', bg = T, shirt = B) => { const k = w / 100; return [box(x, y, w, h, bg), G(`translate(${x + w / 2} ${y + h}) scale(${k.toFixed(3)})`, s('M-46-2C-44-34-30-42-14-46L0-28L14-46C30-42 44-34 46-2Z', shirt, { flat: true, kw: 4 }), G('translate(-2 -58) scale(.440)', hat === 'helmet' ? helmet().map((z) => ({ ...z, flat: true, kw: 8 })) : hat === 'turban' ? turban(M, false).map((z) => ({ ...z, flat: true, kw: 7 })) : hat))]; };
const veil = [s('M-70 40C-84-50-50-100 0-100C50-100 84-50 70 40L40 40C50-20 40-56 0-56C-40-56-50-20-40 40Z', M, { flat: true, kw: 8 })];
const thumb = (x, y, k, c) => raw(`<g transform="translate(${x} ${y}) scale(${k})"><ellipse rx="10" ry="13" fill="${c}" stroke="${D}" stroke-width="1.200"/><path d="M-6 9C-7-3-5-8 0-8S7-3 6 9M-2.800 10C-3.500 1-3-4 0-4S3.500 1 2.800 10M0 0v10" fill="none" stroke="#fff" stroke-width="1.600"/></g>`);
const paper = (x, y, w, h, c = W) => [s(`M${x} ${y}h${w - 34}l34 34v${h - 34}h-${w}z`, c, { s: [7, -5] }), s(`M${x + w - 34} ${y}l34 34h-34z`, STEEL, { flat: true })];

const PICS = {
  // stand-ins for people
  worker: [{ d: blob([[24, 176], [44, 158], [128, 152], [212, 158], [232, 178], [226, 222], [204, 238], [128, 240], [50, 238], [28, 220]]), c: B, pat: checks(10, 130, 260, 130, 19, 1.8), patc: CREAM, s: [6, -10] }, ink('M34 196C90 210 170 210 226 194', D, 5), G('translate(122 154) scale(1.080)', helmet())],
  field: [wire('M46 150C20 30 120 0 176 16C214 30 214 90 206 150', WOOD, 12), G('translate(96 96) rotate(-9) scale(.920)', clipboard(), bars(-32, -44, [62, 62, 40], P, 22, 9)), G('translate(176 92) rotate(12) scale(.900)', pen()), G('translate(126 154)', satchel())],
  help: [s('M34 22H190Q214 22 214 46V136Q214 160 190 160H110L66 204V160H34Q10 160 10 136V46Q10 22 34 22Z', M, { s: [9, -8] }), G('translate(110 84) scale(1.380)', handset(P, { kw: 2.2 })), s('M150 152H226Q244 152 244 170V212Q244 230 226 230H222V250L196 230H150Q132 230 132 212V170Q132 152 150 152Z', T, { s: [5, -5] }), raw([162, 188, 214].map((x) => `<circle cx="${x}" cy="191" r="8" fill="${P}"/>`).join(''))],
  woman: [G('translate(84 118) rotate(-8)', phone(112, 200, M), G('translate(-2 -12) scale(.900)', handset(P, { kw: 3 }))), bangle(182, 214, 56, 24, B), bangle(182, 192, 56, 24, M), bangle(182, 170, 56, 24, TEAL)],
  family: [G('translate(72 92) scale(.980)', pair(WOOD, P)), G('translate(190 104) scale(.840)', pair(B, M)), G('translate(130 210) scale(.560)', pair(M, B))],
  nominee: [G('translate(160 156) scale(1)', house()), coin(54, 62, 46), wire('M112 38C146 26 164 36 164 58', M, 9, 9), s('M142 50H186L164 80Z', M, { flat: true })],
  marriage: [garland('M56 122C50 214 98 234 128 234C158 234 206 214 200 122'), G('translate(128 118) scale(.980)', turban(B)), G('translate(128 34) scale(.800)', s('M-6 6C-26-20-10-28 0-30C10-28 26-20 6 6Z', M, { flat: true })), oval(128, 74, 13, 13, M)],
  birth: [ink('M36 236L62 40M220 236L194 40', D, 24), ink('M36 236L62 40M220 236L194 40', WOOD, 13), wire('M46 42H210', WOOD, 14), ink('M84 50L58 134M172 50L198 134', D, 7), s('M48 128H208C208 186 176 206 128 206C80 206 48 186 48 128Z', B, { s: [10, -8] }), { d: blob([[44, 130], [70, 108], [104, 118], [132, 104], [166, 116], [196, 108], [212, 130], [180, 146], [128, 142], [76, 148]]), c: CREAM, s: [4, -6] }, G('translate(128 76)', ink('M0-30V-8', D, 5), s('M0-10L6 2L19 3L9 12L12 25L0 18L-12 25L-9 12L-19 3L-6 2Z', M, { flat: true }))],
  pension: [wire('M196 236V74C196 26 132 26 132 74', WOOD, 17), raw(`<circle cx="52" cy="190" r="32" fill="${T}" stroke="${D}" stroke-width="12"/><circle cx="136" cy="190" r="32" fill="${T}" stroke="${D}" stroke-width="12"/>`), ink('M84 186Q94 176 104 186M20 184L10 156', D, 10), coin(66, 80, 48)],
  police: [ink('M40 232L222 190', D, 24), ink('M40 232L222 190', WOOD, 14), s('M20 88C40 34 100 18 136 22C190 26 236 56 234 92C230 116 206 122 200 124H56C34 118 20 106 20 88Z', KHAKI, { s: [8, -9] }), s('M52 116H204V152H52Z', B, { s: [6, -5] }), s('M46 150C90 140 168 140 212 150C218 174 190 186 128 186C68 186 38 174 46 150Z', D, { flat: true }), s('M128 46L137 66L159 68L142 82L148 104L128 92L108 104L114 82L97 68L119 66Z', M, { flat: true })],
  hospital: [ink('M210 176V22M210 28H178V44', D, 9), round(162, 42, 34, 52, 8, T, { s: [4, -3] }), ink('M179 94C179 128 160 126 150 140', B, 5), box(14, 88, 18, 146, D), box(226, 128, 18, 106, D), { d: blob([[32, 140], [44, 118], [92, 116], [106, 138], [96, 156], [36, 156]]), c: W, s: [5, -5] }, s('M96 158C94 132 110 124 140 128C180 120 214 128 230 140V160Z', M, { s: [6, -7] }), box(18, 154, 220, 32, TEAL, { flat: false, s: [2, -6] }), G('translate(78 56)', oval(0, 0, 42, 42, W), plus(0, 0, 28))],
  disability: [0, 1].map((i) => G(i ? 'translate(168 0) rotate(9 0 128)' : 'translate(88 0) rotate(-9 0 128)', ink('M-24 42L-8 176V232M24 42L8 176V232', D, 20), ink('M-24 42L-8 176V232M24 42L8 176V232', i ? WOOD : WOOD, 9), wire('M-19 106H19', M, 12), round(-38, 18, 76, 30, 14, i ? B : B, { s: [4, -6] }), round(-17, 224, 34, 20, 7, D, { flat: true }))),
  benefits: [G('translate(140 0)', coin(64, 206, 38)), { d: blob([[66, 96], [104, 84], [146, 86], [174, 100], [216, 164], [212, 222], [168, 240], [80, 240], [28, 226], [22, 168]]), c: B, s: [14, -9], ln: ['M92 108Q74 130 62 158', 'M148 108Q164 128 176 150'] }, { d: blob([[62, 40], [90, 22], [118, 34], [146, 20], [178, 40], [166, 66], [148, 90], [92, 90], [74, 66]]), c: B, s: [7, -7], ln: ['M100 44L106 80', 'M138 42L132 80'] }, wire('M84 92Q120 104 156 92', M, 13), oval(116, 172, 40, 40, CREAM), rupee(116, 172, 2.9, D), G('translate(0 0)', coin(206, 214, 34))],
  stop: [ink('M56 126L40 238M200 126L216 238', D, 22), ink('M56 126L40 238M200 126L216 238', WOOD, 11), s('M12 66H244V142H12Z', W, { flat: true }), raw([20, 82, 144, 206].map((x) => `<path d="M${x + 14} 69h${x === 206 ? 21 : 30}${x === 206 ? 'v16l-24 54' : 'l-30 70'}h-${x === 206 ? 27 : x === 20 ? 19 : 30}${x === 20 ? 'v-20' : ''}z" fill="${B}"/>`).join('')), ink('M12 66H244V142H12Z', D, 6), box(20, 176, 216, 22, M), oval(56, 44, 20, 20, M), oval(200, 44, 20, 20, M)],
  // what do you need
  register: [card(8, 74, 204, 136), photo(26, 98, 62, 84), bars(106, 108, [82, 82, 52], W, 26, 11), oval(208, 70, 42, 42, M), ink('M208 48V92M186 70H230', D, 13)],
  renew: [round(22, 40, 180, 184, 14, W, { s: [10, -7] }), s('M36 40H188Q202 40 202 54V90H22V54Q22 40 36 40Z', B, { s: [5, -8] }), round(54, 20, 20, 46, 8, STEEL, { flat: true }), round(150, 20, 20, 46, 8, STEEL, { flat: true }), ink('M66 152L96 182L152 118', P, 17), oval(200, 196, 48, 48, M, { flat: false, s: [6, -5] }), ink('M222 182A25 25 0 1 0 224 206', D, 11), s('M232 166V196H204Z', D, { flat: true, kw: .5 })],
  accident: [s('M10 72H152V200H10Z', W, { s: [9, -8] }), s('M152 102H196L244 152V200H152Z', P, { s: [7, -6] }), s('M168 116H192L220 148H168Z', T, { flat: true }), box(10, 176, 234, 18, B), G('translate(80 122)', plus(0, 0, 32)), round(118, 48, 36, 26, 8, M, { flat: true }), ...[62, 192].map((x) => [oval(x, 204, 28, 28, D), oval(x, 204, 11, 11, STEEL)])],
  // trades: the tools
  mason: [brick(10, 186, 92, 42, 0), brick(108, 186, 92, 42, 1), brick(58, 138, 92, 42, 2), { d: blob([[62, 138], [70, 122], [104, 114], [138, 120], [148, 138], [104, 142]]), c: '#cfd8d6', s: [4, -4] }, G('translate(74 84) rotate(-10) scale(.860)', trowel()), G('translate(224 228)', s('M-20-96H20V0H-20Z', '#a93622', { s: [6, -3] }))],
  carpenter: [box(8, 196, 240, 34, WOOD, { flat: false, s: [3, -6], ln: ['M40 212H120', 'M150 218H220'] }), G('translate(118 116) scale(.960)', saw())],
  painter: [G('translate(92 172) scale(1)', tin(M)), G('translate(200 156) rotate(14) scale(.960)', brush(B))],
  electrician: [G('translate(100 0)', s('M0 16C54 16 86 56 80 104C76 136 46 148 42 184H-42C-46 148-76 136-80 104C-86 56-54 16 0 16Z', M, { s: [12, -7] }), s('M10 54L-34 118H-6L-14 160L36 94H8Z', D, { flat: true }), round(-38, 184, 76, 20, 6, STEEL, { s: [4, -3] }), round(-38, 206, 76, 20, 6, STEEL, { s: [4, -3] }), box(-18, 228, 36, 12, D)), G('translate(216 152) rotate(12)', s('M-15-10H15L18 72Q0 88-18 72Z', B, { s: [6, -3] }), s('M-6-86H6V-10H-6Z', STEEL, { flat: true }))],
  plumber: [s('M20 94H126C186 94 214 122 214 176H160C160 156 154 148 134 148H20Z', STEEL, { s: [6, -11] }), box(8, 80, 28, 82, P, { flat: false, s: [5, -4] }), box(82, 52, 26, 44, P, { flat: false, s: [5, -4] }), round(44, 24, 102, 30, 14, B, { s: [4, -7] }), box(152, 172, 70, 20, P), s('M187 202C202 222 206 230 206 236A19 16 0 0 1 168 236C168 230 172 222 187 202Z', TEAL, { flat: true })],
  labourer: [G('translate(200 146) rotate(10) scale(.580)', shovel()), G('translate(94 186) scale(.780)', pan())],
  place: [s('M128 14C176 14 210 48 210 94C210 152 128 244 128 244S46 152 46 94C46 48 80 14 128 14Z', B, { s: [12, -7] }), oval(128, 92, 54, 54, W), box(94, 82, 30, 48, P), box(128, 58, 34, 72, P), raw([[102, 92], [102, 110], [138, 70], [138, 88], [138, 106]].map(([x, y]) => `<path fill="${M}" d="M${x} ${y}h14v10h-14z"/>`).join(''))],
  // papers
  photos: [G('translate(82 130) rotate(-9)', box(-62, -82, 124, 164, W), photo(-48, -68, 96, 128, veil, T, P)), G('translate(174 138) rotate(8)', box(-62, -82, 124, 164, W, { flat: false, s: [6, -5] }), photo(-48, -68, 96, 128, 'helmet', T, B))],
  aadhaar: [round(12, 54, 232, 150, 12, W, { s: [8, -6] }), box(12, 66, 232, 16, M), photo(30, 96, 56, 68, 'turban', T, P), bars(106, 100, [112, 80, 98], P, 22, 9), raw([30, 104, 178].map((x) => `<path fill="${D}" d="M${x} 180h50v11h-50z"/>`).join(''))],
  ration: [round(42, 18, 176, 220, 12, B, { s: [10, -7] }), box(42, 30, 26, 196, '#8f2e1b'), wire('M142 206V92', M, 7, 0), ...[90, 122, 154].map((y) => raw(`<path fill="${M}" stroke="${D}" stroke-width="4" d="M142 ${y + 26}c-34-4-36-28-36-28 24-4 36 8 36 28zM142 ${y + 26}c34-4 36-28 36-28-24-4-36 8-36 28z"/>`)), s('M142 50C154 66 154 80 142 92C130 80 130 66 142 50Z', M, { flat: true })],
  voter: [G('translate(140 74) rotate(-7)', round(-86, -52, 172, 116, 10, T, { s: [6, -5] }), photo(-72, -36, 52, 72, veil, W, B), bars(-6, -26, [70, 70, 42], P, 24, 10)), s('M34 146H222V240H34Z', P, { s: [9, -6] }), s('M20 124H236V152H20Z', TEAL, { s: [4, -6] }), box(74, 132, 108, 11, D), G('translate(128 198)', oval(0, 0, 25, 25, W), ink('M-11 1L-3 9L12-8', B, 8))],
  bank: [s('M14 60L122 44V226L14 208Z', P, { s: [6, -5] }), s('M242 60L134 44V226L242 208Z', P, { s: [6, -5] }), s('M30 74L122 62V204L30 192Z', W, { flat: true }), s('M226 74L134 62V204L226 192Z', W, { flat: true }), raw([90, 114, 138, 162].map((y, i) => `<path fill="${P}" d="M44 ${y}l${i === 3 ? 34 : 60}-${i === 3 ? 4 : 7}v10l-${i === 3 ? 34 : 60} ${i === 3 ? 4 : 7}z"/>`).join('')), coin(184, 134, 38)],
  // steps
  form: [G('translate(94 138) scale(1.320)', clipboard(), bars(-32, -42, [64, 64, 38, 64], P, 25, 9)), G('translate(208 128) rotate(20) scale(1.080)', pen())],
  agree: [paper(22, 18, 152, 210), bars(46, 56, [66, 102, 102], P, 28, 10), bars(46, 170, [70], D, 1, 7), thumb(184, 178, 4.4, B)],
  board: [s('M16 92L128 24L240 92V112H16Z', P, { s: [8, -10] }), oval(128, 76, 13, 13, M), ...[36, 86, 142, 192].map((x) => box(x, 118, 28, 82, W, { flat: false, s: [7, -2] })), box(24, 200, 208, 18, P), box(12, 218, 232, 20, P)],
  card: [card(10, 52, 214, 148), photo(30, 80, 66, 90), bars(114, 90, [86, 86, 56], W, 28, 12), tick(206, 192, 44)],
  calendar: [round(26, 40, 204, 196, 14, W, { s: [11, -7] }), s('M40 40H216Q230 40 230 54V92H26V54Q26 40 40 40Z', B, { s: [5, -8] }), round(66, 20, 20, 46, 8, STEEL, { flat: true }), round(170, 20, 20, 46, 8, STEEL, { flat: true }), raw([0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11].map((i) => `<path fill="${i === 6 ? M : i < 6 ? P : '#b9d2d1'}" d="M${54 + (i % 4) * 40} ${112 + (i / 4 | 0) * 38}h26v24h-26z"/>`).join('')), oval(147, 162, 25, 22, W, { flat: true }), box(134, 150, 26, 24, M)],
  pay: [G('rotate(-4 120 130)', round(10, 70, 204, 118, 6, '#4f9e68', { s: [6, -8] }), oval(112, 129, 36, 36, W), rupee(112, 129, 2.6, D), raw(`<path fill="#fff" d="M28 86h22v11h-22zM174 160h22v11h-22z"/>`)), coin(202, 186, 44)],
  receipt: [s('M38 18H190V232L171 216L152 232L133 216L114 232L95 216L76 232L57 216L38 232Z', W, { s: [8, -5] }), rupee(114, 66, 3.4, B), bars(66, 112, [96, 96, 60], P, 28, 11), tick(196, 178, 42)],
  late: [box(112, 8, 32, 30, STEEL), oval(128, 138, 100, 100, P, { flat: false, s: [9, -8] }), oval(128, 138, 74, 74, W), ink('M128 138V84', D, 12), ink('M128 138L166 162', B, 12), oval(128, 138, 8, 8, D), raw([[128, 74], [192, 138], [128, 202], [64, 138]].map(([x, y]) => `<circle cx="${x}" cy="${y}" r="6" fill="${D}"/>`).join(''))],
  // benefits
  aids: [ink('M52 30H82L104 150H190L212 214H236', D, 22), ink('M52 30H82L104 150H190L212 214H236', STEEL, 11), s('M90 62L112 58L126 128H190V152H106Z', B, { s: [4, -6] }), oval(114, 178, 58, 58, D), oval(114, 178, 44, 44, W), ink('M114 138V218M74 178H154M86 150L142 206M142 150L86 206', STEEL, 5), oval(114, 178, 11, 11, M), oval(204, 224, 18, 18, D), oval(204, 224, 6, 6, STEEL)],
  death: [s('M128 22C158 66 168 88 168 112A40 40 0 0 1 88 112C88 88 98 66 128 22Z', M, { s: [9, -5] }), s('M128 80C141 98 146 108 146 118A18 18 0 0 1 110 118C110 108 115 98 128 80Z', B, { flat: true, kw: 1.5 }), ink('M128 134V160', D, 9), s('M18 154C60 166 196 166 238 154C232 206 188 228 128 228C68 228 24 206 18 154Z', '#c86a3a', { s: [9, -11] }), s('M40 158C80 146 176 146 216 158C176 170 80 170 40 158Z', M, { flat: true })],
  funeral: [garland('M50 60C40 190 100 226 128 226C156 226 216 190 206 60'), raw([[50, 52], [206, 52]].map(([x, y]) => `<g transform="translate(${x} ${y})">${[0, 1, 2, 3, 4, 5].map((k) => `<circle cx="${(18 * Math.cos(k * 1.047)).toFixed(1)}" cy="${(18 * Math.sin(k * 1.047)).toFixed(1)}" r="14" fill="${W}" stroke="${D}" stroke-width="4.500"/>`).join('')}<circle r="12" fill="${M}" stroke="${D}" stroke-width="4"/></g>`).join('')), G('translate(128 100) scale(.620)', s('M-46 60H46L30 96H-30Z', B, { s: [6, -5] }), ink('M-20 60L-30-60M0 60V-74M20 60L30-60', WOOD, 8), ink('M-30-70C-46-90-20-100-32-124M0-84C-14-104 14-114 0-138M30-70C16-90 44-100 32-124', TEAL, 8))],
  training: [s('M16 128C54 112 96 116 128 136C160 116 202 112 240 128V228C202 214 160 216 128 236C96 216 54 214 16 228Z', P, { s: [5, -7] }), s('M30 138C64 126 98 130 122 148V218C96 204 62 202 30 210ZM226 138C192 126 158 130 134 148V218C160 204 194 202 226 210Z', W, { flat: true }), bars(48, 156, [50, 50, 30], T, 18, 7), bars(158, 156, [50, 50, 30], T, 18, 7), G('translate(126 104) scale(.820)', helmet())],
  // accident
  clinic: [box(30, 78, 196, 146, W, { flat: false, s: [10, -6] }), box(14, 222, 228, 18, P), box(22, 66, 212, 18, P), oval(128, 58, 48, 48, W), G('translate(128 58)', plus(0, 0, 32)), box(106, 158, 44, 64, P), ...[50, 176].flatMap((x) => [box(x, 118, 32, 28, T), box(x, 166, 32, 28, T)])],
  papers: [G('translate(-6 18)', paper(20, 14, 124, 168, T)), paper(40, 14, 130, 172), bars(62, 60, [72, 84, 84, 50], P, 26, 10), G('translate(196 168) rotate(6)', phone(86, 146), box(-24, -38, 48, 58, W), bars(-15, -26, [30, 30, 18], P, 15, 6))],
  // help
  cheat: [G('translate(128 128)', phone(140, 236, M), s('M0-76L58 30H-58Z', B, { s: [6, -5] }), ink('M0-38V-4', W, 13), ink('M0 14V15', W, 14))],
  web: [oval(128, 128, 104, 104, TEAL, { flat: false, s: [12, -9] }), ink('M128 24C72 80 72 176 128 232C184 176 184 80 128 24M30 94H226M30 162H226', W, 8)],
  complaint: [s('M22 30H234V176H122L70 230V176H22Z', P, { s: [9, -8] }), s('M112 56H144L138 116H118Z', M, { flat: true }), oval(128, 142, 14, 14, M)],
  phonecall: [G('translate(102 140) scale(2.050)', handset(P, { kw: 1.5 })), wire('M156 34C196 40 218 64 224 102', M, 13), wire('M150 74C172 78 182 90 186 110', M, 13)],
  // staying safe, sign-in, joining, details
  secret: [ink('M78 112V76A50 50 0 0 1 178 76V112', D, 34), ink('M78 112V76A50 50 0 0 1 178 76V112', STEEL, 20), round(38, 108, 180, 128, 16, P, { s: [11, -8] }), raw([74, 110, 146, 182].map((x) => `<circle cx="${x}" cy="172" r="12" fill="${M}"/>`).join(''))],
  desk: [round(20, 32, 216, 144, 10, D, { flat: true }), box(36, 48, 184, 108, T, { flat: false, s: [6, -6] }), box(58, 108, 24, 40, P), box(94, 80, 24, 68, B), box(130, 94, 24, 54, M), box(166, 66, 24, 82, P), box(112, 176, 32, 30, STEEL), round(66, 206, 124, 24, 8, P, { flat: true })],
  getapp: [G('translate(128 128)', phone(144, 236)), ink('M128 54V146M90 112L128 150L166 112', D, 32), ink('M128 54V146M90 112L128 150L166 112', B, 20)],
  sms: [G('translate(88 130)', phone(122, 220)), s('M98 52H226Q242 52 242 68V136Q242 152 226 152H146L112 186V152H98Q82 152 82 136V68Q82 52 98 52Z', M, { s: [7, -7] }), bars(108, 80, [106, 70], D, 28, 11)],
  code: [G('translate(128 128)', phone(152, 236)), ...[0, 1, 2, 3, 4, 5].map((i) => [box(74 + (i % 3) * 38, 62 + (i > 2 ? 60 : 0), 30, 44, W), oval(89 + (i % 3) * 38, 84 + (i > 2 ? 60 : 0), 6, 6, B, { kw: 1 })])],
  finger: [thumb(128, 128, 8.4, P)],
  nosale: [coin(128, 128, 74), raw(`<circle cx="128" cy="128" r="100" fill="none" stroke="${D}" stroke-width="34"/><path d="M58 58L198 198" stroke="${D}" stroke-width="34"/><circle cx="128" cy="128" r="100" fill="none" stroke="${B}" stroke-width="22"/><path d="M58 58L198 198" stroke="${B}" stroke-width="22"/>`)],
  bin: [round(102, 14, 52, 34, 8, STEEL, { flat: true }), s('M50 80H206L188 238H68Z', P, { s: [11, -4] }), round(30, 42, 196, 38, 8, TEAL, { s: [5, -7] }), ink('M100 108L106 208M156 108L150 208', W, 11)],
  eye: [G('translate(154 154) rotate(-45)', s('M-15 20H15V92Q0 106-15 92Z', WOOD, { s: [6, -3] })), oval(108, 108, 84, 84, D), oval(108, 108, 66, 66, W), bars(70, 76, [76, 76, 46], P, 26, 11), ink('M60 92A54 54 0 0 1 84 64', TEAL, 7)],
  list: [round(40, 18, 176, 220, 12, W, { s: [10, -7] }), ...[72, 128, 184].map((y) => [oval(80, y, 16, 16, M), bars(112, y - 7, [74], P, 1, 14)])],
};

/** The big picture on the home page: a site in the morning, with everybody's tools put down. The ground is at 498. */
const scene = () => {
  const k = 1, d = (...n) => draw(n.flat(9), { k });
  return {
    back: d(
      // the stepladder, like the mark, with a helmet on its top step
      ink('M646 250L690 498', D, 16), ink('M646 250L690 498', WOOD2, 9), wire('M586 498L628 250', M, 10, 6), wire('M668 498L650 250', M, 10, 6), ...[300, 350, 400, 450].map((y, i) => wire(`M${618 - i * 8.4} ${y}H${655 + i * 3.6}`, M, 7, 6)), box(604, 236, 66, 16, B, { flat: false, s: [2, -4] }), G('translate(634 234) scale(.620)', helmet(W))),
    front: d(
      G('translate(66 498) scale(1)', heap(112, 104)), G('translate(98 362) rotate(-13) scale(.940)', shovel()), G('translate(66 498)', heap(106, 52)),
      // bricks, with a turban resting on them
      ...[0, 1, 2].flatMap((r) => (r % 2 ? [0, 1] : [0, 1, 2]).map((i) => brick(172 + i * 66 + (r % 2 ? 33 : 0), 498 - 32 - r * 32, 64, 30, r + i))), brick(205, 370, 64, 30, 0), brick(271, 370, 64, 30, 1),
      G('translate(262 354) scale(-.760 .760)', turban(CREAM)),
      // the card
      G('translate(438 412) rotate(-7) scale(.960)', card(-112, -78, 224, 156), photo(-94, -50, 74, 100), bars(0, -40, [92, 92, 58], W, 30, 13), tick(88, 60, 32)),
      G('translate(656 436) scale(.900)', tin(M)), G('translate(594 438) rotate(13) scale(.900)', brush(M))),
  };
};
const tidy = (v, size, precision) => optimize(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${size} ${size}">${v}</svg>`, { multipass: true, floatPrecision: precision, plugins: [{ name: 'preset-default', params: { overrides: { mergePaths: false } } }] }).data.replace(/^<svg[^>]*>|<\/svg>$/g, '');
export const all = () => { const sc = scene(); return { ...Object.fromEntries(Object.entries(PICS).map(([n, p]) => [n, tidy(draw(G('scale(.25)', p), { k: 1.6 }), 64, 2)])), 'scene-back': tidy(sc.back, 720, 1), 'scene-front': tidy(sc.front, 720, 1) }; };
if (process.argv[1]?.endsWith('pictures.mjs') && process.argv[2]) fs.writeFileSync(process.argv[2], JSON.stringify(all()).replace(/","/g, '",\n"') + '\n');
export { PICS, G, raw, draw, s, box, round, oval, wire, ink, bars, coin, tick, plus, rupee, helmet, turban, brick, shovel, trowel, tin, brush, roller, saw, pan, heap, phone, pair, garland, house, clipboard, pen, card, photo, veil, thumb, paper, satchel, checks, optimize, fs, D, P, M, B, W, T, TEAL, STEEL, WOOD, WOOD2, CREAM, SAND, GREEN, KHAKI, blob, tube };
