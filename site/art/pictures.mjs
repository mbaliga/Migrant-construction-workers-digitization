// Every picture on the site. Big solid things, lit from the top left, on flat coloured grounds. Tools and things, no people.
// Run: node pictures.mjs <where to write pictures.json>
import fs from 'fs';
import { reseed, specks } from './ink.mjs';
import { at, points } from './solid.mjs';
import { set, put, col, GROUND, rect, disc, line, spade, trowel, tin, brush, profile, bars, card, turban, helmet, brick, plus, badge } from './kit.mjs';

const flat = (d, c) => `<path fill="${col(c)}" d="${d}"/>`;
const wire = (d, w, c) => `<path fill="none" stroke="${col(c)}" stroke-width="${w}" stroke-linecap="round" stroke-linejoin="round" d="${d}"/>`;
const thin = { deep: [6, 7], drop: [14, 16] }, bare = { deep: [6, 7], drop: null }, none = { deep: null, drop: null };
/** A bent bar with square ends, as an outline: so that it can stand up like everything else. */
const ring = (x, y, r, w) => `M${x - r} ${y}A${r} ${r} 0 1 1 ${x + r} ${y}A${r} ${r} 0 1 1 ${x - r} ${y}ZM${x - r + w} ${y}A${r - w} ${r - w} 0 1 0 ${x + r - w} ${y}A${r - w} ${r - w} 0 1 0 ${x - r + w} ${y}Z`;
const arch = (x, y, r, w, leg) => `M${x - r} ${y + leg}V${y}A${r} ${r} 0 0 1 ${x + r} ${y}V${y + leg}H${x + r - w}V${y}A${r - w} ${r - w} 0 0 0 ${x - r + w} ${y}V${y + leg}Z`;
const bar = (x1, y1, x2, y2, w) => { const l = Math.hypot(x2 - x1, y2 - y1), a = (y2 - y1) / l * w / 2, b = (x2 - x1) / l * w / 2, f = (v) => +v.toFixed(1); return `M${f(x1 + a)} ${f(y1 - b)}L${f(x2 + a)} ${f(y2 - b)}L${f(x2 - a)} ${f(y2 + b)}L${f(x1 - a)} ${f(y1 + b)}Z`; };
const rupee = (x, y, k, c) => { const u = (v) => +(v * k).toFixed(1), r = u(4.5); return wire(`M${x - u(6)} ${y - u(8)}H${x + u(6.5)}M${x - u(6)} ${y - u(3.5)}H${x + u(6.5)}M${x - u(6)} ${y - u(8)}h${u(3.5)}a${r},${r},0,0,1,0,${u(9)}h${-u(3.5)}l${u(8)} ${u(8.5)}`, u(2.7), c); };
const coin = (x, y, r, c = 'M', l = 'D', o = thin) => (sh) => put([[disc(x, y, r), c], ...[[ring(x, y, r - 5, 4), l === 'D' ? '#d98a00' : l, 0]].slice(0, c === 'M' ? 1 : 0)], '', { ...o, shade: sh }) + (sh ? '' : rupee(x, y, r / 15, l));
const handset = (c) => [['M-68-68C-52-80-36-76-28-60L-16-32C-12-20-16-12-26-4C-16 18 2 36 24 46C32 36 40 32 52 38L80 52C94 60 94 72 86 84C72 104 44 104 16 90C-32 68-68 24-80-24C-84-44-82-58-68-68Z', c]];
const phone = (c = 'D', screen = 'W', w = 150, h = 270) => [[rect(-w / 2, -h / 2, w, h), c], [rect(-w / 2 + 14, -h / 2 + 24, w - 28, h - 66), screen, 0], [disc(0, h / 2 - 21, 8), screen, 0]];
const sheet = (x, y, w, h, c = 'W') => [[`M${x} ${y}h${w - 42}l42 42v${h - 42}h${-w}z`, c], [`M${x + w - 42} ${y}l42 42h-42z`, 'T', 0]];
const sandal = (c, st) => [['M-24-62C-10-78 20-74 28-52C36-28 24-6 22 18C22 46 18 68-2 68C-22 68-24 46-24 20C-24-4-36-40-24-62Z', c], line('M4-48C2-36 0-32 0-28C-8-12-15-4-19 8M0-28C9-16 13-6 17 6', 9, st)];
const print = (x, y, k, c, w = 2.2) => `<path d="M-9 10C-12-6-7-13 0-13S12-6 9 10M-5.500 12C-7-3-4-8.500 0-8.500S7-3 5.500 12M-1.800 13C-2.500 1-2-4 0-4S2.500 1 1.800 13" transform="translate(${x} ${y}) scale(${k})" fill="none" stroke="${col(c)}" stroke-width="${w}" stroke-linecap="round"/>`;
const flowers = (pts, r, a, b) => [pts.map(([x, y]) => [[[disc(x, y, r), a], [disc(x, y, r * .4), b, 0]], '', { deep: [4, 5], drop: null }])].flat();
const along = (n, f) => Array.from({ length: n }, (_, i) => f(i / (n - 1)));
const sun = (x, y, r, c) => flat(disc(x, y, r), c);

