// node web/build.mjs  -> web/dist, the sign-in pages that Caddy serves at app.ankita.support (deploy/Caddyfile). No packages to install.
// Look, pictures, language names and some lines come from ../site, so both stay one thing. See README.md.
import { mkdirSync, rmSync, writeFileSync, readFileSync, readdirSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import * as art from '../site/src/art.mjs';

const { mark, icon, scene, speaker, stopper, pictures, ART = {} } = art;   // ART: drawings kept in the page, which the site may or may not have
const here = dirname(fileURLToPath(import.meta.url)), top = join(here, '..');
const read = (p) => readFileSync(join(top, p), 'utf8');
const config = JSON.parse(read('web/web.config.json')), langs = JSON.parse(read('site/src/languages.json')), codes = Object.keys(langs);
const dist = join(here, 'dist'), out = (p, s) => { const f = join(dist, p); mkdirSync(dirname(f), { recursive: true }); writeFileSync(f, s); };
const sha = (s) => createHash('sha256').update(s), short = (s) => sha(s).digest('hex').slice(0, 10);
const esc = (s) => s.replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;');

// Every language says the same things with the same numbers, in letters that the fonts hold.
const lent = JSON.parse(read('web/src/site-lines.json')), covered = JSON.parse(read('web/src/fonts/covered.json')), wrong = [];
const own = Object.fromEntries(codes.map((l) => [l, JSON.parse(read(`web/src/text/${l}.json`))])), keys = Object.keys(own.en);
const marks = (s) => (s.match(/\d+|\{\w+\}/g) || []).sort().join();
const text = Object.fromEntries(codes.map((l) => { const site = JSON.parse(read(`site/src/text/${l}.json`)); return [l, { ...Object.fromEntries(lent.map((k) => [k, site[k]])), ...own[l] }]; }));
for (const l of codes) {
  if (Object.keys(own[l]).join() !== keys.join()) wrong.push(`web/src/text/${l}.json does not have the same lines as en.json`);
  for (const k of keys) if (own[l][k] && marks(own[l][k]) !== marks(own.en[k])) wrong.push(`web/src/text/${l}.json: the numbers in ${k} differ from the English`);
  if (covered.texts[l] !== sha(JSON.stringify(lent.map((k) => text[l][k])) + read(`web/src/text/${l}.json`)).digest('hex')) wrong.push(`${l}: words changed after the fonts were cut. Run: python3 site/tools/fonts.py <folder> web`);
}
if (wrong.length) { console.error(wrong.join('\n')); process.exit(1); }

rmSync(dist, { recursive: true, force: true });
const put = (name, ext, data) => { const p = `/assets/${name}-${short(data)}.${ext}`; out(p, data); return p; };
let css = read('site/src/site.css') + read('web/src/web.css');
const fontPath = {};
for (const dir of ['site/src/assets/fonts', 'web/src/fonts']) for (const f of readdirSync(join(top, dir)).filter((x) => x.endsWith('.woff2') && (dir.startsWith('web') || x.startsWith('name-')))) {
  fontPath[f] = put(f.slice(0, -6), 'woff2', readFileSync(join(top, dir, f))); css = css.replaceAll(`"/fonts/${f}"`, `"${fontPath[f]}"`);
}
const people = Object.fromEntries(Object.entries(pictures).map(([n, [w, h, d]]) => [n, put(n, 'svg', `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${w} ${h}">${d}</svg>`)]));
const place = (html) => html.replace(/\/pictures\/([a-z]+)\.svg/g, (m, n) => people[n] || wrong.push(`the site has no picture called ${n}`));
const cssPath = put('web', 'css', css), sitePath = put('site', 'js', read('site/src/site.js')), appPath = put('app', 'js', read('web/src/app.js'));
const office = [put('d3', 'js', read('web/src/vendor/d3.min.js')), put('office', 'js', read('web/src/office.js'))];

// The pictures the pages use, by name: a file where the site draws one, otherwise drawn in place.
const USED = ['register', 'renew', 'card', 'form', 'board', 'late', 'complaint', 'death', 'accident', 'funeral', 'training', 'secret', 'code', 'sms', 'desk', 'getapp', 'calendar', 'papers', 'place', 'receipt', 'worker', 'field', 'marriage', 'birth', 'pension', 'nominee', 'benefits', 'help'];
const pics = place(JSON.stringify(Object.fromEntries(USED.map((n) => [n, ART[n] && !pictures[n] ? `<svg class="pic" viewBox="0 0 64 64" aria-hidden="true">${ART[n]}</svg>` : `<img class="pic" src="/pictures/${n}.svg" width="64" height="64" alt="">`]))));
if (wrong.length) { console.error(wrong.join('\n')); process.exit(1); }
const data = (id, json) => `<script type="application/json" id="${id}">${json.replace(/</g, '\\u003c')}</script>`;

const LANG_ICON = '<svg viewBox="0 0 32 32" aria-hidden="true"><path fill="none" stroke="currentColor" stroke-width="2.4" d="M16 3c-8 7-8 19 0 26 8-7 8-19 0-26zM3.600 11.500h24.800M3.600 20.500h24.800"/><circle cx="16" cy="16" r="13" fill="none" stroke="currentColor" stroke-width="2.4"/></svg>';
const names = (current) => `<div class="names">${codes.map((l) => `<a href="/${l}/" lang="${l}"${langs[l].rtl ? ' dir="rtl"' : ''}${l === current ? ' aria-current="true"' : ''}>${langs[l].name}</a>`).join('')}</div>`;
const listen = (label) => `<button class="listen" type="button" aria-pressed="false" hidden>${speaker}${stopper}<span>${esc(label)}</span></button>`;
const beta = (l) => (config.beta ? `<div class="beta"><div class="wrap">${esc(text[l].beta)}</div></div>\n` : '');
const page = (l, body, extra = '', scripts = '') => `<!doctype html>
<html lang="${l}" dir="${langs[l].rtl ? 'rtl' : 'ltr'}" data-voices="${langs[l].voices.join(' ')}" data-listen="${esc(text[l].listen)}" data-stop="${esc(text[l].stop)}"${extra}>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${esc(text[l].app_title)}</title>
<meta name="robots" content="noindex">
<meta name="theme-color" content="#06343e">
<link rel="icon" href="/favicon.svg" type="image/svg+xml">
<link rel="stylesheet" href="${cssPath}">
<script src="${sitePath}"></script>${scripts}
</head>
<body>
${body}
</body>
</html>
`;

for (const l of codes) {
  const t = text[l];
  out(`${l}/index.html`, page(l, `<a class="skip" href="#main">${esc(t.skip)}</a>
<div class="notgov"><div class="wrap">${esc(t.notgov)}</div></div>
${beta(l)}<header><div class="wrap bar">
<a class="brand" href="/${l}/">${mark()}${langs[l].brand}</a>
<details class="lang"><summary>${LANG_ICON}<span>${langs[l].name}</span></summary>${names(l)}</details>
</div></header>${langs[l].reviewed ? '' : `
<div class="checking"><div class="wrap">${esc(t.checking)}</div></div>`}
<main id="main" tabindex="-1"></main>
<footer><div class="wrap">
<a class="brand" href="${config.site}/${l}/">${mark('#fff')}${langs[l].brand}</a>
<p>${esc(t.notgov)}</p>
<ul><li><a href="${config.site}/${l}/help">${esc(t.m_help)}</a></li><li><a href="${config.site}/${l}/privacy">${esc(t.m_privacy)}</a></li><li><a href="${config.site}/${l}/">${esc(t.site_back)}</a></li></ul>
</div></footer>
${listen(t.listen)}
${data('text', JSON.stringify(t))}
${data('pictures', pics)}
${data('config', JSON.stringify({ beta: config.beta, site: config.site, office }))}`, '', `\n<script src="${appPath}" defer></script>`));
}
out('index.html', page('en', place(`<main id="main" class="pick"><div class="wrap"><p class="brand">${mark('#06343e', '#fff')}Ankita</p><div class="names">${codes.map((l) => `<a href="/${l}/" lang="${l}"${langs[l].rtl ? ' dir="rtl"' : ''}><span data-say data-voices="${langs[l].voices[0]}${l === 'en' ? ' en' : ''}">${langs[l].name}</span></a>`).join('')}</div></div><div class="stage">${scene()}</div><p class="plain">${esc(text.en.notgov)}</p></main>`) + `\n${listen('Listen')}`, ' data-jump=""'));
out('favicon.svg', icon());
out('robots.txt', 'User-agent: *\nDisallow: /\n');
console.log(`${codes.length + 1} pages. ${config.beta ? 'Built for the beta: office password sign-in is on.' : ''}`);
