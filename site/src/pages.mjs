// The pages. Words live in src/text/<language>.json; this file only decides what goes where.
// Every line that the Listen button should read is made with say().
import { pic, scene, arrow } from './art.mjs';

const esc = (s) => String(s).replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;');
const BOARD = { free: ['1800 3070 8787', '180030708787'], office: [['040 2344 7738', '04023447738'], ['040 2344 7739', '04023447739']], web: 'https://tbocwwb.telangana.gov.in',
  address: ['Telangana Building and Other Construction Workers Welfare Board', '1-1-18/73, T. Anjaiah Karmika Samkshema Bhavan', 'RTC X Roads, Chikkadpally', 'Hyderabad 500020'] };

/** Everything a page needs in one language. `hi` is read aloud for Urdu on phones that have no Urdu voice. */
export function site(lang, t, c, hi, n) {
  const say = (tag, k, cls = '') => `<${tag}${cls ? ` class="${cls}"` : ''} data-say${lang === 'ur' ? ` data-hi="${esc(hi[k])}"` : ''}>${esc(t[k])}</${tag}>`;
  const to = (page) => `/${lang}/${page}`;
  const num = (label, tel) => `<a class="tel" href="tel:${tel}"><bdi>${label}</bdi></a>`;
  const digits = (s) => `<span class="ear" data-say="${s.replace(/\D/g, '').split('').join(' ')}"></span>`;
  // picture, short heading, short line
  const row = ([p, h, d, extra = '']) => `<li>${pic(p)}<div>${say('h3', h)}${d ? say('p', d) : ''}${extra}</div></li>`;
  const rows = (items, cls = '') => `<ul class="rows ${cls}">${items.map(row).join('')}</ul>`;
  const grid = (items, cls = '') => `<ul class="grid ${cls}">${items.map(([p, k]) => `<li>${pic(p)}${say('span', k)}</li>`).join('')}</ul>`;
  const steps = (items) => `<ol class="steps">${items.map(([p, h, d], i) => `<li><div class="tread">${pic(`${p}clear`)}<b>${i + 1}</b></div><div>${say('h3', h)}${say('p', d)}</div></li>`).join('')}</ol>`;
  const h2 = (k) => say('h2', k);
  const sect = (body, cls = '') => `<section${cls ? ` class="${cls}"` : ''}><div class="wrap">${body}</div></section>`;
  const top = (p, h, d, cls = '', extra = '') => `<section class="top ${cls}"><div class="wrap">${pic(`${p}clear`)}<div>${say('h1', h)}${d ? say('p', d, 'lede') : ''}${extra}</div></div></section>`;

  const needs = [['register', 'need_register', 'register'], ['renew', 'need_renew', 'renew'], ['benefits', 'need_benefits', 'benefits'], ['help', 'need_help', 'help'], ['accident', 'need_accident', 'accident']];
  const tiles = (skip) => `<nav class="need" aria-label="${esc(t.need_h)}">${needs.filter((n) => n[2] !== skip).map(([p, k, page]) => `<a class="n-${page}" href="${to(page)}">${pic(p)}${say('span', k)}</a>`).join('')}</nav>`;
  const again = (skip) => sect(`${h2('need_h')}${tiles(skip)}`, 'again');
  // The alert: three sections of full colour, one warning in each. The colours and the slant are in site.css.
  const cheats = `<section class="alert"><div class="wrap">${h2('cheat_h')}</div><ul>${[['secret', 'cheat1'], ['receipt', 'cheat2'], ['cheat', 'cheat3']].map(([p, k]) => `<li>${pic(`${p}alertclear`)}${say('span', k)}</li>`).join('')}</ul></section>`;
  const cardSteps = steps([['form', 's1', 's1p'], ['agree', 's2', 's2p'], ['board', 's3', 's3p'], ['card', 's4', 's4p']]);
  const fee = (list) => `<div class="fees">${list.map(([n, k]) => `<p>${say('span', k)}<strong data-say="${n}"><bdi>₹${n}</bdi></strong></p>`).join('')}</div>`;
  const opened = (d) => c.doors[d].open && c.doors[d].url;
  // `w` tells how the app signs in; for field workers that is not how the web does it, so the line goes when the web door opens.
  const door = (d, p, h, w) => `<li>${pic(`${p}clear`)}${say('h2', h)}${opened(d) && d === 'tech' ? '' : say('p', w)}${opened(d) ? `<a class="btn" href="${esc(c.doors[d].url.replace('{lang}', lang))}">${esc(t.m_signin)}</a>` : say('p', 'notopen', 'shut')}</li>`;
  const points = (keys) => `<ul class="points">${keys.map((k) => say('li', k)).join('')}</ul>`;
  const part = (p, h, body) => `<section class="part"><div class="wrap">${pic(`${p}clear`)}<div>${h2(h)}${body}</div></div></section>`;

  // Public counts, from src/numbers.json. They are already rounded down, so every one of them is shown with a plus.
  const more = (x) => `${x.toLocaleString('en-US')}+`, pct = (x, of) => `${Math.round(x / of * 1e4) / 100}%`;
  const count = (x, plus = true) => `<strong class="big" data-count="${x}"${plus ? ' data-plus' : ''}><bdi>${plus ? more(x) : x}</bdi></strong>`;
  const figure = ([p, x, k, plus]) => `<li>${pic(`${p}clear`)}<p data-say="${esc(`${plus === false ? x : more(x)} ${t[k]}`)}"${lang === 'ur' ? ` data-hi="${esc(`${plus === false ? x : more(x)} ${hi[k]}`)}"` : ''}>${count(x, plus)}<span>${esc(t[k])}</span></p></li>`;
  const figuresList = `<ul class="figures">${[['worker', n.signed_up, 'n_signed'], ['card', n.card_approved, 'n_card'], ['place', n.districts.length, 'n_dist', false], ['benefits', n.benefits, 'n_ben', false]].map(figure).join('')}</ul>`;
  const strip = (all, part, max) => `<svg class="strip-bar" aria-hidden="true"><rect class="all" width="${pct(all, max)}" height="100%"/><rect class="lines" width="${pct(all, max)}" height="100%" fill="url(#hatch)"/>${part ? `<rect class="part-of" width="${pct(part, max)}" height="100%"/>` : ''}</svg>`;
  const table = (heads, body) => `<details class="table"><summary>${esc(t.as_table)}</summary><table><thead><tr>${heads.map((k) => `<th scope="col">${esc(t[k])}</th>`).join('')}</tr></thead><tbody>${body.map(([h, ...v]) => `<tr><th scope="row">${esc(h)}</th>${v.map((x) => `<td><bdi>${more(x)}</bdi></td>`).join('')}</tr>`).join('')}</tbody></table></details>`;
  const monthName = (m) => `${t[`mo_${+m.slice(5)}`]} ${m.slice(0, 4)}`, best = n.months.reduce((a, b, i, l) => (b[1] > l[a][1] ? i : a), 0), top3 = 3000, w = 100 / n.months.length;
  const months = () => `<figure class="months" tabindex="0" role="img" aria-label="${esc(`${t.month_h}. ${monthName(n.months[best][0])}: ${more(n.months[best][1])}`)}" data-names="${esc(n.months.map((m) => monthName(m[0])).join('|'))}" data-values="${n.months.map((m) => more(m[1])).join('|')}" data-at="${best}">
<p class="readout"><span>${esc(monthName(n.months[best][0]))}</span> <strong><bdi>${more(n.months[best][1])}</bdi></strong></p>
<svg aria-hidden="true">${[1000, 2000].map((y) => `<line x2="100%" y1="${pct(top3 - y, top3)}" y2="${pct(top3 - y, top3)}"/><text x="0" y="${pct(top3 - y, top3)}" dy="-5">${y.toLocaleString('en-US')}</text>`).join('')}<line class="ground" x2="100%" y1="100%" y2="100%"/>
${n.months.map(([m, v], i) => { const at = `x="${pct(i + .1, n.months.length)}" width="${(w * .8).toFixed(2)}%" y="${pct(top3 - v, top3)}" height="${pct(v, top3)}"`; return m === n.counted_on.slice(0, 7) ? `<g${i === best ? ' class="on"' : ''}><rect class="all" ${at}/><rect ${at} fill="url(#hatch)"/></g>` : `<g${i === best ? ' class="on"' : ''}><rect ${at}/></g>`; }).join('')}</svg>
<div class="ticks" aria-hidden="true">${n.months.filter((m) => /-0[17]$/.test(m[0])).map(([m]) => `<span>${esc(t[`mo_${+m.slice(5)}`])}<br>${m.slice(0, 4)}</span>`).join('')}</div></figure>`;
  const hatch = '<svg class="defs" width="0" height="0" aria-hidden="true"><defs><pattern id="hatch" width="6" height="6" patternUnits="userSpaceOnUse" patternTransform="rotate(45)"><rect width="2" height="6" fill="#0b5563"/></pattern></defs></svg>';
  const key = (cls, k) => `<span class="key"><svg aria-hidden="true">${cls === 'part-of' ? '' : '<rect class="all" width="100%" height="100%"/>'}<rect ${cls === 'part-of' ? 'class="part-of"' : 'fill="url(#hatch)"'} width="100%" height="100%"/></svg>${say('span', k)}</span>`;

  const ngo = c.ngo, comp = c.grievance;
  const us = ngo.phone || ngo.whatsapp
    ? [ngo.phone && num(esc(ngo.phone), ngo.phone.replace(/[^+\d]/g, '')), ngo.whatsapp && `<a class="tel" href="https://wa.me/${ngo.whatsapp.replace(/\D/g, '')}">WhatsApp</a>`, ngo.hours && `<p>${esc(ngo.hours)}</p>`].filter(Boolean).join('')
    : say('p', 'help_us_wait', 'soon');
  const who = ngo.legalName ? `<p class="soft"><strong>${esc(ngo.legalName)}</strong>${ngo.address ? `<br>${esc(ngo.address)}` : ''}</p>` : say('p', 'about_wait', 'soon');

  const pages = {
    home: { title: 'home_title', about: 'home_p', body: `
<section class="hero"><div class="wrap"><div class="words">${say('h1', 'home_h')}${say('p', 'home_p', 'lede')}${Object.values(c.doors).some((d) => d.open) ? '' : say('p', 'home_ready', 'ready')}</div></div><div class="stage">${scene(lang === 'ur')}</div></section>
${sect(`${h2('need_h')}${tiles()}`, 'first')}
${sect(`${h2('num_h')}${figuresList}<a class="btn" href="${to('numbers')}">${esc(t.num_more)}${arrow}</a>`, 'numbers')}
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
${top('accident', 'acc_h', '', 'brick', `<a class="call" href="tel:112">${pic('phonecallclear')}${say('span', 'acc_call')}</a>${say('p', 'acc_call_p', 'lede')}`)}
${sect(steps([['clinic', 'a1', 'a1p'], ['police', 'a2', 'a2p'], ['papers', 'a3', 'a3p'], ['board', 'a4', 'a4p']]))}
${part('nominee', 'acc_who', '')}
${sect(`${h2('help_board')}<p>${say('span', 'help_office')}</p>${BOARD.office.map((n) => num(...n)).join('')}<p>${say('span', 'help_free')}</p>${num(...BOARD.free)}`, 'mist')}
${again('accident')}` },

    help: { title: 'help_h', about: 'help_board_p', body: `
${top('help', 'help_h')}
${sect(`<ul class="rows contacts">
<li>${pic('workerclear')}<div>${say('h2', 'help_us')}${us}</div></li>
<li>${pic('boardclear')}<div>${say('h2', 'help_board')}${say('p', 'help_board_p')}
<p>${say('span', 'help_office')}</p>${BOARD.office.map((n) => num(...n)).join('')}
<p>${say('span', 'help_free')}</p>${num(...BOARD.free)}${digits(BOARD.free[1])}
<address lang="en" dir="ltr">${BOARD.address.join('<br>')}</address>
<a class="out" href="${BOARD.web}" rel="noopener">${pic('webclear')}${say('span', 'help_web')}</a></div></li>
</ul>`)}
${sect(`<ul class="quick"><li class="red"><a href="tel:112">${pic('accident')}${say('span', 'help_112')}<b data-say="1 1 2">112</b></a></li><li><a href="tel:181">${pic('woman')}${say('span', 'help_181')}<b data-say="1 8 1">181</b></a></li><li><a href="tel:1930">${pic('cheat')}${say('span', 'help_1930')}<b data-say="1 9 3 0">1930</b></a></li></ul>`, 'mist')}
${part('complaint', 'help_complaint', comp.name ? `<p>${esc(comp.name)}</p>${comp.phone ? num(esc(comp.phone), comp.phone.replace(/[^+\d]/g, '')) : ''}${comp.email ? `<p><bdi>${esc(comp.email)}</bdi></p>` : ''}` : say('p', 'help_complaint_wait', 'soon'))}
${again('help')}` },

    numbers: { title: 'num_h', about: 'num_p', body: `${hatch}
${top('worker', 'num_h', 'num_p')}
${sect(figuresList, 'numbers')}
${sect(`${h2('path_h')}<ol class="path">${[['formclear', 'path_1', n.signed_up, ''], ['agreeclear', 'path_2', n.card_approved, 'path_2p'], ['cardclear', 'path_3', n.card_received, 'path_3p']].map(([p, k, x, d]) => `<li>${pic(p)}<div>${say('h3', k)}<strong class="mid" data-say="${more(x)}"><bdi>${more(x)}</bdi></strong><svg class="strip-bar" aria-hidden="true"><rect class="part-of" width="${pct(x, n.signed_up)}" height="100%"/></svg>${d ? say('p', d, 'soft') : ''}</div></li>`).join('')}</ol>`, 'mist')}
${sect(`${h2('month_h')}${months()}<p class="keys">${key('all', 'month_now')}</p>${say('p', 'month_p', 'soft')}${table(['t_month', 'n_signed'], n.months.map(([m, v]) => [monthName(m), v]))}`)}
${sect(`${h2('dist_h')}<ul class="districts">${n.districts.map(([d, a, b]) => `<li><h3>${esc(t[`dist_${d}`])}</h3><strong class="mid"><bdi>${more(a)}</bdi></strong>${strip(a, b, n.districts[0][1])}</li>`).join('')}</ul><p class="keys">${key('all', 'path_1')}${key('part-of', 'path_2')}</p>${say('p', 'path_2p', 'soft')}${table(['t_dist', 'path_1', 'path_2'], n.districts.map(([d, a, b]) => [t[`dist_${d}`], a, b]))}`, 'line')}
${sect(`${h2('not_h')}${points(['not_1', 'not_2', 'not_3'])}`, 'mist')}
${again()}` },

    about: { title: 'about_h', about: 'about_p', body: `
${top('field', 'about_h', 'about_p')}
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
${part('worker', 'wk_h', points(['wk1', 'wk2', 'wk3', 'wk4', 'wk5', 'wk6', 'wk7', 'wk8', 'wk9', 'wk10']) + say('p', 'wk_mic') + say('p', 'wk_loc') + say('p', 'wk_ip'))}
${part('field', 'ft_h', points(['ft1', 'ft2', 'ft3', 'ft4']))}
${part('list', 'why_h', points(['why1', 'why2', 'why3', 'why_count', 'why4']))}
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
