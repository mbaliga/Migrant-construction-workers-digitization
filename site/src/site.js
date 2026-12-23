// Small jobs: remember the language, read the page aloud, count the numbers up, and answer a tap on the month chart. The site works without any of them.
(function () {
  var root = document.documentElement;
  function kept() { try { return localStorage.getItem('lang'); } catch (e) { return null; } }
  // The bare address asks for a language once. /privacy and /join are linked from the Play Store and from SMS, so they jump too.
  var jump = root.getAttribute('data-jump'), was = kept();
  if (jump !== null && /^[a-z]{2,3}$/.test(was || '') && location.hash !== '#pick') { location.replace('/' + was + '/' + jump + location.search); return; }

  function ready() {
    document.addEventListener('click', function (e) {
      var a = e.target.closest && e.target.closest('.names a'); if (a) try { localStorage.setItem('lang', a.getAttribute('lang')); } catch (x) {}
      [].forEach.call(document.querySelectorAll('details.lang[open]'), function (d) { if (!d.contains(e.target)) d.open = false; });
    });
    var button = document.querySelector('.listen'); if (button) reader(button);
    counters(); [].forEach.call(document.querySelectorAll('.months'), chart);
  }

  // The page already holds the final number. It counts up once, when it is first seen, and never for people who ask for less motion.
  function counters() {
    var all = document.querySelectorAll('[data-count]');
    if (!all.length || !window.IntersectionObserver || !window.requestAnimationFrame || (window.matchMedia && matchMedia('(prefers-reduced-motion: reduce)').matches)) return;
    var watch = new IntersectionObserver(function (seen) { seen.forEach(function (s) { if (s.isIntersecting) { watch.unobserve(s.target); up(s.target); } }); }, { threshold: .6 });
    [].forEach.call(all, function (e) { watch.observe(e); });
  }
  function up(e) {
    var to = +e.getAttribute('data-count'), box = e.firstChild, last = box.textContent, t0 = null, long = to < 100 ? 700 : 1400;
    e.style.minWidth = e.offsetWidth + 'px';
    requestAnimationFrame(function step(now) {
      if (t0 === null) t0 = now; var k = Math.min(1, (now - t0) / long); k = 1 - Math.pow(1 - k, 3);
      box.textContent = k < 1 ? String(Math.floor(to * k)).replace(/\B(?=(\d{3})+$)/g, ',') : last;
      if (k < 1) requestAnimationFrame(step); else e.style.minWidth = '';
    });
  }

  function chart(f) {
    var names = f.getAttribute('data-names').split('|'), values = f.getAttribute('data-values').split('|'), svg = f.querySelector('svg'), bars = svg.querySelectorAll('g'), at = +f.getAttribute('data-at');
    function pick(i) {
      i = Math.max(0, Math.min(names.length - 1, i)); bars[at].removeAttribute('class'); at = i; bars[at].setAttribute('class', 'on');
      f.querySelector('.readout span').textContent = names[at]; f.querySelector('.readout bdi').textContent = values[at]; f.setAttribute('aria-label', names[at] + ': ' + values[at]);
    }
    function over(e) { var r = svg.getBoundingClientRect(); pick(Math.floor((e.clientX - r.left) / r.width * names.length)); }
    svg.addEventListener('pointermove', over); svg.addEventListener('pointerdown', over); svg.addEventListener('click', over);
    f.addEventListener('keydown', function (e) { var d = { ArrowLeft: -1, ArrowRight: 1 }[e.key]; if (d) { e.preventDefault(); pick(at + d); } });
  }

  function reader(button) {
    var speech = window.speechSynthesis, on = false, line = null, sound = null, run = 0;
    function voice(want) {
      var all = speech ? speech.getVoices() : [];
      for (var w = 0; w < want.length; w++) for (var i = 0; i < all.length; i++) if ((all[i].lang || '').toLowerCase().replace('_', '-').indexOf(want[w]) === 0) return all[i];
      return null;
    }
    // In the preview several languages share one page, so look things up each time.
    function box() { return document.querySelector('[data-lang]:not([hidden])') || root; }
    function lines() {
      return [].filter.call(box().querySelectorAll('[data-say]'), function (e) { return !e.closest('[hidden]'); }).map(function (e) {
        var want = (e.getAttribute('data-voices') || box().getAttribute('data-voices') || 'en').split(' '), v = voice(want), text = e.getAttribute('data-say') || e.textContent;
        if (v && e.getAttribute('data-hi') && v.lang.toLowerCase().indexOf('hi') === 0) text = e.getAttribute('data-hi');
        return { el: e, voice: v, text: text };
      }).filter(function (l) { return l.voice; });
    }
    function file() { return box().getAttribute('data-audio'); }
    function show() {
      button.hidden = !(file() || lines().length);
      button.setAttribute('aria-pressed', on); button.querySelector('span').textContent = on ? (box().getAttribute('data-stop') || 'Stop') : (box().getAttribute('data-listen') || 'Listen');
    }
    function mark(e) { if (line) line.classList.remove('now'); line = e; if (e) { e.classList.add('now'); var r = e.getBoundingClientRect(); if (r.top < 60 || r.bottom > innerHeight - 110) e.scrollIntoView({ block: 'center' }); } }
    function stop() { run++; on = false; mark(null); if (speech) speech.cancel(); if (sound) { sound.pause(); sound = null; } show(); }
    function start() {
      on = true; show(); var mine = ++run;
      if (file()) { sound = new Audio(file()); sound.onended = stop; sound.onerror = stop; sound.play(); return; }
      var list = lines(), n = 0; speech.cancel();
      (function next() {
        if (mine !== run) return; if (n >= list.length) return stop();
        var l = list[n++], u = new SpeechSynthesisUtterance(l.text); u.voice = l.voice; u.lang = l.voice.lang.replace('_', '-'); u.rate = .9; reader.keep = u;
        u.onstart = function () { if (mine === run) mark(l.el); }; u.onend = function () { setTimeout(next, 250); }; u.onerror = function (e) { if (e.error !== 'canceled' && e.error !== 'interrupted') setTimeout(next, 50); };
        speech.speak(u);
      })();
    }
    button.addEventListener('click', function () { if (on) stop(); else start(); });
    addEventListener('pagehide', stop); addEventListener('ankita:page', stop);
    if (speech && speech.addEventListener) speech.addEventListener('voiceschanged', function () { if (!on) show(); });
    show();
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', ready); else ready();
})();
