// node site/build.mjs  -> site/dist (what Cloudflare serves) and site/preview/index.html (one file, for review)
// No packages to install.
import { mkdirSync, rmSync, writeFileSync, readFileSync, cpSync, readdirSync, existsSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { site } from './src/pages.mjs';
import { mark, icon, scene, speaker, stopper, pictures } from './src/art.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const read = (p) => readFileSync(join(here, p), 'utf8');
const c = JSON.parse(read('site.config.json')), langs = JSON.parse(read('src/languages.json')), codes = Object.keys(langs);
const text = Object.fromEntries(codes.map((l) => [l, JSON.parse(read(`src/text/${l}.json`))]));
const dist = join(here, 'dist'), out = (p, s) => { const f = join(dist, p); mkdirSync(dirname(f), { recursive: true }); writeFileSync(f, s); };
const hash = (s) => createHash('sha256').update(s).digest('hex').slice(0, 10), fullHash = (s) => createHash('sha256').update(s).digest('hex');
const esc = (s) => s.replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;');
const wrong = [], numbers = JSON.parse(read('src/numbers.json'));

// Every language must say the same things, with the same numbers, in letters that the fonts hold.
const covered = JSON.parse(read('src/assets/fonts/covered.json')), keys = Object.keys(text.en);
const figures = (s) => (s.match(/\d+/g) || []).sort().join();
for (const l of codes) {
  if (Object.keys(text[l]).join() !== keys.join()) wrong.push(`${l}.json does not have the same lines as en.json`);
  for (const k of keys) if (text[l][k] && figures(text[l][k]) !== figures(text.en[k]) && !(l === 'te' && /^b_(marriage|birth)_p$/.test(k))) wrong.push(`${l}.json: the numbers in ${k} differ from the English`);
  if (covered.texts[l] !== fullHash(readFileSync(join(here, `src/text/${l}.json`)))) wrong.push(`${l}.json changed after the fonts were cut: run site/tools/fonts.py`);
}
// Public counts stay rounded, and no group is small enough to point to someone.
const rounded = [[1000, [numbers.signed_up, numbers.card_approved, numbers.card_received]], [100, numbers.districts.flatMap((d) => d.slice(1))], [10, [...numbers.months.map((m) => m[1]), numbers.before, numbers.unknown]]];
for (const [step, list] of rounded) for (const x of list) if (x % step || x < 10) wrong.push(`numbers.json: ${x} is not rounded down to ${step}`);
const [year, month, day] = numbers.counted_on.split('-').map(Number);
for (const l of codes) if (figures(text[l].num_p) !== [day, year].sort().join() || figures(text[l].month_p) !== [2025, numbers.before, numbers.unknown].map(String).sort().join()) wrong.push(`${l}.json: num_p or month_p does not match numbers.json`);
if (wrong.length) { console.error(wrong.join('\n')); process.exit(1); }

rmSync(dist, { recursive: true, force: true });
let css = read('src/site.css'); const js = read('src/site.js'), fonts = {};
for (const f of readdirSync(join(here, 'src/assets/fonts')).filter((x) => x.endsWith('.woff2'))) {
  const data = readFileSync(join(here, 'src/assets/fonts', f)); fonts[f] = { data, path: `/assets/${f.slice(0, -6)}-${hash(data)}.woff2` };
  css = css.replaceAll(`"/fonts/${f}"`, `"${fonts[f].path}"`); out(fonts[f].path, data);
}
// Pictures are files of their own. Pages name them /pictures/<name>.svg, and they are served under a name that changes with the drawing.
const drawn = Object.fromEntries(Object.entries(pictures).map(([n, [w, h, d]]) => { const f = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${w} ${h}">${d}</svg>`, path = `/assets/${n}-${hash(f)}.svg`; out(path, f); return [n, path]; }));
const place = (html) => html.replace(/\/pictures\/([a-z]+)\.svg/g, (m, n) => drawn[n]);
const cssPath = `/assets/site-${hash(css)}.css`, jsPath = `/assets/site-${hash(js)}.js`;

// Recordings, for languages that phones cannot speak: src/audio/<language>/<page>.mp3
let recordings = 0;
const audio = (l, page) => { const f = join(here, 'src/audio', l, `${page}.mp3`); if (!existsSync(f)) return ''; const d = readFileSync(f), p = `/assets/${l}-${page}-${hash(d)}.mp3`; out(p, d); recordings++; return ` data-audio="${p}"`; };

const LANG_ICON = '<svg viewBox="0 0 32 32" aria-hidden="true"><path fill="none" stroke="currentColor" stroke-width="2.4" d="M16 3c-8 7-8 19 0 26 8-7 8-19 0-26zM3.600 11.500h24.800M3.600 20.500h24.800"/><circle cx="16" cy="16" r="13" fill="none" stroke="currentColor" stroke-width="2.4"/></svg>';
const names = (page, current) => `<div class="names">${codes.map((l) => `<a href="/${l}/${page}" lang="${l}"${langs[l].rtl ? ' dir="rtl"' : ''}${l === current ? ' aria-current="true"' : ''}>${langs[l].name}</a>`).join('')}</div>`;
const listen = (label) => `<button class="listen" type="button" aria-pressed="false" hidden>${speaker}${stopper}<span>${esc(label)}</span></button>`;
const attrs = (l) => `lang="${l}"${langs[l].rtl ? ' dir="rtl"' : ' dir="ltr"'} data-voices="${langs[l].voices.join(' ')}" data-listen="${esc(text[l].listen)}" data-stop="${esc(text[l].stop)}"`;
const MENU = [['register', 'm_register'], ['renew', 'm_renew'], ['benefits', 'm_benefits'], ['help', 'm_help']];
const head = (l, page, strip) => { const t = text[l]; return `<a class="skip" href="#main">${esc(t.skip)}</a>
<div class="notgov"><div class="wrap">${esc(t.notgov)}</div></div>
<header><div class="wrap bar">
<a class="brand" href="/${l}/">${mark()}${langs[l].brand}</a>
<nav class="menu" aria-label="${esc(t.need_h)}">${MENU.map(([p, k]) => `<a href="/${l}/${p}"${p === page ? ' aria-current="page"' : ''}>${esc(t[k])}</a>`).join('')}</nav>
${strip ? '' : `<details class="lang"><summary>${LANG_ICON}<span>${langs[l].name}</span></summary>${names(page, l)}</details>`}
</div>${strip ? `<div class="strip">${names(page)}</div>` : ''}</header>${langs[l].reviewed ? '' : `
<div class="checking"><div class="wrap">${esc(t.checking)}</div></div>`}`; };
const foot = (l) => { const t = text[l]; return `<footer><div class="wrap">
<a class="brand" href="/${l}/">${mark('#fff')}${langs[l].brand}</a>
<p>${esc(t.notgov)}</p>
<ul>${[['about', 'm_about'], ['numbers', 'm_numbers'], ['privacy', 'm_privacy'], ['help', 'm_help'], ['sign-in', 'm_signin']].map(([p, k]) => `<li><a href="/${l}/${p}">${esc(t[k])}</a></li>`).join('')}</ul>
</div></footer>`; };

const doc = (o) => place(page_(o));
const page_ = ({ l, title, about, path, page, noindex, jump, body, font, sound = '' }) => `<!doctype html>
<html ${attrs(l)}${sound}${jump === undefined ? '' : ` data-jump="${jump}"`}>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${esc(title)}</title>
<meta name="description" content="${esc(about)}">
${noindex ? '<meta name="robots" content="noindex">' : `<link rel="canonical" href="${c.origin}${path}">
${codes.map((x) => `<link rel="alternate" hreflang="${x}" href="${c.origin}/${x}/${page}">`).join('')}<link rel="alternate" hreflang="x-default" href="${c.origin}/${page === 'privacy' ? 'privacy' : page ? `en/${page}` : ''}">`}
<meta property="og:title" content="${esc(title)}">
<meta property="og:description" content="${esc(about)}">
<meta property="og:type" content="website">
<meta property="og:image" content="${c.origin}/share.png">
<meta name="theme-color" content="#06343e">
<link rel="icon" href="/favicon.svg" type="image/svg+xml">
${font ? `<link rel="preload" href="${fonts[`${font}.woff2`].path}" as="font" type="font/woff2" crossorigin>\n` : ''}<link rel="stylesheet" href="${cssPath}">
<script src="${jsPath}"></script>
</head>
${body}
</html>
`;

const built = {}, urls = [];
for (const l of codes) {
  const t = text[l], pages = built[l] = site(l, t, c, text.hi, numbers);
  for (const [name, p] of Object.entries(pages)) {
    const page = name === 'home' ? '' : name, title = name === 'home' ? `${langs[l].brand}: ${t.home_title}` : `${t[p.title]} | ${langs[l].brand}`;
    const make = (extra) => doc({ l, page, title, about: t[p.about], path: `/${l}/${page}`, noindex: p.noindex, font: langs[l].font, sound: audio(l, name), ...extra,
      body: `<body>\n${head(l, page, extra.strip)}\n<main id="main">${p.body}\n</main>\n${foot(l)}\n${listen(t.listen)}\n</body>` });
    out(`${l}/${page || 'index'}.html`, make({}));
    if (!p.noindex) urls.push(`/${l}/${page}`);
    // The Play listing and the invite SMS use these two short addresses.
    if (l === 'en' && (name === 'privacy' || name === 'join')) out(`${name}.html`, make({ jump: name, strip: true }));
  }
}

// The first thing people see: the languages, each in its own letters.
const saying = (lost) => `<div class="names">${codes.map((l) => `<a href="/${l}/" lang="${l}"${langs[l].rtl ? ' dir="rtl"' : ''}><span data-say data-voices="${langs[l].voices[0]}${l === 'en' ? ' en' : ''}">${langs[l].name}</span>${lost ? `<small>${esc(text[l].nf_h)}</small>` : ''}</a>`).join('')}</div>`;
const picker = (lost) => `<main id="main" class="pick"><div class="wrap"><p class="brand">${mark('#06343e', '#fff')}Ankita</p>${saying(lost)}</div><div class="stage">${scene()}</div><p class="plain">${esc(text.en.notgov)}</p></main>`;
out('index.html', doc({ l: 'en', page: '', title: `Ankita: ${text.en.home_title}`, about: text.en.home_p, path: '/', jump: '', body: `<body>\n${picker()}\n${listen('Listen')}\n</body>` }));
out('404.html', doc({ l: 'en', page: '', title: `${text.en.nf_h} | Ankita`, about: text.en.nf_h, noindex: true, body: `<body>\n${picker(true)}\n</body>` }));

out(cssPath, css); out(jsPath, js); out('favicon.svg', icon());
cpSync(join(here, 'src/assets/share.png'), join(dist, 'share.png'));
out('robots.txt', `User-agent: *\nAllow: /\nSitemap: ${c.origin}/sitemap.xml\n`);
out('sitemap.xml', `<?xml version="1.0" encoding="UTF-8"?>\n<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">\n${['/', ...urls].map((u) => `<url><loc>${c.origin}${u}</loc></url>`).join('\n')}\n</urlset>\n`);
out('_headers', `/*
  Content-Security-Policy: default-src 'none'; style-src 'self'; script-src 'self'; img-src 'self'; font-src 'self';${recordings ? " media-src 'self';" : ''} base-uri 'none'; form-action 'none'; frame-ancestors 'none'
  X-Content-Type-Options: nosniff
  Referrer-Policy: no-referrer
  Permissions-Policy: camera=(), microphone=(), geolocation=()
  Strict-Transport-Security: max-age=31536000
/assets/*
  Cache-Control: public, max-age=31536000, immutable
`);

// One-file preview: every page in every language behind #names, for a private review link.
const local = (h) => h.replace(/<img class="([^"]*)" src="\/pictures\/([a-z]+)\.svg"[^>]*>/g, (m, cls, n) => `<svg class="${cls}" viewBox="0 0 ${pictures[n][0]} ${pictures[n][1]}" width="${pictures[n][0]}" height="${pictures[n][1]}"${n.startsWith('scene') ? ` preserveAspectRatio="${n === 'scene' ? 'xMax' : 'xMin'}YMax slice"` : ''} aria-hidden="true"><use href="#picture-${n}"/></svg>`)
  .replace(/href="\/([a-z]{2,3})\/([a-z-]*)"/g, (m, l, p) => `href="#${l}-${p || 'home'}"`).replace(/ id="[^"]*"/g, '').replace(/href="#main"/g, 'href="#"');
const inline = Object.entries(fonts).reduce((s, [, f]) => s.replaceAll(`"${f.path}"`, `"data:font/woff2;base64,${f.data.toString('base64')}"`), css);
const preview = `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>ankita.support preview</title>
<meta name="claude:search" content="Preview of the ankita.support website: labour card help for construction workers in Telangana, in Telugu, Hindi, Urdu, Odia, Bhojpuri, Kannada, Tamil and English, with pictures and a listen button.">
<style>${inline}
[data-page][hidden], [data-lang][hidden] { display: none }</style>
<script>${js}</script>
</head>
<body>
<svg width="0" height="0" style="position:absolute" aria-hidden="true"><defs>${Object.entries(pictures).map(([n, p]) => `<g id="picture-${n}">${p[2]}</g>`).join('')}<pattern id="hatch" width="6" height="6" patternUnits="userSpaceOnUse" patternTransform="rotate(45)"><rect width="2" height="6" fill="#0b5563"/></pattern></defs></svg>
<div data-lang="start" lang="en" data-voices="en-in en"><div data-page="start">${local(picker())}</div></div>
${codes.map((l) => `<div data-lang="${l}" ${attrs(l)} hidden>
${local(head(l, ''))}
<main>${Object.entries(built[l]).map(([n, p]) => `<div data-page="${l}-${n}" hidden>${local(p.body)}</div>`).join('\n')}</main>
${local(foot(l))}
</div>`).join('\n')}
${listen('Listen')}
<script>
(function () {
  var pages = [].slice.call(document.querySelectorAll('[data-page]')), groups = [].slice.call(document.querySelectorAll('[data-lang]'));
  function go() {
    var k = location.hash.slice(1); if (!pages.some(function (e) { return e.dataset.page === k; })) k = 'start';
    var l = k.split('-')[0], p = k.slice(l.length + 1);
    dispatchEvent(new Event('ankita:page'));
    groups.forEach(function (g) { g.hidden = g.dataset.lang !== l; });
    pages.forEach(function (e) { e.hidden = e.dataset.page !== k; });
    var g = groups.filter(function (x) { return !x.hidden; })[0];
    [].forEach.call(g.querySelectorAll('.menu a'), function (a) { if (a.getAttribute('href') === '#' + k) a.setAttribute('aria-current', 'page'); else a.removeAttribute('aria-current'); });
    [].forEach.call(g.querySelectorAll('details .names a'), function (a) { a.setAttribute('href', '#' + a.getAttribute('lang') + '-' + p); });
    [].forEach.call(g.querySelectorAll('details'), function (d) { d.open = false; });
    scrollTo({ top: 0, behavior: 'instant' });
    dispatchEvent(new Event('ankita:page'));
  }
  addEventListener('hashchange', go); if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', go); else go();
})();
</script>
</body>
</html>
`;
mkdirSync(join(here, 'preview'), { recursive: true }); writeFileSync(join(here, 'preview/index.html'), preview);

const missing = Object.entries({ ...c.ngo, ...Object.fromEntries(Object.entries(c.grievance).map(([a, b]) => [`grievance ${a}`, b])) }).filter(([, v]) => !v).map(([k]) => k);
console.log(`${urls.length + 5} pages. Preview ${(preview.length / 1e6).toFixed(1)} MB.`);
if (missing.length) console.log(`Still empty in site.config.json: ${missing.join(', ')}`);
if (!c.privacy.approved) console.log('Privacy notice is marked as a draft.');
const waiting = codes.filter((l) => !langs[l].reviewed); if (waiting.length) console.log(`Not yet checked by a native speaker: ${waiting.join(', ')}`);
