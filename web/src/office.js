// The office page: the period on top, then every measure with its trend and the change from the period before, the funnel, renewals, home states,
// claims that wait, and the field team. English only for now. Figures come from /v1/admin/dashboard/*, which hides groups under 10.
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
  var CARD = { approved: 'Approved', waiting: 'With the board', renewal: 'Being renewed', not_approved: 'Not approved', rejected: 'Rejected', not_applied: 'No form yet' };
  var GOT = { yes: 'Yes', no: 'No', unknown: 'Not written down' }, CHECK = { registration_clash: 'The card number is also on somebody else', registration_odd: 'The card number is not written as usual', maybe_twice: 'Maybe listed twice' };
  var pick = function (name, label, map) { return '<label>' + label + '<select name="' + name + '"><option value="">Any</option>' + Object.keys(map).map(function (k) { return '<option value="' + k + '">' + map[k] + '</option>'; }).join('') + '</select></label>'; };
  function recordsPart(sum) {
    var t = sum.total, line = function (r) { return '<tr><td>' + esc(r.district || 'Not written down') + '</td>' + [r.workers, r.approved, r.card_received, r.waiting, r.needs_check, r.without_phone].map(function (v) { return '<td>' + show(v) + '</td>'; }).join('') + '</tr>'; };
    return '<section class="records"><div class="wrap"><h2>Workers and their cards</h2><p>' + show(t.workers) + ' workers. ' + show(t.approved) + ' cards approved, and ' + show(t.card_received) + ' written down as received.</p>' +
      '<div class="scroll by-district"><table><thead><tr><th scope="col">District</th><th scope="col">Workers</th><th scope="col">Approved</th><th scope="col">Card received</th><th scope="col">With the board</th><th scope="col">To check</th><th scope="col">No mobile</th></tr></thead><tbody>' + sum.districts.map(line).join('') + '</tbody></table></div>' +
      '<form id="search" class="search" novalidate><label class="wide">Card number, phone number or full name<input name="q" autocomplete="off" spellcheck="false" maxlength="80"></label>' + pick('card_status', 'Card', CARD) + pick('card_received', 'Received', GOT) +
      '<label class="tick"><input type="checkbox" name="needs_check"> Only records to check</label><button class="btn" type="submit">Search</button></form><div id="hits" aria-live="polite"></div></div></section>';
  }
  function searchFor(f, after) {
    var q = f.elements.q.value.trim(), digits = q.replace(/[\s-]/g, ''), p = new URLSearchParams({ limit: 25 }), hits = main.querySelector('#hits');
    if (q) p.set(/^(\+?91|0)?[6-9]\d{9}$/.test(digits) ? 'phone' : /\d/.test(q) ? 'registration_no' : 'name', q);
    ['card_status', 'card_received'].forEach(function (k) { if (f.elements[k].value) p.set(k, f.elements[k].value); }); if (f.elements.needs_check.checked) p.set('needs_check', 'true'); if (after) p.set('after', after);
    return app.api('GET', '/v1/records?' + p).then(function (l) {
      if (!l.items.length) { hits.innerHTML = '<p class="empty">No worker in your districts fits this.</p>'; return; }
      hits.innerHTML = '<p class="soft">Names are shortened here. Every record you open is logged.</p><div class="scroll"><table class="hits"><thead><tr><th scope="col">Name</th><th scope="col">Record</th><th scope="col">District</th><th scope="col">Card</th><th scope="col">Received</th><th scope="col">Last camp</th><th scope="col">To check</th></tr></thead><tbody>' +
        l.items.map(function (r) { return '<tr><td>' + esc(r.display_name) + '</td><td><button class="btn quiet small" type="button" data-open="' + esc(r.worker_id) + '">Open</button></td><td>' + esc(r.district || '') + '</td><td>' + CARD[r.card_status] + '</td><td>' + GOT[r.card_received] + '</td><td>' + (r.last_camp ? nice(r.last_camp, true) : '-') + '</td><td>' + (r.needs_check.map(function (c) { return CHECK[c] || esc(c); }).join('. ') || '-') + '</td></tr>'; }).join('') +
        '</tbody></table></div>' + (l.has_more ? '<p><button class="btn quiet" type="button" data-more="' + esc(l.next_after) + '">Next 25</button></p>' : '') + '<div id="one" tabindex="-1"></div>';
    });
  }
  function openRecord(id, reason) {
    var box = main.querySelector('#one');
    return app.api('GET', '/v1/workers/' + id + '/record' + (reason ? '?reason=' + encodeURIComponent(reason) : '')).then(function (r) {
      var row = function (k, v) { return v ? '<dt>' + k + '</dt><dd>' + v + '</dd>' : ''; }, yes = function (v) { return v === undefined || v === null ? '' : v ? 'Yes' : 'No'; };
      box.innerHTML = '<div class="record"><h3>' + esc(r.name) + '</h3><dl>' + row('Card', CARD[r.card_status] + (r.is_renewal && r.card_status !== 'renewal' ? ', a renewal' : '')) + row('Card received', GOT[r.card_received]) + row('Card number', esc(r.registration_no || '')) + row('Good until', r.valid_until ? nice(r.valid_until, true) : '') +
        row('Receipt number', esc(r.receipt_no || '')) + row('Phone', esc(r.phone || 'None')) + row('Village', esc(r.village || '')) + row('District', esc(r.district || '')) + row('E-Shram', yes(r.has_eshram)) + row('PMSBY', yes(r.has_pmsby)) + row('Health screening', yes(r.health_screened)) +
        row('Camps', r.camps.map(function (c) { return (c.date ? nice(c.date, true) : 'No date') + ', ' + esc([c.site, c.mandal, c.district].filter(Boolean).join(', ')) + (c.field_worker ? ' (' + esc(c.field_worker) + ')' : ''); }).join('<br>')) + row('To check', (r.needs_check || []).map(function (c) { return CHECK[c] || esc(c); }).join('<br>')) + '</dl>' +
        (r.masked ? '<form id="why" class="search" novalidate data-id="' + esc(id) + '"><label class="wide">Why do you need the full details? This is logged with your name.<input name="reason" maxlength="200" autocomplete="off"></label><button class="btn" type="submit">Show full details</button></form>'
          : '<p>For a worker without a phone, once you know who they are:</p><button class="btn quiet" type="button" data-signin="' + esc(id) + '">Give a sign-in code</button>') + '<div class="given" aria-live="polite"></div></div>'; box.focus();
    });
  }
  function signInCode(b) {
    var out = b.parentNode.querySelector('.given'); b.disabled = true;
    return app.api('POST', '/v1/workers/' + b.getAttribute('data-signin') + '/sign-in-code').then(function (c) { out.innerHTML = '<div class="once" role="status">Code for this worker<bdi>' + esc(c.code) + '</bdi>It works once, for 24 hours. The worker picks “I have a code from Ankita’s staff” and then makes a PIN. It is not shown again.</div>'; }).finally(function () { b.disabled = false; });
  }
  function hitch(e) { if (e.code !== 'ended') { var h = main.querySelector('#one .given') || main.querySelector('#hits'); h.innerHTML = '<p class="wrong" role="alert">' + esc(e.status === 422 ? 'Write a reason of at least 3 letters.' : e.status === 404 ? 'This worker is not in your districts.' : app.trouble(e)) + '</p>'; } }

  /* ---------- the page ---------- */
  var SCHEME = { DEATH_NATURAL: 'When a worker dies', DEATH_ACCIDENTAL: 'Death in an accident', FUNERAL_EXPENSES: 'Last rites', EDU_SCHOLARSHIP: 'Children’s education', MATERNITY: 'Childbirth', MARRIAGE_ASSISTANCE: 'Marriage', PENSION: 'Pension' };
  var where = app.me.all_regions ? 'All districts' : app.me.regions.map(function (r) { return r.district || r.state; }).slice(0, 4).join(', ') + (app.me.regions.length > 4 ? ' and ' + (app.me.regions.length - 4) + ' more' : ''), turn = 0;
  function choose(p, el) {
    main.querySelectorAll('.periods button').forEach(function (b) { b.setAttribute('aria-pressed', b === el); }); main.querySelectorAll('.periods select').forEach(function (s) { s.classList.toggle('on', s === el); if (s !== el) s.value = ''; });
    // a short period still gets a two-week line, so that a trend can be seen
    var from = days(p.from, p.to) >= 7 ? p.from : plus(p.to, -13), ask = from < p.pFrom ? from : p.pFrom, mine = ++turn; main.querySelector('.metrics').classList.add('old');
    return app.api('GET', '/v1/admin/dashboard/activity?from=' + ask + '&to=' + p.to).then(function (d) {
      if (mine !== turn) return; measures(d, p, from);
      var span = function (a, b) { return a === b ? nice(a, true) : nice(a, a.slice(0, 4) !== b.slice(0, 4)) + ' to ' + nice(b, true); };
      main.querySelector('#span').textContent = span(p.from, p.to) + ', compared with ' + span(p.pFrom, p.pTo) + '.' + (days(p.from, p.to) < 7 ? ' The lines show the last 14 days, with the chosen days marked.' : '');
    });
  }
  function said(e) { if (e.code !== 'ended') { main.querySelector('.metrics').innerHTML = '<p class="wrong" role="alert">' + esc(app.trouble(e)) + '</p>'; main.querySelector('.metrics').classList.remove('old'); } }

  return Promise.all([app.api('GET', '/v1/admin/dashboard/overview'), app.api('GET', '/v1/admin/dashboard/workers'), app.api('GET', '/v1/admin/dashboard/field-team'), app.me.capabilities.indexOf('manage_techs') >= 0 ? app.api('GET', '/v1/admin/techs?limit=50') : null, app.api('GET', '/v1/me/regions'), app.api('GET', '/v1/records/summary')]).then(function (r) {
    var over = r[0], people = r[1], cat = tile(over, 'category_totals');
    app.show('<div class="office" lang="en" dir="ltr"><section class="office-head"><div class="wrap"><div><h1>How the work is going</h1><p>' + esc(app.me.display_name || 'Office') + ' · ' + esc(where) + '</p></div>' + app.leave + '</div></section>' +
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
    main.querySelector('.office').addEventListener('click', function (e) { var b = e.target.closest('[data-quick]'), c = e.target.closest('[data-code]'); if (b) choose(QUICK[+b.getAttribute('data-quick')][1](), b).catch(said); if (c) giveCode(c);
      var o = e.target.closest('[data-open]'), m = e.target.closest('[data-more]'), s = e.target.closest('[data-signin]'); if (o) openRecord(o.getAttribute('data-open')).catch(hitch); if (m) searchFor(main.querySelector('#search'), m.getAttribute('data-more')).catch(hitch); if (s) signInCode(s).catch(hitch); });
    main.querySelector('.office').addEventListener('submit', function (e) { e.preventDefault(); if (e.target.id === 'search') searchFor(e.target).catch(hitch); if (e.target.id === 'why') { var why = e.target.elements.reason.value.trim(); (why.length < 3 ? Promise.reject({ status: 422 }) : openRecord(e.target.getAttribute('data-id'), why)).catch(hitch); } });
    main.querySelector('.office').addEventListener('change', function (e) { var s = e.target.closest('.periods select'); if (s && s.value) choose((s.getAttribute('data-kind') === 'week' ? week : month)(s.value), s).catch(said); });
    return choose(QUICK[4][1](), main.querySelector('[data-quick="4"]')).catch(said);
  });
};