/** name: [ground, colour of the main thing, parts]. A part is [thing, where, how thick], a drawn piece, or a function of the shadow colour. */
const PICS = {
  // stand-ins for people
  worker: ['P', 'M', [[[['M20 176H232V226Q126 252 20 226Z', 'B'], line('M28 198Q126 220 224 198M62 184V236M104 188V242M148 188V242M190 184V236', 6, 'W')], '', thin], [helmet(), 'translate(118 144) rotate(-6) scale(.88)']]],
  field: ['S', 'D', [[[[rect(-52, -84, 104, 160), 'B'], [rect(-40, -66, 80, 130), 'W', 0], ...bars(-28, -46, [54, 54], 'P', 26, 11)], 'translate(82 82) rotate(-12)', bare], [[[rect(-13, -90, 26, 150), 'M']], 'translate(176 74) rotate(14)', bare], [[[rect(18, 106, 206, 134), 'D'], ['M6 100H236V156L121 200L6 156Z', 'P'], [rect(98, 152, 46, 48), 'M']], '']]],
  help: ['K', 'D', [[[['M10 18H206V168H122L62 230V168H10Z', 'D']], ''], [handset('W'), 'translate(104 92) scale(.74)', { deep: [5, 6], drop: null }], [[['M138 146H240V218H214L188 246V218H138Z', 'W'], [disc(162, 182, 9), 'B', 0], [disc(189, 182, 9), 'B', 0], [disc(216, 182, 9), 'B', 0]], '', thin]]],
  woman: ['K', 'P', [[phone('P', 'W', 146, 262), 'translate(86 122) rotate(-10)'], [handset('B'), 'translate(84 108) rotate(-10) scale(.58)', none], ...[[216, 'M'], [186, 'W'], [156, 'B']].map(([y, c]) => wire(`M130 ${y}a58,24,0,1,0,116,0a58,24,0,1,0,-116,0`, 28, 'D') + wire(`M130 ${y}a58,24,0,1,0,116,0a58,24,0,1,0,-116,0`, 17, c))]],
  family: ['K', 'D', [...[[34, 82, -6, 1.08], [98, 82, 6, -1.08]].map(([x, y, a, k]) => [sandal('D', 'W'), `translate(${x} ${y}) rotate(${a}) scale(${k} 1.08)`, bare]), ...[[162, 100, -6, .88], [216, 100, 6, -.88]].map(([x, y, a, k]) => [sandal('B', 'W'), `translate(${x} ${y}) rotate(${a}) scale(${k} .88)`, bare]), ...[[112, 204, -6, .64], [152, 204, 6, -.64]].map(([x, y, a, k]) => [sandal('P', 'M'), `translate(${x} ${y}) rotate(${a}) scale(${k} .64)`, bare])]],
  nominee: ['G', 'W', [[[[rect(108, 150, 112, 90), 'W'], ['M84 156L164 78L244 156Z', 'B']], ''], flat(rect(146, 186, 38, 54), 'D'), coin(58, 58, 46), [[['M0-13H34V-32L72 0L34 32V13H0Z', 'M']], 'translate(84 112) rotate(62) scale(.9)', thin]]],
  marriage: ['U', 'W', [...flowers(along(13, (t) => { const a = Math.PI * (1.02 - 1.04 * t); return [122 + 98 * Math.cos(a), 122 + 112 * Math.sin(a)]; }), 20, 'M', 'B'), [turban('W', 'K'), 'translate(118 122) scale(.74)']]],
  birth: ['S', 'P', [[[[bar(68, 24, 34, 250, 18), 'P'], [bar(180, 24, 214, 250, 18), 'P'], [rect(24, 16, 200, 20), 'P']], ''], wire('M86 40L66 132M162 40L184 132', 7, 'D'), [[['M34 130H214C214 190 176 222 124 222C72 222 34 190 34 130Z', 'B'], ['M30 134C36 104 72 102 88 116C106 96 142 96 158 116C176 102 210 104 218 134C176 150 74 150 30 134Z', 'W']], '', thin], [[['M124 58L132 76L151 78L137 91L141 110L124 100L107 110L111 91L97 78L116 76Z', 'M']], '', { deep: [4, 5], drop: null }]]],
  pension: ['K', 'D', [[[['M128 92V78A44,44,0,0,1,216,78V262H190V78A18,18,0,0,0,154,78V92Z', 'D']], ''], [[[ring(46, 178, 42, 13), 'D'], [ring(136, 178, 42, 13), 'D'], [rect(84, 168, 14, 13), 'D']], '', bare], coin(58, 62, 44)]],
  police: ['S', 'D', [[[[bar(4, 236, 240, 200, 24), 'B']], '', thin], [[['M10 94C34 28 96 8 134 12C194 16 236 52 234 98C230 126 206 134 198 136H50C26 130 10 116 10 94Z', 'D'], [rect(44, 122, 156, 40), 'B'], ['M32 158C84 146 164 146 212 158C220 194 182 206 122 206C64 206 24 194 32 158Z', 'D']], ''], flat('M124 34L136 60L164 63L143 82L149 110L124 96L99 110L105 82L84 63L112 60Z', 'M')]],
  hospital: ['P', 'W', [[[[rect(12, 80, 24, 172), 'W'], [rect(214, 126, 24, 126), 'W'], ['M88 176C86 134 118 122 150 130C184 120 212 136 214 176Z', 'S'], ['M38 176V152Q38 134 58 134H92V176Z', 'W'], [rect(18, 176, 214, 36), 'W']], '', { deep: [8, 9], drop: null }], wire('M212 100V18M212 24H176V42', 8, 'W'), [[[rect(160, 40, 32, 46), 'S']], '', { deep: [4, 5], drop: null }], [[[disc(92, 58, 44), 'W'], plus(92, 58, 28, 'B', 0)], '', bare]]],
  disability: ['S', 'D', [[84, -9], [168, 9]].map(([x, a]) => [[[bar(-26, 40, -8, 178, 16), 'D'], [bar(26, 40, 8, 178, 16), 'D'], [rect(-16, 170, 32, 84), 'D'], [rect(-24, 106, 48, 15), 'D'], [rect(-44, 12, 88, 38), 'B']], `translate(${x} -4) rotate(${a} 0 128)`, bare])],
  benefits: ['P', 'M', [[[['M62 98H166C206 134 230 184 216 234Q212 248 194 248H36Q18 248 14 234C0 184 22 134 62 98Z', 'M'], ['M50 14L80 28L102 10L124 28L148 10L180 26L164 82H66Z', 'M'], [rect(58, 80, 114, 24), 'B'], [disc(114, 176, 46), 'W', 0]], ''], rupee(114, 176, 3.4, 'D'), coin(208, 208, 38, 'W', 'P')]],
  stop: ['D', 'W', [[[[bar(58, 130, 36, 256, 20), 'M'], [bar(194, 130, 216, 256, 20), 'M'], [rect(18, 182, 212, 26), 'M']], '', bare], [[[rect(6, 48, 236, 92), 'W'], ['M46 48H86L50 140H10ZM116 48H156L120 140H80ZM186 48H226L190 140H150Z', 'B', 0]], ''], [[[disc(48, 32, 22), 'M'], [disc(198, 32, 22), 'M']], '', { deep: [6, 6], drop: null }]]],
  // what do you need
  register: ['M', 'P', [[card(), 'translate(116 148) rotate(-12) skewX(-6) scale(.86)'], [badge(196, 60, 48, 'B', 'plus', 'W'), '', thin]]],
  renew: ['U', 'W', [[[[rect(18, 32, 180, 196), 'W'], [rect(18, 32, 180, 52), 'B', 0]], 'rotate(-4 120 128)'], [[[rect(50, 12, 22, 44), 'M'], [rect(136, 8, 22, 44), 'M']], '', { deep: [5, 6], drop: null }], wire('M62 146L94 180L154 112', 24, 'P'), [[[disc(192, 188, 48), 'M']], '', thin], wire('M212 172A27,27,0,1,0,216,198', 13, 'D'), flat('M230 148V190H190Z', 'D')]],
  accident: ['B', 'W', [[[[rect(6, 62, 144, 136), 'W'], ['M150 94H196L238 144V198H150Z', 'W'], [rect(104, 40, 44, 24), 'M']], '', { deep: [10, 10], drop: [14, 16] }], flat('M166 110H190L216 146H166Z', 'D'), flat(rect(6, 176, 232, 14), 'P'), flat(plus(74, 118, 38)[0], 'B'), ...[58, 186].map((x) => [[[disc(x, 204, 32), 'D'], [disc(x, 204, 13), 'W', 0]], '', { deep: [6, 6], drop: null }])]],
  // trades: the tools
  mason: ['S', 'D', [...[[-8, 236], [122, 236], [252, 236], [56, 180], [186, 180]].map(([x, y]) => [brick(121, 48), `translate(${x} ${y})`, { deep: [7, 7], drop: null }]), [trowel('D', 'M', 'S'), 'translate(108 88) rotate(-14) scale(.84)', { deep: [12, 14], drop: null }]]],
  carpenter: ['B', 'W', [[[[rect(-20, 206, 300, 70), 'M'], line('M22 230H112M150 242H232', 7, '#d98a00')], '', { deep: [0, 0], drop: null }], [[[`M-30 72L176 22V164H-30Z`, 'W'], [`M-30 160${'l15 28 15-28'.repeat(7)}z`, 'W']], ''], [[['M160 6H276V188H160ZM200 56V134H276V56Z', 'D']], '', { deep: [10, 12], drop: null }], flat(rect(200, 56, 80, 78), '#c4432a')]],
  painter: ['M', 'P', [[tin('P', 'W', 'B'), 'translate(90 154) rotate(-5) scale(.92)'], [brush('D', 'W', 'K'), 'translate(204 138) rotate(14) scale(.98)']]],
  electrician: ['D', 'M', [[[['M120 8C188 8 228 56 222 114C218 156 176 170 170 210H70C64 170 22 156 18 114C12 56 52 8 120 8Z', 'M'], [rect(76, 208, 88, 20), 'W'], [rect(76, 232, 88, 30), 'W']], '', { deep: [12, 12], drop: null }], flat('M140 38L66 136H114L96 202L178 100H132Z', 'D')]],
  plumber: ['K', 'P', [[[[rect(68, 40, 44, 48), 'D'], ['M-20 80H146C208 80 230 110 230 172H154C154 160 148 156 130 156H-20Z', 'P'], [rect(-10, 60, 34, 116), 'D'], [rect(18, 8, 144, 38), 'M']], ''], line('M44 104H124', 9, 'W')].slice(0, 1).concat([wire('M44 104H124', 9, 'W')], [[[['M191 186C208 210 214 218 214 228A23,21,0,0,1,168,228C168 218 174 210 191 186Z', 'U']], '', { deep: [5, 6], drop: null }]])],
  labourer: ['G', 'W', [[spade('W', 'M', 'B'), 'translate(118 112) rotate(32) scale(.84)'], [[['M-10 280V222C40 190 80 210 130 216C180 222 214 204 270 214V280Z', 'O']], '', none]]],
  place: ['W', 'B', [[[['M120 6C180 6 216 48 216 100C216 166 120 248 120 248S24 166 24 100C24 48 60 6 120 6Z', 'B'], [disc(120, 98, 62), 'W', 0], [rect(80, 88, 36, 58), 'P', 0], [rect(120, 54, 42, 92), 'D', 0], ['M90 100h16v11h-16zM90 120h16v11h-16zM133 68h16v11h-16zM133 90h16v11h-16zM133 112h16v11h-16z', 'M', 0]], '']]],
  // papers
  photos: ['U', 'W', [[[[rect(-70, -92, 140, 184), 'W'], ...profile(-54, -76, 108, 130, 'S', 'P')], 'translate(80 114) rotate(-10)', thin], [[[rect(-70, -92, 140, 184), 'W'], ...profile(-54, -76, 108, 130, 'M', 'B')], 'translate(168 138) rotate(8)', thin]]],
  aadhaar: ['B', 'W', [[[[rect(-146, -92, 292, 184), 'W'], [rect(-146, -92, 292, 28), 'M', 0], ...profile(-124, -44, 86, 110, 'S', 'P'), ...bars(-18, -40, [126, 90, 126], 'D', 34, 18)], 'translate(128 124) rotate(-9)']]],
  ration: ['M', 'P', [[[[rect(38, 14, 176, 228), 'P'], [rect(38, 14, 28, 228), 'D', 0]], ''], wire('M142 212V112', 10, 'W'), flat([206, 170, 134].map((y) => `M142 ${y}c-48-4-52-42-52-42 36-6 52 14 52 42zM142 ${y}c48-4 52-42 52-42-36-6-52 14-52 42z`).join('') + 'M142 40C161 64 161 82 142 100C123 82 123 64 142 40Z', 'W')]],
  voter: ['G', 'W', [[[[rect(-92, -64, 184, 140), 'M'], ...profile(-76, -46, 68, 88, 'W', 'B'), ...bars(8, -40, [62, 62, 38], 'D', 32, 16)], 'translate(128 76) rotate(-7)', bare], [[[rect(22, 156, 200, 100), 'W'], [rect(6, 122, 232, 40), 'W'], [rect(58, 134, 128, 14), 'D', 0], [disc(122, 208, 32), 'B', 0]], '', { deep: [10, 10], drop: [14, 16] }], wire('M108 209L118 220L138 196', 11, 'W')]],
  bank: ['S', 'P', [[[['M6 52L120 30V218L6 206Z', 'P'], ['M236 52L122 30V218L236 206Z', 'P'], ['M18 64L114 46V206L18 194ZM224 64L128 46V206L224 194Z', 'W', 0], ['M32 88l66-11v16l-66 11zM32 122l66-11v16l-66 11zM32 156l38-6v16l-38 6z', 'P', 0]], ''], coin(180, 126, 38, 'M', 'D', { deep: [5, 6], drop: null })]],
  // steps
  form: ['K', 'P', [[[[rect(10, 32, 170, 212), 'P'], [rect(28, 60, 134, 170), 'W', 0], ...bars(44, 90, [98, 98, 60, 98], 'P', 36, 17)], ''], [[[rect(56, 14, 78, 42), 'D']], '', { deep: [6, 6], drop: null }], [[[rect(-17, -106, 34, 158), 'M'], ['M-17 52H17L0 96Z', 'W'], [rect(-17, -106, 34, 26), 'B', 0], ['M-6 80H6L0 96Z', 'D', 0]], 'translate(208 120) rotate(16) scale(1.1)', thin]]],
  agree: ['P', 'W', [[[...sheet(18, 12, 168, 230), ...bars(42, 60, [88, 118, 118], 'P', 38, 18)], ''], [[[disc(176, 174, 60), 'B']], '', thin], print(176, 174, 3.6, 'W')]],
  board: ['S', 'D', [[[...[24, 78, 132, 186].map((x) => [rect(x, 124, 36, 86), 'P']), ['M4 96L122 12L240 96V122H4Z', 'D'], [rect(4, 208, 236, 40), 'D']], '', { deep: [10, 10], drop: null }], flat(disc(122, 74, 17), 'M')]],
  card: ['M', 'P', [[card(), 'translate(126 116) rotate(-12) skewX(-6) scale(.9)'], [badge(196, 192, 46, 'G', 'tick', 'W'), '', thin]]],
  calendar: ['G', 'W', [[[[rect(18, 36, 208, 208), 'W'], [rect(18, 36, 208, 56), 'B', 0]], ''], [[[rect(60, 14, 24, 48), 'M'], [rect(160, 14, 24, 48), 'M']], '', { deep: [5, 6], drop: null }], flat([0, 1, 2, 3, 4, 5, 6, 7].map((i) => i === 6 ? '' : rect(38 + (i % 4) * 46, 112 + (i / 4 | 0) * 50, 32, 32)).join(''), 'P'), [[[disc(146, 180, 34), 'M']], '', { deep: [5, 6], drop: null }], wire('M132 181L143 193L163 168', 10, 'D')]],
  pay: ['U', 'W', [[[[rect(-112, -66, 224, 132), 'W'], [disc(-6, 0, 44), 'G', 0], ['M-96-50h28v14h-28zM68 36h28v14h-28z', 'G', 0]], 'translate(110 116) rotate(-9)'], `<g transform="rotate(-9 110 116)">${rupee(104, 116, 3.2, 'W')}</g>`, coin(194, 190, 48)]],
  receipt: ['B', 'W', [[[['M28 8H186V244L166 224L146 244L127 224L107 244L87 224L67 244L48 224L28 244Z', 'W'], ...bars(50, 114, [114, 114, 70], 'P', 34, 17)], ''], rupee(107, 58, 4, 'B'), [badge(192, 174, 44, 'G', 'tick', 'W'), '', thin]]],
  late: ['M', 'D', [[[[rect(98, 2, 48, 40), 'D'], [disc(122, 138, 106), 'D'], [disc(122, 138, 80), 'W', 0]], ''], wire('M122 140V84', 17, 'D'), wire('M122 140L162 166', 17, 'B'), flat('M116 64h12v18h-12zM116 194h12v18h-12zM48 132h18v12h-18zM178 132h18v12h-18z', 'D')]],
  // benefits
  aids: ['D', 'W', [wire('M34 26H68L94 146H186L212 214H234', 18, 'W'), [[['M70 52L104 46L120 122H190V154H94Z', 'B']], '', { deep: [6, 7], drop: null }], [[[ring(104, 180, 66, 17), 'M']], '', { deep: [6, 7], drop: null }], wire('M104 122V238M46 180H162', 8, 'M'), flat(disc(104, 180, 14), 'W'), [[[disc(204, 224, 20), 'M']], '', { deep: [4, 5], drop: null }]]],
  death: ['D', 'M', [sun(124, 118, 100, '#0b4450'), [[['M124 8C160 64 174 90 174 118A50,50,0,0,1,74,118C74 90 88 64 124 8Z', 'M']], '', none], flat('M124 78C142 104 148 114 148 124A24,24,0,0,1,100,124C100 114 106 104 124 78Z', 'W'), [[['M6 166C60 182 188 182 242 166C236 224 190 244 124 244C58 244 12 224 6 166Z', 'O']], '', { deep: [6, 7], drop: null }]]],
  funeral: ['P', 'M', [...flowers(along(15, (t) => { const a = Math.PI * (1 - t); return [124 + 96 * Math.cos(a), 30 + 186 * Math.sin(a)]; }), 21, 'M', 'W'), wire('M102 164L92 70M126 164V56M150 164L160 70', 7, 'W'), flat(disc(92, 68, 6) + disc(126, 54, 6) + disc(160, 68, 6), 'M'), [[['M80 158H172L158 192H94Z', 'W']], '', { deep: [5, 6], drop: null }]]],
  training: ['G', 'W', [[[['M4 142C46 122 94 128 122 148C150 128 198 122 240 142V240C198 222 150 226 122 246C94 226 46 222 4 240Z', 'W'], ...bars(28, 166, [70, 70], 'P', 28, 12), ...bars(148, 166, [70, 70], 'P', 28, 12)], ''], wire('M122 152V244', 7, 'P'), [helmet(), 'translate(118 100) scale(.76)', bare]]],
  // accident
  clinic: ['P', 'W', [[[[rect(24, 84, 200, 172), 'W'], [rect(10, 74, 228, 24), 'W']], '', { deep: [10, 10], drop: null }], flat(rect(98, 176, 52, 80), 'D'), flat([46, 164].flatMap((x) => [rect(x, 116, 38, 36), rect(x, 174, 38, 36)]).join(''), 'S'), [[[disc(124, 58, 50), 'W'], plus(124, 58, 33, 'B', 0)], '', bare]]],
  papers: ['B', 'W', [[[[rect(6, 26, 146, 204), 'M']], 'rotate(-6 80 128)', thin], [[...sheet(36, 12, 150, 222), ...bars(58, 62, [84, 104, 104, 66], 'P', 36, 17)], '', bare], [[...phone('D', 'S', 92, 160), ...bars(-24, -38, [48, 48, 30], 'D', 24, 11)], 'translate(196 170) rotate(8)', thin]]],
  // help
  cheat: ['S', 'D', [[phone('D', 'W', 172, 244), 'translate(120 126)'], [[['M120 46L182 158H58Z', 'B']], '', { deep: [6, 7], drop: null }], wire('M120 86V118', 15, 'W'), flat(disc(120, 140, 8.5), 'W')]],
  web: ['M', 'P', [[[[disc(122, 122, 108), 'P']], ''], wire('M122 16C62 76 62 168 122 228C182 168 182 76 122 16M24 86H220M24 158H220', 10, 'W')]],
  complaint: ['M', 'D', [[[['M10 20H236V178H128L62 242V178H10Z', 'D'], ['M106 40H142L134 110H114Z', 'W', 0], [disc(124, 140, 17), 'W', 0]], '']]],
  phonecall: ['P', 'W', [[handset('W'), 'translate(98 144) scale(1.2)'], wire('M156 26C200 32 226 60 232 102', 18, 'M'), wire('M150 74C170 78 182 90 186 110', 18, 'M')]],
  // staying safe, sign-in, joining, details
  secret: ['M', 'D', [[[[arch(122, 78, 64, 30, 50), 'P'], [rect(22, 110, 200, 134), 'D'], ...[62, 102, 142, 182].map((x) => [disc(x, 178, 14), 'W', 0])], '']]],
  desk: ['K', 'D', [[[[rect(96, 184, 52, 36), 'D'], [rect(50, 216, 144, 30), 'D'], [rect(8, 22, 228, 164), 'D'], [rect(26, 40, 192, 128), 'W', 0], [rect(48, 112, 30, 56), 'P', 0], [rect(88, 82, 30, 86), 'B', 0], [rect(128, 98, 30, 70), 'M', 0], [rect(168, 58, 30, 110), 'P', 0]], '', { deep: [8, 9], drop: [14, 16] }]]],
  getapp: ['G', 'W', [[phone('W', 'D', 172, 244), 'translate(120 126)'], [[['M100 34H140V108H176L120 174L64 108H100Z', 'M']], '', { deep: [6, 7], drop: null }]]],
  sms: ['K', 'D', [[phone('D', 'S', 142, 244), 'translate(82 126)'], [[['M70 44H242V148H142L102 188V148H70Z', 'W'], ...bars(94, 70, [122, 80], 'B', 32, 17)], '', thin]]],
  code: ['M', 'D', [[[...phone('D', 'W', 190, 244), ...[0, 1, 2, 3, 4, 5].flatMap((i) => [[rect(-70 + (i % 3) * 49, -86 + (i > 2 ? 78 : 0), 41, 64), 'P', 0], [disc(-49.5 + (i % 3) * 49, -54 + (i > 2 ? 78 : 0), 10), 'M', 0]])], 'translate(120 126)']]],
  finger: ['S', 'P', [[[[disc(122, 122, 108), 'P']], ''], print(122, 122, 6.6, 'W', 2.3)]],
  nosale: ['W', 'B', [coin(120, 122, 84, 'M', 'D', none), [[[ring(120, 122, 110, 22), 'B'], [bar(196, 48, 46, 198, 20), 'B']], '', thin]]],
  bin: ['K', 'D', [[[[rect(90, 10, 64, 36), 'D'], ['M34 88H210L192 246H52Z', 'P'], [rect(14, 36, 216, 46), 'D']], ''], wire('M88 116L93 218M156 116L151 218M122 116V218', 12, 'W')]],
  eye: ['U', 'W', [[[[bar(160, 160, 230, 230, 40), 'M'], [disc(102, 102, 92), 'W'], [disc(102, 102, 68), 'D', 0], ...bars(62, 66, [80, 80, 50], 'W', 30, 15)], '']]],
  list: ['G', 'W', [[[[rect(26, 10, 188, 234), 'W'], ...[58, 122, 186].flatMap((y) => [[disc(66, y, 19), 'B', 0], [rect(100, y - 9, 90, 18), 'P', 0]])], '']]],
};

