// The sign-in pages: who are you, sign in, and the first page each person sees. docs/SIGN_IN.md is the contract with the server.
(function () {
  'use strict';
  var json = function (id) { return JSON.parse(document.getElementById(id).textContent); };
  var T = json('text'), PIC = json('pictures'), CONFIG = json('config'), LANG = document.documentElement.lang, main = document.getElementById('main');
  var esc = function (s) { return String(s == null ? '' : s).replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;'); };
  var fill = function (k, v) { return esc(T[k]).replace(/\{\w+\}/g, function () { return '<bdi>' + esc(v) + '</bdi>'; }); };
  var say = function (tag, k, cls, v) { return '<' + tag + (cls ? ' class="' + cls + '"' : '') + ' data-say>' + fill(k, v) + '</' + tag + '>'; };
  // Dates as printed on the card: 24-12-2026. "Today" is India's day, whatever the phone is set to.
  var day = function (iso) { return iso.slice(0, 10).split('-').reverse().join('-'); };
  var today = function () { return new Date(Date.now() + 19800000).toISOString().slice(0, 10); };

  /* ---------- the server ---------- */
  function Problem(status, code, more) { this.status = status; this.code = code; this.more = more || {}; }
  function call(method, path, body, token) {
    var headers = { 'Accept-Language': LANG }; if (body) headers['Content-Type'] = 'application/json'; if (token) headers.Authorization = 'Bearer ' + token;
    return fetch(path, { method: method, headers: headers, body: body ? JSON.stringify(body) : undefined, cache: 'no-store', credentials: 'omit' })
      .catch(function () { throw new Problem(0, 'offline'); })
      .then(function (r) { return r.text().then(function (s) { var d = null; try { d = s ? JSON.parse(s) : null; } catch (e) { /* not JSON */ } if (!r.ok) throw new Problem(r.status, d && d.code, d); return d; }); });
  }
  // The session lives in this tab only and is gone when it closes, because phones and computers are shared.
  var KEY = 'ankita', refreshing = null;
  function session() { try { return JSON.parse(sessionStorage.getItem(KEY)); } catch (e) { return null; } }
  function keep(tokens, mode) { sessionStorage.setItem(KEY, JSON.stringify({ a: tokens.access_token, r: tokens.refresh_token, until: Date.now() + (tokens.expires_in - 30) * 1000, mode: mode })); }
  function drop() { sessionStorage.removeItem(KEY); }
  // A refresh token works once, so there is one refresh at a time.
  function refresh() {
    if (!refreshing) {
      var s = session();
      refreshing = (s ? call('POST', '/v1/auth/refresh', { refresh_token: s.r }) : Promise.reject(new Problem(401, 'ended')))
        .then(function (t) { keep(t, s.mode); }).finally(function () { refreshing = null; });
    }
    return refreshing;
  }
  function ended() { drop(); start(T.e_ended); throw new Problem(401, 'ended'); }
  function api(method, path, body) {
    var s = session(); if (!s) return Promise.reject(new Problem(401, 'ended'));
    var go = function () { return call(method, path, body, session().a); };
    var renew = function () { return refresh().catch(function (e) { if (e.status === 401 || e.status === 403) ended(); throw e; }); };
    return (Date.now() > s.until ? renew().then(go) : go()).catch(function (e) { if (e.status === 401 && e.code !== 'ended') return renew().then(go); throw e; });
  }
  var get = function (path) { return api('GET', path); };
  var trouble = function (e) { return e.status === 0 ? T.e_net : e.code === 'too_many_tries' ? T.e_tries : e.status === 429 ? T.e_many : T.e_server; };

  /* ---------- drawing ---------- */
  function show(html, focus) {
    main.innerHTML = html; dispatchEvent(new Event('ankita:page'));
    var f = main.querySelector('[data-first]'); if (f && focus !== false) f.focus({ preventScroll: true }); scrollTo(0, 0);
  }
  var head = function (p, k, extra, cls) { return '<section class="top ' + (cls || '') + '"><div class="wrap">' + PIC[p + 'clear'] + '<div>' + say('h1', k) + (extra || '') + '</div></div></section>'; };
  var sect = function (body, cls) { return '<section' + (cls ? ' class="' + cls + '"' : '') + '><div class="wrap">' + body + '</div></section>'; };
  var field = function (k, attrs, before, note) {
    return '<label class="field"><span data-say>' + esc(T[k]) + '</span>' + (note ? '<small data-say>' + esc(T[note]) + '</small>' : '') + '<span class="box" dir="ltr">' + (before ? '<b aria-hidden="true">' + before + '</b>' : '') + '<input ' + attrs + ' required></span></label>';
  };
  var form = function (id, inner, k, links) { return sect('<form id="' + id + '" class="signin" novalidate>' + inner + '<p class="wrong" role="alert"></p><button class="btn" type="submit">' + esc(T[k]) + '</button>' + (links || '') + '</form>'); };
  var link = function (act, k) { return '<button class="text" type="button" data-act="' + act + '">' + esc(T[k]) + '</button>'; };
  var DIGITS = 'inputmode="numeric" pattern="[0-9]*" ';
  function wrong(text, f) { var p = (f && f.isConnected ? f : main).querySelector('.wrong'); if (p) { p.textContent = text || ''; p.setAttribute('data-say', ''); dispatchEvent(new Event('ankita:page')); } }
  function busy(on) { [].forEach.call(main.querySelectorAll('button'), function (b) { b.disabled = on; }); main.setAttribute('aria-busy', on); }
  // Runs a form: one submit at a time, the message for a refusal picked by its code.
  function onSubmit(id, work, says) {
    var f = document.getElementById(id);
    f.addEventListener('submit', function (e) {
      e.preventDefault(); wrong('', f); busy(true);
      Promise.resolve().then(function () { return work(f); }).then(function () { busy(false); }, function (x) { busy(false); if (!(x instanceof Problem)) { console.error(x); x = new Problem(500); } if (x.code !== 'ended') wrong(says && says(x) || trouble(x), f); });
    });
  }
  var value = function (f, name) { return f.elements[name].value.trim(); };

  /* ---------- who are you ---------- */
  function doors(note) {
    var d = function (page, p, h, k) { return '<li><a class="door" href="/' + LANG + '/' + page + '">' + PIC[p] + say('h2', h) + say('p', k) + '</a></li>'; };
    show(head('secret', 'who_are', note ? '<p class="note" role="status" data-say>' + esc(note) + '</p>' : '') + sect('<ul class="choices">' + d('worker', 'worker', 'd_worker', 'd_worker_p') + d('field', 'field', 'd_field', 's_door') + d('office', 'desk', 'd_office', 's_door') + '</ul>' + say('p', 'sign_cheat', 'strong')), false);
  }

  /* ---------- workers ---------- */
  var phone = '';
  var national = function (s) { var d = s.replace(/\D/g, ''); if (d.length === 12 && d.slice(0, 2) === '91') d = d.slice(2); if (d.length === 11 && d[0] === '0') d = d.slice(1); return /^[6-9]\d{9}$/.test(d) ? d : null; };
  var phoneField = function () { return field('phone', 'name="phone" type="tel" autocomplete="tel-national" maxlength="16" data-first value="' + esc(phone) + '"', '+91', 'phone_p'); };
  function takePhone(f) { var p = national(value(f, 'phone')); if (!p) { f.elements.phone.focus(); throw new Problem(400, 'invalid_phone'); } phone = p; return p; }
  var worker401 = function (k) { return function (x) { return x.code === 'invalid_phone' ? T.e_phone : x.status === 401 || x.code === 'validation_failed' ? T[k] : null; }; };
  function workerIn(note) {
    show(head('worker', 'phone_h', note ? '<p class="note" role="status" data-say>' + esc(note) + '</p>' : '') + form('ask', phoneField(), 'send', link('pin', 'pin_use') + link('card-pin', 'reg_use') + link('staff-code', 'staff_use')) + sect(say('p', 'sign_cheat', 'strong'), 'mist'));
    onSubmit('ask', function (f) { return askCode(takePhone(f), 'login').then(function () { typeCode('login'); }); }, worker401('e_phone'));
  }
  // A right code on a shared number: the server asks whose record it is, and never says who else uses the number.
  function which(x, after) {
    if (x.code !== 'worker_choice_needed') throw x;
    show(head('card', 'many_h', say('p', 'many_p', 'lede')) + form('which', field('last', 'name="last" autocomplete="off" autocapitalize="characters" spellcheck="false" maxlength="40" class="wide" data-first') + pinField('pin'), 'enter', link('worker', 'back')));
    onSubmit('which', function (f) { return call('POST', '/v1/auth/worker/otp/choose', value(f, 'last') ? { choice_ticket: x.more.choice_ticket, last_digits: value(f, 'last') } : { choice_ticket: x.more.choice_ticket, pin: value(f, 'pin') }).then(after || enter); },
      function (e) { return e.code === 'more_digits_needed' ? T.e_whole : e.code === 'invalid_choice_ticket' ? T.e_code : e.code === 'wrong_digits' || e.code === 'validation_failed' ? T.e_last : null; });
  }
  // The code works once. When the answer gets lost on a weak network, the server takes it again from this page, because the page knows this word.
  var attempt = Array.prototype.map.call(crypto.getRandomValues(new Uint8Array(16)), function (b) { return ('0' + b.toString(16)).slice(-2); }).join('');
  function staffCode() {
    show(head('secret', 'staff_h', say('p', 'staff_p', 'lede')) + form('staff', field('code', 'name="code" autocomplete="off" autocapitalize="characters" spellcheck="false" maxlength="32" class="wide" data-first'), 'enter', link('worker', 'back')));
    onSubmit('staff', function (f) { return call('POST', '/v1/auth/worker/code/login', { code: value(f, 'code'), attempt: attempt }).then(enter); }, function (x) { return x.status === 401 || x.code === 'validation_failed' ? T.e_staff : null; });
  }
  var askCode = function (p, purpose) { return call('POST', '/v1/auth/worker/otp/request', { phone: p, purpose: purpose }); };
  function typeCode(purpose) {
    var reset = purpose === 'pin_reset';
    show(head('code', 'code_h', say('p', CONFIG.beta ? 'code_beta' : 'code_p', 'lede')) + form('code', field('code', 'name="code" ' + DIGITS + 'autocomplete="one-time-code" maxlength="6" class="wide" data-first') + (reset ? pinField('pin_new') : ''), reset ? 'pin_save' : 'enter', link(reset ? 'again-reset' : 'again', 'again') + link('worker', 'back')));
    onSubmit('code', function (f) {
      var code = value(f, 'code');
      if (reset) return call('POST', '/v1/auth/worker/pin/reset', { phone: phone, code: code, new_pin: value(f, 'pin') }).then(function () { return pinLogin(value(f, 'pin')); })
        .catch(function (x) { var pin = value(f, 'pin'); return which(x, function (t) { return call('POST', '/v1/auth/worker/pin/set', { pin: pin, refresh_token: t.refresh_token }, t.access_token).then(function () { return enter(t); }); }); });
      return call('POST', '/v1/auth/worker/otp/verify', { phone: phone, code: code }).then(enter, which);
    }, function (x) { return x.code === 'no_worker_record' ? T.e_no_record : x.code === 'weak_pin' ? T.pin_weak : x.code === 'invalid_pin' ? T.pin_new : x.status === 401 || x.status === 422 || x.status === 400 ? T.e_code : null; });
  }
  var pinField = function (k, first) { return field(k, 'name="pin" type="password" ' + DIGITS + 'autocomplete="off" maxlength="4" class="wide"' + (first ? ' data-first' : '')); };
  var pinLogin = function (pin) { return call('POST', '/v1/auth/worker/pin/login', { phone: phone, pin: pin }).then(function (t) { return enter(t); }); };
  function pinIn() {
    show(head('secret', 'pin_h') + form('pin', phoneField() + pinField('pin'), 'enter', link('worker', 'code_use') + link('lost', 'pin_lost')));
    onSubmit('pin', function (f) { takePhone(f); return pinLogin(value(f, 'pin')); }, worker401('e_pin'));
  }
  function cardPin() {
    show(head('card', 'pin_h') + form('card', field('card_no', 'name="card" autocomplete="off" autocapitalize="characters" spellcheck="false" maxlength="40" class="wide" data-first', '', 'reg_p') + pinField('pin'), 'enter', link('worker', 'code_use') + link('staff-code', 'staff_use')));
    onSubmit('card', function (f) { return call('POST', '/v1/auth/worker/pin/login', { registration_no: value(f, 'card'), pin: value(f, 'pin') }).then(enter); }, function (x) { return x.status === 401 || x.code === 'validation_failed' ? T.e_reg : null; });
  }
  function lostPin() {
    show(head('secret', 'pin_lost') + form('ask', phoneField(), 'send', link('pin', 'back')));
    onSubmit('ask', function (f) { return askCode(takePhone(f), 'pin_reset').then(function () { typeCode('pin_reset'); }); }, worker401('e_phone'));
  }

  // Benefits by the server's code: picture, and the name in this language.
  var SCHEMES = { DEATH_NATURAL: ['death', 'b_death'], DEATH_ACCIDENTAL: ['accident', 's_accident'], FUNERAL_EXPENSES: ['funeral', 'b_funeral'], EDU_SCHOLARSHIP: ['training', 's_scholarship'], MATERNITY: ['birth', 'b_birth'], MARRIAGE_ASSISTANCE: ['marriage', 'b_marriage'], PENSION: ['pension', 'b_pension'],
    HOSPITAL: ['hospital', 'b_hospital'], DISABILITY: ['disability', 'b_disability'], DISABILITY_AIDS: ['aids', 'b_aids'], SKILL_TRAINING: ['training', 'b_training'] };
  var schemeName = function (code, name) { return SCHEMES[code] ? esc(T[SCHEMES[code][1]]) : esc(name || code); };
  var schemePic = function (code) { return PIC[(SCHEMES[code] || ['benefits'])[0]]; };

  function cardState(list) {
    var now = today(), by = function (s) { return list.filter(function (e) { return s.indexOf(e.status) >= 0; }); };
    var held = by(['approved', 'lapsed']).filter(function (e) { return e.valid_until; }).sort(function (a, b) { return (b.status === 'approved') - (a.status === 'approved') || (a.valid_until < b.valid_until ? 1 : -1); })[0];   // a card that holds, before one that is over
    var sent = by(['submitted'])[0] ? 'checked' : by(['captured'])[0] ? 'filled' : null;
    if (held && held.status === 'approved' && held.valid_until >= now) return sent || !(held.renewal_due_on && held.renewal_due_on <= now) ? ['ok', held, sent] : ['soon', held];   // nobody is told to renew a second time
    if (sent) return [sent];
    if (held) return ['over', held]; if (by(['rejected'])[0]) return ['refused'];
    return ['none'];
  }
  // What the NGO's own list says, for a worker the app has no form of. It has no end date, so it never says that a card is good.
  function listState(rec) {
    var k = { approved: 'given', filled: 'filled', waiting: 'checked', renewal: 'renewing', not_approved: 'refused', rejected: 'refused', lapsed: 'over' }[rec.card_status];
    return k ? [k, { registration_no: rec.registration_no, got: k === 'given' && { yes: 'got_yes', no: 'got_no' }[rec.card_received] }] : ['none'];
  }
  var CARD_PIC = { ok: 'card', soon: 'renew', over: 'late', checked: 'board', filled: 'form', refused: 'complaint', none: 'register', given: 'card', renewing: 'renew' };
  var ASK_US = ['details_missing', 'age_unknown', 'card_date_missing', 'paused'];   // not a no: something is not written down, or the worker has stopped it. The apps sort by the same codes.
  function workerHome(me) {
    var id = me.subject;
    return Promise.all([get('/v1/workers/' + id), get('/v1/workers/' + id + '/enrollments'), get('/v1/me/schemes'), get('/v1/claims?limit=50'), get('/v1/me/record'), get('/v1/me/erasure')]).then(function (r) {
      var who = r[0], rec = r[4], card = cardState(r[1]); if (card[0] === 'none') card = listState(rec);
      else if (rec.card_status === 'approved' && ['refused', 'filled', 'checked'].indexOf(card[0]) >= 0) { var sent = card[0]; card = listState(rec); if (sent !== 'refused') card[2] = sent; }   // a renewal, on its way or refused, takes away no card that the list still has
      var k = card[0], e = card[1], until = e && e.valid_until && day(e.valid_until), groups = { now_h: [], with_h: [], family_h: [], later_h: [], open_h: [], got_h: [], not_h: [] };
      r[2].forEach(function (s) {
        var c = s.state_chip, g = c === 'active' || c === 'renewal_due' ? 'now_h' : c === 'claim_in_progress' ? 'with_h' : c === 'unlocks_on' ? 'later_h' : c === 'claimed' ? 'got_h' : ASK_US.indexOf(s.reason_code) >= 0 ? 'open_h' : 'not_h';
        if (g === 'now_h' && /^(DEATH|FUNERAL)_/.test(s.scheme_code) && who.status !== 'deceased') g = 'family_h';   // the worker is covered, but it is not theirs to ask for
        var why = c === 'unlocks_on' && s.unlocks_on ? say('p', 'opens', '', day(s.unlocks_on)) : g === 'later_h' || g === 'open_h' || g === 'not_h' ? (T['r_' + s.reason_code] ? say('p', 'r_' + s.reason_code) : '') : '';
        if (g === 'now_h' && SCHEMES[s.scheme_code] && T[SCHEMES[s.scheme_code][1] + '_p']) why = say('p', SCHEMES[s.scheme_code][1] + '_p');   // who it is for or when: "you can ask" is only half of it
        var nominees = (s.nominee_display || []).map(function (n) { return '<li>' + esc(n.name) + ' <bdi>' + esc(n.share_percent) + '%</bdi></li>'; }).join('');
        groups[g].push('<li>' + schemePic(s.scheme_code) + '<div><h3 data-say>' + schemeName(s.scheme_code, s.name) + '</h3>' + why + (nominees ? '<p class="soft">' + esc(T.nom_h) + '</p><ul class="nominees">' + nominees + '</ul>' : '') + '</div></li>');
      });
      var open = r[3].items;
      show('<section class="card-state ' + k + '"><div class="wrap">' + PIC[CARD_PIC[k]] + '<div><p class="who">' + esc(who.full_name) + '</p>' + say('h1', k) + (card[2] ? say('p', card[2], 'strong') : '') + (T[k + '_p'] ? say('p', k + '_p', 'lede', until) : e && e.got ? say('p', e.got, 'lede') : '') +
          (e && e.registration_no ? '<p class="reg">' + esc(T.card_no) + ' <bdi>' + esc(e.registration_no) + '</bdi></p>' : rec.receipt_no ? '<p class="reg">' + esc(T.receipt_no) + ' <bdi>' + esc(rec.receipt_no) + '</bdi></p>' : '') +
          (k === 'soon' || k === 'over' ? '<a class="btn" href="' + CONFIG.site + '/' + LANG + '/renew">' + esc(T.how_renew) + '</a>' : k === 'none' ? '<a class="btn" href="' + CONFIG.site + '/' + LANG + '/register">' + esc(T.reg_h) + '</a>' : '') + '</div></div></section>' +
        (r[5].open ? erasePart(r[5]) : '') +
        (open.length ? sect(say('h2', 'claims_h') + '<ul class="rows">' + open.map(function (c) { return '<li>' + schemePic(c.scheme_code) + '<div><h3 data-say>' + schemeName(c.scheme_code) + '</h3>' + say('p', 'c_' + c.status, '', c.filed_on ? day(c.filed_on) : '') + (c.status === 'rejected' && c.status_reason ? '<p class="soft"><span data-say>' + esc(T.c_why) + '</span> <bdi>' + esc(c.status_reason) + '</bdi></p>' : '') + '</div></li>'; }).join('') + '</ul>') : '') +
        (rec.camps.length ? sect(say('h2', 'camps_h') + '<ul class="due">' + rec.camps.map(function (c) { return '<li><span>' + esc([c.site, c.mandal].filter(Boolean).join(', ') || c.district) + ' <small>' + esc(c.district) + '</small></span>' + (c.date ? '<bdi>' + day(c.date) + '</bdi>' : '<small data-say>' + esc(T.camp_date_no) + '</small>') + '</li>'; }).join('') + '</ul>') : '') +
        '<section class="mist"><div class="wrap">' + say('h2', 'ben_h') + Object.keys(groups).filter(function (g) { return groups[g].length; }).map(function (g) { return '<div class="group ' + g + '">' + say('h3', g, 'group-h') + (g === 'now_h' ? say('p', 'now_how') : '') + '<ul class="rows pair">' + groups[g].join('') + '</ul></div>'; }).join('') + say('p', 'amount', 'strong') + '</div></section>' +
        '<section><div class="wrap two even"><form id="newpin" class="signin" novalidate>' + say('h2', 'pin_new_h') + say('p', 'pin_new_p') + pinField('pin_new') + '<p class="wrong" role="alert"></p><button class="btn" type="submit">' + esc(T.pin_save) + '</button></form>' + leave() + '</div></section>' + (r[5].open ? '' : erasePart(r[5])));
      onSubmit('newpin', function (f) { return api('POST', '/v1/auth/worker/pin/set', { pin: value(f, 'pin'), refresh_token: session().r }).then(function () { f.outerHTML = '<div class="signin done">' + PIC.secretclear + say('h2', 'pin_done') + '</div>'; }); }, function (x) { return x.code === 'weak_pin' ? T.pin_weak : x.status === 400 || x.status === 422 ? T.pin_new : null; });
    });
  }
  // Deleting everything for good: the worker's own yes, asked twice, and theirs to take back until staff have finished it.
  var button = function (act, k, cls) { return '<button class="btn ' + (cls || '') + '" type="button" data-act="' + act + '">' + esc(T[k]) + '</button>'; };
  function eraseBody(e, sure) {
    if (e.you_confirmed) return say('p', 'x_wait', 'strong') + '<div class="row">' + button('x-no', 'x_no') + '</div>';
    if (!e.open && !sure) return say('p', 'x_card') + link('x-ask', 'x_b');
    return (e.open ? say('p', 'x_asked', 'strong') : '') + say('p', 'x_p', 'strong') + say('p', 'x_card') + say('p', 'x_who') + '<div class="row">' + button('x-no', 'x_no') + button('x-yes', 'x_yes', 'danger') + '</div>';
  }
  var erasePart = function (e) { return '<section class="erase' + (e.open ? ' asked' : '') + '"><div class="wrap"><div class="signin">' + say('h2', 'x_h') + '<div id="erase" aria-live="polite">' + eraseBody(e) + '</div><p class="wrong" role="alert"></p></div></div></section>'; };
  function erase(e, sure, note) { var box = document.getElementById('erase'); box.innerHTML = (note ? say('p', note, 'strong') : '') + eraseBody(e, sure); box.nextElementSibling.textContent = ''; dispatchEvent(new Event('ankita:page')); }
  function eraseCall(method, note) {
    busy(true); api(method, '/v1/me/erasure').then(function (e) { busy(false); erase(e, false, note); }, function (x) { busy(false); if (x.code !== 'ended') document.getElementById('erase').nextElementSibling.textContent = trouble(x); });
  }

  var leave = function () { return '<div class="leave">' + say('p', 'shared') + '<button class="btn quiet" type="button" data-act="out">' + esc(T.out) + '</button></div>'; };

  /* ---------- staff: the same number and code as everybody, then a PIN. What opens is what an admin has granted. ---------- */
  var staffSays = function (x) {
    return { invalid_phone: T.e_phone, invalid_otp: T.e_code, no_access: T.s_e_access, setup_closed: T.s_e_setup, wrong_pin: T.s_e_pin, pin_locked: T.s_e_lock, weak_pin: T.pin_weak, invalid_pin: T.s_pin, pins_differ: T.s_e_twice, invalid_ticket: T.e_ended }[x.code] || (x.code === 'validation_failed' ? T.e_code : null);
  };
  function staffIn(app, note) {
    var isField = app === 'field';
    show(head(isField ? 'field' : 'desk', isField ? 'f_h' : 'o_h', note ? '<p class="note" role="status" data-say>' + esc(note) + '</p>' : '') + form('ask', field('phone', 'name="phone" type="tel" autocomplete="tel-national" maxlength="16" data-first value="' + esc(phone) + '"', '+91', 's_phone_p'), 'send', isField ? link('field-code', 'f_use_code') : ''));
    onSubmit('ask', function (f) { return askCode(takePhone(f), 'login').then(function () { staffOtp(app); }); }, staffSays);
  }
  function staffOtp(app) {
    show(head('code', 'code_h', say('p', CONFIG.beta ? 'code_beta' : 'code_p', 'lede')) + form('code', field('code', 'name="code" ' + DIGITS + 'autocomplete="one-time-code" maxlength="6" class="wide" data-first'), 'enter', link('again-' + app, 'again') + link(app, 'back')));
    onSubmit('code', function (f) { return call('POST', '/v1/auth/staff/verify', { phone: phone, code: value(f, 'code'), app: app }).then(function (t) { staffPin(app, t); }); }, staffSays);
  }
  function staffPin(app, t) {
    var makes = t.pin === 'create', box = function (k, name, first) { return field(k, 'name="' + name + '" type="password" ' + DIGITS + 'autocomplete="off" maxlength="6" class="wide"' + (first ? ' data-first' : '')); };
    show(head('secret', makes ? 's_make_h' : 's_pin_h', say('p', makes ? 's_make_p' : 's_pin_p', 'lede')) + form('staffpin', box(makes ? 's_new' : 's_pin', 'pin', true) + (makes ? box('s_twice', 'twice') : ''), 'enter', link(app, 'back')));
    onSubmit('staffpin', function (f) {
      var pin = value(f, 'pin');
      if (!/^\d{6}$/.test(pin)) throw new Problem(400, 'invalid_pin');
      if (makes && pin !== value(f, 'twice')) throw new Problem(400, 'pins_differ');
      if (!t.needs_key) return call('POST', '/v1/auth/staff/login', { ticket: t.ticket, pin: pin }).then(enter);
      return newKey().then(function (k) {
        return call('POST', '/v1/auth/staff/login', { ticket: t.ticket, pin: pin, public_key: k.pub, model: browserName() }).then(enter);
      });
    }, staffSays);
  }

  /* ---------- field techs: this page makes a key for one sign-in and never stores it, because computers are shared. Signing out ends it on the server. ---------- */
  if (window.indexedDB) try { indexedDB.deleteDatabase('ankita'); } catch (e) { /* earlier versions kept the key there */ }
  var b64 = function (buf) { return btoa(String.fromCharCode.apply(null, new Uint8Array(buf))); };
  // WebCrypto signs as r and s side by side; the server wants the ASN.1 form that phones produce.
  function der(raw) {
    var n = function (b) { b = [].slice.call(b); while (b.length > 1 && b[0] === 0) b.shift(); if (b[0] & 128) b.unshift(0); return [2, b.length].concat(b); };
    var u = new Uint8Array(raw), body = n(u.subarray(0, 32)).concat(n(u.subarray(32))); return new Uint8Array([48, body.length].concat(body));
  }
  function browserName() {
    var u = navigator.userAgent, b = /Edg\//.test(u) ? 'Edge' : /SamsungBrowser/.test(u) ? 'Samsung Internet' : /Firefox|FxiOS/.test(u) ? 'Firefox' : /Chrome|CriOS/.test(u) ? 'Chrome' : /Safari/.test(u) ? 'Safari' : 'Browser';
    return b + ' on ' + (/Android/.test(u) ? 'Android' : /iPhone|iPad/.test(u) ? 'iPhone' : /Windows/.test(u) ? 'Windows' : /Mac OS/.test(u) ? 'Mac' : /Linux|CrOS/.test(u) ? 'Linux' : 'computer') + ' (web)';
  }
  function fieldLogin(d) {
    return call('POST', '/v1/auth/tech/challenge', { employee_code: d.code }).then(function (c) {
      var words = ['bocw-tech-login/v1', c.challenge_id, c.nonce, d.id, d.code].join('\n');
      return crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, d.key, new TextEncoder().encode(words)).then(function (sig) {
        return call('POST', '/v1/auth/tech/login', { employee_code: d.code, device_id: d.id, challenge_id: c.challenge_id, signature: b64(der(sig)) });
      });
    }).then(function (t) { return enter(t); });
  }
  var newKey = function () {
    return crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign']).then(function (pair) {
      return crypto.subtle.exportKey('spki', pair.publicKey).then(function (pub) { return { key: pair.privateKey, pub: b64(pub) }; });
    });
  };
  function join(code, once) {
    return newKey().then(function (k) {
      return call('POST', '/v1/devices/enroll', { employee_code: code, enrollment_code: once, public_key: k.pub, model: browserName() }).then(function (r) { return { code: code, id: r.device_id, key: k.key }; });
    }).then(fieldLogin);
  }
  function fieldIn(note, byCode) {
    if (!window.crypto || !crypto.subtle || !window.TextEncoder) return show(head('field', 'f_h') + sect(say('p', 'f_old', 'strong')));
    if (!byCode) return staffIn('field', note);
    show(head('field', 'f_h', say('p', 'f_first', 'lede')) + form('join', field('f_code', 'name="code" autocomplete="off" autocapitalize="characters" spellcheck="false" maxlength="64" placeholder="T-123456" data-first') + field('f_once', 'name="once" autocomplete="off" autocapitalize="characters" spellcheck="false" maxlength="32"'), 'f_join', link('field', 'back')));
    onSubmit('join', function (f) { return join(value(f, 'code').toUpperCase(), value(f, 'once')); }, function (x) { return x.code === 'invalid_enrollment_code' || x.code === 'validation_failed' ? T.f_e_code : x.status === 401 ? T.f_e_in : null; });
  }
  var caps = [], may = function (c) { return caps.indexOf(c) >= 0; };
  // A step with a reason: closed until it is tapped, so that nothing happens by accident.
  var why = function (id, what, k, p) {
    return '<details class="step"><summary>' + esc(T[k]) + '</summary><form class="signin reason" novalidate data-what="' + what + '" data-id="' + esc(id) + '">' + say('p', p) + field('h_why', 'name="why" autocomplete="off" maxlength="200" class="wide"') + '<p class="wrong" role="alert"></p><button class="btn' + (what === 'hide' ? '' : ' danger') + '" type="submit">' + esc(T[what === 'hide' ? 'h_b' : 'q_yes']) + '</button></form></details>';
  };
  var stepSays = function (e) { return { same_person: T.q_same, already_asked: T.q_twice, worker_hidden: T.h_done }[e.code] || (e.status === 422 ? T.h_why : trouble(e)); };
  function step(f) {
    var id = f.getAttribute('data-id'), hide = f.getAttribute('data-what') === 'hide', reason = f.elements.why.value.trim(), out = f.querySelector('.wrong'), b = f.querySelector('button');
    if (reason.length < 3) { out.textContent = T.h_why; return; }
    b.disabled = true; out.textContent = '';
    (hide ? api('DELETE', '/v1/workers/' + id + '?reason=' + encodeURIComponent(reason)) : api('POST', '/v1/workers/' + id + '/erasure', { reason: reason })).then(function () {
      if (hide) { f.closest('.found').innerHTML = say('p', 'h_done', 'strong') + say('p', 'h_p'); if (may('confirm_erase')) hiddenOnes(); } else { f.closest('details').outerHTML = say('p', 'q_done', 'strong'); requests(); }
      dispatchEvent(new Event('ankita:page'));
    }).catch(function (e) { b.disabled = false; if (e.code !== 'ended') out.textContent = stepSays(e); });
  }
  // Requests to delete for good in this area, for the field team's own yes.
  function requests() {
    var box = document.getElementById('requests');
    return get('/v1/erasures').then(function (list) {
      box.innerHTML = !list.length ? '' : '<section class="mist"><div class="wrap">' + say('h2', 'q_h') + list.map(function (e) {
        return '<div class="found"><h3>' + esc(e.name) + (e.district ? ' <small>' + esc(e.district) + '</small>' : '') + '</h3>' + (e.reason ? '<p>' + esc(e.reason) + '</p>' : '') +
          (e.family ? '<p>' + esc(e.family.name) + ' · ' + esc(T['k_' + e.family.relation]) + '</p>' + say('p', 'k_done') : say('p', e.worker_confirmed ? 'q_w1' : 'q_w0') + (e.tech_confirmed ? say('p', 'q_f1') : say('p', 'q_ask', 'strong'))) +
          '<div class="row"><button class="btn quiet" type="button" data-act="q-no" data-id="' + esc(e.worker_id) + '">' + esc(T.x_no) + '</button>' + (e.tech_confirmed ? '' : '<button class="btn danger" type="button" data-act="q-yes" data-id="' + esc(e.worker_id) + '">' + esc(T.q_yes) + '</button>') + '</div><p class="wrong" role="alert"></p></div>';
      }).join('') + '</div></section>';
    });
  }
  function answer(b, yes) {
    var id = b.getAttribute('data-id'), out = b.closest('.found').querySelector('.wrong'); b.disabled = true;
    api(yes ? 'POST' : 'DELETE', '/v1/workers/' + id + '/erasure' + (yes ? '/confirm' : '')).then(function () { return Promise.all([requests(), hiddenOnes()]); }).catch(function (e) { b.disabled = false; if (e.code !== 'ended') out.textContent = stepSays(e); });
  }
  // Hidden records in this area. When the worker cannot answer any more, the family says yes here, with a field tech who looks at their papers.
  var KIN = ['spouse', 'child', 'parent', 'sibling', 'other'];
  function hiddenOnes() {
    var box = document.getElementById('hidden'), tick = function (type, name, v, k) { return '<label class="tick"><input type="' + type + '" name="' + name + '" value="' + v + '"> <span data-say>' + esc(T[k]) + '</span></label>'; };
    return get('/v1/erasures/hidden').then(function (list) {
      list = list.filter(function (w) { return !w.asked; });
      box.innerHTML = !list.length ? '' : sect(say('h2', 'k_h') + say('p', 'k_p') + say('p', 'k_self', 'strong') + list.map(function (w) {
        return '<div class="found"><h3>' + esc(w.name) + (w.district ? ' <small>' + esc(w.district) + '</small>' : '') + '</h3><p><bdi>' + day(w.hidden_at.slice(0, 10)) + '</bdi>' + (w.reason ? ' · ' + esc(w.reason) : '') + '</p>' +
          '<details class="step"><summary>' + esc(T.k_b) + '</summary><form class="signin family" novalidate data-id="' + esc(w.worker_id) + '">' +
          '<fieldset><legend data-say>' + esc(T.k_why) + '</legend>' + tick('radio', 'cannot', 'died', 'k_died') + tick('radio', 'cannot', 'cannot_reach', 'k_reach') + '</fieldset>' + field('k_name', 'name="name" autocomplete="off" maxlength="120" class="wide"') +
          '<label class="field"><span data-say>' + esc(T.k_rel) + '</span><span class="box"><select name="relation"><option value=""></option>' + KIN.map(function (k) { return '<option value="' + k + '">' + esc(T['k_' + k]) + '</option>'; }).join('') + '</select></span></label>' +
          '<fieldset><legend data-say>' + esc(T.k_seen) + '</legend>' + tick('checkbox', 'papers', 'family_proof', 'k_fam') + tick('checkbox', 'papers', 'death_certificate', 'k_cert') + '</fieldset>' +
          '<p class="wrong" role="alert"></p><button class="btn danger" type="submit">' + esc(T.k_yes) + '</button></form></details></div>';
      }).join(''));
      dispatchEvent(new Event('ankita:page'));
    });
  }
  function familySays(f) {
    var picked = function (n) { return [].filter.call(f.elements[n], function (i) { return i.checked; }).map(function (i) { return i.value; }); }, out = f.querySelector('.wrong'), b = f.querySelector('button');
    var body = { cannot: picked('cannot')[0], name: f.elements.name.value.trim(), relation: f.elements.relation.value, papers: picked('papers') };
    if (!body.cannot || body.name.length < 2 || !body.relation || body.papers.indexOf('family_proof') < 0 || (body.cannot === 'died' && body.papers.length < 2)) { out.textContent = T.k_e; return; }
    b.disabled = true; out.textContent = '';
    api('POST', '/v1/workers/' + f.getAttribute('data-id') + '/erasure/family', body).then(function () { return Promise.all([requests(), hiddenOnes()]); })
      .then(function () { var r = document.getElementById('requests'); r.scrollIntoView(); }).catch(function (e) { b.disabled = false; if (e.code !== 'ended') out.textContent = e.status === 422 ? T.k_e : stepSays(e); });
  }
  function foundOne(w) {
    var k = listState(w), got = k[1] && k[1].got;
    return '<div class="found"><h3>' + esc(w.name) + '</h3><p>' + (w.registration_no ? esc(T.card_no) + ' <bdi>' + esc(w.registration_no) + '</bdi><br>' : '') + (w.phone ? esc(T.phone) + ' <bdi dir="ltr">' + esc(w.phone) + '</bdi><br>' : '') +
      esc(T[k[0]]) + (got ? '<br>' + esc(T[got]) : '') + '</p><p class="soft">' + esc(T.f_give_p) + '</p><button class="btn quiet" type="button" data-act="give" data-id="' + esc(w.worker_id) + '">' + esc(T.f_give) + '</button><div class="given" aria-live="polite"></div>' +
      (may('hide_worker') ? why(w.worker_id, 'hide', 'h_b', 'h_p') : '') + (may('confirm_erase') ? why(w.worker_id, 'ask', 'q_b', 'q_p') : '') + '</div>';
  }
  function give(b) {
    var out = b.parentNode.querySelector('.given'); b.disabled = true;
    api('POST', '/v1/workers/' + b.getAttribute('data-id') + '/sign-in-code').then(function (c) { out.innerHTML = '<div class="once">' + esc(T.f_once_for) + '<bdi>' + esc(c.code) + '</bdi>' + esc(T.f_once_p) + '</div>'; })
      .catch(function (e) { if (e.code !== 'ended') out.innerHTML = '<p class="wrong">' + esc(trouble(e)) + '</p>'; }).then(function () { b.disabled = false; });
  }
  function fieldHome(me) {
    caps = me.capabilities || [];
    var by = new Date(Date.now() + 19800000 + 31 * 864e5).toISOString().slice(0, 10);
    return Promise.all([get('/v1/me/tech-summary'), get('/v1/workers?sort=renewal_due_on&renewal_due_before=' + by + '&limit=20')]).then(function (r) {
      var s = r[0], n = function (v, k) { return '<li><strong data-say><bdi>' + esc(v) + '</bdi></strong>' + say('span', k) + '</li>'; }, list = r[1].items.filter(function (w) { return w.renewal_due_on; });
      show(head('field', 'f_week', '<p class="lede"><bdi>' + esc(me.display_name) + '</bdi> · ' + (me.regions || []).map(function (x) { return esc(x.district || x.state); }).join(', ') + '</p>' + (s.on_shift_now ? say('p', 'f_on', 'strong') : '')) +
        sect('<ul class="numbers">' + n(s.enrollments_this_week, 'f_forms') + n(s.workers_registered_this_week, 'f_workers') + n(Math.round(s.hours_on_site_this_week * 10) / 10, 'f_hours') + n(s.enrollments_total, 'f_total') + '</ul>' + '<p class="app-note">' + PIC.getappclear + '<span data-say>' + esc(T.f_app) + '</span></p>') +
        sect('<form id="find" class="signin" novalidate>' + say('h2', 'f_find_h') + field('f_find', 'name="q" autocomplete="off" spellcheck="false" maxlength="80" class="wide"') + '<p class="wrong" role="alert"></p><button class="btn" type="submit">' + esc(T.f_find_b) + '</button></form><div id="found" aria-live="polite"></div>') + '<div id="requests"></div><div id="hidden"></div>' +
        sect(say('h2', 'f_renew_h') + (list.length ? say('p', 'f_renew_p') + '<ul class="due">' + list.map(function (w) { return '<li><span>' + esc(w.display_name) + (w.present_district ? ' <small>' + esc(w.present_district) + '</small>' : '') + '</span><bdi>' + day(w.renewal_due_on) + '</bdi></li>'; }).join('') + '</ul>' : say('p', 'f_renew_none')), 'mist') + sect(leave()));
      onSubmit('find', function (f) {
        var q = value(f, 'q'), n = national(q), out = document.getElementById('found'); out.innerHTML = ''; if (!q) return;
        return get('/v1/records?limit=10&' + (n ? 'phone=' : /\d/.test(q) ? 'registration_no=' : 'name=') + encodeURIComponent(n || q))
          .then(function (l) { return Promise.all(l.items.map(function (x) { return get('/v1/workers/' + x.worker_id + '/record'); })); })
          .then(function (list) { out.innerHTML = list.length ? list.map(foundOne).join('') : say('p', 'f_none', 'strong'); });
      });
      document.getElementById('found').addEventListener('submit', function (e) { e.preventDefault(); if (e.target.matches('.reason')) step(e.target); });
      document.getElementById('hidden').addEventListener('submit', function (e) { e.preventDefault(); if (e.target.matches('.family')) familySays(e.target); });
      if (may('confirm_erase')) return Promise.all([requests(), hiddenOnes()]);
    });
  }

  /* ---------- office ---------- */
  var officeIn = function (note) { staffIn('office', note); };
  function script(src) { return new Promise(function (ok, no) { var s = document.createElement('script'); s.src = src; s.onload = ok; s.onerror = function () { no(new Problem(0, 'offline')); }; document.head.appendChild(s); }); }
  function officeHome(me) {
    return (window.AnkitaOffice ? Promise.resolve() : script(CONFIG.office[0]).then(function () { return script(CONFIG.office[1]); })).then(function () {
      return window.AnkitaOffice({ me: me, api: api, show: function (h) { show(h, false); }, main: main, esc: esc, day: day, today: today, leave: '<button class="btn quiet" type="button" data-act="out">Sign out</button>', trouble: trouble });
    });
  }

  /* ---------- the way round ---------- */
  var PAGE = { worker: 'worker', field_tech: 'field', admin: 'office' }, HOME = { worker: workerHome, field_tech: fieldHome, admin: officeHome }, IN = { worker: workerIn, field: fieldIn, office: officeIn };
  var here = function () { var p = location.pathname.split('/')[2]; return IN[p] ? p : ''; };
  function enter(tokens) {
    // the profile decides the page, not the role; a wrong turn (a worker's code typed at the office door) still lands right
    return call('GET', '/v1/me/profile', null, tokens.access_token).then(function (me) { keep(tokens, me.ui_mode); return home(me); });
  }
  function home(me) {
    var mode = session().mode; history.replaceState(null, '', '/' + LANG + '/' + PAGE[mode]); languages(); show('<div class="waiting" role="status">' + esc(T.wait) + '</div>', false);
    return (me ? Promise.resolve(me) : get('/v1/me/profile')).then(function (m) { return HOME[mode](m); }).then(function () { document.body.setAttribute('data-in', mode); }).catch(function (e) {
      if (e.code === 'ended') return; if (!(e instanceof Problem)) { console.error(e); e = new Problem(500); }
      show(sect('<p class="strong" role="alert" data-say>' + esc(trouble(e)) + '</p><p><button class="btn" type="button" data-act="home">' + esc(T.retry) + '</button> <button class="btn quiet" type="button" data-act="out">' + esc(T.out) + '</button></p>'), false);
    });
  }
  // Another language opens the same page.
  function languages() { [].forEach.call(document.querySelectorAll('details.lang .names a'), function (a) { a.setAttribute('href', '/' + a.lang + '/' + here()); }); }
  function start(note) {
    document.body.removeAttribute('data-in'); languages();
    if (session()) return home();
    var p = here(); if (p) IN[p](note); else doors(note);
  }
  function out() {
    var s = session(); drop(); if (s) call('POST', '/v1/auth/logout', { refresh_token: s.r }, s.a).catch(function () { /* signed out here either way */ });
    phone = ''; start();
  }
  var ACT = { out: out, home: function () { home(); }, worker: function () { workerIn(); }, pin: pinIn, lost: lostPin, 'card-pin': cardPin, 'staff-code': staffCode, give: give, field: function () { fieldIn(); }, 'field-code': function () { fieldIn('', true); }, office: function () { staffIn('office'); },
    'again-field': function () { againStaff('field'); }, 'again-office': function () { againStaff('office'); }, 'x-ask': function () { erase({ open: false }, true); }, 'x-yes': function () { eraseCall('POST'); },
    'x-no': function () { eraseCall('DELETE', 'x_kept'); }, 'q-yes': function (b) { answer(b, true); }, 'q-no': function (b) { answer(b, false); },
    again: function () { again('login'); }, 'again-reset': function () { again('pin_reset'); } };
  function again(purpose) { wrong(''); busy(true); askCode(phone, purpose).then(function () { typeCode(purpose); }, function (x) { busy(false); wrong(trouble(x)); }); }
  function againStaff(app) { wrong(''); busy(true); askCode(phone, 'login').then(function () { staffOtp(app); }, function (x) { busy(false); wrong(trouble(x)); }); }
  document.addEventListener('click', function (e) {
    var b = e.target.closest && e.target.closest('[data-act]'); if (b) { ACT[b.getAttribute('data-act')](b); return; }
    var a = e.target.closest && e.target.closest('a.door'); if (a && !e.ctrlKey && !e.metaKey && !e.shiftKey) { e.preventDefault(); history.pushState(null, '', a.getAttribute('href')); start(); }
  });
  addEventListener('popstate', function () { start(); });
  // A page brought back from the browser's memory must not show the person who has signed out since.
  addEventListener('pageshow', function (e) { if (e.persisted) start(); });
  start();
})();
