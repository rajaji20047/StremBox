// Launch splash video (KING 2026-12-25): cold start only.
// Kill/restart (#kill) and player return (#return) land
// straight on home, no splash. Home boot/loading runs
// behind the overlay; it fades out when the short clip
// ends (hard cap so a stuck clip never blocks home).
(function () {
  function log(msg) {
    try { window.Native && Native.logApp('SPLASH', msg); } catch (_) {}
  }
  try {
    if (location.hash === '#kill' || location.hash === '#return') {
      log('skip hash=' + location.hash);
      return;
    }
    var raw = localStorage.getItem('strembox_state_v1');
    if (raw && JSON.parse(raw).reduceMotion) {
      log('skip reduceMotion');
      return;
    }
  } catch (_) {}
  var box = document.createElement('div');
  box.id = 'splashVid';
  var v = document.createElement('video');
  // Muted attribute + property BEFORE src: WebView's
  // autoplay check reads the attribute, and a play()
  // rejection used to fade the overlay out instantly,
  // so the animation never showed (KING 2026-12-25).
  v.muted = true;
  v.setAttribute('muted', '');
  v.autoplay = true;
  v.setAttribute('autoplay', '');
  v.playsInline = true;
  v.setAttribute('playsinline', '');
  v.preload = 'auto';
  v.src = 'splash.mp4';
  box.appendChild(v);
  document.body.appendChild(box);
  log('shown');
  var done = false;
  function out(why) {
    if (done) return;
    done = true;
    log('out ' + (why || 'ended'));
    box.classList.add('out');
    setTimeout(function () { box.remove(); }, 340);
  }
  v.addEventListener('ended', function () { out('ended'); });
  v.addEventListener('error', function () { out('error'); }, true);
  setTimeout(function () { out('cap'); }, 2600);
  function tryPlay() {
    var p = v.play();
    if (p && p.catch) {
      p.catch(function (e) {
        log('play rejected ' + (e && e.name));
        // One retry when the clip can actually play;
        // the hard cap still removes the overlay.
        v.addEventListener('canplay', function once() {
          v.removeEventListener('canplay', once);
          var p2 = v.play();
          if (p2 && p2.catch) p2.catch(function () { out('play-fail'); });
        });
      });
    }
  }
  tryPlay();
})();
