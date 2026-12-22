(function () {
  var root = document.documentElement, dark = window.matchMedia && matchMedia('(prefers-color-scheme: dark)');
  root.classList.remove('nojs');
  function saved() { try { return localStorage.getItem('theme'); } catch (e) { return null; } }
  function now() { return root.getAttribute('data-theme') || (dark && dark.matches ? 'dark' : 'light'); }
  if (saved()) root.setAttribute('data-theme', saved());
  document.addEventListener('DOMContentLoaded', function () {
    var b = document.querySelector('.theme');
    function show() { var d = now() === 'dark'; b.setAttribute('aria-pressed', d); b.querySelector('span').textContent = d ? 'Dark' : 'Light'; }
    if (b) {
      show();
      b.addEventListener('click', function () { var t = now() === 'dark' ? 'light' : 'dark'; root.setAttribute('data-theme', t); try { localStorage.setItem('theme', t); } catch (e) {} show(); });
      if (dark && dark.addEventListener) dark.addEventListener('change', show);
    }
    // three doors, one wall: draw the leaning shared walls when they stand side by side
    [].forEach.call(document.querySelectorAll('.doors'), function (box) {
    var doors = [].slice.call(box.querySelectorAll('.door')), svg, lean = [[6, -5], [-5, 6]], q = [[22, 26, 14, 18], [16, 12, 18, 14], [13, 18, 26, 21]];
    function draw() {
      var side = doors.length > 1 && doors[1].offsetTop === doors[0].offsetTop && doors[1].offsetLeft > 0;
      box.classList.toggle('cells', side); if (svg) svg.style.display = side ? '' : 'none'; if (!side) return;
      if (!svg) { svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg'); svg.setAttribute('aria-hidden', 'true'); box.insertBefore(svg, box.firstChild); svg.style.display = ''; }
      var W = box.clientWidth, H = box.clientHeight, d = '';
      doors.forEach(function (el, i) {
        var l = lean[i - 1] || [0, 0], r = lean[i] || [0, 0], x = el.offsetLeft, y = x + el.offsetWidth, c = q[i];
        var tl = x + l[0], bl = x + l[1], tr = y + r[0], br = y + r[1];
        d += 'M' + (tl + c[0]) + ' 0L' + (tr - c[2]) + ' 0Q' + tr + ' 0 ' + tr + ' ' + c[2] + 'L' + br + ' ' + (H - c[3]) + 'Q' + br + ' ' + H + ' ' + (br - c[3]) + ' ' + H + 'L' + (bl + c[1]) + ' ' + H + 'Q' + bl + ' ' + H + ' ' + bl + ' ' + (H - c[1]) + 'L' + tl + ' ' + c[0] + 'Q' + tl + ' 0 ' + (tl + c[0]) + ' 0Z';
      });
      svg.setAttribute('viewBox', '0 0 ' + W + ' ' + H); svg.innerHTML = '<path d="' + d + '"/>';
    }
    draw(); if (window.ResizeObserver) new ResizeObserver(draw).observe(box);
    });
  });
})();
