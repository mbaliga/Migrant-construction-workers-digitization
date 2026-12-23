// Ankita's pictures: big flat shapes, few colours, grain. Tools and things, no people.
import fs from 'fs';
import { ink, reseed, specks } from './ink.mjs';
import { blob, tube, curve } from './geo.mjs';
export const M = '#ffb71b', B = '#c9432b', P = '#0b5563', S = '#3f9fa8', W = '#fff8ea', D = '#06343e', B2 = '#9c2f1c', M2 = '#e08e00', P2 = '#063c47', S2 = '#1f6f79';
const SH = { [M]: M2, [B]: B2, [P]: D, [S]: P, [W]: '#8fbcbd', [D]: '#021d24' };
let Z = 1.6, big = false;
export const s = (d, c, o = {}) => ({ d, c, ...o });
export const line = (d, w = 6, c = D) => `<path d="${d}" fill="none" stroke="${c}" stroke-width="${w}" stroke-linecap="round" stroke-linejoin="round"/>`;
export const G = (tr, ...k) => ({ tr, k });
export const draw = (n) => Array.isArray(n) ? n.map(draw).join('') : typeof n === 'string' ? n : n.tr ? `<g transform="${n.tr}">${draw(n.k)}</g>` : ink({ size: Z, light: n.c === W ? S : n.c === M ? '#fff3cf' : '#fff', a: n.c === W ? .4 : n.c === M ? .6 : .32, dark: n.sh === 0 ? null : [SH[n.c] || D, n.sh || .38, n.side || 'l'], tile: big && (n.c === W ? 'grain-w' : n.c === M ? 'grain-m' : 'grain'), ...n });
const box = (x, y, w, h, c, o) => s(`M${x} ${y}H${x + w}V${y + h}H${x}Z`, c, o);
const disc = (x, y, a, c, o = {}) => s(`M${x - a} ${y}a${a} ${a} 0 1 1 ${2 * a} 0a${a} ${a} 0 1 1 ${-2 * a} 0Z`, c, o);
const ground = (c, o = {}) => box(0, 0, 256, 256, c, { sh: 0, ...o });

/* Tools, each around its own middle */
export const spade = (blade = S, wood = B, grip = P) => [s('M-56-250H56V-222H34L14-176V-120H-14V-176L-34-222H-56Z M-18-222H18L0-184Z', grip, { sh: .3 }), box(-14, -150, 28, 160, wood), s('M-30-10H30V40H-30Z', grip), s('M-88 34H88V120Q86 186 0 236Q-86 186-88 120Z', blade, { sh: .5 }), line('M0 62V168', 8), line('M-66 56H-34M34 56H66', 8)];
export const trowel = (steel = W, wood = M) => [line('M70 0H104V-40H128', 16), s('M-128 0L74-84V84Z', steel, { sh: .4, side: 'b' }), line('M-66 0H36', 7), s('M120-62H250V-18H120Z', wood, { side: 'b' }), line('M146-60V-20', 7)];
export const brickAt = (x, y, w, h, c = B) => box(x, y, w, h, c, { sh: .3 });
export const tin = (body = W, band = P, paint = M) => [`<path d="M-84-92C-84-200 84-200 84-92" fill="none" stroke="${D}" stroke-width="9"/>`, box(-88, -92, 176, 220, body, { sh: .42 }), box(-88, 4, 176, 72, band), s('M-96-104H96V-66C96-34 66-34 66-60C66-74 44-74 44-58V-10C44 18 10 18 10-10V-46C10-62-12-62-12-46V-34C-12-10-44-10-44-34V-54C-44-70-62-70-62-58C-62-40-96-42-96-66Z', paint, { sh: .3 })];
export const brush = (wood = B, steel = W, hair = M) => [s('M-15-190Q0-214 15-190L26-40H-26Z', wood), box(-46, -44, 92, 58, steel, { side: 'l' }), line('M-34-24H34M-34-6H34', 6), s('M-46 14H46V92L30 118L16 100L0 128L-16 104L-32 120L-46 92Z', hair, { sh: .45, side: 'b' }), line('M-20 28V76M4 28V88M26 28V70', 6)];
/** The plain profile picture everybody knows from a phone. */
export const profile = (x, y, w, h, bg = W, fg = S) => { const u = w / 100, cx = x + w / 2, b = y + h, r = 21 * u; return [box(x, y, w, h, bg, { sh: 0 }), `<circle cx="${cx}" cy="${b - 66 * u}" r="${r.toFixed(1)}" fill="${fg}"/><path fill="${fg}" d="M${(cx - 38 * u).toFixed(1)} ${b}C${(cx - 38 * u).toFixed(1)} ${(b - 48 * u).toFixed(1)} ${(cx + 38 * u).toFixed(1)} ${(b - 48 * u).toFixed(1)} ${(cx + 38 * u).toFixed(1)} ${b}Z"/>`]; };
export const card = (c = P) => [box(-150, -96, 300, 192, c, { sh: .3 }), profile(-128, -68, 96, 124, W, B), ...[[-8, 134], [30, 134], [68, 84]].map(([y, w]) => box(-10, y - 58, w, 18, W, { grain: false }))];
export const tick = (x, y, r, c = M, l = D) => [disc(x, y, r, c), line(`M${x - r * .46} ${y + r * .04}l${r * .33} ${r * .34} ${r * .6}-${r * .74}`, r * .26, l)];
export const turban = (c = W, fan = M) => [
  s('M-52-92L-116-176L-84-190L-60-184L-38-198L-10-188L-22-88Z', fan, { sh: .4, side: 'b' }), line('M-48-100L-84-178M-40-100L-40-184M-34-100L-16-180', 6),
  s('M84 20C122 24 136 56 138 96L150 176H94L86 96Z', c, { sh: .5 }), line('M112 62L122 154', 7),
  s('M-134 34C-150-34-96-106-6-108C86-108 148-44 132 34C74 62-76 62-134 34Z', c, { sh: .3 }),
  line('M-128 6C-70-6-14-52 6-106M-134-24C-90-34-50-64-36-98M-104 42C-24 32 40-20 58-92', 7), line('M130 2C100 0 62-18 42-46M132 32C82 30 36 14 10-8M118-42C96-46 76-58 60-76', 7)];

