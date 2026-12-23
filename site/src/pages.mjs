// The pages. Words live in src/text/<language>.json; this file only decides what goes where.
// Every line that the Listen button should read is made with say().
import { pic, scene, arrow } from './art.mjs';

const esc = (s) => String(s).replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;');
const BOARD = { free: ['1800 3070 8787', '180030708787'], office: [['040 2344 7738', '04023447738'], ['040 2344 7739', '04023447739']], web: 'https://tbocwwb.telangana.gov.in',
  address: ['Telangana Building and Other Construction Workers Welfare Board', '1-1-18/73, T. Anjaiah Karmika Samkshema Bhavan', 'RTC X Roads, Chikkadpally', 'Hyderabad 500020'] };

/** Everything a page needs in one language. `hi` is read aloud for Urdu on phones that have no Urdu voice. */
export function site(lang, t, c, hi) {
  const say = (tag, k, cls = '') => `<${tag}${cls ? ` class="${cls}"` : ''} data-say${lang === 'ur' ? ` data-hi="${esc(hi[k])}"` : ''}>${esc(t[k])}</${tag}>`;
  const to = (page) => `/${lang}/${page}`;
  const num = (label, tel) => `<a class="tel" href="tel:${tel}"><bdi>${label}</bdi></a>`;
  const digits = (s) => `<span class="ear" data-say="${s.replace(/\D/g, '').split('').join(' ')}"></span>`;
  // picture, short heading, short line
  const row = ([p, h, d, extra = '']) => `<li>${pic(p)}<div>${say('h3', h)}${d ? say('p', d) : ''}${extra}</div></li>`;
  const rows = (items, cls = '') => `<ul class="rows ${cls}">${items.map(row).join('')}</ul>`;
  const grid = (items, cls = '') => `<ul class="grid ${cls}">${items.map(([p, k]) => `<li>${pic(p)}${say('span', k)}</li>`).join('')}</ul>`;
  const steps = (items) => `<ol class="steps">${items.map(([p, h, d], i) => `<li><div class="tread">${pic(p)}<b>${i + 1}</b></div><div>${say('h3', h)}${say('p', d)}</div></li>`).join('')}</ol>`;
  const h2 = (k) => say('h2', k);
  const sect = (body, cls = '') => `<section${cls ? ` class="${cls}"` : ''}><div class="wrap">${body}</div></section>`;
  const top = (p, h, d, cls = '', extra = '') => `<section class="top ${cls}"><div class="wrap">${pic(p)}<div>${say('h1', h)}${d ? say('p', d, 'lede') : ''}${extra}</div></div></section>`;

  const needs = [['register', 'need_register', 'register'], ['renew', 'need_renew', 'renew'], ['benefits', 'need_benefits', 'benefits'], ['help', 'need_help', 'help'], ['accident', 'need_accident', 'accident']];
  const tiles = (skip) => `<nav class="need" aria-label="${esc(t.need_h)}">${needs.filter((n) => n[2] !== skip).map(([p, k, page]) => `<a class="n-${page}" href="${to(page)}">${pic(p)}${say('span', k)}</a>`).join('')}</nav>`;
  const again = (skip) => sect(`${h2('need_h')}${tiles(skip)}`, 'again');
  const cheats = sect(`${h2('cheat_h')}<ul class="grid three">${[['secret', 'cheat1'], ['receipt', 'cheat2'], ['cheat', 'cheat3']].map(([p, k]) => `<li>${pic(p)}${say('span', k)}</li>`).join('')}</ul>`, 'cheats');
  const cardSteps = steps([['form', 's1', 's1p'], ['agree', 's2', 's2p'], ['board', 's3', 's3p'], ['card', 's4', 's4p']]);
  const fee = (list) => `<div class="fees">${list.map(([n, k]) => `<p>${say('span', k)}<strong data-say="${n}"><bdi>₹${n}</bdi></strong></p>`).join('')}</div>`;
  const opened = (d) => c.doors[d].open && c.doors[d].url;
  // `w` tells how the app signs in; for field workers that is not how the web does it, so the line goes when the web door opens.
  const door = (d, p, h, w) => `<li>${pic(p)}${say('h2', h)}${opened(d) && d === 'tech' ? '' : say('p', w)}${opened(d) ? `<a class="btn" href="${esc(c.doors[d].url.replace('{lang}', lang))}">${esc(t.m_signin)}</a>` : say('p', 'notopen', 'shut')}</li>`;
  const points = (keys) => `<ul class="points">${keys.map((k) => say('li', k)).join('')}</ul>`;
  const part = (p, h, body) => `<section class="part"><div class="wrap">${pic(p)}<div>${h2(h)}${body}</div></div></section>`;

  const ngo = c.ngo, comp = c.grievance;
  const us = ngo.phone || ngo.whatsapp
    ? [ngo.phone && num(esc(ngo.phone), ngo.phone.replace(/[^+\d]/g, '')), ngo.whatsapp && `<a class="tel" href="https://wa.me/${ngo.whatsapp.replace(/\D/g, '')}">WhatsApp</a>`, ngo.hours && `<p>${esc(ngo.hours)}</p>`].filter(Boolean).join('')
    : say('p', 'help_us_wait', 'soon');
  const who = ngo.legalName ? `<p class="soft"><strong>${esc(ngo.legalName)}</strong>${ngo.address ? `<br>${esc(ngo.address)}` : ''}</p>` : say('p', 'about_wait', 'soon');

  const pages = {
    home: { title: 'home_title', about: 'home_p', body: `
<section class="hero"><div class="wrap"><div class="words">${say('h1', 'home_h')}${say('p', 'home_p', 'lede')}${Object.values(c.doors).some((d) => d.open) ? '' : say('p', 'home_ready', 'ready')}</div></div><div class="stage">${scene()}</div></section>
${sect(`${h2('need_h')}${tiles()}`, 'first')}
${sect(`${h2('for_h')}${grid([['mason', 't_mason'], ['carpenter', 't_carpenter'], ['painter', 't_painter'], ['electrician', 't_electrician'], ['plumber', 't_plumber'], ['labourer', 't_labourer']], 'six')}${say('p', 'for_p', 'soft')}`, 'mist')}
${sect(`${h2('how_h')}${cardSteps}<a class="btn" href="${to('register')}">${esc(t.more)}${arrow}</a>`)}
${cheats}` },

    register: { title: 'reg_h', about: 'reg_p', body: `
${top('register', 'reg_h', 'reg_p')}
${sect(`${h2('who_h')}${rows([['worker', 'w_age'], ['calendar', 'w_days'], ['place', 'w_place']], 'three')}`)}
${sect(`${h2('papers_h')}${grid([['photos', 'p_photo'], ['aadhaar', 'p_aadhaar'], ['ration', 'p_ration'], ['voter', 'p_voter'], ['bank', 'p_bank'], ['family', 'p_family']], 'six')}<div class="notes">${say('p', 'p_copy', 'strong')}${say('p', 'p_missing')}</div>`, 'mist')}
${part('nominee', 'nom_h', say('p', 'nom_p'))}
${sect(`<div class="two"><div>${h2('fee_h')}${say('p', 'fee_p')}</div>${fee([[62, 'fee1'], [110, 'fee5']])}</div>`, 'gold')}
${sect(`${h2('how_h')}${cardSteps}${say('p', 'self', 'soft')}`)}
${cheats}${again('register')}` },

    renew: { title: 'ren_h', about: 'ren_p', body: `
${top('renew', 'ren_h', 'ren_p')}
${sect(steps([['calendar', 'r1', 'r1p'], ['pay', 'r2', 'r2p'], ['receipt', 'r3', 'r3p']]))}
${part('late', 'r_late', '')}
${cheats}${again('renew')}` },

    benefits: { title: 'ben_h', about: 'ben_p', body: `
${top('benefits', 'ben_h', 'ben_p', 'gold')}
${[['g_family', [['marriage', 'b_marriage'], ['birth', 'b_birth']]], ['g_hurt', [['hospital', 'b_hospital'], ['disability', 'b_disability'], ['aids', 'b_aids']]], ['g_death', [['death', 'b_death'], ['funeral', 'b_funeral']]], ['g_later', [['training', 'b_training'], ['pension', 'b_pension']]]]
    .map(([g, list], i) => sect(`${h2(g)}${rows(list.map(([p, k]) => [p, k, `${k}_p`]), 'pair')}`, i % 2 ? 'mist' : '')).join('\n')}
${sect(`<div class="notes">${say('p', 'nocard', 'strong')}${say('p', 'amount')}${say('p', 'wait')}</div>`)}
${cheats}${again('benefits')}` },

    accident: { title: 'acc_h', about: 'acc_call_p', body: `
${top('accident', 'acc_h', '', 'brick', `<a class="call" href="tel:112">${pic('phonecall')}${say('span', 'acc_call')}</a>${say('p', 'acc_call_p', 'lede')}`)}
${sect(steps([['clinic', 'a1', 'a1p'], ['police', 'a2', 'a2p'], ['papers', 'a3', 'a3p'], ['board', 'a4', 'a4p']]))}
${part('nominee', 'acc_who', '')}
${sect(`${h2('help_board')}<p>${say('span', 'help_office')}</p>${BOARD.office.map((n) => num(...n)).join('')}<p>${say('span', 'help_free')}</p>${num(...BOARD.free)}`, 'mist')}
${again('accident')}` },

    help: { title: 'help_h', about: 'help_board_p', body: `
${top('help', 'help_h')}
${sect(`<ul class="rows contacts">
<li>${pic('worker')}<div>${say('h2', 'help_us')}${us}</div></li>
<li>${pic('board')}<div>${say('h2', 'help_board')}${say('p', 'help_board_p')}
<p>${say('span', 'help_office')}</p>${BOARD.office.map((n) => num(...n)).join('')}
<p>${say('span', 'help_free')}</p>${num(...BOARD.free)}${digits(BOARD.free[1])}
<address lang="en" dir="ltr">${BOARD.address.join('<br>')}</address>
<a class="out" href="${BOARD.web}" rel="noopener">${pic('web')}${say('span', 'help_web')}</a></div></li>
</ul>`)}
${sect(`<ul class="quick"><li class="red"><a href="tel:112">${pic('accident')}${say('span', 'help_112')}<b data-say="1 1 2">112</b></a></li><li><a href="tel:181">${pic('woman')}${say('span', 'help_181')}<b data-say="1 8 1">181</b></a></li><li><a href="tel:1930">${pic('cheat')}${say('span', 'help_1930')}<b data-say="1 9 3 0">1930</b></a></li></ul>`, 'mist')}
${part('complaint', 'help_complaint', comp.name ? `<p>${esc(comp.name)}</p>${comp.phone ? num(esc(comp.phone), comp.phone.replace(/[^+\d]/g, '')) : ''}${comp.email ? `<p><bdi>${esc(comp.email)}</bdi></p>` : ''}` : say('p', 'help_complaint_wait', 'soon'))}
${again('help')}` },

    about: { title: 'about_h', about: 'about_p', body: `
${top('family', 'about_h', 'about_p')}
${sect(`<div class="two even"><div>${h2('do_h')}${rows([['form', 'do1'], ['calendar', 'do2'], ['benefits', 'do3']])}</div><div>${h2('only_h')}${rows([['card', 'only1'], ['agree', 'only2'], ['pay', 'only3']])}</div></div>`)}
${sect(who, 'mist')}
${again()}` },

    'sign-in': { title: 'sign_h', about: Object.keys(c.doors).some(opened) ? 'home_p' : 'sign_wait', body: `
${top('secret', 'sign_h', Object.keys(c.doors).some(opened) ? '' : 'sign_wait')}
${sect(`<ul class="doors">${door('worker', 'worker', 'd_worker', 'd_worker_p')}${door('tech', 'field', 'd_field', 'd_field_p')}${door('admin', 'desk', 'd_office', 'd_office_p')}</ul>${say('p', 'sign_cheat', 'strong')}`)}
${again()}` },

    join: { title: 'join_h', about: 'join_p', noindex: true, body: `
${top('field', 'join_h', 'join_p')}
${sect(`${steps([['getapp', 'j1', 'j1p'], ['sms', 'j2', 'j2p'], ['code', 'j3', 'j3p'], ['finger', 'j4', 'j4p']])}${say('p', 'join_no', 'soft')}`)}` },

    privacy: { title: 'pv_h', about: 'pv1', body: `
${top('secret', 'pv_h')}
${c.privacy.approved ? `<div class="wrap"><p class="soft">${esc(c.privacy.updated)}</p></div>` : sect(say('p', 'pv_draft', 'strong'), 'gold slim')}
${sect(rows([['card', 'pv1'], ['nosale', 'pv2'], ['bin', 'pv3']], 'three'))}
${part('web', 'web_h', say('p', 'web_p'))}
${part('worker', 'wk_h', points(['wk1', 'wk2', 'wk3', 'wk4', 'wk5', 'wk6', 'wk7', 'wk8', 'wk9', 'wk10']) + say('p', 'wk_mic') + say('p', 'wk_loc'))}
${part('field', 'ft_h', points(['ft1', 'ft2', 'ft3', 'ft4']))}
${part('list', 'why_h', points(['why1', 'why2', 'why3', 'why4']))}
${part('eye', 'see_h', points(['see1', 'see2', 'see3', 'see4', 'see5']))}
${part('secret', 'lock_h', say('p', 'lock_p'))}
${part('calendar', 'keep_h', points(['keep1', 'keep2', 'keep3']))}
${part('stop', 'stop_h', ['stop1', 'stop2', 'stop3'].map((k) => say('p', k)).join(''))}
${part('bin', 'del_h', ['del1', 'del2', 'del3'].map((k) => say('p', k)).join(''))}
${part('agree', 'rights_h', ['rights_p', 'rights2'].map((k) => say('p', k)).join(''))}
${part('family', 'child_h', say('p', 'child_p'))}
${part('sms', 'change_h', say('p', 'change_p'))}` },
  };
  return pages;
}
