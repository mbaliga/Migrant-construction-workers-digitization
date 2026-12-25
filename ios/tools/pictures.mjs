// Turns the brand's drawings (site/src/art.mjs) into the app's asset catalogue, so the app and the website always show the same picture.
//   npm install --no-save @resvg/resvg-js && node ios/tools/pictures.mjs
import { mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { crc32, deflateSync } from 'node:zlib';
import { pictures, markPaths } from '../../site/src/art.mjs';
const { Resvg } = createRequire(process.cwd() + '/')('@resvg/resvg-js');

const out = new URL('../Ankita/Assets.xcassets/', import.meta.url);
// The rule in site/BRAND.md: a picture has its colour square only where it is a tile of its own in a grid or a list. Everywhere else it stands straight on the page.
const TILES = 'marriage birth training pension death accident funeral hospital disability aids woman cheat nominee family renew place agree web benefits form help'.split(' ');
const STRAIGHT = 'sms code secret card benefits form register help renew calendar nominee family agree list place board pay complaint stop field'.split(' ');
const json = (dir, body) => { mkdirSync(new URL(dir, out), { recursive: true }); writeFileSync(new URL(dir + 'Contents.json', out), JSON.stringify({ ...body, info: { author: 'xcode', version: 1 } }, null, 2) + '\n'); };
const png = (svg, width) => new Resvg(svg, { fitTo: { mode: 'width', value: width } }).render().asPng();
const svg = (w, h, body) => `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${w} ${h}">${body}</svg>`;
const image = (name, data) => {
  json(`${name}.imageset/`, { images: [{ idiom: 'universal', filename: `${name}.png`, scale: '3x' }] });
  writeFileSync(new URL(`${name}.imageset/${name}.png`, out), data);
};

rmSync(out, { recursive: true, force: true });
json('', {});
const picture = (asset, name, longest) => {
  if (!pictures[name]) throw new Error('no picture called ' + name);
  const [w, h, body] = pictures[name];
  image(asset, png(svg(w, h, body), Math.round(w * longest / Math.max(w, h))));
};
for (const name of TILES) picture('tile-' + name, name, 540); // up to 180 points at 3x
for (const name of STRAIGHT) picture('p-' + name, name + 'clear', 390);
image('scene', png(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="900 0 900 540">${pictures.scene[2]}</svg>`, 1320)); // the end half, as the website shows it on a phone
const P = '#0b5563', D = '#06343e', M = '#ffb71b';
image('mark', png(svg(48, 48, markPaths(P, M)), 288));
image('mark-deep', png(svg(48, 48, markPaths(D, '#ffffff')), 288));
image('mark-white', png(svg(48, 48, markPaths('#ffffff', M)), 288));

// The icon has no rounded corners of its own: iOS cuts them. Dark and tinted versions are for the phone's own home screen settings.
// Apple refuses an icon with see-through pixels, so it is written as plain RGB.
const rgb = (svgText, width) => {
  const { width: w, height: h, pixels } = new Resvg(svgText, { fitTo: { mode: 'width', value: width } }).render();
  const raw = Buffer.alloc((w * 3 + 1) * h);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) for (let c = 0; c < 3; c++) raw[y * (w * 3 + 1) + 1 + x * 3 + c] = pixels[(y * w + x) * 4 + c];
  const chunk = (type, data) => { const b = Buffer.alloc(12 + data.length); b.writeUInt32BE(data.length); b.write(type, 4); data.copy(b, 8); b.writeUInt32BE(crc32(b.subarray(4, 8 + data.length)), 8 + data.length); return b; };
  const head = Buffer.alloc(13); head.writeUInt32BE(w); head.writeUInt32BE(h, 4); head[8] = 8; head[9] = 2;
  return Buffer.concat([Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]), chunk('IHDR', head), chunk('IDAT', deflateSync(raw, { level: 9 })), chunk('IEND', Buffer.alloc(0))]);
};
const icon = (ground, leg, step) => rgb(svg(64, 64, `<rect width="64" height="64" fill="${ground}"/><g transform="translate(9.4 9) scale(.94)">${markPaths(leg, step)}</g>`), 1024);
json('AppIcon.appiconset/', { images: [
  { filename: 'icon.png', idiom: 'universal', platform: 'ios', size: '1024x1024' },
  { appearances: [{ appearance: 'luminosity', value: 'dark' }], filename: 'icon-dark.png', idiom: 'universal', platform: 'ios', size: '1024x1024' },
  { appearances: [{ appearance: 'luminosity', value: 'tinted' }], filename: 'icon-tinted.png', idiom: 'universal', platform: 'ios', size: '1024x1024' }] });
for (const [f, ...c] of [['icon', P, '#ffffff', M], ['icon-dark', D, '#ffffff', M], ['icon-tinted', '#000000', '#ffffff', '#9a9a9a']]) writeFileSync(new URL(`AppIcon.appiconset/${f}.png`, out), icon(...c));

for (const [name, hex] of Object.entries({ Sky: '#9fd8ea', AccentColor: P })) {
  const [red, green, blue] = [1, 3, 5].map((i) => '0x' + hex.slice(i, i + 2).toUpperCase());
  json(`${name}.colorset/`, { colors: [{ idiom: 'universal', color: { 'color-space': 'srgb', components: { alpha: '1.000', red, green, blue } } }] });
}