/** The big picture on the home page: things stand in 1200 x 540, and the floor runs on another 600 for very wide screens. A phone shows the end half; on a wide screen the words lie over the empty half. */
function scene(rtl) {
  set.size = 1.4; set.tile = true; reseed(5); const X = 872, Y = 238, H = 344, o = [];
  o.push(`<defs>${specks('grain', '#fff', .16, 90, 420)}${specks('grain-w', '#3f9fa8', .2, 90, 420)}<linearGradient id="far" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#2c97a4"/><stop offset=".5" stop-color="#0b5563"/></linearGradient></defs>`);
  let star = ''; const n = 18; for (let i = 0; i < n * 2; i++) { const a = -Math.PI / 2 + i * Math.PI / n, r = i % 2 ? 200 : i % 4 ? 246 : 282; star += `${i ? 'L' : 'M'}${(X + r * Math.cos(a)).toFixed(0)} ${(H - 40 + r * Math.sin(a)).toFixed(0)}`; }
  o.push(flat(`${star}Z`, 'O'), flat(disc(X, H - 40, 186), 'M'));
  o.push(`<path fill="url(#far)" d="M-600 ${H}H1200V540H-600Z"/>`);
  let g = ''; for (let i = -58; i <= 13; i++) g += `M${X + i * 26} ${H}L${X + i * 170} 540`; for (const y of [350, 359, 372, 392, 422, 466]) g += `M-600 ${y}H1200`; o.push(`<path d="${g}" stroke="#8fdbe2" stroke-opacity=".45" stroke-width="2" fill="none"/>`);
  const T = (parts, x, y, a, k, deep = [14, 16], skew = '') => o.push(put(parts, `translate(${x} ${y}) ${skew} rotate(${a}) scale(${k})`, { deep, drop: null }));
  // far things are small, near things are huge, and all of them fly out from behind the card
  T(brick(110, 52, 'W'), 596, 150, 16, .42, [6, 7]); T(brick(110, 52, 'K'), 984, 62, -20, .46, [6, 7]);
  T(brick(110, 52), 742, 74, -16, .72, [9, 11]); T(brick(110, 52, 'G'), 1090, 74, 22, .8, [11, 13]);
  T(helmet('W'), 860, 116, -10, .66, [10, 12]); T(turban('W', 'K'), 1112, 178, 10, .6, [10, 12]);
  o.push(`<path fill="#042a33" fill-opacity=".5" d="${disc(X + 6, 470, 210, 24)}"/>`);
  T(card(), X, Y + 14, -8, 1.12, [20, 26], 'skewX(-8)');
  T(spade('M', 'W', 'D', 'D', 44), 662, 298, 7, .9, [18, 22]);
  T(trowel('W', 'O'), 806, 494, -7, .66, [11, 14]);
  T(tin('B', 'W', 'M'), 1112, 432, 16, .92, [20, 22]);
  T(badge(0, 0, 44, 'G', 'tick', 'W'), X + 150, Y + 92, 0, 1, [10, 12], rtl ? 'scale(-1 1)' : '');
  T(brush('U', 'W', 'K'), 1006, 468, -28, .76, [14, 18]);
  set.tile = false; return rtl ? `<g transform="translate(1200) scale(-1 1)">${o.join('')}</g>`.replace(/grain/g, 'grainb').replace(/far\b/g, 'farb') : `<g transform="translate(600)">${o.join('')}</g>`;
}