const PICS = {
  labourer: [ground(M, { a: .5 }), G('translate(126 116) rotate(30) scale(.8)', spade()), s('M-10 266V214C30 178 70 200 120 208C170 214 210 196 266 206V266Z', B, { sh: .3, side: 'b' })],
  mason: [ground(S), brickAt(-30, 212, 118, 54), brickAt(96, 212, 118, 54), brickAt(222, 212, 60, 54), brickAt(-74, 150, 104, 54), brickAt(38, 150, 118, 54), G('translate(104 84) rotate(-12) scale(.8)', trowel())],
  painter: [ground(B), G('translate(92 158) scale(.98)', tin()), G('translate(212 150) rotate(12) scale(.98)', brush(S))],
  carpenter: [ground(M), box(-10, 196, 280, 70, B, { side: 'b' }), line('M22 224H120M150 238H230', 7), s('M-20 84L186 26V160L-20 160Z', W, { sh: .35, side: 'b' }), `<path fill="${W}" d="M-20 158${'l13 22 13-22'.repeat(8)}z"/>`, s('M170 14H270V180H170Z', P), box(202, 62, 70, 66, M, { sh: 0 })],
  electrician: [ground(P), s('M128 10C196 10 236 58 230 116C226 158 184 172 178 212H78C72 172 30 158 26 116C20 58 60 10 128 10Z', M, { sh: .34 }), s('M146 48L78 138H120L106 200L182 104H138Z', D, { grain: false }), box(82, 212, 92, 16, W, { sh: 0 }), box(82, 234, 92, 30, W, { sh: 0 })],
  plumber: [ground(B), box(-10, 82, 150, 76, S, { side: 'b' }), s('M130 82H150C212 82 232 112 232 178H156C156 162 150 158 130 158Z', S, { side: 'r' }), box(74, 40, 40, 50, P), box(28, 10, 132, 38, M, { side: 'b' }), box(0, 64, 26, 112, P), s('M194 186C210 208 216 216 216 226A22 20 0 0 1 172 226C172 216 178 208 194 186Z', W, { sh: .4 })],
  card: [ground(M, { a: .5 }), G('translate(142 122) rotate(-9)', card()), G('translate(0 0)', tick(204, 204, 46, S, W))],
  register: [ground(S), G('translate(130 148) rotate(-9) scale(.88)', card()), disc(204, 56, 46, M), line('M204 32V80M180 56H228', 14)],
  marriage: [ground(B), `<path d="M26 150C24 292 226 292 224 150" fill="none" stroke="${M}" stroke-width="42" stroke-dasharray="0 34" stroke-linecap="round"/><path d="M26 150C24 292 226 292 224 150" fill="none" stroke="${W}" stroke-width="13" stroke-dasharray="0 34" stroke-linecap="round"/>`, G('translate(122 142) scale(.84)', turban(W))],
};
export function scene() {
  Z = 1.3; big = true; reseed(11); const o = [], bw = 74, bh = 34, gap = 6, wall = {};
  const defs = `<defs>${specks('grain', '#fff', .34, 90, 420)}${specks('grain-w', S, .42, 90, 420)}${specks('grain-m', '#fff3cf', .65, 90, 420)}</defs>`;
  // a wall going up in steps
  const odd = { '1,5': S, '3,7': W, '4,8': P, '2,4': S, '5,8': S };
  for (let r = 0; r < 6; r++) for (let i = 0; i < 12; i++) { const x = i * (bw + gap) - (r % 2 ? 40 : 0), y = 402 - (r + 1) * (bh + gap); if (x > 236 + r * 56 && x < 730) (wall[odd[`${r},${i}`] || B] ||= []).push([x, y]); }
  for (const [c, l] of Object.entries(wall)) o.push(s(l.map(([x, y]) => `M${x} ${y}h${bw}v${bh}h-${bw}z`).join(''), c, { sh: 0 }), l.map(([x, y]) => `<path d="M${x} ${y + bh - 7}h${bw}v7h-${bw}z" fill="${SH[c]}"/>`).join(''));
  o.push(G('translate(112 246) rotate(-7) scale(.94)', spade()));
  o.push(G('translate(616 134) scale(.6)', turban(W, P)));
  o.push(G('translate(340 288) rotate(-8) scale(1.02)', card()), tick(470, 352, 40, S, W));
  o.push(G('translate(646 316) scale(.72)', tin(W, P, M)), G('translate(546 284) rotate(-13) scale(.84)', brush(S, W, M)));
  o.push(`<path fill="${D}" d="M0 402h720v40H0z"/>`);
  const r = defs + draw(o); big = false; return r;
}
export const samples = () => Object.fromEntries(Object.entries(PICS).map(([n, p], i) => { Z = 1.7; reseed(100 + i * 37); return [n, draw(p)]; }));
if (process.argv[1]?.endsWith('bold.mjs') && process.argv[2]) fs.writeFileSync(process.argv[2], JSON.stringify({ ...samples(), scene: scene() }));
