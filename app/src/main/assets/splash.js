// Launch splash video (KING 2026-12-25): cold start only.
// Kill/restart (#kill) and player return (#return) land
// straight on home, no splash. Home boot/loading runs
// behind the overlay; it fades out when the short clip
// ends (hard cap so a stuck clip never blocks home).
(function () {
  try {
    if (location.hash === '#kill' || location.hash === '#return') return;
    var raw = localStorage.getItem('strembox_state_v1');
    if (raw && JSON.parse(raw).reduceMotion) return;
  } catch (_) {}
  var box = document.createElement('div');
  box.id = 'splashVid';
  var v = document.createElement('video');
  v.src = 'splash.mp4';
  v.muted = true;
  v.autoplay = true;
  v.playsInline = true;
  v.setAttribute('playsinline', '');
  box.appendChild(v);
  document.body.appendChild(box);
  var done = false;
  function out() {
    if (done) return;
    done = true;
    box.classList.add('out');
    setTimeout(function () { box.remove(); }, 340);
  }
  v.addEventListener('ended', out);
  v.addEventListener('error', out);
  setTimeout(out, 2600);
  var p = v.play();
  if (p && p.catch) p.catch(out);
})();
