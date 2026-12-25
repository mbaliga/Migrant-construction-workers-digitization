// Signs in as a worker, office staff and a field tech in a real Chrome, against a running server. Needs Node 22 and Chrome, no packages.
//   BASE=https://app.ankita.test OTP=… PIN=… STAFF_PIN=… node web/test/browser.mjs      (CHROME=/path/to/chrome if it is not google-chrome)
// Fails on any missing page, script error or blocked resource. It gives sign-in codes, adds a member of staff and deletes one record for good,
// so never run it on a server with real people.
import { spawn } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const { BASE, OTP, PIN, STAFF_PIN, CHROME = 'google-chrome' } = process.env;
const home = mkdtempSync(join(tmpdir(), 'ankita-chrome-'));
const chrome = spawn(CHROME, ['--headless=new', '--no-sandbox', '--disable-gpu', '--ignore-certificate-errors', '--remote-debugging-port=0', `--user-data-dir=${home}`, 'about:blank'], { stdio: ['ignore', 'ignore', 'pipe'] });
const endpoint = await new Promise((ok, no) => { let s = ''; chrome.stderr.on('data', (d) => { s += d; const m = s.match(/ws:\/\/\S+/); if (m) ok(m[0]); }); chrome.on('exit', () => no(new Error(`Chrome did not start\n${s}`))); });

const ws = new WebSocket(endpoint); await new Promise((ok) => { ws.onopen = ok; });
let n = 0, paused = null; const waiting = new Map(), bad = [];
ws.onmessage = ({ data }) => {
  const m = JSON.parse(data);
  if (m.id) { const [ok, no] = waiting.get(m.id); waiting.delete(m.id); m.error ? no(new Error(m.error.message)) : ok(m.result); return; }
  if (m.method === 'Debugger.paused') paused = m.params.callFrames;
  if (m.method === 'Runtime.exceptionThrown') bad.push(m.params.exceptionDetails.exception?.description || m.params.exceptionDetails.text);
  if (m.method === 'Log.entryAdded' && m.params.entry.level === 'error' && !/status of (40[0139]|422)/.test(m.params.entry.text)) bad.push(m.params.entry.text);
};
const send = (method, params = {}, sessionId) => new Promise((ok, no) => { waiting.set(++n, [ok, no]); ws.send(JSON.stringify({ id: n, method, params, sessionId })); });

async function tab(width = 390) {
  const { targetId } = await send('Target.createTarget', { url: 'about:blank' }), { sessionId } = await send('Target.attachToTarget', { targetId, flatten: true });
  const s = (m, p) => send(m, p, sessionId); await s('Page.enable'); await s('Runtime.enable'); await s('Log.enable'); await s('Emulation.setDeviceMetricsOverride', { width, height: 844, deviceScaleFactor: 1, mobile: width < 700 });
  // a page that never answers fails the test, with what it was asked and what it was busy with, instead of keeping it waiting for ever
  const js = async (e) => { let bell; const late = new Promise((_, no) => { bell = setTimeout(async () => { let at = ''; await Promise.race([(async () => { await s('Debugger.enable'); paused = null; await s('Debugger.pause'); await new Promise((ok) => setTimeout(ok, 1500)); at = (paused || []).slice(0, 5).map((f) => `${f.functionName || '?'} ${f.location.lineNumber}:${f.location.columnNumber}`).join(' < '); })(), new Promise((ok) => setTimeout(ok, 5000))]).catch(() => {}); no(new Error(`no answer from the page in 60 seconds to: ${e.slice(0, 300)}\n     it was in: ${at || 'nothing'}`)); }, 60000); });
    const r = await Promise.race([s('Runtime.evaluate', { expression: e, awaitPromise: true, returnByValue: true }), late]).finally(() => clearTimeout(bell)); if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || e); return r.result.value; };
  const see = async (css, what = css) => { for (let i = 0; i < 100; i++) { if (await js(`document.readyState === 'complete' && !!document.querySelector(${JSON.stringify(css)})`)) return; await new Promise((r) => setTimeout(r, 150)); } throw new Error(`never saw ${what}. The page says: ${(await js('(document.querySelector("#one > *") || document.querySelector("main") || document.body).innerText')).slice(0, 900)}`); };
  // asks from here and not from inside the page: an error in a page's own timer would never come back
  const until = async (e, what) => { for (let i = 0; i < 100; i++) { if (await js(e)) return; await new Promise((r) => setTimeout(r, 150)); } throw new Error(`${what}. The page says: ${(await js('document.querySelector("main")?.innerText || document.body.innerText')).slice(0, 600)}`); };
  return {
    js, see, until,
    go: async (path) => { await s('Page.navigate', { url: BASE + path }); await see('main *'); },
    text: (css) => js(`[...document.querySelectorAll(${JSON.stringify(css)})].map((e) => (e.innerText ?? e.textContent).trim().replace(/\\s+/g, ' ')).join(' | ')`),
    fill: (css, v) => js(`(() => { document.querySelector(${JSON.stringify(css)}).value = ${JSON.stringify(v)}; })()`),
    fillWhen: async function (css, v) { await see(css); await this.fill(css, v); },
    // a button that is off while something loads does nothing when it is pressed, so wait for it like a person does
    click: async (css) => { await see(css); await until(`!document.querySelector(${JSON.stringify(css)})?.matches(':disabled')`, `${css} stays switched off`); await see(css); await js(`document.querySelector(${JSON.stringify(css)}).click()`); },
    fits: async (name) => { const w = await js('document.documentElement.scrollWidth'); if (w > width) throw new Error(`${name} is ${w} px wide on a ${width} px screen`); },
  };
}
// Everybody on the staff side: number, the code, the PIN. PIN 'new' makes one, as at a first sign-in.
async function staff(t, page, number, pin = STAFF_PIN, makes = false) {
  await t.go(page); 
  await t.fillWhen('#ask [name=phone]', number); await t.click('#ask .btn'); await t.fillWhen('#code [name=code]', OTP); await t.click('#code .btn');
  await t.fillWhen('#staffpin [name=pin]', pin); if (makes) await t.fill('[name=twice]', pin); await t.click('#staffpin .btn');
}
const ok = (s) => console.log(`ok   ${s}`);

