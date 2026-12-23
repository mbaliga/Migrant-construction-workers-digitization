// Ankita's drawings: the stepladder mark, the big home picture and one picture for each thing the site says.
// The pictures are drawn in ../art and arrive here ready-made, in pictures.json.
import { readFileSync } from 'node:fs';
const prints = JSON.parse(readFileSync(new URL('pictures.json', import.meta.url), 'utf8'));
const P = '#0b5563', M = '#ffb71b';

/* The mark: the A of Ankita is a stepladder, the thing a worker stands on to reach further. The top step is marigold. */
export const mark = (leg = P, step = M, size = 40) => `<svg class="mark" viewBox="0 0 48 48" width="${size}" height="${size}" aria-hidden="true">${markPaths(leg, step)}</svg>`;
export const markPaths = (leg, step) => `<path fill="${leg}" d="M17 4h14l15 40H35.5L24 12.2 12.5 44H2z"/><path fill="${leg}" d="M12 31.5h24v6H12z"/><path fill="${step}" d="M16.5 20h15v6h-15z"/>`;
export const icon = () => `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="12" fill="${P}"/><g transform="translate(9 8.5) scale(.96)">${markPaths('#fff', M)}</g></svg>`;

/** Each picture is a file of its own: the phone fetches it once and keeps it for every page. */
export const pictures = Object.fromEntries(Object.entries(prints).map(([n, d]) => [n, Array.isArray(d) ? d : [...(n.startsWith('scene') ? [1800, 540] : [256, 256]), d]]));
export const pic = (name, cls = '') => { if (!pictures[name]) throw new Error(`no picture called ${name}`); return `<img class="pic${name.endsWith('clear') ? ' clear' : ''}${cls ? ' ' + cls : ''}" src="/pictures/${name}.svg" width="${pictures[name][0]}" height="${pictures[name][1]}" alt="" loading="lazy">`; };
export const speaker = '<svg viewBox="0 0 24 24" width="28" height="28" aria-hidden="true"><path fill="currentColor" d="M3 9h4.5L13 4v16l-5.5-5H3z"/><path fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" d="M16.5 8.5a5 5 0 0 1 0 7M19 5.5a9.2 9.2 0 0 1 0 13"/></svg>';
export const stopper = '<svg viewBox="0 0 24 24" width="28" height="28" aria-hidden="true"><path fill="currentColor" d="M5 5h14v14H5z"/></svg>';
export const arrow = '<svg class="go" viewBox="0 0 24 24" width="24" height="24" aria-hidden="true"><path fill="none" stroke="currentColor" stroke-width="3" stroke-linecap="round" stroke-linejoin="round" d="M8 4l8 8-8 8"/></svg>';

/** The big picture. A phone shows the end half of it. Urdu gets it the other way round, so that the words still have room. */
export const scene = (rtl) => `<img class="scene" src="/pictures/${rtl ? 'scenertl' : 'scene'}.svg" width="1800" height="540" alt="">`;
