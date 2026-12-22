// node site/build.mjs  -> site/dist (what Cloudflare serves) and site/preview/index.html (one file, for review)
// No dependencies.
import { mkdirSync, rmSync, writeFileSync, readFileSync, cpSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { pages } from './src/pages.mjs';
import { mark } from './src/wall.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const read = (p) => readFileSync(join(here, p), 'utf8');
const c = JSON.parse(read('site.config.json'));
const dist = join(here, 'dist'), out = (p, s) => { const f = join(dist, p); mkdirSync(dirname(f), { recursive: true }); writeFileSync(f, s); };
rmSync(dist, { recursive: true, force: true });

const hash = (s) => createHash('sha256').update(s).digest('hex').slice(0, 10);
const font = readFileSync(join(here, 'src/assets/inter.woff2'));
const fontPath = `/assets/inter-${hash(font)}.woff2`;
const css = read('src/site.css').replace('/assets/inter.woff2', fontPath);
const js = read('src/site.js');
const cssPath = `/assets/site-${hash(css)}.css`, jsPath = `/assets/site-${hash(js)}.js`;
const esc = (s) => s.replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;');

const NAV = pages.filter((p) => p.nav);
const header = (path) => `<a class="skip" href="#main">Skip to the page</a>
<header><div class="wrap">
  <a class="brand" href="/">${mark()}Ankita</a>
  <a class="btn" href="/sign-in">Sign in</a>
  <nav aria-label="Main">${NAV.map((p) => `<a href="${p.path}"${p.path === path ? ' aria-current="page"' : ''}>${p.nav}</a>`).join('')}</nav>
</div></header>`;
const footer = `<footer><div class="wrap">
  <p>${c.ngo.legalName ? `Ankita is run by ${esc(c.ngo.legalName)}, an NGO.` : 'Ankita is run by an NGO.'} It is not a government website, and it is not the welfare board.</p>
  <ul><li><a href="/privacy">Privacy notice</a></li><li><a href="/help">Help and contact</a></li></ul>
  <button class="theme" type="button" aria-label="Dark mode" aria-pressed="false"><i><b></b><b></b></i><span>Light</span></button>
</div></footer>`;

for (const p of pages) {
  const url = c.origin + (p.path === '/' ? '/' : p.path), title = p.path === '/' ? p.title : `${p.title} | Ankita`;
  const html = `<!doctype html>
<html lang="en" class="nojs">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${esc(title)}</title>
<meta name="description" content="${esc(p.description)}">
${p.noindex ? '<meta name="robots" content="noindex">' : `<link rel="canonical" href="${url}">`}
<meta property="og:title" content="${esc(title)}">
<meta property="og:description" content="${esc(p.description)}">
<meta property="og:type" content="website">
<meta property="og:image" content="${c.origin}/share.png">
<meta name="theme-color" content="#ffffff" media="(prefers-color-scheme: light)">
<meta name="theme-color" content="#121212" media="(prefers-color-scheme: dark)">
<link rel="icon" href="/favicon.svg" type="image/svg+xml">
<link rel="preload" href="${fontPath}" as="font" type="font/woff2" crossorigin>
<link rel="stylesheet" href="${cssPath}">
<script src="${jsPath}"></script>
</head>
<body>
${header(p.path)}
<main id="main">${p.body(c)}
</main>
${footer}
</body>
</html>
`;
  out(p.path === '/' ? 'index.html' : `${p.path.slice(1)}.html`, html);
}

out(cssPath, css); out(jsPath, js); out(fontPath, font);
out('favicon.svg', mark('#6b5be6', '#fff').replace('<svg ', '<svg xmlns="http://www.w3.org/2000/svg" '));
cpSync(join(here, 'src/assets/share.png'), join(dist, 'share.png'));
out('robots.txt', `User-agent: *\nAllow: /\nSitemap: ${c.origin}/sitemap.xml\n`);
out('sitemap.xml', `<?xml version="1.0" encoding="UTF-8"?>\n<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">\n${pages.filter((p) => !p.noindex).map((p) => `<url><loc>${c.origin}${p.path}</loc></url>`).join('\n')}\n</urlset>\n`);
out('_headers', `/*
  Content-Security-Policy: default-src 'none'; style-src 'self' 'unsafe-inline'; script-src 'self'; img-src 'self'; font-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'
  X-Content-Type-Options: nosniff
  Referrer-Policy: no-referrer
  Permissions-Policy: camera=(), microphone=(), geolocation=()
  Strict-Transport-Security: max-age=31536000
/assets/*
  Cache-Control: public, max-age=31536000, immutable
`);

// One-file preview: the same pages behind #names, for a private review link.
const shown = pages.filter((p) => p.path !== '/404'), key = (p) => (p.path === '/' ? 'home' : p.path.slice(1));
const local = (h) => h.replace(/href="\/([a-z0-9-]*)"/g, (m, k) => `href="#${k || 'home'}"`);
const preview = `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>ankita.support preview</title>
<meta name="claude:search" content="Preview of the ankita.support website, a welfare help site for construction and migrant workers in Telangana. Home, how to register, schemes, help, sign-in, field team invite and privacy pages in the Hyle look, light and dark.">
<style>${css.replace(`url("${fontPath}")`, `url("data:font/woff2;base64,${font.toString('base64')}")`)}
[data-page][hidden] { display: none }</style>
<script>${js}</script>
</head>
<body>
${local(header('')).replace('href="#main"', 'href="#home"')}
<main id="main">
${shown.map((p) => `<div data-page="${key(p)}"${p.path === '/' ? '' : ' hidden'}>${local(p.body(c)).replace(/ id="[^"]*"/g, '')}</div>`).join('\n')}
</main>
${local(footer)}
<script>
(function () {
  var all = [].slice.call(document.querySelectorAll('[data-page]'));
  function go() {
    var k = location.hash.slice(1) || 'home'; if (!all.some(function (e) { return e.dataset.page === k; })) k = 'home';
    all.forEach(function (e) { e.hidden = e.dataset.page !== k; });
    document.querySelectorAll('nav a').forEach(function (a) { if (a.getAttribute('href') === '#' + k) a.setAttribute('aria-current', 'page'); else a.removeAttribute('aria-current'); });
    scrollTo(0, 0);
  }
  addEventListener('hashchange', go); go();
})();
</script>
</body>
</html>
`;
mkdirSync(join(here, 'preview'), { recursive: true });
writeFileSync(join(here, 'preview/index.html'), preview);

const missing = [];
for (const [k, v] of Object.entries({ ...c.ngo, ...Object.fromEntries(Object.entries(c.grievance).map(([a, b]) => [`grievance ${a}`, b])) })) if (!v) missing.push(k);
if (missing.length) console.log(`Still empty in site.config.json: ${missing.join(', ')}`);
if (!c.privacy.approved) console.log('Privacy notice is marked as a draft.');