try {
  let t = await tab();
  await t.go('/te/worker'); await t.fill('[name=phone]', '6000000001'); await t.click('#ask .btn'); await t.see('[name=code]');
  await t.fill('[name=code]', '000000'); await t.click('#code .btn'); await t.see('.wrong:not(:empty)', 'a refusal of a wrong code'); ok('a wrong code is refused');
  await t.fill('[name=code]', OTP); await t.click('#code .btn'); await t.see('.card-state'); await t.fits('the worker page');
  ok(`worker, with a code: ${await t.text('.card-state h1, .card-state .lede')}`); ok(`benefits: ${await t.text('.group-h, .group .rows h3')}`);
  await t.js('(() => { const s = JSON.parse(sessionStorage.ankita); s.until = 0; sessionStorage.ankita = JSON.stringify(s); })()'); await t.go('/hi/worker'); await t.see('.card-state'); ok('an old session is renewed once, in another language');
  await t.click('[data-act=out]'); await t.see('#ask'); if (await t.js('sessionStorage.length')) throw new Error('something of the session is left after signing out'); ok('signed out');
  await t.click('[data-act=pin]'); await t.fill('[name=phone]', '6000000002'); await t.fill('[name=pin]', PIN); await t.click('#pin .btn'); await t.see('.card-state'); ok('worker, with a PIN');

  // the made-up workbook (records/SampleSheet.kt): three people on one mobile
  t = await tab();
  await t.go('/kn/worker'); await t.fill('[name=phone]', '6000009001'); await t.click('#ask .btn'); await t.see('[name=code]'); await t.fill('[name=code]', OTP); await t.click('#code .btn'); await t.see('#which', 'the question whose card it is');
  if (/Yadamma|Mallesh|Srinu/.test(await t.js('document.body.innerText'))) throw new Error('the question names the others on this number');
  await t.fill('[name=last]', '0000'); await t.click('#which .btn'); await t.see('.wrong:not(:empty)'); await t.fill('[name=last]', '1202'); await t.click('#which .btn'); await t.see('.card-state');
  if (!(await t.text('.card-state .reg')).includes('ALOSMP/2025/01202')) throw new Error('not the record that was asked for'); await t.fits('a page from the workbook'); ok(`one of three on a shared mobile: ${await t.text('.card-state h1, .card-state .lede, .due li')}`);

  t = await tab(1280);
  await t.go('/en/office'); await t.fill('[name=phone]', '6000000001'); await t.click('#ask .btn'); await t.fillWhen('#code [name=code]', OTP); await t.click('#code .btn'); await t.see('.wrong:not(:empty)', 'a refusal of a worker at the office door'); ok("a worker's number does not open the office");
  await staff(t, '/en/office', '6000009102', STAFF_PIN === '951753' ? '951754' : '951753'); await t.see('.wrong:not(:empty)', 'a refusal of a wrong PIN'); ok('a wrong staff PIN is refused');
  await t.fill('[name=pin]', STAFF_PIN); await t.click('#staffpin .btn'); await t.see('.metrics svg'); await t.see('#states rect');
  if (await t.js(`!!document.querySelector('[data-view=people]')`)) throw new Error('the state office may manage people');
  ok(`office: ${await t.text('#span')}`); console.log(`     ${await t.text('.metrics > div > h3, .metrics .big, .metrics .change')}`); console.log(`     funnel ${await t.text('#funnel .strong')}\n     home states ${await t.text('#states svg text')}\n     renewals ${await t.text('#renew .strong')}`);
  for (let i = 0; i < 5; i++) { const was = await t.text('#span'); await t.click(`[data-quick="${i}"]`); await t.js(`new Promise((r) => { const f = () => document.querySelector('.metrics.old') ? setTimeout(f, 50) : r(); setTimeout(f, 50); })`); const now = await t.text('#span'); if (now === was || await t.text('.metrics .wrong')) throw new Error(`period ${i} did not load: ${now}`); } ok('every period loads');
  const who = await t.js('document.querySelector("[data-code]").dataset.who'); await t.click('[data-code]'); await t.see('.once bdi'); const code = await t.text('.once bdi'); ok('office gives a field tech a one-time code');
  await t.fill('#search [name=q]', 'ALOSMP/2025/01205'); await t.click('#search .btn'); await t.see('[data-open]'); await t.click('[data-open]'); await t.see('#why');
  if ((await t.text('.record')).includes('Balaiah')) throw new Error('a name is shown before a reason is given');
  await t.fill('[name=reason]', 'browser test'); await t.click('#why .btn'); await t.see('[data-signin]'); if (!(await t.text('.record h3')).includes('Balaiah')) throw new Error('the full record did not open');
  await t.click('[data-signin]'); await t.see('#one .once bdi'); const forWorker = await t.text('#one .once bdi'); ok('office opens a record with a reason, and gives a worker without a mobile a code');

  t = await tab();
  await t.go('/or/worker'); await t.click('[data-act=staff-code]'); await t.see('#staff'); await t.fill('[name=code]', forWorker); await t.click('#staff .btn'); await t.see('#newpin'); if (!(await t.text('.card-state .reg')).includes('ALOSMP/2025/01205')) throw new Error('the code opened another record');
  await t.fill('#newpin [name=pin]', '7391'); await t.click('#newpin .btn'); await t.see('.signin.done'); await t.click('[data-act=out]'); await t.click('[data-act=card-pin]'); await t.see('#card'); await t.fill('[name=card]', 'alosmp/2025/1205'); await t.fill('[name=pin]', '7391'); await t.click('#card .btn'); await t.see('.card-state');
  ok('a worker without a mobile: staff code once, then card number and PIN');

  t = await tab();
  await t.go('/ur/field'); await t.click('[data-act=field-code]'); await t.see('[name=once]'); await t.fill('[name=code]', who); await t.fill('[name=once]', 'WRONG-CODE2'); await t.click('#join .btn'); await t.see('.wrong:not(:empty)'); ok('a wrong one-time code is refused');
  await t.fill('[name=once]', code); await t.click('#join .btn'); await t.see('.numbers'); await t.fits('the field page'); await t.fill('#find [name=q]', 'ALOSMP/2025/01201'); await t.click('#find .btn'); await t.see('#found *', 'an answer to the search'); ok(`field tech, first time in this browser: ${await t.text('.numbers strong')}`);
  await t.click('[data-act=out]'); await t.see('#ask'); if (await t.js(`indexedDB.databases().then((l) => l.length + sessionStorage.length + localStorage.length)`)) throw new Error('something is left in this browser after signing out');
  await t.click('[data-act=field-code]'); await t.fillWhen('[name=code]', who); await t.fill('[name=once]', code); await t.click('#join .btn'); await t.see('.wrong:not(:empty)', 'a refusal of a used code'); ok('field tech: signed out, and the next person at this computer has to say who they are');

  // an admin adds a person with a role of its own; the person makes a PIN and sees only what the role gives
  const admin = await tab(1280);
  await staff(admin, '/en/office', '6000009101'); await admin.see('[data-view=people]'); await admin.click('[data-view=people]'); await admin.see('#make [name=perm]');
  await admin.fill('#make [name=name]', 'Reception'); await admin.js(`(() => { const s = document.querySelector('#make [name=base]'); s.value = 'field_tech'; s.dispatchEvent(new Event('change', { bubbles: true })); })()`);
  await admin.click('#make [value=hide_worker]'); await admin.click('#make .btn'); await admin.see('#note .note', 'the new role');
  await admin.fill('#add [name=name]', 'Test Person'); await admin.fill('#add [name=phone]', '6000009199');
  await admin.js(`(() => { const s = document.querySelector('#add [name=role_id]'); s.value = [...s.options].find((o) => o.text === 'Reception').value; s.dispatchEvent(new Event('change', { bubbles: true })); })()`);
  await admin.js(`[...document.querySelectorAll('#add .where label')].find((l) => /Hyderabad/.test(l.textContent)).querySelector('input').click()`); await admin.click('#add .btn');
  await admin.until(`/Test Person/.test(document.querySelector('table.people')?.innerText || '')`, 'the new person is not in the list'); await admin.fits('people and roles');
  ok(`admin: made a role and added a person: ${await admin.text('table.people tbody tr')}`);
  const helper = await tab(); await staff(helper, '/ta/field', '6000009199', '730461', true); await helper.see('.numbers'); await helper.fill('#find [name=q]', 'Sample Yadamma'); await helper.click('#find .btn'); await helper.see('#found .step', 'a worker found by name');
  if (await helper.js(`document.querySelectorAll('#found .step').length !== 1 || !!document.querySelector('#requests *')`)) throw new Error('the new person sees more than their role gives'); ok('the new person made a PIN and may hide a record, but not delete one');

  await admin.js(`[...document.querySelectorAll('table.people tbody tr')].find((r) => /Test Person/.test(r.textContent)).querySelector('[data-person]').click()`); await admin.see('[data-lost]'); await admin.js(`document.querySelector('#note').innerHTML = ''`); await admin.click('[data-lost]'); await admin.see('[data-lost][data-sure]', 'the question before a phone is closed'); await admin.click('[data-lost]'); await admin.see('#note .note', 'that the phone is signed out');
  if (!/Signed out everywhere/.test(await admin.text('#note'))) throw new Error('the lost phone: ' + await admin.text('#note')); ok('admin: a lost phone signed out');

  // a form from the field with a mobile that somebody else has (deploy/test.sh sent it): the office corrects it, and it becomes a record
  await admin.click('[data-view=forms]'); await admin.see('[data-form]'); await admin.fits('the forms page');
  const formOf = async (name) => { await admin.js(`document.querySelector('#note').innerHTML = ''`); for (let i = 0; i < 2; i++) { await admin.js(`document.querySelector('#form').innerHTML = ''; document.querySelectorAll('[data-form]')[${i}].click()`); await admin.see('form.bundle'); if (await admin.js(`document.querySelector('form.bundle [name="worker.full_name"]').value`) === name) return; } throw new Error('no form of ' + name); };
  await formOf('Sample Painter'); await admin.click('form.bundle .btn'); await admin.see('[data-same]', 'the question whether it is the same person');
  if (!await admin.js(`/In that record: S\\. M\\., age 34/.test(document.querySelector('form.bundle .same').textContent)`)) throw new Error('the office does not see whose record it is'); await admin.click('[data-same]'); await admin.see('[data-sure]', 'the question asked a second time, because the names differ');
  await admin.fill('form.bundle [name="worker.phone"]', '12'); await admin.click('form.bundle .btn'); await admin.until(`/Mobile/.test(document.querySelector('form.bundle .wrong')?.textContent || '')`, 'a wrong mobile is not named');
  await admin.fill('form.bundle [name="worker.phone"]', '6000009302'); await admin.click('form.bundle .btn'); await admin.see('#note .note', 'the record made from the form'); if (await admin.js(`document.querySelectorAll('[data-form]').length`) !== 1) throw new Error('the form still waits'); ok('office: put a form right, and it became a record');
  // somebody with this name is on the NGO's list: one press adds the form and the new mobile to the record that is there
  await formOf('Sample Srinu'); await admin.click('form.bundle .btn'); await admin.see('[data-none]', 'the question whether they are on the list'); await admin.fits('the people on the list'); await admin.click('form.bundle [data-same]'); await admin.see('#note .note', 'the record with the form in it');
  if (await admin.js(`!!document.querySelector('[data-form]')`)) throw new Error('the form still waits');
  t = await tab(); await t.go('/te/worker'); await t.fill('[name=phone]', '6000009304'); await t.click('#ask .btn'); await t.fillWhen('#code [name=code]', OTP); await t.click('#code .btn'); await t.see('.card-state'); ok('a worker from the list signs in with the mobile from the form');
  const own = await tab(); await own.go('/ta/worker'); await own.fill('[name=phone]', '6000009302'); await own.click('#ask .btn'); await own.fillWhen('#code [name=code]', OTP); await own.click('#code .btn'); await own.see('.card-state'); ok('that worker signs in with their own mobile');
  // both forms are records now and still have to go to the board; the office adds a work site, and sees whether changes collided
  await admin.click('[data-view=forms]'); await admin.see('.to-send [data-open]', 'the forms that have to go to the board'); if (await admin.js(`document.querySelectorAll('.to-send li').length`) < 2) throw new Error('a form that has to go to the board is not on the list'); await admin.fits('the forms to send');
  await admin.click('[data-view=sites]'); await admin.see('form.site'); await admin.fits('the work sites'); await admin.click('form.site .btn'); await admin.see('form.site .wrong:not(:empty)'); await admin.fill('form.site [name=name]', 'Sample Camp'); await admin.js(`(() => { const f = document.querySelector('form.site'); f.elements.kind.value = 'labour camp'; f.elements.region.value = f.elements.region.options[1].value; })()`); await admin.click('form.site .btn'); await admin.see('#note .note', 'the new site'); if (!/Sample Camp/.test(await admin.text('.sites h3'))) throw new Error('the new site is not on the list');
  // two people change the same thing: the second change waits, with whose record it is and what it says now; after a newer change it can no longer be made
  const collide = (first, second, later = '') => admin.js(`(async () => { const t = JSON.parse(sessionStorage.getItem('ankita')).a, ask = async (m, p, b) => { const r = await fetch('/v1' + p, { method: m, headers: { authorization: 'Bearer ' + t, 'content-type': 'application/json' }, body: b && JSON.stringify(b) }); return [r.status, await r.json()]; };
    const id = (await ask('GET', '/records?phone=6000009302'))[1].items[0].worker_id, v = (await ask('GET', '/workers/' + id))[1].version, put = (version, employer_name) => ask('PATCH', '/workers/' + id, { version, employer_name }), out = [(await put(v, ${JSON.stringify(first)}))[0], (await put(v, ${JSON.stringify(second)}))[0]];
    if (${JSON.stringify(later)}) out.push((await ask('PATCH', '/workers/' + id, { version: v + 1, trade: ${JSON.stringify(later)} }))[0]); return out.join(); })()`);
  const undecided = async () => { await admin.click('[data-view=changes]'); await admin.see('form.change', 'the change that collided'); await admin.fill('form.change [name=reason]', 'test'); await admin.click('form.change .btn'); await admin.see('form.change .what dl', 'what it would change'); return admin.text('form.change .what dl'); };
  if (await collide('Builder One', 'Builder Two') !== '200,409') throw new Error('the second change was not stopped');
  const says = await undecided(); if (!/Now: Builder One/.test(says) || !/Would become: Builder Two/.test(says) || !/S\*+ P\*+/.test(await admin.text('.changes h3'))) throw new Error(`the office cannot see what it decides about: ${says}`);
  await admin.fits('the changes that collided'); await admin.click('[data-how=apply_client]'); await admin.see('.empty', 'the change that was made');
  if (await collide('Builder Three', 'Builder Four', 'plumber') !== '200,409,200') throw new Error('the record was not changed again'); await undecided(); await admin.see('form.change .what .strong', 'that the record was changed again');
  if (await admin.js(`!!document.querySelector('[data-how=apply_client]')`)) throw new Error('an older change can be put on top of a newer one'); await admin.click('[data-how=keep_server]'); await admin.see('.empty', 'nothing left to decide');
  ok('office: forms to send, a new work site, and changes that collided');
  // the board's answer, step by step on the open record; the worker sees each step
  if (!(await own.js(`document.querySelector('.card-state').classList.contains('filled')`))) throw new Error('a form that is only filled in does not say so');
  const card = async (go) => { await admin.js(`document.querySelectorAll('#one .note').forEach((n) => n.remove()); document.querySelector('#one details.card').open = true`); await go(); await admin.see('#one .given .note', 'what was written down'); };
  await admin.click('[data-view=figures]'); await admin.see('#search'); await admin.fill('#search [name=q]', '6000009302'); await admin.click('#search .btn'); await admin.click('#hits [data-open]'); await admin.see('#why'); await admin.fill('#why [name=reason]', 'the card came'); await admin.click('#why .btn'); await admin.see('#one details.card');
  await card(() => admin.click('[data-step=submitted]')); await admin.see('[data-step=approved]');
  await card(async () => { await admin.fill('.cardno [name=number]', 'ALOSMP/2026/00333'); await admin.js(`document.querySelector('.cardno [name=on]').value = new Date(Date.now() - 5 * 864e5).toISOString().slice(0, 10)`); await admin.click('[data-step=approved]'); });
  ok('office: a form sent to the board, and its card written down');
  const move = async (to) => { await admin.js(`document.querySelectorAll('#one .note').forEach((n) => n.remove()); document.querySelector('#one details.district').open = true`); await admin.js(`(() => { const s = document.querySelector('form.move').elements.region; s.value = [...s.options].find((o) => ${to}.test(o.text)).value; })()`); await admin.click('form.move .btn'); await admin.see('#one details.district .note', 'that the record has moved'); return admin.text('#one details.district .note'); };
  const there = await move('/Warangal/'); if (!/Warangal/.test(there)) throw new Error(`the page does not say where the record is now: ${there}`); await admin.fits('the open record'); await move('/Hyderabad/'); ok('office: a record moved to another district, and back');
  for (let i = 0; ; i++) { await own.js('location.reload()'); await own.see('.card-state'); if (await own.js(`document.querySelector('.card-state').classList.contains('ok') && document.querySelectorAll('.group.now_h li, .group.later_h li').length > 0 && !/r_pending/.test(document.body.className)`)) break; if (i > 10) throw new Error('the worker does not see the card: ' + await own.text('.card-state')); await new Promise((r) => setTimeout(r, 2000)); }
  if (await own.js(`document.querySelectorAll('.group .rows li').length`) !== 10) throw new Error('not the benefits of the website: ' + await own.js(`[...document.querySelectorAll('.group .rows h3')].map((h) => h.textContent).join(', ')`));
  ok(`that worker's card is good now: ${await own.text('.card-state')}`);
  // a wrong date is put right: the card ends soon. Then it is renewed. The worker sees both
  const dated = (step, days) => card(async () => { await admin.js(`document.querySelector('.cardno [name=on]').value = new Date(Date.now() - ${days} * 864e5).toISOString().slice(0, 10); document.querySelector('.cardno [name=term]').value = '1y'`); await admin.click(`[data-step=${step}]`); });
  const shows = async (state) => { await own.js('location.reload()'); await own.see('.card-state'); if (!await own.js(`document.querySelector('.card-state').classList.contains('${state}')`)) throw new Error(`the worker does not see the card as ${state}: ` + await own.text('.card-state')); };
  await dated('right', 355); await shows('soon'); await dated('renewed', 1); await shows('ok'); await admin.fits('the open record'); ok('office: a date put right, and a card renewed');
  // the case: what the short form left open, then a death, and the family's claim from the start to the money
  const part = async (cls, go) => { await admin.js(`document.querySelectorAll('#one details .note').forEach((n) => n.remove()); document.querySelector('#one details.${cls}').open = true`); await go(); await admin.see(`#one details.${cls} .note`, `what was written down under ${cls}`); };
  const set = (css, v) => admin.js(`document.querySelector(${JSON.stringify(css)}).value = ${JSON.stringify(v)}`);
  await part('person', async () => { await set('.who [name=gender]', 'female'); await admin.click('.who .btn'); });
  await part('person', async () => { await admin.fill('.kin [name=name]', 'Sample Child'); await set('.kin [name=relation]', 'son'); await admin.fill('.kin [name=age]', '9'); await set('.kin [name=school]', 'yes'); await admin.fill('.kin [name=class]', '4'); await admin.click('.kin .btn'); });
  if (!/Sample Child, son, 9, goes to school, class 4/.test(await admin.text('.gone'))) throw new Error('the child is not in the family: ' + await admin.text('details.person'));
  await part('person', async () => { await admin.fill('.nominee [name=name]', 'Sample Husband'); await set('.nominee [name=relation]', 'spouse'); await admin.fill('.nominee [name=age]', '36'); await admin.click('.nominee .btn'); });
  // a new phone: the old one is signed out, and a number that somebody else has is asked about
  await admin.fill('.mobile [name=phone]', '6000009301'); await admin.click('.mobile .btn'); await admin.see('.mobile [data-shares]:not([hidden])', 'the question whether they share a phone');
  await part('person', async () => { await admin.fill('.mobile [name=phone]', '6000009303'); await admin.click('.mobile .btn'); });
  await own.js(`(() => { const s = JSON.parse(sessionStorage.ankita); s.until = 0; sessionStorage.ankita = JSON.stringify(s); location.reload(); })()`); await own.see('#ask', 'the sign-in, because the old phone is signed out');
  await own.fill('[name=phone]', '6000009303'); await own.click('#ask .btn'); await own.fillWhen('#code [name=code]', OTP); await own.click('#code .btn'); await own.see('.card-state.ok'); ok('office: a new mobile. The old sign-in has ended, and the worker is in with the new one');
  await admin.fits('the open case'); ok('office: the person, the family and the nominee written down');
  await admin.js(`document.querySelector('#one details.death').open = true`); await set('.died [name=on]', new Date().toISOString().slice(0, 10)); await admin.click('.died .btn'); await admin.see('.died .wrong:not(:empty)', 'a refusal without the certificate');
  await part('death', async () => { await admin.click('.died [name=seen]'); await admin.click('.died .btn'); });
  if (await admin.js(`!!document.querySelector('form.nominee')`)) throw new Error('the nominee can still be changed after the death');
  await part('claims-of', () => admin.click('.start[data-code=DEATH_NATURAL] .btn')); for (const to of ['filed', 'under_review']) await part('claims-of', () => admin.click(`#one .claim [data-to=${to}]`));
  await admin.click('#one .claim [data-to=paid]'); await admin.see('#one .claim .wrong:not(:empty)', 'a refusal without the amount'); await admin.fill('#one .claim [name=amount]', '11,111'); await admin.fill('#one .claim [name=ref]', 'B/2026/7'); await part('claims-of', () => admin.click('#one .claim [data-to=paid]'));
  await admin.click('#one .claim [data-to=under_review]'); await admin.fill('#one .claim [name=reason]', 'the wrong claim'); await part('claims-of', () => admin.click('#one .claim [data-to=under_review]')); await admin.fill('#one .claim [name=amount]', '11,111'); await admin.fill('#one .claim [name=ref]', 'B/2026/7'); await part('claims-of', () => admin.click('#one .claim [data-to=paid]'));
  if (!/The board has paid it.*B\/2026\/7.*11,111/.test(await admin.text('#one .claim'))) throw new Error('the paid claim does not say so: ' + await admin.text('#one .claim'));
  await part('claims-of', () => admin.click('.start[data-code=FUNERAL_EXPENSES] .btn')); await admin.click('[data-view=claims]'); await admin.see('.claims .claim'); await admin.fits('the claims page');
  await admin.js(`(() => { const s = document.querySelector('[name=stage]'); s.value = 'draft'; s.dispatchEvent(new Event('change', { bubbles: true })); })()`);
  for (let i = 0; !/S\*\*\* P\*\*\*/.test(await admin.text('.claims li')); i++) { if (i > 40) throw new Error('the started claim is not on the list: ' + (await admin.text('.claims')).slice(0, 500)); await new Promise((r) => setTimeout(r, 200)); if (await admin.js(`!!document.querySelector('[data-from]:last-of-type')`)) await admin.js(`document.querySelector('.row [data-from]:last-of-type').click()`); }
  ok("office: a death written down, and the nominee's claim from the start to the money");

  // the figures take long, and somebody goes on: they stay on the page they chose, and nothing is said about the late answer
  await admin.js(`(() => { window.held = []; window.real = window.fetch; window.fetch = (u, o) => /dashboard\\/activity/.test(u) ? new Promise((go) => held.push(() => go(real(u, o)))) : real(u, o); })()`);
  for (const next of ['claims', 'sites']) {
    await admin.click('[data-view=figures]'); await admin.until('held.length > 0', 'the figures are not asked for'); await admin.click(`[data-view=${next}]`); await admin.see(`[data-view=${next}][aria-current]`);
    await admin.js('held.splice(0).forEach((go) => go())'); await new Promise((r) => setTimeout(r, 1500));
    if (await admin.js(`!document.querySelector('[data-view=${next}][aria-current]') || !!document.querySelector('#note *')`)) throw new Error(`a late answer changed the page ${next}: ` + (await admin.text('main')).slice(0, 300));
  }
  await admin.js('(() => { window.fetch = window.real; })()'); ok('office: a late answer does not touch the page chosen after it');

  // saved, but the page does not load after it: it says so, and the same form cannot be sent twice
  await admin.js(`(() => { window.fetch = (u, o) => /\\/v1\\/sites$/.test(u) && (!o || !o.method || o.method === 'GET') ? Promise.reject(new TypeError('no signal')) : real(u, o); const f = document.querySelector('form.site[data-id]'); f.closest('details').open = true; })()`);
  await admin.click('form.site[data-id] .btn'); await admin.until(`/It is saved/.test(document.querySelector('form.site[data-id] .wrong')?.textContent || '')`, 'a save whose page does not load again is not told');
  if (!await admin.js(`document.querySelector('form.site[data-id] .btn').disabled`)) throw new Error('the saved form can be sent once more');
  // a save that does not go through after somebody has gone on: the page they are on says so
  await admin.js(`(() => { window.fetch = window.real; })()`); await admin.click('[data-view=claims]'); await admin.see('[name=stage]'); await admin.click('[data-view=sites]'); await admin.see('form.site[data-id]');
  await admin.js(`(() => { window.held = []; window.fetch = (u, o) => o && o.method === 'PUT' ? new Promise((_, no) => held.push(() => no(new TypeError('no signal')))) : real(u, o); document.querySelector('form.site[data-id]').closest('details').open = true; })()`);
  await admin.click('form.site[data-id] .btn'); await admin.until('held.length > 0', 'the site is not sent'); await admin.click('[data-view=claims]'); await admin.see('[name=stage]'); await admin.js('held.splice(0).forEach((go) => go())');
  await admin.until(`/may not have gone through/.test(document.querySelector('#note')?.textContent || '')`, 'a save that failed after somebody went on is not told');
  await admin.js('(() => { window.fetch = window.real; })()'); ok('office: saved without the page after it, and a save that fails after somebody has gone on, are both told');

  // hide, and bring back
  // their phone was lost: the page that was open there does nothing any more, and with the code and the PIN they are in again
  await helper.js(`document.querySelector('#found .step').open = true`); await helper.fill('#found [name=why]', 'entered twice'); await helper.click('#found .step .btn'); await helper.see('#ask', 'the sign-in, because the phone was lost');
  await staff(helper, '/ta/field', '6000009199', '730461'); await helper.see('.numbers'); await helper.fill('#find [name=q]', 'Sample Yadamma'); await helper.click('#find .btn'); await helper.see('#found .step', 'the worker once more'); ok('somebody whose phone was lost: the old page is closed, and they are in again');
  await helper.js(`document.querySelector('#found .step').open = true`); await helper.fill('#found [name=why]', 'entered twice'); await helper.click('#found .step .btn'); await helper.see('#found .found:not(:has(.btn))', 'the hidden record');
  await admin.click('[data-view=deleting]'); await admin.see('form.back'); await admin.click('form.back .btn'); await admin.see('#note .note'); ok('a field person hides a record and the admin brings it back');

  // three people delete one for good: field tech, worker, admin
  t = await tab(); await staff(t, '/hi/field', '6000009111'); await t.see('.numbers'); await t.fill('#find [name=q]', 'ALOSMP/2025/01201'); await t.click('#find .btn'); await t.see('#found [data-what=ask]');
  await t.js(`document.querySelector('#found [data-what=ask]').closest('details').open = true`); await t.fill('#found [data-what=ask] [name=why]', 'asked at the site'); await t.click('#found [data-what=ask] .btn'); await t.see('#requests .found', 'the request'); await t.fits('the field page with a request'); ok('field tech: asked, which is the first yes');
  await admin.click('[data-view=deleting]'); await admin.see('.checks'); if (await admin.js(`!!document.querySelector('form.last')`)) throw new Error('an admin can finish before the worker has said yes');
  t = await tab(); await t.go('/bho/worker'); await t.fill('[name=phone]', '6000009001'); await t.click('#ask .btn'); await t.fillWhen('#code [name=code]', OTP); await t.click('#code .btn'); await t.fillWhen('#which [name=last]', '1201'); await t.click('#which .btn');
  await t.see('.erase.asked', "the question to the worker"); await t.click('[data-act=x-yes]'); await t.see('#erase [data-act=x-no]:only-child', "the worker's yes"); await t.fits('the worker page with the question'); ok('worker: said yes');
  await admin.click('[data-view=figures]'); await admin.see('#search'); await admin.click('[data-view=deleting]'); await admin.see('form.last'); await admin.fill('form.last [name=reason]', 'the worker asked'); await admin.click('form.last .btn'); await admin.see('#note .note', 'the end of the record');
  if (await admin.js(`!!document.querySelector('.checks')`)) throw new Error('the request is still open'); ok('admin: finished it, as the third of three');
  // the worker cannot answer any more: hidden, the family with their papers, then two admins, in that order
  t = await tab(); await staff(t, '/or/field', '6000009111'); await t.see('.numbers'); await t.fill('#find [name=q]', 'ALOSMP/2025/01205'); await t.click('#find .btn'); await t.see('#found [data-what=hide]');
  if (await t.js(`!!document.querySelector('#hidden .family')`)) throw new Error('the family is asked about a record that is not hidden');
  await t.js(`document.querySelector('#found [data-what=hide]').closest('details').open = true`); await t.fill('#found [data-what=hide] [name=why]', 'died last month'); await t.click('#found [data-what=hide] .btn'); await t.see('#hidden .family', 'the hidden record');
  await t.js(`document.querySelector('#hidden .step').open = true`); await t.fits('the family form'); await t.click('#hidden [value=died]'); await t.fill('#hidden [name=name]', 'Sample Laxmi'); await t.js(`document.querySelector('#hidden select').value = 'spouse'`);
  await t.click('#hidden [value=family_proof]'); await t.click('#hidden .btn'); await t.see('#hidden .wrong:not(:empty)', 'a refusal without the death certificate'); await t.click('#hidden [value=death_certificate]'); await t.click('#hidden .btn');
  await t.see('#hidden:empty', "the end of the family's form"); await t.see('#requests .found', "the family's yes"); if (!(await t.text('#requests')).includes('Sample Laxmi')) throw new Error("the family's yes is not in the list"); ok('field tech: hid the record of a worker who died, saw the papers and wrote down the yes of the family');
  await admin.click('[data-view=figures]'); await admin.see('#search'); await admin.click('[data-view=deleting]'); await admin.see('form.approve'); if (await admin.js(`!!document.querySelector('form.last')`)) throw new Error('one admin can finish it alone');
  if (/Laxmi|Balaiah/.test(await admin.text('main'))) throw new Error('the office sees names in full'); await admin.click('form.approve .btn'); await admin.see('.checks'); await admin.see('#note .note'); if (await admin.js(`!!document.querySelector('form.last, form.approve')`)) throw new Error('the first admin can be the second one too'); ok('admin: approved, as the first of two');
  const second = await tab(1280); await staff(second, '/en/office', '6000009190', '507314', true); await second.see('[data-view=deleting]'); await second.click('[data-view=deleting]'); await second.see('form.last'); await second.fits('the deletion page');
  await second.fill('form.last [name=reason]', 'the family asked'); await second.click('form.last .btn'); await second.see('#note .note'); if (await second.js(`!!document.querySelector('.checks, form.back')`)) throw new Error('the record is still there'); ok('second admin: finished it');
  if (bad.length) throw new Error(`the browser reported:\n${[...new Set(bad)].join('\n')}`);
  console.log('WEB SIGN-IN OK');
} catch (e) { console.log(`FAIL: ${e.message}${bad.length ? `\n${[...new Set(bad)].join('\n')}` : ''}`); process.exitCode = 1; }
ws.close(); chrome.removeAllListeners('exit'); await new Promise((r) => { chrome.on('exit', r); chrome.kill(); }); try { rmSync(home, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 }); } catch { /* the browser's helpers may still be closing; the folder is a temporary one */ }
