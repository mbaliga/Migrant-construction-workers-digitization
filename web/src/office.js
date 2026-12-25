// The office page: the period on top, then every measure with its trend and the change from the period before, the funnel, renewals, home states,
// claims that wait, and the field team. English only for now. An admin also gets people and roles, and the last yes before a record is deleted. Figures come from /v1/admin/dashboard/*, which hides groups under 10.
window.AnkitaOffice = function (app) {
  'use strict';
  var d3 = window.d3, esc = app.esc, main = app.main, INK = '#12272c', PEACOCK = '#0b5563';
  var num = function (v) { return typeof v === 'number' ? v : v === null || v === undefined ? 0 : null; };   // "<10" and "suppressed" are not numbers
  var show = function (v) { return typeof v === 'number' ? v.toLocaleString('en-IN', { maximumFractionDigits: v % 1 && v < 100 ? 1 : 0 }) : v === null || v === undefined ? '0' : String(v); };
  var MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
  var date = function (iso) { return new Date(iso + 'T00:00:00Z'); }, iso = function (d) { return d.toISOString().slice(0, 10); };
  var plus = function (s, n) { var d = date(s); d.setUTCDate(d.getUTCDate() + n); return iso(d); }, days = function (a, b) { return Math.round((date(b) - date(a)) / 864e5) + 1; };
  var nice = function (s, year) { var d = date(s); return d.getUTCDate() + ' ' + MONTHS[d.getUTCMonth()] + (year ? ' ' + d.getUTCFullYear() : ''); };
  var today = app.today(), tile = function (d, id) { return d.tiles.filter(function (t) { return t.id === id; })[0]; };

  /* ---------- periods ---------- */
  var monday = function (s) { return plus(s, -((date(s).getUTCDay() + 6) % 7)); };
  function weekNo(mon) { var th = date(plus(mon, 3)), first = Date.UTC(th.getUTCFullYear(), 0, 1); return Math.floor((th - first) / 6048e5) + 1; }
  // A week or month that is still running is compared with the same number of days of the one before.
  function whole(from, end, before, text) { var to = end < today ? end : today; return { from: from, to: to, pFrom: before, pTo: plus(before, Math.min(days(from, to), days(before, plus(from, -1))) - 1), text: text }; }
  function last(n, text, end) { var to = end || today, from = plus(to, 1 - n); return { from: from, to: to, pFrom: plus(from, -n), pTo: plus(from, -1), text: text }; }
  var week = function (mon) { return whole(mon, plus(mon, 6), plus(mon, -7), 'week ' + weekNo(mon)); };
  var month = function (first) { var d = date(first), next = iso(new Date(Date.UTC(d.getUTCFullYear(), d.getUTCMonth() + 1, 1))), prev = iso(new Date(Date.UTC(d.getUTCFullYear(), d.getUTCMonth() - 1, 1))); return whole(first, plus(next, -1), prev, MONTHS[d.getUTCMonth()] + ' ' + d.getUTCFullYear()); };
  var QUICK = [['Today', function () { return last(1, 'today'); }], ['Yesterday', function () { return last(1, 'yesterday', plus(today, -1)); }], ['Last 3 days', function () { return last(3, 'the last 3 days'); }], ['Last week', function () { return last(7, 'the last 7 days'); }], ['Last month', function () { return last(30, 'the last 30 days'); }]];
  function options() {
    var w = '<option value="">Week of the year</option>', m = '<option value="">Month of the year</option>', mon = monday(today), d = date(today), i;
    for (i = 0; i < 53; i++) { w += '<option value="' + mon + '">Week ' + weekNo(mon) + ': ' + nice(mon) + ' to ' + nice(plus(mon, 6), i > 0 && mon.slice(0, 4) !== today.slice(0, 4)) + '</option>'; mon = plus(mon, -7); }
    for (i = 0; i < 24; i++) { var f = new Date(Date.UTC(d.getUTCFullYear(), d.getUTCMonth() - i, 1)); m += '<option value="' + iso(f) + '">' + MONTHS[f.getUTCMonth()] + ' ' + f.getUTCFullYear() + '</option>'; }
    return '<select aria-label="Week of the year" data-kind="week">' + w + '</select><select aria-label="Month of the year" data-kind="month">' + m + '</select>';
  }

  /* ---------- drawing help ---------- */
  function tipOn(box) { var t = document.createElement('div'); t.className = 'tip'; t.hidden = true; box.appendChild(t); return function (html, x, y) { if (!html) { t.hidden = true; return; } t.innerHTML = html; t.hidden = false; var w = t.offsetWidth, room = box.clientWidth; t.style.left = Math.max(0, Math.min(room - w, x - w / 2)) + 'px'; t.style.top = (y - t.offsetHeight - 12) + 'px'; }; }
  var table = function (heads, rows) { return '<details class="numbers-table"><summary>Show as a table</summary><div class="scroll"><table><thead><tr>' + heads.map(function (h) { return '<th scope="col">' + esc(h) + '</th>'; }).join('') + '</tr></thead><tbody>' + rows.map(function (r) { return '<tr>' + r.map(function (c) { return '<td>' + esc(show(c)) + '</td>'; }).join('') + '</tr>'; }).join('') + '</tbody></table></div></details>'; };

  /* ---------- measures with a trend ---------- */
  var MEASURES = [['registered', 'Workers registered'], ['forms', 'Forms filled in'], ['claims_filed', 'Claims sent to the board'], ['claims_paid', 'Claims paid'], ['hours_on_site', 'Hours at work sites'], ['claims_followed_up', 'Claim follow-ups']];
  function measures(data, p, from) {
    var by = {}; data.tiles.forEach(function (t) { t.rows.forEach(function (r) { var o = by[r[0]] = by[r[0]] || {}; t.columns.forEach(function (c, i) { if (i) o[c.name] = num(r[i]) || 0; }); }); });
    var sum = function (k, a, b) { var s = 0; for (var x = a; x <= b; x = plus(x, 1)) s += (by[x] || {})[k] || 0; return s; };
    var box = main.querySelector('.metrics'); box.innerHTML = ''; box.classList.remove('old');
    MEASURES.forEach(function (m) {
      var now = sum(m[0], p.from, p.to), then = sum(m[0], p.pFrom, p.pTo), diff = now - then, pct = then ? Math.round(Math.abs(diff) / then * 100) : null;
      var arrow = diff ? '<svg width="13" height="12" viewBox="0 0 13 12" aria-hidden="true"><path fill="' + INK + '" d="' + (diff > 0 ? 'M6.500 0 13 12H0z' : 'M6.500 12 0 0h13z') + '"/></svg>' : '';
      if (pct === 0) arrow = '';
      var words = !diff ? 'Same as the period before' : pct === 0 ? 'About the same as the period before' : '<b>' + (diff > 0 ? 'Up ' : 'Down ') + (pct === null ? show(Math.abs(diff)) : pct + '%') + '</b> from ' + show(then);
      var el = document.createElement('div'); el.innerHTML = '<h3>' + m[1] + '</h3><p class="big">' + show(now) + '</p><p class="change">' + arrow + '<span>' + words + '</span></p><div class="plot"></div>'; box.appendChild(el);
      var line = []; for (var x = from; x <= p.to; x = plus(x, 1)) line.push({ day: x, v: (by[x] || {})[m[0]] || 0 });
      trend(el.querySelector('.plot'), line, p, m[1]);
    });
  }
  function trend(box, line, p, name) {
    var W = 340, H = 104, L = 2, R = 8, TOP = 14, BASE = 80, max = d3.max(line, function (d) { return d.v; }) || 1;
    var x = d3.scaleLinear([0, line.length - 1], [L, W - R]), y = d3.scaleLinear([0, max], [BASE, TOP]);
    var svg = d3.select(box).append('svg').attr('viewBox', '0 0 ' + W + ' ' + H).attr('role', 'img').attr('tabindex', 0).attr('aria-label', name + ' per day, ' + nice(line[0].day) + ' to ' + nice(p.to) + '. Highest ' + show(max) + '.');
    var first = line.findIndex(function (d) { return d.day >= p.from; }), half = (x(1) - x(0)) / 2;
    if (first > 0) { var from = p.from === p.to ? x(first) - half : x(first); svg.append('rect').attr('x', from).attr('y', TOP - 8).attr('width', Math.max(4, Math.min(W - R + half, x(line.length - 1) + (p.from === p.to ? half : 0)) - from)).attr('height', BASE - TOP + 8).attr('fill', '#ffb71b').attr('fill-opacity', .28); }
    svg.append('line').attr('x1', L).attr('x2', W - R).attr('y1', BASE).attr('y2', BASE).attr('stroke', '#c6dbd9').attr('stroke-width', 1.5);
    var curve = d3.curveMonotoneX;
    svg.append('path').attr('fill', PEACOCK).attr('fill-opacity', .1).attr('d', d3.area(function (d, i) { return x(i); }, BASE, function (d) { return y(d.v); }).curve(curve)(line));
    svg.append('path').attr('fill', 'none').attr('stroke', PEACOCK).attr('stroke-width', 2.2).attr('stroke-linejoin', 'round').attr('d', d3.line(function (d, i) { return x(i); }, function (d) { return y(d.v); }).curve(curve)(line));
    var end = line[line.length - 1]; svg.append('circle').attr('cx', x(line.length - 1)).attr('cy', y(end.v)).attr('r', 4).attr('fill', PEACOCK).attr('stroke', '#fff').attr('stroke-width', 2);
    svg.append('text').attr('x', L).attr('y', H - 5).text(nice(line[0].day)); svg.append('text').attr('x', W - R).attr('y', H - 5).attr('text-anchor', 'end').text(nice(p.to));
    var tip = tipOn(box), dot = svg.append('circle').attr('r', 5).attr('fill', PEACOCK).attr('stroke', '#fff').attr('stroke-width', 2).attr('visibility', 'hidden'), at = line.length - 1;
    function point(i) { at = Math.max(0, Math.min(line.length - 1, i)); var k = box.clientWidth / W, d = line[at]; dot.attr('cx', x(at)).attr('cy', y(d.v)).attr('visibility', 'visible'); tip('<b>' + show(d.v) + '</b><br>' + nice(d.day, true), x(at) * k, y(d.v) * k); }
    function off() { dot.attr('visibility', 'hidden'); tip(); }
    svg.on('pointermove pointerdown', function (e) { point(Math.round(x.invert(d3.pointer(e)[0]))); }).on('pointerleave blur', off).on('focus', function () { point(at); }).on('keydown', function (e) { var s = { ArrowLeft: -1, ArrowRight: 1 }[e.key]; if (s) { e.preventDefault(); point(at + s); } });
  }

  /* ---------- the funnel: each stage as wide as the number of people who reached it ---------- */
  var STAGES = [['met', 'Met by our team'], ['form_filled', 'Form filled in'], ['submitted', 'Sent to the board'], ['approved', 'Card approved'], ['claimed', 'Asked for a benefit'], ['paid', 'Benefit paid']];
  function funnel(t) {
    var row = t.rows[0] || [], v = STAGES.map(function (s) { return row[t.columns.findIndex(function (c) { return c.name === s[0]; })]; }), top = num(v[0]) || 1;
    var W = 460, ROW = 62, H = ROW * STAGES.length, box = main.querySelector('#funnel'), w = d3.scaleLinear([0, top], [3, 250]), CX = 125 + 0;
    var width = v.map(function (n) { return w(num(n) === null ? 5 : num(n)); });
    var svg = d3.select(box).append('svg').attr('viewBox', '0 0 ' + W + ' ' + H).attr('role', 'img').attr('aria-label', STAGES.map(function (s, i) { return s[1] + ' ' + show(v[i]); }).join(', '));
    var shade = d3.scaleLinear([0, STAGES.length - 1], ['#06343e', '#3d8d9b']).interpolate(d3.interpolateLab), tip = tipOn(box);
    STAGES.forEach(function (s, i) {
      var a = width[i], b = i + 1 < width.length ? width[i + 1] : width[i] * .82, y0 = i * ROW + 1, y1 = (i + 1) * ROW - 1, g = svg.append('g');
      g.append('path').attr('fill', shade(i)).attr('d', 'M' + (CX - a / 2) + ' ' + y0 + 'H' + (CX + a / 2) + 'L' + (CX + b / 2) + ' ' + y1 + 'H' + (CX - b / 2) + 'Z');
      g.append('rect').attr('x', 0).attr('y', y0).attr('width', W).attr('height', ROW).attr('fill', 'transparent');
      g.append('text').attr('class', 'strong').attr('x', 270).attr('y', y0 + 25).style('font-size', '20px').text(show(v[i]));
      g.append('text').attr('x', 270).attr('y', y0 + 44).style('font-size', '15px').text(s[1]);
      var before = i ? num(v[i - 1]) : null, share = before && num(v[i]) !== null ? Math.round(num(v[i]) / before * 100) : null;
      if (share !== null) g.append('text').attr('class', 'strong').attr('x', W).attr('y', y0 + 25).attr('text-anchor', 'end').style('font-size', '15px').text(share + '%');
      g.on('pointermove', function (e) { var q = d3.pointer(e, box); tip('<b>' + show(v[i]) + '</b> ' + s[1].toLowerCase() + (share !== null ? '<br>' + share + '% of the step before' : ''), q[0], q[1]); }).on('pointerleave', function () { tip(); });
    });
    box.insertAdjacentHTML('beforeend', table(['Step', 'Workers', 'Of the step before'], STAGES.map(function (s, i) { var b = i ? num(v[i - 1]) : null, n = num(v[i]); return [s[1], v[i], b && n !== null ? Math.round(n / b * 100) + '%' : '-']; })));
  }

  /* ---------- plain bars, for a few named groups ---------- */
  function bars(box, rows, unit) {
    if (!rows.length) { box.innerHTML = '<p class="empty">Nothing to show.</p>'; return; }
    var W = 460, ROW = 54, H = rows.length * ROW, x = d3.scaleLinear([0, d3.max(rows, function (r) { return num(r[1]) || 1; })], [0, W - 70]), tip;
    var svg = d3.select(box).append('svg').attr('viewBox', '0 0 ' + W + ' ' + H).attr('role', 'img').attr('aria-label', rows.map(function (r) { return r[0] + ' ' + show(r[1]); }).join(', ')); tip = tipOn(box);
    rows.forEach(function (r, i) {
      var n = num(r[1]), w = Math.max(3, n === null ? 6 : x(n)), y = i * ROW, g = svg.append('g');
      g.append('text').attr('x', 0).attr('y', y + 16).style('font-size', '15px').text(r[0]);
      g.append('path').attr('fill', n === null ? '#9dbdc0' : PEACOCK).attr('d', 'M0 ' + (y + 23) + 'h' + (w - 3) + 'q3 0 3 3v10q0 3-3 3H0z');
      g.append('text').attr('class', 'strong').attr('x', w + 9).attr('y', y + 37).style('font-size', '17px').text(show(r[1]));
      g.append('rect').attr('x', 0).attr('y', y).attr('width', W).attr('height', ROW).attr('fill', 'transparent').on('pointermove', function (e) { var q = d3.pointer(e, box); tip('<b>' + show(r[1]) + '</b> ' + unit + '<br>' + esc(r[0]), q[0], q[1]); }).on('pointerleave', function () { tip(); });
    });
  }

  /* ---------- home states: one square for each state and territory, roughly where it lies ---------- */
  var PLACES = 'JK 3 0 Jammu and Kashmir|LA 4 0 Ladakh|PB 2 1 Punjab|CH 3 1 Chandigarh|HP 4 1 Himachal Pradesh|HR 2 2 Haryana|DL 3 2 Delhi|UK 4 2 Uttarakhand|SK 5 2 Sikkim|AR 8 2 Arunachal Pradesh|RJ 2 3 Rajasthan|UP 3 3 Uttar Pradesh|BR 4 3 Bihar|WB 5 3 West Bengal|ML 6 3 Meghalaya|AS 7 3 Assam|NL 8 3 Nagaland|GJ 1 4 Gujarat|MP 2 4 Madhya Pradesh|CG 3 4 Chhattisgarh|JH 4 4 Jharkhand|TR 6 4 Tripura|MZ 7 4 Mizoram|MN 8 4 Manipur|DH 1 5 Dadra and Nagar Haveli and Daman and Diu|MH 2 5 Maharashtra|TG 3 5 Telangana|OD 4 5 Odisha|GA 1 6 Goa|KA 2 6 Karnataka|AP 3 6 Andhra Pradesh|KL 2 7 Kerala|TN 3 7 Tamil Nadu|PY 4 7 Puducherry|LD 1 8 Lakshadweep|AN 6 8 Andaman and Nicobar Islands'
    .split('|').map(function (s) { var m = s.match(/^(\w+) (\d) (\d) (.+)$/); return { id: m[1], x: +m[2] - 1, y: +m[3], name: m[4] }; });
  var ALSO = { orissa: 'odisha', pondicherry: 'puducherry', uttaranchal: 'uttarakhand', chattisgarh: 'chhattisgarh', 'new delhi': 'delhi', 'nct of delhi': 'delhi', 'tamilnadu': 'tamil nadu' };
  function states(t) {
    var box = main.querySelector('#states'), found = {}, other = [];
    t.rows.forEach(function (r) { var k = String(r[0]).trim().toLowerCase().replace(/&/g, 'and'); k = ALSO[k] || k; var p = PLACES.filter(function (q) { return q.name.toLowerCase() === k; })[0]; if (p) found[p.id] = r[1]; else other.push(r); });
    var S = 54, W = S * 8, H = S * 9, away = PLACES.filter(function (p) { return p.id !== 'TG'; }), max = d3.max(away, function (p) { return num(found[p.id]) || 0; }) || 1;
    var shade = d3.scaleSqrt([0, max], ['#d5e8e7', PEACOCK]).interpolate(d3.interpolateLab).clamp(true), tip;
    var svg = d3.select(box).append('svg').attr('viewBox', '0 0 ' + W + ' ' + H).attr('role', 'img').attr('aria-label', 'Workers by home state. The numbers are in the table below.'); tip = tipOn(box);
    PLACES.forEach(function (p) {
      var v = found[p.id], has = v !== undefined, n = num(v), fill = !has ? '#fff' : n === null ? '#e4f0ef' : shade(n), dark = has && n !== null && d3.lab(fill).l < 54, g = svg.append('g').attr('transform', 'translate(' + p.x * S + ' ' + p.y * S + ')');
      g.append('rect').attr('x', 1.5).attr('y', 1.5).attr('width', S - 3).attr('height', S - 3).attr('rx', 4).attr('fill', fill).attr('stroke', has ? 'none' : '#c6dbd9').attr('stroke-width', 1.5);
      g.append('text').attr('x', S / 2).attr('y', has ? 21 : S / 2 + 5).attr('text-anchor', 'middle').attr('class', dark ? 'light' : has ? 'strong' : '').style('font-size', '16px').style('font-weight', 600).text(p.id);
      if (has) g.append('text').attr('x', S / 2).attr('y', 40).attr('text-anchor', 'middle').attr('class', dark ? 'light' : 'strong').style('font-size', '17px').text(show(v));
      g.on('pointermove', function () { var k = box.clientWidth / W; tip('<b>' + (has ? show(v) : 'None') + '</b><br>' + p.name, (p.x + .5) * S * k, p.y * S * k + 6); }).on('pointerleave', function () { tip(); });
    });
    var rows = t.rows.slice().sort(function (a, b) { return (num(b[1]) || 0) - (num(a[1]) || 0); }).map(function (r) { return [r[0] === 'unknown' ? 'Not recorded' : r[0], r[1]]; });
    box.insertAdjacentHTML('beforeend', table(['Home state', 'Workers'], rows)); return rows;
  }

  /* ---------- the field team ---------- */
  function team(list, week, regions) {
    var by = {}, t = tile(week, 'techs_last_7_days'), at = function (n) { return t.columns.findIndex(function (c) { return c.name === n; }); }; t.rows.forEach(function (r) { by[r[0]] = r; });
    var cell = function (code, n) { var r = by[code]; return r ? show(r[at(n)]) : '0'; }, NAMES = { active: 'Active', invited: 'Not joined yet', on_leave: 'On leave', exited: 'Left' };
    main.querySelector('#team').innerHTML = !list.items.length ? '<p class="empty">No one is in the field team yet. Add people in the Ankita Field app.</p>' : '<div class="scroll"><table><thead><tr><th scope="col">Name</th><th scope="col">Join</th><th scope="col">District</th><th scope="col">Status</th><th scope="col">Forms</th><th scope="col">Hours at sites</th><th scope="col">Corrected</th></tr></thead><tbody>' + list.items.map(function (x) {
      var place = regions.filter(function (r) { return r.id === x.assigned_region_id; })[0] || {}, district = place.district || place.state || '', pct = by[x.employee_code] ? by[x.employee_code][at('fields_corrected_pct')] : null;
      return '<tr><td>' + esc(x.full_name) + '<br><small>' + esc(x.employee_code) + '</small></td><td>' + (x.status === 'active' || x.status === 'invited' ? '<button class="btn quiet small" type="button" data-code="' + esc(x.id) + '" data-who="' + esc(x.employee_code) + '">Give a code</button>' : '') + '</td><td>' + esc(district) + '</td><td>' + esc(NAMES[x.status] || x.status) + '</td><td>' + cell(x.employee_code, 'enrollments') + '</td><td>' + cell(x.employee_code, 'hours_on_site') + '</td><td>' + (pct === null || pct === undefined ? '-' : show(Math.round(pct)) + '%') + '</td></tr>';
    }).join('') + '</tbody></table></div>' + (list.has_more ? '<p class="soft">The first ' + list.items.length + ' are shown.</p>' : '');
  }
  function giveCode(b) {
    var out = main.querySelector('#code'), who = b.getAttribute('data-who'); b.disabled = true;
    app.api('POST', '/v1/admin/techs/' + b.getAttribute('data-code') + '/enrollment-code').then(function (c) {
      out.innerHTML = '<div class="once" role="status" tabindex="-1">One-time code for <strong>' + esc(who) + '</strong><bdi>' + esc(c.code) + '</bdi>It works once, for 24 hours, to join on one phone or browser. Any earlier unused code has stopped working. It is not shown again.</div>'; out.firstChild.focus();
    }).catch(function (e) { out.innerHTML = '<p class="wrong" role="alert">' + esc(e.status === 403 || e.status === 404 ? 'You cannot give a code to this person.' : app.trouble(e)) + '</p>'; }).then(function () { b.disabled = false; });
  }

  /* ---------- workers and their cards: counts, search, and one record at a time ---------- */
  var CARD = { approved: 'Approved', filled: 'Filled in, not sent yet', waiting: 'With the board', renewal: 'Being renewed', lapsed: 'The date on the card is over', not_approved: 'Not approved', rejected: 'Rejected', not_applied: 'No form yet' };
  var GOT = { yes: 'Yes', no: 'No', unknown: 'Not written down' }, CHECK = { registration_clash: 'The card number is also on somebody else', registration_odd: 'The card number is not written as usual', maybe_twice: 'Maybe listed twice' };
  var pick = function (name, label, map) { return '<label>' + label + '<select name="' + name + '"><option value="">Any</option>' + Object.keys(map).map(function (k) { return '<option value="' + k + '">' + map[k] + '</option>'; }).join('') + '</select></label>'; };
  function recordsPart(sum) {
    var t = sum.total, line = function (r) { return '<tr><td>' + esc(r.district || 'Not written down') + '</td>' + [r.workers, r.approved, r.card_received, r.to_send, r.waiting, r.needs_check, r.without_phone].map(function (v) { return '<td>' + show(v) + '</td>'; }).join('') + '</tr>'; };
    return '<section class="records"><div class="wrap"><h2>Workers and their cards</h2><p>' + show(t.workers) + ' workers. ' + show(t.approved) + ' cards approved, and ' + show(t.card_received) + ' written down as received.</p>' +
      '<div class="scroll by-district"><table><thead><tr><th scope="col">District</th><th scope="col">Workers</th><th scope="col">Approved</th><th scope="col">Card received</th><th scope="col">Not sent yet</th><th scope="col">With the board</th><th scope="col">To check</th><th scope="col">No mobile</th></tr></thead><tbody>' + sum.districts.map(line).join('') + '</tbody></table></div>' +
      '<form id="search" class="search" novalidate><label class="wide">Card number, phone number or full name<input name="q" autocomplete="off" spellcheck="false" maxlength="80"></label>' + pick('card_status', 'Card', CARD) + pick('card_received', 'Received', GOT) +
      '<label class="tick"><input type="checkbox" name="needs_check"> Only records to check</label><button class="btn" type="submit">Search</button></form><div id="hits" aria-live="polite"></div></div></section>';
  }
  var search = 0;
  function searchFor(f, after) {
    var q = f.elements.q.value.trim(), digits = q.replace(/[\s-]/g, ''), p = new URLSearchParams({ limit: 25 }), hits = main.querySelector('#hits'), mine = ++search;
    if (q) p.set(/^(\+?91|0)?[6-9]\d{9}$/.test(digits) ? 'phone' : /\d/.test(q) ? 'registration_no' : 'name', q);
    ['card_status', 'card_received'].forEach(function (k) { if (f.elements[k].value) p.set(k, f.elements[k].value); }); if (f.elements.needs_check.checked) p.set('needs_check', 'true'); if (after) p.set('after', after);
    return app.api('GET', '/v1/records?' + p).then(function (l) {
      if (mine !== search || !hits.isConnected) return;
      asked = shown = null; late = '';      // the open record goes with the old list
      if (!l.items.length) { hits.innerHTML = '<p class="empty">No worker in your districts fits this.</p>'; return; }
      hits.innerHTML = '<p class="soft">Names are shortened here. Every record you open is logged.</p><div class="scroll"><table class="hits"><thead><tr><th scope="col">Name</th><th scope="col">Record</th><th scope="col">District</th><th scope="col">Card</th><th scope="col">Received</th><th scope="col">Last camp</th><th scope="col">To check</th></tr></thead><tbody>' +
        l.items.map(function (r) { return '<tr><td>' + esc(r.display_name) + '</td><td><button class="btn quiet small" type="button" data-open="' + esc(r.worker_id) + '">Open</button></td><td>' + esc(r.district || '') + '</td><td>' + CARD[r.card_status] + (r.form_on_its_way && ['filled', 'waiting'].indexOf(r.card_status) < 0 ? '. A new form is ' + (r.form_on_its_way === 'filled' ? 'filled in, not sent yet' : 'with the board') : '') + '</td><td>' + GOT[r.card_received] + '</td><td>' + (r.last_camp ? nice(r.last_camp, true) : '-') + '</td><td>' + (r.needs_check.map(function (c) { return CHECK[c] || esc(c); }).join('. ') || '-') + '</td></tr>'; }).join('') +
        '</tbody></table></div>' + (l.has_more ? '<p><button class="btn quiet" type="button" data-more="' + esc(l.next_after) + '">Next 25</button></p>' : '') + '<div id="one" tabindex="-1"></div>';
    }).catch(function (x) { throw mine !== search || !hits.isConnected ? { code: 'ended' } : x; });
  }
  var asked = null, shown = null;      // the record asked for last, and the one on the page
  // After a save the page shows the record anew, but not over another one that somebody has gone on to meanwhile.
  var late = '';
  function stillHere(id) { if (!asked || asked.id !== id) { late = id; throw { code: 'ended' }; } }
  function openRecord(id, reason, saved) {
    var box = main.querySelector('#one'), mine = asked = { id: id, why: reason };      // two at once: the one asked for last is shown, whichever answer comes first
    return Promise.all([app.api('GET', '/v1/workers/' + id + '/record' + (reason ? '?reason=' + encodeURIComponent(reason) : '')), reason ? app.api('GET', '/v1/workers/' + id + '/enrollments') : [], reason && may('manage_claims') ? app.api('GET', '/v1/workers/' + id + '/case?reason=' + encodeURIComponent(reason)) : null, reason && may('manage_claims') && app.me.ui_mode === 'admin' && (app.me.all_regions || app.me.regions.length > 1) ? app.api('GET', '/v1/me/regions') : []]).then(function (both) {
      if (mine !== asked) throw { code: 'ended' };
      shown = mine; late = '';
      var r = both[0], list = both[1].slice().sort(function (a, b) { return a.id < b.id ? 1 : -1; });      // the newest form first: ids are made in the order of time
      var row = function (k, v) { return v ? '<dt>' + k + '</dt><dd>' + v + '</dd>' : ''; }, yes = function (v) { return v === undefined || v === null ? '' : v ? 'Yes' : 'No'; };
      box.innerHTML = '<div class="record" data-why="' + esc(reason || '') + '"><h3>' + esc(r.name) + '</h3><dl>' + row('Card', CARD[r.card_status] + (r.is_renewal && r.card_status !== 'renewal' ? ', a renewal' : '')) + row('Card received', GOT[r.card_received]) + row('Card number', esc(r.registration_no || '')) + row('Good until', r.valid_until ? nice(r.valid_until, true) : '') +
        row('Receipt number', esc(r.receipt_no || '')) + row('Phone', esc(r.phone || 'None')) + row('Village', esc(r.village || '')) + row('District', esc(r.district || '')) + row('E-Shram', yes(r.has_eshram)) + row('PMSBY', yes(r.has_pmsby)) + row('Health screening', yes(r.health_screened)) +
        row('Camps', r.camps.map(function (c) { return (c.date ? nice(c.date, true) : 'No date') + ', ' + esc([c.site, c.mandal, c.district].filter(Boolean).join(', ')) + (c.field_worker ? ' (' + esc(c.field_worker) + ')' : ''); }).join('<br>')) + row('To check', (r.needs_check || []).map(function (c) { return CHECK[c] || esc(c); }).join('<br>')) + '</dl>' +
        (r.masked ? !may('view_pii') ? '' : '<form id="why" class="search" novalidate data-id="' + esc(id) + '"><label class="wide">Why do you need the full details? This is logged with your name.<input name="reason" maxlength="200" autocomplete="off"></label><button class="btn" type="submit">Show full details</button></form>'
          : !may('manage_claims') ? '' : '' + (r.pin_paused ? '<p class="note">Too many wrong tries: the worker’s PIN does not work for now. With a code from you they can make a new one.</p>' : '') + '<p>For a worker without a phone of their own, or who forgot their PIN, once you know who they are:</p><button class="btn quiet" type="button" data-signin="' + esc(id) + '">Give a sign-in code</button>') + '<div class="given" aria-live="polite"></div>' + (r.masked || !may('manage_claims') ? '' : cardStep(id, r, list) + casePart(both[2]) + movePart(id, both[3])) + recordSteps(id) + '</div>'; box.focus();
    }).catch(function (x) { 
      if (mine !== asked) {
        if (saved && shown && shown.id === id && asked === shown) return openRecord(id, reason);      // the one asked for after it did not open
        if (saved) late = id;
        throw { code: 'ended' };
      }
      asked = shown;
      // the other record does not open, and what was saved meanwhile on this one is not on the page yet
      var unseen = shown && late === shown.id; late = ''; if (!unseen) throw x;
      return openRecord(shown.id, shown.why).then(function () { throw x; }, function (y) { throw y.code === 'ended' ? y : x; });
    });
  }
  function signInCode(b) {
    var out = b.parentNode.querySelector('.given'); b.disabled = true;
    return app.api('POST', '/v1/workers/' + b.getAttribute('data-signin') + '/sign-in-code').then(function (c) { out.innerHTML = '<div class="once" role="status">Code for this worker<bdi>' + esc(c.code) + '</bdi>It works once, for 24 hours. The worker picks “I have a code from Ankita’s staff” and then makes a PIN. It is not shown again.</div>'; }).finally(function () { b.disabled = false; });
  }
  var fault = function (e) { return '<p class="wrong" role="alert">' + esc(e.status === 422 ? 'Write a reason of at least 3 letters.' : e.status === 404 ? 'This worker is not in your districts.' : app.trouble(e)) + '</p>'; };
  // Above the open record, or where one would be.
  function hitch(e) { var h = main.querySelector('#one .given') || main.querySelector('#one') || main.querySelector('#hits'); if (e.code !== 'ended' && h) { h.innerHTML = fault(e); h.scrollIntoView({ block: 'nearest' }); } }
  // Above what was found before, which stays.
  function noHits(e) { var h = main.querySelector('#hits'), old = h && h.querySelector(':scope > .wrong'); if (e.code === 'ended' || !h) return; if (old) old.remove(); h.insertAdjacentHTML('afterbegin', fault(e)); h.scrollIntoView({ block: 'nearest' }); }

  /* ---------- people and roles: only the admin gets here ---------- */
  var MAY = { view_pii: 'Open a worker’s full details, with a reason', work_cases: 'Work on forms, cards and claims, put a worker’s name, age and mobile right, and give sign-in codes', hide_worker: 'Hide a record', manage_techs: 'Manage the field team', emulate_tech: 'See the app the way a field tech sees it',
    export_data: 'Download data', view_social_category: 'See the social category', confirm_erase: 'Say yes for the field team when a record is deleted for good', manage_users: 'Manage people and roles, and finish deleting a record' };
  var BASE = { super_admin: 'Everywhere, on the web', state_admin: 'A whole state, on the web', district_coordinator: 'Chosen districts, on the web', field_tech: 'One district, in the Field app and on the web' };
  var PINS = { set: 'Made', open: 'Can make one now', closed: 'Ran out of time' };
  var REFUSED = { saved_unseen: 'It is saved, but the page did not load again. Open it once more before you go on.', changed_since: 'The record was changed again after this, so the older change is not made. If it is still right, open the record and write it there.', form_sent_already: 'This form has gone to the board already. Open the record again.', already_resolved: 'Somebody has decided about this already. Open this page again.', patch_unavailable: 'The change can no longer be read.', duplicate_phone: 'Somebody with this mobile number is on the list already.', duplicate_name: 'There is a role with this name already.', role_in_use: 'Give the people with this role another one first.', own_access: 'Another admin has to change your own access.', last_admin: 'There has to be at least one admin.',
    version_conflict: 'Somebody else changed this. Open it again.', checks_missing: 'Somebody else has to say yes first. Open this page again.', approved_already: 'Another admin has approved already. Open this page again to finish it.', not_family: 'The worker answers for themselves here.', same_person: 'Each yes has to come from a different person.', worker_hidden: 'This record is hidden. Bring it back first, so that the worker can sign in and say yes.', already_asked: 'Somebody has asked for this already.', person_off: 'Switch this person on first.', claim_exists: 'There is an open claim for this already.', scheme_not_active: 'This is not open for this worker now. Open the record again.', claim_not_draft: 'This claim has gone to the board already. Open this page again.', invalid_transition: 'Somebody else changed this claim. Open this page again.', nominee_chosen: 'The worker chose a nominee before they died. That stays.', claim_filed: 'The family’s claim is with the board. Take the claim back first.', birth_date_known: 'The date of birth is written down, so the age follows from it.', worker_deceased: 'The worker has died.', other_kind: 'Field and office access are kept apart. Switch this one off and add the person again.' };
  var FIELDS = { 'worker.age_declared': 'Write the age in years, 18 or more.', 'dependant.age': 'Write the age in years.', 'nominees[0].age': 'Write the age in years.', 'nominees[0].guardian_name': 'The nominee is under 18: write the name of an adult who looks after the money.', died_on: 'This date cannot be right. Look at the certificate once more.', board_ref_no: 'Write the board’s number with letters and digits only.', amount_inr: 'Write how much was paid, in whole rupees.', name: 'Write a name.', phone: 'Write a mobile number with 10 digits.', 'worker.phone': 'Write a mobile number with 10 digits.', region_ids: 'Choose where this person works.', role_id: 'Choose a role.', perms: 'This role cannot do that.' };
  function refusal(e) { if (e.say) return e.say; var f = e.more && e.more.errors && e.more.errors[0]; return REFUSED[e.code] || (f && FIELDS[f.field]) || (e.status === 422 ? 'Write a reason of at least 3 letters.' : e.status === 404 ? 'This is not in the list any more.' : app.trouble(e)); }
  var option = function (v, text, on) { return '<option value="' + esc(v) + '"' + (on ? ' selected' : '') + '>' + esc(text) + '</option>'; };
  var tickbox = function (name, v, text, on) { return '<label class="tick"><input type="checkbox" name="' + name + '" value="' + esc(v) + '"' + (on ? ' checked' : '') + '> ' + esc(text) + '</label>'; };
  // One send at a time, and the answer in the form it belongs to.
  // Whoever has gone on to another record or page meanwhile reads a refusal above that one. A form that is saved stays shut when the page does not load again, so that nothing is written down twice.
  function send(f, work) {
    var out = f.querySelector('.wrong'), bs = [].slice.call(f.querySelectorAll('button')), at = asked, page = wanted; out.textContent = ''; bs.forEach(function (b) { b.disabled = true; });
    return work().catch(function (e) {
      if (e.code === 'ended') return;
      out.textContent = refusal(e); if (e.code === 'saved_unseen') return true; if (f.isConnected && asked === at && wanted === page) return;
      tell('What you saved before you went on ' + (e.status === 0 || e.status >= 500 ? 'may not have gone through. Look before you do it again. ' : 'did not go through. ') + refusal(e));
    }).then(function (saved) { if (!saved) bs.forEach(function (b) { b.disabled = false; }); });
  }
  var later = '';      // for the page that is still loading
  function tell(text) { if (!main.querySelector('.views') || main.querySelector('.views [aria-current][data-view=' + wanted + ']')) said2(text); else later = text; }
  // What is saved is saved, also when the page with it does not load after that.
  // The note about it is said all the same; one that asks for something more is also said to whoever has gone on.
  function fresh(page, note, more) { return page.catch(function (x) { if (x.code === 'ended') { if (more) tell(note); throw x; } throw { code: 'saved_unseen', say: (note ? note + ' ' : '') + REFUSED.saved_unseen }; }); }
  function people() {
    return Promise.all([app.api('GET', '/v1/admin/access/people'), app.api('GET', '/v1/admin/access/roles'), app.api('GET', '/v1/me/regions')]).then(function (r) {
      var list = r[0], roles = r[1].roles, choices = r[1].choices, regions = r[2], role = function (id) { return roles.filter(function (x) { return x.id === id; })[0]; };
      var place = function (id) { var x = regions.filter(function (g) { return g.id === id; })[0]; return x ? x.district || x.state + ' (whole state)' : 'Another place'; };
      var where = function (p) { return p.base_role === 'super_admin' ? 'Everywhere' : p.region_ids.map(place).join(', '); };
      function personForm(p) {
        var may = p ? roles.filter(function (x) { return (x.base_role === 'field_tech') === (p.kind === 'field'); }) : roles;
        return '<form class="search person" novalidate' + (p ? ' data-id="' + esc(p.id) + '" data-kind="' + p.kind + '" data-version="' + p.version + '"' : '') + '><label class="wide">Name<input name="name" maxlength="200" autocomplete="off" value="' + esc(p ? p.name : '') + '"></label>' +
          '<label class="wide">' + (p && p.phone ? 'New mobile number, or leave empty to keep the one that ends in ' + esc(p.phone) : 'Mobile number') + '<input name="phone" type="tel" inputmode="numeric" maxlength="16" autocomplete="off"></label>' +
          '<label class="wide">Role<select name="role_id">' + (p ? '' : option('', 'Choose a role')) + may.map(function (x) { return option(x.id, x.name, p && p.role_id === x.id); }).join('') + '</select></label><fieldset class="wide where"></fieldset>' +
          (p ? tickbox('active', '1', 'May sign in', p.active) : '') + '<p class="wrong wide" role="alert"></p><button class="btn" type="submit">' + (p ? 'Save' : 'Add') + '</button>' + (p && p.phone && p.active ? '<button class="btn quiet" type="button" data-newpin="' + esc(p.id) + '">Let them make a new PIN</button>' : '') + (p && p.active && !p.you ? '<button class="btn quiet" type="button" data-lost="' + esc(p.id) + '">Their phone is lost</button>' : '') + (p ? '<button class="btn quiet" type="button" data-shut>Close</button>' : '') + '</form>';
      }
      // Where: one district for the field, any number for the office, everywhere for an admin.
      function whereFor(f, chosen) {
        var x = role(f.elements.role_id.value), box = f.querySelector('.where'), base = x && x.base_role, had = chosen || [].map.call(f.querySelectorAll('[name=region]:checked'), function (i) { return i.value; });
        box.innerHTML = !x ? '' : base === 'super_admin' ? '<p>An admin sees every district.</p>' : '<legend>' + (base === 'field_tech' ? 'Works in' : 'Sees') + '</legend>' + (base === 'field_tech' && f.getAttribute('data-id') ? '<p>Before you change the district, ask them to press “Sync now” and to finish their waiting forms. What they send afterwards goes to the new district.</p>' : '') + regions.filter(function (g) { return base !== 'field_tech' || g.district; }).map(function (g) {
          return '<label class="tick"><input type="' + (base === 'field_tech' ? 'radio' : 'checkbox') + '" name="region" value="' + esc(g.id) + '"' + (had.indexOf(g.id) >= 0 ? ' checked' : '') + '> ' + esc(g.district || g.state + ' (whole state)') + '</label>';
        }).join('');
      }
      function roleForm(x) {
        var base = x ? x.base_role : 'district_coordinator';
        return '<form class="search role" novalidate' + (x ? ' data-id="' + esc(x.id) + '" data-version="' + x.version + '"' : '') + '><label class="wide">Name of the role<input name="name" maxlength="60" autocomplete="off" value="' + esc(x ? x.name : '') + '"></label>' +
          (x ? '<input type="hidden" name="base" value="' + base + '">' : '<label class="wide">Works in<select name="base">' + Object.keys(choices).map(function (k) { return option(k, BASE[k], k === base); }).join('') + '</select></label>') + '<fieldset class="wide perms"></fieldset><p class="wrong wide" role="alert"></p><button class="btn" type="submit">' + (x ? 'Save' : 'Make the role') + '</button>' + (x ? '<button class="btn quiet" type="button" data-unrole="' + esc(x.id) + '">Remove the role</button><button class="btn quiet" type="button" data-shut>Close</button>' : '') + '</form>';
      }
      function permsFor(f, x) { f.querySelector('.perms').innerHTML = '<legend>May do</legend>' + choices[f.elements.base.value].map(function (k) { return tickbox('perm', k, MAY[k] || k, x && x.perms.indexOf(k) >= 0); }).join(''); }
      app.show(frame('people', 'People and roles', '<p>One mobile number is one sign-in. What it opens is what you give it here. People get a code by SMS and make a PIN the first time.</p>') +
        '<section><div class="wrap"><h2>Everybody with access</h2><div class="scroll"><table class="hits people"><thead><tr><th scope="col">Name</th><th scope="col">Change</th><th scope="col">Role</th><th scope="col">Where</th><th scope="col">Mobile ends in</th><th scope="col">PIN</th><th scope="col">Last here</th></tr></thead><tbody>' +
        list.map(function (p) { return '<tr' + (p.active ? '' : ' class="off"') + '><td>' + esc(p.name) + (p.you ? ' <small>(you)</small>' : '') + (p.active ? '' : '<br><small>Switched off</small>') + '</td><td><button class="btn quiet small" type="button" data-person="' + esc(p.id) + '" data-kind="' + p.kind + '">Change</button></td><td>' + esc(p.role_name) + '</td><td>' + esc(where(p)) + '</td><td>' + esc(p.phone || 'None yet') + '</td><td>' + (PINS[p.pin] || '-') + '</td><td>' + (p.last_seen_at ? nice(p.last_seen_at.slice(0, 10), true) : 'Never') + '</td></tr>'; }).join('') +
        '</tbody></table></div><div id="person" tabindex="-1"></div></div></section><section class="mist"><div class="wrap"><h2>Add a person</h2><p>They can sign in at once, and have 7 days to make their PIN.</p><div id="add">' + personForm() + '</div></div></section>' +
        '<section><div class="wrap"><h2>Roles</h2><p>The first four are fixed. Make others for people who need less, or something in between.</p><ul class="roles">' +
        roles.map(function (x) { return '<li><h3>' + esc(x.name) + '</h3><p class="soft">' + BASE[x.base_role] + '. ' + (x.people === 1 ? '1 person' : x.people + ' people') + '.</p><ul>' + x.perms.filter(function (k) { return MAY[k]; }).map(function (k) { return '<li>' + esc(MAY[k]) + '</li>'; }).join('') + '</ul>' + (x.built_in ? '' : '<button class="btn quiet small" type="button" data-role="' + esc(x.id) + '">Change</button>') + '</li>'; }).join('') +
        '</ul><div id="role" tabindex="-1"></div></div></section><section class="mist"><div class="wrap"><h2>Make a role</h2><div id="make">' + roleForm() + '</div></div></section></div>');
      whereFor(main.querySelector('#add form')); permsFor(main.querySelector('#make form'));
      var root = main.querySelector('.office'), again = function (note) { return fresh(people(), note).then(function () { said2(note); }); };
      root.addEventListener('change', function (e) { var f = e.target.form; if (e.target.name === 'role_id') whereFor(f); if (e.target.name === 'base') permsFor(f); });
      root.addEventListener('click', function (e) {
        var b = e.target.closest('button'); if (!b) return; var box, id;
        if ((id = b.getAttribute('data-person'))) { box = main.querySelector('#person'); var p = list.filter(function (x) { return x.id === id && x.kind === b.getAttribute('data-kind'); })[0]; box.innerHTML = '<div class="record"><h3>' + esc(p.name) + '</h3>' + personForm(p) + '</div>'; whereFor(box.querySelector('form'), p.region_ids); box.focus(); }
        if ((id = b.getAttribute('data-role'))) { box = main.querySelector('#role'); box.innerHTML = '<div class="record"><h3>' + esc(role(id).name) + '</h3>' + roleForm(role(id)) + '</div>'; permsFor(box.querySelector('form'), role(id)); box.focus(); }
        if (b.hasAttribute('data-shut')) b.closest('.record').remove();
        if ((id = b.getAttribute('data-newpin'))) send(b.form, function () { return app.api('POST', '/v1/admin/access/people/' + b.form.getAttribute('data-kind') + '/' + id + '/setup').then(function () { return again('The old PIN has stopped working. They have 7 days to make a new one at the next sign-in.'); }); });
        if (b.hasAttribute('data-lost') && !b.hasAttribute('data-sure')) { b.setAttribute('data-sure', ''); b.textContent = 'Yes, it is lost. Forms on it that were not sent are gone too'; }
        else if ((id = b.getAttribute('data-lost'))) send(b.form, function () { return app.api('POST', '/v1/admin/access/people/' + b.form.getAttribute('data-kind') + '/' + id + '/lost-phone').then(function () { return again('Signed out everywhere, and the app on that phone is closed. They sign in again on another phone, with a new SIM for the same number and their PIN. If the PIN may be known too, press Change and then the button for a new PIN.'); }); });
        if ((id = b.getAttribute('data-unrole'))) send(b.form, function () { return app.api('DELETE', '/v1/admin/access/roles/' + id).then(function () { return again('The role is gone.'); }); });
      });
      root.addEventListener('submit', function (e) {
        e.preventDefault(); var f = e.target, id = f.getAttribute('data-id'), v = f.elements, ticked = function (n) { return [].map.call(f.querySelectorAll('[name=' + n + ']:checked'), function (i) { return i.value; }); };
        if (f.matches('.person')) send(f, function () {
          var body = { name: v.name.value.trim(), role_id: v.role_id.value || null, region_ids: ticked('region') }; if (v.phone.value.trim() || !id) body.phone = v.phone.value.trim();
          if (id) { body.version = +f.getAttribute('data-version'); body.active = v.active.checked; }
          return app.api(id ? 'PATCH' : 'POST', '/v1/admin/access/people' + (id ? '/' + f.getAttribute('data-kind') + '/' + id : ''), body).then(function () { return again(id ? 'Saved. A change of access holds within 15 minutes.' : body.name + ' can sign in now, and makes a PIN the first time.'); });
        });
        if (f.matches('.role')) send(f, function () {
          var body = { name: v.name.value.trim(), perms: ticked('perm') }; if (id) body.version = +f.getAttribute('data-version'); else body.base_role = v.base.value;
          return app.api(id ? 'PATCH' : 'POST', '/v1/admin/access/roles' + (id ? '/' + id : ''), body).then(function () { return again(id ? 'Saved. A change holds within 15 minutes.' : 'The role is there. Give it to somebody above.'); });
        });
      });
    });
  }
  function said2(text) { var n = main.querySelector('#note'); if (n && text) { n.innerHTML = '<p class="note">' + esc(text) + '</p>'; scrollTo(0, 0); } }

  /* ---------- hidden records, and the last of the three yeses ---------- */
  var ASKED = { worker: 'The worker', field_tech: 'A field tech', admin: 'An admin' }, WHO = { field_tech: 'a field tech', super_admin: 'an admin', state_admin: 'the state office', district_coordinator: 'the district office' };
  var CANNOT = { died: 'The worker has died', cannot_reach: 'The worker cannot be reached' }, KIN = { spouse: 'husband or wife', child: 'son or daughter', parent: 'father or mother', sibling: 'brother or sister', other: 'other family' }, PAPERS = { family_proof: 'a paper that shows they are family', death_certificate: 'the death certificate' };
  function deleting() {
    return Promise.all([may('erase_worker') ? app.api('GET', '/v1/erasures') : [], may('hide_worker') ? app.api('GET', '/v1/admin/workers/hidden') : []]).then(function (r) {
      var yes = function (b) { return b ? '<b class="yes">Yes</b>' : 'Not yet'; };
      app.show(frame('deleting', 'Hidden and deleted records', '<p>Hiding can be undone. Deleting for good needs three people: the worker, a field tech and an admin. If the worker has died or cannot be reached, it takes the family and two admins.</p>') +
        (may('erase_worker') ? '<section><div class="wrap"><h2>To delete for good</h2><p>To start one, open the worker’s record. If the worker has died or cannot be reached, hide the record first. Then a field tech meets the family and looks at their papers, and two admins approve here. Until then it stays hidden.</p>' + (!r[0].length ? '<p class="empty">Nobody has asked for this.</p>' : '<ul class="roles">' + r[0].map(function (e) {
          var fam = e.family, last = function (text) { return '<form class="search last" novalidate data-id="' + esc(e.worker_id) + '"><label class="wide">' + text + ' After this nobody can bring the record back. Why is it deleted? This stays in the log, so write no names.<input name="reason" maxlength="200" autocomplete="off"></label><p class="wrong wide" role="alert"></p><button class="btn danger" type="submit">Delete for good</button></form>'; };
          return '<li><h3>' + esc(e.name) + '</h3><p class="soft">' + esc(e.district || '') + '. ' + ASKED[e.asked_by] + ' asked on ' + nice(e.asked_at.slice(0, 10), true) + (e.reason ? ': ' + esc(e.reason) : '') + '</p><dl class="checks">' + (fam ? '<dt>1. Hidden</dt><dd>' + yes(true) + '</dd><dt>2. The family, with papers</dt><dd>' + yes(true) + '</dd><dt>3. First admin</dt><dd>' + yes(!e.missing.length) + '</dd><dt>4. Second admin</dt><dd>' + yes(false) + '</dd></dl>' :
              '<dt>The worker</dt><dd>' + yes(e.worker_confirmed) + '</dd><dt>A field tech</dt><dd>' + yes(e.tech_confirmed) + '</dd><dt>An admin</dt><dd>' + yes(false) + '</dd></dl>') +
            (fam ? '<p>' + CANNOT[fam.cannot] + '. ' + esc(fam.name) + ' (' + KIN[fam.relation] + ') said yes. The field tech has seen ' + fam.papers.map(function (x) { return PAPERS[x]; }).join(' and ') + '.</p>' : '') +
            (e.worker_used_staff_code && !fam ? '<p class="strong">This worker signed in with a code from our staff in the last 30 days, not only with their own phone. Make sure that it was them.</p>' : '') +
            (fam && e.missing.length ? '<form class="approve" novalidate data-id="' + esc(e.worker_id) + '"><p>Nothing is deleted yet. Another admin has to approve after you.</p><p class="wrong" role="alert"></p><button class="btn" type="submit">Approve as the first admin</button></form>' :
              fam && e.you_approved ? '<p class="strong">You have approved. Another admin has to finish it from their own sign-in.</p>' :
              e.missing.length ? '' : last(fam ? 'You are the second admin.' : 'You are the last of the three.')) +
            '<form class="stop" novalidate data-id="' + esc(e.worker_id) + '"><p class="wrong" role="alert"></p><button class="btn quiet small" type="submit">No, keep the record</button></form></li>';
        }).join('') + '</ul>') + '</div></section>' : '') +
        (may('hide_worker') ? '<section class="mist"><div class="wrap"><h2>Hidden</h2>' + (!r[1].length ? '<p class="empty">No hidden records in your districts.</p>' : '<div class="scroll"><table class="hits"><thead><tr><th scope="col">Name</th><th scope="col">Bring back</th><th scope="col">District</th><th scope="col">Hidden on</th><th scope="col">By</th><th scope="col">Why</th></tr></thead><tbody>' + r[1].map(function (h) {
          return '<tr><td>' + esc(h.name) + '</td><td><form class="back" novalidate data-id="' + esc(h.worker_id) + '"><button class="btn quiet small" type="submit">Bring back</button><p class="wrong" role="alert"></p></form></td><td>' + esc(h.district || '') + '</td><td>' + nice(h.hidden_at.slice(0, 10), true) + '</td><td>' + (WHO[h.hidden_by] || '-') + '</td><td>' + esc(h.reason || '') + (h.asked ? '<br><b>Asked to be deleted for good</b>' : '') + '</td></tr>';
        }).join('') + '</tbody></table></div>') + '</div></section>' : '') + '</div>');
      main.querySelector('.office').addEventListener('submit', function (e) {
        e.preventDefault(); var f = e.target, id = f.getAttribute('data-id'), done = function (note, more) { return function () { return fresh(deleting(), note, more).then(function () { said2(note); }); }; };
        if (f.matches('.back')) send(f, function () { return app.api('POST', '/v1/admin/workers/' + id + '/restore').then(function (r) { return done((r.number_taken ? 'The number on their card is somebody else’s now: look at the card, open the record and write the number down again. ' : '') + (r.shares_phone ? 'The record is back. Somebody else uses the same mobile now, so the code by SMS alone no longer opens either record: search for the number, and give a sign-in code to everybody who has no PIN and no card number.' : 'The record is back.'), r.number_taken || r.shares_phone)(); }); });
        if (f.matches('.stop')) send(f, function () { return app.api('DELETE', '/v1/workers/' + id + '/erasure').then(done('The record stays. Nothing was deleted.')); });
        if (f.matches('.approve')) send(f, function () { return app.api('POST', '/v1/admin/workers/' + id + '/erasure/approve').then(done('Approved. Now another admin has to finish it.')); });
        if (f.matches('.last')) send(f, function () { return app.api('POST', '/v1/admin/workers/' + id + '/erase', { reason: f.elements.reason.value.trim() }).then(done('The record is deleted for good.')); });
      });
    });
  }
  // What became of the form at the board, step by step. Benefits open for the worker only when the card is written down as approved.
  var IST = function () { return new Date(Date.now() + 19800000).toISOString().slice(0, 10); };
  // The form on its way comes first; under it the card that is there, to put right or to renew. Somebody who is only on the NGO's list has neither, and gets their first card here.
  var cardStep = function (id, r, all) {
    var last = function (s) { return all.filter(function (e) { return s.indexOf(e.status) >= 0; }).sort(function (a, b) { return (a.enrolled_on || '') < (b.enrolled_on || '') ? 1 : -1; })[0]; };
    var way = last(['captured', 'submitted']), card = last(['approved']) || last(['lapsed']), over = card && (card.status === 'lapsed' || card.valid_until < IST()), newest = way && way.status === 'submitted' ? way : card || way || all[0];
    var box = function (on, of) { return '<label class="wide">Number on the card<input name="number" maxlength="40" autocomplete="off" spellcheck="false" value="' + esc((card && card.registration_no) || r.registration_no || '') + '"></label><label>Date of the approval or renewal<input type="date" name="on" max="' + IST() + '"' + (on ? ' value="' + esc(on) + '"' : '') + '></label><label>Card for<select name="term">' + (of ? '' : option('', 'Choose')) + Object.keys(TERM).map(function (k) { return option(k, TERM[k], of && of.membership_term === k); }).join('') + '</select></label>'; };
    var boxes = box(card && (!way || way.status === 'captured') && card.enrolled_on, newest);
    var go = function (step, text, cls) { return '<button class="btn ' + (cls || '') + '" type="submit" data-step="' + step + '">' + text + '</button>'; }, line = function (t) { return '<p class="wide">' + t + '</p>'; };
    var part = (card ? line(over ? 'The date on the card is over since ' + nice(card.valid_until, true) + '.' : 'Approved. The card is good until ' + nice(card.valid_until, true) + '.') : '') +
      (way && way.status === 'captured' ? line((card ? 'A form to renew it is filled in.' : 'The form is filled in.') + ' Nobody has written down yet that it went to the board.') + go('submitted', 'It has gone to the board') + go('back', 'This form is not going', 'quiet') + '<label class="wide" hidden>Why? Write no names.<input name="reason" maxlength="200" autocomplete="off"></label>' + (card ? line('Is something wrong with the card they have now?') + boxes + go('right', 'Put it right', 'quiet') : '') :
        way ? line(card ? 'The form to renew it is with the board.' : 'The form is with the board.') + boxes + go('approved', 'The board has approved it') + go('rejected', 'The board has refused it', 'quiet') :
          card ? line('Put a wrong number or date right, or write down that the card was renewed, with the new date.') + boxes + go('right', 'Put it right', 'quiet') + go('renewed', 'It was renewed on this date') :
            line(all.length && all[0].status === 'rejected' ? 'The board has refused the form. The next step is a new form, in the Field app. If the board has given a card after all, write it down here.' : 'If they have a card, write down what it says. Their benefits open with the date.') + boxes + go('approved', 'Write down the card') + go('number', 'Only the number: I do not know the date', 'quiet'));
    return '<details class="step card"><summary>The card' + (way && way.status === 'captured' ? ': not sent to the board yet' : way ? ': waiting for the board' : over ? ': the date is over' : '') + '</summary><form class="search cardno" novalidate data-id="' + esc(id) + '"' + (way ? ' data-form="' + esc(way.id) + '" data-version="' + way.version + '"' : '') + (card ? ' data-card' : '') + '>' + part + '<p class="wrong wide" role="alert"></p></form>' +
      (way && way.status === 'submitted' && card ? '<form class="search cardno" novalidate data-id="' + esc(id) + '" data-card>' + line('Is something wrong with the card they have now? The form at the board stays as it is.') + box(card.enrolled_on, card) + go('right', 'Put this card right', 'quiet') + '<p class="wrong wide" role="alert"></p></form>' : '') + '</details>';
  };
  function cardSteps(f, b) {
    var id = f.getAttribute('data-id'), step = b ? b.getAttribute('data-step') : f.querySelector('[data-step]').getAttribute('data-step'), box = f.elements.number, number = box ? box.value.trim() : '', on = f.elements.on ? f.elements.on.value : '', term = f.elements.term ? f.elements.term.value : '', why = f.closest('.record').getAttribute('data-why');
    var wrong = function (text) { f.querySelector('.wrong').textContent = text; }, form = f.getAttribute('data-form'), whole = step === 'approved' || step === 'renewed' || step === 'right';
    if ((whole || step === 'number') && number.replace(/\D/g, '').length < 4) return wrong('Write the whole number.');
    if (whole && !on) return wrong('Write the date on the card. It decides when the card has to be renewed.');
    if (whole && !term) return wrong('Choose for how long the card is.');
    if (step === 'rejected' && !b.hasAttribute('data-sure')) { b.setAttribute('data-sure', ''); b.textContent = 'Yes, refused: write it down'; return; }
    if (step === 'back' && f.elements.reason.value.trim().length < 3) { f.elements.reason.parentNode.hidden = false; f.elements.reason.focus(); return wrong('Write why, in a few words. Then press “' + b.textContent + '” again.'); }
    return send(f, function () {
      return (step === 'back' ? app.api('DELETE', '/v1/enrollments/' + form + '?reason=' + encodeURIComponent(f.elements.reason.value.trim())) : step === 'number' ? app.api('PUT', '/v1/workers/' + id + '/card-number', { registration_no: number }) :
        whole ? app.api('PUT', '/v1/workers/' + id + '/card', { registration_no: number, approved_on: on, membership_term: term, renewed: step === 'renewed' || (step === 'approved' && f.hasAttribute('data-card')), right: step === 'right' }) :
          app.api('PATCH', '/v1/enrollments/' + form, { version: +f.getAttribute('data-version'), status: step }))
        .then(function () { stillHere(id); return fresh(openRecord(id, why, true)); }).then(function () { main.querySelector('#one .given').innerHTML = '<p class="note" role="status">' + { number: 'Saved. The worker can sign in with this number and their PIN now. Their benefits open when the date is written down too.', submitted: 'Written down: it has gone to the board.', back: 'The form is taken away. A new one can be made in the Field app at any time.', approved: 'Written down. The worker can sign in with this number and their PIN. Under “Benefits and claims” you see what is open now, and what opens later.', renewed: 'Written down: the card is renewed.', right: 'Written down: the card is put right.', rejected: 'Written down: refused.' }[step] + '</p>'; })
        .catch(function (x) {
          if (x.code === 'registration_no_in_use') throw { say: 'Somebody else has this number. Look at the card once more.' }; if (x.code === 'no_form_yet') throw { say: 'Write the date down too.' };
          if (JSON.stringify(x.more || '').indexOf('enrolled_on.not_newer') >= 0) throw { say: 'A renewal has a later date than the card before. To correct a date, use “Put it right”.' }; throw x;
        });
    });
  }

  /* ---------- the case of one worker: the person, the family, the nominee, a death, and the claims ---------- */
  var SEX = { female: 'A woman', male: 'A man', other: 'Other' }, SPOUSE = 'Husband or wife', REL = { spouse: SPOUSE, son: 'Son', daughter: 'Daughter', mother: 'Mother', father: 'Father', brother: 'Brother', sister: 'Sister', grandchild: 'Grandchild', other: 'Somebody else' };
  var choice = function (name, label, map, now) { return '<label>' + label + '<select name="' + name + '">' + option('', 'Not known', !now) + Object.keys(map).map(function (k) { return option(k, map[k], k === now); }).join('') + '</select></label>'; };
  var box1 = function (name, label, value, more) { return '<label' + (more === 'number' ? '' : ' class="wide"') + '>' + label + '<input name="' + name + '" autocomplete="off" maxlength="' + (more === 'number' ? 9 : 120) + '"' + (more === 'number' ? ' inputmode="numeric"' : '') + ' value="' + esc(value === null || value === undefined ? '' : value) + '"></label>'; };
  // One claim, with the next steps that make sense for it. Why it was refused or taken away is asked at the second press.
  var CLAIM_AT = { draft: 'Started, and not sent to the board yet', filed: 'Sent to the board', under_review: 'The board is checking it', paid: 'The board has paid it', rejected: 'The board said no' };
  var CLAIM_DONE = { filed: 'Written down: the claim has gone to the board.', draft: 'Written down: the claim has not gone to the board.', under_review: 'Written down: the board is checking the claim.', paid: 'Written down: the claim is paid.', rejected: 'Written down: the board said no.', drop: 'The claim is taken away. The benefit can be asked for again.' };
  var claimForm = function (c, whose) {
    var day = c.status === 'draft' ? c.created_at.slice(0, 10) : c.status === 'filed' ? c.filed_on : (c.status_changed_at || c.updated_at).slice(0, 10), go = function (to, text, cls, why) { return '<button class="btn small ' + (cls || '') + '" type="submit" data-to="' + to + '"' + (why ? ' data-asks' : '') + '>' + text + '</button>'; };
    return '<form class="search claim" novalidate data-id="' + esc(c.id) + '" data-worker="' + esc(c.worker_id) + '" data-version="' + c.version + '"><p class="wide">' + (whose ? '' : '<b>' + esc(c.scheme_name) + '.</b> ') + CLAIM_AT[c.status] + (day ? ', since ' + nice(day, true) : '') + '.' + (c.claimant_type === 'nominee' ? ' The claim is for the nominee.' : '') + (c.board_ref_no ? ' The board’s number: ' + esc(c.board_ref_no) + '.' : '') + (c.amount_inr && c.status === 'paid' ? ' ₹' + show(c.amount_inr) + '.' : '') + (c.status_reason ? ' ' + esc(c.status_reason) + '.' : '') + '</p>' +
      (c.status === 'draft' ? go('filed', 'It has gone to the board') + go('drop', 'Take it away', 'quiet', true) :
        c.status === 'filed' ? go('under_review', 'The board is checking it') + go('rejected', 'The board said no', 'quiet', true) + go('draft', 'It has not gone after all', 'quiet') :
          c.status === 'under_review' ? box1('amount', 'Paid, in rupees', '', 'number') + box1('ref', 'The board’s number for the claim', c.board_ref_no) + go('paid', 'The board has paid it') + go('rejected', 'The board said no', 'quiet', true) :
            c.status === 'rejected' ? go('under_review', 'The board looks at it again', 'quiet', true) : go('under_review', 'It is not paid after all', 'quiet', true)) +
      '<label class="wide" hidden>Why? Write no names.<input name="reason" maxlength="200" autocomplete="off"></label>' + '<p class="wrong wide" role="alert"></p></form>';
  };
  function claimSteps(f, b) {
    b = b || f.querySelector('[data-to]'); var to = b.getAttribute('data-to'), why = f.elements.reason, wrong = function (text) { f.querySelector('.wrong').textContent = text; }, path = '/v1/claims/' + f.getAttribute('data-id');
    if (b.hasAttribute('data-asks') && why.value.trim().length < 3) { why.parentNode.hidden = false; why.previousSibling.textContent = to === 'rejected' ? 'What did the board say? The worker reads this too. Write no names.' : 'Why? Write no names.'; why.focus(); return wrong('Write why, in a few words. Then press “' + b.textContent + '” again.'); }
    var body = { version: +f.getAttribute('data-version'), status: to };
    if (b.hasAttribute('data-asks')) body.reason = why.value.trim();
    if (to === 'paid') { body.amount_inr = +f.elements.amount.value.replace(/[\s,₹]/g, ''); body.board_ref_no = f.elements.ref.value.trim(); if (!(body.amount_inr > 0) || body.amount_inr % 1) return wrong('Write how much was paid, in whole rupees.'); if (!body.board_ref_no) return wrong('Write the board’s number for the claim.'); }
    return send(f, function () { return (to === 'drop' ? app.api('DELETE', path + '?reason=' + encodeURIComponent(body.reason)) : app.api('PATCH', path + '/status', body)).then(function () { return f.closest('.record') ? again(f, CLAIM_DONE[to]) : fresh(claims(), CLAIM_DONE[to]).then(function () { said2(CLAIM_DONE[to]); }); }); });
  }
  // What every worker of these districts has asked for and nobody has finished, the longest wait first.
  var claimStage = '', claimFrom = 0;
  function claims() {
    return app.api('GET', '/v1/claims?open=true&limit=50&offset=' + claimFrom + (claimStage ? '&status=' + claimStage : '')).then(function (l) {
      if (!l.items.length && claimFrom) { claimFrom = 0; return claims(); }
      app.show(frame('claims', 'Claims to work on', '<p>What workers have asked for, and what is with the board. The longest wait comes first.</p>') + '<section><div class="wrap"><form class="search stage" novalidate><label>Show<select name="stage">' + option('', 'Everything that waits', !claimStage) + ['draft', 'filed', 'under_review'].map(function (k) { return option(k, CLAIM_AT[k], k === claimStage); }).join('') + '</select></label></form>' + (!l.items.length ? '<p class="empty">No claims are waiting ' + (claimStage ? 'at this step' : 'in your districts') + '.</p>' : '<ul class="roles claims">' + l.items.map(function (c) {
        return '<li><h3>' + esc(c.scheme_name) + '</h3><p class="soft">' + esc([c.worker_name, c.worker_district].filter(Boolean).join(', ')) + '</p><p><button class="btn quiet small" type="button" data-open="' + esc(c.worker_id) + '">Open the record, to ring them</button></p>' + claimForm(c, true) + '</li>'; }).join('') + '</ul>') +
        '<p class="row">' + (claimFrom ? '<button class="btn quiet" type="button" data-from="' + Math.max(0, claimFrom - 50) + '">The 50 before</button>' : '') + (l.has_more ? '<button class="btn quiet" type="button" data-from="' + (claimFrom + 50) + '">The next 50</button>' : '') + '</p><div id="hits"></div><div id="one" tabindex="-1"></div></div></section></div>');
      var root = main.querySelector('.office'), over = function (stage, from) { var was = [claimStage, claimFrom]; claimStage = stage; claimFrom = from; claims().catch(function (x) { if (x.code === 'ended') return; claimStage = was[0]; claimFrom = was[1]; main.querySelector('[name=stage]').value = claimStage; said2(app.trouble(x)); }); }; records(root);
      root.addEventListener('change', function (e) { if (e.target.name === 'stage') over(e.target.value, 0); });
      root.addEventListener('click', function (e) { var b = e.target.closest('[data-from]'); if (b) { over(claimStage, +b.getAttribute('data-from')); scrollTo(0, 0); } });
    });
  }
  // Only for an office role that sees more than one district: the record goes to where the worker is now.
  var movePart = function (id, regions) {
    var places = regions.filter(function (g) { return g.district; });
    return places.length < 2 ? '' : '<details class="step district"><summary>They are in another district now</summary><form class="search move" novalidate data-id="' + esc(id) + '"><p class="wide">The record moves there. The staff of that district see it from then on, and those of the one before no longer do.</p><label>District<select name="region">' + option('', 'Choose', true) + places.map(function (g) { return option(g.id, g.district); }).join('') + '</select></label><button class="btn small" type="submit">Move the record</button><p class="wrong wide" role="alert"></p></form></details>';
  };
  var casePart = function (c) {
    if (!c) return '';
    var dead = c.status === 'deceased', open = c.claims.filter(function (x) { return x.status !== 'paid' && x.status !== 'rejected'; }).length, can = c.benefits.filter(function (b) { return b.claim_for; }), gaps = !c.gender || c.age === undefined || c.age === null || !c.nominees.length;
    var family = function (b) { return !dead && /^(DEATH|FUNERAL)_/.test(b.scheme_code) && (b.state_chip === 'active' || b.state_chip === 'renewal_due'); }, later = c.benefits.filter(family);
    var rest = c.benefits.filter(function (b) { return !b.claim_for && b.state_chip !== 'claim_in_progress' && !family(b); }), at = ' data-id="' + esc(c.worker_id) + '"', who = function (p) { return esc(p.name) + ', ' + (REL[p.relation] || esc(p.relation)).toLowerCase() + (p.age === null || p.age === undefined ? '' : ', ' + p.age) + (p.is_student ? ', goes to school' + (p.school_class ? ', class ' + esc(p.school_class) : '') : ''); };
    return '<details class="step claims-of"><summary>Benefits and claims' + (open ? ': ' + open + ' open' : '') + '</summary>' + (c.stopped ? '<p class="note">The worker has stopped this: no benefits are worked out and no SMS is sent, until they say yes again, in the app or with a new form.</p>' : dead ? '' : !c.tracked ? '<p>Nobody has asked them yet whether they want reminders, so no SMS is sent. The form asks it.</p>' : '<form class="search halt" novalidate' + at + '><button class="btn quiet small" type="submit">They want no reminders and no list of benefits</button><p class="wrong wide" role="alert"></p></form>') +
        c.claims.map(function (x) { return claimForm(x); }).join('') +
        (can.length ? '<p class="strong">Can be asked for now</p>' + can.map(function (b) { return '<form class="search start" novalidate' + at + ' data-code="' + esc(b.scheme_code) + '" data-for="' + b.claim_for + '"><p class="wide">' + esc(b.name) + (b.claim_for === 'nominee' ? ', for the nominee' : '') + '</p>' + (b.claim_for === 'nominee' ? '<label' + (c.nominees.length < 2 ? ' hidden' : '') + '>Who asks for it<select name="who">' + c.nominees.filter(function (n) { return !b.claim_nominees || b.claim_nominees.indexOf(n.id) >= 0; }).map(function (n) { return option(n.id, n.name + (c.nominees.length > 1 ? ', ' + (+n.share_percent) + ' percent' : '')); }).join('') + '</select></label>' : '') + '<button class="btn small" type="submit">Start a claim</button><p class="wrong wide" role="alert"></p></form>'; }).join('') : '') +
        (later.length ? '<p class="strong">For the family, if the worker dies</p><ul class="plain">' + later.map(function (b) { return '<li>' + esc(b.name) + '</li>'; }).join('') + '</ul>' : '') +
        (rest.length ? '<p class="strong">Not open now</p><ul class="plain">' + rest.map(function (b) { return '<li>' + esc(b.name) + ': ' + esc(b.reason) + '</li>'; }).join('') + '</ul>' : '') + '</details>' +
      '<details class="step person"><summary>The person, the family and the nominee' + (gaps ? ': something is missing' : '') + '</summary><p>Which benefits fit depends on this.</p>' +
        '<form class="search who" novalidate' + at + '>' + choice('gender', 'The worker is', SEX, c.gender) + (c.birth_date_known ? '' : box1('age', 'Age', c.age, 'number')) + box1('name', 'Name, only if it is written wrongly: the whole name') + '<button class="btn small" type="submit">Save</button><p class="wrong wide" role="alert"></p></form>' +
        (dead ? '' : '<p class="strong">A new mobile, or none</p><form class="search mobile" novalidate' + at + '><p class="wide">Their sign-ins on the old phone end. Look at their card or an ID first: whoever has the new mobile can open this record.</p>' + box1('phone', 'New mobile number, or empty if they have none now', '', 'tel') + '<button class="btn small" type="submit">Write it down</button><button class="btn quiet small" type="submit" data-shares hidden>Somebody else uses this mobile too: write it down</button><p class="wrong wide" role="alert"></p></form>') +
        '<p class="strong">Family</p>' + (c.family.length ? '<ul class="plain">' + c.family.map(function (p) { return '<li><form class="gone" novalidate' + at + ' data-kin="' + esc(p.id) + '">' + who(p) + ' <button class="btn quiet small" type="submit">Take off</button><p class="wrong" role="alert"></p></form></li>'; }).join('') + '</ul>' : '<p>Nobody is written down.</p>') +
        '<form class="search kin" novalidate' + at + '>' + box1('name', 'Add somebody: full name') + choice('relation', 'Who they are to the worker', REL) + box1('age', 'Age', '', 'number') + choice('gender', 'They are', SEX) + choice('school', 'School', { yes: 'Goes to school', no: 'Does not go to school' }) + box1('class', 'Class', '', 'number') + '<button class="btn small" type="submit">Add</button><p class="wrong wide" role="alert"></p></form>' +
        '<p class="strong">Nominee</p>' + (c.nominees.length ? '<ul class="plain">' + c.nominees.map(function (n) { return '<li>' + who(n) + (c.nominees.length > 1 ? ', ' + (+n.share_percent) + ' percent' : '') + (n.guardian_name ? '. An adult for them: ' + esc(n.guardian_name) : '') + '</li>'; }).join('') + '</ul>' : '<p>Nobody is written down. Without a nominee the family cannot ask for the money when the worker dies.</p>') +
        (dead && c.nominees.length ? '' : '<form class="search nominee" novalidate' + at + '>' + box1('name', c.nominees.length ? 'Somebody else instead: full name' : 'Full name') + choice('relation', 'Who they are to the worker', REL) + box1('age', 'Age', '', 'number') + box1('guardian', 'If they are under 18: an adult who looks after the money') + '<button class="btn small" type="submit">Save the nominee</button><p class="wrong wide" role="alert"></p></form>') + '</details>' +
      '<details class="step death"><summary>' + (dead ? 'The worker died on ' + nice(c.died_on, true) : 'The worker has died') + '</summary><form class="search died" novalidate' + at + '><p class="wide">' + (dead ? 'Is the date wrong? Put it right.' : 'The family can ask for their benefits then. The worker’s own sign-in ends, and no more SMS are sent.') + '</p><label>Date of death<input type="date" name="on" max="' + IST() + '" value="' + esc(c.died_on || '') + '"></label><label class="tick"><input type="checkbox" name="seen"> I have the death certificate in front of me</label><button class="btn small" type="submit">Write it down</button>' + (dead ? '<button class="btn quiet small" type="submit" data-alive>It was the wrong worker: they are alive</button>' : '') + '<p class="wrong wide" role="alert"></p></form></details>';
  };
  // The record once more with what has changed, and the same part of it open.
  function again(f, note) {
    var part = f.closest('details').classList[1], rec = f.closest('.record'), id = f.getAttribute('data-worker') || f.getAttribute('data-id');
    stillHere(id); return fresh(openRecord(id, rec.getAttribute('data-why'), true), note).then(function () { var d = main.querySelector('#one details.' + part); d.open = true; d.querySelector('summary').insertAdjacentHTML('afterend', '<p class="note" role="status">' + esc(note) + '</p>'); d.querySelector('summary').focus(); });
  }
  function caseSteps(f, b) {
    var e = f.elements, base = '/v1/workers/' + f.getAttribute('data-id') + '/case', text = function (n) { var v = e[n] ? e[n].value.trim() : ''; return v || undefined; }, years = function () { var v = text('age'); return v === undefined ? undefined : /^\d{1,3}$/.test(v) ? +v : -1; };
    var wrong = function (t) { f.querySelector('.wrong').textContent = t; }, put = function (path, body, note, how) { return send(f, function () { return app.api(how || 'PUT', base + path, body).then(function () { return again(f, note); }); }); };
    if (f.matches('.move')) return !text('region') ? wrong('Choose the district.') : put('/district', { region_id: text('region') }, 'The record belongs to ' + e.region.options[e.region.selectedIndex].text + ' now.');
    if (f.matches('.who')) return !text('gender') && years() === undefined && !text('name') ? wrong('Choose or write something first.') : put('/person', { gender: text('gender'), age: years(), name: text('name') }, 'Saved.');
    if (f.matches('.halt')) { if (!b.hasAttribute('data-sure')) { b.setAttribute('data-sure', ''); b.textContent = 'Yes, stop it: no benefits are shown and no SMS is sent'; return; } return put('/stop', {}, 'Written down. They can say yes again in the app, or with a new form.', 'POST'); }
    if (f.matches('.mobile')) {
      var n = (text('phone') || '').replace(/[\s-]/g, '').replace(/^(\+?91|0)(?=\d{10}$)/, ''), none = f.querySelector('button:not([data-shares])'), too = f.querySelector('[data-shares]'), shares = !!b && b.hasAttribute('data-shares');
      if (n && !/^[6-9]\d{9}$/.test(n)) return wrong('A mobile number has ten digits.');
      if (!n && !none.hasAttribute('data-sure')) { none.setAttribute('data-sure', ''); none.textContent = 'Yes, they have no mobile now'; return; }
      return send(f, function () { return app.api('PUT', base + '/phone', { phone: n || undefined, shared: shares }).then(function () { return again(f, n ? 'The new mobile is written down. They sign in with it from now on.' + (shares ? ' More than one person uses it, so give them a sign-in code if they have no PIN and no card number.' : '') : 'No mobile is written down now. Give them a sign-in code.'); })
        .catch(function (x) { if (x.code !== 'duplicate_phone') throw x; too.hidden = false; throw { say: 'Somebody else has this mobile already. Is the number right? If they share a phone, say so.' }; }); });
    }
    if (f.matches('.gone')) { if (!b || !b.hasAttribute('data-sure')) { b = b || f.querySelector('button'); b.setAttribute('data-sure', ''); b.textContent = 'Yes, take them off'; return; } return put('/family/' + f.getAttribute('data-kin'), undefined, 'Taken off the family list.', 'DELETE'); }
    if (f.matches('.kin, .nominee') && !text('name')) return wrong('Write the full name.'); if (f.matches('.kin, .nominee') && !text('relation')) return wrong('Choose who they are to the worker.');
    if (f.matches('.kin')) return put('/family', { name: text('name'), relation: text('relation'), age: years(), gender: text('gender'), is_student: text('school') && text('school') === 'yes', school_class: text('school') === 'yes' ? text('class') : undefined }, 'Added to the family.', 'POST');
    if (f.matches('.nominee')) return put('/nominee', { name: text('name'), relation: text('relation'), age: years(), guardian_name: text('guardian') }, 'The nominee is written down.');
    if (f.matches('.start')) return send(f, function () { var nom = f.getAttribute('data-for') === 'nominee'; return app.api('POST', '/v1/claims', { worker_id: f.getAttribute('data-id'), scheme_code: f.getAttribute('data-code'), claimant_type: nom ? 'nominee' : 'worker', claimant_id: nom ? e.who.value : undefined }).then(function () { return again(f, 'The claim is started. Write down when it has gone to the board.'); }); });
    if (b && b.hasAttribute('data-alive')) { if (!b.hasAttribute('data-sure')) { b.setAttribute('data-sure', ''); b.textContent = 'Yes, they are alive: take it back'; return; } return put('/death', undefined, 'Taken back. The worker can sign in again.', 'DELETE'); }
    if (!text('on')) return wrong('Write the date of death.'); if (!e.seen.checked) return wrong('Look at the death certificate first, and tick the box.');
    return put('/death', { died_on: text('on'), certificate_seen: true }, 'Written down. The family’s benefits are under “Benefits and claims”.');
  }
  // Searching, opening and working on a record are the same wherever a record is shown.
  function records(root) {
    root.addEventListener('click', function (e) { var o = e.target.closest('[data-open]'), m = e.target.closest('[data-more]'), s = e.target.closest('[data-signin]'); if (o) openRecord(o.getAttribute('data-open')).catch(hitch); if (m) searchFor(main.querySelector('#search'), m.getAttribute('data-more')).catch(noHits); if (s) signInCode(s).catch(hitch); });
    root.addEventListener('submit', function (e) {
      e.preventDefault(); var f = e.target, b = e.submitter; if (f.matches('.act')) act(f); if (f.matches('.cardno')) cardSteps(f, b); if (f.matches('.claim')) claimSteps(f, b); if (f.matches('.who, .halt, .mobile, .move, .gone, .kin, .nominee, .start, .died')) caseSteps(f, b); if (f.id === 'search') searchFor(f).catch(noHits);
      if (f.id === 'why') { var why = f.elements.reason.value.trim(); (why.length < 3 ? Promise.reject({ status: 422 }) : openRecord(f.getAttribute('data-id'), why)).catch(hitch); }
    });
  }

  // On an open record: hide it, or ask for it to be deleted for good.
  var recordSteps = function (id) {
    var one = function (what, title, text, go, cls) { return '<details class="step"><summary>' + title + '</summary><form class="search act" novalidate data-what="' + what + '" data-id="' + esc(id) + '"><label class="wide">' + text + '<input name="reason" maxlength="200" autocomplete="off"></label><p class="wrong wide" role="alert"></p><button class="btn ' + cls + '" type="submit">' + go + '</button></form></details>'; };
    return (may('hide_worker') ? one('hide', 'Hide this record', 'Nothing is deleted, and you can bring it back. Why is it hidden? Write no names.', 'Hide', '') : '') +
      (may('erase_worker') ? one('ask', 'Ask to delete this record for good', 'The worker and a field tech have to say yes first, then an admin finishes it. Why? Write no names.', 'Ask', 'danger') : '');
  };
  function act(f) {
    var id = f.getAttribute('data-id'), reason = f.elements.reason.value.trim(), hide = f.getAttribute('data-what') === 'hide';
    return send(f, function () {
      if (reason.length < 3) return Promise.reject({ status: 422 });
      return (hide ? app.api('DELETE', '/v1/workers/' + id + '?reason=' + encodeURIComponent(reason)) : app.api('POST', '/v1/workers/' + id + '/erasure', { reason: reason })).then(function () {
        if (hide) { if (!shown || shown.id !== id) throw { code: 'ended' }; if (asked === shown) asked = null; shown = null; } else stillHere(id);
        if (hide) main.querySelector('#one').innerHTML = '<p class="note" role="status">The record is hidden. You find it under “Hidden and deleted records”.</p>'; else (f.isConnected ? f : main.querySelector('#one [data-what=ask]') || f).closest('details').outerHTML = '<p class="note" role="status">Asked. The worker says yes on their own page, and a field tech in the Field app.</p>';
      });
    });
  }

  /* ---------- forms from the field that are nobody's record yet ---------- */
  var FORM_WHY = { duplicate_phone: 'Somebody with this mobile number has a record already. Is it the same person?', maybe_listed: 'Somebody with this name has a record already. Is it the same person?', other_district: 'There may be a record of this worker in another district. Somebody who sees every district can add this form to it, and the record moves here.', old_mobile: 'The form says that they have no mobile, but their record has one.', said_before: 'The worker may have a record from before, but nobody here fits. Look once more, or make a new record.', consent_missing: 'The worker’s yes is not in the form. Only the worker can give it: the field tech has to ask them again, in the Field app.', validation_failed: 'Something in the form is wrong or missing.',
    not_ready_for_acceptance: 'A photo of the form is still being read, or a field needs somebody’s look.', worker_deceased: 'This record belongs to somebody who has died.', version_conflict: 'Somebody else changed this form. Open it again.', worker_already_attached: 'This form belongs to a record already.',
    person_differs: 'The name or the age on the form is not the one in that record. Look at both before you go on.', consent_withdrawn: 'The worker took their yes back after this form was filled in. The field tech has to ask them again, with a new form.' };
  var FORM_FIELDS = [['worker.full_name', 'Name'], ['worker.phone', 'Mobile number, or empty if they have none'], ['worker.age_declared', 'Age, 18 to 59'], ['enrollment.membership_term', 'Card for']], TERM = { '1y': '1 year', '5y': '5 years' };
  var formWhy = function (code) { return FORM_WHY[code] || 'Nobody has made a record from it yet.'; };
  function forms() {
    return Promise.all([app.api('GET', '/v1/bundles?open=true&limit=100'), app.api('GET', '/v1/records?card_status=filled&limit=100')]).then(function (both) {
      var l = both[0], send1 = both[1];
      app.show(frame('forms', 'Forms to finish', '<p>A form from the field becomes a worker’s record by itself. These could not, and wait for somebody to put them right.</p>') + '<section><div class="wrap">' + (!l.items.length ? '<p class="empty">No forms are waiting in your districts.</p>' :
        '<div class="scroll"><table class="hits forms"><thead><tr><th scope="col">Filled in on</th><th scope="col">Form</th><th scope="col">District</th><th scope="col">By</th><th scope="col">What is wrong</th></tr></thead><tbody>' + l.items.map(function (b) {
          return '<tr><td>' + nice(b.captured_at.slice(0, 10), true) + '</td><td><button class="btn quiet small" type="button" data-form="' + esc(b.id) + '">Open</button></td><td>' + esc(b.district || '') + '</td><td>' + esc(b.tech_code || '') + '</td><td>' + esc(formWhy(b.record_problem)) + '</td></tr>'; }).join('') + '</tbody></table></div>') + (l.has_more ? '<p class="soft">The first 100 are shown.</p>' : '') + '<div id="form" tabindex="-1"></div>' +
        '<h2>Filled in, not sent to the board yet</h2>' + (!send1.items.length ? '<p class="empty">No forms wait to be sent.</p>' : '<p>Send these to the board, renewals before their card ends. Then open the record and write it down under “The card”: “It has gone to the board”.</p><ul class="roles to-send">' + send1.items.map(function (w) {
          return '<li><h3>' + esc(w.display_name) + '</h3><p class="soft">' + esc(w.district || '') + (w.card_status === 'approved' ? ' A renewal: the card is still good.' : '') + '</p><button class="btn quiet small" type="button" data-open="' + esc(w.worker_id) + '">Open</button></li>'; }).join('') + '</ul>' + (send1.has_more ? '<p class="soft">The first 100 are shown.</p>' : '')) + '<div id="hits"></div><div id="one" tabindex="-1"></div></div></section></div>');
      records(main.querySelector('.office'));
      var root = main.querySelector('.office'), box = main.querySelector('#form'), done = function (r) { var note = (r.moved_to ? 'Their record was in another district. It belongs to ' + r.moved_to + ' now, and the staff there see it. ' : '') + (r.new_form === false ? 'Nothing new goes to the board: there is a form on its way, or the card need not be renewed yet, or the form does not say for how long. ' : '') + (r.shares_with ? 'The worker has a record now. Two people use this mobile, so the code by SMS alone no longer opens a record, also not for the one who was there first. Search for the number, open both records, and give a sign-in code to everybody who has no PIN and no card number.' : r.sign_in === 'phone' ? 'The worker has a record now and can sign in with their mobile.' : 'The worker has a record now. They have no mobile of their own: open the record and give them a sign-in code, and let them make a PIN with it.'); return fresh(forms(), note, r.shares_with || r.sign_in !== 'phone').then(function () { said2(note); }); };
      root.addEventListener('click', function (e) {
        var b = e.target.closest('button'), id; if (!b) return;
        if ((id = b.getAttribute('data-form'))) open(id).catch(function (x) { if (x.code !== 'ended') box.innerHTML = '<p class="wrong" role="alert">' + esc(app.trouble(x)) + '</p>'; });
        if (b.hasAttribute('data-shut')) box.innerHTML = '';
        if (b.form && b.closest('.same')) {
          var f = b.form, said = f.said; id = b.getAttribute('data-same');
          if (b.hasAttribute('data-mobile')) said.old_mobile = b.getAttribute('data-mobile'); else if (id) { said.worker_id = id; said.same_person = b.hasAttribute('data-sure'); } else if (b.hasAttribute('data-ends')) { said.card_ends = f.elements.ends.value.trim() || undefined; } else if (b.hasAttribute('data-earlier')) { said.look_for = f.elements.earlier.value.trim() || undefined; said.worker_id = undefined; said.same_person = undefined; said.card_ends = undefined; } else if (b.hasAttribute('data-none')) { said.not_listed = true; said.look_for = undefined; said.worker_id = undefined; said.card_ends = undefined; if (b.hasAttribute('data-shared')) said.shared_phone = true; } else { said.shared_phone = true; if (b.hasAttribute('data-other')) { said.worker_id = undefined; said.same_person = undefined; } }      // a record that turned out to be somebody else is not the one any more
          make(f);
        }
      });
      var why = function (x) { var f = x.more && x.more.errors && x.more.errors[0], n = f && FORM_FIELDS.filter(function (k) { return k[0] === f.field || k[0].split('.')[1] === f.field; })[0]; return x.code === 'validation_failed' && n ? 'Look at this once more: ' + n[1] + '.' : FORM_WHY[x.code] || app.trouble(x); };
      // One answer can bring up the next question, so what was said before goes along.
      function make(f) { return send(f, function () { return keep(f).then(function () { f.said.version = +f.getAttribute('data-version'); return app.api('POST', '/v1/bundles/' + f.getAttribute('data-id') + '/record', f.said); }).then(done).catch(function (x) { stuck(f, x); throw { say: why(x), status: x.status }; }); }); }
      // What is in the way, and the ways on: it is that person (asked twice when the name or the age is another one), or somebody else on the same mobile.
      function stuck(f, x) {
        if (x.code === 'ended' || x.code === 'saved_unseen') throw x; f.querySelector('.wrong').textContent = why(x);
        var m = x.more || {}, twice = x.code === 'person_differs', whose = m.existing_initials ? '<p class="wide">In that record: <b>' + esc(m.existing_initials) + '</b>' + (m.existing_age ? ', age ' + m.existing_age : '') + '</p>' : '';
        if (x.code === 'maybe_listed') { f.querySelector('.same').innerHTML = (m.listed || []).map(function (w) { return '<p class="wide">Has a record: ' + esc([w.age && 'age ' + w.age, w.village, w.district].filter(Boolean).join(', ') || 'no place is written down') + (w.card_ends ? ', card number ending in <b>' + esc(w.card_ends) + '</b>' : ', no card number') + (w.phone_ends ? ', mobile ending in <b>' + esc(w.phone_ends) + '</b>' : ', no mobile') + '</p><button class="btn quiet" type="button" data-same="' + esc(w.worker_id) + '">It is this person: add the form to their record</button>'; }).join('') +
          (m.more || f.said.card_ends ? '<p class="wide">' + (m.listed && m.listed.length ? 'There are more people with this name than are shown here.' : 'Nobody here with this name has a card number like that.') + '</p><label>Last 4 digits of their card number<input name="ends" inputmode="numeric" maxlength="4" autocomplete="off"></label><button class="btn quiet" type="button" data-ends>Show only these</button>' : '') +
          (m.elsewhere ? '<p class="wide">Another district has somebody with this name too. Ask the worker. If it is them, leave this form for somebody who sees every district.</p>' : '') + '<button class="btn quiet" type="button" data-none>It is none of them: make a new record</button>'; return; }
        if (x.code === 'other_district') { f.querySelector('.same').innerHTML = '<p class="wide">Ask the worker: did they register with Ankita somewhere else before? If they did, leave this form as it is.</p><button class="btn quiet" type="button" data-none' + (m.by === 'mobile' ? ' data-shared' : '') + '>They did not, it is somebody else: make a new record</button>'; return; }
        if (x.code === 'old_mobile') { f.querySelector('.same').innerHTML = '<p class="wide">In their record is a mobile ending in <b>' + esc(m.phone_ends) + '</b>. Do they still have it? Whoever has it can open their record.</p><button class="btn quiet" type="button" data-mobile="gone">Not any more: take it out</button><button class="btn quiet" type="button" data-mobile="keep">They still have it: leave it there</button>'; return; }
        if (x.code === 'said_before') { f.querySelector('.same').innerHTML = '<p class="wide">' + (m.looked ? 'Nobody fits that either. Try something else, or make a new record.' : 'A second record would keep their card and their money apart. Ask for their card, the mobile they had, or how their name was written then.') + '</p><label class="wide">Card number, old mobile, or the name in another spelling<input name="earlier" maxlength="100" autocomplete="off"></label><button class="btn quiet" type="button" data-earlier>Look for their record</button><button class="btn quiet" type="button" data-none>Nobody fits: make a new record</button>'; return; }
        f.querySelector('.same').innerHTML = x.code !== 'duplicate_phone' && !twice ? '' : whose +
          (m.existing_worker_id ? '<button class="btn quiet" type="button" data-same="' + esc(m.existing_worker_id) + '"' + (twice ? ' data-sure' : '') + '>' + (twice ? 'I have looked twice: it is the same person' : 'It is the same person: add the form to their record') + '</button>' : '') +
          '<button class="btn quiet" type="button" data-shared' + (twice ? ' data-other' : '') + '>It is somebody else who uses the same mobile</button>';
      }
      // What the boxes say now is saved first, whichever button makes the record.
      function keep(f) {
        var id = f.getAttribute('data-id'), changed = FORM_FIELDS.map(function (k) { return { field_key: k[0], value: f.elements[k[0]].value.trim() }; }).filter(function (c) { return c.value !== (box.was[c.field_key] || '').replace(/^\+91/, ''); });
        return !changed.length ? Promise.resolve() : app.api('PATCH', '/v1/bundles/' + id + '/fields', { version: +f.getAttribute('data-version'), fields: changed }).then(function () { return app.api('GET', '/v1/bundles/' + id); })
          .then(function (b) { f.setAttribute('data-version', b.version); changed.forEach(function (c) { box.was[c.field_key] = c.value; }); });
      }
      var turn1 = 0;
      function open(id) {
        var mine = ++turn1;
        return app.api('GET', '/v1/bundles/' + id).then(function (b) {
          if (mine !== turn1) return;
          var v = {}; b.fields.forEach(function (f) { if (f.value !== null && f.value !== undefined && !f.restricted) v[f.field_key] = f.value; });
          var yes = v['consent.enrollment'] === 'given' && v['consent.benefit_tracking'] === 'given';
          box.innerHTML = '<div class="record"><h3>Form of ' + nice(b.captured_at.slice(0, 10), true) + '</h3><p class="soft">Opening it is logged with your name.</p><form class="search bundle" novalidate data-id="' + esc(id) + '" data-version="' + b.version + '">' + FORM_FIELDS.map(function (f) {
            var x = (v[f[0]] || '').replace(/^\+91/, ''); return '<label class="wide">' + f[1] + (f[0] === 'enrollment.membership_term' ? '<select name="' + f[0] + '">' + option('', 'Not chosen') + Object.keys(TERM).map(function (k) { return option(k, TERM[k], k === x); }).join('') + '</select>' : '<input name="' + f[0] + '" maxlength="100" autocomplete="off" value="' + esc(x) + '">') + '</label>'; }).join('') +
            '<p class="wrong wide" role="alert">' + (yes ? '' : FORM_WHY.consent_missing) + '</p>' + (yes ? '<button class="btn" type="submit">Save and make the record</button><span class="same"></span>' : '') + '<button class="btn quiet" type="button" data-shut>Close</button></form></div>';
          box.was = v; box.querySelector('form').said = {}; box.focus();
        });
      }
      root.addEventListener('submit', function (e) {
        if (!e.target.matches('.bundle')) return; e.preventDefault(); e.target.said = {}; make(e.target);
      });
    });
  }

  /* ---------- work sites: where field techs check in ---------- */
  var KIND = { 'construction site': 'Construction site', 'labour camp': 'Labour camp', naka: 'Naka, where workers wait for work' };
  function sites() {
    return Promise.all([app.api('GET', '/v1/sites'), app.api('GET', '/v1/me/regions')]).then(function (r) {
      var places = r[1].filter(function (x) { return x.district; }), form1 = function (s) { return '<form class="search site" novalidate' + (s ? ' data-id="' + esc(s.id) + '"' : '') + '><label class="wide">Name of the site<input name="name" maxlength="120" autocomplete="off" value="' + esc(s ? s.name : '') + '"></label><label>Kind<select name="kind">' + option('', 'Choose', !s) + Object.keys(KIND).map(function (k) { return option(k, KIND[k], !!s && s.site_type === k); }).join('') + '</select></label>' +
        (s ? '' : '<label>District<select name="region">' + option('', 'Choose', places.length !== 1) + places.map(function (p) { return option(p.id, p.district, places.length === 1); }).join('') + '</select></label>') + '<button class="btn small" type="submit">' + (s ? 'Save' : 'Add the site') + '</button><p class="wrong wide" role="alert"></p></form>'; };
      app.show(frame('sites', 'Work sites', '<p>Field techs check in at one of these. A new site is on their phone after the next sync.</p>') + '<section><div class="wrap"><h2>Add a site</h2>' + form1() + '<h2>' + (r[0].length ? show(r[0].length) + (r[0].length === 1 ? ' site' : ' sites') : 'No sites yet') + '</h2>' + (r[0].length ? '<ul class="roles sites">' + r[0].map(function (s) { return '<li><h3>' + esc(s.name) + '</h3><p class="soft">' + esc([KIND[s.site_type], s.district].filter(Boolean).join(', ')) + '</p><details class="step"><summary>Put it right</summary>' + form1(s) + '</details></li>'; }).join('') + '</ul>' : '') + '</div></section></div>');
      main.querySelector('.office').addEventListener('submit', function (e) {
        e.preventDefault(); var f = e.target, v = f.elements, id = f.getAttribute('data-id'), wrong = function (t) { f.querySelector('.wrong').textContent = t; };
        if (v.name.value.trim().length < 2) return wrong('Write the name.'); if (!v.kind.value) return wrong('Choose the kind.'); if (!id && !v.region.value) return wrong('Choose the district.');
        send(f, function () { return app.api(id ? 'PUT' : 'POST', '/v1/sites' + (id ? '/' + id : ''), { name: v.name.value.trim(), site_type: v.kind.value, region_id: id ? undefined : v.region.value }).then(function () { return fresh(sites()).then(function () { said2(id ? 'Saved.' : 'The site is added.'); }); }); });
      });
    });
  }

  /* ---------- two people changed the same thing: somebody decides ---------- */
  var THING = { worker: 'A worker', dependant: 'Somebody in a family', nominee: 'The nominees', enrollment: 'A form', claim: 'A claim' }, plain = function (k) { return esc(k.replace(/_/g, ' ')); };
  var values = function (v) { return v === null || v === undefined ? 'nothing' : typeof v !== 'object' ? esc(v) : Array.isArray(v) ? v.map(values).join('; ') : Object.keys(v).map(function (k) { return plain(k) + ': ' + values(v[k]); }).join(', '); };
  function changes() {
    return app.api('GET', '/v1/admin/conflicts?status=open&limit=100').then(function (l) {
      app.show(frame('changes', 'Changes that collided', '<p>Two people changed the same thing at the same time, often because a phone had no signal. The first change stands. Decide about the second one. When you do not know which is right, ring the worker.</p>') + '<section><div class="wrap">' + (!l.items.length ? '<p class="empty">Nothing waits for a decision.</p>' : '<ul class="roles changes">' + l.items.map(function (c) {
        return '<li><h3>' + esc([c.worker_name, c.worker_district].filter(Boolean).join(', ') || 'A record') + '</h3><p class="soft">' + (THING[c.entity] || plain(c.entity)) + '. Sent on ' + nice(c.created_at.slice(0, 10), true) + ' by ' + (c.tech_code ? 'the field tech ' + esc(c.tech_code) : 'the office') + '. It changes: ' + c.patch_fields.map(plain).join(', ') + '.</p>' + (c.worker_id ? '<p><button class="btn quiet small" type="button" data-open="' + esc(c.worker_id) + '">Open the record</button></p>' : '') + '<form class="search change" novalidate data-id="' + esc(c.id) + '"><label class="wide">Why do you need to see it? This is logged with your name.<input name="reason" maxlength="200" autocomplete="off"></label><button class="btn small" type="submit">Show the change</button><div class="what wide"></div><p class="wrong wide" role="alert"></p></form></li>'; }).join('') + '</ul>') + (l.has_more ? '<p class="soft">The first 100 are shown.</p>' : '') + '<div id="hits"></div><div id="one" tabindex="-1"></div></div></section></div>');
      var root = main.querySelector('.office'); records(root);
      root.addEventListener('submit', function (e) {
        if (!e.target.matches('.change')) return; var f = e.target, id = f.getAttribute('data-id'), b = e.submitter, how = b && b.getAttribute('data-how'), reason = f.elements.reason.value.trim();
        if (how) return send(f, function () { return app.api('POST', '/v1/admin/conflicts/' + id + '/resolve', { resolution: how }).then(function () { return fresh(changes()).then(function () { said2(how === 'apply_client' ? 'The second change is made.' : 'The record stays as it is.'); }); }); });
        if (reason.length < 3) { f.querySelector('.wrong').textContent = 'Write why, in a few words.'; return; }
        send(f, function () { return app.api('GET', '/v1/admin/conflicts/' + id + '?reason=' + encodeURIComponent(reason)).then(function (d) {
          var p = d.proposed_patch, now = d.current_values;
          f.querySelector('.what').innerHTML = (p ? '<dl>' + Object.keys(p).filter(function (k) { return k !== 'version'; }).map(function (k) { return '<dt>' + plain(k) + '</dt><dd>Now: ' + (now ? values(now[k]) : 'it is not there any more') + '</dd><dd><b>Would become: ' + values(p[k]) + '</b></dd>'; }).join('') + '</dl>' + (d.changed_since ? '<p class="strong">' + REFUSED.changed_since + '</p>' : '') : '<p>The change cannot be shown to you.</p>') +
            (p && now && !d.changed_since ? '<button class="btn small" type="submit" data-how="apply_client">Make this change</button>' : '') + '<button class="btn quiet small" type="submit" data-how="keep_server">Leave the record as it is</button>'; }); });
      });
    });
  }

  /* ---------- the way round the office page ---------- */
  var may = function (c) { return app.me.capabilities.indexOf(c) >= 0; }, VIEWS = [['figures', 'Figures and workers', true], ['claims', 'Claims to work on', may('manage_claims')], ['forms', 'Forms to finish', may('manage_claims')], ['sites', 'Work sites', may('manage_claims')], ['changes', 'Changes that collided', may('review_conflicts')], ['people', 'People and roles', may('manage_users')], ['deleting', 'Hidden and deleted records', may('hide_worker') || may('erase_worker')]].filter(function (v) { return v[2]; });
  // Whoever goes on to another page while one is still loading stays on the one they chose last: the late one is dropped, without a message.
  var wanted = 'figures';
  var frame = function (view, title, text) {
    if (view !== wanted) throw { code: 'ended' };
    asked = shown = null; late = ''; var word = later ? '<p class="note">' + esc(later) + '</p>' : ''; later = '';
    return '<div class="office" lang="en" dir="ltr"><section class="office-head"><div class="wrap"><div><h1>' + title + '</h1>' + text + '</div>' + app.leave + '</div>' +
      (VIEWS.length > 1 ? '<nav class="views wrap" aria-label="Office pages">' + VIEWS.map(function (v) { return '<button type="button" data-view="' + v[0] + '"' + (v[0] === view ? ' aria-current="page"' : '') + '>' + v[1] + '</button>'; }).join('') + '</nav>' : '') + '</section><div id="note" class="wrap" role="status">' + word + '</div>';
  };
  // One listener for as long as the page lives, because the pages below replace each other.
  if (!main.hasAttribute('data-views')) {
    main.setAttribute('data-views', '');
    main.addEventListener('click', function (e) { var b = e.target.closest('[data-view]'); if (b) main.dispatchEvent(new CustomEvent('ankita:view', { detail: b.getAttribute('data-view') })); });
  }
  main.onview && main.removeEventListener('ankita:view', main.onview);
  main.onview = function (e) { [].forEach.call(main.querySelectorAll('.views button'), function (b) { b.disabled = true; }); var from = wanted; wanted = e.detail; go(e.detail).catch(function (x) { if (x.code !== 'ended' && wanted === e.detail) { wanted = from; [].forEach.call(main.querySelectorAll('.views button'), function (b) { b.disabled = false; }); said2((later ? later + ' ' : '') + app.trouble(x)); later = ''; } }); };
  main.addEventListener('ankita:view', main.onview);
  var go = function (view) { return { figures: figures, claims: claims, forms: forms, sites: sites, changes: changes, people: people, deleting: deleting }[view](); };

  /* ---------- the page ---------- */
  var SCHEME = { DEATH_NATURAL: 'When a worker dies', DEATH_ACCIDENTAL: 'Death in an accident', FUNERAL_EXPENSES: 'Last rites', EDU_SCHOLARSHIP: 'Children’s education', MATERNITY: 'Childbirth', MARRIAGE_ASSISTANCE: 'Marriage', PENSION: 'Pension', HOSPITAL: 'Hospital', DISABILITY: 'Disability', DISABILITY_AIDS: 'Aids for disability', SKILL_TRAINING: 'Skill training' };
  var where = app.me.all_regions ? 'All districts' : app.me.regions.map(function (r) { return r.district || r.state; }).slice(0, 4).join(', ') + (app.me.regions.length > 4 ? ' and ' + (app.me.regions.length - 4) + ' more' : ''), turn = 0;
  function choose(p, el) {
    main.querySelectorAll('.periods button').forEach(function (b) { b.setAttribute('aria-pressed', b === el); }); main.querySelectorAll('.periods select').forEach(function (s) { s.classList.toggle('on', s === el); if (s !== el) s.value = ''; });
    // a short period still gets a two-week line, so that a trend can be seen
    var from = days(p.from, p.to) >= 7 ? p.from : plus(p.to, -13), ask = from < p.pFrom ? from : p.pFrom, mine = ++turn; main.querySelector('.metrics').classList.add('old');
    return app.api('GET', '/v1/admin/dashboard/activity?from=' + ask + '&to=' + p.to).then(function (d) {
      if (mine !== turn || !main.querySelector('.metrics')) return;      // they have gone on to another page
      measures(d, p, from);
      var span = function (a, b) { return a === b ? nice(a, true) : nice(a, a.slice(0, 4) !== b.slice(0, 4)) + ' to ' + nice(b, true); };
      main.querySelector('#span').textContent = span(p.from, p.to) + ', compared with ' + span(p.pFrom, p.pTo) + '.' + (days(p.from, p.to) < 7 ? ' The lines show the last 14 days, with the chosen days marked.' : '');
    });
  }
  function said(e) { if (e.code !== 'ended' && main.querySelector('.metrics')) { main.querySelector('.metrics').innerHTML = '<p class="wrong" role="alert">' + esc(app.trouble(e)) + '</p>'; main.querySelector('.metrics').classList.remove('old'); } }

  function figures() { return Promise.all([app.api('GET', '/v1/admin/dashboard/overview'), app.api('GET', '/v1/admin/dashboard/workers'), app.api('GET', '/v1/admin/dashboard/field-team'), app.me.capabilities.indexOf('manage_techs') >= 0 ? app.api('GET', '/v1/admin/techs?limit=50') : null, app.api('GET', '/v1/me/regions'), app.api('GET', '/v1/records/summary')]).then(function (r) {
    var over = r[0], people = r[1], cat = tile(over, 'category_totals');
    app.show(frame('figures', 'How the work is going', '<p>' + esc(app.me.display_name || 'Office') + ' · ' + esc(where) + '</p>') +
      '<div class="periods" role="group" aria-label="Period"><div class="wrap">' + QUICK.map(function (q, i) { return '<button type="button" aria-pressed="false" data-quick="' + i + '">' + q[0] + '</button>'; }).join('') + options() + '</div></div>' +
      '<section><div class="wrap"><p id="span" class="soft" role="status"></p><br><div class="metrics"></div></div></section>' +
      '<section class="mist"><div class="wrap pair-of"><div class="figure"><h2>From the first meeting to money paid</h2><p>All registered workers so far. The percentage is how many went on from the step before.</p><div id="funnel" class="plot"></div></div>' +
      '<div class="figure"><h2>Cards to renew</h2><p>Approved cards by the time left to renew them.</p><div id="renew" class="plot"></div><br><h2>Claims waiting more than 30 days</h2><p>Sent to the board and not yet decided.</p><div id="stuck" class="plot"></div></div></div></section>' +
      '<section><div class="wrap pair-of"><div class="figure"><h2>Where workers come from</h2><p>Home state of every registered worker. One square is one state or territory. Telangana is their place of work.</p><div id="states" class="plot"></div></div>' + (cat ? '<div class="figure"><h2>Social category</h2><p>As recorded on the board’s form. Only state and head office can see this.</p><div id="category" class="plot"></div></div>' : '<div></div>') + '</div></section>' +
      (r[3] ? '<section class="mist"><div class="wrap"><h2>Field team</h2><p>Work in the last 7 days. “Give a code” lets someone join on a new phone or browser.</p><div id="code"></div><div id="team"></div></div></section>' : '') +
      recordsPart(r[5]) + '<section><div class="wrap caveats"></div></section></div>');
    main.querySelector('.caveats').innerHTML = Array.from(new Set(over.caveats.concat(people.caveats))).map(function (c) { return '<p>' + esc(c) + '</p>'; }).join('');
    funnel(tile(people, 'funnel_total')); states(tile(people, 'origin_states'));
    var due = {}; tile(over, 'renewals_due').rows.forEach(function (x) { due[x[0]] = x[1]; });
    bars(main.querySelector('#renew'), [['In the next 30 days', due.due_30], ['In 31 to 60 days', due.due_60], ['In 61 to 90 days', due.due_90]].map(function (x) { return [x[0], x[1] === undefined ? 0 : x[1]]; }), 'cards');
    bars(main.querySelector('#stuck'), tile(people, 'claims_stuck_total').rows.map(function (x) { return [SCHEME[x[0]] || x[0], x[1]]; }).sort(function (a, b) { return (num(b[1]) || 0) - (num(a[1]) || 0); }), 'claims');
    if (cat) bars(main.querySelector('#category'), cat.rows.map(function (x) { return [{ MINORITIES: 'Minorities', OTHERS: 'Others' }[x[0]] || x[0], x[1]]; }), 'workers');
    if (r[3]) team(r[3], r[2], r[4]);
    main.querySelector('.office').addEventListener('click', function (e) { var b = e.target.closest('[data-quick]'), c = e.target.closest('[data-code]'); if (b) choose(QUICK[+b.getAttribute('data-quick')][1](), b).catch(said); if (c) giveCode(c); });
    records(main.querySelector('.office'));
    main.querySelector('.office').addEventListener('change', function (e) { var s = e.target.closest('.periods select'); if (s && s.value) choose((s.getAttribute('data-kind') === 'week' ? week : month)(s.value), s).catch(said); });
    return choose(QUICK[4][1](), main.querySelector('[data-quick="4"]')).catch(said);
  }); }
  return figures();
};