const lum = (h) => [1, 3, 5].map((i) => parseInt(h.slice(i, i + 2), 16) / 255).map((v) => v <= .04045 ? v / 12.92 : ((v + .055) / 1.055) ** 2.4).reduce((a, v, i) => a + v * [.2126, .7152, .0722][i], 0);
const contrast = (a, b) => { const [x, y] = [lum(a), lum(b)].sort((p, q) => q - p); return (x + .05) / (y + .05); };
export const grounds = Object.fromEntries(Object.entries(PICS).map(([n, p]) => [n, p[0]]));
/** The same things with no ground, to stand on a pale page. White and marigold things would fade there, so the main thing changes colour.
    swap: which colours change, in which parts (all of them, if none are named). */
const swap = (n, to, only) => PICS[n][2].map((p, i) => only && !only.includes(i) ? p : typeof p === 'string' ? p.replace(/#[0-9a-f]{6}/g, (h) => { const k = Object.keys(to).find((q) => col(q) === h); return k ? col(to[k]) : h; })
  : typeof p === 'function' ? p : [p[0].map(([d, c, f]) => [d, to[c] || c, f]), ...p.slice(1)]);
const CLEAR = {
  worker: [[[['M20 176H232V226Q126 252 20 226Z', 'B'], line('M28 198Q126 220 224 198M62 184V236M104 188V242M148 188V242M190 184V236', 6, 'W')], '', thin], [helmet('P', 'M'), 'translate(118 144) rotate(-6) scale(.88)']],
  benefits: swap('benefits', { M: 'P' }).with(2, coin(208, 208, 38, 'B', 'W')),
  agree: [[[...sheet(18, 12, 168, 230, 'P').with(1, ['M144 12l42 42h-42z', 'S', 0]), ...bars(42, 60, [78, 118, 118], 'W', 38, 18)], ''], [[[disc(176, 174, 60), 'B']], '', thin], print(176, 174, 3.6, 'W')],
  card: [[card('P', 'M'), 'translate(126 116) rotate(-12) skewX(-6) scale(.9)'], PICS.card[2][1]],
  register: [[card('P', 'M'), PICS.register[2][0][1]], PICS.register[2][1]],
  renew: swap('renew', { W: 'P', P: 'W' }), calendar: swap('calendar', { W: 'P', P: 'W' }), list: swap('list', { W: 'P', P: 'W', B: 'M' }),
  pay: swap('pay', { W: 'G', G: 'W' }), receipt: swap('receipt', { W: 'P', P: 'W', B: 'M' }, [0, 1]), papers: swap('papers', { W: 'P', P: 'W', T: 'S' }, [1]),
  clinic: swap('clinic', { W: 'P', D: 'W' }, [0, 1]), nominee: swap('nominee', { W: 'P', D: 'W', M: 'D' }),
  getapp: [[phone('P', 'W', 172, 244), 'translate(120 126)'], ...swap('getapp', { M: 'B' }).slice(1)], sms: swap('sms', { W: 'M' }, [1]), help: swap('help', { W: 'M' }, [2]),
  phonecall: swap('phonecall', { W: 'B' }), stop: swap('stop', { W: 'M' }, [1]).with(0, swap('stop', { M: 'D' })[0]),
  eye: PICS.eye[2].map(([p, ...r]) => [p.map((q, i) => (i === 1 ? [q[0], 'B'] : q)), ...r]),
};
/** How much room a drawing takes: every point, and half the width of every line. */
function box(svg) {
  let a = 1e9, b = 1e9, c = -1e9, e = -1e9;
  for (const [t] of svg.matchAll(/<path [^>]*>/g)) { const d = at(t.match(/ d="([^"]*)"/)[1], t.match(/transform="([^"]*)"/)?.[1] || ''), w = (+t.match(/stroke-width="([\d.]+)"/)?.[1] || 0) / 2; for (const [x, y] of points(d)) { a = Math.min(a, x - w); b = Math.min(b, y - w); c = Math.max(c, x + w); e = Math.max(e, y + w); } }
  return [Math.floor(a), Math.floor(b), Math.ceil(c), Math.ceil(e)];
}
/** [width, height, drawing], cut close, so that it can stand on a line. */
export function clear(n, own) {
  set.size = 1.7; reseed(100 + Object.keys(PICS).indexOf(n) * 37);
  const parts = (!own && CLEAR[n]) || PICS[n][2], draw = (sh) => parts.map((p) => typeof p === 'string' ? (sh ? '' : p) : typeof p === 'function' ? p(sh) : put(p[0], p[1], { ...p[2], ...(p[2]?.drop === undefined && { drop: [14, 16] }), shade: sh })).join('');
  const o = `<g opacity=".2">${draw('#06343e')}</g>${draw(null)}`, [a, b, c, e] = box(o);
  return [c - a, e - b, `<g transform="translate(${-a} ${-b})">${o}</g>`];
}
/** The ones the site stands on a page, and their main colour. The ambulance is the odd one out: it stands on brick. */
const STANDING = { worker: 'P', card: 'P', place: 'B', benefits: 'P', form: 'P', agree: 'P', board: 'D', register: 'P', renew: 'P', help: 'D', field: 'P', secret: 'D', accident: 'W', phonecall: 'B', calendar: 'P', pay: 'G', receipt: 'P',
  clinic: 'P', police: 'D', papers: 'P', getapp: 'P', sms: 'D', code: 'D', finger: 'P', nominee: 'P', late: 'D', complaint: 'D', web: 'P', list: 'P', eye: 'B', stop: 'B', bin: 'P', family: 'D', desk: 'D' };
/** The three on the alert strip stand on its own colours: the lock on marigold, the receipt on brick, the phone on sky. */
const ALERT = { secret: ['D', 'M'], receipt: ['W', 'B'], cheat: ['D', 'S'] };
export function all() {
  const out = {}, weak = [];
  Object.entries(PICS).forEach(([n, [g, main, parts]], i) => {
    for (const p of parts) if (Array.isArray(p) && !(Array.isArray(p[0]) && Array.isArray(p[0][0]) && typeof p[0][0][0] === 'string' && typeof p[1] === 'string')) throw new Error(`${n}: a part must be [things, where, how]`);
    const [c, shade] = GROUND[g], k = contrast(c, col(main)); if (k < 4) weak.push(`${n} ${k.toFixed(1)}`);
    set.size = 1.7; reseed(100 + i * 37);
    out[n] = `<path fill="${c}" d="M0 0h256v256H0z"/>` + [shade, null].flatMap((sh) => parts.map((p) => typeof p === 'string' ? (sh ? '' : p) : typeof p === 'function' ? p(sh) : put(p[0], p[1], { ...p[2], shade: sh }))).join('');
  });
  if (weak.length) throw new Error(`The main thing is too close to its ground (needs 4 to 1): ${weak.join(', ')}`);
  for (const [n, c] of Object.entries(STANDING)) { const k = contrast(col(c), n === 'accident' ? '#c4432a' : '#e4f0ef'); if (k < 2.8) throw new Error(`${n} is too faint without its ground: ${k.toFixed(1)}`); out[`${n}clear`] = clear(n); }
  for (const [n, [c, g]] of Object.entries(ALERT)) { const k = contrast(col(c), GROUND[g][0]); if (k < 4) throw new Error(`${n} is too faint on the alert strip: ${k.toFixed(1)}`); out[`${n}alertclear`] = clear(n, true); }
  out.scene = scene(); out.scenertl = scene(true); return out;
}
if (process.argv[1]?.endsWith('pictures.mjs') && process.argv[2]) fs.writeFileSync(process.argv[2], JSON.stringify(all()).replace(/([\]"]),"(?=[a-z]+":)/g, '$1,\n"') + '\n');
