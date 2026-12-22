// Two jobs: remember the language, and read the page aloud. The site works without either.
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
