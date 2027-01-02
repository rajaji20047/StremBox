'use strict';

/*
 * StremBox UI — Dark cinematic aesthetic, 100% Stremio-addon driven.
 * Zero bundled catalog. Default addon on first launch: Cinemeta only.
 */

const STORE_KEY = 'strembox_state_v1';
const native = window.Native || null;

// App function logs (About logo double tap > App Logs,
// separate from Player Logs; KING 2026-12-25: every app
// process except the player): home/catalog, search,
// details/metadata, addon/CS3, links, settings, DNS,
// update, library/CW and page errors, as operation
// summaries with timing. Render/scroll/prefetch noise
// stays out so the capped file does not fill with spam.
function appLog(tag, message) {
  try { native?.logApp?.(tag, String(message)); } catch (_) {}
}
window.addEventListener('error', (e) => {
  appLog('ERROR', (e.message || 'page error') +
    (e.filename ? ' at ' + e.filename.split('/').pop() + ':' + (e.lineno || 0) : ''));
});
window.addEventListener('unhandledrejection', (e) => {
  const r = e.reason;
  appLog('ERROR', 'unhandled ' + ((r && (r.message || r.name)) || r || 'rejection'));
});

// Real app version from native; hardcode is only a fallback.
function appVersion() {
  try { return native?.getAppVersion?.() || '2.3.1'; } catch (_) { return '2.3.1'; }
}
function appAbi() {
  try { return native?.getAppAbi?.() || 'ARM64'; } catch (_) { return 'ARM64'; }
}
function isNewerVersion(tag, cur) {
  const a = String(tag).split('.').map((n) => parseInt(n, 10) || 0);
  const b = String(cur).split('.').map((n) => parseInt(n, 10) || 0);
  for (let i = 0; i < Math.max(a.length, b.length); i++) {
    if ((a[i] || 0) !== (b[i] || 0)) return (a[i] || 0) > (b[i] || 0);
  }
  return false;
}

const $ = (sel, root = document) => root.querySelector(sel);

const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));

const html = (v) =>
  String(v ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');

const spin = '<span class="spin" aria-hidden="true"></span>';

function cloneCinemeta() {
  return JSON.parse(JSON.stringify(Stremio.DEFAULT_CINEMETA));
}

// Default home shelves: only the first Cinemeta row
// (Popular movies) is on, the rest are off. The user can
// turn any of them back on in Catalog Manager.
function defaultCatalogPrefs() {
  const addon = Stremio.DEFAULT_CINEMETA;
  return {
    order: [],
    hidden: (addon.catalogs || []).slice(1)
      .map((c) => catalogKey(addon, c)),
    layout: {},
    cinemetaOneRowDefault: true,
  };
}

// Catalog duplication protection: an addon identity does not
// change with small URL differences (http/https, www,
// trailing slash, manifest.json), so it won't re-add.
function canonicalAddonKey(raw) {
  try {
    const u = new URL(Stremio.normalizeAddonUrl(raw));
    const host = u.hostname.toLowerCase().replace(/^www\./, '');
    const port = u.port && u.port !== '80' && u.port !== '443' ? ':' + u.port : '';
    const path = u.pathname.replace(/\/manifest\.json$/i, '').replace(/\/+$/, '');
    return host + port + path;
  } catch (_) {
    return String(raw || '').trim().toLowerCase();
  }
}

function sameAddon(a, b) {
  if (!a || !b) return false;
  const aUrl = canonicalAddonKey(a.url || a.baseUrl);
  const bUrl = canonicalAddonKey(b.url || b.baseUrl);
  if (aUrl && aUrl === bUrl) return true;
  return !!(a.id && b.id && a.id === b.id
    && canonicalAddonKey(a.baseUrl || a.url) === canonicalAddonKey(b.baseUrl || b.url));
}

function dedupeAddonCatalogs(addon) {
  if (!addon || !Array.isArray(addon.catalogs)) return addon;
  const seen = new Set();
  addon.catalogs = addon.catalogs.filter((c) => {
    if (!c || !c.type || !c.id) return false;
    const k = `${c.type}|${c.id}`;
    if (seen.has(k)) return false;
    seen.add(k);
    return true;
  });
  return addon;
}

function dedupeAddons(list) {
  const out = [];
  for (const addon of (Array.isArray(list) ? list : [])) {
    if (!addon || typeof addon !== 'object') continue;
    dedupeAddonCatalogs(addon);
    const idx = out.findIndex((a) => sameAddon(a, addon));
    if (idx < 0) out.push(addon);
    // Among duplicates keep the enabled one so catalogs stay.
    else if (out[idx].enabled === false && addon.enabled !== false) out[idx] = addon;
  }
  return out;
}

const SMART_SORT_MODES = [
  { id: 'best', title: 'Best match', desc: 'Best for this device first · recommended' },
  { id: 'quality', title: 'Highest quality', desc: '4K first, then HDR, then 1080p' },
  { id: 'smallest', title: 'Smallest file', desc: 'Starts faster and uses less data' },
  { id: 'largest', title: 'Largest file', desc: 'Usually the highest bitrate' },
  { id: 'addon', title: 'Addon order', desc: 'Grouped by addon, like before' },
];
const SMART_VALID_SORT = new Set(SMART_SORT_MODES.map((m) => m.id));
const SMART_VALID_MAX_RES = new Set(['auto', '1080', '2160']);
const SMART_VALID_SIZE = new Set([0, 5, 10, 20, 30]);
const SMART_FILTER_GROUPS = [
  { key: 'res', label: 'RESOLUTION', options: [['4k', '4K'], ['1080p', '1080p'], ['720p', '720p'], ['sd', 'SD']] },
  { key: 'hdr', label: 'HDR', options: [['dv', 'Dolby Vision'], ['hdr10', 'HDR10 / HDR10+'], ['sdr', 'SDR']] },
  { key: 'video', label: 'VIDEO', options: [['hevc', 'HEVC'], ['h264', 'H.264'], ['av1', 'AV1']] },
  { key: 'audio', label: 'AUDIO', options: [['atmos', 'Atmos'], ['dd', 'DD+ / DD 5.1'], ['dts', 'DTS / TrueHD'], ['stereo', 'Stereo']] },
  { key: 'source', label: 'SOURCE', options: [['remux', 'Remux'], ['bluray', 'Blu-ray'], ['webdl', 'WEB-DL'], ['webrip', 'WEBRip']] },
];
function defaultSmartStreams() {
  return {
    sort: 'best',
    maxRes: 'auto',
    mobileData: 'save',
    persist: true,
    res: [],
    hdr: [],
    video: [],
    audio: [],
    source: [],
    maxSizeGb: 0,
    instantOnly: false,
    hideLowQuality: true,
  };
}
function normalizeSmartStreams(raw) {
  const d = defaultSmartStreams();
  if (!raw || typeof raw !== 'object') return d;
  d.sort = SMART_VALID_SORT.has(raw.sort) ? raw.sort : 'best';
  d.maxRes = SMART_VALID_MAX_RES.has(String(raw.maxRes)) ? String(raw.maxRes) : 'auto';
  d.mobileData = raw.mobileData === 'best' ? 'best' : 'save';
  d.persist = raw.persist !== false;
  for (const g of SMART_FILTER_GROUPS) {
    const allowed = new Set(g.options.map(([k]) => k));
    d[g.key] = Array.isArray(raw[g.key])
      ? [...new Set(raw[g.key].map(String).filter((v) => allowed.has(v)))]
      : [];
  }
  const sz = Number(raw.maxSizeGb);
  d.maxSizeGb = SMART_VALID_SIZE.has(sz) ? sz : 0;
  d.instantOnly = !!raw.instantOnly;
  d.hideLowQuality = raw.hideLowQuality !== false;
  return d;
}

function loadState() {
  try {
    const raw = localStorage.getItem(STORE_KEY);
    if (raw) {
      const s = JSON.parse(raw);
      if (s && typeof s === 'object') {
        s.addons = dedupeAddons(s.addons);
        if (!s.addons.length) s.addons = [cloneCinemeta()];
        if (!Array.isArray(s.saved)) s.saved = [];
        if (!Array.isArray(s.liked)) s.liked = [];
        if (!Array.isArray(s.watched)) s.watched = [];
        if (!Array.isArray(s.history)) s.history = [];
        if (typeof s.reduceMotion !== 'boolean') s.reduceMotion = false;
        if (typeof s.hwDecodeMpv !== 'boolean') s.hwDecodeMpv = true;
        if (typeof s.playerEngineExo !== 'boolean') s.playerEngineExo = false;
        if (typeof s.pauseHistory !== 'boolean') s.pauseHistory = false;
        if (!s.catalogPrefs || typeof s.catalogPrefs !== 'object') {
          s.catalogPrefs = defaultCatalogPrefs();
        }
        if (!Array.isArray(s.catalogPrefs.order)) s.catalogPrefs.order = [];
        if (!Array.isArray(s.catalogPrefs.hidden)) s.catalogPrefs.hidden = [];
        s.catalogPrefs.order = [...new Set(s.catalogPrefs.order)];
        s.catalogPrefs.hidden = [...new Set(s.catalogPrefs.hidden)];
        if (!s.catalogPrefs.layout || typeof s.catalogPrefs.layout !== 'object') s.catalogPrefs.layout = {};
        // One-time: existing installs also get the one-row
        // Cinemeta default. The flag keeps later manual
        // Catalog Manager choices from being overridden.
        if (!s.catalogPrefs.cinemetaOneRowDefault) {
          const addon = Stremio.DEFAULT_CINEMETA;
          const hidden = new Set(s.catalogPrefs.hidden);
          if (addon.catalogs?.[0]) hidden.delete(catalogKey(addon, addon.catalogs[0]));
          defaultCatalogPrefs().hidden.forEach((k) => hidden.add(k));
          s.catalogPrefs.hidden = [...hidden];
          s.catalogPrefs.cinemetaOneRowDefault = true;
        }
        if (!s.metaMap || typeof s.metaMap !== 'object') s.metaMap = {};
        if (!s.lastSeason || typeof s.lastSeason !== 'object') s.lastSeason = {};
        if (!s.lastEpisode || typeof s.lastEpisode !== 'object') s.lastEpisode = {};
        s.smartStreams = normalizeSmartStreams(s.smartStreams);
        // Only one player: MPV. Clear old player choices.
        delete s.autoFallback;
        delete s.engine;
        delete s.hwDecodeExo;
        delete s.playerFallback;
        // HW/SW is always auto by source; drop old manual choices.
        Object.keys(s).forEach((k) => {
          if (k.endsWith('HwDecode')) delete s[k];
        });
        return s;
      }
    }
  } catch (_) {}
  return {
    addons: [cloneCinemeta()],
    saved: [],      // array of compact item objects
    liked: [],      // array of liked item keys
    watched: [],    // array of item IDs
    history: [],    // recent viewed/searched history
    reduceMotion: false,
    hwDecodeMpv: true,
    playerEngineExo: false,
    pauseHistory: false,
    catalogPrefs: defaultCatalogPrefs(),
    metaMap: {},    // cached minimal item summaries by `${type}:${id}`
    lastSeason: {}, // remembered selected season per `series:<id>`
    lastEpisode: {}, // remembered last played episode per `series:<id>`
    smartStreams: defaultSmartStreams(),
  };
}

let S = loadState();
let smartStreamsSession = null;
let tab = 'home';
let mode = ''; // '' | 'movie' | 'series'
let selectedGenre = ''; // '' | genre name
let homeRows = []; // [{ key, title, addonName, type, catalogId, items }]
let catalogRefreshing = false; // catalog refresh in flight: refresh button spins
const seriesEpisodesMap = new Map(); // 'series:<id>' -> { seriesId, seriesName, background, videos }
let heroItems = [];
let heroIdx = 0;
// Hero intro is cold-start only (KING 2026-12-25):
// kill/restart (#kill) and player return (#return) land
// straight on settled home, no intro replay.
let heroIntroShown = location.hash === '#return' ||
  location.hash === '#kill';
let heroTimer = null;
let searchTimer = null;
let homeCs3SearchTimer = null;
let homeCs3SearchGen = 0;
let homeCs3SearchKey = '';
let homeCs3Query = '';
let homeCs3ResultsHtml = '';
let homeCs3ResultsOpen = false;
let homeCs3SearchOpen = false; // collapsed round button until tapped
let homeCs3SearchState = ''; // '' | loading | done | error | msg
let homeCs3ResultsAt = 0;
let homeLastScrollAt = 0; // last home scroll (vertical or rail)
let toastTimer = null;
let streamChoices = [];
let progressMap = {};
let lastLinksMap = {};

function refreshLastLinks() {
  if (!native?.getAllLastLinks) return;
  try {
    lastLinksMap = JSON.parse(native.getAllLastLinks() || '{}') || {};
  } catch (_) {
    lastLinksMap = {};
  }
}

function getLastLink(pk) {
  if (!pk) return null;
  if (lastLinksMap[pk]?.url) return lastLinksMap[pk];
  if (native?.getLastLink) {
    try {
      const raw = native.getLastLink(pk);
      if (raw) {
        const obj = JSON.parse(raw);
        if (obj?.url) {
          lastLinksMap[pk] = obj;
          return obj;
        }
      }
    } catch (_) {}
  }
  if (progressMap[pk]?.url) return { url: progressMap[pk].url, label: progressMap[pk].label || '' };
  return null;
}

function refreshProgress() {
  if (!native?.getAllProgress) return;
  try {
    progressMap = JSON.parse(native.getAllProgress() || '{}') || {};
  } catch (_) {
    progressMap = {};
  }
}

function applyMotionPref() {
  document.body.classList.toggle('reduce-motion', !!S.reduceMotion);
}

function save() {
  try {
    localStorage.setItem(STORE_KEY, JSON.stringify(S));
  } catch (_) {
    // Quota full: trim old meta cache, then save again, else
    // CS3 plugin state vanished on restart.
    try {
      const keys = Object.keys(S.metaMap || {});
      keys.slice(0, Math.max(0, keys.length - 100)).forEach((k) => delete S.metaMap[k]);
      localStorage.setItem(STORE_KEY, JSON.stringify(S));
    } catch (_) {}
  }
  try {
    if (S.cs3) native?.setCs3State?.(JSON.stringify(S.cs3));
  } catch (_) {}
  applyMotionPref();
}

// Jitter guard: localStorage writes are synchronous and the
// state blob is large, so a save on a tap/search/detail path
// blocked the frame that should paint the response. The
// in-memory state is already updated; persist it at idle.
let saveSoonQueued = false;
function saveSoon() {
  if (saveSoonQueued) return;
  saveSoonQueued = true;
  const run = () => { saveSoonQueued = false; save(); };
  if (window.requestIdleCallback) requestIdleCallback(run, { timeout: 1000 });
  else setTimeout(run, 50);
}
// Progressive arrivals (search/link sources landing in a
// burst) each rebuilt the whole list; coalesce a burst into
// one paint per frame. Direct paints (tap, final) stay sync.
function rafCoalesce(fn) {
  let queued = false;
  return () => {
    if (queued) return;
    queued = true;
    requestAnimationFrame(() => { queued = false; fn(); });
  };
}

// On restart, restore CS3 state from native backup (so
// catalogs survive missing/stale localStorage).
function restoreCs3State() {
  try {
    const raw = native?.getCs3State?.();
    if (!raw) { if (S.cs3) save(); return; }
    const st = JSON.parse(raw);
    if (st && (st.plugins?.length || st.repos?.length)) S.cs3 = st;
  } catch (_) {}
}

function notify(msg) {
  const el = $('#toast');
  if (!el) return;
  el.textContent = String(msg || '');
  el.classList.add('on');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove('on'),
    el.textContent.length > 60 ? 5000 : 2300);
}

function icon(name, size = 24, filled = false) {
  const body = (typeof shapes !== 'undefined' && shapes[name]) ? shapes[name] : '';
  return `<svg width="${size}" height="${size}" viewBox="0 0 24 24" fill="${filled ? 'currentColor' : 'none'}" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${body}</svg>`;
}

function btn(action, label, body, cls = '', key = '', extra = '') {
  return `<button type="button" class="${cls}" data-do="${action}" data-key="${html(key)}" aria-label="${html(label)}" ${extra}>${body}</button>`;
}

function tool(ico, action, label, key = '', cls = 'tool', size = 24) {
  return btn(action, label, icon(ico, size), cls, key);
}

function pill(action, label, key, on = false) {
  return btn(action, label, html(label), 'pill' + (on ? ' sel' : ''), key, 'aria-pressed="' + on + '"');
}

function topLayer() {
  const layers = $('#layers');
  return layers ? layers.lastElementChild : null;
}

function pop(immediate = false) {
  const el = topLayer();
  if (!el) return false;
  if (immediate || el.classList.contains('closing')) {
    el.remove();
    return true;
  }
  // Exit the way it entered: page slides right, sheet drops,
  // layer sinks, all with the shade fading (CSS .closing).
  // Close during the entrance: .closing kills the entrance
  // animation, so the layer/sheet first snapped back to its
  // rest spot and exited from there (visible jump on a fast
  // back). Pin the current animated transform inline, then
  // release it after a reflow so the exit transition runs
  // from where the entrance actually was.
  const sheet = el.querySelector(':scope > .sheet');
  const pin = (node) => {
    if (!node) return;
    const t = getComputedStyle(node).transform;
    if (t && t !== 'none') node.style.transform = t;
  };
  pin(el);
  pin(sheet);
  el.classList.add('closing');
  void el.offsetWidth;
  el.style.transform = '';
  if (sheet) sheet.style.transform = '';
  setTimeout(() => el.remove(), 135);
  return true;
}

// About logo double tap opens the only logs entry point
// (KING 2026-12-25). Back closes that panel before it
// leaves Settings; a logs page above Settings pops back
// to the same About spot.
function closeAboutLogsPanel(layer = topLayer()) {
  const panel = layer?.querySelector?.('#aboutLogsPanel:not([hidden])');
  if (!panel) return false;
  panel.hidden = true;
  layer.querySelector('#aboutLogo')?.setAttribute('aria-expanded', 'false');
  return true;
}

// Fade back (KING 2026-12-24, option 1): the swipe only
// fades opacity, nothing follows the finger. Moving the
// sheet dragged its glass blur across the page and
// repainted it every frame -- that was the link-box lag.
// Opacity is compositor-only and the glass stays put, so
// no blur is added, paused or removed anywhere. Fade
// intensity is fast: opacity answers from the first
// pixels of the swipe, not creeping behind it.
// Cleanup/watchdog/latest-progress rules from the peek
// attempt stay: a new gesture force-clears the old one,
// only the latest progress applies per rAF, and a dropped
// gesture settles itself. Root home gets no fade.
let backPeek = null;
let backPeekGen = 0;

function clearPeekStyles(st) {
  if (!st) return;
  for (const node of [st.el, st.sheet]) {
    if (!node) continue;
    node.style.transform = '';
    node.style.transition = '';
    node.style.willChange = '';
    // animation stays 'none' on purpose: clearing it would
    // restart the entrance animation on the settled layer.
    node.style.opacity = '';
  }
  if (st.el) {
    st.el.classList.remove('backPeek', 'backSettle', 'backCommit');
    st.el.style.removeProperty('--peekShade');
  }
}

function forceClearBackPeek() {
  backPeekGen++;
  if (!backPeek) return;
  const st = backPeek;
  backPeek = null;
  if (st.raf) cancelAnimationFrame(st.raf);
  clearTimeout(st.watchdog);
  clearPeekStyles(st);
}

function armPeekWatchdog(st) {
  clearTimeout(st.watchdog);
  st.watchdog = setTimeout(() => {
    if (backPeek === st) settleBackPeek();
  }, 1600);
}

function applyBackPeek() {
  const st = backPeek;
  if (!st) return;
  st.raf = 0;
  if (!st.el.isConnected) { forceClearBackPeek(); return; }
  // Fast intensity: boost progress so the fade answers
  // immediately, capped so the page never goes fully
  // invisible before the commit actually happens.
  const f = Math.min(1, st.progress * 1.7);
  if (st.kind === 'sheet') {
    st.sheet.style.opacity = String(1 - f * 0.55);
    st.el.style.setProperty('--peekShade', String(1 - f * 0.8));
  } else if (st.kind === 'main') {
    st.el.style.opacity = String(1 - f * 0.3);
  } else {
    st.el.style.opacity = String(1 - f * 0.55);
  }
}

function settleBackPeek() {
  const st = backPeek;
  if (!st) return;
  backPeek = null;
  const gen = ++backPeekGen;
  if (st.raf) cancelAnimationFrame(st.raf);
  clearTimeout(st.watchdog);
  // Transition first, then clear opacity: the settle runs
  // from the faded spot, never a snap to full first.
  const node = st.kind === 'sheet' ? st.sheet : st.el;
  if (node && node.isConnected) {
    node.style.transition = 'opacity 160ms ease-out, transform 160ms ease-out';
    void node.offsetWidth;
    node.style.opacity = '';
    node.style.transform = '';
  }
  if (st.kind === 'sheet' && st.el.isConnected) {
    st.el.classList.add('backSettle');
    void st.el.offsetWidth;
    st.el.style.setProperty('--peekShade', '1');
  }
  setTimeout(() => {
    if (gen === backPeekGen) clearPeekStyles(st);
  }, 180);
}

function commitBackPeek() {
  const st = backPeek;
  if (!st) return false;
  backPeek = null;
  backPeekGen++;
  if (st.raf) cancelAnimationFrame(st.raf);
  clearTimeout(st.watchdog);
  if (st.kind === 'main') {
    // Tab/search commit: clear the fade, the normal back
    // path below does the (next-frame) home render.
    clearPeekStyles(st);
    return false;
  }
  const el = st.el;
  if (!el.isConnected) return true;
  el.classList.add('closing');
  // Fade out in place: inline transform none wins over the
  // .closing slide/drop rules, so nothing moves.
  if (st.kind === 'sheet') {
    el.classList.add('backCommit');
    st.sheet.style.transition = 'opacity 110ms ease';
    if (!st.sheet.style.transform) st.sheet.style.transform = 'none';
    void st.sheet.offsetWidth;
    st.sheet.style.opacity = '0';
    el.style.setProperty('--peekShade', '0');
  } else {
    el.style.transition = 'opacity 110ms ease';
    if (!el.style.transform) el.style.transform = 'none';
    void el.offsetWidth;
    el.style.opacity = '0';
  }
  setTimeout(() => el.remove(), 135);
  return true;
}

window.handleAndroidBackStart = (edge) => {
  forceClearBackPeek();
  if (document.body.classList.contains('reduce-motion')) return;
  const dir = edge === 1 ? -1 : 1;
  const layer = topLayer();
  // Panel-open back only closes the panel, so no page fade.
  if (layer?.querySelector?.('#aboutLogsPanel:not([hidden])')) return;
  if (layer && !layer.classList.contains('closing') &&
      !layer.classList.contains('playLoading')) {
    const sheet = layer.querySelector(':scope > .sheet');
    if (layer.classList.contains('veil') && sheet) {
      sheet.style.transition = '';
      const sheetT = getComputedStyle(sheet).transform;
      if (sheetT && sheetT !== 'none') sheet.style.transform = sheetT;
      sheet.style.animation = 'none';
      sheet.style.willChange = 'opacity';
      layer.classList.add('backPeek');
      layer.style.setProperty('--peekShade', '1');
      backPeek = { kind: 'sheet', el: layer, sheet, dir,
        progress: 0, raf: 0, watchdog: 0 };
    } else {
      layer.style.transition = '';
      const layerT = getComputedStyle(layer).transform;
      if (layerT && layerT !== 'none') layer.style.transform = layerT;
      layer.style.animation = 'none';
      layer.style.willChange = 'opacity';
      backPeek = { kind: 'layer', el: layer, sheet: null, dir,
        progress: 0, raf: 0, watchdog: 0 };
    }
  } else if (!layer && (tab !== 'home' ||
      (tab === 'home' && (homeCs3SearchOpen || homeCs3ResultsOpen)))) {
    const main = $('#main');
    if (!main) return;
    main.style.transition = '';
    main.style.willChange = 'opacity';
    backPeek = { kind: 'main', el: main, sheet: null, dir,
      progress: 0, raf: 0, watchdog: 0 };
  } else {
    return;
  }
  armPeekWatchdog(backPeek);
};

window.handleAndroidBackProgress = (progress, edge) => {
  const st = backPeek;
  if (!st) return;
  st.progress = Math.min(1, Math.max(0, Number(progress) || 0));
  st.dir = edge === 1 ? -1 : 1;
  armPeekWatchdog(st);
  if (!st.raf) st.raf = requestAnimationFrame(applyBackPeek);
};

window.handleAndroidBackCancel = () => settleBackPeek();

function openPage(title, bodyHtml, cls = '') {
  const layer = document.createElement('section');
  layer.className = 'layer page ' + cls;
  layer.innerHTML = `<header class="bar">${tool('back', 'back', 'Back', '', 'dtBack', 24)}<h2 class="flex">${html(title)}</h2></header><div class="scroll">${bodyHtml}</div>`;
  $('#layers').appendChild(layer);
  return layer;
}

function openSheet(title, bodyHtml, cls = '', headAction = '') {
  // Every box works like the movie link box (KING
  // 2026-12-27): one box of a kind at a time. A second open
  // of the same box replaces the old one instead of
  // stacking under it, so closing one never leaves another
  // behind. A different box (Smart Streams over the link
  // box) still opens on top as before.
  const sheetKey = cls.includes('streamSheet') ? 'streamSheet'
    : (cls || title);
  $$('.layer.veil').forEach((el) => {
    if (el.dataset.sheetKey === sheetKey) el.remove();
  });
  const layer = document.createElement('div');
  layer.className = 'layer veil ' + cls;
  layer.dataset.sheetKey = sheetKey;
  layer.innerHTML = `<div class="sheet" role="dialog" aria-label="${html(title)}">
    <div class="handle"></div>
    <div class="sheetHead"><h2 class="flex">${html(title)}</h2>${headAction}${tool('close', 'closeLayer', 'Close', '', 'round', 20)}</div>
    <div class="sheetBody">${bodyHtml}</div>
  </div>`;
  layer.addEventListener('click', (e) => {
    if (e.target !== layer) return;
    // Shade tap closes this box only: pop() removes the top
    // layer, which is a different box when one sits above.
    if (topLayer() === layer) pop();
    else layer.remove();
  });
  $('#layers').appendChild(layer);
  return layer;
}

// One link box at a time (KING 2026-12-23): a second open used to
// stack a second box under the first, so closing one left another
// behind. Every picker open first removes any existing link box.
function closeStreamSheets() {
  $$('.layer.streamSheet').forEach((el) => el.remove());
}
function streamSheetOpen() {
  return !!$('.layer.streamSheet');
}

function itemKey(item) {
  return `${item.type || 'movie'}:${item.id}`;
}

function rememberItem(m) {
  if (!m || !m.id) return;
  const k = itemKey(m);
  const hadKey = k in S.metaMap;
  const prevItem = S.metaMap[k] || {};
  // A thin catalog card re-render must not erase rich detail
  // metadata already remembered (genres/rating/desc/CS3 ids):
  // every field falls back to the previous copy.
  S.metaMap[k] = {
    id: m.id,
    type: m.type || prevItem.type || 'movie',
    name: (m.name && m.name !== m.id) ? m.name : (prevItem.name || m.name || m.id),
    poster: m.poster || prevItem.poster || '',
    background: m.background || prevItem.background || '',
    logo: m.logo || prevItem.logo || '',
    releaseInfo: m.releaseInfo || (m.year ? String(m.year) : '') || prevItem.releaseInfo || '',
    imdbRating: m.imdbRating || prevItem.imdbRating || '',
    // Catalog addons (Cinemeta) carry imdb_id, not imdbId:
    // dropping it meant tt-keyed stream addons were never
    // queried for a title whose own id is tmdb:/other, so
    // no Stremio links came on catalog-addon titles.
    imdbId: m.imdbId || m.imdb_id ||
      (/^tt\d+$/.test(String(m.id || '')) ? String(m.id) : '') ||
      prevItem.imdbId || '',
    genres: Array.isArray(m.genres) && m.genres.length
      ? m.genres.slice(0, 4) : (prevItem.genres || []),
    description: m.description
      ? String(m.description).slice(0, 320) : (prevItem.description || ''),
    cs3Plugin: m.cs3Plugin || prevItem.cs3Plugin || '',
    cs3Provider: m.cs3Provider || prevItem.cs3Provider || '',
    cs3Url: m.cs3Url || prevItem.cs3Url || '',
  };
  // Keep cache bounded; prune check only when a new key grows it,
  // not on every card render.
  if (!hadKey) {
    const keys = Object.keys(S.metaMap);
    if (keys.length > 360) {
      for (const old of keys.slice(0, keys.length - 250)) delete S.metaMap[old];
    }
  }
}

function getItem(key) {
  const hit = S.metaMap[key] || S.saved.find((x) => itemKey(x) === key);
  const [t, ...rest] = String(key || '').split(':');
  const id = rest.join(':');
  // A CS3 title's id itself carries plugin/provider/url
  // (cs3:<plugin>:<provider>:<url>). The remembered copy
  // can be pruned (metaMap cap/quota) or lost when the home
  // WebView is destroyed during playback, and then CW
  // routed the title to Stremio addons only — CS3 links
  // never fetched (KING 2026-12-23). Rebuild the CS3
  // identity from the id so the route survives any cache.
  let cs3 = null;
  if (id.startsWith('cs3:')) {
    const parts = id.split(':');
    if (parts.length >= 4 && parts[1]) {
      const dec = (s) => { try { return decodeURIComponent(s); } catch (_) { return s; } };
      cs3 = {
        cs3Plugin: parts[1],
        cs3Provider: dec(parts[2] || ''),
        cs3Url: dec(parts.slice(3).join(':')),
      };
    }
  }
  if (hit) {
    if (cs3 && !hit.cs3Plugin) Object.assign(hit, cs3);
    return hit;
  }
  if (!rest.length) return null;
  return { id, type: t || 'movie', name: id, ...(cs3 || {}) };
}

function isSaved(key) {
  return S.saved.some((x) => itemKey(x) === key);
}

function isLiked(key) {
  return Array.isArray(S.liked) && S.liked.includes(key);
}

function isWatched(key) {
  return S.watched.includes(key);
}

function progressForKey(playKey) {
  const p = progressMap[playKey];
  return (p && typeof p.p === 'number' && p.p > 0.01 && p.p < 0.96) ? p : null;
}

// Zero-battery-drain IMDb / Metahub image fallback (event-driven only on error, capped retries, dead-URL cache).
const deadImgUrls = new Set();

function extractImdbId(raw) {
  const m = String(raw || '').match(/\b(tt\d{5,10})\b/i);
  return m ? m[1].toLowerCase() : '';
}

function metahubCandidates(imdbId, kind) {
  if (!imdbId) return [];
  if (kind === 'poster') {
    return [
      `https://images.metahub.space/poster/medium/${imdbId}/img`,
      `https://live.metahub.space/poster/medium/${imdbId}/img`,
    ];
  }
  if (kind === 'bg') {
    return [
      `https://images.metahub.space/background/medium/${imdbId}/img`,
      `https://images.metahub.space/poster/medium/${imdbId}/img`,
    ];
  }
  return [];
}

function normalizeImgUrl(u) {
  const t = String(u || '').trim();
  if (!t) return '';
  // Protocol-relative art (common from CS3 plugin sites)
  // would resolve against the file:// WebView origin and
  // stay blank; bare relative art has no base at all, so it
  // is dropped and the fallback art wins instead.
  if (t.startsWith('//')) return 'https:' + t;
  if (/^(https?:|data:image\/)/i.test(t)) return t;
  return '';
}

function resolveInitialImg(primary, fallback, idSource, kind) {
  const imdb = extractImdbId(idSource);
  const picks = [...new Set(
    [primary, fallback].flat()
      .concat(metahubCandidates(imdb, kind))
      .map(normalizeImgUrl).filter(Boolean))];
  const live = picks.filter((u) => !deadImgUrls.has(u));
  // fallbacks ride on the img element: when the first URL
  // dies at runtime the error handler walks this chain
  // (background -> poster -> Metahub) instead of jumping
  // straight to Metahub or blanking the thumbnail, which
  // is what left CS3/no-IMDb thumbs empty.
  return { src: live[0] || '', imdb, fallbacks: live.slice(1) };
}

function imgFbAttr(fallbacks) {
  return fallbacks?.length
    ? ` data-img-fb="${html(JSON.stringify(fallbacks))}"` : '';
}

// Swap an img to new art with a clean retry/fallback state:
// a stale imgDead/retry from the old URL must not hide or
// kill the new one.
function setImgSrc(img, src, fallbacks, imdb) {
  if (!img || !src) return;
  img.dataset.imgKind = img.dataset.imgKind || 'bg';
  if (imdb) img.dataset.imdb = imdb;
  if (fallbacks?.length) img.dataset.imgFb = JSON.stringify(fallbacks);
  else img.removeAttribute('data-img-fb');
  img.removeAttribute('data-img-retry');
  img.removeAttribute('data-img-retry-src');
  img.classList.remove('imgDead');
  // Probe first when art is already showing: swapping src
  // directly blanks the frame until the new art downloads,
  // which flickered on details when metadata landed. Once
  // the new art is decoded, keep the old art over it and
  // fade that copy out, so the hero crossfades gently
  // instead of hard-cutting from one backdrop to another.
  const cur = img.getAttribute('src') || '';
  if (cur && cur !== src) {
    img.dataset.pendingSrc = src;
    const probe = new Image();
    const swap = () => {
      if (img.dataset.pendingSrc !== src) return;
      delete img.dataset.pendingSrc;
      if (!img.isConnected) return;
      const oldSrc = img.getAttribute('src') || '';
      const canFade = oldSrc && oldSrc !== src &&
        img.classList.contains('imgLoaded') &&
        img.closest('.artTop') &&
        !document.body.classList.contains('reduce-motion');
      let fadeOut = null;
      if (canFade) {
        fadeOut = document.createElement('img');
        fadeOut.className = 'dtArtFadeOut';
        fadeOut.alt = '';
        fadeOut.setAttribute('aria-hidden', 'true');
        fadeOut.src = oldSrc;
        img.after(fadeOut);
      }
      img.src = src;
      if (fadeOut) {
        requestAnimationFrame(() => requestAnimationFrame(() => {
          fadeOut.classList.add('fading');
        }));
        setTimeout(() => fadeOut.remove(), 620);
      }
    };
    probe.onload = () => {
      if (probe.decode) probe.decode().then(swap).catch(swap);
      else swap();
    };
    probe.onerror = () => {
      if (img.dataset.pendingSrc !== src) return;
      delete img.dataset.pendingSrc;
      // New art is dead: hand it to the normal fallback chain.
      if (img.isConnected) img.src = src;
    };
    probe.src = src;
    return;
  }
  img.src = src;
}

// Details title/logo change: probe and decode the logo
// first, then fade the old title/logo out over the new
// one. Replacing innerHTML alone made the old title vanish
// in one frame while the logo faded in from near-invisible,
// which read as a flash on the details hero.
function swapDetailTitle(layer, logoUrl, title) {
  const tw = $('.dtTitleWrap', layer);
  if (!tw || !layer.isConnected) return;
  // Bump first: asking for the title already showing must
  // also cancel an older logo probe still in flight.
  const token = (tw._dtTitleToken || 0) + 1;
  tw._dtTitleToken = token;
  const curLogo = $('.dtLogo', tw);
  if (logoUrl && curLogo && curLogo.getAttribute('src') === logoUrl) return;
  if (!logoUrl) {
    const curTitle = $('.dtTitle', tw);
    if (curTitle && curTitle.textContent === title) return;
  }
  const apply = () => {
    if (!layer.isConnected || !tw.isConnected ||
        tw._dtTitleToken !== token) return;
    const old = tw.firstElementChild
      ? tw.firstElementChild.cloneNode(true) : null;
    tw.innerHTML = logoUrl
      ? `<img class="dtLogo swapLogo" alt="${html(title)}" data-title="${html(title)}" fetchpriority="high" decoding="async" data-img-kind="logo" src="${html(logoUrl)}">`
      : `<h1 class="dtTitle swapTitle">${html(title)}</h1>`;
    if (!old || document.body.classList.contains('reduce-motion')) return;
    old.classList.add('dtTitleFadeOut');
    old.removeAttribute('id');
    if (old.tagName === 'IMG') {
      old.removeAttribute('data-img-kind');
      old.removeAttribute('data-title');
      old.setAttribute('aria-hidden', 'true');
    }
    tw.appendChild(old);
    requestAnimationFrame(() => requestAnimationFrame(() => {
      old.classList.add('fading');
    }));
    setTimeout(() => old.remove(), 560);
  };
  if (!logoUrl) { apply(); return; }
  const probe = new Image();
  probe.fetchPriority = 'high';
  probe.onload = () => {
    if (probe.decode) probe.decode().then(apply).catch(apply);
    else apply();
  };
  probe.src = logoUrl;
}

// Details meta/description/credits that land after first
// paint fade out, swap, then fade back in instead of
// popping over the hero in one frame. Empty-to-content
// swaps fade in the same way, so late rating/credits do
// not pop just because the slot started empty.
function fadeSwapDetailContent(el, content, asHtml = false) {
  if (!el) return;
  const next = String(content ?? '');
  const cur = asHtml ? el.innerHTML : el.textContent;
  if (el._dtFadePending === next) return;
  if (cur === next) {
    // Back to what is already showing: cancel the pending
    // swap instead of letting it land over this content.
    el._dtFadeToken = (el._dtFadeToken || 0) + 1;
    delete el._dtFadePending;
    el.classList.remove('dtContentFading');
    return;
  }
  const token = (el._dtFadeToken || 0) + 1;
  el._dtFadeToken = token;
  el._dtFadePending = next;
  const apply = () => {
    if (el._dtFadeToken !== token) return;
    delete el._dtFadePending;
    if (asHtml) el.innerHTML = next;
    else el.textContent = next;
    el.classList.remove('dtContentFading');
  };
  if (!el.isConnected ||
      document.body.classList.contains('reduce-motion')) {
    apply();
    return;
  }
  el.classList.add('dtContentFading');
  setTimeout(apply, 150);
}

function rememberDeadImg(url) {
  if (!url) return;
  if (deadImgUrls.size > 400) {
    const first = deadImgUrls.values().next().value;
    if (first) deadImgUrls.delete(first);
  }
  deadImgUrls.add(url);
}

// Card artwork fades in on load (CSS .imgLoaded) instead of
// popping in mid-scroll (KING 2026-12-23).
document.addEventListener('load', (ev) => {
  const img = ev.target;
  if (img && img.tagName === 'IMG') img.classList.add('imgLoaded');
}, true);
// Home scroll clock (KING 2026-12-24 home lag): background
// metadata prefetch pauses while the home page or a rail is
// actually moving, so its network/parse work does not fight
// scroll frames and poster decode. Capture phase catches
// rail scrolls (they do not bubble); layers sit outside
// #main and never count. One timestamp write per event.
const _mainElForScroll = document.getElementById('main');
document.addEventListener('scroll', (ev) => {
  if (tab !== 'home') return;
  const t = ev.target;
  if (t && t.nodeType === 1 && _mainElForScroll && !_mainElForScroll.contains(t)) return;
  homeLastScrollAt = performance.now();
}, { capture: true, passive: true });

// Rebuilt rows/grids recreate every <img> at opacity 0 and
// the load event fires after paint, so cached posters dipped
// blank then faded on every re-render. Mark already-complete
// images in a mutation microtask, before the browser paints.
new MutationObserver((muts) => {
  for (const m of muts) {
    for (const node of m.addedNodes) {
      if (!node || node.nodeType !== 1) continue;
      const imgs = node.tagName === 'IMG' ? [node]
        : node.querySelectorAll ? node.querySelectorAll('img') : [];
      imgs.forEach((img) => {
        if (img.complete && img.naturalWidth > 0) img.classList.add('imgLoaded');
      });
    }
  }
}).observe(document.documentElement, { childList: true, subtree: true });

document.addEventListener('error', (ev) => {
  const img = ev.target;
  if (!img || img.tagName !== 'IMG') return;
  img.classList.remove('imgLoaded');
  const curSrc = img.getAttribute('src') || '';
  if (!curSrc || curSrc.startsWith('data:') || !/^https?:\/\//i.test(curSrc)) return;
  // Transient network failure must not poison the URL for
  // the whole session (catalog thumbnails stayed blank):
  // retry each URL once before marking it dead and walking
  // to the next fallback. One retry, not two: a truly dead
  // URL must reach its fallback fast, not sit blank ~5s.
  if (img.dataset.imgRetrySrc !== curSrc) {
    img.dataset.imgRetrySrc = curSrc;
    img.dataset.imgRetry = '0';
  }
  const retryN = Number(img.dataset.imgRetry || 0);
  if (retryN < 1) {
    img.dataset.imgRetry = String(retryN + 1);
    setTimeout(() => {
      if (img.isConnected && img.getAttribute('src') === curSrc) {
        img.removeAttribute('src');
        img.setAttribute('src', curSrc);
      }
    }, 1000);
    return;
  }
  rememberDeadImg(curSrc);

  const kind = img.dataset.imgKind || (img.classList.contains('cover') || img.classList.contains('epThumb') || img.classList.contains('cwImg') ? 'bg' : (img.classList.contains('dtLogo') || img.classList.contains('stremHeroLogo') || img.classList.contains('wideLogo') ? 'logo' : 'poster'));
  if (kind === 'logo') {
    // Dead logo must not leave a blank title: fall back to text.
    const title = img.dataset.title || img.alt || '';
    if (title && img.classList.contains('dtLogo')) {
      const h = document.createElement('h1');
      h.className = 'dtTitle';
      h.textContent = title;
      img.replaceWith(h);
    } else if (title && img.classList.contains('stremHeroLogo')) {
      const h = document.createElement('h2');
      h.className = 'stremHeroTitle';
      h.textContent = title;
      img.replaceWith(h);
    } else if (title && img.classList.contains('wideLogo')) {
      const sp = document.createElement('span');
      sp.className = 'wideTitle';
      sp.textContent = title;
      img.replaceWith(sp);
    } else {
      img.classList.add('imgDead');
    }
    return;
  }

  let imdb = extractImdbId(img.dataset.imdb);
  if (!imdb) {
    const host = img.closest('[data-imdb],[data-key],[data-ep],[data-id]');
    if (host) {
      imdb = extractImdbId(host.dataset.imdb || host.dataset.ep || host.dataset.key || host.dataset.id);
    }
  }

  const dropCard = () => {
    // Poster dead after the whole chain: title leaves the
    // row. Hero/CW/episode thumbs never drop their card —
    // a dead thumb must not delete a slide, a Continue
    // Watching entry or an episode row.
    const card = img.closest('.top10Item,button.poster,.wideCard:not(.cwCard)');
    if (card && !img.closest('.dtCover')) card.remove();
    else img.classList.add('imgDead');
  };
  let chain = [];
  try { chain = JSON.parse(img.dataset.imgFb || '[]'); } catch (_) {}
  const cands = [...new Set(
    (Array.isArray(chain) ? chain : [])
      .concat(metahubCandidates(imdb, kind))
      .map(normalizeImgUrl)
      .filter((u) => u && u !== curSrc && !deadImgUrls.has(u)))];
  if (!cands.length) { dropCard(); return; }
  img.dataset.imgFb = JSON.stringify(cands.slice(1));
  img.removeAttribute('data-img-retry');
  img.removeAttribute('data-img-retry-src');
  img.classList.remove('imgDead');
  img.setAttribute('src', cands[0]);
}, true);

function thumbPosterUrl(url) {
  const s = String(url || '');
  if (!s.includes('image.tmdb.org/t/p/')) return s;
  return s.replace(/image\.tmdb\.org\/t\/p\/(?:w\d+|original)\//, 'image.tmdb.org/t/p/w342/');
}
function posterCard(m, rank = 0, eager = false) {
  rememberItem(m);
  const k = itemKey(m);
  const { src: imgSrc, imdb, fallbacks } = resolveInitialImg(thumbPosterUrl(m.poster), m.background, `${m.id || ''} ${m.imdb_id || ''}`, 'poster');
  const imgHtml = imgSrc
    ? `<img alt="${html(m.name)}" ${eager ? 'loading="eager"' : 'loading="lazy"'} fetchpriority="low" decoding="async" data-img-kind="poster" ${imdb ? `data-imdb="${html(imdb)}"` : ''}${imgFbAttr(fallbacks)} src="${html(imgSrc)}">`
    : `<div style="aspect-ratio:2/3;background:#19191f;width:100%"></div>`;
  const capHtml = `<span class="stremCardTitle">${html(m.name)}</span>`;
  if (rank > 0) {
    return `<div class="top10Item">${btn('detail', m.name, `<span class="top10Num">${rank}</span><div class="poster">${imgHtml}</div>`, 'top10Btn', k)}</div>`;
  }
  return btn('detail', m.name, `${imgHtml}${capHtml}`, 'poster', k);
}

function wideCard(m, eager = false) {
  rememberItem(m);
  const k = itemKey(m);
  const { src: imgSrc, imdb, fallbacks } = resolveInitialImg(m.background, m.poster, `${m.id || ''} ${m.imdb_id || ''}`, 'bg');
  const ratingBadge = m.imdbRating ? `<span class="wideMeta">★ ${html(m.imdbRating)}</span>` : '';
  const titleEl = m.logo
    ? `<img class="wideLogo" alt="${html(m.name)}" data-title="${html(m.name)}" loading="lazy" fetchpriority="low" decoding="async" data-img-kind="logo" src="${html(m.logo)}">`
    : `<span class="wideTitle">${html(m.name)}</span>`;
  return btn(
    'detail',
    m.name,
    `${imgSrc ? `<img alt="${html(m.name)}" ${eager ? 'loading="eager"' : 'loading="lazy"'} fetchpriority="low" decoding="async" data-img-kind="bg" ${imdb ? `data-imdb="${html(imdb)}"` : ''}${imgFbAttr(fallbacks)} src="${html(imgSrc)}">` : ''}<span class="wideShade"></span>${ratingBadge}${titleEl}`,
    'wideCard',
    k,
  );
}

// ---------------------------------------------------------------------------
// Bottom Dock
// ---------------------------------------------------------------------------
function renderDock() {
  const dock = $('#dock');
  if (dock && dock.dataset.tab === tab && dock.children.length) return;
  if (dock) dock.dataset.tab = tab;
  const items = [
    { id: 'home', label: 'Home', ico: 'home' },
    { id: 'hot', label: 'New & Hot', ico: 'hot' },
    { id: 'search', label: 'Search', ico: 'search' },
    { id: 'mine', label: 'My List', ico: 'list' },
    { id: 'settings', label: 'Settings', ico: 'settings' },
  ];
  $('#dock').innerHTML = items
    .map((it) => {
      const on = tab === it.id;
      return btn(
        'tab',
        it.label,
        icon(it.ico, 24, on) + it.label,
        on ? 'on' : '',
        it.id,
        on ? 'aria-current="page"' : '',
      );
    })
    .join('');
}

// ---------------------------------------------------------------------------
// Home Screen — 100% Live from Stremio Catalog Addons
// ---------------------------------------------------------------------------
function catalogKey(addon, cat) {
  // Each catalog (addon + type + id) only once. Old saved
  // addons without an id use the URL as identity, so other
  // addons' catalogs never collide with each other.
  return `${addon.id || canonicalAddonKey(addon.url || addon.baseUrl)}|${cat.type}|${cat.id}`;
}

function getAllCatalogEntries() {
  const raw = [];
  const seen = new Set();
  for (const addon of S.addons) {
    if (addon.enabled === false) continue;
    const cats = Array.isArray(addon.catalogs) ? addon.catalogs : [];
    for (const c of cats) {
      if (!c || !c.id || !c.type) continue;
      if (Stremio.isExtraRequired(c, 'search')) continue;
      if (Stremio.isExtraRequired(c, 'genre')) continue;
      const key = catalogKey(addon, c);
      if (seen.has(key)) continue;
      seen.add(key);
      raw.push({ addon, cat: c, key });
    }
  }
  // CS3 catalogs also in Catalog Manager (KING 2026-12-22):
  // on/off, order, layout — same rules as addons.
  const cs3Plugins = Array.isArray(S.cs3?.plugins) ? S.cs3.plugins : [];
  const cs3Catalogs = Array.isArray(S.cs3?.catalogs) ? S.cs3.catalogs : [];
  for (const c of cs3Catalogs) {
    const plugin = cs3Plugins.find((x) => Cs3.normId(x.id) === Cs3.normId(c.pluginId));
    if (!plugin?.installed || !Cs3.isPluginEnabled(plugin)) continue;
    if (!Cs3.providerOn(plugin, c.provider)) continue;
    if (seen.has(c.key)) continue;
    seen.add(c.key);
    raw.push({
      addon: { name: c.provider || plugin.name },
      cat: { type: c.type || 'movie', id: c.key, name: c.title },
      key: c.key,
      cs3: true,
    });
  }
  const order = Array.isArray(S.catalogPrefs?.order) ? S.catalogPrefs.order : [];
  const orderIdx = new Map(order.map((k, i) => [k, i]));
  // KING 2026-12-23: on home, Stremio posters up, CS3 below.
  // Catalog Manager shows this same order; inside a group
  // the manager order applies.
  raw.sort((a, b) => {
    const ga = a.cs3 ? 1 : 0;
    const gb = b.cs3 ? 1 : 0;
    if (ga !== gb) return ga - gb;
    const ia = orderIdx.has(a.key) ? orderIdx.get(a.key) : 100000;
    const ib = orderIdx.has(b.key) ? orderIdx.get(b.key) : 100000;
    return ia - ib;
  });
  return raw;
}

function getCatalogEntries() {
  const hiddenSet = new Set(Array.isArray(S.catalogPrefs?.hidden) ? S.catalogPrefs.hidden : []);
  return getAllCatalogEntries().filter((e) => !hiddenSet.has(e.key) && (!mode || e.cat.type === mode || e.cat.type === 'mixed'));
}

function catalogSummaryText() {
  const all = getAllCatalogEntries();
  const hiddenSet = new Set(Array.isArray(S.catalogPrefs?.hidden) ? S.catalogPrefs.hidden : []);
  const hiddenCount = all.filter((e) => hiddenSet.has(e.key)).length;
  const vis = all.length - hiddenCount;
  if (!all.length) return 'No catalogs available';
  return hiddenCount > 0 ? `${vis} visible · ${hiddenCount} hidden · ${all.length} total` : `${vis} visible · ${all.length} total`;
}


// Hero uses the posters from trending sections (KING
// 2026-12-23): trending/popular/top rows first, minimum 10.
const HERO_MIN = 10;
const HERO_MAX = 12;
function pickHeroItems(rows) {
  const isTrend = (r) => /trend|popular|top|hot|featured|now/i.test(
    `${r.title || ''} ${r.catalogId || ''} ${r.addonName || ''}`);
  const trendRows = rows.filter(isTrend);
  const otherRows = rows.filter((r) => !isTrend(r));
  const seen = new Set();
  const out = [];
  const take = (m) => {
    if (!m || !(m.background || m.poster)) return;
    const k = itemKey(m);
    if (seen.has(k)) return;
    seen.add(k);
    out.push(m);
  };
  // Trending rows round-robin: top posters from every
  // trending section, so one row doesn't fill the hero.
  const pools = trendRows.map((r) => [...(r.items || [])]);
  while (out.length < HERO_MAX && pools.some((a) => a.length)) {
    for (const a of pools) {
      if (a.length) take(a.shift());
      if (out.length >= HERO_MAX) break;
    }
  }
  // If trending gives under 10, fill from the other rows.
  if (out.length < HERO_MIN) {
    for (const r of otherRows) {
      for (const m of r.items || []) {
        take(m);
        if (out.length >= HERO_MIN) break;
      }
      if (out.length >= HERO_MIN) break;
    }
  }
  return out;
}
// Hero identity is everything the slide paints, not just
// the title id: same titles with new art/logo/rating or a
// changed My List state must adapt live on refresh, with
// no app restart (KING 2026-12-23).
function heroSig(items = heroItems) {
  return items.slice(0, HERO_MAX).map((m) => [
    itemKey(m), m.name || '', m.background || '', m.poster || '',
    m.logo || '', m.imdbRating || '', m.releaseInfo || '',
    (m.genres || []).join(','), isSaved(itemKey(m)) ? 1 : 0,
  ].join(':')).join('|');
}
function setHeroFromRows(rows) {
  const next = pickHeroItems(rows);
  const sig = heroSig(next);
  const curSig = heroSig(heroItems);
  if (sig === curSig) return; // same hero: no re-render jump
  const curKey = heroItems[heroIdx] ? itemKey(heroItems[heroIdx]) : '';
  heroItems = next;
  const keep = next.findIndex((m) => itemKey(m) === curKey);
  heroIdx = keep >= 0 ? keep : Math.min(heroIdx, Math.max(0, next.length - 1));
}

// Hero title logo (KING 2026-12-23): catalog items carry no
// logo, only full metadata does, and the home prefetch threw
// its result away — so hero slides always showed plain text.
// Enrich in place: cached meta first (restart, no network),
// then fetchMeta with the prefetch's own opts so inflight and
// cache are shared. DOM swap only, carousel never rebuilds.
const heroLogoTried = new Set();
function enrichHeroLogos() {
  if (!heroItems.length || tab !== 'home') return;
  const addons = S.addons.filter((a) => a.enabled !== false);
  for (const m of heroItems) {
    if (m.logo) continue;
    const k = itemKey(m);
    const pfYear = Number(m.year) || Number(String(m.releaseInfo || '').slice(0, 4)) || Stremio.yearHint(m.name);
    const apply = (meta) => {
      if (!meta?.logo || m.logo === meta.logo) return;
      document.querySelectorAll(`.banner[data-id="${CSS.escape(k)}"] .stremHeroTitle`).forEach((t) => {
        const probe = new Image();
        probe.onload = () => {
          // Only a logo that actually loads sticks; a dead URL
          // must not block the keep-fetching retry (KING
          // 2026-12-23).
          m.logo = meta.logo;
          if (!m.background && meta.background) m.background = meta.background;
          rememberItem(m);
          if (!t.isConnected) return;
          const img = document.createElement('img');
          img.className = 'stremHeroLogo swapLogo';
          img.alt = m.name || '';
          img.decoding = 'async';
          img.dataset.imgKind = 'logo';
          img.src = meta.logo;
          t.replaceWith(img);
        };
        probe.src = meta.logo;
      });
      // No banner painted yet (tab switch): still probe so
      // the logo is remembered for the next hero render.
      if (!document.querySelector(`.banner[data-id="${CSS.escape(k)}"] .stremHeroTitle`)) {
        const probe = new Image();
        probe.onload = () => {
          m.logo = meta.logo;
          if (!m.background && meta.background) m.background = meta.background;
          rememberItem(m);
        };
        probe.src = meta.logo;
      }
    };
    // onPartial subscribes this hero slide to the logo
    // keep-fetching retry: it swaps in whenever a logo
    // finally lands, no home refresh needed.
    const opts = m.cs3Plugin
      ? { strict: true, year: pfYear, onPartial: apply }
      : { onPartial: apply };
    try {
      const cm = Stremio.cachedMeta(m.type || 'movie', m.id, m.name, opts);
      if (cm?.logo) apply(cm);
    } catch (_) {}
    if (heroLogoTried.has(k)) continue;
    heroLogoTried.add(k);
    Stremio.fetchMeta(addons, m.type || 'movie', m.id, m.name, opts)
      .then((meta) => {
        apply(meta);
        // Miss/dead logo: central retry keeps fetching and
        // calls apply again; tried only guards duplicate
        // fetchMeta calls from repeated home renders.
        if (!meta?.logo) heroLogoTried.delete(k);
      }).catch(() => { heroLogoTried.delete(k); });
  }
}

const customPosterTried = new Set();
let customPosterRunning = 0;
const customPosterQueue = [];
function enrichCustomPosters() {
  if (tab !== 'home' || playerOpen) return;
  const addons = S.addons.filter((a) => a.enabled !== false);
  if (!Stremio.hasCustomMetaAddon(addons)) return;
  document.querySelectorAll('#main [data-do="detail"][data-id]').forEach((btnEl) => {
    const k = btnEl.dataset.id || '';
    if (!k || customPosterTried.has(k)) return;
    const item = getItem(k);
    if (!item) return;
    const type = item.type === 'series' ? 'series' : 'movie';
    const imdb = extractImdbId(`${item.id || ''} ${item.imdb_id || ''} ${item.imdbId || ''}`);
    const tmdb = /^tmdb:\d+$/i.test(String(item.id || '')) ? String(item.id) : '';
    const ids = [imdb, tmdb, (!item.cs3Plugin ? String(item.id || '') : '')].filter(Boolean);
    if (!ids.length) return;
    customPosterTried.add(k);
    if (customPosterTried.size > 400) customPosterTried.delete(customPosterTried.values().next().value);
    customPosterQueue.push({ k, item, type, ids });
  });
  const pump = () => {
    while (customPosterRunning < 4 && customPosterQueue.length) {
      if (playerOpen || tab !== 'home') {
        for (const rem of customPosterQueue) customPosterTried.delete(rem.k);
        customPosterQueue.length = 0;
        return;
      }
      const job = customPosterQueue.shift();
      customPosterRunning++;
      Stremio.fetchCustomPoster(addons, job.type, job.ids)
        .then((posterUrl) => {
          if (!posterUrl || job.item.poster === posterUrl) return;
          const probe = new Image();
          probe.onload = () => {
            job.item.poster = posterUrl;
            rememberItem(job.item);
            document.querySelectorAll(`#main [data-do="detail"][data-id="${CSS.escape(job.k)}"] img[data-img-kind="poster"]`).forEach((img) => {
              if (img.getAttribute('src') !== posterUrl) {
                img.setAttribute('src', posterUrl);
              }
            });
          };
          probe.src = posterUrl;
        })
        .catch(() => {})
        .finally(() => {
          customPosterRunning--;
          pump();
        });
    }
  };
  pump();
}

function renderHeroHtml() {
  if (!heroItems.length) return '';
  const slides = heroItems.slice(0, HERO_MAX);
  const slidesHtml = slides.map((m, i) => {
    rememberItem(m);
    const k = itemKey(m);
    const { src: cover, imdb, fallbacks } = resolveInitialImg(m.background, m.poster, `${m.id || ''} ${m.imdb_id || ''}`, 'bg');
    const tags = Array.isArray(m.genres) && m.genres.length
      ? m.genres.slice(0, 3)
      : [m.type === 'series' ? 'Series' : 'Movie', m.releaseInfo || ''].filter(Boolean);
    // Only current slide and its neighbours load eagerly;
    // the rest stay lazy so 12 full covers do not decode at
    // once on home paint (memory peak).
    const curSlide = ((heroIdx % slides.length) + slides.length) % slides.length;
    const dist = Math.min(Math.abs(i - curSlide), slides.length - Math.abs(i - curSlide));
    const coverLoad = dist === 0 ? 'fetchpriority="high"'
      : dist === 1 ? 'loading="eager" fetchpriority="low"' : 'loading="lazy" fetchpriority="low"';
    const titleEl = m.logo
      ? `<img class="stremHeroLogo" alt="${html(m.name)}" data-title="${html(m.name)}" decoding="async" data-img-kind="logo" src="${html(m.logo)}" ${dist > 1 ? 'loading="lazy"' : ''}>`
      : `<h2 class="stremHeroTitle">${html(m.name)}</h2>`;
    const saved = isSaved(k);
    return `<article class="banner" data-id="${html(k)}">
      ${cover ? `<img class="cover" alt="" decoding="async" data-img-kind="bg" ${imdb ? `data-imdb="${html(imdb)}"` : ''}${imgFbAttr(fallbacks)} src="${html(cover)}" ${coverLoad}>` : ''}
      <div class="shade"></div>
      ${btn('detail', m.name, '', 'heroOpen', k)}
      <div class="heroInfo">
        ${titleEl}
        <div class="tags">${tags.map(html).join('<i></i>')}</div>
        <div class="actions">
          ${btn('playTitle', 'Play', icon('play', 21, true) + '<span>Play</span>', 'cta primary', k)}
          ${btn('toggleSave', saved ? 'Remove from My List' : 'Add to My List', icon(saved ? 'tick' : 'plus', 21) + '<span>My List</span>', 'cta', k)}
        </div>
      </div>
    </article>`;
  }).join('');

  // Seamless loop: copy of first slide at the end, so no
  // reverse-scroll glitch last-to-first (KING 2026-12-23).
  const loopHtml = slides.length > 1 ? slidesHtml + slidesHtml.split('</article>')[0] + '</article>' : slidesHtml;
  const cur = heroIdx % slides.length;
  const dots = slides.length > 1
    ? `<div class="heroDotsFixed">${slides.map((_, i) => `<button type="button" data-hero-dot="${i}" class="${i === cur ? 'on' : ''}" aria-label="Slide ${i + 1}"></button>`).join('')}</div>`
    : '';

  const intro = !heroIntroShown;
  heroIntroShown = true;
  return `<div class="heroWrap${intro ? ' heroIntro' : ''}"><div class="heroTrack" id="heroTrack">${loopHtml}</div>${dots}</div>`;
}

function wireHeroCarousel() {
  clearInterval(heroTimer);
  const track = $('#heroTrack');
  if (!track) return;
  // Last child is a copy of the first slide (seamless loop).
  const slidesCount = Math.max(0, track.children.length - 1);
  if (slidesCount <= 1) return;
  // Same hero node transplanted across home re-renders: do not
  // stack listeners or re-decode every cover again (home lag).
  if (track.dataset.wired) { track._resetAuto?.(); return; }
  track.dataset.wired = '1';

  // Preload+decode only current+-1 covers: decoding all 12
  // full-size covers at once was a home memory peak. The
  // neighbour set moves with the slide (promote below).
  const promoteNeighbours = (idx) => {
    const kids = track.children;
    for (let i = 0; i < kids.length; i++) {
      const pos = i % slidesCount;
      const d = Math.min(Math.abs(pos - idx), slidesCount - Math.abs(pos - idx));
      if (d > 1) continue;
      const img = kids[i].querySelector('img.cover');
      if (!img || !img.src || img.dataset.promoted) continue;
      img.dataset.promoted = '1';
      img.loading = 'eager';
      const pre = new Image();
      pre.decoding = 'async';
      pre.src = img.src;
      if (pre.decode) pre.decode().catch(() => {});
    }
  };
  promoteNeighbours(heroIdx);

  let touching = false;
  let animating = false;
  let scrollDebounce = null;
  const dots = $$('[data-hero-dot]');
  const dotsWrap = dots[0]?.parentElement || null;

  const setActiveSlide = (domIdx, noAnim = false) => {
    const kids = track.children;
    for (let i = 0; i < kids.length; i++) {
      const on = i === domIdx;
      kids[i].classList.toggle('heroActive', on);
      kids[i].classList.toggle('heroNoAnim', on && noAnim);
    }
  };

  const syncDots = (idx, promote = true, domIdx = null) => {
    const next = ((idx % slidesCount) + slidesCount) % slidesCount;
    const changed = next !== heroIdx;
    heroIdx = next;
    dots.forEach((d, i) => {
      if (i === heroIdx) {
        if (changed) { d.classList.remove('on'); void d.offsetWidth; }
        d.classList.add('on');
      } else {
        d.classList.remove('on');
      }
    });
    setActiveSlide(domIdx !== null ? domIdx : heroIdx, false);
    if (promote) promoteNeighbours(heroIdx);
  };

  // Preserve cold-start .heroIntro timing while avoiding replay on settled re-renders.
  setActiveSlide(heroIdx, !track.closest('.heroIntro'));

  const snapTo = (pos) => {
    const w = track.clientWidth;
    if (w > 0) track.scrollLeft = pos * w;
  };

  let tweenRaf = 0;
  let endTimer = 0;
  let endHandler = null;
  const clearEndWait = () => {
    clearTimeout(endTimer);
    endTimer = 0;
    if (endHandler) track.removeEventListener('scrollend', endHandler);
    endHandler = null;
  };
  const cancelTween = () => {
    if (tweenRaf) cancelAnimationFrame(tweenRaf);
    tweenRaf = 0;
    clearEndWait();
    // Stop a native smooth scroll where it is (finger grab):
    // an instant scroll to the current spot cancels it.
    if (animating) track.scrollTo({ left: track.scrollLeft, behavior: 'auto' });
    animating = false;
    // Finger grab mid-slide: snap stays off while touching,
    // or mandatory snap fights the finger and the slide
    // jumps to the nearest poster under it. Release turns
    // snap back on for the normal settle.
    if (!touching) track.classList.remove('noSnap');
  };
  track._cancelTween = cancelTween;
  const goTo = (idx, smooth = true) => {
    const w = track.clientWidth;
    if (w <= 0) return;
    // Past the last: slide to the copy of the first, then
    // snap to the real first in the same frame — identical
    // slide, no reverse-scroll glitch.
    const wrap = smooth && idx >= slidesCount;
    const target = wrap ? slidesCount
      : ((idx % slidesCount) + slidesCount) % slidesCount;
    // No neighbour decode at slide start: decoding the next
    // cover during the slide stole frames from it (jitter).
    // It runs when the slide lands, 5.5s before the next.
    syncDots(wrap ? 0 : target, false, target);
    if (!smooth) { cancelTween(); snapTo(target); promoteNeighbours(heroIdx); return; }
    cancelTween();
    const from = track.scrollLeft;
    const to = target * w;
    const dist = Math.abs(to - from);
    if (dist < 1) { if (wrap) snapTo(0); promoteNeighbours(heroIdx); return; }
    animating = true;
    track.classList.add('noSnap');
    const finish = () => {
      clearEndWait();
      tweenRaf = 0;
      if (wrap) {
        snapTo(0);
        setActiveSlide(0, true);
      } else if (Math.abs(track.scrollLeft - to) > 1) {
        snapTo(target);
      }
      animating = false;
      track.classList.remove('noSnap');
      promoteNeighbours(heroIdx);
    };
    // Native smooth scroll runs on the compositor, so main
    // -thread catalog/decode work cannot drop its frames —
    // the rAF scrollLeft tween jittered whenever JS was busy.
    // Snap stays off until scrollend (the old glitch was a
    // fixed timer re-enabling snap mid-animation); the
    // timeout only covers WebViews without scrollend.
    if ('scrollBehavior' in document.documentElement.style) {
      endHandler = finish;
      track.addEventListener('scrollend', endHandler, { once: true });
      endTimer = setTimeout(finish, Math.min(1000, 450 + dist / Math.max(1, w) * 250));
      track.scrollTo({ left: to, behavior: 'smooth' });
      return;
    }
    const dur = Math.min(380, 240 + dist / Math.max(1, w) * 120);
    const t0 = performance.now();
    const step = (now) => {
      const p = Math.min(1, (now - t0) / dur);
      const e = 1 - Math.pow(1 - p, 3);
      track.scrollLeft = from + (to - from) * e;
      if (p < 1) { tweenRaf = requestAnimationFrame(step); return; }
      finish();
    };
    tweenRaf = requestAnimationFrame(step);
  };

  const setDotsPaused = (paused) => {
    if (dotsWrap) dotsWrap.classList.toggle('paused', !!paused);
  };
  const resetAuto = () => {
    clearInterval(heroTimer);
    setDotsPaused(touching || document.hidden || tab !== 'home' || !!topLayer());
    heroTimer = setInterval(() => {
      const blocked = tab !== 'home' || !!topLayer() || touching || animating || !track.isConnected || document.hidden;
      if (blocked) { setDotsPaused(true); return; }
      // Hero scrolled off screen: do not slide unseen and
      // jump back into view mid-animation.
      const r = track.getBoundingClientRect();
      if (r.bottom < 0 || r.top > window.innerHeight) { setDotsPaused(true); return; }
      setDotsPaused(false);
      goTo(heroIdx + 1, true);
    }, 5500);
  };

  // Restore position on re-render, sync before paint.
  if (heroIdx > 0 && heroIdx < slidesCount) snapTo(heroIdx);

  track.addEventListener('touchstart', () => { touching = true; setDotsPaused(true); clearInterval(heroTimer); cancelTween(); }, { passive: true });
  const releaseTouch = () => {
    touching = false;
    track.classList.remove('noSnap');
    resetAuto();
  };
  track.addEventListener('touchend', releaseTouch, { passive: true });
  track.addEventListener('touchcancel', releaseTouch, { passive: true });
  track.addEventListener('pointerdown', () => { touching = true; setDotsPaused(true); clearInterval(heroTimer); cancelTween(); }, { passive: true });
  track.addEventListener('pointerup', releaseTouch, { passive: true });

  track.addEventListener('scroll', () => {
    if (animating) return;
    clearTimeout(scrollDebounce);
    scrollDebounce = setTimeout(() => {
      const w = track.clientWidth;
      if (w > 0) {
        const idx = Math.round(track.scrollLeft / w);
        // If a swipe lands on the copy slide, snap to the real
        // first slide, first dot.
        if (idx >= slidesCount) { snapTo(0); syncDots(0); }
        else if (idx !== heroIdx) syncDots(idx);
      }
    }, 80);
  }, { passive: true });

  dots.forEach((d) => {
    d.addEventListener('click', () => {
      goTo(Number(d.dataset.heroDot), true);
      resetAuto();
    });
  });

  track._resetAuto = resetAuto;
  resetAuto();
}

function startHeroRotation() {
  wireHeroCarousel();
}

function cwLeftLabel(v) {
  const d = Number(v?.d) || 0;
  const t = Number(v?.t) || 0;
  if (d <= 0) return t >= 3 ? `${Math.floor(t / 60)}m watched` : 'Resume';
  const left = Math.max(0, Math.round(d - t));
  if (!left) return '';
  if (left >= 3600) return `${Math.floor(left / 3600)}h ${Math.round((left % 3600) / 60)}m left`;
  if (left >= 60) return `${Math.round(left / 60)}m left`;
  return `${left}s left`;
}

function cwEntry(pk) {
  const v = progressMap[pk] || {};
  const baseKey = pk.includes('|') ? pk.split('|')[0] : pk;
  const item = getItem(baseKey);
  const rawName = (item && item.name && item.name !== item.id) ? item.name : '';
  const { src: img, imdb, fallbacks } = resolveInitialImg(v.poster, [item?.background, item?.poster], baseKey, 'bg');
  return {
    pk,
    v,
    baseKey,
    item,
    imdb,
    title: v.title || rawName || 'Resume',
    img,
    fallbacks,
    left: cwLeftLabel(v),
    pct: Math.round((Number(v.p) || 0) * 100),
  };
}

const cwPrefetched = new Set();
// Descriptor first, HTML only when the row actually
// changed: the in-place sync used to build every row's
// full card HTML on every publish just to compare sigs,
// which taxed the main thread while catalogs streamed.
// The sig carries everything the card paints (progress,
// time left, title, art), so a resume-point change adapts
// live instead of waiting for a restart.
function continueRowDescriptor() {
  refreshProgress();
  const entries = Object.entries(progressMap)
    .filter(([, v]) => v && (v.p > 0.001 || (Number(v.t) || 0) >= 3 || v.started) && (Number(v.p) || 0) < 0.96)
    .sort((a, b) => (b[1].at || 0) - (a[1].at || 0))
    .slice(0, 30);
  if (!entries.length) return null;
  // CW meta warm once per session, not on every home render.
  entries.forEach(([pk], i) => {
    if (cwPrefetched.has(pk)) return;
    cwPrefetched.add(pk);
    const e = cwEntry(pk);
    const metaId = e.imdb || (e.item?.cs3Plugin ? e.item.id : '');
    if (metaId) setTimeout(() => {
      Stremio.fetchMeta(S.addons.filter((a) => a.enabled !== false), pk.includes('|') ? 'series' : 'movie', metaId, e.title).catch(() => {});
    }, 1500 + i * 150);
  });
  const painted = entries.map(([pk]) => cwEntry(pk));
  const cwSig = painted.map((e) => [
    e.pk, e.pct, Math.round(Number(e.v.t) || 0),
    Math.round(Number(e.v.d) || 0), e.title, e.img || '', e.left,
  ].join(':')).join('|');
  const buildHtml = () => {
  const cards = painted.map((e) => {
    const pk = e.pk;
    return `<div class="cwItem" data-cw-pk="${html(pk)}">${btn(
      'playKey',
      e.title,
      `${e.img ? `<img class="cwImg" alt="${html(e.title)}" loading="lazy" decoding="async" data-img-kind="bg" ${e.imdb ? `data-imdb="${html(e.imdb)}"` : ''}${imgFbAttr(e.fallbacks)} src="${html(e.img)}">` : ''}<span class="wideShade"></span>${e.left ? `<span class="cwLeft">${html(e.left)}</span>` : ''}<span class="wideTitle">${html(e.title)}</span><span class="progBar"><i style="width:${e.pct}%"></i></span>`,
      'wideCard cwCard',
      pk,
    )}<button type="button" class="cwRemove" data-do="cwRemove" data-key="${html(pk)}" aria-label="Remove ${html(e.title)} from Continue Watching">${icon('close', 15)}</button></div>`;
  }).join('');
  return `<section class="row" data-row-key="__cw" data-row-sig="${html(cwSig)}"><h2 class="rowTitle">Continue Watching</h2><div class="rail land">${cards}</div></section>`;
  };
  return { key: '__cw', sig: cwSig, html: buildHtml };
}
function renderContinueRow() {
  return continueRowDescriptor()?.html() || '';
}

function playContinue(pk, manual = false) {
  refreshProgress();
  const cwBase = pk.includes('|') ? pk.split('|')[0] : pk;
  if (getItem(cwBase)?.cs3Plugin) { playContinueCs3(pk, manual); return; }
  const v = progressMap[pk] || {};
  if (pk.includes('|')) {
    const [baseKey, epId] = pk.split('|');
    const item = getItem(baseKey);
    const id = item?.id || baseKey.slice(baseKey.indexOf(':') + 1);
    const title = v.title || item?.name || epId;
    if (manual) openStreamPicker('series', epId, title, pk, id);
    else autoPlay('series', epId, title, pk, id);
  } else {
    const item = getItem(pk);
    const colon = pk.indexOf(':');
    const type = item?.type || (colon > 0 ? pk.slice(0, colon) : 'movie');
    const id = item?.id || (colon > 0 ? pk.slice(colon + 1) : pk);
    if (!id) return;
    const title = v.title || item?.name || id;
    if (manual) openStreamPicker(type, id, title, pk, id);
    else autoPlay(type, id, title, pk, id);
  }
}

function clearContinue(pk) {
  try { native?.clearProgress?.(pk); } catch (_) {}
  delete progressMap[pk];
}

function rerenderContinue() {
  if (tab === 'mine') renderLibrary();
  else if (tab === 'home') renderHomeShell(false);
}

// CW delete (KING 2026-12-23): only that card leaves,
// smoothly — the whole home page must not refresh.
function removeContinueCard(pk) {
  const card = document.querySelector(`.cwItem[data-cw-pk="${CSS.escape(pk)}"]`);
  if (!card) { rerenderContinue(); return; }
  const section = card.closest('section.row');
  const rail = card.parentElement;
  const w = card.getBoundingClientRect().width;
  card.style.flex = '0 0 auto';
  card.style.width = w + 'px';
  card.style.overflow = 'hidden';
  card.style.transition = 'width .32s ease, opacity .25s ease, margin .32s ease';
  requestAnimationFrame(() => {
    card.style.width = '0px';
    card.style.opacity = '0';
    card.style.marginRight = '-10px';
  });
  setTimeout(() => {
    card.remove();
    // Last card gone: the row itself folds away, still
    // without touching the rest of the page.
    if (section && rail && !rail.querySelector('.cwItem')) {
      const h = section.getBoundingClientRect().height;
      section.style.height = h + 'px';
      section.style.overflow = 'hidden';
      section.style.transition = 'height .3s ease, opacity .25s ease, margin .3s ease';
      requestAnimationFrame(() => {
        section.style.height = '0px';
        section.style.opacity = '0';
        section.style.margin = '0';
      });
      setTimeout(() => section.remove(), 340);
    }
  }, 340);
}

// Long-press menu, same layout as the reference screenshot.
function openContinueMenu(pk) {
  refreshProgress();
  if (!progressMap[pk]) return;
  const e = cwEntry(pk);
  const typeLabel = (e.item?.type || e.baseKey.split(':')[0]) === 'series' ? 'Series' : 'Movie';
  const row = (act, label, ico, cls = '') =>
    `<button type="button" class="cwMenuRow ${cls}" data-do="${act}" data-key="${html(pk)}"><span>${label}</span>${icon(ico, 22)}</button>`;
  const layer = document.createElement('div');
  layer.className = 'layer cwMenuLayer';
  layer.innerHTML = `
    ${e.img ? `<img class="cwMenuBg" alt="" data-img-kind="bg" ${e.imdb ? `data-imdb="${html(e.imdb)}"` : ''}${imgFbAttr(e.fallbacks)} src="${html(e.img)}">` : ''}
    <div class="cwMenuShade"></div>
    <div class="cwMenu" role="dialog" aria-label="${html(e.title)}">
      <div class="cwMenuCard">
        ${e.img ? `<img class="cwImg" alt="${html(e.title)}" data-img-kind="bg" ${e.imdb ? `data-imdb="${html(e.imdb)}"` : ''}${imgFbAttr(e.fallbacks)} src="${html(e.img)}">` : ''}
        <span class="wideShade"></span>
        ${e.left ? `<span class="cwLeft cwLeftRight">${html(e.left)}</span>` : ''}
        <span class="wideTitle">${html(e.title)}</span>
        <span class="progBar"><i style="width:${e.pct}%"></i></span>
      </div>
      <h2 class="cwMenuTitle">${html(e.title)}</h2>
      <p class="cwMenuType">${typeLabel}</p>
      <div class="cwMenuList">
        ${row('cwDetails', 'Go to details', 'info')}
        ${row('cwPlay', 'Play manually', 'play')}
        ${row('cwRestart', 'Start from beginning', 'refresh')}
        ${row('cwWatched', 'Mark as watched', 'tick')}
        ${row('cwRemove', 'Remove', 'trash', 'danger')}
      </div>
    </div>`;
  layer.addEventListener('click', (ev) => {
    if (ev.target === layer || ev.target.classList.contains('cwMenuShade') || ev.target.classList.contains('cwMenuBg')) pop();
  });
  $('#layers').appendChild(layer);
}

// Tap-hold on a Continue Watching card opens the menu; a plain tap still plays.
let cwHoldTimer = null;
let cwHoldStart = null;
let cwSuppressClickUntil = 0;
// Long press fired: swallow the release click whenever it comes.
// The old fixed 700ms window expired while the finger was still
// down, so lifting it fired a plain tap (auto-play) over the
// link box and a second box stacked underneath (KING 2026-12-23).
function holdSuppressClick() { cwSuppressClickUntil = Number.MAX_SAFE_INTEGER; }
function endHoldSuppress() {
  if (cwSuppressClickUntil > Date.now() + 1000) {
    setTimeout(() => { cwSuppressClickUntil = 0; }, 150);
  }
}
document.addEventListener('pointerdown', (e) => {
  const card = e.target.closest?.('.cwCard');
  if (!card) return;
  cwHoldStart = { x: e.clientX, y: e.clientY };
  clearTimeout(cwHoldTimer);
  cwHoldTimer = setTimeout(() => {
    holdSuppressClick();
    openContinueMenu(card.dataset.key || '');
  }, 480);
});
document.addEventListener('pointermove', (e) => {
  if (!cwHoldStart) return;
  if (Math.hypot(e.clientX - cwHoldStart.x, e.clientY - cwHoldStart.y) > 10) {
    clearTimeout(cwHoldTimer);
    cwHoldStart = null;
  }
});
['pointerup', 'pointercancel'].forEach((ev) =>
  document.addEventListener(ev, () => {
    clearTimeout(cwHoldTimer);
    cwHoldStart = null;
    endHoldSuppress();
  }),
);
document.addEventListener('contextmenu', (e) => {
  if (e.target.closest?.('.cwCard, [data-do="playTitle"], [data-do="playEp"]')) e.preventDefault();
});

// Tap-hold on a Play button / episode row opens the link box; a plain tap
// auto-plays the fastest least-buffering link.
let playHoldTimer = null;
let playHoldStart = null;
document.addEventListener('pointerdown', (e) => {
  const btnEl = e.target.closest?.('[data-do="playTitle"], [data-do="playEp"]');
  if (!btnEl) return;
  playHoldStart = { x: e.clientX, y: e.clientY };
  clearTimeout(playHoldTimer);
  playHoldTimer = setTimeout(() => {
    holdSuppressClick();
    if (btnEl.dataset.do === 'playTitle') {
      playTitleAction(btnEl.dataset.key || '', true);
    } else if (getItem((btnEl.dataset.key || '').split('|')[0])?.cs3Plugin) {
      playCs3EpisodeByKey(btnEl.dataset.key || '', true);
    } else {
      openStreamPicker('series', btnEl.dataset.ep || '', btnEl.dataset.title || '', btnEl.dataset.key || '', btnEl.dataset.imdb || '');
    }
  }, 480);
});
document.addEventListener('pointermove', (e) => {
  if (!playHoldStart) return;
  if (Math.hypot(e.clientX - playHoldStart.x, e.clientY - playHoldStart.y) > 10) {
    clearTimeout(playHoldTimer);
    playHoldStart = null;
  }
});
['pointerup', 'pointercancel'].forEach((ev) =>
  document.addEventListener(ev, () => {
    clearTimeout(playHoldTimer);
    playHoldStart = null;
    endHoldSuppress();
  }),
);

const DEFAULT_GENRES = [
  'Action', 'Adventure', 'Animation', 'Biography', 'Comedy', 'Crime',
  'Documentary', 'Drama', 'Family', 'Fantasy', 'History', 'Horror',
  'Mystery', 'Romance', 'Sci-Fi', 'Sport', 'Thriller', 'War', 'Western',
];

function collectAvailableGenres() {
  const found = new Map();
  const add = (g) => {
    const clean = String(g || '').trim();
    if (!clean || clean.length > 32) return;
    const key = clean.toLowerCase();
    if (!found.has(key)) found.set(key, clean);
  };
  for (const e of getCatalogEntries()) {
    for (const g of Stremio.getGenreOptions(e.cat)) add(g);
  }
  for (const r of homeRows) {
    for (const m of r.items) {
      if (Array.isArray(m.genres)) for (const g of m.genres) add(g);
    }
  }
  for (const g of DEFAULT_GENRES) add(g);
  return [...found.values()].sort((a, b) => a.localeCompare(b));
}

function openCategoriesSheet() {
  const genres = collectAvailableGenres();
  const itemsHtml = [
    `<button type="button" class="catOpt allBtn${!selectedGenre ? ' on' : ''}" data-genre-pick="">All Categories</button>`,
    ...genres.map((g) => `<button type="button" class="catOpt${selectedGenre.toLowerCase() === g.toLowerCase() ? ' on' : ''}" data-genre-pick="${html(g)}"><span>${html(g)}</span>${selectedGenre.toLowerCase() === g.toLowerCase() ? icon('tick', 16) : ''}</button>`),
  ].join('');
  const layer = openSheet('Categories', `<div class="catGrid">${itemsHtml}</div>`);
  $$('[data-genre-pick]', layer).forEach((b) => {
    b.addEventListener('click', () => {
      selectedGenre = b.dataset.genrePick || '';
      appLog('HOME', 'genre=' + (selectedGenre || 'all'));
      pop(true);
      loadHomeCatalogs(false);
    });
  });
}

// Movies / TV Shows / Categories chips row. A simple
// refresh button sits at the end of this row: tap refreshes
// the catalogs, and while they refresh the button spins —
// no loading text, and the rest of home stays exactly as
// it was, no whole-page refresh (KING 2026-12-23).
function homeChipsHtml() {
  const hasFilter = !!(mode || selectedGenre);
  const catLabel = selectedGenre || 'Categories';
  const catChip = btn(
    'categories',
    catLabel,
    `<span>${html(catLabel)}</span>${icon('down', 14)}`,
    'pill' + (selectedGenre ? ' sel' : ''),
    '',
    `aria-haspopup="dialog"`,
  );
  const modeChips = mode
    ? pill('mode', mode === 'movie' ? 'Movies' : 'TV Shows', mode, true)
    : pill('mode', 'TV Shows', 'series') + pill('mode', 'Movies', 'movie');
  const filters = (hasFilter ? tool('close', 'clearHomeFilters', 'Clear filters', '', 'pill cl', 15) : '') + modeChips + catChip;
  const refreshBtn = btn(
    'refreshHome',
    'Refresh catalogs',
    icon('refresh', 15),
    'catalogRefreshBtn' + (catalogRefreshing ? ' spinning' : ''),
    '',
    catalogRefreshing ? 'aria-busy="true"' : '',
  );
  const sig = [mode, selectedGenre, catalogRefreshing ? 1 : 0].join('|');
  return `<div class="chips" data-sig="${html(sig)}">${filters}${refreshBtn}</div>`;
}

function homeRowsHtml() {
  if (!homeRows.length) {
    // Continue Watching is local progress, not a catalog:
    // removing/disabling every catalog must not take it
    // away until a restart.
    return renderContinueRow() + `<div class="mid" style="padding:90px var(--gap) 40px;text-align:center;">
           ${icon('link', 40)}
           <h2>No catalogs loaded</h2>
           <p style="color:var(--dim);margin:-6px 0 6px;">Add or enable a Stremio catalog addon in Settings to load movies and shows.</p>
           ${btn('addons', 'Manage Addons', 'Manage Stremio Addons', 'cta primary')}
         </div>`;
  }
  return renderContinueRow() + homeRows.map(homeRowHtml).join('');
}

function homeRowLayout(r, idx) {
  // User layout override from Catalog Manager: 'auto' | 'portrait' | 'land'
  const prefLay = S.catalogPrefs?.layout?.[r.key] || 'auto';
  const isRank = prefLay === 'auto' && idx === 0 && r.items.length >= 5;
  const isLand = prefLay === 'land' || (prefLay === 'auto' && !isRank && (idx % 3 === 1));
  return { prefLay, isRank, isLand, count: isLand ? 16 : (isRank ? 10 : 20) };
}
// Row identity is everything the row paints: layout pick,
// heading, and each visible card's name/art/rating. The old
// sig (index + title + item ids) kept the live DOM node
// when only the Catalog Manager layout changed or a poster
// was replaced, so the change waited for an app restart
// (KING 2026-12-23: home changes adapt live, refresh
// button included).
function homeRowSig(r, idx) {
  const lay = homeRowLayout(r, idx);
  return [
    idx, lay.prefLay, lay.isRank ? 'rank' : (lay.isLand ? 'land' : 'poster'),
    r.title || '', r.addonName || '', r.type || '',
    ...r.items.slice(0, lay.count).map((m) => [
      itemKey(m), m.name || '', m.poster || '', m.background || '',
      m.logo || '', m.imdbRating || '',
    ].join(':')),
  ].join('|');
}
function homeRowHtml(r, idx) {
  const { isRank, isLand } = homeRowLayout(r, idx);
  const label = `${r.title} · ${r.type === 'series' ? 'Series' : 'Movies'}`;
  const railCls = isRank ? 'ranking' : (isLand ? 'land' : '');
  const cardsHtml = isLand
    ? r.items.slice(0, 16).map((m, i) => wideCard(m, idx === 0 && i < 4)).join('')
    : r.items.slice(0, isRank ? 10 : 20).map((m, i) => posterCard(m, isRank ? i + 1 : 0, idx === 0 && i < 6)).join('');
  const rowSig = homeRowSig(r, idx);
  return `<section class="row" data-row-key="${html(r.key)}" data-row-sig="${html(rowSig)}">
    <h2>${btn('openCatalog', label, html(r.title) + `<span class="rowHeadMeta">${html(r.type === 'series' ? 'Series' : 'Movies')} · ${html(r.addonName)}</span>` + icon('right', 18), 'rowTitle', r.key)}</h2>
    <div class="rail ${railCls}">${cardsHtml}</div>
  </section>`;
}

// Spin/stop the chips-row refresh button in place. Only the
// chips row node is swapped (so a Movies/TV/category pick
// also reflects at once); hero, rows and scroll stay put.
// Swap the chips row only when its state actually changed:
// rebuilding it on every catalog publish restarted the refresh
// spin and flickered the pills (KING 2026-12-23).
function paintHomeChips() {
  const chips = $('#main .chips');
  if (!chips || !chips.querySelector('[data-do]')) return;
  const sig = [mode, selectedGenre, catalogRefreshing ? 1 : 0].join('|');
  if (chips.dataset.sig === sig) return;
  const tpl = document.createElement('template');
  tpl.innerHTML = homeChipsHtml().trim();
  const next = tpl.content.firstElementChild;
  if (!next) return;
  next.dataset.sig = sig;
  chips.replaceWith(next);
}

function setCatalogRefreshing(on) {
  catalogRefreshing = !!on;
  if (tab !== 'home') return;
  paintHomeChips();
}

// Catalog refresh finished: swap only hero (if its set
// changed) + chips + rows inside the live home page.
// Header, dock and scroll position are never rebuilt.
function syncHeroInPlace(chips) {
  const heroHtml = homeRows.length ? renderHeroHtml() : '';
  const oldHero = $('#main .heroWrap');
  if (heroHtml) {
    const sig = heroSig();
    if (!oldHero || (oldHero.dataset.sig || '') !== sig) {
      const tpl = document.createElement('template');
      tpl.innerHTML = heroHtml.trim();
      const newHero = tpl.content.firstElementChild;
      if (newHero) {
        newHero.dataset.sig = sig;
        // Replacing a live hero while catalogs stream in must
        // not replay logo/tags/actions entrances; only the
        // first hero (after skeleton) gets the intro.
        if (oldHero && oldHero.querySelector('.banner')) {
          newHero.classList.add('settled');
        }
        if (oldHero) oldHero.replaceWith(newHero);
        else chips.before(newHero);
        startHeroRotation();
      }
    }
  } else if (oldHero) {
    oldHero.remove();
    clearInterval(heroTimer);
  }
}

// Swap home rows section by section: a section whose items
// did not change keeps its live DOM node (posters do not
// blink/re-decode on every partial publish), and a changed
// section keeps its rail scroll position.
function syncHomeRowsInPlace() {
  const wrap = $('#homeRowsWrap');
  if (!wrap) return false;
  if (!homeRows.length) { wrap.innerHTML = homeRowsHtml(); return true; }
  // Descriptors only: card HTML is built solely for a new
  // or changed row. Building every row on every partial
  // publish (then throwing most of it away) was main-thread
  // work competing with scroll/animation (KING 2026-12-23:
  // smoother animation, app fast).
  const desired = [
    continueRowDescriptor(),
    ...homeRows.map((r, idx) => ({
      key: r.key, sig: homeRowSig(r, idx), html: () => homeRowHtml(r, idx),
    })),
  ].filter(Boolean);
  const existing = new Map();
  wrap.querySelectorAll('section.row[data-row-key]').forEach((sec) => {
    if (!existing.has(sec.dataset.rowKey)) existing.set(sec.dataset.rowKey, sec);
  });
  const keep = new Set();
  desired.forEach((desc, i) => {
    const key = desc.key || '';
    const old = existing.get(key);
    if (old && old.dataset.rowSig === desc.sig) {
      keep.add(old);
      // Move only when the order actually changed: re-inserting
      // a DOM node restarts its CSS entrance animations, so
      // appendChild on every sync replayed cardIn on kept rows.
      if (wrap.children[i] !== old) {
        wrap.insertBefore(old, wrap.children[i] || null);
      }
    } else {
      const tpl = document.createElement('template');
      tpl.innerHTML = desc.html().trim();
      const sec = tpl.content.querySelector('section.row');
      if (!sec) return;
      if (old) {
        const oldRail = old.querySelector('.rail');
        const newRail = sec.querySelector('.rail');
        if (oldRail && newRail && oldRail.scrollLeft > 0) {
          newRail.dataset.restoreScroll = String(oldRail.scrollLeft);
        }
        old.remove();
      }
      // A changed row re-paints in place; its cards must not
      // replay the entrance stagger over posters already seen.
      if (old) sec.classList.add('noEnter');
      keep.add(sec);
      wrap.insertBefore(sec, wrap.children[i] || null);
      const rail = sec.querySelector('.rail[data-restore-scroll]');
      if (rail) {
        rail.scrollLeft = Number(rail.dataset.restoreScroll) || 0;
        rail.removeAttribute('data-restore-scroll');
      }
    }
  });
  [...wrap.children].forEach((el) => { if (!keep.has(el)) el.remove(); });
  return true;
}

function updateHomeRowsInPlace() {
  if (tab !== 'home') return false;
  const wrap = $('#homeRowsWrap');
  const chips = $('#main .chips');
  if (!wrap || !chips) return false;
  syncHeroInPlace(chips);
  paintHomeChips();
  syncHomeRowsInPlace();
  syncHomeCs3SearchBar();
  enrichHeroLogos();
  enrichCustomPosters();
  return true;
}

// Home top-corner search (KING 2026-12-23): only a round
// search button sits in the corner; tapping it expands the
// input. Searches only the CS3 plugin active on home (its
// picked provider when one is picked) — never other plugins
// or Stremio addons.
function homeCs3SearchTarget() {
  if (typeof Cs3 === 'undefined' || !Cs3.activePlugin) {
    return { plugin: null, provider: '', key: '', label: 'CS3' };
  }
  const plugin = Cs3.activePlugin();
  const provider = Cs3.activeProvider ? Cs3.activeProvider() : '';
  return {
    plugin,
    provider,
    // Provider on/off (all-providers pick) and a plugin
    // update change what search can return, so they are part
    // of the identity: stale results from the old set clear.
    key: plugin ? plugin.id + '|' + provider + '|' +
      (plugin.disabledProviders || []).join(',') + '|' +
      (plugin.installedVersion || plugin.version || '') : '',
    label: provider || plugin?.name || 'CS3',
  };
}
function homeCs3SearchHtml() {
  const t = homeCs3SearchTarget();
  if (t.key !== homeCs3SearchKey) {
    homeCs3Query = '';
    homeCs3ResultsHtml = '';
    homeCs3ResultsOpen = false;
    homeCs3SearchOpen = false;
    homeCs3SearchState = '';
    homeCs3SearchGen++;
    clearTimeout(homeCs3SearchTimer);
  }
  homeCs3SearchKey = t.key;
  const label = t.plugin ? `Search ${t.label}` : 'Search CS3';
  return `<div class="homeCs3Search${homeCs3SearchOpen ? ' open' : ''}">
      <button type="button" id="homeCs3SearchOpen" aria-label="${html(label)}"
        title="${html(label)}" class="${t.plugin ? '' : 'noPlugin'}">${icon('search', 18)}</button>
      <input id="homeCs3SearchInput" type="search" value="${html(homeCs3Query)}"
        placeholder="${html(label)}" aria-label="${html(label)}"
        title="${html(label)}" autocomplete="off" enterkeyhint="search"
        ${t.plugin ? '' : 'disabled'} />
      <button type="button" id="homeCs3SearchClear" aria-label="Clear">${icon('close', 14)}</button>
    </div>`;
}
let homeCs3PaintedHtml = null;
function paintHomeCs3Results(htmlText, open = true) {
  homeCs3ResultsHtml = htmlText;
  homeCs3ResultsOpen = !!open;
  const panel = $('#homeCs3Results');
  if (!panel) return;
  // Reopening with the same results must not rebuild the
  // grid (posters blinked on every focus).
  if (homeCs3PaintedHtml !== htmlText || !panel.innerHTML) {
    // Progressive paints replace the grid while the user may
    // already be scrolling it: keep their place.
    const keepScroll = panel.scrollTop;
    panel.innerHTML = htmlText;
    homeCs3PaintedHtml = htmlText;
    if (keepScroll > 0) panel.scrollTop = keepScroll;
  }
  panel.hidden = !open;
}
function closeHomeCs3Results() {
  homeCs3ResultsOpen = false;
  const panel = $('#homeCs3Results');
  if (panel) panel.hidden = true;
}
function collapseHomeCs3Search() {
  homeCs3SearchOpen = false;
  closeHomeCs3Results();
  $('.homeCs3Search')?.classList.remove('open');
}
function syncHomeCs3SearchBar() {
  const t = homeCs3SearchTarget();
  const input = $('#homeCs3SearchInput');
  if (t.key !== homeCs3SearchKey) {
    // Active plugin/provider changed: old query and results
    // belong to the previous catalog, never carry them over.
    homeCs3SearchKey = t.key;
    homeCs3Query = '';
    homeCs3ResultsHtml = '';
    homeCs3SearchState = '';
    homeCs3SearchGen++;
    clearTimeout(homeCs3SearchTimer);
    collapseHomeCs3Search();
    if (input) input.value = '';
  }
  if (!input) return;
  const label = t.plugin ? `Search ${t.label}` : 'Search CS3';
  input.placeholder = label;
  input.title = label;
  input.setAttribute('aria-label', label);
  input.disabled = !t.plugin;
  const openBtn = $('#homeCs3SearchOpen');
  if (openBtn) {
    openBtn.title = label;
    openBtn.setAttribute('aria-label', label);
    // Never disabled: a dead grey button said nothing. The
    // tap explains no plugin is active instead.
    openBtn.classList.toggle('noPlugin', !t.plugin);
  }
}
function homeCs3ResultsVisible() {
  // A search that lands after the user collapsed the pill,
  // opened a detail/sheet or switched tab must store its
  // results, never pop the panel back open on its own.
  return tab === 'home' && homeCs3SearchOpen && !topLayer();
}
function paintHomeCs3Items(items, label, query, partial = false) {
  const norm = (x) => String(x || '').toLowerCase()
    .normalize('NFD').replace(/[\u0300-\u036f]/g, '')
    .replace(/[^\p{L}\p{N}]+/gu, ' ').trim();
  const q = norm(query);
  const ranked = (items || []).map((m, i) => {
    const name = norm(m.name);
    const rank = name === q ? 0 : name.startsWith(q) ? 1
      : name.includes(q) ? 2 : 3;
    return { m, rank, i };
  });
  const all = dedupeSearchItems(ranked)
    .sort((a, b) => a.rank - b.rank);
  if (!all.length) {
    if (!partial) {
      homeCs3SearchState = 'done';
      homeCs3ResultsAt = Date.now();
      paintHomeCs3Results(
        `<p class="homeCs3Msg">No results in ${html(label)} for "${html(query)}".</p>`,
        homeCs3ResultsVisible());
    }
    return;
  }
  if (!partial) {
    homeCs3SearchState = 'done';
    homeCs3ResultsAt = Date.now();
  }
  paintHomeCs3Results(
    `<div class="homeCs3Head">${html(label)} results${partial ? ' · loading more…' : ''}</div>` +
    `<div class="grid noEnter">${all.map(({ m }) => posterCard(m)).join('')}</div>`,
    homeCs3ResultsVisible());
}
async function runHomeCs3Search(query, gen) {
  const searchStartedAt = Date.now();
  const t = homeCs3SearchTarget();
  appLog('SEARCH', 'home cs3 "' + query + '" target=' + (t.label || 'none'));
  if (!t.plugin) {
    homeCs3SearchState = 'msg';
    paintHomeCs3Results('<p class="homeCs3Msg">No CS3 plugin active on home.</p>',
      homeCs3ResultsVisible());
    return;
  }
  homeCs3SearchState = 'loading';
  paintHomeCs3Results(
    `<div class="streamLoading">${spin}<small>Searching ${html(t.label)}…</small></div>`,
    homeCs3ResultsVisible());
  const stillMine = (providerLabel = '') => {
    if (gen !== homeCs3SearchGen || homeCs3Query.trim() !== query) return false;
    const now = homeCs3SearchTarget();
    if (now.key === t.key) return true;
    // The picked provider vanished/was turned off and search
    // repicked the first enabled one (home catalog rule):
    // the target identity moved to that provider, and this
    // result belongs to it. Adopt the new identity so the
    // bar label follows instead of clearing the results.
    if (providerLabel && now.plugin?.id === t.plugin.id &&
        now.provider === providerLabel) {
      homeCs3SearchKey = now.key;
      syncHomeCs3SearchBar();
      return true;
    }
    return false;
  };
  let pendingPartial = null;
  const paintPartialSoon = rafCoalesce(() => {
    if (pendingPartial && gen === homeCs3SearchGen) {
      paintHomeCs3Items(...pendingPartial);
    }
    pendingPartial = null;
  });
  try {
    const out = await Cs3.searchActive(query, (items, providerLabel) => {
      // Live results: a slow provider in an all-providers
      // pick used to hold every landed result hostage.
      if (stillMine(providerLabel)) {
        pendingPartial = [items, providerLabel || t.label, query, true];
        paintPartialSoon();
      }
    });
    const items = Array.isArray(out) ? out : (out?.items || []);
    const label = (!Array.isArray(out) && out?.provider) || t.label;
    appLog('SEARCH', 'home cs3 done items=' + items.length +
      ' provider=' + label + ' ms=' + (Date.now() - searchStartedAt));
    if (!stillMine(label)) return;
    pendingPartial = null;
    paintHomeCs3Items(items, label, query, false);
  } catch (e) {
    appLog('SEARCH', 'home cs3 fail ms=' + (Date.now() - searchStartedAt) +
      ' ' + ((e && e.message) || e));
    pendingPartial = null;
    if (!stillMine()) return;
    homeCs3SearchState = 'error';
    homeCs3ResultsAt = Date.now();
    paintHomeCs3Results(
      `<p class="homeCs3Msg">Search failed in ${html(t.label)}. Try again.</p>`,
      homeCs3ResultsVisible());
  }
}
function wireHomeCs3Search(restoreFocus = false, selStart = null, selEnd = null) {
  const input = $('#homeCs3SearchInput');
  const clr = $('#homeCs3SearchClear');
  const openBtn = $('#homeCs3SearchOpen');
  const panel = $('#homeCs3Results');
  const view = $('#main .view.scroll');
  const bar = $('#main .bar.home');
  if (!input || !clr || !openBtn || !panel) return;
  const maybeShowResults = () => {
    const q = homeCs3Query.trim();
    if (!q || q.length < 2 || !homeCs3ResultsHtml) return;
    // Results older than the search cache, or a failed
    // search, rerun on reopen instead of showing stale
    // rows forever. A search already running just paints.
    if (homeCs3SearchState === 'error' ||
        (homeCs3SearchState === 'done' &&
         Date.now() - homeCs3ResultsAt > 60000)) {
      runHomeCs3Search(q, ++homeCs3SearchGen);
      return;
    }
    paintHomeCs3Results(homeCs3ResultsHtml, true);
  };
  openBtn.addEventListener('click', () => {
    if (!homeCs3SearchTarget().plugin) {
      notify('No CS3 plugin active on home — add one from Settings');
      return;
    }
    homeCs3SearchOpen = true;
    $('.homeCs3Search')?.classList.add('open');
    bar?.classList.remove('away');
    input.focus({ preventScroll: true });
    maybeShowResults();
  });
  const queue = () => {
    const q = input.value.trim();
    homeCs3Query = input.value;
    const gen = ++homeCs3SearchGen;
    clearTimeout(homeCs3SearchTimer);
    if (!q) {
      homeCs3ResultsHtml = '';
      homeCs3SearchState = '';
      closeHomeCs3Results();
      return;
    }
    if (q.length < 2) {
      homeCs3SearchState = 'msg';
      paintHomeCs3Results('<p class="homeCs3Msg">Type at least 2 letters.</p>',
        homeCs3ResultsVisible());
      return;
    }
    homeCs3SearchTimer = setTimeout(() => runHomeCs3Search(q, gen), 340);
  };
  input.addEventListener('input', queue);
  input.addEventListener('focus', () => {
    bar?.classList.remove('away');
    maybeShowResults();
  });
  input.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      input.value = '';
      queue();
      collapseHomeCs3Search();
      input.blur();
    } else if (e.key === 'Enter') {
      e.preventDefault();
      clearTimeout(homeCs3SearchTimer);
      const q = input.value.trim();
      if (q.length >= 2) runHomeCs3Search(q, ++homeCs3SearchGen);
    }
  });
  // Keep keyboard/focus steady: the clear tap must not
  // steal focus from the input and flicker the keyboard.
  clr.addEventListener('mousedown', (e) => e.preventDefault());
  clr.addEventListener('click', () => {
    if (!input.value) {
      // X on an empty input closes back to the round button.
      collapseHomeCs3Search();
      input.blur();
      return;
    }
    input.value = '';
    queue();
    input.focus();
  });
  panel.addEventListener('click', (e) => {
    if (e.target.closest('[data-do="detail"]')) collapseHomeCs3Search();
  });
  view?.addEventListener('click', (e) => {
    if (!e.target.closest('.homeCs3Search, #homeCs3Results')) {
      collapseHomeCs3Search();
    }
  });
  if (restoreFocus && !input.disabled) {
    input.focus({ preventScroll: true });
    try {
      input.setSelectionRange(
        selStart == null ? input.value.length : selStart,
        selEnd == null ? input.value.length : selEnd);
    } catch (_) {}
  }
}

function renderHomeShell(loading = false) {
  // Skeleton rows follow the real home order: Continue
  // Watching (only when progress exists, known locally before
  // catalogs land), then the rank row, a landscape row and
  // poster rows (homeRowHtml auto layout). Every card keeps
  // its real size, so nothing jumps when catalogs land.
  let skelRows = '';
  if (loading) {
    refreshProgress();
    const hasCw = Object.values(progressMap).some((v) =>
      v && (v.p > 0.001 || (Number(v.t) || 0) >= 3 || v.started) && (Number(v.p) || 0) < 0.96);
    const cwRow = hasCw
      ? `<section class="row"><div class="skelTitle cw"></div><div class="skelRow wide">${'<div class="skelWide cw"><b></b><i></i><u><s></s></u></div>'.repeat(3)}</div></section>`
      : '';
    const rankRow = `<section class="row"><div class="skelTitle"></div><div class="skelRow ranking">${[1, 2, 3, 4].map((n) => `<div class="skelRank"><span>${n}</span><div class="skelCard"><i></i></div></div>`).join('')}</div></section>`;
    const landRow = `<section class="row"><div class="skelTitle"></div><div class="skelRow wide">${'<div class="skelWide"><b class="meta"></b><i></i></div>'.repeat(3)}</div></section>`;
    const posterRow = `<section class="row"><div class="skelTitle"></div><div class="skelRow">${'<div class="skelCard"><i></i></div>'.repeat(5)}</div></section>`;
    skelRows = cwRow + rankRow + landRow + posterRow + (hasCw ? '' : posterRow);
  }
  const bodyHtml = loading
    ? `<div class="heroWrap"><div class="skelHero">
         <div class="skelHeroInfo"><div class="skelLogo"></div>
           <div class="skelTags"><i></i><i></i><i></i></div>
           <div class="skelHeroBtns"><div></div><div></div></div>
         </div>
         <div class="skelDots"><i class="on"></i><i></i><i></i><i></i><i></i></div>
       </div></div>
       ${homeChipsHtml()}
       ${skelRows}`
    : (homeRows.length ? renderHeroHtml() : '') +
      homeChipsHtml() +
      `<div id="homeRowsWrap">${homeRowsHtml()}</div>`;

  // Re-render while catalogs stream in must not restart the
  // hero carousel or lose scroll (home lag, KING 2026-12-23):
  // keep the live hero node when the hero set is unchanged and
  // restore scroll position after the swap.
  const prevScroller = $('#main .view.scroll');
  const prevScroll = prevScroller ? prevScroller.scrollTop : 0;
  const prevRails = new Map();
  $$('#homeRowsWrap section.row[data-row-key]').forEach((sec) => {
    const rail = sec.querySelector('.rail');
    if (rail && rail.scrollLeft > 0) prevRails.set(sec.dataset.rowKey, rail.scrollLeft);
  });
  const prevResultsPanel = $('#homeCs3Results');
  const prevResultsScroll = prevResultsPanel ? prevResultsPanel.scrollTop : 0;
  const prevSearch = $('#homeCs3SearchInput');
  const searchWasFocused = !!prevSearch &&
    document.activeElement === prevSearch;
  const searchSelStart = searchWasFocused ? prevSearch.selectionStart : null;
  const searchSelEnd = searchWasFocused ? prevSearch.selectionEnd : null;
  const prevHero = !loading ? $('#main .heroWrap') : null;
  const prevHeroSig = prevHero ? prevHero.dataset.sig || '' : '';
  // Re-render of a live home page: no entrance replay.
  const reRender = !!prevScroller;
  $('#main').innerHTML = `<div class="view scroll${reRender ? ' noEnter' : ''}">
    <header class="bar home">
      ${btn('refreshHome', 'StremBox Home', '<img class="brand" alt="StremBox" src="brand.webp" style="height:30px;width:auto;">')}
      ${homeCs3SearchHtml()}
    </header>
    <div id="homeCs3Results" class="homeCs3Results" ${homeCs3ResultsOpen ? '' : 'hidden'}>${homeCs3ResultsHtml}</div>
    ${bodyHtml}
    <div style="height:calc(var(--dock) + 28px)"></div>
  </div>`;
  const newHero = $('#main .heroWrap');
  if (newHero) {
    const sig = heroSig();
    newHero.dataset.sig = sig;
    if (prevHero && prevHeroSig && prevHeroSig === sig) {
      // Transplanting the node restarts its entrance animations;
      // settled keeps logo/tags/actions still.
      prevHero.classList.add('settled');
      newHero.replaceWith(prevHero);
    } else if (prevHero && prevHero.querySelector('.banner')) {
      // Hero set changed on a live home page: swap still,
      // no entrance replay.
      newHero.classList.add('settled');
    }
  }
  if (prevScroll > 0) {
    const sc = $('#main .view.scroll');
    if (sc) sc.scrollTop = prevScroll;
  }
  if (prevRails.size) {
    $$('#homeRowsWrap section.row[data-row-key]').forEach((sec) => {
      const rail = sec.querySelector('.rail');
      const left = prevRails.get(sec.dataset.rowKey);
      if (rail && left) rail.scrollLeft = left;
    });
  }
  homeCs3PaintedHtml = homeCs3ResultsHtml || null;
  if (prevResultsScroll > 0) {
    const panel = $('#homeCs3Results');
    if (panel) panel.scrollTop = prevResultsScroll;
  }
  wireHomeCs3Search(searchWasFocused, searchSelStart, searchSelEnd);
  wireHomePullToRefresh($('#main .view.scroll'));
  startHeroRotation();
  enrichHeroLogos();
  enrichCustomPosters();
  // Top logo bar scrolls away on scroll down, returns on
  // scroll up (KING 2026-12-22).
  const scroller = $('#main .view.scroll');
  const bar = $('#main .bar.home');
  if (scroller && bar) {
    let lastY = 0;
    let barRaf = 0;
    scroller.addEventListener('scroll', () => {
      if (barRaf) return;
      barRaf = requestAnimationFrame(() => {
        barRaf = 0;
        const y = scroller.scrollTop;
        if (document.activeElement?.id === 'homeCs3SearchInput' ||
            homeCs3SearchOpen || homeCs3ResultsOpen) {
          bar.classList.remove('away');
        } else if (y > 150 && y > lastY + 6) bar.classList.add('away');
        else if (y < lastY - 8 || y <= 90) bar.classList.remove('away');
        // Hysteresis: hovering at the threshold flickered
        // the bar gradient fade on and off.
        bar.classList.toggle('floating',
          bar.classList.contains('floating') ? y > 32 : y > 48);
        lastY = y;
      });
    }, { passive: true });
  }
}

// CS3 rows: Catalog Manager hidden/order, Movies/TV mode and
// genre filter apply the same as addon rows. Stremio rows up,
// CS3 below; manager order inside the group (KING 2026-12-23).
function filterCs3HomeRows(cs3Rows) {
  const hiddenSet = new Set(Array.isArray(S.catalogPrefs?.hidden) ? S.catalogPrefs.hidden : []);
  const order = Array.isArray(S.catalogPrefs?.order) ? S.catalogPrefs.order : [];
  const orderIdx = new Map(order.map((k, i) => [k, i]));
  return (cs3Rows || [])
    .filter((r) => r && !hiddenSet.has(r.key))
    .map((r) => {
      let items = r.items || [];
      if (mode) items = items.filter((m) => m.type === mode);
      if (selectedGenre) {
        const gLow = selectedGenre.toLowerCase();
        // CS3 catalog items often carry no genre list at all;
        // unknown genre is not a mismatch — dropping those
        // emptied every CS3 row on a genre pick.
        items = items.filter((m) => !Array.isArray(m.genres) || !m.genres.length ||
          m.genres.some((g) => String(g).toLowerCase() === gLow));
      }
      return { ...r, items };
    })
    .filter((r) => r.items.length)
    .sort((a, b) =>
      (orderIdx.has(a.key) ? orderIdx.get(a.key) : 100000) -
      (orderIdx.has(b.key) ? orderIdx.get(b.key) : 100000))
    .slice(0, 14);
}

// Catalog Manager hide/order/layout adapt on the live home
// page at once (KING 2026-12-23): repaint from the rows
// already loaded instead of a catalog fetch + spin for a
// purely local pick. Unhiding a row that was never loaded
// still goes through loadHomeCatalogs in the manager.
function applyCatalogPrefsLive() {
  const hiddenSet = new Set(Array.isArray(S.catalogPrefs?.hidden) ? S.catalogPrefs.hidden : []);
  const order = Array.isArray(S.catalogPrefs?.order) ? S.catalogPrefs.order : [];
  const orderIdx = new Map(order.map((k, i) => [k, i]));
  const byOrder = (a, b) =>
    (orderIdx.has(a.key) ? orderIdx.get(a.key) : 100000) -
    (orderIdx.has(b.key) ? orderIdx.get(b.key) : 100000);
  homeRows = [
    ...homeRows.filter((r) => !r.cs3 && !hiddenSet.has(r.key)).sort(byOrder),
    ...filterCs3HomeRows(homeRows.filter((r) => r.cs3)),
  ];
  setHeroFromRows(homeRows);
  if (tab === 'home') updateHomeRowsInPlace();
}

let homeLoadGen = 0;
// Playback is the memory peak (OOM kill, KING 2026-12-23,
// exit reason=2): while the player is open, home does no
// background fetching -- catalog refresh, metadata
// prefetch and CS3 catalog scrapes (714 items a pass, per
// log, during playback) all wait. Deferred work runs on
// return via onAppResume.
let playerOpen = false;
let catalogDeferred = false;
let catalogDeferredForce = false;
// Home stays alive, light, during playback (KING
// 2026-12-25): the WebView is no longer destroyed, so
// return is instant and details never reload. The heavy
// part is decoded poster art, so every <img> drops its
// src (stashed for return) and in-memory caches shed;
// the DOM shell -- rows, details layer, scroll, state --
// survives. Art re-decodes from the disk cache on
// return. Native side detaches the view and waives the
// renderer priority, so the GPU tiles go too.
let homeShed = false;
function shedHomeForPlayback() {
  if (homeShed) return;
  homeShed = true;
  let n = 0;
  document.querySelectorAll('img').forEach((img) => {
    const src = img.getAttribute('src');
    if (src) {
      img.dataset.shedSrc = src;
      img.removeAttribute('src');
      n++;
    }
    const srcset = img.getAttribute('srcset');
    if (srcset) {
      img.dataset.shedSrcset = srcset;
      img.removeAttribute('srcset');
    }
  });
  appLog('APP', 'home shed for playback images=' + n);
}
function restoreHomeAfterPlayback() {
  if (!homeShed) return;
  homeShed = false;
  let n = 0;
  document.querySelectorAll('img[data-shed-src]').forEach((img) => {
    img.setAttribute('src', img.dataset.shedSrc);
    delete img.dataset.shedSrc;
    if (img.dataset.shedSrcset) {
      img.setAttribute('srcset', img.dataset.shedSrcset);
      delete img.dataset.shedSrcset;
    }
    n++;
  });
  appLog('APP', 'home restored after playback images=' + n);
}
window.onPlayerOpen = () => {
  appLog('APP', 'player open: home background work paused');
  playerOpen = true;
  // Shed home in-memory caches before the playback peak,
  // not only on a trim callback that never arrived before
  // any of the oom_kills (KING 2026-12-23): painted rows
  // stay, caches refill from disk/network on return.
  try { window.onTrimMemory && window.onTrimMemory(); } catch (_) {}
  try { shedHomeForPlayback(); } catch (_) {}
};
window.onTrimMemory = () => {
  appLog('APP', 'trim memory: caches shed');
  // Shed re-fetchable in-memory state under memory
  // pressure; painted rows stay, caches refill on use.
  try { Stremio.trimMemory && Stremio.trimMemory(); } catch (_) {}
  try { Cs3.trimMemory && Cs3.trimMemory(); } catch (_) {}
};
// Home-only pull-to-refresh (tab === 'home', no modal sheet, scrollTop === 0,
// vertical downward pull only so hero swipe and horizontal rails never collide).
let homePtrEl = null;
let homePtrBusy = false;
function ensureHomePtr() {
  if (homePtrEl && homePtrEl.isConnected) return homePtrEl;
  const el = document.createElement('div');
  el.id = 'homePtr';
  el.setAttribute('aria-hidden', 'true');
  el.innerHTML = '<svg viewBox="0 0 24 24" fill="none"><circle cx="12" cy="12" r="9" stroke="rgba(255,255,255,0.22)" stroke-width="2.6"/><path d="M12 3a9 9 0 0 1 9 9" stroke="#e50914" stroke-width="2.6" stroke-linecap="round"/></svg>';
  document.body.appendChild(el);
  homePtrEl = el;
  return el;
}
function hideHomePtr() {
  if (!homePtrEl) return;
  homePtrEl.classList.remove('pulling', 'spinning');
  homePtrEl.style.opacity = '';
  homePtrEl.style.transform = '';
}
function wireHomePullToRefresh(scroller) {
  if (!scroller) return;
  let startY = 0;
  let startX = 0;
  let pulling = false;
  let decided = false;
  let pullDist = 0;
  const THRESHOLD = 72;

  const canStart = () =>
    tab === 'home' &&
    !homePtrBusy &&
    !homeCs3ResultsOpen &&
    !$('#layers .layer') &&
    scroller.scrollTop <= 0;

  scroller.addEventListener('touchstart', (e) => {
    if (e.touches.length !== 1 || !canStart()) {
      pulling = false; decided = false; pullDist = 0; return;
    }
    startX = e.touches[0].clientX;
    startY = e.touches[0].clientY;
    pulling = false;
    decided = false;
    pullDist = 0;
  }, { passive: true });

  scroller.addEventListener('touchmove', (e) => {
    if (e.touches.length !== 1 || homePtrBusy || tab !== 'home' || $('#layers .layer') || homeCs3ResultsOpen) {
      if (pulling) { pulling = false; hideHomePtr(); }
      return;
    }
    const dx = e.touches[0].clientX - startX;
    const dy = e.touches[0].clientY - startY;
    if (!decided) {
      if (Math.abs(dx) < 8 && Math.abs(dy) < 8) return;
      decided = true;
      pulling = dy > 0 && Math.abs(dy) > Math.abs(dx) * 1.4 && scroller.scrollTop <= 0;
    }
    if (!pulling) return;
    if (dy <= 0) {
      pulling = false;
      hideHomePtr();
      return;
    }
    if (e.cancelable) e.preventDefault();
    pullDist = Math.min(130, dy);
    const visual = Math.min(72, dy * 0.56);
    const pct = Math.min(1, pullDist / THRESHOLD);
    const el = ensureHomePtr();
    el.classList.add('pulling');
    el.classList.remove('spinning');
    el.style.opacity = String(Math.max(0.18, pct));
    el.style.transform = `translate3d(-50%, ${(-46 + visual).toFixed(1)}px, 0) scale(${(0.86 + 0.14 * pct).toFixed(2)})`;
    const svg = el.firstElementChild;
    if (svg) svg.style.transform = `rotate(${Math.round(pct * 300)}deg)`;
  }, { passive: false });

  const endPull = () => {
    if (!pulling) return;
    const trigger = pullDist >= THRESHOLD && canStart();
    pulling = false;
    decided = false;
    pullDist = 0;
    if (!trigger) { hideHomePtr(); return; }
    const el = ensureHomePtr();
    const svg = el.firstElementChild;
    if (svg) svg.style.transform = '';
    el.classList.remove('pulling');
    el.classList.add('spinning');
    el.style.opacity = '';
    el.style.transform = '';
    homePtrBusy = true;
    appLog('HOME', 'pull to refresh');
    Promise.race([
      loadHomeCatalogs(true),
      new Promise((r) => setTimeout(r, 15000)),
    ]).catch(() => {}).finally(() => {
      setTimeout(() => {
        homePtrBusy = false;
        hideHomePtr();
      }, 220);
    });
  };
  scroller.addEventListener('touchend', endPull, { passive: true });
  scroller.addEventListener('touchcancel', endPull, { passive: true });
}

function syncLiveCatalogs({ reload = false, force = false } = {}) {
  try {
    const allowedAddonKeys = new Set(
      getAllCatalogEntries().filter((e) => !e.cs3).map((e) => e.key),
    );
    const hiddenSet = new Set(
      Array.isArray(S.catalogPrefs?.hidden) ? S.catalogPrefs.hidden : [],
    );
    const hasCs3 = typeof Cs3 !== 'undefined' && Cs3.installed().length > 0;
    const actP = hasCs3 ? Cs3.activePlugin() : null;
    const actProv = hasCs3 ? Cs3.normName(Cs3.activeProvider()) : '';
    const nextRows = homeRows.filter((r) => {
      if (!r || hiddenSet.has(r.key)) return false;
      if (!r.cs3) return allowedAddonKeys.has(r.key);
      if (!actP) return false;
      if (Cs3.normId(r.cs3Plugin) !== Cs3.normId(actP.id)) return false;
      if (!Cs3.providerOn(actP, r.cs3Provider)) return false;
      if (actProv && Cs3.normName(r.cs3Provider) !== actProv) return false;
      return true;
    });
    const changed = nextRows.length !== homeRows.length ||
      nextRows.some((r, i) => r !== homeRows[i]);
    if (changed) {
      homeRows = nextRows;
      setHeroFromRows(homeRows);
      if (homeRows.length) queueHomeCacheWrite(homeRows);
      else {
        homeCachePending = null;
        try { localStorage.removeItem('strembox_home_cache'); } catch (_) {}
      }
      if (tab === 'home' && !updateHomeRowsInPlace()) renderHomeShell(false);
    } else if (tab === 'home') {
      paintHomeChips();
    }
  } catch (_) {}
  try { syncHomeCs3SearchBar(); } catch (_) {}
  try { syncAddonSummary(); } catch (_) {}
  try {
    const cs3Sub = document.getElementById('cs3SummarySub');
    if (cs3Sub && typeof Cs3 !== 'undefined') {
      const all = Cs3.allInstalled();
      const off = all.filter((p) => !Cs3.isPluginEnabled(p)).length;
      const rc = Cs3.dedupeRepos(Cs3.state().repos).length;
      cs3Sub.textContent = `${all.length} installed${off ? ` (${off} off)` : ''} · ${rc} repo${rc === 1 ? '' : 's'}`;
    }
  } catch (_) {}
  try {
    const subEl = document.getElementById('catMgrSub');
    if (subEl) subEl.textContent = catalogSummaryText();
    const catList = document.getElementById('catMgrList');
    if (catList) renderCatalogManagerList(catList.closest('.layer') || document);
  } catch (_) {}
  try { window.__refreshCs3Page?.(); } catch (_) {}
  try { window.__refreshCs3Switch?.(); } catch (_) {}
  if (reload) loadHomeCatalogs(!!force);
}

async function loadHomeCatalogs(force = false) {
  if (playerOpen) {
    appLog('CATALOG', 'home load deferred (player open) force=' + !!force);
    catalogDeferred = true;
    // A forced refresh asked for during playback stays
    // forced on return; downgrading it to a cached load
    // left the home change unapplied until a restart.
    if (force) catalogDeferredForce = true;
    return;
  }
  // Only the newest load publishes rows; an old load
  // arriving late won't push duplicate/stale rows.
  const gen = ++homeLoadGen;
  const homeStartedAt = Date.now();
  appLog('CATALOG', 'home load start force=' + !!force +
    ' mode=' + (mode || 'all') + ' genre=' + (selectedGenre || '-'));
  try {
    await loadHomeCatalogsInner(force, gen);
    if (gen === homeLoadGen) appLog('CATALOG', 'home load done rows=' +
      homeRows.length + ' ms=' + (Date.now() - homeStartedAt));
  } catch (e) {
    appLog('CATALOG', 'home load fail ms=' + (Date.now() - homeStartedAt) +
      ' ' + ((e && e.message) || e));
    // A failed refresh must not leave the button spinning.
    if (gen === homeLoadGen) setCatalogRefreshing(false);
  }
}

// Home cache write deferred to idle (latest rows win): the
// sync stringify+localStorage write sat on every partial
// publish frame while catalogs streamed in.
let homeCachePending = null;
let homeCacheQueued = false;
function queueHomeCacheWrite(rows) {
  homeCachePending = rows;
  if (homeCacheQueued) return;
  homeCacheQueued = true;
  const run = () => {
    homeCacheQueued = false;
    const pending = homeCachePending;
    homeCachePending = null;
    if (!pending) return;
    try {
      localStorage.setItem('strembox_home_cache',
        JSON.stringify(pending.slice(0, 14)));
    } catch (_) {}
  };
  if (window.requestIdleCallback) requestIdleCallback(run, { timeout: 1500 });
  else setTimeout(run, 80);
}

async function loadHomeCatalogsInner(force, gen) {
  if (force) Stremio.clearCaches();
  const entries = getCatalogEntries().filter((e) => !e.cs3).slice(0, 14);
  const hasCs3 = typeof Cs3 !== 'undefined' && Cs3.installed().length > 0;
  // Home already painted (rows or empty state): this is a
  // refresh, not a first load. The page stays exactly as it
  // is; only the refresh button at the end of the Movies /
  // TV Shows / Categories row spins, and the new rows
  // swap in place when fetching finishes (KING 2026-12-23).
  const inPlace = tab === 'home' && !!$('#homeRowsWrap');
  if (!entries.length && !hasCs3) {
    homeRows = [];
    heroItems = [];
    catalogRefreshing = false;
    if (tab === 'home' && !updateHomeRowsInPlace()) renderHomeShell(false);
    return;
  }
  setCatalogRefreshing(true);
  // Skeleton only on a truly empty first load; a painted
  // home (cached rows included) is never wiped by refresh.
  if (!inPlace && !homeRows.length) renderHomeShell(true);
  // CS3 catalog fetch starts NOW, in parallel with Stremio —
  // it used to start only after every addon catalog settled,
  // so CS3 rows (and the final re-render) landed seconds late.
  let cs3FreshRows = null;
  // Declared before the CS3 fetch starts: joining an
  // in-flight fetch replays streamed rows synchronously.
  let publishPartial = () => {};
  const cs3Promise = hasCs3
    ? Cs3.homeRows((rows) => {
        // Live CS3 rows (KING 2026-12-23): each catalog
        // section paints as it lands, install/refresh no
        // longer waits for the slowest section to show
        // anything.
        if (gen !== homeLoadGen) return;
        cs3FreshRows = rows;
        publishPartial();
      }, force).catch(() => [])
    : Promise.resolve([]);
  cs3Promise.then((rows) => { cs3FreshRows = rows; publishPartial(); });

  // Slow data: render each catalog row as it arrives instead of
  // waiting for the slowest addon before showing anything.
  const partialRows = new Array(entries.length).fill(null);
  let publishTimer = 0;
  let lastPublishAt = 0;
  let lastPublishSig = '';
  const publishPartialNow = () => {
    if (gen !== homeLoadGen) return;
    const stremioPart = partialRows.filter((r) => r && r.items.length);
    const cs3Part = filterCs3HomeRows(
      cs3FreshRows && cs3FreshRows.length
        ? cs3FreshRows
        : ((typeof Cs3 !== 'undefined' && Cs3.cachedHomeRows)
          ? Cs3.cachedHomeRows() : []));
    if (!stremioPart.length && !cs3Part.length) return;
    // Live merge (KING 2026-12-23): refresh over a painted
    // home used to collect every row quietly and swap once
    // at the very end, so after install/refresh nothing
    // changed on screen until the slowest catalog settled.
    // Now arrived rows paint at once, merged over the rows
    // already shown: a row that has not re-arrived yet stays
    // put (no flicker, no scroll jump), a new row (fresh
    // install) appears in its group as soon as it lands, and
    // the final swap below stays authoritative for rows that
    // truly went away.
    const mergeGroup = (existing, arrived) => {
      if (!arrived.length) return existing;
      const arrivedByKey = new Map(arrived.map((r) => [r.key, r]));
      const merged = existing.map((r) => arrivedByKey.get(r.key) || r);
      const seen = new Set(existing.map((r) => r.key));
      for (const r of arrived) {
        if (!seen.has(r.key)) merged.push(r);
      }
      return merged;
    };
    const hadRows = homeRows.length > 0;
    // A fresh install / provider switch brings a different
    // plugin/provider than the rows on screen: those old rows
    // are not "not yet re-arrived", they are gone — replace
    // the group instead of mixing two catalogs live.
    // Rows painted under a previous Movies/TV/genre pick are
    // not "not yet re-arrived" either: filter the existing
    // set by the current pick before merging, or a mode
    // switch would show the wrong mode live until the end.
    const existingStremio = homeRows.filter((r) => !r.cs3)
      .filter((r) => !mode || r.type === mode || r.type === 'mixed')
      .filter((r) => !selectedGenre || r.genre === selectedGenre ||
        (r.items.length && r.items.every((m) =>
          Array.isArray(m.genres) && m.genres.some((g) =>
            String(g).toLowerCase() === selectedGenre.toLowerCase()))))
      .map((r) => (mode && r.type === 'mixed'
        ? { ...r, items: r.items.filter((m) => m.type === mode) }
        : r))
      .filter((r) => r.items.length);
    let existingCs3 = filterCs3HomeRows(homeRows.filter((r) => r.cs3));
    if (cs3Part.length && existingCs3.length) {
      const arrivedOwners = new Set(cs3Part.map((r) =>
        r.cs3Plugin + '|' + r.cs3Provider));
      if (!existingCs3.some((r) =>
        arrivedOwners.has(r.cs3Plugin + '|' + r.cs3Provider))) {
        existingCs3 = [];
      }
    }
    const nextRows = [
      ...mergeGroup(existingStremio, stremioPart),
      ...mergeGroup(existingCs3, cs3Part),
    ];
    if (!nextRows.length) return;
    // Same rows as last paint: no rebuild. The first item id
    // is in the sig so a row whose titles changed under the
    // same count still repaints live.
    const sig = nextRows.map((r, i) => r.key + '=' + homeRowSig(r, i)).join('|');
    if (sig === lastPublishSig) return;
    lastPublishSig = sig;
    lastPublishAt = Date.now();
    homeRows = nextRows;
    if (stremioPart.length) queueHomeCacheWrite(stremioPart);
    // Hero stays put while rows stream in over a painted
    // home; it recomputes once at the final swap. Only a
    // first paint (nothing shown yet) sets it live.
    if (!hadRows) setHeroFromRows(homeRows);
    if (tab === 'home' && !updateHomeRowsInPlace()) renderHomeShell(false);
  };
  // Merge fast-arriving catalogs into one render, at most
  // ~2-3 paints/sec while loading; first row shows at once.
  publishPartial = () => {
    clearTimeout(publishTimer);
    const wait = Math.max(150, 400 - (Date.now() - lastPublishAt));
    publishTimer = setTimeout(publishPartialNow, lastPublishAt ? wait : 0);
  };
  const results = await Promise.allSettled(
    entries.map(async ({ addon, cat }, entryIdx) => {
      const canGenre = selectedGenre && Stremio.hasGenreExtra(cat);
      const extraObj = canGenre ? { genre: selectedGenre } : null;
      let items = await Stremio.fetchCatalog(addon, cat.type, cat.id, extraObj, !force);
      if (selectedGenre && !canGenre) {
        const gLow = selectedGenre.toLowerCase();
        items = items.filter((m) => Array.isArray(m.genres) && m.genres.some((g) => String(g).toLowerCase() === gLow));
      }
      const niceName = cat.name || cat.id;
      const row = {
        key: catalogKey(addon, cat),
        title: selectedGenre ? `${niceName} · ${selectedGenre}` : niceName,
        addonName: addon.name,
        addonUrl: addon.url,
        type: cat.type,
        catalogId: cat.id,
        genre: canGenre ? selectedGenre : '',
        hasSkip: (cat.extraSupported || []).includes('skip') || (cat.extra || []).some((e) => e && e.name === 'skip'),
        items,
      };
      partialRows[entryIdx] = row;
      publishPartial();
      return row;
    }),
  );

  if (gen !== homeLoadGen) return;
  clearTimeout(publishTimer);
  const stremioRows = results
    .filter((r) => r.status === 'fulfilled' && r.value.items.length)
    .map((r) => r.value);
  // CS3 rows in one list with addon rows: Catalog
  // Manager hidden/order, Movies/TV mode and genre filter
  // apply the same to all (KING 2026-12-22). The CS3 fetch
  // already ran in parallel above; this only joins it.
  let visibleCs3 = [];
  try {
    // Always join the complete CS3 set for the final swap:
    // cs3FreshRows may still be a live partial subset, and
    // finalising on it stopped the spin early with sections
    // missing (late sections then merged over a "final"
    // home, rows that truly went away stayed). Partials
    // already painted live above, so waiting here only
    // holds the spin, not the catalog.
    const cs3Rows = await cs3Promise;
    if (gen !== homeLoadGen) return;
    visibleCs3 = filterCs3HomeRows(cs3Rows || []);
  } catch (_) {}
  const order = Array.isArray(S.catalogPrefs?.order) ? S.catalogPrefs.order : [];
  const orderIdx = new Map(order.map((k, i) => [k, i]));
  const byManagerOrder = (a, b) =>
    (orderIdx.has(a.key) ? orderIdx.get(a.key) : 100000) -
    (orderIdx.has(b.key) ? orderIdx.get(b.key) : 100000);
  homeRows = [
    ...stremioRows.sort(byManagerOrder).slice(0, 14),
    ...visibleCs3.slice(0, 14),
  ];

  // Metadata prefetch (KING 2026-12-22 slow): fetch the
  // first home titles' metadata in background, instant open.
  // Round-robin across rows (KING 2026-12-23 CS3 metadata
  // late): Stremio rows sit above CS3 rows, so a flat
  // first-96 slice was all Stremio and CS3 metadata was
  // never prefetched at all. Every row's head titles now
  // get in, CS3 included.
  // Idle + capped concurrency: firing 96 metadata races at
  // 30ms stagger while rows/images load starved the main
  // thread and the network (home lag, KING 2026-12-23).
  // Hero titles go first (their logos), then round-robin.
  const startPrefetch = () => {
    if (gen !== homeLoadGen) return;
    const seenPf = new Set();
    const pfItems = [];
    for (const m of heroItems) {
      const k = itemKey(m);
      if (!seenPf.has(k)) { seenPf.add(k); pfItems.push(m); }
    }
    for (let idx = 0; pfItems.length < 96; idx++) {
      let added = false;
      for (const row of homeRows) {
        const m = row.items[idx];
        if (!m) continue;
        added = true;
        const k = itemKey(m);
        if (seenPf.has(k)) continue;
        seenPf.add(k);
        pfItems.push(m);
        if (pfItems.length >= 96) break;
      }
      if (!added) break;
    }
    let cs3Pf = 0;
    const queue = pfItems.map((m) => {
      const warmDetail = !!m.cs3Plugin && cs3Pf < 12;
      if (warmDetail) cs3Pf++;
      return { m, warmDetail };
    });
    let running = 0;
    // CS3 detail warming has its own small cap: a slow native
    // series load used to hold a metadata slot until it
    // finished, so later titles' metadata never prefetched
    // before the tap (KING 2026-12-23).
    let detailRunning = 0;
    const detailQueue = [];
    // While a details page is open, starting new prefetch
    // races only competes with that title's own metadata
    // for network/native threads. Same while home is
    // actively scrolling (KING 2026-12-24 home lag): 4
    // metadata races + 2 CS3 detail warms starting mid-fling
    // stole frames from scroll and poster decode. Pause new
    // starts (running ones finish), resume on close/stop.
    let pfResumeTimer = 0;
    const pfPaused = () => tab !== 'home' ||
      !!document.querySelector('.layer.detail, .layer.page, .layer.streamSheet, .layer.playLoading, .layer.smartStreamsSheet') ||
      performance.now() - homeLastScrollAt < 400;
    const pfResumeSoon = () => {
      if (pfResumeTimer) return;
      pfResumeTimer = setTimeout(() => {
        pfResumeTimer = 0; pumpDetail(); pump();
      }, 800);
    };
    const pumpDetail = () => {
      while (detailRunning < 2 && detailQueue.length) {
        if (gen !== homeLoadGen || playerOpen) { detailQueue.length = 0; return; }
        if (tab !== 'home') { detailQueue.length = 0; return; }
        if (pfPaused()) { pfResumeSoon(); return; }
        const m = detailQueue.shift();
        detailRunning++;
        Cs3.loadDetail(m, false, null, { prefetch: true }).catch(() => null)
          .then(() => { detailRunning--; pumpDetail(); });
      }
    };
    const pump = () => {
      while (running < 4 && queue.length) {
        if (gen !== homeLoadGen || playerOpen) { queue.length = 0; return; }
        if (pfPaused()) { pfResumeSoon(); return; }
        const { m } = queue.shift();
        running++;
        const pfYear = Number(m.year) || Number(String(m.releaseInfo || '').slice(0, 4)) || Stremio.yearHint(m.name);
        const metaP = Stremio.fetchMeta(S.addons.filter((a) => a.enabled !== false), m.type || 'movie', m.id, m.name,
          m.cs3Plugin ? { strict: true, year: pfYear } : undefined).catch(() => null);
        // Hero logo lands as soon as its meta does.
        metaP.then((meta) => {
          if (meta?.logo && !m.logo && heroItems.includes(m)) enrichHeroLogos();
        });
        metaP.then(() => { running--; pump(); });
      }
    };
    // Cache CS3 details in background too (first 12 CS3
    // titles), so details open instantly. Warming starts at
    // once under its own cap: it used to be enqueued only
    // when the title reached a metadata slot, so a CS3 title
    // behind slow Stremio metas warmed minutes late. Its
    // metadata fetch dedupes with the prefetch fetch below.
    for (const { m, warmDetail } of queue) {
      if (warmDetail) detailQueue.push(m);
    }
    pumpDetail();
    pump();
  };
  if (window.requestIdleCallback) requestIdleCallback(startPrefetch, { timeout: 1500 });
  else setTimeout(startPrefetch, 600);

  setHeroFromRows(homeRows);
  queueHomeCacheWrite(stremioRows);
  catalogRefreshing = false;
  const finalSig = homeRows.map((r, i) => r.key + '=' + homeRowSig(r, i)).join('|');
  if (tab === 'home' && inPlace) {
    if (!updateHomeRowsInPlace()) renderHomeShell(false);
  } else if (tab === 'home' && finalSig !== lastPublishSig) {
    renderHomeShell(false);
  } else if (tab === 'home') {
    // Same rows already painted; just stop the spin if a
    // tab switch back painted it during the load.
    const chips = $('#main .chips');
    if (chips && chips.querySelector('[data-do]')) chips.outerHTML = homeChipsHtml();
    enrichHeroLogos();
    enrichCustomPosters();
  }
}

// CS3 plugin/provider switch (KING 2026-12-23 smoother/
// faster): only the CS3 rows change, so Stremio catalogs are
// not refetched and their rows/posters stay untouched in the
// DOM — no whole-home rebuild, no flicker, scroll stays.
// Cached rows for the picked provider paint in the same
// frame the sheet closes; fresh rows swap in behind, and
// only if they actually differ from what is already shown.
async function switchCs3Home() {
  const switchStartedAt = Date.now();
  appLog('CATALOG', 'cs3 home switch start');
  syncHomeCs3SearchBar();
  const wasHome = tab === 'home';
  tab = 'home';
  if (!wasHome) renderDock();
  const gen = ++homeLoadGen;
  const stremioRows = homeRows.filter((r) => !r.cs3);
  const cached = (typeof Cs3 !== 'undefined' && Cs3.cachedHomeRows)
    ? Cs3.cachedHomeRows() : [];
  if (!stremioRows.length && !cached.length && !$('#homeRowsWrap')) {
    loadHomeCatalogs(false);
    return;
  }
  setCatalogRefreshing(true);
  let paintedSig = '';
  const paint = (cs3Rows, spin, live = false) => {
    if (gen !== homeLoadGen) return;
    let visible = filterCs3HomeRows(cs3Rows || []);
    if (live && visible.length) {
      // A live chunk is a subset of the catalog: merge it
      // over the same provider's rows already shown (cached
      // paint) instead of dropping the sections that have
      // not re-landed yet. The final paint stays whole.
      const owners = new Set(visible.map((r) =>
        r.cs3Plugin + '|' + r.cs3Provider));
      const existing = homeRows.filter((r) => r.cs3 &&
        owners.has(r.cs3Plugin + '|' + r.cs3Provider));
      if (existing.length) {
        const byKey = new Map(visible.map((r) => [r.key, r]));
        const merged = existing.map((r) => byKey.get(r.key) || r);
        const seen = new Set(existing.map((r) => r.key));
        for (const r of visible) {
          if (!seen.has(r.key)) merged.push(r);
        }
        visible = merged;
      }
    }
    const sig = visible.map((r, i) =>
      r.key + '=' + homeRowSig(r, stremioRows.length + i)).join('|');
    catalogRefreshing = spin;
    if (sig === paintedSig) {
      const chips = $('#main .chips');
      if (chips && chips.querySelector('[data-do]')) chips.outerHTML = homeChipsHtml();
      return;
    }
    paintedSig = sig;
    homeRows = [...stremioRows, ...visible];
    setHeroFromRows(homeRows);
    // User moved to another tab mid-fetch: keep the data,
    // paint nothing — returning home renders it then.
    if (tab !== 'home') return;
    const wrap = $('#homeRowsWrap');
    const chips = $('#main .chips');
    if (wrap && chips && (stremioRows.length || visible.length) &&
        !wrap.querySelector('.mid')) {
      syncHeroInPlace(chips);
      chips.outerHTML = homeChipsHtml();
      syncHomeRowsInPlace();
      enrichHeroLogos();
    } else if (!updateHomeRowsInPlace()) {
      renderHomeShell(false);
    }
  };
  if (cached.length) paint(cached, true);
  else if (!$('#homeRowsWrap')) renderHomeShell(false);
  try {
    // Live sections paint as they land (KING 2026-12-23),
    // spin stays on until the complete set arrives.
    const fresh = await Cs3.homeRows((rows) => {
      if (gen === homeLoadGen) paint(rows, true, true);
    });
    if (gen === homeLoadGen) {
      appLog('CATALOG', 'cs3 home switch done rows=' +
        (fresh?.length || 0) + ' ms=' + (Date.now() - switchStartedAt));
      paint(fresh, false);
      // An empty catalog with no word looked like loading
      // forever; say it failed so refresh is the next tap.
      if (!fresh?.length) notify('Catalog failed to load');
    }
  } catch (e) {
    appLog('CATALOG', 'cs3 home switch fail ms=' +
      (Date.now() - switchStartedAt) + ' ' + ((e && e.message) || e));
    if (gen === homeLoadGen) setCatalogRefreshing(false);
  }
}

// ---------------------------------------------------------------------------
// Search Screen — Live across ALL enabled Stremio search catalogs
// ---------------------------------------------------------------------------
function searchHistory() {
  try { return JSON.parse(localStorage.getItem('strembox_search_history') || '[]'); } catch (_) { return []; }
}
function saveSearchHistory(q) {
  const clean = String(q || '').trim();
  if (clean.length < 2) return;
  const list = [clean, ...searchHistory().filter((x) => x.toLowerCase() !== clean.toLowerCase())].slice(0, 12);
  try { localStorage.setItem('strembox_search_history', JSON.stringify(list)); } catch (_) {}
}
function renderSearch() {
  clearInterval(heroTimer);
  const searchReRender = $('#main .view')?.dataset.view === 'search';
  $('#main').innerHTML = `<div class="view scroll${searchReRender ? ' noEnter' : ''}" data-view="search">
    <header class="bar"><h1 class="flex">Search</h1>${tool('settings', 'settings', 'Settings')}</header>
    <div class="searchBar">
      ${icon('search', 20)}
      <input id="searchInput" type="search" placeholder="Search movies & series…" autocomplete="off" />
      <button type="button" id="searchClear" aria-label="Clear" hidden>${icon('close', 18)}</button>
    </div>
    <div id="searchResults" class="pad">${searchHistoryHtml()}</div>
    <div style="height:calc(var(--dock) + 28px)"></div>
  </div>`;

  const inp = $('#searchInput');
  const clr = $('#searchClear');
  wireSearchHistory(inp);
  inp.addEventListener('input', () => {
    const q = inp.value.trim();
    clr.hidden = !q;
    clearTimeout(searchTimer);
    if (!q) {
      $('#searchResults').innerHTML = searchHistoryHtml();
      wireSearchHistory(inp);
      return;
    }
    searchTimer = setTimeout(() => runSearch(q), 340);
  });
  clr.addEventListener('click', () => {
    inp.value = '';
    clr.hidden = true;
    clearTimeout(searchTimer);
    $('#searchResults').innerHTML = searchHistoryHtml();
    wireSearchHistory(inp);
    inp.focus();
  });
}

function searchHistoryHtml() {
  const list = searchHistory();
  if (!list.length) {
    return `<div class="mid" style="padding:70px 0;text-align:center;color:var(--dim);">${icon('search', 36)}<p style="margin-top:10px;">Search directly from your installed Stremio addons.</p></div>`;
  }
  return `<div style="display:flex;justify-content:space-between;align-items:center;margin:6px 0 10px;">
      <strong>Recent searches</strong>
      <button type="button" id="searchHistClear" style="color:var(--red);font-weight:700;">Clear</button>
    </div>
    ${list.map((q) => `<button type="button" class="setting searchHistItem" data-q="${html(q)}" style="width:100%;">${icon('search', 20)}<span class="flex">${html(q)}</span></button>`).join('')}`;
}
function wireSearchHistory(inp) {
  $$('.searchHistItem').forEach((b) => b.addEventListener('click', () => {
    inp.value = b.dataset.q || '';
    inp.dispatchEvent(new Event('input'));
  }));
  $('#searchHistClear')?.addEventListener('click', () => {
    try { localStorage.removeItem('strembox_search_history'); } catch (_) {}
    $('#searchResults').innerHTML = searchHistoryHtml();
  });
}

// Search dedupe (KING 2026-12-23): the same title arrives once
// per addon catalog and once per CS3 plugin/provider, each with
// a different id (tt..., tmdb:..., cs3:plugin:provider:url), so
// type:id alone showed "Dark" five times. One card per title:
// same IMDb id, or same cleaned title + type with a compatible
// year (unknown year joins, season year joins on the same
// poster), is one title. Same name with a clearly different
// year and poster (Dune 1984 vs 2021) stays separate. The
// richest copy wins (IMDb id, year, poster), missing fields
// fill in from the duplicates. UI search only: CS3 cross-link
// search keeps every plugin, links need all of them.
function searchTitleKey(name) {
  let out = String(name || '').toLowerCase()
    .normalize('NFD').replace(/[\u0300-\u036f]/g, '')
    .replace(/&/g, ' and ').replace(/[^a-z0-9]+/g, ' ').trim();
  const tag = /\s+(19|20)\d{2}$|\s+season\s*\d+$|\s+s\d{1,2}(e\d{1,3})?$|\s+(hindi|dubbed|dual audio|multi audio|english|web dl|webrip|hdrip|bluray|brrip|dvdrip|hdtv|camrip|4k|uhd|2160p|1080p|720p|480p|360p|hdr|hevc|x264|x265|complete|full movie)$/;
  while (tag.test(out)) out = out.replace(tag, '').trim();
  return out.replace(/^(the|a|an)\s+/, '') || out;
}
function dedupeSearchItems(list) {
  const groups = [];
  const byId = new Map();
  const byImdb = new Map();
  const posterKeyOf = (m) => {
    try {
      const base = new URL(String(m.poster || '')).pathname.split('/').pop().toLowerCase();
      return base.length >= 8 && !/^(img|image|poster|default|placeholder)\./.test(base) ? base : '';
    } catch (_) { return ''; }
  };
  for (const { m, rank } of list) {
    const type = m.type === 'series' || m.type === 'tv' ? 'series' : 'movie';
    const title = searchTitleKey(m.name);
    let year = Number(m.year) || Number(String(m.releaseInfo || '').match(/(19|20)\d{2}/)?.[0]) || 0;
    if (!year && typeof Stremio !== 'undefined' && Stremio.yearHint) year = Stremio.yearHint(m.name) || 0;
    if (year < 1900 || year > 2100) year = 0;
    const imdb = extractImdbId(`${m.id || ''} ${m.imdb_id || ''} ${m.imdbId || ''}`);
    const posterKey = posterKeyOf(m);
    const score = (imdb ? 4 : 0) + (year ? 2 : 0) + (m.poster ? 1 : 0) +
      (String(m.id || '').startsWith('cs3:') ? 0 : 1);
    let g = byId.get(`${type}:${m.id}`) || (imdb ? byImdb.get(imdb) : null);
    if (!g && title) {
      g = groups.find((x) => x.title === title &&
        ((x.type === type &&
          (!year || !x.year || Math.abs(year - x.year) <= 1 ||
            (posterKey && posterKey === x.posterKey))) ||
          (posterKey && posterKey === x.posterKey &&
            (!year || !x.year || Math.abs(year - x.year) <= 1))));
    }
    if (!g) {
      g = { m: { ...m }, rank, title, type, year, imdb, posterKey, score };
      groups.push(g);
    } else {
      g.rank = Math.min(g.rank, rank);
      if (score > g.score) {
        const old = g.m;
        g.m = { ...m };
        if (old._customPoster && old.poster && !(m._customPoster && m.poster)) {
          g.m.poster = old.poster;
          g.m._customPoster = true;
        }
        for (const f of ['poster', 'background', 'logo', 'releaseInfo', 'imdbRating', 'description']) {
          if (!g.m[f] && old[f]) g.m[f] = old[f];
        }
        g.score = score;
        g.type = type;
      } else {
        if (m._customPoster && m.poster && !g.m._customPoster) {
          g.m.poster = m.poster;
          g.m._customPoster = true;
        }
        for (const f of ['poster', 'background', 'logo', 'releaseInfo', 'imdbRating', 'description']) {
          if (!g.m[f] && m[f]) g.m[f] = m[f];
        }
      }
      if (!g.year && year) g.year = year;
      if (!g.imdb && imdb) g.imdb = imdb;
      if (!g.posterKey && posterKey) g.posterKey = posterKey;
    }
    byId.set(`${type}:${m.id}`, g);
    if (imdb) byImdb.set(imdb, g);
  }
  return groups.map(({ m, rank }) => ({ m, rank }));
}

async function runSearch(query) {
  const searchStartedAt = Date.now();
  saveSearchHistory(query);
  const box = $('#searchResults');
  if (!box) return;
  const targets = [];
  const seenTargets = new Set();
  for (const addon of S.addons) {
    if (addon.enabled === false) continue;
    for (const c of (addon.catalogs || [])) {
      if (!c || !c.type || !c.id || !Stremio.hasSearchExtra(c)) continue;
      const k = catalogKey(addon, c);
      if (seenTargets.has(k)) continue;
      seenTargets.add(k);
      targets.push({ addon, cat: c });
    }
  }
  appLog('SEARCH', 'tab "' + query + '" addonTargets=' + targets.length +
    ' cs3Plugins=' + Cs3.installed().length);
  if (!targets.length && !Cs3.installed().length) {
    appLog('SEARCH', 'tab no search source');
    box.innerHTML = `<p style="color:var(--dim);text-align:center;padding:40px 0;">No search-capable addons or CS3 plugins enabled.</p>`;
    return;
  }
  if (!Array.isArray(S.history)) S.history = [];
  if (!S.pauseHistory) {
    S.history = [query, ...S.history.filter((h) => h !== query)].slice(0, 30);
    saveSoon();
  }
  box.innerHTML = `<div class="streamLoading">${spin}<small>Searching "${html(query)}"…</small></div>`;
  // Movies + series combined, only titles matching the typed
  // text, best match first (KING 2026-12-22). Partial paint:
  // each source paints as it lands; a slow CS3/addon search
  // must not hold back results already in.
  // Accent-fold too: "amelie" must match "Amélie" instead of
  // the CS3/addon result being filtered out as a non-match.
  const norm = (x) => String(x || '').toLowerCase()
    .normalize('NFD').replace(/[\u0300-\u036f]/g, '')
    .replace(/[^a-z0-9]+/g, ' ').trim();
  const q = norm(query);
  const words = q.split(' ').filter(Boolean);
  const found = [];
  let pending = targets.length + 1;
  let lastSig = '';
  let paintedOnce = false;
  const paint = () => {
    if ($('#searchInput')?.value.trim() !== query || !box.isConnected) return;
    const all = dedupeSearchItems(found);
    all.sort((a, b) => a.rank - b.rank);
    // Pending is not part of the grid signature: a source
    // finishing with no new titles used to rebuild the whole
    // grid, replaying card entrances and blinking posters.
    const sig = all.map(({ m }) => itemKey(m) + '|' + (m.poster || '')).join(',');
    if (sig === lastSig) {
      const foot = $('#searchMoreFoot', box);
      if (foot) foot.hidden = pending <= 0;
      return;
    }
    lastSig = sig;
    if (!all.length) {
      box.innerHTML = pending > 0
        ? `<div class="streamLoading">${spin}<small>Searching "${html(query)}"…</small></div>`
        : `<p style="color:var(--dim);text-align:center;padding:40px 0;">No results found for "${html(query)}".</p>`;
      return;
    }
    box.innerHTML = `<div class="grid${paintedOnce ? ' noEnter' : ''}">${all.map(({ m }) => posterCard(m)).join('')}</div>` +
      `<div class="streamLoading" id="searchMoreFoot" ${pending > 0 ? '' : 'hidden'}>${spin}<small>Searching more…</small></div>`;
    paintedOnce = true;
  };
  const paintSoon = rafCoalesce(paint);
  const addItems = (items, customPoster = false) => {
    for (const raw of items || []) {
      const m = customPoster && raw?.poster ? { ...raw, _customPoster: true } : raw;
      const name = norm(m.name);
      // Year in the query ("dune 2021") matches the result's
      // year field; the title alone rarely carries it, so the
      // word filter dropped exactly the title searched for.
      const hay = name + ' ' + norm(m.year || m.releaseInfo || '');
      if (!words.every((w) => hay.includes(w))) continue;
      const rank = name === q ? 0 : name.startsWith(q) ? 1 : name.includes(q) ? 2 : 3;
      found.push({ m, rank });
    }
  };
  await Promise.allSettled([
    ...targets.map(({ addon, cat }) => Stremio.fetchCatalog(addon, cat.type, cat.id, { search: query }, true)
      .then((items) => { addItems(items, Stremio.hasCustomMetaAddon([addon])); })
      .catch(() => {})
      .finally(() => { pending--; paintSoon(); })),
    Cs3.searchAll(query)
      .then((items) => { addItems(items); })
      .catch(() => {})
      .finally(() => { pending--; paintSoon(); }),
  ]);
  appLog('SEARCH', 'tab done "' + query + '" items=' +
    dedupeSearchItems(found).length + ' ms=' +
    (Date.now() - searchStartedAt));
  paint();
}

// ---------------------------------------------------------------------------
// New & Hot Feed (TMDB upcoming / trending, Cinemeta fallback)
// ---------------------------------------------------------------------------
let nhMode = 'coming';
let nhGen = 0;
function formatNhDate(dateStr, idx, isRank) {
  if (isRank) {
    return `<span class="nhMonth">TOP</span><span class="nhDay">${String(idx + 1).padStart(2, '0')}</span>`;
  }
  if (!dateStr || !/^\d{4}-\d{2}-\d{2}/.test(dateStr)) {
    return `<span class="nhMonth">NEW</span><span class="nhDay">${String(idx + 1).padStart(2, '0')}</span>`;
  }
  const months = ['JAN', 'FEB', 'MAR', 'APR', 'MAY', 'JUN', 'JUL', 'AUG', 'SEP', 'OCT', 'NOV', 'DEC'];
  const m = Number(dateStr.slice(5, 7)) - 1;
  const d = dateStr.slice(8, 10);
  return `<span class="nhMonth">${months[m] || 'NEW'}</span><span class="nhDay">${html(d)}</span>`;
}
async function renderNewAndHot() {
  clearInterval(heroTimer);
  const gen = ++nhGen;
  const modeNow = nhMode;
  const reRender = $('#main .view')?.dataset.view === 'hot';
  $('#main').innerHTML = `<div class="view scroll${reRender ? ' noEnter' : ''}" data-view="hot">
    <header class="bar"><h1 class="flex">New &amp; Hot</h1>${tool('search', 'tab', 'Search', 'search')}</header>
    <div class="nhPills">
      <button type="button" class="nhPill${modeNow === 'coming' ? ' on' : ''}" data-do="nhMode" data-key="coming">Coming Soon</button>
      <button type="button" class="nhPill${modeNow === 'watching' ? ' on' : ''}" data-do="nhMode" data-key="watching">Everyone&#39;s Watching</button>
    </div>
    <div class="nhFeed" id="nhFeed">
      <div class="streamLoading">${spin}<small>Loading ${modeNow === 'watching' ? 'trending' : 'upcoming'} titles…</small></div>
    </div>
    <div style="height:calc(var(--dock) + 28px)"></div>
  </div>`;
  let items = [];
  try {
    items = await Stremio.tmdbNewAndHot(modeNow);
  } catch (_) {}
  if (!items.length) {
    const cin = S.addons.find((a) => a.id === 'com.linvo.cinemeta') || Stremio.DEFAULT_CINEMETA;
    const catId = modeNow === 'watching' ? 'top' : 'year';
    const [mv, tv] = await Promise.allSettled([
      Stremio.fetchCatalog(cin, 'movie', catId, null, true),
      Stremio.fetchCatalog(cin, 'series', catId, null, true),
    ]);
    items = [
      ...(mv.status === 'fulfilled' ? mv.value.slice(0, 12) : []),
      ...(tv.status === 'fulfilled' ? tv.value.slice(0, 12) : []),
    ];
  }
  if (gen !== nhGen || tab !== 'hot') return;
  const feed = $('#nhFeed');
  if (!feed) return;
  if (!items.length) {
    feed.innerHTML = `<p style="color:var(--dim);text-align:center;padding:48px 16px;">Could not load New &amp; Hot right now.</p>`;
    return;
  }
  feed.innerHTML = items.map((m, idx) => {
    rememberItem(m);
    const k = itemKey(m);
    const saved = isSaved(k);
    const imgSrc = m.background || m.poster || '';
    const genres = Array.isArray(m.genres) && m.genres.length
      ? m.genres.slice(0, 3).map((g) => html(g)).join('<span class="nhDot">•</span>')
      : (m.type === 'series' ? 'Series' : 'Movie') + (m.releaseInfo ? `<span class="nhDot">•</span>${html(m.releaseInfo)}` : '');
    return `<article class="nhRow">
      <div class="nhDate">${formatNhDate(m.releaseDate, idx, modeNow === 'watching')}</div>
      <div class="nhBody">
        <button type="button" class="nhThumb" data-do="detail" data-key="${html(k)}" aria-label="${html(m.name)}">
          ${imgSrc ? `<img src="${html(imgSrc)}" alt="${html(m.name)}" loading="lazy" decoding="async" data-img-kind="bg">` : ''}
          <span class="nhThumbShade"></span>
          ${m.imdbRating ? `<span class="nhBadge">&#9733; ${html(m.imdbRating)}</span>` : ''}
          <span class="nhThumbTitle">${html(m.name)}</span>
        </button>
        <div class="nhHeadRow">
          <div class="nhTitle">${html(m.name)}</div>
          <div class="nhActs">
            <button type="button" class="nhActBtn${saved ? ' on' : ''}" data-do="toggleSave" data-key="${html(k)}">${icon(saved ? 'tick' : 'plus', 20)}<span>My List</span></button>
            <button type="button" class="nhActBtn" data-do="detail" data-key="${html(k)}">${icon('info', 20)}<span>Info</span></button>
          </div>
        </div>
        ${m.description ? `<p class="nhDesc">${html(m.description)}</p>` : ''}
        <div class="nhGenres">${genres}</div>
      </div>
    </article>`;
  }).join('');
}

// ---------------------------------------------------------------------------
// Library (My List + Continue Watching)
// ---------------------------------------------------------------------------
function renderLibrary() {
  clearInterval(heroTimer);
  refreshProgress();
  const cwHtml = renderContinueRow();
  const savedHtml = S.saved.length
    ? `<h2 class="sub">My List (${S.saved.length})</h2><div class="grid">${S.saved.map((m) => posterCard(m)).join('')}</div>`
    : `<div class="mid" style="padding:70px 0;text-align:center;color:var(--dim);">${icon('list', 38)}<p style="margin-top:10px;">Titles you add to My List appear here.</p></div>`;

  const libReRender = $('#main .view')?.dataset.view === 'mine';
  $('#main').innerHTML = `<div class="view scroll${libReRender ? ' noEnter' : ''}" data-view="mine">
    <header class="bar"><h1 class="flex">My List</h1>${tool('settings', 'settings', 'Settings')}</header>
    ${cwHtml}
    <div class="pad">${savedHtml}</div>
    <div style="height:calc(var(--dock) + 28px)"></div>
  </div>`;
}

// ---------------------------------------------------------------------------
// Detail Page (.layer.detail) — Reference layout:
// Full-bleed backdrop, floating v / ••• buttons, bold title,
// year · runtime · ★ rating · [HD] · CC, plain genre • dots,
// full-width crisp WHITE Play button, overview, Cast / Directed by,
// 4-action bar (My List | Like | Mark watched | Share),
// red-underlined tabs: [Episodes] | More Like This | Details
// ---------------------------------------------------------------------------
function getSimilarItems(meta) {
  const genres = new Set((meta.genres || []).map((g) => String(g).toLowerCase()));
  const pool = homeRows.flatMap((r) => r.items).filter((m) => m.id !== meta.id);
  const seen = new Set();
  const scored = [];
  for (const m of pool) {
    const k = itemKey(m);
    if (seen.has(k)) continue;
    seen.add(k);
    let sc = m.type === meta.type ? 2 : 0;
    if (Array.isArray(m.genres)) {
      for (const g of m.genres) if (genres.has(String(g).toLowerCase())) sc += 3;
    }
    scored.push({ m, sc });
  }
  scored.sort((a, b) => b.sc - a.sc);
  return scored.slice(0, 12).map((x) => x.m);
}

function formatMetaRow(m) {
  const year = m.releaseInfo ? String(m.releaseInfo).slice(0, 4) : (m.year ? String(m.year) : '');
  const rt = m.runtime || '';
  const rating = m.imdbRating ? `<span class="dtStar">${icon('star', 13, true)}${html(m.imdbRating)}</span>` : '';
  return [
    year ? `<span>${html(year)}</span>` : '',
    rt ? `<span>${html(rt)}</span>` : '',
    rating,
  ].filter(Boolean).join('');
}

function renderDetailTab(layer, meta, activeTab) {
  $$('.dtTabBtn', layer).forEach((b) => b.classList.toggle('on', b.dataset.dtab === activeTab));
  const pane = $('#dtTabPane', layer);
  if (!pane) return;
  // Same pane content: do not rebuild (episode thumbs and
  // scroll flickered when meta landed with identical data).
  const sig = activeTab + '|' + (meta._pending ? 'pending' : '') + '|' +
    (activeTab === 'episodes'
      // Episode fill (thumb/title/overview from metadata)
      // changes no id: ids alone kept the pane stale and
      // the fill never painted until a tab switch.
      ? (meta.videos || []).map((v) =>
          v.id + ':' + (v.thumbnail || '') + ':' +
          (v.title || v.name || '') + ':' + (v.overview || '').length).join(',')
      : activeTab === 'similar'
        ? (meta.recommendations || []).map((m) => itemKey(m)).join(',') +
          '|' + (meta.genres || []).join(',') + '|' + homeRows.length
        : [meta.releaseInfo, meta.runtime, meta.imdbRating,
           (meta.genres || []).join(','), (meta.cast || []).join(','),
           (meta.director || []).join(','), (meta.writer || []).join(','),
           meta.country || '', meta.imdbId || ''].join('|'));
  if (layer._dtTabSig === sig && pane.innerHTML) return;
  // Same tab re-painted because metadata landed: content swaps
  // in place, episode/card entrances must not replay. The
  // pane itself crossfades gently so the swap is not a flash.
  const repaint = layer._dtTabName === activeTab && !!pane.innerHTML;
  pane.classList.toggle('noEnter', layer._dtTabName === activeTab);
  pane.classList.remove('dtPaneFade');
  if (repaint) {
    void pane.offsetWidth;
    pane.classList.add('dtPaneFade');
  }
  layer._dtTabName = activeTab;
  layer._dtTabSig = sig;
  if (activeTab === 'episodes') {
    if (Array.isArray(meta.videos) && meta.videos.length) {
      pane.innerHTML = '<div id="dtEpisodes"></div>';
      renderEpisodes(layer, meta);
    } else if (meta._pending) {
      // Meta still loading: "No episodes" here was wrong.
      pane.innerHTML = `<div class="streamLoading">${spin}<small>Loading episodes…</small></div>`;
    } else {
      pane.innerHTML = '<p style="color:var(--dim);padding:16px 0;">No episodes found from installed meta addons.</p>';
    }
  } else if (activeTab === 'similar') {
    const sims = Array.isArray(meta.recommendations) && meta.recommendations.length
      ? meta.recommendations : getSimilarItems(meta);
    pane.innerHTML = sims.length
      ? `<div class="dtGrid3">${sims.map((m) => posterCard(m)).join('')}</div>`
      : '<p style="color:var(--dim);padding:16px 0;">No similar titles loaded yet.</p>';
  } else {
    const rows = [
      ['Type', meta.type === 'series' ? 'TV Series' : 'Movie'],
      ['Release', meta.releaseInfo || meta.year || '—'],
      ['Runtime', meta.runtime || '—'],
      ['IMDb Rating', meta.imdbRating ? `★ ${meta.imdbRating}` : '—'],
      ['Genres', Array.isArray(meta.genres) && meta.genres.length ? meta.genres.join(', ') : '—'],
      ['Cast', Array.isArray(meta.cast) && meta.cast.length ? meta.cast.join(', ') : '—'],
      ['Directed by', Array.isArray(meta.director) && meta.director.length ? meta.director.join(', ') : '—'],
      ['Writer', Array.isArray(meta.writer) && meta.writer.length ? meta.writer.join(', ') : '—'],
      ['Country', meta.country || '—'],
      ...(meta.cs3Provider ? [['Provider', meta.cs3Provider]] : []),
      ['IMDb ID', /^tt\d+$/.test(String(meta.imdbId || meta.id || '')) ? (meta.imdbId || meta.id) : '—'],
    ];
    pane.innerHTML = `<div class="dtInfoTable">${rows.map(([k, v]) => `<div class="dtInfoRow"><span>${html(k)}</span><span>${html(v)}</span></div>`).join('')}</div>`;
  }
}

let lastDetailOpen = { key: '', at: 0 };
function detailAlreadyOpen(key) {
  // Double tap stacked two detail layers for one title.
  const top = topLayer();
  if (top && top.classList.contains('detail') && top.dataset.detailKey === key) return true;
  const now = Date.now();
  if (lastDetailOpen.key === key && now - lastDetailOpen.at < 700) return true;
  lastDetailOpen = { key, at: now };
  return false;
}

async function openDetail(key, opts = {}) {
  if (detailAlreadyOpen(key)) return;
  let base = getItem(key);
  if (!base) return;
  appLog('DETAILS', 'open ' + (base.type || 'movie') + ' "' + String(base.name || '').slice(0, 60) + '"');
  if (base.cs3Plugin) { openCs3Detail(key, opts); return; }
  if (!S.pauseHistory) {
    if (!Array.isArray(S.history)) S.history = [];
    S.history = [base.name, ...S.history.filter((h) => h !== base.name)].slice(0, 30);
    saveSoon();
  }
  const type = base.type || 'movie';
  const id = base.id;
  // Player return (KING 2026-12-25): paint from the
  // persistent meta cache in the first frame and do not
  // refetch at all. First paint used to be the thin
  // catalog item with episodes "loading", then the meta
  // landed and everything repainted -- and a logo-less /
  // incomplete meta refetched over the network, so the
  // whole details page visibly loaded again.
  const returnCached = opts.fromPlayer
    ? Stremio.cachedMeta(type, id, base.name) : null;
  if (returnCached) {
    base = { ...base, ...returnCached, id, type,
      name: base.name || returnCached.name };
  }
  const { src: cover, imdb: coverImdb, fallbacks: coverFb } = resolveInitialImg(base.background, base.poster, `${id || ''} ${base.imdb_id || ''}`, 'bg');
  const saved = isSaved(key);
  const liked = isLiked(key);
  const watched = isWatched(key);
  const isSeries = type === 'series';
  const initialTab = isSeries ? 'episodes' : 'similar';
  let currentMeta = Object.assign({}, base, { _pending: !returnCached });

  const genreText = Array.isArray(base.genres) && base.genres.length
    ? base.genres.slice(0, 4).map(html).join(' &bull; ')
    : (isSeries ? 'TV Series' : 'Movie');

  const layer = document.createElement('section');
  layer.className = opts.fromPlayer ? 'layer detail fromPlayer' : 'layer detail';
  layer.dataset.detailKey = key;
  layer.innerHTML = `<div class="dtFloating">
      ${tool('back', 'closeLayer', 'Back', '', 'dtBack', 24)}
    </div>
    <div class="scroll">
      <div class="artTop">
        ${cover ? `<img alt="" fetchpriority="high" decoding="async" data-img-kind="bg" ${coverImdb ? `data-imdb="${html(coverImdb)}"` : ''}${imgFbAttr(coverFb)} src="${html(cover)}">` : ''}
        <div class="vignette"></div>
        <div class="dtTitleWrap">
          ${base.logo ? `<img class="dtLogo" alt="${html(base.name)}" data-title="${html(base.name)}" fetchpriority="high" decoding="async" data-img-kind="logo" src="${html(base.logo)}">` : `<h1 class="dtTitle">${html(base.name)}</h1>`}
        </div>
      </div>
      <div class="dtInfo">
        <div class="dtMetaLine" id="dtMetaLine">${formatMetaRow(base)}</div>
        <p class="dtGenreText" id="dtGenreText">${genreText}</p>
        ${btn('playTitle', 'Play', icon('play', 20, true) + '<span>Play</span>', 'dtPlayBtn', key)}
        <p class="dtOverview" id="dtDesc">${html(base.description || 'Loading details…')}</p>
        <div id="dtCreditsBox"></div>
        <div class="dtActionBar">
          ${btn('toggleSave', 'My List', icon(saved ? 'tick' : 'plus', 25) + '<span>My List</span>', 'dtActBtn' + (saved ? ' on' : ''), key)}
          ${btn('toggleLike', 'Like', icon('like', 24, liked) + '<span>Like</span>', 'dtActBtn' + (liked ? ' on' : ''), key)}
          ${btn('toggleWatched', 'Mark watched', icon('seen', 25, watched) + '<span>' + (watched ? 'Watched' : 'Mark watched') + '</span>', 'dtActBtn' + (watched ? ' on' : ''), key)}
          ${btn('shareTitle', 'Share', icon('share', 23) + '<span>Share</span>', 'dtActBtn', key)}
        </div>
      </div>
      <div class="dtTabs">
        ${isSeries ? '<button type="button" class="dtTabBtn on" data-dtab="episodes">Episodes</button>' : ''}
        <button type="button" class="dtTabBtn${isSeries ? '' : ' on'}" data-dtab="similar">More Like This</button>
        <button type="button" class="dtTabBtn" data-dtab="details">Details</button>
      </div>
      <div class="dtTabPane" id="dtTabPane"></div>
    </div>`;
  $('#layers').appendChild(layer);

  $$('.dtTabBtn', layer).forEach((tb) => {
    tb.addEventListener('click', () => renderDetailTab(layer, currentMeta, tb.dataset.dtab));
  });
  renderDetailTab(layer, currentMeta, initialTab);

  // Title logo keep-fetching (KING 2026-12-23): onPartial
  // subscribes this page to the logo retry, so a logo that
  // lands after first paint swaps in on its own. Swap only
  // after the logo actually loads; a dead URL must not
  // blank the title.
  const applyLogo = (m) => {
    if (!m?.logo || !layer.isConnected) return;
    swapDetailTitle(layer, m.logo, m.name || base.name);
  };
  const metaStartedAt = Date.now();
  const meta = returnCached || await Stremio.fetchMeta(S.addons, type, id, base.name,
    { onPartial: applyLogo });
  appLog('DETAILS', 'meta ' + (meta ? 'matched' : 'no match') + ' ' +
    type + ' "' + String(base.name || '').slice(0, 60) + '" ms=' +
    (Date.now() - metaStartedAt));
  if (!layer.isConnected) return;
  if (!meta) {
    // No meta anywhere: stop the loading text, keep catalog data.
    currentMeta._pending = false;
    const d0 = $('#dtDesc', layer);
    if (d0 && !base.description) {
      fadeSwapDetailContent(d0, 'Details not available for this title yet.');
    }
    renderDetailTab(layer, currentMeta,
      $('.dtTabBtn.on', layer)?.dataset.dtab || initialTab);
    return;
  }
  rememberItem(meta);
  currentMeta = meta;
  if (meta.type === 'series' && Array.isArray(meta.videos) && meta.videos.length) {
    seriesEpisodesMap.set(`series:${meta.id}`, {
      seriesId: meta.id,
      seriesName: meta.name || meta.id,
      background: meta.background || meta.poster || '',
      poster: meta.poster || '',
      videos: meta.videos.filter((v) => v && v.id),
    });
  }

  const { src: bg, imdb: bgImdb, fallbacks: bgFb } = resolveInitialImg(meta.background, [meta.poster, cover], `${meta.id || id || ''} ${meta.imdb_id || ''}`, 'bg');
  if (bg) {
    let topImg = $('.artTop > img:first-child', layer);
    if (!topImg) {
      // No cover at first paint: insert one now that meta arrived.
      topImg = document.createElement('img');
      topImg.alt = '';
      topImg.dataset.imgKind = 'bg';
      const art = $('.artTop', layer);
      if (art) art.prepend(topImg);
    }
    if (topImg && topImg.getAttribute('src') !== bg && !deadImgUrls.has(bg)) {
      setImgSrc(topImg, bg, bgFb, bgImdb);
    }
  }
  applyLogo(meta);
  const ml = $('#dtMetaLine', layer);
  if (ml) fadeSwapDetailContent(ml, formatMetaRow(meta), true);
  const gt = $('#dtGenreText', layer);
  if (gt && Array.isArray(meta.genres) && meta.genres.length) {
    const gHtml = meta.genres.slice(0, 4).map(html).join(' &bull; ');
    fadeSwapDetailContent(gt, gHtml, true);
  }
  const descEl = $('#dtDesc', layer);
  const descText = meta.description || base.description || 'No description available.';
  if (descEl) fadeSwapDetailContent(descEl, descText);

  const credits = $('#dtCreditsBox', layer);
  if (credits) {
    const cast = Array.isArray(meta.cast) ? meta.cast.slice(0, 6).join(', ') : '';
    const dirs = Array.isArray(meta.director) ? meta.director.slice(0, 3).join(', ') : '';
    const creditsHtml = [
      cast ? `<div class="dtCredits"><b>Cast</b>${html(cast)}</div>` : '',
      dirs ? `<div class="dtCredits"><b>Directed by</b>${html(dirs)}</div>` : '',
    ].join('');
    fadeSwapDetailContent(credits, creditsHtml, true);
  }

  const curTab = $('.dtTabBtn.on', layer)?.dataset.dtab || initialTab;
  renderDetailTab(layer, currentMeta, curTab);
}

function getLastPlayedEpisodeId(baseKey) {
  refreshProgress();
  const inProg = Object.entries(progressMap)
    .filter(([pk, v]) => pk.startsWith(baseKey + '|') && v && (Number(v.at) || 0) > 0)
    .sort((a, b) => (b[1].at || 0) - (a[1].at || 0))[0];
  const savedEp = S.lastEpisode?.[baseKey];
  const pAt = inProg ? (Number(inProg[1].at) || 0) : 0;
  const sAt = savedEp ? (Number(savedEp.at) || 0) : 0;
  if (pAt >= sAt && inProg) return inProg[0].split('|')[1] || '';
  return savedEp?.epId || '';
}

function renderEpisodes(layer, meta, selectedSeason = null) {
  const box = $('#dtEpisodes', layer);
  if (!box) return;
  const baseKey = `series:${meta.id}`;
  const vids = meta.videos.filter((v) => v && v.id);
  const seasons = [...new Set(vids.map((v) => Number(v.season ?? 1)))].sort((a, b) => a - b);
  const lastEpId = getLastPlayedEpisodeId(baseKey);
  const lastEpObj = lastEpId ? vids.find((v) => v.id === lastEpId) : null;
  const savedSeason = Number(S.lastSeason?.[baseKey]);

  let curSeason;
  if (selectedSeason !== null && seasons.includes(selectedSeason)) {
    curSeason = selectedSeason;
    if (!S.lastSeason || typeof S.lastSeason !== 'object') S.lastSeason = {};
    S.lastSeason[baseKey] = selectedSeason;
    saveSoon();
  } else if (Number.isFinite(savedSeason) && seasons.includes(savedSeason)) {
    curSeason = savedSeason;
  } else if (lastEpObj && seasons.includes(Number(lastEpObj.season ?? 1))) {
    curSeason = Number(lastEpObj.season ?? 1);
  } else {
    curSeason = seasons.includes(1) ? 1 : seasons[0];
  }

  const list = vids.filter((v) => Number(v.season ?? 1) === curSeason)
    .sort((a, b) => Number(a.episode ?? a.number ?? 0) - Number(b.episode ?? b.number ?? 0));

  const seasonBtns = seasons.length > 1
    ? `<div class="seasonPills">${seasons.map((sn) => `<button type="button" class="pill${sn === curSeason ? ' sel' : ''}" data-season="${sn}">${sn === 0 ? 'Specials' : 'Season ' + sn}</button>`).join('')}</div>`
    : `<h2 class="sub">Season ${curSeason}</h2>`;

  const prevBar = $('.seasonPills', box);
  const prevScroll = prevBar ? prevBar.scrollLeft : -1;

  const hadEpRows = !!$('.epRow', box);
  box.innerHTML = `${seasonBtns}<div${hadEpRows ? ' class="noEnter"' : ''}>${list.map((ep) => {
    const eNum = Number(ep.episode ?? ep.number ?? 0);
    const title = ep.title || ep.name || ('Episode ' + eNum);
    const { src: thumb, imdb: epImdb, fallbacks: epFb } = resolveInitialImg(ep.thumbnail, [meta.background, meta.poster], `${meta.id || ''} ${meta.imdbId || ''}`, 'bg');
    const epKey = `${baseKey}|${ep.id}`;
    const isLast = !!(lastEpId && ep.id === lastEpId);
    const label = `${meta.name} · S${curSeason} E${eNum}`;
    return `<button type="button" class="epRow${isLast ? ' lastEp' : ''}" data-do="playEp" data-key="${html(epKey)}" data-title="${html(label)}" data-imdb="${html(meta.imdbId || meta.imdb_id || meta.id)}" data-ep="${html(ep.id)}">
      ${thumb ? `<img class="epThumb" loading="lazy" decoding="async" data-img-kind="bg" ${epImdb ? `data-imdb="${html(epImdb)}"` : ''}${imgFbAttr(epFb)} alt="" src="${html(thumb)}">` : '<div class="epThumb"></div>'}
      <div class="epMeta">
        <strong><span class="epTitle">${eNum}. ${html(title)}</span>${isLast ? '<span class="epLastTag">Last played</span>' : ''}</strong>
        ${ep.overview ? `<small>${html(ep.overview)}</small>` : ''}
      </div>
      <span class="epPlay">${icon('play', 16, true)}</span>
    </button>`;
  }).join('')}</div>`;

  $$('[data-season]', box).forEach((b) => {
    b.addEventListener('click', () => renderEpisodes(layer, meta, Number(b.dataset.season)));
  });

  // Keep the selected/remembered season pill visible (preserve
  // position on tap, center on reopen). Synchronous: restoring
  // in rAF painted one frame at scrollLeft 0, then jumped.
  const bar = $('.seasonPills', box);
  const act = $('.pill.sel', box);
  if (bar && act) {
    if (prevScroll >= 0) {
      bar.scrollLeft = prevScroll;
      const left = act.offsetLeft;
      const right = left + act.offsetWidth;
      if (left < bar.scrollLeft + 8) bar.scrollLeft = Math.max(0, left - 12);
      else if (right > bar.scrollLeft + bar.clientWidth - 8) bar.scrollLeft = right - bar.clientWidth + 12;
    } else {
      bar.scrollLeft = Math.max(0, act.offsetLeft - (bar.clientWidth - act.offsetWidth) / 2);
    }
  }
}

// ---------------------------------------------------------------------------
// Stream Picker Sheet — ALL enabled stream addons
// ---------------------------------------------------------------------------
let activeStreamAbort = null;

function streamDedupKey(s) {
  if (s.url) {
    // Normalized: scheme/host case, default port, fragment and
    // trailing slash do not make a new link. Query stays —
    // signed tokens live there.
    try {
      const u = new URL(s.url);
      u.hash = '';
      if ((u.protocol === 'http:' && u.port === '80') ||
          (u.protocol === 'https:' && u.port === '443')) u.port = '';
      let path = u.pathname;
      if (path.length > 1 && path.endsWith('/')) path = path.slice(0, -1);
      return 'u:' + u.protocol + '//' + u.host.toLowerCase() + path + u.search;
    } catch (_) { return 'u:' + s.url; }
  }
  if (s.infoHash) return 'h:' + s.infoHash.toLowerCase() + ':' + (s.fileIdx ?? '');
  if (s.ytId) return 'y:' + s.ytId;
  if (s.externalUrl) return 'e:' + s.externalUrl;
  return '';
}

// Some addons hand back a file-host landing page as the stream
// url (log 2026-12-21: hubcloud.mov/drive/... for Red One).
// That page is HTML, not media: playback fails with
// "unrecognized file format". Treat it as a web page, never as
// a direct stream, so auto-play skips it and the link box only
// shows it when no real direct link exists.
function isLandingPageUrl(raw) {
  try {
    const u = new URL(String(raw || ''));
    const host = u.hostname.toLowerCase();
    const path = u.pathname.toLowerCase();
    if (/\.(m3u8|mpd|mp4|mkv|webm|avi|mov|ts|m4v)$/.test(path)) return false;
    // Log 2026-12-21: a hubcloud.mov source (not /drive/) reached
    // the player source list and failed as not-media.
    // Any non-media hubcloud/drive URL is a landing page.
    if (/(^|\.)hubcloud\./.test(host)) return true;
    if (/(^|\.)(hubdrive|gdflix|gdtot|filepress|driveleech)\./.test(host)) return true;
    if (host === 'drive.google.com') return true;
    return false;
  } catch (_) {
    return false;
  }
}

function isPageStream(e) {
  return !!e.stream?.url && isLandingPageUrl(e.stream.url);
}

// WEB = external page only (donation/discord/promo cards and
// file-host landing pages), not a playable link.
function isWebStream(e) {
  const s = e.stream;
  return isPageStream(e) || (!s.url && !s.infoHash && !!s.externalUrl);
}

// Chip identity: addon name for Stremio, plugin name for CS3
// (KING 2026-12-23). Key carries origin so an addon and a
// plugin with the same name never merge into one chip.
function entrySource(e) {
  const name = String(e?.addonName || '').trim();
  return { name, key: name ? (e.cs3 ? 'cs3:' : 'addon:') + name : '' };
}

// Same link from two sources: keep the richest copy — the one
// with request headers wins, else the one with size/filename.
// First-arrival winning dropped the headers copy and the link
// then died on Referer checks.
function dedupeEntries(entries) {
  const byKey = new Map();
  const richness = (e) => {
    const st = e.stream || {};
    let n = 0;
    n += Math.min(4, Object.keys(st.behaviorHints?.proxyHeaders?.request || {}).length) * 2;
    if (Array.isArray(st.subtitles) && st.subtitles.length) n += 1;
    if (Number(st.behaviorHints?.videoSize) > 0) n += 2;
    if (st.behaviorHints?.filename) n += 1;
    if (e.cs3) n += 1;
    return n;
  };
  for (const e of entries || []) {
    const dk = streamDedupKey(e.stream || {});
    if (!dk) continue;
    const old = byKey.get(dk);
    if (!old || richness(e) > richness(old)) byKey.set(dk, e);
  }
  return [...byKey.values()];
}

const CAM_RE = /\b(cam(?:rip)?|hdcam|hqcam|hd[- ]?ts|telesync|telecine|dvdscr|predvd|scr|r5)\b|\btc\b/i;
function isCamStream(st) {
  return CAM_RE.test([st.name, st.title, st.description,
    st.behaviorHints?.filename, st.url].filter(Boolean).join(' '));
}

function smartStreamCfg() {
  if (smartStreamsSession && smartStreamsSession.persist === false) {
    return smartStreamsSession;
  }
  if (!S.smartStreams || typeof S.smartStreams !== 'object') {
    S.smartStreams = defaultSmartStreams();
  }
  return S.smartStreams;
}
function smartStreamsActiveFilterCount(cfg = smartStreamCfg()) {
  let n = 0;
  for (const g of SMART_FILTER_GROUPS) {
    if (Array.isArray(cfg[g.key]) && cfg[g.key].length) n += cfg[g.key].length;
  }
  if (cfg.maxSizeGb > 0) n++;
  if (cfg.instantOnly) n++;
  return n;
}
function smartStreamsIsDefault(cfg = smartStreamCfg()) {
  return cfg.sort === 'best' &&
    cfg.maxRes === 'auto' &&
    cfg.mobileData === 'save' &&
    cfg.hideLowQuality !== false &&
    smartStreamsActiveFilterCount(cfg) === 0;
}
function smartStreamsSig(cfg = smartStreamCfg()) {
  return [
    cfg.sort, cfg.maxRes, cfg.mobileData, cfg.persist ? 1 : 0,
    cfg.maxSizeGb, cfg.instantOnly ? 1 : 0, cfg.hideLowQuality ? 1 : 0,
    ...SMART_FILTER_GROUPS.map((g) => (cfg[g.key] || []).join(',')),
  ].join(';');
}
function smartStreamsSummary(cfg = smartStreamCfg()) {
  const sortLabel = (SMART_SORT_MODES.find((m) => m.id === cfg.sort) || SMART_SORT_MODES[0]).title;
  const parts = [sortLabel];
  parts.push(cfg.maxRes === '2160' ? '4K' : (cfg.maxRes === '1080' ? '1080p' : 'Auto'));
  if (cfg.maxSizeGb > 0) parts.push(`< ${cfg.maxSizeGb} GB`);
  if (cfg.instantOnly) parts.push('Instant');
  const fc = smartStreamsActiveFilterCount(cfg) - (cfg.maxSizeGb > 0 ? 1 : 0) - (cfg.instantOnly ? 1 : 0);
  if (fc > 0) parts.push(`${fc} filter${fc === 1 ? '' : 's'}`);
  else if (cfg.hideLowQuality) parts.push('No CAM');
  if (!cfg.persist) parts.push('This session');
  return parts.join(' · ');
}
function syncSmartStreamsUi() {
  const sub = $('#smartStreamsSub');
  if (sub) sub.textContent = smartStreamsSummary();
  const fBtn = $('#streamFilterBtn');
  if (fBtn) fBtn.classList.toggle('hasFilters', !smartStreamsIsDefault());
  if (typeof window.__repaintStreamSheet === 'function') {
    try { window.__repaintStreamSheet(); } catch (_) {}
  }
}
function setSmartStreamCfg(patch) {
  const cur = smartStreamCfg();
  const next = normalizeSmartStreams({ ...cur, ...patch });
  if (Object.prototype.hasOwnProperty.call(patch, 'persist')) {
    if (patch.persist === false) {
      // Keep saved S.smartStreams untouched on disk so next app launch restores saved defaults.
      smartStreamsSession = { ...next, persist: false };
    } else {
      smartStreamsSession = null;
      S.smartStreams = { ...next, persist: true };
      saveSoon();
    }
  } else if (cur.persist === false) {
    smartStreamsSession = { ...next, persist: false };
  } else {
    smartStreamsSession = null;
    S.smartStreams = { ...next, persist: true };
    saveSoon();
  }
  syncSmartStreamsUi();
  return smartStreamCfg();
}
function resetSmartStreams() {
  smartStreamsSession = null;
  S.smartStreams = defaultSmartStreams();
  saveSoon();
  appLog('SETTINGS', 'smart streams reset');
  syncSmartStreamsUi();
}
function classifyStream(eOrStream) {
  const e = eOrStream && eOrStream.stream ? eOrStream : { stream: eOrStream || {} };
  const s = e.stream || {};
  const txt = [s.name, s.title, s.description, s.behaviorHints?.filename]
    .filter(Boolean).join(' ');
  const txtNoDvd = txt.replace(/\bdvd\b/gi, ' ');
  const h = streamHeight(s);
  const res = h >= 2160 ? '4k' : (h >= 1000 ? '1080p' : (h >= 700 ? '720p' : (h > 0 ? 'sd' : '')));
  const hdr = [];
  if (/\b(dolby[ ._-]?vision|dovi|dv)\b/i.test(txtNoDvd)) hdr.push('dv');
  if (/\bhdr(?:10\+|10plus|10)?(?![a-z0-9])|\bhlg\b/i.test(txt)) hdr.push('hdr10');
  if (!hdr.length || /\bsdr\b/i.test(txt)) hdr.push('sdr');
  const video = [];
  if (/\b(hevc|h\.?265|x265)\b/i.test(txt)) video.push('hevc');
  if (/\b(h\.?264|x264|avc)\b/i.test(txt)) video.push('h264');
  if (/\bav1\b/i.test(txt)) video.push('av1');
  const audio = [];
  if (/\batmos\b/i.test(txt)) audio.push('atmos');
  if (/\b(ddp\d*|dd\+|e-?ac-?3|ac-?3|dolby[ ._-]?digital|5\.1)\b|\bdd\+(?=\s|$|\d)/i.test(txt)) audio.push('dd');
  if (/\b(dts(?:[- .]?(?:hd|ma|x))?|truehd)\b/i.test(txt)) audio.push('dts');
  if (/\b(2\.0|stereo|aac)\b/i.test(txt)) audio.push('stereo');
  let source = '';
  if (/\bremux\b/i.test(txt)) source = 'remux';
  else if (/\b(blu[- .]?ray|bdrip|brrip|bdmux)\b/i.test(txt)) source = 'bluray';
  else if (/\bweb[- .]?dl\b/i.test(txt)) source = 'webdl';
  else if (/\bweb[- .]?rip\b/i.test(txt)) source = 'webrip';
  const instant = !!(s.url && /^https?:\/\//i.test(s.url) && !isLandingPageUrl(s.url));
  const cam = isCamStream(s);
  const sizeBytes = streamSizeBytes(s);
  return { res, hdr, video, audio, source, instant, cam, sizeBytes, height: h, hasHdr: hdr.includes('dv') || hdr.includes('hdr10') };
}
function passesSmartFilters(e, cfg = smartStreamCfg(), opts = null) {
  const c = classifyStream(e);
  if (cfg.instantOnly && !c.instant) return false;
  if (!opts?.ignoreLowQuality && cfg.hideLowQuality && c.cam) return false;
  if (!opts?.ignoreMaxResForAuto && cfg.maxRes === '1080' && !cfg.res.includes('4k') && c.height > 1080) {
    return false;
  }
  if (cfg.maxSizeGb > 0 && c.sizeBytes > cfg.maxSizeGb * 1024 * 1024 * 1024) {
    return false;
  }
  if (cfg.res.length && !cfg.res.includes(c.res)) return false;
  if (cfg.hdr.length && !cfg.hdr.some((x) => c.hdr.includes(x))) return false;
  if (cfg.video.length && !cfg.video.some((x) => c.video.includes(x))) return false;
  if (cfg.audio.length && !cfg.audio.some((x) => c.audio.includes(x))) return false;
  if (cfg.source.length && !cfg.source.includes(c.source)) return false;
  return true;
}
function smartQualityRank(c) {
  const resR = c.height >= 2160 ? 5 : (c.height >= 1440 ? 4 : (c.height >= 1000 ? 3 : (c.height >= 700 ? 2 : (c.height > 0 ? 1 : 0))));
  const hdrR = c.hdr.includes('dv') ? 2 : (c.hdr.includes('hdr10') ? 1 : 0);
  const srcR = c.source === 'remux' ? 4 : (c.source === 'bluray' ? 3 : (c.source === 'webdl' ? 2 : (c.source === 'webrip' ? 1 : 0)));
  const audR = c.audio.includes('atmos') ? 4 : (c.audio.includes('dts') ? 3 : (c.audio.includes('dd') ? 2 : (c.audio.includes('stereo') ? 1 : 0)));
  return [resR, hdrR, srcR, audR, c.sizeBytes || 0];
}
function openSmartStreamsSheet(onChange = null) {
  const resSegs = [['auto', 'Auto'], ['1080', '1080p'], ['2160', '4K']];
  const mobSegs = [['save', 'Save data'], ['best', 'Best quality']];
  const sizeSegs = [[0, 'Any'], [5, '< 5 GB'], [10, '< 10 GB'], [20, '< 20 GB'], [30, '< 30 GB']];
  const body = `<div class="ssWrap" id="ssWrap">
    <p class="ssDesc">How streams are sorted, filtered and picked as the best for this device</p>
    <div class="ssSectionLabel">SORT</div>
    <div class="ssCard">
      ${SMART_SORT_MODES.map((m) => `
        <button type="button" class="ssRadioRow" data-ss-sort="${m.id}" role="radio" aria-checked="false">
          <span class="flex"><strong>${html(m.title)}</strong><small>${html(m.desc)}</small></span>
          <span class="ssCheck">${icon('tick', 20)}</span>
        </button>`).join('')}
    </div>
    <div class="ssCard">
      <div class="ssRow">
        <div class="ssRowLabel"><strong>Highest resolution</strong></div>
        <div class="ssSeg" role="group" aria-label="Highest resolution">
          ${resSegs.map(([v, lbl]) => `<button type="button" class="ssSegBtn" data-ss-maxres="${v}">${lbl}</button>`).join('')}
        </div>
      </div>
      <div class="ssRow">
        <div class="ssRowLabel"><strong>On mobile data</strong></div>
        <div class="ssSeg" role="group" aria-label="On mobile data">
          ${mobSegs.map(([v, lbl]) => `<button type="button" class="ssSegBtn" data-ss-mobile="${v}">${lbl}</button>`).join('')}
        </div>
      </div>
      <button type="button" class="ssRowBtn" data-ss-toggle="persist" role="switch" aria-checked="true">
        <div class="ssRowLabel"><strong>Use for every title</strong><small>Remember this sort and your filters next time</small></div>
        <i class="ssSwitch"></i>
      </button>
    </div>
    ${SMART_FILTER_GROUPS.map((g) => `
      <div class="ssSectionLabel">${g.label}</div>
      <div class="ssChips" role="group" aria-label="${html(g.label)}">
        ${g.options.map(([v, lbl]) => `<button type="button" class="ssChip" data-ss-group="${g.key}" data-ss-val="${v}" aria-pressed="false">${html(lbl)}</button>`).join('')}
      </div>`).join('')}
    <div class="ssSectionLabel">FILE SIZE</div>
    <div class="ssSeg full" role="group" aria-label="File size">
      ${sizeSegs.map(([v, lbl]) => `<button type="button" class="ssSegBtn" data-ss-size="${v}">${html(lbl)}</button>`).join('')}
    </div>
    <div class="ssCard">
      <button type="button" class="ssRowBtn" data-ss-toggle="instantOnly" role="switch" aria-checked="false">
        <div class="ssRowLabel"><strong>Instant only</strong><small>Streams that start with no waiting</small></div>
        <i class="ssSwitch"></i>
      </button>
      <button type="button" class="ssRowBtn" data-ss-toggle="hideLowQuality" role="switch" aria-checked="true">
        <div class="ssRowLabel"><strong>Hide low quality</strong><small>CAM, telesync and screener copies</small></div>
        <i class="ssSwitch"></i>
      </button>
    </div>
    <button type="button" class="ssResetBtn" id="ssResetBtn">Reset</button>
  </div>`;
  const layer = openSheet('Smart Streams', body, 'smartStreamsSheet');
  const wrap = $('#ssWrap', layer);
  const notifyChange = () => {
    // syncSmartStreamsUi() already invokes window.__repaintStreamSheet; skip duplicate paint.
    if (onChange && onChange !== window.__repaintStreamSheet) {
      try { onChange(smartStreamCfg()); } catch (_) {}
    }
  };
  const syncUi = () => {
    if (!layer.isConnected || !wrap) return;
    const cfg = smartStreamCfg();
    $$('[data-ss-sort]', wrap).forEach((el) => {
      const on = cfg.sort === el.dataset.ssSort;
      el.classList.toggle('on', on);
      el.setAttribute('aria-checked', String(on));
    });
    $$('[data-ss-maxres]', wrap).forEach((el) => {
      const on = cfg.maxRes === el.dataset.ssMaxres;
      el.classList.toggle('on', on);
      el.setAttribute('aria-pressed', String(on));
    });
    $$('[data-ss-mobile]', wrap).forEach((el) => {
      const on = cfg.mobileData === el.dataset.ssMobile;
      el.classList.toggle('on', on);
      el.setAttribute('aria-pressed', String(on));
    });
    $$('[data-ss-size]', wrap).forEach((el) => {
      const on = cfg.maxSizeGb === (Number(el.dataset.ssSize) || 0);
      el.classList.toggle('on', on);
      el.setAttribute('aria-pressed', String(on));
    });
    $$('[data-ss-toggle]', wrap).forEach((el) => {
      const on = !!cfg[el.dataset.ssToggle];
      el.setAttribute('aria-checked', String(on));
      const sw = $('.ssSwitch', el);
      if (sw) sw.classList.toggle('yes', on);
    });
    $$('[data-ss-group]', wrap).forEach((el) => {
      const list = cfg[el.dataset.ssGroup] || [];
      const on = list.includes(el.dataset.ssVal);
      el.classList.toggle('on', on);
      el.setAttribute('aria-pressed', String(on));
    });
  };
  $$('[data-ss-sort]', wrap).forEach((el) => el.addEventListener('click', () => {
    setSmartStreamCfg({ sort: el.dataset.ssSort });
    appLog('SETTINGS', 'smart sort=' + el.dataset.ssSort);
    syncUi(); notifyChange();
  }));
  $$('[data-ss-maxres]', wrap).forEach((el) => el.addEventListener('click', () => {
    setSmartStreamCfg({ maxRes: el.dataset.ssMaxres });
    syncUi(); notifyChange();
  }));
  $$('[data-ss-mobile]', wrap).forEach((el) => el.addEventListener('click', () => {
    setSmartStreamCfg({ mobileData: el.dataset.ssMobile });
    syncUi(); notifyChange();
  }));
  $$('[data-ss-size]', wrap).forEach((el) => el.addEventListener('click', () => {
    setSmartStreamCfg({ maxSizeGb: Number(el.dataset.ssSize) || 0 });
    syncUi(); notifyChange();
  }));
  $$('[data-ss-toggle]', wrap).forEach((el) => el.addEventListener('click', () => {
    const k = el.dataset.ssToggle;
    setSmartStreamCfg({ [k]: !smartStreamCfg()[k] });
    syncUi(); notifyChange();
  }));
  $$('[data-ss-group]', wrap).forEach((el) => el.addEventListener('click', () => {
    const gk = el.dataset.ssGroup;
    const val = el.dataset.ssVal;
    const curList = [...(smartStreamCfg()[gk] || [])];
    const idx = curList.indexOf(val);
    if (idx >= 0) curList.splice(idx, 1);
    else curList.push(val);
    setSmartStreamCfg({ [gk]: curList });
    syncUi(); notifyChange();
  }));
  $('#ssResetBtn', wrap)?.addEventListener('click', () => {
    resetSmartStreams();
    notify('Smart Streams reset');
    syncUi(); notifyChange();
  });
  syncUi();
}

// Explicit episode in the link text vs the requested one.
// Ranges (S01E01-E05) count as containing the episode.
function episodeMismatch(st, season, episode) {
  if (!season || !episode) return false;
  const txt = [st.name, st.title, st.description,
    st.behaviorHints?.filename].filter(Boolean).join(' ');
  const range = txt.match(/\bs(\d{1,2})[ ._-]?e(\d{1,3})\s*[-–]\s*(?:e)?(\d{1,3})\b/i);
  if (range) {
    return !(Number(range[1]) === season &&
      episode >= Number(range[2]) && episode <= Number(range[3]));
  }
  const m = txt.match(/\bs(\d{1,2})[ ._-]?e(\d{1,3})\b/i) ||
    txt.match(/\b(\d{1,2})x(\d{1,3})\b/) ||
    txt.match(/season\s*(\d{1,2})[^0-9]{0,12}episode\s*(\d{1,3})/i);
  if (m) return Number(m[1]) !== season || Number(m[2]) !== episode;
  return false;
}
function playKeyEpisode(playKey) {
  const m = String(playKey || '').match(/\|s(\d+)e(\d+)$/i) ||
    String(playKey || '').match(/:(\d+):(\d+)$/);
  return m ? { season: Number(m[1]), episode: Number(m[2]) } : null;
}
// Link box episode filter, same season-pack fallback as
// auto-play: pack streams all carry the first episode's
// label, so filtering them out left an empty box even
// though both sides had fetched links.
function episodeVisible(indexed, epReq) {
  if (!epReq) return indexed;
  const exact = indexed.filter(({ e }) =>
    !episodeMismatch(e.stream, epReq.season, epReq.episode));
  if (exact.length) return exact;
  return indexed.filter(({ e }) => {
    const txt = [e.stream.name, e.stream.title, e.stream.description,
      e.stream.behaviorHints?.filename].filter(Boolean).join(' ');
    const m = txt.match(/\bs(\d{1,2})[ ._-]?e\d{1,3}\b/i);
    return m && Number(m[1]) === epReq.season;
  });
}
// Manual box order: last link first, CAM last, otherwise follows Smart Streams sort.
function sortPickerEntries(indexed, lastUrl, cfg = smartStreamCfg()) {
  const mode = cfg.sort || 'best';
  const addonOrder = new Map();
  if (mode === 'addon') {
    for (const { e } of indexed) {
      const k = entrySource(e).key || '';
      if (!addonOrder.has(k)) addonOrder.set(k, addonOrder.size);
    }
  }
  const meta = new Map();
  const getMeta = (item) => {
    let m = meta.get(item.i);
    if (!m) {
      const c = classifyStream(item.e);
      m = { c, qr: smartQualityRank(c), score: mode === 'best' ? autoPlayScore(item.e.stream, cfg) : 0 };
      meta.set(item.i, m);
    }
    return m;
  };
  return [...indexed].sort((a, b) => {
    const la = lastUrl && a.e.stream.url && a.e.stream.url === lastUrl ? 0 : 1;
    const lb = lastUrl && b.e.stream.url && b.e.stream.url === lastUrl ? 0 : 1;
    if (la !== lb) return la - lb;
    const ma = getMeta(a);
    const mb = getMeta(b);
    const ca = ma.c.cam ? 1 : 0;
    const cb = mb.c.cam ? 1 : 0;
    if (ca !== cb) return ca - cb;
    if (mode === 'addon') {
      const ga = addonOrder.get(entrySource(a.e).key || '') ?? 9999;
      const gb = addonOrder.get(entrySource(b.e).key || '') ?? 9999;
      return ga - gb || a.i - b.i;
    }
    if (mode === 'quality') {
      for (let j = 0; j < ma.qr.length; j++) {
        if (mb.qr[j] !== ma.qr[j]) return mb.qr[j] - ma.qr[j];
      }
      return a.i - b.i;
    }
    if (mode === 'smallest') {
      const sa = ma.c.sizeBytes > 0 ? ma.c.sizeBytes : Number.MAX_SAFE_INTEGER;
      const sb = mb.c.sizeBytes > 0 ? mb.c.sizeBytes : Number.MAX_SAFE_INTEGER;
      return sa - sb || a.i - b.i;
    }
    if (mode === 'largest') {
      const sa = ma.c.sizeBytes > 0 ? ma.c.sizeBytes : -1;
      const sb = mb.c.sizeBytes > 0 ? mb.c.sizeBytes : -1;
      return sb - sa || a.i - b.i;
    }
    return mb.score - ma.score || a.i - b.i;
  });
}
// Addons keyed on the IMDb id count even when the title id is
// tmdb:/other — the fallback id is tried in the fetch itself.
function streamAddons(mediaType, stremioId, imdbId) {
  return S.addons.filter((a) =>
    Stremio.addonSupports(a, 'stream', mediaType, stremioId) ||
    (imdbId && Stremio.addonSupports(a, 'stream', mediaType, imdbId)));
}

function renderStreamCardHtml(e, i, lastUrl = '') {
  const s = e.stream;
  const kind = isPageStream(e) ? 'PAGE' : (s.url ? 'DIRECT' : (s.ytId ? 'YT' : (s.externalUrl ? 'WEB' : 'MAGNET')));
  const title = s.name || e.addonName || 'Stream';
  const desc = String(s.title || s.description || s.behaviorHints?.filename || '').trim();
  const isLast = !!(lastUrl && s.url && s.url === lastUrl);
  const lastBadge = isLast ? '<span class="streamKind last">LAST</span>' : '';
  const badges = Stremio.streamFormatBadges(s).map((b) => `<span class="streamKind ${b.cls}">${b.label}</span>`).join('');
  // Size badge beside quality/addon name (KING 2026-12-27):
  // videoSize hint first, else size text parsed from the
  // stream name/title -- streamSizeBytes already does both.
  const sizeLabel = formatStreamSize(streamSizeBytes(s));
  const sizeBadge = sizeLabel ? `<span class="streamKind size">${sizeLabel}</span>` : '';
  // Label at top center of the chip: whose link (KING 2026-12-23).
  const origin = e.cs3 ? 'CloudStream' : 'Stremio';
  return `<div class="streamItem${isLast ? ' isLast' : ''}">
    <span class="streamOrigin ${e.cs3 ? 'cs3' : 'addon'}">${origin}</span>
    <button type="button" class="streamPick" data-do="pickStream" data-key="${i}">
      <div class="streamHead">
        <span class="streamName">${html(title)}</span>
        <span class="streamBadges">${lastBadge}${sizeBadge}${badges}<span class="streamKind ${kind.toLowerCase()}">${kind}</span></span>
      </div>
      ${desc ? `<div class="streamDesc">${html(desc)}</div>` : ''}
    </button>
    <button type="button" class="streamCopy" data-do="extStream" data-key="${i}" aria-label="Open in external player">${icon('external', 12)}</button>
  </div>`;
}


// ---------------------------------------------------------------------------
// Auto play: Play tap probes every direct link (no size cap,
// KING 2026-12-21) and plays the fastest, least-buffering
// one. Play tap-hold opens the link box.
// ---------------------------------------------------------------------------

function streamSizeBytes(s) {
  const hinted = Number(s.behaviorHints?.videoSize);
  if (hinted > 0) return hinted;
  const txt = [s.name, s.title, s.description, s.behaviorHints?.filename].filter(Boolean).join(' ');
  const m = txt.match(/(\d+(?:\.\d+)?)\s*(GiB|GB|MiB|MB)\b/i);
  if (!m) return 0;
  const n = parseFloat(m[1]);
  return /g/i.test(m[2]) ? n * 1024 * 1024 * 1024 : n * 1024 * 1024;
}

function formatStreamSize(bytes) {
  const n = Number(bytes) || 0;
  if (n <= 0) return '';
  const gb = n / (1024 * 1024 * 1024);
  if (gb >= 1) return (Math.round(gb * 100) / 100).toFixed(2).replace(/\.?0+$/, '') + ' GB';
  const mb = n / (1024 * 1024);
  return Math.max(1, Math.round(mb)) + ' MB';
}

function isSlowConnection() {
  const c = navigator.connection;
  if (!c) return false;
  if (c.saveData) return true;
  if (c.effectiveType === 'slow-2g' || c.effectiveType === '2g' || c.effectiveType === '3g') return true;
  return typeof c.downlink === 'number' && c.downlink > 0 && c.downlink < 2;
}

function isMobileDataConnection() {
  const c = navigator.connection;
  if (!c) return false;
  if (c.saveData) return true;
  if (c.type === 'cellular') return true;
  if (c.effectiveType === 'slow-2g' || c.effectiveType === '2g' || c.effectiveType === '3g') return true;
  return typeof c.downlink === 'number' && c.downlink > 0 && c.downlink < 2;
}
function shouldSaveMobileData(cfg = smartStreamCfg()) {
  if (cfg.mobileData === 'best') return false;
  return isMobileDataConnection() || isSlowConnection();
}

// Auto-pick cap: obeys Smart Streams Highest resolution.
function autoHeightCap(cfg = smartStreamCfg()) {
  if (cfg.maxRes === '2160') return 2160;
  if (cfg.maxRes === '1080') return 1080;
  const dpr = window.devicePixelRatio || 1;
  const shortSide = Math.min(screen.width || 0, screen.height || 0) * dpr;
  return shortSide > 0 ? Math.min(1080, Math.round(shortSide)) : 1080;
}
function streamHeight(s) {
  const txt = [s.name, s.title, s.description, s.behaviorHints?.filename]
    .filter(Boolean).join(' ');
  if (/\b(2160p|4k|uhd)\b/i.test(txt)) return 2160;
  const m = txt.match(/\b(1440|1080|720|576|480|360)p\b/i);
  return m ? Number(m[1]) : 0;
}
function isAv1Stream(s) {
  const txt = [s?.name, s?.title, s?.description, s?.behaviorHints?.filename]
    .filter(Boolean).join(' ');
  return /\bav1\b/i.test(txt);
}
function autoPlayScore(s, cfg = smartStreamCfg()) {
  const txt = [s.name, s.title, s.description, s.behaviorHints?.filename].filter(Boolean).join(' ');
  const c = classifyStream(s);
  const gb = c.sizeBytes / (1024 * 1024 * 1024);
  const allowAv1 = cfg.video.includes('av1');
  const allow4k = cfg.maxRes === '2160' || cfg.res.includes('4k');
  const cap = allow4k ? 2160 : autoHeightCap(cfg);
  const overCap = c.height > cap;
  const saveData = shouldSaveMobileData(cfg);
  let score = 0;

  if (cfg.sort === 'quality') {
    score = (c.height >= 2160 ? 120 : (c.height >= 1440 ? 95 : (c.height >= 1000 ? 70 : (c.height >= 700 ? 40 : (c.height > 0 ? 15 : 25)))));
    if (c.hdr.includes('dv')) score += 24;
    else if (c.hdr.includes('hdr10')) score += 16;
    if (c.source === 'remux') score += 12;
    else if (c.source === 'bluray') score += 9;
    else if (c.source === 'webdl') score += 6;
    else if (c.source === 'webrip') score += 3;
    if (c.audio.includes('atmos')) score += 7;
    else if (c.audio.includes('dts')) score += 5;
    else if (c.audio.includes('dd')) score += 3;
    score += Math.min(gb, 25) * 0.6;
  } else if (cfg.sort === 'smallest') {
    score = c.sizeBytes > 0 ? -(gb * 12) : -40;
    if (/\b720p\b/i.test(txt)) score += 3;
    if (overCap) score -= 25;
  } else if (cfg.sort === 'largest') {
    score = c.sizeBytes > 0 ? gb * 4 : -40;
    if (c.height >= 2160) score += 20;
    else if (c.height >= 1000) score += 10;
  } else if (cfg.sort === 'addon') {
    score = 0;
  } else if (saveData) {
    // Save data on mobile/slow connection: smaller file first so it streams cleanly.
    score = -gb * 4;
    if (overCap) score -= 60;
    else if (/\b1080p\b/i.test(txt)) score += 4;
    else if (/\b720p\b/i.test(txt)) score += 10;
  } else {
    score = Math.min(gb, 30); // bigger within the cap = better bitrate
    if (overCap) score -= 60;
    else if (c.height >= 2160 && allow4k) score += 28;
    else if (/\b1080p\b/i.test(txt)) score += 20;
    else if (/\b720p\b/i.test(txt)) score += 10;
    if (c.hdr.includes('dv')) score += 4;
    else if (c.hdr.includes('hdr10')) score += 2;
  }

  if (!allowAv1 && cfg.sort === 'best' && isAv1Stream(s)) score -= 45;
  if (cfg.hideLowQuality && c.cam) score -= 120;
  return score;
}

// Lowest-latency pick: native probes each candidate with one
// small range request in parallel and reports time to first
// byte. JS fetch cannot do this reliably (CORS + proxy headers).
const probeWaiters = new Map();
window.__probeLinksResult = (requestId, json) => {
  const resolve = probeWaiters.get(requestId);
  if (!resolve) return;
  probeWaiters.delete(requestId);
  try { resolve(JSON.parse(json)); } catch (_) { resolve(null); }
};

function probeLinkLatencies(candidates) {
  if (!native?.probeLinks || !candidates.length) return Promise.resolve(null);
  const requestId = 'probe-' + Date.now() + '-' + Math.random().toString(36).slice(2);
  const payload = candidates.map(({ e, i }) => ({
    i,
    url: e.stream.url,
    headers: e.stream.behaviorHints?.proxyHeaders?.request || {},
  }));
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      probeWaiters.delete(requestId);
      resolve(null);
    }, 2600);
    probeWaiters.set(requestId, (results) => {
      clearTimeout(timer);
      resolve(results);
    });
    try {
      native.probeLinks(requestId, JSON.stringify(payload));
    } catch (_) {
      clearTimeout(timer);
      probeWaiters.delete(requestId);
      resolve(null);
    }
  });
}

// Play loading screen (poster + logo), for addon/CS3 both.
function makePlayLoading(displayTitle, playKey) {
  const sheetLayer = document.createElement('section');
  sheetLayer.className = 'layer playLoading';
  const baseItem = getItem(playKey && playKey.includes('|') ? playKey.split('|')[0] : playKey);
  const posterUrl = baseItem?.background || baseItem?.poster || '';
  const logoUrl = baseItem?.logo || '';
  sheetLayer.innerHTML = `${!logoUrl && posterUrl ? `<img class="playLoadingPoster" alt="" src="${html(posterUrl)}">` : ''}
    <div class="playLoadingShade"></div>
    <div class="playLoadingInner">
    ${logoUrl
      ? `<img class="playLoadingLogo" alt="${html(displayTitle)}" src="${html(logoUrl)}" onerror="this.outerHTML='<p class=playLoadingTitle>${html(displayTitle)}</p>'">`
      : `<p class="playLoadingTitle">${html(displayTitle)}</p>`}
    <small id="autoPlayMsg">Finding the fastest link…</small>${spin}</div>`;
  $('#layers').appendChild(sheetLayer);
  return sheetLayer;
}

function patchStreamList(container, visible, lastUrlVal, filterChanged) {
  let listEl = $('.streamList', container);
  if (!listEl || filterChanged) {
    container.innerHTML = `<div class="streamList noEnter">${visible.map(({ e, i }) => renderStreamCardHtml(e, i, lastUrlVal)).join('')}</div>`;
    listEl = $('.streamList', container);
    if (listEl) {
      $$(':scope > .streamItem', listEl).forEach((el, pos) => {
        const { e, i } = visible[pos] || {};
        if (e) el.dataset.skey = streamDedupKey(e.stream) || String(i);
        el.classList.add('isNew');
      });
    }
    return;
  }
  const existing = new Map();
  $$(':scope > .streamItem', listEl).forEach((el) => {
    const key = el.dataset.skey || '';
    if (key) existing.set(key, el);
  });
  const nextNodes = [];
  const seen = new Set();
  for (const { e, i } of visible) {
    const key = streamDedupKey(e.stream) || String(i);
    seen.add(key);
    let node = existing.get(key);
    if (node) {
      node.classList.remove('isNew');
      const pickBtn = node.querySelector('[data-do="pickStream"]');
      if (pickBtn) pickBtn.dataset.key = String(i);
      const extBtn = node.querySelector('[data-do="extStream"]');
      if (extBtn) extBtn.dataset.key = String(i);
    } else {
      const tmp = document.createElement('div');
      tmp.innerHTML = renderStreamCardHtml(e, i, lastUrlVal);
      node = tmp.firstElementChild;
      if (node) {
        node.dataset.skey = key;
        node.classList.add('isNew');
      }
    }
    if (node) nextNodes.push(node);
  }
  for (const [k, el] of existing) {
    if (!seen.has(k)) el.remove();
  }
  nextNodes.forEach((node, pos) => {
    if (listEl.children[pos] !== node) listEl.insertBefore(node, listEl.children[pos] || null);
  });
}

// Link box (long press / manual): same rules as addon picker —
// provider filter chips, refresh, WEB/PAGE only when nothing
// playable exists, LAST badge, badges, external button.
async function openEntriesPicker(displayTitle, playKey, fetchEntries, sourceTotal = 0) {
  appLog('LINKS', 'picker open "' + String(displayTitle).slice(0, 60) + '"');
  Cs3?.cancelPrefetch?.();
  closeStreamSheets();
  const lastUrl = getLastLink(playKey)?.url || '';
  let activeFilter = '';
  // Source counting like the movie link box: Loaded X/Y
  // sources, Y = every CS3 plugin + every eligible addon,
  // X lands per source (addon side reports its total when
  // the IMDb match lands, so Y can grow once).
  let doneSources = 0;
  let totalSources = Math.max(0, Number(sourceTotal) || 0);
  const sheetLayer = openSheet(
    displayTitle,
    `<div class="streamAddonBar" id="streamAddonBar" role="group" aria-label="Filter by source" hidden>
      <button type="button" class="addonFilterChip on" data-addon-filter="">All</button>
    </div>
    <div class="streamProgressRow" id="streamProgRow">${spin}<span id="streamProgText">Loaded 0/${totalSources} sources…</span></div>
    <small class="streamWarn streamWarnBar" id="streamWarnBar" hidden></small>
    <div class="streamScroll" id="streamContent"><div class="streamSkelList"><div class="streamSkelCard"></div><div class="streamSkelCard"></div><div class="streamSkelCard"></div></div></div>`,
    'streamSheet',
    `<button type="button" class="streamFilterBtn${!smartStreamsIsDefault() ? ' hasFilters' : ''}" id="streamFilterBtn" aria-label="Smart Streams" title="Smart Streams">${icon('sliders', 17)}</button><button type="button" class="streamRefresh spinning" id="streamRefreshBtn" aria-label="Refresh links" title="Refresh links">${icon('refresh', 19)}</button>`,
  );
  const addonBar = $('#streamAddonBar', sheetLayer);
  const progRow = $('#streamProgRow', sheetLayer);
  const progText = $('#streamProgText', sheetLayer);
  const warnBar = $('#streamWarnBar', sheetLayer);
  const content = $('#streamContent', sheetLayer);
  const filterBtn = $('#streamFilterBtn', sheetLayer);
  const skelHtml = '<div class="streamSkelList"><div class="streamSkelCard"></div><div class="streamSkelCard"></div><div class="streamSkelCard"></div></div>';
  let loading = true;
  let errorMsg = '';
  let errors = [];
  let prevFilter = '';
  let prevSsSig = smartStreamsSig();
  const paint = () => {
    if (!sheetLayer.isConnected || !content) return;
    const cfg = smartStreamCfg();
    const ssSig = smartStreamsSig(cfg);
    if (filterBtn) filterBtn.classList.toggle('hasFilters', !smartStreamsIsDefault(cfg));
    const refBtn = $('#streamRefreshBtn', sheetLayer);
    if (refBtn) refBtn.classList.toggle('spinning', loading);
    const epReq = playKeyEpisode(playKey);
    const indexed = episodeVisible(
      streamChoices.map((e, i) => ({ e, i })), epReq);
    const playable = indexed.filter(({ e }) => !isWebStream(e));
    const baseVisible = playable.length || loading ? playable : indexed;
    const visibleAll = baseVisible.filter(({ e }) => passesSmartFilters(e, cfg));
    const hiddenBySmart = Math.max(0, baseVisible.length - visibleAll.length);
    const sources = [];
    for (const { e } of visibleAll) {
      const src = entrySource(e);
      if (src.key && !sources.some((x) => x.key === src.key)) sources.push(src);
    }
    if (activeFilter && !sources.some((x) => x.key === activeFilter)) activeFilter = '';
    const barSig = activeFilter + '|' + sources.map((x) => x.key).join('\u0001');
    if (addonBar.dataset.sig !== barSig) {
      addonBar.dataset.sig = barSig;
      addonBar.innerHTML = [
        `<button type="button" class="addonFilterChip${!activeFilter ? ' on' : ''}" data-addon-filter="">All</button>`,
        ...sources.map((src) => `<button type="button" class="addonFilterChip${activeFilter === src.key ? ' on' : ''}" data-addon-filter="${html(src.key)}">${html(src.name)}</button>`),
      ].join('');
      $$('[data-addon-filter]', addonBar).forEach((b) => b.addEventListener('click', () => {
        activeFilter = b.dataset.addonFilter || '';
        paint();
      }));
    }
    addonBar.hidden = sources.length <= 0;
    const visible = sortPickerEntries(activeFilter
      ? visibleAll.filter(({ e }) => entrySource(e).key === activeFilter)
      : visibleAll, lastUrl, cfg);
    if (progRow) progRow.hidden = !loading;
    if (progText && loading) progText.textContent = `Loaded ${Math.min(doneSources, totalSources)}/${totalSources} sources… ${visibleAll.length} found${hiddenBySmart ? ` (${hiddenBySmart} hidden)` : ''}`;
    if (warnBar) {
      warnBar.hidden = !errors.length || !visible.length;
      if (!warnBar.hidden) warnBar.textContent = `Failed: ${errors.join(' · ')}`;
    }
    const filterChanged = activeFilter !== prevFilter || ssSig !== prevSsSig;
    prevFilter = activeFilter;
    prevSsSig = ssSig;
    const sig = [loading ? 1 : 0, activeFilter, ssSig, errorMsg,
      errors.join(','), hiddenBySmart, visible.map(({ i }) => i).join(',')].join('|');
    if (content.dataset.sig === sig) return;
    content.dataset.sig = sig;
    const keepScroll = content.scrollTop;
    if (loading && !visible.length) {
      if (!$('.streamSkelList', content)) content.innerHTML = skelHtml;
    } else if (!visible.length) {
      if (hiddenBySmart > 0 && !activeFilter) {
        content.innerHTML = `<div class="addonEmpty"><p>No streams match Smart Streams filters.</p>
          <small>${hiddenBySmart} stream${hiddenBySmart === 1 ? '' : 's'} hidden by your current filter settings.</small>
          <div class="streamEmptyActs">
            <button type="button" class="cta primary full" id="streamOpenSmartBtn">Smart Streams</button>
            <button type="button" class="cta full" id="streamResetSmartBtn">Reset Filters</button>
            <button type="button" class="cta full" id="streamRetryBtn">Retry</button>
          </div></div>`;
        $('#streamOpenSmartBtn', content)?.addEventListener('click', () => openSmartStreamsSheet(paint));
        $('#streamResetSmartBtn', content)?.addEventListener('click', () => { resetSmartStreams(); });
      } else {
        content.innerHTML = `<div class="addonEmpty"><p>No streams found${activeFilter ? ' for ' + html(activeFilter.replace(/^(cs3|addon):/, '')) : ''}.</p>
          ${errorMsg ? `<small class="streamErr">${html(errorMsg)}</small>` : '<small>Try another title or source.</small>'}
          <div class="streamEmptyActs"><button type="button" class="cta primary full" id="streamRetryBtn">Retry</button>
          ${btn('addons', 'Manage Addons', 'Manage Addons', 'cta full')}
          ${btn('cs3Plugins', 'CS3 Plugins', 'CS3 Plugins', 'cta full')}</div></div>`;
      }
      $('#streamRetryBtn', content)?.addEventListener('click', () => load(true));
    } else {
      patchStreamList(content, visible, lastUrl, filterChanged);
      content.dataset.painted = '1';
    }
    if (keepScroll > 0) content.scrollTop = keepScroll;
  };
  const paintSoon = rafCoalesce(paint);
  window.__repaintStreamSheet = paint;
  // Abort on close/refresh like the movie link box: the
  // addon side stops at once instead of fetching behind a
  // closed box (CS3 native work is generation-guarded).
  let loadCtrl = null;
  const obsClean = new MutationObserver(() => {
    if (!sheetLayer.isConnected) {
      obsClean.disconnect();
      if (window.__repaintStreamSheet === paint) window.__repaintStreamSheet = null;
      try { loadCtrl?.abort(); } catch (_) {}
    }
  });
  obsClean.observe($('#layers'), { childList: true });
  filterBtn?.addEventListener('click', () => openSmartStreamsSheet(paint));
  let loadGen = 0;
  const load = async (force) => {
    const gen = ++loadGen;
    try { loadCtrl?.abort(); } catch (_) {}
    const ctrl = new AbortController();
    loadCtrl = ctrl;
    loading = true;
    errorMsg = '';
    errors = [];
    streamChoices = [];
    doneSources = 0;
    totalSources = Math.max(0, Number(sourceTotal) || 0);
    paint();
    try {
      // Progressive: whichever side (addon/CS3) lands first
      // shows at once; the slower side appends when ready
      // (KING 2026-12-23).
      const entries = await fetchEntries(force, (fresh) => {
        if (gen !== loadGen || !sheetLayer.isConnected) return;
        streamChoices = dedupeEntries([...streamChoices, ...(fresh || [])]);
        paintSoon();
      }, (msg) => {
        if (gen !== loadGen || !sheetLayer.isConnected) return;
        if (msg && !errors.includes(msg)) { errors.push(msg); paintSoon(); }
      }, ctrl.signal, (prog) => {
        if (gen !== loadGen || !sheetLayer.isConnected) return;
        if (prog?.totalDelta) totalSources += prog.totalDelta;
        if (prog?.doneDelta) doneSources += prog.doneDelta;
        paintSoon();
      });
      appLog('LINKS', 'picker done count=' +
        dedupeEntries(entries || []).length + ' force=' + !!force);
      if (gen !== loadGen || !sheetLayer.isConnected) return;
      streamChoices = dedupeEntries(entries || []);
    } catch (e) {
      appLog('LINKS', 'picker fail ' + ((e && e.message) || e));
      if (gen !== loadGen) return;
      if (!streamChoices.length) errorMsg = e?.message || 'Failed to load streams';
    }
    if (gen !== loadGen) return;
    loading = false;
    paint();
  };
  $('#streamRefreshBtn', sheetLayer).addEventListener('click', () => load(true));
  await load(false);
}



// CS3 links on Stremio detail too (KING 2026-12-23): title
// strict match, year/type check happens in cs3.js.
function cs3CrossOpts(mediaType, stremioId, displayTitle, playKey, imdbId, force = false) {
  const baseItem = getItem(playKey && playKey.includes('|') ? playKey.split('|')[0] : playKey);
  let season = 0; let episode = 0;
  const m1 = String(stremioId || '').match(/:(\d+):(\d+)$/);
  const m2 = String(playKey || '').match(/\|s(\d+)e(\d+)$/i);
  if (m1) { season = Number(m1[1]); episode = Number(m1[2]); }
  else if (m2) { season = Number(m2[1]); episode = Number(m2[2]); }
  // A pruned remembered copy makes getItem answer with the
  // bare id as the name: cross search then searched for the
  // tt id itself and no CS3 link ever matched. The display
  // title (episode suffix stripped) is the real title.
  const baseName = String(baseItem?.name || '').trim();
  const title = (baseName && baseName !== String(baseItem?.id || '') &&
      !/^tt\d+$/.test(baseName))
    ? baseName
    : String(displayTitle || '').replace(/\s*·\s*S\d+\s*E\d+.*$/i, '').trim();
  // Series releaseInfo is a range (2017-2020): a CS3 detail
  // year is often a season year inside that range, and the
  // old first-year +-1 gate dropped the match whole.
  const years = String(baseItem?.releaseInfo || baseItem?.year || '')
    .match(/\b(19|20)\d{2}\b/g) || [];
  return {
    type: mediaType,
    title,
    year: Number(years[0]) || 0,
    yearEnd: Number(years[years.length - 1]) || 0,
    season, episode, playKey, displayTitle,
    imdbId: imdbId || baseItem?.imdbId || baseItem?.imdb_id ||
      (/^tt\d+$/.test(String(baseItem?.id || '')) ? baseItem.id : ''),
    force,
  };
}

async function autoPlay(mediaType, stremioId, displayTitle, playKey, imdbId) {
  if (streamSheetOpen() || $('.layer.playLoading')) return;
  const eligible = streamAddons(mediaType, stremioId, imdbId);
  appLog('LINKS', 'autoplay start ' + mediaType + ' "' +
    String(displayTitle).slice(0, 60) + '" addons=' + eligible.length +
    ' cs3=' + Cs3.installed().length);
  if (!eligible.length && !Cs3.installed().length) {
    appLog('LINKS', 'autoplay no source, picker');
    openStreamPicker(mediaType, stremioId, displayTitle, playKey, imdbId);
    return;
  }
  if (activeStreamAbort) {
    try { activeStreamAbort.abort(); } catch (_) {}
  }
  const ctrl = new AbortController();
  activeStreamAbort = ctrl;
  // Play tap: no link box. Links fetch hidden behind a plain
  // loading screen, then the player opens directly
  // (KING 2026-12-22). Same pick rules as before.
  const sheetLayer = document.createElement('section');
  sheetLayer.className = 'layer playLoading';
  // Poster-first like the player itself (KING 2026-12-22):
  // fetch happens behind the title poster, not a black screen.
  const baseItem = getItem(playKey && playKey.includes('|') ? playKey.split('|')[0] : playKey);
  const posterUrl = baseItem?.background || baseItem?.poster || '';
  const logoUrl = baseItem?.logo || '';
  sheetLayer.innerHTML = `${!logoUrl && posterUrl ? `<img class="playLoadingPoster" alt="" src="${html(posterUrl)}">` : ''}
    <div class="playLoadingShade"></div>
    <div class="playLoadingInner">
    ${logoUrl
      ? `<img class="playLoadingLogo" alt="${html(displayTitle)}" src="${html(logoUrl)}" onerror="this.outerHTML='<p class=playLoadingTitle>${html(displayTitle)}</p>'">`
      : `<p class="playLoadingTitle">${html(displayTitle)}</p>`}
    <small id="autoPlayMsg">Finding the fastest link…</small>${spin}</div>`;
  $('#layers').appendChild(sheetLayer);
  const obs = new MutationObserver(() => {
    if (!sheetLayer.isConnected) {
      obs.disconnect();
      if (activeStreamAbort === ctrl) {
        activeStreamAbort = null;
        try { ctrl.abort(); } catch (_) {}
      }
    }
  });
  obs.observe($('#layers'), { childList: true });

  // Playing from CW brought no metadata, episodes didn't
  // show in the player (KING 2026-12-22): fetch series
  // metadata along with the streams too.
  const metaPromise = (mediaType === 'series' && playKey && playKey.includes('|'))
    ? (async () => {
        const baseKey = playKey.split('|')[0];
        if (seriesEpisodesMap.get(baseKey)?.videos?.length) return;
        const sid = imdbId || baseKey.slice(baseKey.indexOf(':') + 1);
        const meta = await Stremio.fetchMeta(
          S.addons.filter((a) => a.enabled !== false), 'series', sid, displayTitle,
        ).catch(() => null);
        if (meta && Array.isArray(meta.videos) && meta.videos.length) {
          seriesEpisodesMap.set(baseKey, {
            seriesId: sid,
            seriesName: meta.name || displayTitle,
            background: meta.background || meta.poster || '',
            poster: meta.poster || '',
            videos: meta.videos.filter((v) => v && v.id),
          });
          rememberItem(meta);
        }
      })()
    : Promise.resolve();

  const entries = [];
  const seen = new Set();
  let done = 0;
  let firstPickableAt = 0;
  const startedAt = Date.now();
  // Source counting: every eligible addon and every
  // installed CS3 plugin is one source (CS3 used to count
  // as 1 however many plugins were searched).
  const cs3Count = Cs3.installed().length;
  const totalJobs = eligible.length + cs3Count;
  let cs3Done = !cs3Count;
  const cs3Job = cs3Count ? (async () => {
    let sawPartial = false;
    const addCross = (list) => {
      if (ctrl.signal.aborted) return;
      for (const e of list || []) {
        if (streamDedupKey(e.stream)) entries.push(e);
      }
    };
    try {
      const cross = await Cs3.crossEntries({
        ...cs3CrossOpts(mediaType, stremioId, displayTitle, playKey, imdbId),
        onPartial: (list) => { sawPartial = true; addCross(list); },
      });
      if (!sawPartial) addCross(cross);
    } catch (_) {}
    cs3Done = true;
    done += cs3Count;
  })() : Promise.resolve();
  const allDone = Promise.all([cs3Job, ...eligible.map(async (addon) => {
    try {
      const r = await Stremio.fetchStreamsFromAddon(addon, mediaType, stremioId, {
        force: false, signal: ctrl.signal, imdbId,
      });
      if (!ctrl.signal.aborted) {
        for (const st of r.streams) {
          if (streamDedupKey(st)) {
            entries.push({ stream: st, addonName: r.addonName, playKey, displayTitle, imdbId });
          }
        }
      }
    } catch (_) { /* one addon failing must not block auto play */ }
    done++;
    const msg = $('#autoPlayMsg', sheetLayer);
    if (msg && done < totalJobs) msg.textContent = `Finding the fastest link… (${done}/${totalJobs})`;
  })]);
  // Pick as soon as a playable link is in and a short grace
  // window for better links has passed: waiting for every addon
  // meant one slow addon (18s timeout + retry) held playback
  // hostage even with a good link already found.
  const epReq0 = playKeyEpisode(playKey);
  const smartCfg0 = smartStreamCfg();
  const hasPickable = () => entries.some((e) => {
    const st = e.stream;
    if (!st.url || !/^https?:\/\//i.test(st.url) || isLandingPageUrl(st.url)) return false;
    // Wrong-episode/CAM links must not start the grace clock:
    // pick would filter them out and open the picker while the
    // right links were still fetching.
    if (epReq0 && episodeMismatch(st, epReq0.season, epReq0.episode)) return false;
    if (smartCfg0.hideLowQuality && isCamStream(st)) return false;
    return passesSmartFilters(e, smartCfg0, { ignoreMaxResForAuto: true });
  });
  const hasMagnet = () => !smartCfg0.instantOnly && entries.some((e) => !!e.stream?.infoHash && !e.stream?.url);
  await Promise.race([
    allDone,
    new Promise((r) => setTimeout(r, 20000)),
    (async () => {
      while (done < totalJobs && !ctrl.signal.aborted) {
        if (hasPickable()) {
          if (!firstPickableAt) firstPickableAt = Date.now();
          if (cs3Done && Date.now() - firstPickableAt >= 1800) return;
          if (Date.now() - startedAt >= 8000) return;
        } else if (hasMagnet() && Date.now() - startedAt >= 10000) {
          return;
        }
        await new Promise((r) => setTimeout(r, 200));
      }
    })(),
  ]);
  obs.disconnect();
  appLog('LINKS', 'autoplay fetch done entries=' + entries.length +
    ' jobs=' + done + '/' + totalJobs + ' ms=' +
    (Date.now() - startedAt));
  if (!sheetLayer.isConnected) return;
  // Stop any still-running addon fetches; the pick is made.
  try { ctrl.abort(); } catch (_) {}
  if (activeStreamAbort === ctrl) activeStreamAbort = null;

  await pickFastestAndLaunch(entries, sheetLayer, playKey, metaPromise, () =>
    openStreamPicker(mediaType, stremioId, displayTitle, playKey, imdbId));
}
// Shared stream pick driven strictly by Smart Streams settings
// (plus safety guards: valid direct URL, dedupe, episode match, alive probe).
async function pickFastestAndLaunch(entries, sheetLayer, playKey, metaPromise, onNoCandidates) {
  const pickStartedAt = Date.now();
  const cfg = smartStreamCfg();
  const epReq = playKeyEpisode(playKey);
  const addonOrder = new Map();
  if (cfg.sort === 'addon') {
    for (const e of entries) {
      const k = entrySource(e).key || '';
      if (!addonOrder.has(k)) addonOrder.set(k, addonOrder.size);
    }
  }
  entries = dedupeEntries(entries);
  const playable = entries
    .map((e, i) => ({ e, i, score: autoPlayScore(e.stream, cfg) }))
    .filter(({ e }) => {
      const st = e.stream;
      return st.url && /^https?:\/\//i.test(st.url) && !isLandingPageUrl(st.url);
    });
  let candidates = playable.filter(({ e }) =>
    // Wrong episode never plays, however fast it answers.
    !(epReq && episodeMismatch(e.stream, epReq.season, epReq.episode)));
  if (!candidates.length && playable.length && epReq) {
    // Season-pack fallback: auto-play only explicitly pack-labelled links.
    candidates = playable.filter(({ e }) => {
      const txt = [e.stream.name, e.stream.title, e.stream.description,
        e.stream.behaviorHints?.filename].filter(Boolean).join(' ');
      const m = txt.match(/\bs(\d{1,2})[ ._-]?e\d{1,3}\b/i);
      return m && Number(m[1]) === epReq.season &&
        /\b(pack|complete|full\s*(season|series))\b/i.test(txt);
    });
  }
  // Low quality / CAM filtering follows Smart Streams Hide low quality toggle only.
  if (cfg.hideLowQuality) {
    const clean = candidates.filter(({ e }) => !isCamStream(e.stream));
    if (clean.length) candidates = clean;
    else if (candidates.length) {
      sheetLayer.remove();
      appLog('LINKS', 'pick blocked low quality only entries=' + entries.length);
      notify('Only low-quality links found — pick manually');
      if (onNoCandidates) onNoCandidates();
      return;
    }
  }
  // Apply Smart Streams chip/instant filters (safe fallback if nothing matches on this title).
  let smartFallbackUsed = false;
  const hasChipOrInstant = cfg.instantOnly || cfg.res.length || cfg.hdr.length ||
    cfg.video.length || cfg.audio.length || cfg.source.length;
  if (hasChipOrInstant && candidates.length) {
    const smartMatches = candidates.filter(({ e }) =>
      passesSmartFilters(e, cfg, { ignoreMaxResForAuto: true, ignoreLowQuality: true }));
    if (smartMatches.length) candidates = smartMatches;
    else smartFallbackUsed = true;
  }
  // Resolution cap strictly follows Smart Streams Highest resolution (or 4K chip).
  const allow4k = cfg.maxRes === '2160' || cfg.res.includes('4k');
  const heightCap = allow4k ? 2160 : autoHeightCap(cfg);
  const overHeight = candidates.filter(({ e }) => streamHeight(e.stream) > heightCap);
  if (overHeight.length && overHeight.length < candidates.length) {
    candidates = candidates.filter((c) => !overHeight.includes(c));
  } else {
    overHeight.length = 0;
  }
  // File size cap strictly follows Smart Streams FILE SIZE (Any = uncapped).
  const CAP = cfg.maxSizeGb > 0 ? cfg.maxSizeGb * 1024 * 1024 * 1024 : 0;
  const underCap = CAP > 0 ? candidates.filter(({ e }) => {
    const sz = streamSizeBytes(e.stream);
    return !sz || sz <= CAP;
  }) : candidates;
  const overCap = CAP > 0 && underCap.length
    ? candidates.filter((c) => !underCap.includes(c)) : [];
  if (CAP > 0) {
    if (underCap.length) candidates = underCap;
    else {
      candidates = [...candidates].sort((a, b) =>
        streamSizeBytes(a.e.stream) - streamSizeBytes(b.e.stream)).slice(0, 5);
    }
  }
  if (!candidates.length) {
    sheetLayer.remove();
    appLog('LINKS', 'pick no playable entries=' + entries.length);
    notify('No playable link — pick manually');
    if (onNoCandidates) onNoCandidates();
    return;
  }
  if (smartFallbackUsed) {
    notify('No streams matched Smart Streams — playing best available');
  }

  // Probe the top 10 strictly in Smart Streams order.
  const byScore = [...candidates].sort((a, b) => {
    if (cfg.sort === 'addon') {
      const ga = addonOrder.get(entrySource(a.e).key || '') ?? 9999;
      const gb = addonOrder.get(entrySource(b.e).key || '') ?? 9999;
      return ga - gb || a.i - b.i;
    }
    if (cfg.sort === 'smallest') {
      const sa = streamSizeBytes(a.e.stream) || Number.MAX_SAFE_INTEGER;
      const sb = streamSizeBytes(b.e.stream) || Number.MAX_SAFE_INTEGER;
      return sa - sb || b.score - a.score;
    }
    if (cfg.sort === 'largest') {
      const sa = streamSizeBytes(a.e.stream) || -1;
      const sb = streamSizeBytes(b.e.stream) || -1;
      return sb - sa || b.score - a.score;
    }
    return b.score - a.score;
  });
  const probeSet = byScore.slice(0, 10);
  if (candidates.length === 1 && probeSet.length === 1) {
    const only = candidates[0].e;
    const tail = entries.filter((e) => e !== only &&
      !(epReq && episodeMismatch(e.stream, epReq.season, epReq.episode)));
    streamChoices = dedupeEntries([only, ...tail]);
    appLog('LINKS', 'pick single candidate, skip probe');
    launchStream(0);
    return;
  }
  const msg = $('#autoPlayMsg', sheetLayer);
  if (msg) msg.textContent = 'Checking fastest link…';
  appLog('LINKS', 'pick candidates=' + candidates.length +
    ' probe=' + probeSet.length + ' sort=' + cfg.sort);
  const probeResults = await probeLinkLatencies(probeSet);
  appLog('LINKS', 'pick probe done ms=' + (Date.now() - pickStartedAt));
  if (!sheetLayer.isConnected) return;
  const latencyByIndex = new Map();
  const kbpsByIndex = new Map();
  const probeSizeByIndex = new Map();
  if (Array.isArray(probeResults)) {
    for (const r of probeResults) {
      if (r && r.ok && Number(r.ms) >= 0) {
        latencyByIndex.set(Number(r.i), Number(r.ms));
        kbpsByIndex.set(Number(r.i), Number(r.kbps) || 0);
        if (Number(r.size) > 0) probeSizeByIndex.set(Number(r.i), Number(r.size));
      }
    }
  }
  const realSize = (c) => probeSizeByIndex.get(c.i) || streamSizeBytes(c.e.stream);
  // Least buffering: download speed per GB of file (a fast
  // server feeding a huge file still buffers), latency added.
  const bufferCost = (c) => {
    const kbps = kbpsByIndex.get(c.i) || 0;
    const baseCap = CAP > 0 ? CAP : 3 * 1024 * 1024 * 1024;
    const sizeGb = Math.max(0.3, (realSize(c) || baseCap) / (1024 * 1024 * 1024));
    const speedPerGb = kbps > 0 ? kbps / sizeGb : 0;
    return latencyByIndex.get(c.i) + (speedPerGb > 0 ? 400000 / speedPerGb : 4000);
  };

  let ordered;
  if (latencyByIndex.size) {
    ordered = probeSet
      .filter(({ i }) => latencyByIndex.has(i))
      .sort((a, b) => {
        if (CAP > 0) {
          const oa = realSize(a) > CAP ? 1 : 0;
          const ob = realSize(b) > CAP ? 1 : 0;
          if (oa !== ob) return oa - ob;
        }
        if (cfg.sort === 'quality' || cfg.sort === 'largest') {
          if (b.score !== a.score) return b.score - a.score;
          return bufferCost(a) - bufferCost(b);
        }
        if (cfg.sort === 'smallest') {
          const sa = realSize(a) || Number.MAX_SAFE_INTEGER;
          const sb = realSize(b) || Number.MAX_SAFE_INTEGER;
          if (sa !== sb) return sa - sb;
          return bufferCost(a) - bufferCost(b);
        }
        if (cfg.sort === 'addon') {
          const ga = addonOrder.get(entrySource(a.e).key || '') ?? 9999;
          const gb = addonOrder.get(entrySource(b.e).key || '') ?? 9999;
          return ga - gb || a.i - b.i;
        }
        const d = bufferCost(a) - bufferCost(b);
        if (Math.abs(d) > 150) return d;
        return b.score - a.score;
      });
  } else {
    // Probe unavailable/all failed: follow Smart Streams order directly.
    ordered = byScore;
  }

  // Player source list follows the same order, so a dead
  // fastest link auto-switches to the next-fastest source.
  // Fallback order: probed winners, then unprobed candidates
  // by score, then probe-failed, then CAM/over-cap last — a
  // dead fastest link must not retry dead/CAM before good ones.
  const orderedSet = new Set(ordered);
  const probeFailed = probeSet.filter((c) => !latencyByIndex.has(c.i) && !orderedSet.has(c));
  const unprobed = byScore.filter((c) => !probeSet.includes(c) && !orderedSet.has(c));
  // Player source tail: wrong-episode links never enter the
  // list at all, CAM sits at the very end.
  const tail = entries.filter((e) => !candidates.some((c) => c.e === e) &&
    !overCap.some((c) => c.e === e) &&
    !overHeight.some((c) => c.e === e) &&
    !(epReq && episodeMismatch(e.stream, epReq.season, epReq.episode)));
  streamChoices = dedupeEntries([
    ...ordered.map(({ e }) => e),
    ...unprobed.map(({ e }) => e),
    ...probeFailed.map(({ e }) => e),
    ...overCap.map(({ e }) => e),
    ...overHeight.map(({ e }) => e),
    ...tail.filter((e) => !isCamStream(e.stream)),
    ...tail.filter((e) => isCamStream(e.stream)),
  ]);
  const addonSubsP = Stremio.hasSubtitleAddon(S.addons)
    ? Stremio.fetchSubtitlesFromAddons(
        S.addons.filter((a) => a.enabled !== false),
        mediaType,
        [stremioId, imdbId].filter(Boolean),
      ).catch(() => [])
    : Promise.resolve([]);
  await Promise.race([
    metaPromise,
    new Promise((r) => setTimeout(r, 800)),
  ]);
  const addonSubs = await Promise.race([
    addonSubsP,
    new Promise((r) => setTimeout(() => r([]), 1200)),
  ]);
  if (addonSubs.length && streamChoices.length) {
    const first = streamChoices[0];
    if (first?.stream) {
      const existing = Array.isArray(first.stream.subtitles) ? first.stream.subtitles : [];
      const seenSub = new Set(existing.map((x) => x?.url).filter(Boolean));
      first.stream.subtitles = [
        ...existing,
        ...addonSubs.filter((x) => x?.url && !seenSub.has(x.url)),
      ].slice(0, 20);
    }
  }
  launchStream(0);
}

// Series Play resolves an episode first: the one in progress, else S1 E1.
async function resolveSeriesEpisode(item) {
  const baseKey = `series:${item.id}`;
  let videos = seriesEpisodesMap.get(baseKey)?.videos;
  if (!Array.isArray(videos) || !videos.length) {
    const meta = await Stremio.fetchMeta(S.addons, 'series', item.id);
    videos = Array.isArray(meta?.videos) ? meta.videos.filter((v) => v && v.id) : [];
    if (videos.length) {
      seriesEpisodesMap.set(baseKey, {
        seriesId: item.id, seriesName: item.name, background: item.background || '', poster: item.poster || '', videos,
      });
    }
  }
  if (!videos.length) return null;
  const lastEpId = getLastPlayedEpisodeId(baseKey);
  let ep = lastEpId ? videos.find((v) => v.id === lastEpId) : null;
  if (!ep) {
    const sorted = [...videos].sort((a, b) =>
      (Number(a.season ?? 1) - Number(b.season ?? 1)) ||
      (Number(a.episode ?? a.number ?? 0) - Number(b.episode ?? b.number ?? 0)));
    ep = sorted.find((v) => Number(v.season ?? 1) > 0) || sorted[0];
  }
  const label = `${item.name} · S${Number(ep.season ?? 1)} E${Number(ep.episode ?? ep.number ?? 0)}`;
  return { epId: ep.id, label, playKey: `${baseKey}|${ep.id}` };
}

async function playTitleAction(key, manual) {
  const item = getItem(key);
  if (!item) return;
  if (item.cs3Plugin) { playTitleCs3(key, manual); return; }
  if (item.type === 'series') {
    const ep = await resolveSeriesEpisode(item).catch(() => null);
    if (!ep) { openDetail(key); return; }
    if (manual) openStreamPicker('series', ep.epId, ep.label, ep.playKey, item.imdbId || item.imdb_id || item.id);
    else autoPlay('series', ep.epId, ep.label, ep.playKey, item.imdbId || item.imdb_id || item.id);
  } else if (manual) {
    openStreamPicker('movie', item.id, item.name, key, item.imdbId || item.imdb_id || item.id);
  } else {
    autoPlay('movie', item.id, item.name, key, item.imdbId || item.imdb_id || item.id);
  }
}

async function openStreamPicker(mediaType, stremioId, displayTitle, playKey, imdbId, force = false) {
  Cs3?.cancelPrefetch?.();
  closeStreamSheets();
  const eligible = streamAddons(mediaType, stremioId, imdbId);
  appLog('LINKS', 'stream picker open ' + mediaType + ' "' +
    String(displayTitle).slice(0, 60) + '" addons=' + eligible.length +
    ' cs3=' + Cs3.installed().length);
  if (!eligible.length && !Cs3.installed().length) {
    appLog('LINKS', 'stream picker no streaming addon');
    openSheet(
      'No Streaming Addon',
      `<p class="overview">Add a Stremio streaming addon in Settings to load streams for <strong>${html(displayTitle)}</strong>.</p>
       <div style="margin-top:14px;">${btn('addons', 'Add Stremio Addon', 'Add Stremio Addon', 'cta primary full')}</div>`,
      'streamSheet noAddonSheet',
    );
    return;
  }

  if (activeStreamAbort) {
    try { activeStreamAbort.abort(); } catch (_) {}
  }
  let abortCtrl = null;

  const lastUrl = getLastLink(playKey)?.url || '';
  let activeAddonFilter = '';
  const sheetLayer = openSheet(
    displayTitle,
    `<div class="streamAddonBar" id="streamAddonBar" role="group" aria-label="Filter by addon" hidden>
      <button type="button" class="addonFilterChip on" data-addon-filter="">All</button>
    </div>
    <div class="streamProgressRow" id="streamProgRow">${spin}<span id="streamProgText">Loaded 0/${eligible.length + Cs3.installed().length} sources…</span></div>
    <small class="streamWarn streamWarnBar" id="streamWarnBar" hidden></small>
    <div class="streamScroll" id="streamContent"><div class="streamSkelList"><div class="streamSkelCard"></div><div class="streamSkelCard"></div><div class="streamSkelCard"></div></div></div>`,
    'streamSheet',
    // Smart Streams + Refresh sit beside the title, before Close.
    `<button type="button" class="streamFilterBtn${!smartStreamsIsDefault() ? ' hasFilters' : ''}" id="streamFilterBtn" aria-label="Smart Streams" title="Smart Streams">${icon('sliders', 17)}</button><button type="button" class="streamRefresh spinning" id="streamRefreshBtn" aria-label="Refresh links" title="Refresh links">${icon('refresh', 19)}</button>`,
  );
  const addonBar = $('#streamAddonBar', sheetLayer);
  const progRow = $('#streamProgRow', sheetLayer);
  const progText = $('#streamProgText', sheetLayer);
  const warnBar = $('#streamWarnBar', sheetLayer);
  const content = $('#streamContent', sheetLayer);
  const filterBtn = $('#streamFilterBtn', sheetLayer);
  const skelHtml = '<div class="streamSkelList"><div class="streamSkelCard"></div><div class="streamSkelCard"></div><div class="streamSkelCard"></div></div>';
  let prevAddonFilter = '';
  let prevSsSig = smartStreamsSig();
  // Refresh reloads links live inside this same box — it never closes/reopens.
  $('#streamRefreshBtn', sheetLayer).addEventListener('click', () => loadStreams(true));

  const renderAddonChips = (visibleEntries) => {
    if (!addonBar) return;
    const sources = [];
    for (const { e } of visibleEntries) {
      const src = entrySource(e);
      if (src.key && !sources.some((x) => x.key === src.key)) sources.push(src);
    }
    if (activeAddonFilter && !sources.some((x) => x.key === activeAddonFilter)) activeAddonFilter = '';
    const chipsHtml = [
      `<button type="button" class="addonFilterChip${!activeAddonFilter ? ' on' : ''}" data-addon-filter="">All</button>`,
      ...sources.map((src) => `<button type="button" class="addonFilterChip${activeAddonFilter === src.key ? ' on' : ''}" data-addon-filter="${html(src.key)}">${html(src.name)}</button>`),
    ].join('');
    const sig = `${activeAddonFilter}|${sources.map((x) => x.key).join('\u0001')}`;
    if (addonBar.dataset.sig !== sig) {
      addonBar.dataset.sig = sig;
      addonBar.innerHTML = chipsHtml;
      $$('[data-addon-filter]', addonBar).forEach((b) => {
        b.addEventListener('click', () => {
          activeAddonFilter = b.dataset.addonFilter || '';
          paintSheet();
        });
      });
    }
    addonBar.hidden = sources.length <= 0;
  };

  streamChoices = [];
  let seenKeys = new Set();
  let errors = [];
  let doneCount = 0;
  // Captured at load start: recomputing installed() on every
  // paint could shrink the total mid-fetch and end loading
  // before fetching actually finished (KING 2026-12-23).
  // Every eligible addon and every installed CS3 plugin is
  // one source (CS3 used to count as 1 in total).
  let cs3Count = Cs3.installed().length;
  let totalJobs = eligible.length + cs3Count;

  const paintSheet = () => {
    // After loading finishes activeStreamAbort is null; chip taps
    // must still repaint (KING 2026-12-22).
    if (!sheetLayer.isConnected || !content) return;
    if (activeStreamAbort && abortCtrl && activeStreamAbort !== abortCtrl) return;
    const stillLoading = doneCount < totalJobs;

    const refBtn = $('#streamRefreshBtn', sheetLayer);
    if (refBtn) refBtn.classList.toggle('spinning', stillLoading);

    const progressHtml = stillLoading
      ? `<div class="streamProgressRow">${spin}<span>Loaded ${doneCount}/${totalJobs} sources…</span></div>`
      : '';

    const warnHtml = errors.length
      ? `<small class="streamWarn">Failed: ${html(errors.join(' · '))}</small>`
      : '';

    // Hide WEB links whenever a playable link exists; if WEB is all there is,
    // show them (at the bottom) instead of an empty box. Original indexes are
    // kept so pick/external still point at the right stream.
    const cfg = smartStreamCfg();
    const ssSig = smartStreamsSig(cfg);
    if (filterBtn) filterBtn.classList.toggle('hasFilters', !smartStreamsIsDefault(cfg));
    const epReq = playKeyEpisode(playKey);
    const indexed = episodeVisible(
      streamChoices.map((e, i) => ({ e, i })), epReq);
    const playable = indexed.filter(({ e }) => !isWebStream(e));
    const baseVisible = playable.length || stillLoading ? playable : indexed;
    const visibleAll = baseVisible.filter(({ e }) => passesSmartFilters(e, cfg));
    const hiddenBySmart = Math.max(0, baseVisible.length - visibleAll.length);
    renderAddonChips(visibleAll);
    const visible = sortPickerEntries(activeAddonFilter
      ? visibleAll.filter(({ e }) => entrySource(e).key === activeAddonFilter)
      : visibleAll, lastUrl, cfg);

    if (progRow) progRow.hidden = !stillLoading;
    if (progText && stillLoading) progText.textContent = `Loaded ${doneCount}/${totalJobs} sources…${hiddenBySmart ? ` (${hiddenBySmart} hidden)` : ''}`;
    if (warnBar) {
      warnBar.hidden = !errors.length || !visible.length;
      if (!warnBar.hidden) warnBar.textContent = `Failed: ${errors.join(' · ')}`;
    }
    const filterChanged = activeAddonFilter !== prevAddonFilter || ssSig !== prevSsSig;
    prevAddonFilter = activeAddonFilter;
    prevSsSig = ssSig;

    // A source finishing only moves the progress counter; the
    // list itself updates incrementally with zero DOM reset flicker.
    const sig = [stillLoading ? 1 : 0, activeAddonFilter, ssSig,
      errors.join(','), hiddenBySmart, visible.map(({ i }) => i).join(',')].join('|');
    if (content.dataset.sig === sig) return;
    content.dataset.sig = sig;
    const keepScroll = content.scrollTop;
    if (!visible.length) {
      if (stillLoading) {
        if (!$('.streamSkelList', content)) content.innerHTML = skelHtml;
      } else if (hiddenBySmart > 0 && !activeAddonFilter) {
        content.innerHTML = `<div class="addonEmpty">
          <p>No streams match Smart Streams filters.</p>
          <small>${hiddenBySmart} stream${hiddenBySmart === 1 ? '' : 's'} hidden by your current filter settings.</small>
          <div class="streamEmptyActs">
            <button type="button" class="cta primary full" id="streamOpenSmartBtn">Smart Streams</button>
            <button type="button" class="cta full" id="streamResetSmartBtn">Reset Filters</button>
            <button type="button" class="cta full" id="streamRetryBtn">Retry</button>
          </div>
        </div>`;
        $('#streamOpenSmartBtn', content)?.addEventListener('click', () => openSmartStreamsSheet(paintSheet));
        $('#streamResetSmartBtn', content)?.addEventListener('click', () => { resetSmartStreams(); });
      } else {
        content.innerHTML = `<div class="addonEmpty">
          <p>No streams found${activeAddonFilter ? ' for ' + html(activeAddonFilter.replace(/^(cs3|addon):/, '')) : ''}.</p>
          ${errors.length ? `<small class="streamErr">${html(errors.join(' · '))}</small>` : '<small>Try another title or add more streaming addons.</small>'}
          <div class="streamEmptyActs">
            <button type="button" class="cta primary full" id="streamRetryBtn">Retry</button>
            ${btn('addons', 'Manage Addons', 'Manage Addons', 'cta full')}
            ${btn('cs3Plugins', 'CS3 Plugins', 'CS3 Plugins', 'cta full')}
          </div>
        </div>`;
      }
    } else {
      patchStreamList(content, visible, lastUrl, filterChanged);
      content.dataset.painted = '1';
    }

    // Progressive re-render must not yank the list back to top
    // while the user is scrolling through links.
    if (keepScroll > 0) content.scrollTop = keepScroll;
    const retryBtn = $('#streamRetryBtn', content);
    if (retryBtn) retryBtn.addEventListener('click', () => loadStreams(true));
  };
  const paintSheetSoon = rafCoalesce(paintSheet);
  window.__repaintStreamSheet = paintSheet;
  filterBtn?.addEventListener('click', () => openSmartStreamsSheet(paintSheet));

  // Abort pending addon fetches immediately if user closes the sheet
  const obs = new MutationObserver(() => {
    if (!sheetLayer.isConnected) {
      obs.disconnect();
      if (window.__repaintStreamSheet === paintSheet) window.__repaintStreamSheet = null;
      if (abortCtrl && activeStreamAbort === abortCtrl) {
        activeStreamAbort = null;
        try { abortCtrl.abort(); } catch (_) {}
      }
    }
  });
  obs.observe($('#layers'), { childList: true });

  // One load pass over all addons, rendering progressively as each responds.
  // Refresh runs this again in place: previous fetches abort, the box, title
  // stays exactly as it is.
  const loadStreams = async (forceFetch) => {
    const loadStartedAt = Date.now();
    appLog('LINKS', 'stream picker fetch force=' + !!forceFetch);
    if (abortCtrl) {
      try { abortCtrl.abort(); } catch (_) {}
    }
    const ctrl = new AbortController();
    abortCtrl = ctrl;
    activeStreamAbort = ctrl;
    streamChoices = [];
    seenKeys = new Set();
    errors = [];
    doneCount = 0;
    cs3Count = Cs3.installed().length;
    totalJobs = eligible.length + cs3Count;
    const loadCs3Count = cs3Count;
    paintSheet();
    const cs3Job = loadCs3Count ? (async () => {
      const addCross = (list) => {
        if (ctrl.signal.aborted || activeStreamAbort !== ctrl) return;
        const fresh = (list || []).filter((e) => streamDedupKey(e.stream));
        if (!fresh.length) return;
        // Headers copy wins over a bare duplicate.
        streamChoices = dedupeEntries([...streamChoices, ...fresh]);
        paintSheetSoon();
      };
      try {
        const cross = await Cs3.crossEntries({
          ...cs3CrossOpts(mediaType, stremioId, displayTitle, playKey, imdbId, forceFetch),
          onPartial: addCross,
        });
        addCross(cross);
      } catch (e) {
        // CS3 side failure shows in the same Failed line as
        // addon failures; it used to vanish silently.
        if (!ctrl.signal.aborted) {
          errors.push(`CloudStream: ${e?.message || 'No links'}`);
        }
      }
      if (activeStreamAbort === ctrl) { doneCount += loadCs3Count; paintSheetSoon(); }
    })() : Promise.resolve();
    await Promise.all([cs3Job,
      ...eligible.map(async (addon) => {
        try {
          const r = await Stremio.fetchStreamsFromAddon(addon, mediaType, stremioId, {
            force: forceFetch,
            signal: ctrl.signal,
            imdbId,
          });
          if (!ctrl.signal.aborted && activeStreamAbort === ctrl) {
            const fresh = r.streams.filter((s) => streamDedupKey(s))
              .map((s) => ({ stream: s, addonName: r.addonName, playKey, displayTitle, imdbId }));
            if (fresh.length) streamChoices = dedupeEntries([...streamChoices, ...fresh]);
          }
        } catch (e) {
          if (!ctrl.signal.aborted) {
            errors.push(e?.message || `${addon.name}: failed`);
          }
        } finally {
          if (activeStreamAbort === ctrl) {
            doneCount++;
            paintSheetSoon();
          }
        }
      })]);
    // Loading ends only here, when every addon and CS3 fetch
    // has actually finished (KING 2026-12-23).
    appLog('LINKS', 'stream picker done count=' + streamChoices.length +
      ' failed=' + errors.length + ' aborted=' + ctrl.signal.aborted +
      ' ms=' + (Date.now() - loadStartedAt));
    if (activeStreamAbort === ctrl) {
      activeStreamAbort = null;
      paintSheet();
    }
  };

  // The observer stays for the sheet's whole life so closing during a live
  // refresh also aborts its fetches; it disconnects itself on removal.
  await loadStreams(force);
}

function streamActionUrl(e) {
  const s = e.stream;
  return s.url || (s.ytId ? 'https://www.youtube.com/watch?v=' + s.ytId : '') || s.externalUrl || (s.infoHash ? Stremio.buildMagnet(s, e.displayTitle) : '');
}

function launchStream(idx) {
  const entry = streamChoices[Number(idx)];
  if (!entry) return;
  const s = entry.stream;
  const targetUrl = streamActionUrl(entry);
  if (!targetUrl) {
    appLog('LINKS', 'launch invalid link "' +
      String(entry.displayTitle || '').slice(0, 60) + '"');
    notify('Invalid stream link');
    return;
  }
  const isMagnet = !s.url && !!s.infoHash;
  const isDirect = (!!s.url && /^(https?|rtsp):\/\//i.test(s.url) && !isLandingPageUrl(s.url)) || isMagnet;
  const directRows = [];
  if (isDirect) {
    // Player source list rules, whatever path built the list:
    // wrong episode out, CAM at the tail, headers copy wins.
    const epReq = playKeyEpisode(entry.playKey);
    const orderedChoices = dedupeEntries(streamChoices)
      .filter((e) => e === entry ||
        !(epReq && episodeMismatch(e.stream, epReq.season, epReq.episode)));
    const camTail = orderedChoices.filter((e) => e !== entry && isCamStream(e.stream));
    const mainChoices = orderedChoices.filter((e) => !camTail.includes(e));
    for (const e of [...mainChoices, ...camTail]) {
      const eHttp = !!e.stream?.url && /^(https?|rtsp):\/\//i.test(e.stream.url) && !isLandingPageUrl(e.stream.url);
      const eMagnet = !e.stream?.url && !!e.stream?.infoHash;
      if (!eHttp && !eMagnet) continue;
      const rowUrl = eHttp ? e.stream.url : Stremio.buildMagnet(e.stream, e.displayTitle || entry.displayTitle);
      const lbl = String(e.stream.name || e.addonName || 'Source').replace(/\s+/g, ' ').trim().slice(0, 300);
      const sub = String(e.stream.title || e.stream.description || e.addonName || '').replace(/\s+/g, ' ').trim().slice(0, 500);
      const hdrs = eHttp ? e.stream.behaviorHints?.proxyHeaders?.request : null;
      // Origin rides along so the player source list shows the
      // same Stremio/CloudStream label as the link box
      // (KING 2026-12-23). Headers stay at index 4 (null when
      // none), origin at index 5.
      // External subtitles ride at index 6 so the player can
      // offer them in the subtitle panel (CS3 subs included).
      const subs = (Array.isArray(e.stream.subtitles) ? e.stream.subtitles : [])
        .filter((x) => x && /^https?:\/\//i.test(x.url || ''))
        .slice(0, 20)
        .map((x) => ({ lang: String(x.lang || x.name || 'Subtitle'), url: x.url }));
      const row = [lbl, sub, rowUrl, e === entry ? 1 : 0,
        (hdrs && typeof hdrs === 'object' && Object.keys(hdrs).length) ? hdrs : null,
        e.cs3 ? 'CloudStream' : (eMagnet ? 'P2P' : 'Stremio'),
        subs.length ? subs : null];
      directRows.push(row);
      if (directRows.length >= 60) break;
    }
  }
  const activeHeaders = isMagnet ? null : s.behaviorHints?.proxyHeaders?.request;
  const headersJson = activeHeaders && typeof activeHeaders === 'object' ? JSON.stringify(activeHeaders) : '';
  // Loading screen into player (KING 2026-12-24): popping
  // the play-loading layer here flashed the details/home
  // underneath during the activity transition. Keep the
  // poster up (spinner/text fade via .toPlayer) until the
  // player window covers it; home is recreated on return,
  // and onAppResume clears it if the page survived.
  const top = topLayer();
  if (isDirect && native?.playStream && top?.classList.contains('playLoading')) {
    top.classList.add('toPlayer');
  } else {
    pop(true);
  }
  const baseKey = entry.playKey && entry.playKey.includes('|') ? entry.playKey.split('|')[0] : entry.playKey;
  const item = getItem(baseKey);
  const prevProg = progressMap[entry.playKey] || {};
  const poster = item?.background || item?.poster || prevProg.poster || '';
  // Title logo rides to the player loading screen; IMDb id
  // alone can still fetch one from the logo CDN, and the
  // player falls back to the app logo if it does not load.
  const titleLogo = item?.logo ||
    (/^tt\d+$/.test(entry.imdbId || '') ? `https://images.metahub.space/logo/medium/${entry.imdbId}/img` : '');
  if (item && item.id) {
    rememberItem(item);
  }
  if (entry.playKey && entry.playKey.includes('|')) {
    const epId = entry.playKey.split('|')[1];
    const cached = seriesEpisodesMap.get(baseKey);
    const epObj = cached?.videos?.find((v) => v.id === epId);
    const sn = Number(epObj?.season ?? 1);
    const en = Number(epObj?.episode ?? epObj?.number ?? 0);
    if (!S.lastEpisode || typeof S.lastEpisode !== 'object') S.lastEpisode = {};
    if (!S.lastSeason || typeof S.lastSeason !== 'object') S.lastSeason = {};
    S.lastEpisode[baseKey] = { epId, season: sn, episode: en, label: entry.displayTitle, at: Date.now() };
    S.lastSeason[baseKey] = sn;
  }
  save();
  const episodesJson = buildSeriesLaunchPayload(entry);
  appLog('LINKS', 'launch pick source=' +
    (entry.addonName || entry.stream?.name || 'source') +
    ' direct=' + isDirect + ' sources=' + directRows.length +
    ' title="' + String(entry.displayTitle || '').slice(0, 60) + '"');
  if (isPageStream(entry)) {
    // Landing page: open in the browser, never in a player.
    notify('Opening page…');
    try {
      if (native?.openExternal) native.openExternal(targetUrl);
      else window.open(targetUrl, '_blank', 'noopener,noreferrer');
    } catch (_) {
      notify('Could not open page');
    }
    return;
  }
  if (native?.playStream) {
    // Return-to-details (KING 2026-12-24): the home
    // WebView is destroyed while the player is up (memory
    // kill guard, stays as is), so the page that launched
    // playback is gone on return and back landed on home.
    // Save the title's detail key now; boot reopens that
    // details page over home. rememberItem + save() above
    // already persisted the item/season state it needs.
    try {
      if (baseKey && isDirect) localStorage.setItem('strembox_return_detail', baseKey);
    } catch (_) {}
    // Player-only playback (KING 2026-12-26): the main
    // process exits while the player is up, and
    // localStorage commits are async, so the return
    // details state also goes to native prefs with a
    // synchronous commit. Boot restores it and reopens
    // the same details page, last episode/season
    // included -- the details page itself is unchanged.
    try {
      if (baseKey && isDirect && native?.setReturnDetail) {
        native.setReturnDetail(JSON.stringify({
          key: baseKey,
          item: S.metaMap?.[baseKey] || item || null,
          lastEpisode: S.lastEpisode?.[baseKey] || null,
          lastSeason: S.lastSeason?.[baseKey] ?? null,
        }));
      }
    } catch (_) {}
    // Land the debounced detail/meta cache writes now:
    // the home WebView is destroyed during playback, and
    // a pending timer would lose the cache the return
    // details page paints from.
    try { Stremio.flushMetaCache(); } catch (_) {}
    try { Cs3.flushDetailCache(); } catch (_) {}
    // Last link is recorded natively only when a source
    // actually starts, so a dead pick is not remembered.
    native.playStream(entry.playKey, !isDirect, targetUrl, entry.displayTitle, JSON.stringify(directRows), entry.imdbId || '', episodesJson, poster, headersJson, titleLogo);
  } else {
    window.open(targetUrl, '_blank', 'noopener,noreferrer');
  }
}

function buildSeriesLaunchPayload(entry) {
  try {
    if (!entry?.playKey || !entry.playKey.includes('|')) return '';
    const [baseKey, epId] = entry.playKey.split('|');
    const cached = seriesEpisodesMap.get(baseKey);
    if (!cached || !Array.isArray(cached.videos) || !cached.videos.length) return '';

    const sorted = [...cached.videos].sort((a, b) => {
      const sa = Number(a.season ?? 1), sb = Number(b.season ?? 1);
      if (sa !== sb) return sa - sb;
      return Number(a.episode ?? a.number ?? 0) - Number(b.episode ?? b.number ?? 0);
    });
    const curVid = sorted.find((v) => v.id === epId) || sorted[0];
    const curS = Number(curVid?.season ?? 1);
    const curE = Number(curVid?.episode ?? curVid?.number ?? 0);

    // Cap list safely around current episode so very long anime series stay snappy
    let list = sorted;
    if (sorted.length > 200) {
      const curPos = Math.max(0, sorted.findIndex((v) => v.id === epId));
      const start = Math.max(0, curPos - 80);
      list = sorted.slice(start, start + 200);
    }

    const episodes = list.map((v) => {
      const sn = Number(v.season ?? 1);
      const en = Number(v.episode ?? v.number ?? 0);
      const ttl = String(v.title || v.name || ('Episode ' + en)).slice(0, 80);
      const rel = v.released ? String(v.released).slice(0, 10) : '';
      const ov = v.overview ? String(v.overview).slice(0, 120) : '';
      const prog = progressForKey(`${baseKey}|${v.id}`);
      const pct = prog ? Math.round(prog.p * 100) : 0;
      const thumb = normalizeImgUrl(v.thumbnail) || normalizeImgUrl(cached.background);
      const alt = [cached.background, cached.poster]
        .map(normalizeImgUrl).find((u) => u && u !== thumb) || '';
      return [sn, en, ttl, rel, ov, pct, String(v.id), thumb, alt];
    });

    const addonEpId = /^tt\d+:/.test(epId) ? epId
      : (cached.cs3?.imdbId ? `${cached.cs3.imdbId}:${curS}:${curE}` : epId);
    const streamAddons = S.addons
      .filter((a) => Stremio.addonSupports(a, 'stream', 'series', addonEpId))
      .map((a) => ({ name: a.name || '', baseUrl: a.baseUrl || '' }))
      .filter((a) => a.baseUrl);

    return JSON.stringify({
      seriesId: cached.seriesId,
      seriesName: cached.seriesName,
      s: curS,
      e: curE,
      epId,
      episodes,
      streamAddons,
      cs3: (() => {
        const c = cached.cs3 || Cs3.getCrossLaunch(baseKey) || null;
        return c && Cs3.providerEnabled(c.pluginId, c.provider) ? c : null;
      })(),
    });
  } catch (_) {
    return '';
  }
}

// ---------------------------------------------------------------------------
// Settings & Stremio Addons Manager
// ---------------------------------------------------------------------------
function decoderSubText() {
  let mode = '';
  try { mode = native?.getDecoderMode?.() || ''; } catch (_) {}
  if (mode === 'hwplus') return 'Decoder · HW+ (Zero-Copy)';
  if (mode === 'hw') return 'Decoder · HW';
  if (mode === 'sw') return 'Decoder · SW';
  if (mode === 'auto') return 'Decoder · Auto';
  return S.hwDecodeMpv !== false ? 'Decoder · Auto' : 'Decoder · SW';
}

// DNS system (KING 2026-12-23): one pick drives CS3
// plugins, Stremio addons, TMDB/Cinemeta metadata, repo
// downloads, link probing and poster images. The list
// lives in native (unfiltered DoH providers only, so the
// carrier intercept that blocks catalog/link hosts is
// bypassed); JS only renders it.
function dnsOptions() {
  try {
    const data = JSON.parse(native?.getDnsOptions?.() || '{}');
    if (Array.isArray(data.providers) && data.providers.length) return data;
  } catch (_) {}
  return { current: 'cloudflare', providers: [{ id: 'cloudflare', name: 'Cloudflare', sub: '1.1.1.1', selected: true }] };
}
function dnsSubText() {
  const data = dnsOptions();
  const cur = data.providers.find((x) => x.id === data.current) || data.providers[0];
  return cur ? `${cur.name} · ${cur.sub}` : 'Cloudflare';
}
function openDnsPicker() {
  const data = dnsOptions();
  const rows = data.providers.map((x) => `
      <button type="button" class="setting" data-dns-pick="${html(x.id)}" role="radio" aria-checked="${x.id === data.current}">
        <span class="flex">${html(x.name)}<small>${html(x.sub)}</small></span>
        <span data-dns-ping="${html(x.id)}" style="color:var(--dim);font-size:13px;font-variant-numeric:tabular-nums;margin-right:8px;">…</span>
        ${x.id === data.current ? icon('tick', 20) : ''}
      </button>`).join('');
  const layer = openSheet('DNS', `
    <p style="color:var(--dim);margin:0 0 12px;font-size:13px;line-height:1.5;">Unfiltered DNS over HTTPS for the whole app — CS3 plugins, Stremio addons and metadata. Use it when catalogs or links do not load on your network.</p>
    <div class="group">${rows}</div>`);
  // Live ping per provider (KING 2026-12-27): native
  // times one DoH lookup per provider in parallel; poll
  // the results and re-kick a round every 3s while the
  // sheet is in the DOM, stop when it leaves.
  let pingPoll = null;
  let pingKick = null;
  const stopPings = () => {
    if (pingPoll) { clearInterval(pingPoll); pingPoll = null; }
    if (pingKick) { clearInterval(pingKick); pingKick = null; }
  };
  const paintPings = () => {
    if (!document.body.contains(layer)) { stopPings(); return; }
    let pings = {};
    try { pings = JSON.parse(native?.getDnsPings?.() || '{}'); } catch (_) {}
    $$('[data-dns-ping]', layer).forEach((el) => {
      const ms = pings[el.dataset.dnsPing];
      if (ms == null) return;
      el.textContent = ms < 0 ? 'fail' : `${ms} ms`;
      el.style.color = ms < 0 ? '#ff6b6b' : ms < 150 ? '#4ade80' : ms < 400 ? '#facc15' : '#ff6b6b';
    });
  };
  try { native?.startDnsPing?.(); } catch (_) {}
  pingPoll = setInterval(paintPings, 500);
  pingKick = setInterval(() => {
    if (!document.body.contains(layer)) { stopPings(); return; }
    try { native?.startDnsPing?.(); } catch (_) {}
  }, 3000);
  paintPings();
  $$('[data-dns-pick]', layer).forEach((el) => {
    el.addEventListener('click', () => {
      const id = el.dataset.dnsPick;
      let ok = false;
      try { ok = !!native?.setDnsProvider?.(id); } catch (_) {}
      if (!ok) {
        appLog('DNS', 'pick fail ' + id);
        notify('Could not change DNS'); return;
      }
      const picked = dnsOptions().providers.find((x) => x.id === id);
      const sub = $('#dnsSub');
      if (sub) sub.textContent = dnsSubText();
      pop();
      notify(`DNS · ${picked ? picked.name : id}`);
      // Live adapt, no restart: stale blocked/empty caches
      // go, home refills through the refresh path on the
      // new DNS right away.
      try { Stremio.clearCaches(); } catch (_) {}
      try { Cs3.clearCaches(); } catch (_) {}
      syncLiveCatalogs({ reload: true, force: true });
    });
  });
}

// Adult content (KING 2026-12-25): native-backed, not
// in S -- the CS3 host reads it per plugin call (player
// process too). Default off.
function adultOn() {
  try { return !!native?.getAdultContent?.(); } catch (_) { return false; }
}

// Addon counting (KING 2026-12-27): the Settings sub-line
// was computed once when Settings opened and never updated,
// so add/remove/toggle in Manage left a stale count behind
// (CS3/catalog counts already updated live). One helper,
// called on every addon change.
function addonSummaryText() {
  const total = S.addons.length;
  const enabled = S.addons.filter((a) => a.enabled !== false).length;
  return `${enabled} enabled · ${total} total`;
}
function syncAddonSummary() {
  const sub = $('#addonSummarySub');
  if (sub) sub.textContent = addonSummaryText();
  const head = $('#addonsInstalledHead');
  if (head) head.textContent = `Installed addons (${S.addons.length})`;
}

function openSettings() {
  // If decoder pick changed in player, sync Settings switch.
  try {
    const mode = native?.getDecoderMode?.();
    if (mode) { S.hwDecodeMpv = mode !== 'sw'; save(); }
    const engine = native?.getPlayerEngine?.();
    if (engine) { S.playerEngineExo = engine === 'exo'; save(); }
  } catch (_) {}
  const body = `<div class="pad addonsPage">
    <h2 class="sub">Stremio Addons</h2>
    <div class="group">
      ${btn('addons', 'Manage Stremio Addons', icon('link', 22) + `<span class="flex">Manage Stremio Addons<small id="addonSummarySub">${html(addonSummaryText())}</small></span>` + icon('right', 16), 'setting')}
      ${btn('catalogManager', 'Catalog Manager', icon('rows', 22) + `<span class="flex">Catalog Manager<small id="catMgrSub">${html(catalogSummaryText())}</small></span>` + icon('right', 16), 'setting')}
    </div>

    <h2 class="sub">CS3 Plugins</h2>
    <div class="group">
      ${btn('cs3Plugins', 'CS3 Plugins', icon('link', 22) + `<span class="flex">CS3 Plugins<small id="cs3SummarySub">${(() => { const all = Cs3.allInstalled(); const off = all.filter((p) => p.enabled === false).length; const rc = Cs3.dedupeRepos(Cs3.state().repos).length; return `${all.length} installed${off ? ` (${off} off)` : ''} · ${rc} repo${rc === 1 ? '' : 's'}`; })()}</small></span>` + icon('right', 16), 'setting')}
    </div>

    <h2 class="sub">Playback</h2>
    <div class="group">
      ${btn('smartStreams', 'Smart Streams', icon('sliders', 22) + `<span class="flex">Smart Streams<small id="smartStreamsSub">${html(smartStreamsSummary())}</small></span>` + icon('right', 16), 'setting')}
      <button type="button" class="setting" id="tgHwDecodeMpv" role="switch" aria-checked="${S.hwDecodeMpv !== false}">
        ${icon('play', 22)}
        <span class="flex">MPV hardware decoding<small id="hwMpvSub">${decoderSubText()}</small></span>
        <i class="switch${S.hwDecodeMpv !== false ? ' yes' : ''}"></i>
      </button>
      <button type="button" class="setting" id="tgPlayerEngineExo" role="switch" aria-checked="${!!S.playerEngineExo}">
        ${icon('play', 22)}
        <span class="flex">Exo player (NextLib)<small id="playerEngineSub">${S.playerEngineExo ? 'Player · Exo' : 'Player · MPV (default)'}</small></span>
        <i class="switch${S.playerEngineExo ? ' yes' : ''}"></i>
      </button>
    </div>

    <h2 class="sub">Network</h2>
    <div class="group">
      ${btn('dnsSettings', 'DNS', icon('link', 22) + `<span class="flex">DNS<small id="dnsSub">${html(dnsSubText())}</small></span>` + icon('right', 16), 'setting')}
    </div>

    <h2 class="sub">Browsing</h2>
    <div class="group">
      <button type="button" class="setting" id="tgMotion" role="switch" aria-checked="${!!S.reduceMotion}">
        ${icon('motion', 22)}
        <span class="flex">Reduce motion<small>Use fewer animations.</small></span>
        <i class="switch${S.reduceMotion ? ' yes' : ''}"></i>
      </button>
      <button type="button" class="setting" id="tgHistory" role="switch" aria-checked="${!!S.pauseHistory}">
        ${icon('clock', 22)}
        <span class="flex">Pause history<small>Stop saving watch and search history.</small></span>
        <i class="switch${S.pauseHistory ? ' yes' : ''}"></i>
      </button>
      ${btn('clearCache', 'Clear WebView cache', icon('folder', 22) + '<span class="flex">Clear WebView cache<small>WebView, catalog and poster cache.</small></span>' + icon('right', 16), 'setting')}
    </div>

    <h2 class="sub">About</h2>
    <div class="group">
      ${btn('aboutApp', 'Check for updates', '<img src="logo.webp" alt="" style="width:26px;height:26px;object-fit:contain;flex-shrink:0;">' + '<span class="flex">Check for updates<small>Version ' + appVersion() + ' &middot; ' + appAbi() + '</small></span>' + icon('right', 16), 'setting')}
    </div>
    <div style="text-align:center;padding:22px 0 8px;">
      <div style="position:relative;">
      <div id="aboutBrand" style="touch-action:manipulation;user-select:none;-webkit-user-select:none;">
      <img id="aboutLogo" src="logo.webp" alt="StremBox" draggable="false" aria-expanded="false" style="width:72px;height:72px;object-fit:contain;display:block;margin:0 auto;">
      <div style="font-size:21px;font-weight:850;letter-spacing:.02em;margin-top:8px;">STREM<span style="color:#e50914;">BOX</span></div>
      <div style="font-size:10px;font-weight:600;letter-spacing:.42em;color:var(--dim);margin-top:3px;padding-left:.42em;">STREAMING HUB</div>
      <div id="aboutPlayerName" style="font-size:12px;color:var(--dim);margin-top:14px;">${S.playerEngineExo ? 'Exo Enhanced Player' : 'MPV Enhanced Player'}</div>
      </div>
      <div id="aboutLogsPanel" hidden style="position:absolute;left:16px;right:16px;bottom:calc(100% + 10px);z-index:90;max-width:420px;margin:0 auto;padding:0 16px;background:#16161a;border:1px solid #2a2a30;border-radius:14px;overflow:hidden;text-align:left;box-shadow:0 18px 50px rgba(0,0,0,.55);">
        ${btn('appLogs', 'App Logs', icon('rows', 22) + '<span class="flex">App Logs</span>' + icon('right', 16), 'setting')}
        ${btn('playerLogs', 'Player Logs', icon('rows', 22) + '<span class="flex">Player Logs</span>' + icon('right', 16), 'setting', '', 'style="border-top:1px solid #2b2b2f;"')}
      </div>
      </div>
      <p style="font-size:11px;line-height:1.55;color:var(--dim);margin:10px auto 0;max-width:420px;padding:0 18px;">Disclaimer: This app does not host, store, or bundle any copyrighted media content. Out of the box, it connects to metadata catalogs (TMDB / Cinemeta) and lets users bring their own Stremio-compatible HTTP addons or direct media URLs.</p>
    </div>
  </div>`;

  const layer = openPage('Settings', body);
  const aboutLogo = $('#aboutLogo', layer);
  const aboutBrand = $('#aboutBrand', layer);
  const aboutLogsPanel = $('#aboutLogsPanel', layer);
  // The panel is anchored absolute just above the logo
  // (bottom: calc(100% + 10px) on the brand wrapper),
  // not fixed at the page top (KING 2026-12-25: dono
  // option just logo ke upar aaye, top par nahi). It
  // scrolls with the logo. The double tap counts on
  // the whole brand block (logo + name), visual
  // unchanged. Once pointer events are seen, click is
  // ignored for good: a WebView click delayed past
  // the old 400ms dedupe window counted one tap twice
  // and the panel opened then closed inside a single
  // double tap.
  let aboutLogoTapAt = 0;
  let aboutLogoDown = null;
  let aboutPointerSeen = false;
  const aboutLogoTap = () => {
    const now = Date.now();
    if (now - aboutLogoTapAt > 700) {
      aboutLogoTapAt = now;
      return;
    }
    aboutLogoTapAt = 0;
    if (!aboutLogsPanel.hidden) {
      closeAboutLogsPanel(layer);
      appLog('SETTINGS', 'about logs panel closed');
      return;
    }
    aboutLogsPanel.hidden = false;
    aboutLogo.setAttribute('aria-expanded', 'true');
    appLog('SETTINGS', 'about logs panel open');
  };
  aboutBrand?.addEventListener('pointerdown', (e) => {
    aboutPointerSeen = true;
    aboutLogoDown = { x: e.clientX, y: e.clientY, at: Date.now() };
  });
  aboutBrand?.addEventListener('pointerup', (e) => {
    const down = aboutLogoDown;
    aboutLogoDown = null;
    if (!down || Date.now() - down.at > 500 ||
        Math.hypot(e.clientX - down.x, e.clientY - down.y) > 12) return;
    aboutLogoTap();
  });
  aboutBrand?.addEventListener('pointercancel', () => {
    aboutLogoDown = null;
  });
  aboutBrand?.addEventListener('click', () => {
    if (aboutPointerSeen) return;
    aboutLogoTap();
  });
  aboutLogsPanel?.addEventListener('click', (e) => {
    if (e.target.closest('[data-do="appLogs"], [data-do="playerLogs"]')) {
      closeAboutLogsPanel(layer);
    }
  });
  layer.addEventListener('click', (e) => {
    if (aboutLogsPanel.hidden ||
        e.target.closest('#aboutBrand, #aboutLogsPanel, [data-do="back"]')) return;
    closeAboutLogsPanel(layer);
  });
  const wireSwitch = (id, key, onChange) => {
    const el = $(id, layer);
    if (!el) return;
    el.addEventListener('click', () => {
      S[key] = !S[key];
      appLog('SETTINGS', key + '=' + !!S[key]);
      save();
      el.setAttribute('aria-checked', String(!!S[key]));
      $('.switch', el).classList.toggle('yes', !!S[key]);
      if (onChange) onChange(!!S[key]);
    });
  };
  wireSwitch('#tgHwDecodeMpv', 'hwDecodeMpv', (on) => {
    try { native?.setHwDecodeMpv?.(on); } catch (_) {}
    const sub = $('#hwMpvSub', layer);
    if (sub) sub.textContent = decoderSubText();
    notify(on ? 'Decoder HW+ (Zero-Copy)' : 'Decoder SW');
  });
  wireSwitch('#tgPlayerEngineExo', 'playerEngineExo', (on) => {
    try { native?.setPlayerEngine?.(on ? 'exo' : 'mpv'); } catch (_) {}
    const sub = $('#playerEngineSub', layer);
    if (sub) sub.textContent = on ? 'Player · Exo' : 'Player · MPV (default)';
    const aboutName = $('#aboutPlayerName', layer);
    if (aboutName) aboutName.textContent = on ? 'Exo Enhanced Player' : 'MPV Enhanced Player';
    notify(on ? 'Player · Exo' : 'Player · MPV');
  });
  wireSwitch('#tgMotion', 'reduceMotion', (on) => notify(on ? 'Reduced motion enabled' : 'Animations enabled'));
  wireSwitch('#tgHistory', 'pauseHistory', (on) => notify(on ? 'History paused' : 'History resumed'));
}

function openPlayerLogs() {
  const readLogs = () => {
    try { return native?.getPlayerLogs ? String(native.getPlayerLogs() || '') : ''; } catch (_) { return ''; }
  };
  const body = `<div class="pad">
    <div style="display:flex;flex-direction:column;gap:8px;margin-bottom:12px;">
      <button type="button" class="cta primary" id="sharePlayerLogs" style="width:100%;">Share .txt file</button>
      <div style="display:flex;gap:8px;">
        <button type="button" class="cta" id="copyPlayerLogs" style="flex:1;">Copy logs</button>
        <button type="button" class="cta" id="refreshPlayerLogs" style="flex:1;">Refresh</button>
        <button type="button" class="cta" id="clearPlayerLogs" style="flex:1;">Clear</button>
      </div>
    </div>
    <pre id="playerLogText" style="margin:0;padding:12px;border-radius:12px;background:rgba(255,255,255,.06);font-size:11px;line-height:1.5;white-space:pre-wrap;word-break:break-word;user-select:text;-webkit-user-select:text;"></pre>
  </div>`;
  const layer = openPage('Player Logs', body);
  const pre = $('#playerLogText', layer);
  const render = () => {
    const text = readLogs();
    pre.textContent = text || 'No player logs yet. Play something first, then come back here.';
    const scroller = $('.scroll', layer);
    if (scroller) scroller.scrollTop = scroller.scrollHeight;
  };
  $('#sharePlayerLogs', layer)?.addEventListener('click', () => {
    try {
      if (!native?.sharePlayerLogs) { notify('Could not share player logs'); return; }
      if (!native.sharePlayerLogs()) notify('No player logs to share');
    } catch (_) {
      notify('Could not share player logs');
    }
  });
  $('#copyPlayerLogs', layer)?.addEventListener('click', () => {
    const text = readLogs();
    if (!text) { notify('No player logs to copy'); return; }
    if (native?.copyText) { native.copyText(text); notify('Player logs copied'); }
    else if (navigator.clipboard?.writeText) {
      navigator.clipboard.writeText(text)
        .then(() => notify('Player logs copied'))
        .catch(() => notify('Could not copy'));
    } else notify('Could not copy');
  });
  $('#refreshPlayerLogs', layer)?.addEventListener('click', render);
  $('#clearPlayerLogs', layer)?.addEventListener('click', () => {
    try { native?.clearPlayerLogs?.(); } catch (_) {}
    render();
    notify('Player logs cleared');
  });
  render();
}

function openAppLogs() {
  const readLogs = () => {
    try { return native?.getAppLogs ? String(native.getAppLogs() || '') : ''; } catch (_) { return ''; }
  };
  const body = `<div class="pad">
    <div style="display:flex;flex-direction:column;gap:8px;margin-bottom:12px;">
      <button type="button" class="cta primary" id="shareAppLogs" style="width:100%;">Share .txt file</button>
      <div style="display:flex;gap:8px;">
        <button type="button" class="cta" id="copyAppLogs" style="flex:1;">Copy logs</button>
        <button type="button" class="cta" id="refreshAppLogs" style="flex:1;">Refresh</button>
        <button type="button" class="cta" id="clearAppLogs" style="flex:1;">Clear</button>
      </div>
    </div>
    <pre id="appLogText" style="margin:0;padding:12px;border-radius:12px;background:rgba(255,255,255,.06);font-size:11px;line-height:1.5;white-space:pre-wrap;word-break:break-word;user-select:text;-webkit-user-select:text;"></pre>
  </div>`;
  const layer = openPage('App Logs', body);
  const pre = $('#appLogText', layer);
  const render = () => {
    const text = readLogs();
    pre.textContent = text || 'No app logs yet. Use the app first, then come back here.';
    const scroller = $('.scroll', layer);
    if (scroller) scroller.scrollTop = scroller.scrollHeight;
  };
  $('#shareAppLogs', layer)?.addEventListener('click', () => {
    try {
      if (!native?.shareAppLogs) { notify('Could not share app logs'); return; }
      if (!native.shareAppLogs()) notify('No app logs to share');
    } catch (_) {
      notify('Could not share app logs');
    }
  });
  $('#copyAppLogs', layer)?.addEventListener('click', () => {
    const text = readLogs();
    if (!text) { notify('No app logs to copy'); return; }
    if (native?.copyText) { native.copyText(text); notify('App logs copied'); }
    else if (navigator.clipboard?.writeText) {
      navigator.clipboard.writeText(text)
        .then(() => notify('App logs copied'))
        .catch(() => notify('Could not copy'));
    } else notify('Could not copy');
  });
  $('#refreshAppLogs', layer)?.addEventListener('click', render);
  $('#clearAppLogs', layer)?.addEventListener('click', () => {
    try { native?.clearAppLogs?.(); } catch (_) {}
    render();
    notify('App logs cleared');
  });
  render();
}

function renderAddonsList(root) {
  syncAddonSummary();
  const box = $('#addonsList', root);
  if (!box) return;
  if (!S.addons.length) {
    box.innerHTML = `<div class="addonEmpty"><p>No Stremio addons installed.</p><small>Paste any <code>manifest.json</code> URL above to load catalogs or streams.</small></div>`;
    return;
  }
  box.innerHTML = S.addons.map((a, idx) => {
    let host = a.baseUrl || a.url;
    try { host = new URL(host).host; } catch (_) {}
    const res = Stremio.resourceNames(a);
    const badges = [
      res.has('catalog') ? '<span class="addonBadge cat">CATALOG</span>' : '',
      res.has('meta') ? '<span class="addonBadge meta">META</span>' : '',
      res.has('stream') ? '<span class="addonBadge">STREAM</span>' : '',
      res.has('subtitles') ? '<span class="addonBadge sub">SUBS</span>' : '',
    ].filter(Boolean).join('');
    const on = a.enabled !== false;
    return `<div class="addonCard">
      <div class="addonTop">
        <div class="flex">
          <div class="addonNameRow"><strong>${html(a.name)}</strong>${a.version ? `<small class="addonVer">v${html(a.version)}</small>` : ''}</div>
          <small class="addonHost">${html(host)}</small>
          ${badges ? `<div class="addonBadges">${badges}</div>` : ''}
        </div>
        <button type="button" class="addonToggle" data-do="addonToggle" data-key="${idx}" aria-label="Toggle ${html(a.name)}"><i class="switch${on ? ' yes' : ''}"></i></button>
      </div>
      ${a.description ? `<p class="addonDesc">${html(a.description)}</p>` : ''}
      <div class="addonActions" style="align-items:center;">
        <button type="button" class="addonAct" data-do="addonRefresh" data-key="${idx}">Refresh</button>
        <button type="button" class="addonAct danger" data-do="addonRemove" data-key="${idx}">Remove</button>
        <div class="catOrderBtns" style="margin-left:auto;">
          <button type="button" class="catMoveBtn" data-do="addonMoveUp" data-key="${idx}" ${idx === 0 ? 'disabled' : ''} aria-label="Move up">&#8593;</button>
          <button type="button" class="catMoveBtn" data-do="addonMoveDown" data-key="${idx}" ${idx === S.addons.length - 1 ? 'disabled' : ''} aria-label="Move down">&#8595;</button>
        </div>
      </div>
    </div>`;
  }).join('');
}

function ensureCatalogOrder() {
  const all = getAllCatalogEntries();
  if (!S.catalogPrefs || typeof S.catalogPrefs !== 'object') S.catalogPrefs = defaultCatalogPrefs();
  S.catalogPrefs.order = all.map((e) => e.key);
  return all;
}

function renderCatalogManagerList(root) {
  const box = $('#catMgrList', root);
  if (!box) return;
  const all = ensureCatalogOrder();
  const hiddenSet = new Set(Array.isArray(S.catalogPrefs.hidden) ? S.catalogPrefs.hidden : []);
  if (!all.length) {
    box.innerHTML = `<div class="addonEmpty"><p>No catalogs found.</p><small>Enable a Stremio catalog addon (like Cinemeta) to manage Home shelves.</small></div>`;
    return;
  }
  box.innerHTML = all.map((e, idx) => {
    const isHidden = hiddenSet.has(e.key);
    const lay = S.catalogPrefs.layout?.[e.key] || 'auto';
    const typeCls = e.cat.type === 'series' ? 'series' : 'movie';
    return `<div class="catCard${isHidden ? ' hiddenCat' : ''}">
      <div class="catTop">
        <div class="flex">
          <strong>${html(e.cat.name || e.cat.id)}</strong>
          <div class="catMeta"><span class="catType ${typeCls}">${html(e.cat.type)}</span><span>${html(e.addon.name)}</span></div>
        </div>
        <button type="button" class="addonToggle" data-cat-toggle="${idx}" role="switch" aria-checked="${!isHidden}" aria-label="Toggle ${html(e.cat.name || e.cat.id)}">
          <i class="switch${!isHidden ? ' yes' : ''}"></i>
        </button>
      </div>
      <div class="catControls">
        <div class="catLayoutRow">
          <button type="button" class="catLayChip${lay === 'auto' ? ' on' : ''}" data-cat-lay="${idx}:auto">Auto</button>
          <button type="button" class="catLayChip${lay === 'portrait' ? ' on' : ''}" data-cat-lay="${idx}:portrait">Portrait</button>
          <button type="button" class="catLayChip${lay === 'land' ? ' on' : ''}" data-cat-lay="${idx}:land">Wide</button>
        </div>
        <div class="catOrderBtns">
          <button type="button" class="catMoveBtn" data-cat-up="${idx}" ${idx === 0 ? 'disabled' : ''} aria-label="Move up">&#8593;</button>
          <button type="button" class="catMoveBtn" data-cat-down="${idx}" ${idx === all.length - 1 ? 'disabled' : ''} aria-label="Move down">&#8595;</button>
        </div>
      </div>
    </div>`;
  }).join('');

  const applyUpdate = () => {
    save();
    const subEl = $('#catMgrSub');
    if (subEl) subEl.textContent = catalogSummaryText();
    renderCatalogManagerList(root);
    applyCatalogPrefsLive();
  };
  // Toggle/layout update in place: rebuilding the whole list
  // made the switch knob jump instead of slide and flashed
  // every card. Only reorder rebuilds.
  const applyInPlace = (reload = false) => {
    save();
    const subEl = $('#catMgrSub');
    if (subEl) subEl.textContent = catalogSummaryText();
    // Hide/layout repaint live from loaded rows; unhide may
    // need a row that was never fetched, so it reloads.
    if (reload) loadHomeCatalogs(false);
    else applyCatalogPrefsLive();
  };

  $$('[data-cat-toggle]', box).forEach((b) => {
    b.addEventListener('click', () => {
      const entry = all[Number(b.dataset.catToggle)];
      if (!entry) return;
      const hs = new Set(S.catalogPrefs.hidden || []);
      if (hs.has(entry.key)) hs.delete(entry.key);
      else hs.add(entry.key);
      S.catalogPrefs.hidden = [...hs];
      const on = !hs.has(entry.key);
      appLog('CATALOG', 'manager ' + entry.key + ' on=' + on);
      b.setAttribute('aria-checked', String(on));
      $('.switch', b)?.classList.toggle('yes', on);
      b.closest('.catCard')?.classList.toggle('hiddenCat', !on);
      applyInPlace(on);
    });
  });

  $$('[data-cat-up]', box).forEach((b) => {
    b.addEventListener('click', () => {
      const i = Number(b.dataset.catUp);
      if (i <= 0) return;
      const arr = [...S.catalogPrefs.order];
      [arr[i - 1], arr[i]] = [arr[i], arr[i - 1]];
      S.catalogPrefs.order = arr;
      appLog('CATALOG', 'manager move up index=' + i);
      applyUpdate();
    });
  });

  $$('[data-cat-down]', box).forEach((b) => {
    b.addEventListener('click', () => {
      const i = Number(b.dataset.catDown);
      if (i >= S.catalogPrefs.order.length - 1) return;
      const arr = [...S.catalogPrefs.order];
      [arr[i], arr[i + 1]] = [arr[i + 1], arr[i]];
      S.catalogPrefs.order = arr;
      appLog('CATALOG', 'manager move down index=' + i);
      applyUpdate();
    });
  });

  $$('[data-cat-lay]', box).forEach((b) => {
    b.addEventListener('click', () => {
      const [idxStr, lay] = b.dataset.catLay.split(':');
      const entry = all[Number(idxStr)];
      if (!entry) return;
      if (!S.catalogPrefs.layout) S.catalogPrefs.layout = {};
      if (lay === 'auto') delete S.catalogPrefs.layout[entry.key];
      else S.catalogPrefs.layout[entry.key] = lay;
      appLog('CATALOG', 'manager layout ' + entry.key + '=' + lay);
      $$('[data-cat-lay]', b.parentElement).forEach((chip) => {
        chip.classList.toggle('on', chip === b);
      });
      applyInPlace();
    });
  });
}

function openCatalogManager() {
  const layer = openPage(
    'Catalog Manager',
    `<div class="pad addonsPage">
      <div class="addonNote" style="margin-bottom:4px;"><small>Reorder Home shelves (&#8593;/&#8595;), hide/show catalogs, or pick Portrait / Wide (16:9) card layout per shelf.</small></div>
      <div id="catMgrList"></div>
      <button type="button" class="cta full" id="catMgrReset" style="margin-top:8px;">Reset order &amp; visibility</button>
    </div>`,
  );
  renderCatalogManagerList(layer);
  $('#catMgrReset', layer).addEventListener('click', () => {
    appLog('CATALOG', 'manager reset');
    S.catalogPrefs = defaultCatalogPrefs();
    save();
    const subEl = $('#catMgrSub');
    if (subEl) subEl.textContent = catalogSummaryText();
    renderCatalogManagerList(layer);
    loadHomeCatalogs(false);
    notify('Catalog order reset');
  });
}

function openAddonsPage() {
  const layer = openPage(
    'Stremio Addons',
    `<div class="pad addonsPage">
      <div class="group addonForm">
        <label class="addonLabel" for="addonUrlInput">Add Stremio addon URL</label>
        <input id="addonUrlInput" class="addonInput" type="url" inputmode="url" autocomplete="off" autocapitalize="none" spellcheck="false" placeholder="https://.../manifest.json or stremio://..." />
        <button type="button" class="cta primary full addonSubmit" id="addonAddBtn">Add Addon</button>
        <small class="addonMsg" id="addonMsg"></small>
      </div>
      <h2 class="sub" id="addonsInstalledHead">Installed addons (${S.addons.length})</h2>
      <div id="addonsList"></div>
      <div class="addonNote"><small>Cinemeta provides official movie &amp; series catalogs by default. Add any Stremio streaming or extra catalog addon above — Home shelves update automatically.</small></div>
    </div>`,
  );

  const inp = $('#addonUrlInput', layer);
  const btnAdd = $('#addonAddBtn', layer);
  const msg = $('#addonMsg', layer);
  const submit = async () => {
    const raw = inp.value.trim();
    if (!raw) {
      msg.textContent = 'Enter a valid manifest.json URL.';
      return;
    }
    btnAdd.disabled = true;
    btnAdd.textContent = 'Checking manifest…';
    msg.textContent = '';
    try {
      const addon = await Stremio.fetchManifest(raw);
      const existing = S.addons.findIndex((a) => sameAddon(a, addon));
      if (existing >= 0) {
        // Same addon won't be added again; old duplicate
        // entries clear along too, place stays the same.
        S.addons = S.addons.filter((a, i) => i === existing || !sameAddon(a, addon));
        S.addons[existing] = addon;
        notify(addon.configurationRequired
          ? 'Updated ' + addon.name + ' (needs setup in browser)'
          : 'Updated ' + addon.name);
        appLog('ADDON', 'updated ' + addon.name);
      } else {
        S.addons.push(addon);
        notify(addon.configurationRequired
          ? 'Added ' + addon.name + ' (needs setup in browser)'
          : 'Added ' + addon.name);
        appLog('ADDON', 'added ' + addon.name);
      }
      save();
      Stremio.clearCaches();
      customPosterTried.clear();
      inp.value = '';
      msg.textContent = addon.configurationRequired
        ? 'Installed: ' + addon.name + ' — this addon requires configuration before it returns items.'
        : 'Installed: ' + addon.name;
      renderAddonsList(layer);
      loadHomeCatalogs(true);
    } catch (e) {
      appLog('ADDON', 'add fail ' + raw + ' ' + ((e && e.message) || e));
      msg.textContent = 'Could not load addon: ' + (e.name === 'AbortError' ? 'Timed out' : (e.message || 'Network error'));
    } finally {
      btnAdd.disabled = false;
      btnAdd.textContent = 'Add Addon';
    }
  };
  btnAdd.addEventListener('click', submit);
  inp.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') { e.preventDefault(); submit(); }
  });
  renderAddonsList(layer);
}

// ---------------------------------------------------------------------------
// Expand full catalog grid sheet
// ---------------------------------------------------------------------------
async function openCatalogPage(rowKey) {
  const row = homeRows.find((r) => r.key === rowKey);
  if (!row) return;
  appLog('CATALOG', 'page open ' + row.addonName + ' "' + row.title +
    '" items=' + row.items.length);
  const layer = openPage(
    `${row.title} (${row.addonName})`,
    `<div class="pad"><div class="grid" id="catGrid">${row.items.map((m) => posterCard(m)).join('')}</div>
      ${row.hasSkip === false ? '' : `<div style="text-align:center;margin:20px 0;">${btn('catMore', 'Load more', 'Load more', 'cta catMoreBtn')}</div>`}</div>`,
  );
  let skip = row.items.length;
  const seenItems = new Set(row.items.map((m) => itemKey(m)));
  const moreBtn = $('[data-do="catMore"]', layer);
  if (moreBtn) {
    moreBtn.addEventListener('click', async () => {
      moreBtn.disabled = true;
      moreBtn.textContent = 'Loading…';
      try {
        if (row.cs3) {
          // CS3 catalog page: next page, duplicate/dead-poster
          // out — same rules as addon Load more.
          let fresh = [];
          for (let attempt = 0; attempt < 6 && !fresh.length; attempt++) {
            row.cs3Page = (row.cs3Page || 1) + 1;
            const next = await Cs3.homeRowPage(row, row.cs3Page);
            if (!next.length) break;
            fresh = next.filter((m) => {
              const k = itemKey(m);
              if (seenItems.has(k)) return false;
              seenItems.add(k);
              return true;
            });
          }
          if (!fresh.length) { moreBtn.textContent = 'No more titles'; return; }
          $('#catGrid', layer).insertAdjacentHTML('beforeend', fresh.map((m) => posterCard(m)).join(''));
          moreBtn.disabled = false;
          moreBtn.textContent = 'Load more';
          return;
        }
        const addon = S.addons.find((a) => a.url === row.addonUrl) ||
          S.addons.find((a) => a.name === row.addonName);
        if (!addon) { moreBtn.disabled = false; moreBtn.textContent = 'Retry'; return; }
        // Some catalogs (HdHub) answer a skip page with titles
        // already shown; keep advancing skip until fresh titles
        // arrive instead of looking dead (KING 2026-12-21).
        let next = [];
        let freshCount = 0;
        for (let attempt = 0; attempt < 12; attempt++) {
          const extra = { skip };
          if (row.genre) extra.genre = row.genre;
          next = await Stremio.fetchCatalog(addon, row.type, row.catalogId, extra, false);
          if (!next.length) break;
          skip += next.length;
          freshCount = next.filter((m) => !seenItems.has(itemKey(m))).length;
          if (freshCount) break;
        }
        if (!next.length || !freshCount) {
          moreBtn.textContent = 'No more titles';
          return;
        }
        // If next page resends an old title, no duplicate
        // card in the grid; skip still advances.
        const fresh = next.filter((m) => {
          const k = itemKey(m);
          if (seenItems.has(k)) return false;
          seenItems.add(k);
          return true;
        });
        if (fresh.length) {
          $('#catGrid', layer).insertAdjacentHTML('beforeend', fresh.map((m) => posterCard(m)).join(''));
        }
        moreBtn.disabled = false;
        moreBtn.textContent = 'Load more';
      } catch (e) {
        appLog('CATALOG', 'page load more fail ' + row.addonName +
          ' ' + ((e && e.message) || e));
        moreBtn.disabled = false;
        moreBtn.textContent = 'Retry';
      }
    });
  }
}

// ---------------------------------------------------------------------------
// Global Event Delegation
// ---------------------------------------------------------------------------
// Home button long press = CS3 plugin list (no button).
let homePressTimer = 0;
let homeLongPressed = false;
let homePressAt = null;
document.addEventListener('pointerdown', (e) => {
  const b = e.target.closest('[data-do="tab"][data-key="home"]');
  if (!b) return;
  homeLongPressed = false;
  homePressAt = { x: e.clientX, y: e.clientY };
  clearTimeout(homePressTimer);
  // Warm stale provider lists behind the press so the switch
  // sheet opens complete instead of loading (KING 2026-12-23).
  if (typeof Cs3 !== 'undefined' && Cs3.warmSwitch) Cs3.warmSwitch();
  homePressTimer = setTimeout(() => {
    homeLongPressed = true;
    openCs3Switch();
  }, 450);
});
document.addEventListener('pointermove', (e) => {
  if (!homePressAt) return;
  if (Math.abs(e.clientX - homePressAt.x) > 12 ||
      Math.abs(e.clientY - homePressAt.y) > 12) {
    clearTimeout(homePressTimer);
    homePressAt = null;
  }
}, { passive: true });
document.addEventListener('pointerup', () => {
  clearTimeout(homePressTimer);
  homePressAt = null;
});
document.addEventListener('pointercancel', () => {
  clearTimeout(homePressTimer);
  homePressAt = null;
});

// Touch-down prefetch (KING 2026-12-23 CS3 details slow): the
// native plugin load starts on finger-down, not on click, so
// by the time the tap lands the detail is already moving.
// Inflight sharing makes the click join the same load.
document.addEventListener('pointerdown', (e) => {
  const b = e.target.closest('[data-do="detail"],[data-do="heroOpen"]');
  if (!b || !b.dataset.key) return;
  try {
    const item = getItem(b.dataset.key);
    if (item?.cs3Plugin && typeof Cs3 !== 'undefined') {
      Cs3.loadDetail(item).catch(() => {});
    }
  } catch (_) {}
}, { passive: true });

document.addEventListener('click', async (e) => {
  if (homeLongPressed && e.target.closest('[data-do="tab"][data-key="home"]')) {
    homeLongPressed = false;
    return;
  }
  const b = e.target.closest('[data-do]');
  if (!b) return;
  const act = b.dataset.do;
  const k = b.dataset.key || '';

  switch (act) {
    case 'tab':
      appLog('APP', 'tab ' + k);
      if (k !== 'home') { Cs3?.cancelPrefetch?.(); hideHomePtr(); }
      collapseHomeCs3Search();
      if (k === 'settings') {
        openSettings();
        break;
      }
      tab = k;
      renderDock();
      if (tab === 'home') renderHomeShell(false);
      else if (tab === 'hot') renderNewAndHot();
      else if (tab === 'search') renderSearch();
      else if (tab === 'mine') renderLibrary();
      break;
    case 'nhMode':
      if (nhMode !== k) {
        nhMode = k === 'watching' ? 'watching' : 'coming';
        renderNewAndHot();
      }
      break;
    case 'mode':
      mode = (mode === k || !k) ? '' : k;
      appLog('HOME', 'mode=' + (mode || 'all'));
      loadHomeCatalogs(false);
      break;
    case 'categories':
      openCategoriesSheet();
      break;
    case 'clearHomeFilters':
      mode = '';
      selectedGenre = '';
      appLog('HOME', 'filters cleared');
      loadHomeCatalogs(false);
      break;
    case 'refreshHome':
      appLog('HOME', 'refresh tap');
      loadHomeCatalogs(true);
      break;
    case 'detail':
      openDetail(k);
      break;
    case 'openCatalog':
      openCatalogPage(k);
      break;
    case 'closeLayer':
      pop();
      break;
    case 'back':
      if (!closeAboutLogsPanel()) pop();
      break;
    case 'settings':
      openSettings();
      break;
    case 'addons':
      if (topLayer()?.classList.contains('veil')) pop(true);
      openAddonsPage();
      break;
    case 'catalogManager':
      openCatalogManager();
      break;
    case 'cs3Plugins':
      openCs3Page();
      break;
    case 'playerLogs':
      openPlayerLogs();
      break;
    case 'appLogs':
      openAppLogs();
      break;
    case 'dnsSettings':
      openDnsPicker();
      break;
    case 'smartStreams':
      openSmartStreamsSheet();
      break;
    case 'clearCache': {
      const now = Date.now();
      if (now - (window.__lastCacheClearAt || 0) < 1200) break;
      window.__lastCacheClearAt = now;
      appLog('SETTINGS', 'clear cache tap');
      Stremio.clearCaches(true);
      Cs3.clearCaches();
      if (native?.clearCache) native.clearCache();
      else notify('WebView cache cleared');
      // Home adapts live: cleared caches refill through the
      // same forced path as the refresh button, no restart.
      loadHomeCatalogs(true);
      break;
    }
    case 'aboutApp': {
      const sheetLayer = openSheet(
        'Check for updates',
        `<div style="text-align:center;padding:2px 0 12px;"><img src="brand.webp" alt="StremBox" style="height:42px;width:auto;max-width:80%;display:block;margin:0 auto;object-fit:contain;"></div><div class="streamLoading" id="updBox" style="text-align:center;align-items:center;">${spin}<small>Checking GitHub releases…</small></div>`,
      );
      const updBox = $('#updBox', sheetLayer);
      const updateStartedAt = Date.now();
      appLog('UPDATE', 'check start version=' + appVersion());
      try {
        const res = await fetch('https://api.github.com/repos/rajaji20047/StremBox/releases/latest', {
          headers: { Accept: 'application/vnd.github+json' },
        });
        if (!sheetLayer.isConnected) break;
        appLog('UPDATE', 'check HTTP ' + res.status + ' ms=' +
          (Date.now() - updateStartedAt));
        if (res.status === 404) {
          updBox.innerHTML = `<p style="font-weight:700;color:#fff;margin:0 0 6px;">Version ${appVersion()} · Up to date</p>
            <small style="color:var(--dim);">No new update available.</small>`;
        } else if (res.ok) {
          const rel = await res.json();
          const tag = String(rel.tag_name || '').replace(/^v/i, '');
          const isNewer = tag && isNewerVersion(tag, appVersion());
          appLog('UPDATE', 'latest=' + tag + ' newer=' + !!isNewer);
          // Changelog from the release notes (KING 2026-12-22).
          const notes = String(rel.body || '')
            .split('\n')
            .map((l) => l.trim())
            .filter((l) => l.startsWith('- '))
            .map((l) => l.slice(2).trim())
            .filter(Boolean);
          const changelog = notes.length
            ? `<div style="text-align:left;margin:12px 0;max-height:38vh;overflow-y:auto;">
                <p style="font-weight:700;color:#fff;margin:0 0 8px;">What's new in v${html(tag)}</p>
                ${notes.map((n) => `<p style="color:var(--dim);margin:0 0 6px;font-size:13.5px;line-height:1.45;">• ${html(n)}</p>`).join('')}
              </div>`
            : '';
          updBox.innerHTML = `<p style="font-weight:700;color:#fff;margin:0 0 6px;">${isNewer ? 'Update available: v' + html(tag) : 'Version ' + appVersion() + ' · Up to date'}</p>
            <small style="color:var(--dim);${isNewer ? 'margin-bottom:12px;' : ''}">${appAbi()}</small>
            ${changelog}
            ${isNewer ? `<button type="button" class="cta primary full" data-do="openRelease" data-key="${html((rel.assets || []).find((a) => a.name.includes(appAbi() === 'ARM64' ? 'arm64' : 'armeabi'))?.browser_download_url || rel.html_url || '')}">Download Update</button>` : ''}`;
        } else {
          throw new Error('HTTP ' + res.status);
        }
      } catch (e) {
        appLog('UPDATE', 'check fail ms=' + (Date.now() - updateStartedAt) +
          ' ' + ((e && e.message) || e));
        if (!sheetLayer.isConnected) break;
        updBox.innerHTML = `<p style="font-weight:700;color:#fff;margin:0 0 6px;">Version ${appVersion()}</p>
          <small style="color:var(--dim);">Could not check updates right now.</small>`;
      }
      break;
    }
    case 'openRelease': {
      // Only this repo's release pages; no Actions/artifact links anywhere.
      const url = String(k || '');
      if (!url.startsWith('https://github.com/rajaji20047/StremBox/releases/')) break;
      appLog('UPDATE', 'open release apk=' + url.endsWith('.apk'));
      if (url.endsWith('.apk') && native?.downloadUpdate) { native.downloadUpdate(url); notify('Downloading update…'); }
      else if (native?.openExternal) native.openExternal(url);
      else window.open(url, '_blank', 'noopener,noreferrer');
      break;
    }
    case 'toggleSave': {
      const item = getItem(k);
      if (!item) break;
      const idx = S.saved.findIndex((x) => itemKey(x) === k);
      if (idx >= 0) { S.saved.splice(idx, 1); notify('Removed from My List'); }
      else { S.saved.unshift(item); notify('Added to My List'); }
      appLog('LIBRARY', 'my list ' + (idx >= 0 ? 'remove' : 'add') +
        ' "' + String(item.name || '').slice(0, 60) + '"');
      saveSoon();
      const on = isSaved(k);
      b.classList.toggle('on', on);
      b.innerHTML = icon(on ? 'tick' : 'plus', b.classList.contains('dtActBtn') ? 25 : 21) + '<span>My List</span>';
      if (tab === 'mine') renderLibrary();
      break;
    }
    case 'toggleLike': {
      if (!Array.isArray(S.liked)) S.liked = [];
      const idx = S.liked.indexOf(k);
      if (idx >= 0) { S.liked.splice(idx, 1); notify('Removed Like'); }
      else { S.liked.push(k); notify('Liked'); }
      appLog('LIBRARY', 'like=' + (idx < 0));
      saveSoon();
      const on = isLiked(k);
      b.classList.toggle('on', on);
      b.innerHTML = icon('like', 24, on) + '<span>Like</span>';
      break;
    }
    case 'toggleWatched': {
      const idx = S.watched.indexOf(k);
      if (idx >= 0) { S.watched.splice(idx, 1); notify('Marked unwatched'); }
      else { S.watched.push(k); notify('Marked watched'); }
      appLog('LIBRARY', 'watched=' + (idx < 0));
      saveSoon();
      const w = isWatched(k);
      b.classList.toggle('on', w);
      b.innerHTML = icon('seen', 25, w) + '<span>' + (w ? 'Watched' : 'Mark watched') + '</span>';
      break;
    }
    case 'shareTitle': {
      const item = getItem(k);
      const title = item?.name || k;
      // HD poster share (KING 2026-12-22): use big TMDB size.
      let poster = item?.background || item?.poster || '';
      poster = poster.replace(/image\.tmdb\.org\/t\/p\/(w\d+|original)\//, 'image.tmdb.org/t/p/original/');
      if (native?.shareTitle) native.shareTitle(title, poster);
      else if (native?.copyText) { native.copyText(title); notify('Copied: ' + title); }
      break;
    }
    case 'playTitle':
      if (Date.now() < cwSuppressClickUntil) break;
      playTitleAction(k, false);
      break;
    case 'playEp': {
      if (Date.now() < cwSuppressClickUntil) break;
      if (getItem(k.split('|')[0])?.cs3Plugin) { playCs3EpisodeByKey(k, false); break; }
      const epId = b.dataset.ep || '';
      const label = b.dataset.title || epId;
      const imdbId = b.dataset.imdb || '';
      autoPlay('series', epId, label, k, imdbId);
      break;
    }
    case 'playKey':
      if (Date.now() < cwSuppressClickUntil) break;
      playContinue(k);
      break;
    case 'cwRemove': {
      appLog('CW', 'remove tap');
      if (b.closest('.cwMenuLayer')) pop(true);
      clearContinue(k);
      notify('Removed from Continue Watching');
      removeContinueCard(k);
      break;
    }
    case 'cwDetails': {
      pop(true);
      openDetail(k.includes('|') ? k.split('|')[0] : k);
      break;
    }
    case 'cwPlay':
      pop(true);
      playContinue(k, true);
      break;
    case 'cwRestart':
      appLog('CW', 'restart tap');
      pop(true);
      clearContinue(k);
      playContinue(k);
      break;
    case 'cwWatched': {
      appLog('CW', 'watched tap');
      pop(true);
      const baseKey = k.includes('|') ? k.split('|')[0] : k;
      if (!S.watched.includes(baseKey)) S.watched.push(baseKey);
      save();
      clearContinue(k);
      notify('Marked watched');
      removeContinueCard(k);
      break;
    }
    case 'pickStream':
      launchStream(k);
      break;
    case 'extStream': {
      const entry = streamChoices[Number(k)];
      if (!entry) break;
      const url = streamActionUrl(entry);
      if (!url) { notify('Invalid stream link'); break; }
      appLog('LINKS', 'external open page=' + isPageStream(entry) +
        ' title="' + String(entry.displayTitle || '').slice(0, 60) + '"');
      notify(isPageStream(entry) ? 'Opening page…' : 'Opening external player…');
      try {
        if (isPageStream(entry) && native?.openExternal) native.openExternal(url);
        else if (native?.openExternalVideo) native.openExternalVideo(url, entry.displayTitle || 'Video');
        else if (native?.openExternal) native.openExternal(url);
        else window.open(url, '_blank', 'noopener,noreferrer');
      } catch (_) {
        notify('Could not open external player');
      }
      break;
    }
    case 'copyStream': {
      const entry = streamChoices[Number(k)];
      if (!entry) break;
      const url = streamActionUrl(entry);
      if (native?.copyText) native.copyText(url);
      else if (navigator.clipboard?.writeText) navigator.clipboard.writeText(url).catch(() => {});
      appLog('LINKS', 'stream link copied');
      notify('Stream link copied');
      break;
    }
    case 'addonToggle': {
      const a = S.addons[Number(k)];
      if (!a) break;
      a.enabled = a.enabled === false;
      const on = a.enabled !== false;
      appLog('ADDON', a.name + ' enabled=' + on);
      save();
      Stremio.clearCaches();
      customPosterTried.clear();
      // In place: list rebuild made the switch knob jump.
      b.setAttribute('aria-checked', String(on));
      $('.switch', b)?.classList.toggle('yes', on);
      syncLiveCatalogs({ reload: true, force: true });
      break;
    }
    case 'addonMoveUp':
    case 'addonMoveDown': {
      const idx = Number(k);
      const target = act === 'addonMoveUp' ? idx - 1 : idx + 1;
      if (idx < 0 || idx >= S.addons.length || target < 0 || target >= S.addons.length) break;
      const tmp = S.addons[idx];
      S.addons[idx] = S.addons[target];
      S.addons[target] = tmp;
      appLog('ADDON', 'moved ' + tmp.name + ' ' + (act === 'addonMoveUp' ? 'up' : 'down'));
      save();
      Stremio.clearCaches();
      customPosterTried.clear();
      renderAddonsList(topLayer());
      syncLiveCatalogs({ reload: true, force: true });
      break;
    }
    case 'addonRemove': {
      const a = S.addons[Number(k)];
      if (!a) break;
      S.addons.splice(Number(k), 1);
      appLog('ADDON', 'removed ' + a.name);
      save();
      Stremio.clearCaches();
      customPosterTried.clear();
      renderAddonsList(topLayer());
      notify('Removed ' + a.name);
      syncLiveCatalogs({ reload: true, force: true });
      break;
    }
    case 'addonRefresh': {
      const a = S.addons[Number(k)];
      if (!a) break;
      b.disabled = true;
      b.textContent = 'Refreshing…';
      try {
        const fresh = await Stremio.fetchManifest(a.url);
        fresh.enabled = a.enabled;
        S.addons[Number(k)] = fresh;
        save();
        Stremio.clearCaches();
        customPosterTried.clear();
        renderAddonsList(topLayer());
        appLog('ADDON', 'refreshed ' + fresh.name);
        notify('Refreshed ' + fresh.name);
        syncLiveCatalogs({ reload: true, force: true });
      } catch (err) {
        appLog('ADDON', 'refresh fail ' + a.name + ' ' +
          ((err && err.message) || err));
        b.disabled = false;
        b.textContent = 'Refresh';
        notify('Refresh failed: ' + (err.message || 'Network error'));
      }
      break;
    }
  }
});

// Android lifecycle hooks
window.handleAndroidBack = () => {
  if (closeAboutLogsPanel()) return true;
  // Predictive commit exits from the peek spot; a main peek
  // falls through to the normal tab/search/root path.
  if (backPeek && commitBackPeek()) return true;
  if (topLayer()) { pop(); return true; }
  if (tab === 'home' && (homeCs3SearchOpen || homeCs3ResultsOpen)) {
    collapseHomeCs3Search();
    $('#homeCs3SearchInput')?.blur();
    return true;
  }
  if (tab !== 'home') {
    tab = 'home';
    renderDock();
    // Heavy home render after the back commit paints, so
    // the gesture itself never waits on it (fast back).
    requestAnimationFrame(() => renderHomeShell(false));
    return true;
  }
  // Root: finish straight through the bridge instead of
  // waiting for the evaluateJavascript result round-trip.
  try { native?.finishApp?.(); } catch (_) {}
  return false;
};

window.onAppResume = () => {
  appLog('APP', 'page resume tab=' + tab + ' deferred=' + catalogDeferred);
  forceClearBackPeek();
  // Art shed for playback comes back from the disk cache;
  // the page itself never reloaded, details included.
  try { restoreHomeAfterPlayback(); } catch (_) {}
  // Returning from minimize shouldn't reload everything
  // (KING 2026-12-22): current screen stays, only progress
  // refreshes quietly.
  playerOpen = false;
  // Page survived playback: the details layer is still
  // underneath, so the boot return-to-details flag must
  // not fire on a later cold start.
  try { localStorage.removeItem('strembox_return_detail'); } catch (_) {}
  try { native?.clearReturnDetail?.(); } catch (_) {}
  // Play-loading layer kept up for the player transition;
  // if this page survived playback, it must not linger.
  $$('.layer.playLoading').forEach((el) => el.remove());
  refreshProgress();
  refreshLastLinks();
  if (catalogDeferred) {
    const force = catalogDeferredForce;
    catalogDeferred = false;
    catalogDeferredForce = false;
    loadHomeCatalogs(force);
  } else if (tab === 'home') {
    // Progress changed while away (player/minimize): the
    // Continue Watching row adapts in place, no restart
    // and no catalog fetch.
    updateHomeRowsInPlace();
  }
};

// Cold-start splash fade (KING 2026-12-25): home has
// already painted behind the logo and the catalog fetch
// is already running. With cached rows, fade as soon as
// that paint lands; with no cache, hold the logo only
// until the first fresh rows arrive (capped, so a slow
// network never traps the user on the splash -- the
// skeleton is underneath either way). Kill/return boots
// have no splash element shown at all (#kill/#return).
function dismissSplash(cachedPainted) {
  const skip =
    location.hash === '#return' ||
    location.hash === '#kill' ||
    document.body.classList.contains('reduce-motion');
  const notifyNative = (immediate) => {
    try {
      if (native && typeof native.splashReady === 'function') {
        native.splashReady(!!immediate);
      }
    } catch (_) {}
  };
  if (skip) {
    notifyNative(true);
    return;
  }
  const bootAt = Date.now();
  const check = () => {
    const ready = cachedPainted || homeRows.length > 0 || (Date.now() - bootAt > 1400);
    if (ready) {
      requestAnimationFrame(() => requestAnimationFrame(() => {
        appLog('APP', 'splash ready ms=' + Math.round(performance.now()) +
          ' rows=' + homeRows.length);
        notifyNative(false);
      }));
    } else {
      setTimeout(check, 40);
    }
  };
  check();
}

// Boot. Home paints first, dock with it (KING 2026-12-23):
// the nav bar used to show alone on launch while home was
// still coming up. The dock stays hidden (index.html) until
// home is in the DOM, then both show in the same paint.
restoreCs3State();
appLog('APP', 'boot addons=' + S.addons.length + ' cs3Installed=' +
  (typeof Cs3 !== 'undefined' ? Cs3.installed().length : 0) +
  ' return=' + (location.hash === '#return') +
  ' kill=' + (location.hash === '#kill'));
applyMotionPref();
refreshProgress();
refreshLastLinks();
let homePainted = false;
try {
  const cachedRows = JSON.parse(localStorage.getItem('strembox_home_cache') || '[]');
  const cachedCs3Boot = (typeof Cs3 !== 'undefined' && Cs3.cachedHomeRows)
    ? Cs3.cachedHomeRows() : [];
  if ((Array.isArray(cachedRows) && cachedRows.length) || cachedCs3Boot.length) {
    homeRows = [...(Array.isArray(cachedRows) ? cachedRows : []), ...cachedCs3Boot];
    setHeroFromRows(homeRows);
    renderHomeShell(false);
    homePainted = true;
  }
} catch (_) {}
// No cache: home skeleton goes up now, so the dock never
// appears over the bare black shell.
if (!homePainted) renderHomeShell(true);
renderDock();
document.body.classList.add('booted');
let returnKeyBoot = '';
try {
  returnKeyBoot = localStorage.getItem('strembox_return_detail') || '';
  if (returnKeyBoot) localStorage.removeItem('strembox_return_detail');
} catch (_) {}
// Native return snapshot (player-only playback): the
// synchronous copy wins over the async localStorage
// flag, and its item/last-episode state is restored
// before the details page opens, so return lands on
// the same details page as before the main process
// exited for playback.
try {
  const rawSnap = native?.consumeReturnDetail?.();
  if (rawSnap) {
    const snap = JSON.parse(rawSnap);
    if (snap && snap.key) {
      returnKeyBoot = snap.key;
      if (snap.item && snap.item.id) {
        if (!S.metaMap || typeof S.metaMap !== 'object') S.metaMap = {};
        S.metaMap[snap.key] = { ...(S.metaMap[snap.key] || {}), ...snap.item };
      }
      if (snap.lastEpisode) {
        if (!S.lastEpisode || typeof S.lastEpisode !== 'object') S.lastEpisode = {};
        S.lastEpisode[snap.key] = snap.lastEpisode;
      }
      if (snap.lastSeason !== null && snap.lastSeason !== undefined) {
        if (!S.lastSeason || typeof S.lastSeason !== 'object') S.lastSeason = {};
        S.lastSeason[snap.key] = snap.lastSeason;
      }
      save();
    }
  }
} catch (_) {}
if (returnKeyBoot) {
  // Open details first so the return settle plays immediately
  // without competing against home catalog fetch/DOM churn.
  openDetail(returnKeyBoot, { fromPlayer: true });
  setTimeout(() => loadHomeCatalogs(false), 700);
} else {
  // Catalog fetch starts NOW, behind the cold-start splash
  // (KING 2026-12-25): cached home is already painted under
  // it and fresh rows stream in while the logo shows, so
  // home is ready the moment the splash fades -- the splash
  // never blocks or delays home loading.
  loadHomeCatalogs(false);
}
dismissSplash(homePainted);

// Subtle elastic overscroll bounce for vertical scroll views
// (Home, Search, Library, Settings, Details) without touching
// horizontal rails, sheets, sliders, or glass blur effects.
function installElasticOverscroll() {
  if (window.__elasticInstalled) return;
  window.__elasticInstalled = true;
  let scroller = null;
  let startX = 0;
  let startY = 0;
  let lastY = 0;
  let anchorY = null;
  let pull = 0;
  let axis = '';
  let rafId = 0;
  let clearTimer = 0;
  let pulling = false;

  const isHorizontalOrControl = (el) =>
    !!(el && el.closest && el.closest('input, textarea, select, [type="range"]'));

  const findScroller = (el) =>
    el && el.closest ? el.closest('.view.scroll, .layer.detail > .scroll') : null;

  const applyPull = () => {
    rafId = 0;
    if (!scroller || !scroller.isConnected) return;
    if (pull === 0) {
      scroller.style.willChange = '';
      scroller.style.transition = '';
      scroller.style.transform = '';
    } else {
      scroller.style.willChange = 'transform';
      scroller.style.transition = 'none';
      scroller.style.transform = `translate3d(0, ${pull.toFixed(1)}px, 0)`;
    }
  };

  const release = () => {
    if (rafId) {
      cancelAnimationFrame(rafId);
      rafId = 0;
    }
    const el = scroller;
    const hadPull = pulling && Math.abs(pull) > 0.5;
    scroller = null;
    anchorY = null;
    axis = '';
    pulling = false;
    pull = 0;
    if (!el || !hadPull) return;
    el.style.transition = 'transform 420ms cubic-bezier(0.22, 1.24, 0.36, 1)';
    el.style.transform = 'translate3d(0, 0, 0)';
    clearTimeout(clearTimer);
    clearTimer = setTimeout(() => {
      if (scroller !== el && el.isConnected) {
        el.style.willChange = '';
        el.style.transition = '';
        el.style.transform = '';
      }
    }, 440);
  };

  document.addEventListener('touchstart', (e) => {
    if (e.touches.length !== 1) { release(); return; }
    if (document.body.classList.contains('reduce-motion')) return;
    if (isHorizontalOrControl(e.target)) return;
    const sc = findScroller(e.target);
    if (!sc) return;
    clearTimeout(clearTimer);
    scroller = sc;
    startX = e.touches[0].clientX;
    startY = lastY = e.touches[0].clientY;
    anchorY = null;
    pull = 0;
    axis = '';
    pulling = false;
  }, { passive: true });

  document.addEventListener('touchmove', (e) => {
    if (!scroller) return;
    if (e.touches.length !== 1) { release(); return; }
    const x = e.touches[0].clientX;
    const y = e.touches[0].clientY;
    const dx = x - startX;
    const dyFromStart = y - startY;
    if (!axis) {
      if (Math.abs(dx) < 5 && Math.abs(dyFromStart) < 5) return;
      axis = Math.abs(dx) > Math.abs(dyFromStart) * 1.1 ? 'x' : 'y';
      if (axis === 'x') { scroller = null; return; }
    }
    const stepY = y - lastY;
    lastY = y;
    const maxScroll = Math.max(0, scroller.scrollHeight - scroller.clientHeight);
    const atTop = scroller.scrollTop <= 2;
    const atBottom = scroller.scrollTop >= maxScroll - 2;
    const pullingDown = (anchorY !== null ? y - anchorY : stepY) > 0;
    const pullingUp = (anchorY !== null ? y - anchorY : stepY) < 0;

    if (!pulling) {
      if ((atTop && stepY > 0) || (atBottom && stepY < 0)) {
        pulling = true;
        anchorY = y - (stepY > 0 ? 1 : -1);
      } else {
        return;
      }
    }

    const delta = y - anchorY;
    if ((atTop && delta > 0) || (atBottom && delta < 0)) {
      if (e.cancelable) e.preventDefault();
      const sign = delta >= 0 ? 1 : -1;
      const abs = Math.abs(delta);
      const maxPull = 56;
      pull = sign * maxPull * (1 - Math.exp(-abs / 130));
      if (!rafId) rafId = requestAnimationFrame(applyPull);
    } else if (pulling && ((pull > 0 && pullingUp) || (pull < 0 && pullingDown) || delta === 0)) {
      pull = 0;
      anchorY = null;
      pulling = false;
      if (!rafId) rafId = requestAnimationFrame(applyPull);
    }
  }, { passive: false });

  document.addEventListener('touchend', release, { passive: true });
  document.addEventListener('touchcancel', release, { passive: true });
}
installElasticOverscroll();

// Swipe-down-to-dismiss on bottom sheets (.layer.veil > .sheet):
// grab the top handle bar / header (excluding buttons) or pull down
// when the sheet body is already scrolled to the very top.
function installSheetSwipeDismiss() {
  if (window.__sheetSwipeInstalled) return;
  window.__sheetSwipeInstalled = true;
  let layer = null;
  let sheet = null;
  let body = null;
  let innerScroller = null;
  let fromHeader = false;
  let startX = 0;
  let startY = 0;
  let lastY = 0;
  let lastT = 0;
  let vy = 0;
  let dragY = 0;
  let dragging = false;
  let axis = '';
  let rafId = 0;
  let clearTimer = 0;

  const isControl = (el) =>
    !!(el && el.closest && el.closest('button, a, input, textarea, select, [type="range"]'));

  const findInnerScroller = (el, sh, sb) => {
    let cur = el && el.nodeType === 1 ? el : el?.parentElement || null;
    while (cur && sh.contains(cur)) {
      if (cur.scrollHeight > cur.clientHeight + 1) return cur;
      if (cur === sb) break;
      cur = cur.parentElement;
    }
    return sb;
  };

  const applyDrag = () => {
    rafId = 0;
    if (!sheet || !sheet.isConnected) return;
    sheet.style.willChange = 'transform';
    sheet.style.transition = 'none';
    sheet.style.transform = `translate3d(0, ${dragY.toFixed(1)}px, 0)`;
  };

  const reset = () => {
    if (rafId) {
      cancelAnimationFrame(rafId);
      rafId = 0;
    }
    const curLayer = layer;
    const curSheet = sheet;
    const wasDragging = dragging;
    const finalY = dragY;
    const finalVy = vy;
    layer = null;
    sheet = null;
    body = null;
    innerScroller = null;
    fromHeader = false;
    dragging = false;
    axis = '';
    dragY = 0;
    vy = 0;
    if (!curSheet || !curSheet.isConnected || !wasDragging) return;
    const threshold = Math.min(110, Math.max(68, (curSheet.offsetHeight || 400) * 0.24));
    const shouldClose = finalY > threshold || (finalY > 44 && finalVy > 0.55);
    if (shouldClose && curLayer === topLayer() && !curLayer.classList.contains('closing')) {
      curSheet.style.transition = '';
      curSheet.style.willChange = '';
      pop();
      return;
    }
    curSheet.style.transition = 'transform 260ms cubic-bezier(0.22, 1.15, 0.36, 1)';
    curSheet.style.transform = 'translate3d(0, 0, 0)';
    clearTimeout(clearTimer);
    clearTimer = setTimeout(() => {
      if (sheet !== curSheet && curSheet.isConnected) {
        curSheet.style.willChange = '';
        curSheet.style.transition = '';
        curSheet.style.transform = '';
      }
    }, 280);
  };

  document.addEventListener('touchstart', (e) => {
    if (e.touches.length !== 1) { reset(); return; }
    const l = e.target && e.target.closest ? e.target.closest('.layer.veil') : null;
    if (!l || l !== topLayer() || l.classList.contains('closing')) return;
    const sh = l.querySelector(':scope > .sheet');
    if (!sh || !sh.contains(e.target)) return;
    if (isControl(e.target)) return;
    const onHead = !!(e.target.closest('.handle, .sheetHead'));
    const sb = sh.querySelector('.sheetBody');
    const sc = !onHead && sb ? findInnerScroller(e.target, sh, sb) : sb;
    if (!onHead && (!sb || !sb.contains(e.target) || (sc && sc.scrollTop > 1))) return;
    clearTimeout(clearTimer);
    layer = l;
    sheet = sh;
    body = sb;
    innerScroller = sc;
    fromHeader = onHead;
    startX = e.touches[0].clientX;
    startY = lastY = e.touches[0].clientY;
    lastT = performance.now();
    vy = 0;
    dragY = 0;
    dragging = false;
    axis = '';
  }, { passive: true });

  document.addEventListener('touchmove', (e) => {
    if (!sheet || !layer || layer !== topLayer()) return;
    if (e.touches.length !== 1) { reset(); return; }
    const x = e.touches[0].clientX;
    const y = e.touches[0].clientY;
    const dx = x - startX;
    const dy = y - startY;
    if (!axis) {
      if (Math.abs(dx) < 5 && Math.abs(dy) < 5) return;
      axis = Math.abs(dx) > Math.abs(dy) * 1.1 ? 'x' : 'y';
      if (axis === 'x') { layer = null; sheet = null; body = null; innerScroller = null; return; }
    }
    const now = performance.now();
    const dt = Math.max(1, now - lastT);
    vy = (y - lastY) / dt;
    lastY = y;
    lastT = now;

    if (!dragging) {
      const scTop = innerScroller ? innerScroller.scrollTop : (body ? body.scrollTop : 0);
      if (dy > 4 && (fromHeader || scTop <= 1)) {
        dragging = true;
        startY = y - 1;
      } else if (dy < -4 && !fromHeader) {
        layer = null; sheet = null; body = null; innerScroller = null;
        return;
      } else {
        return;
      }
    }

    const pull = y - startY;
    if (pull >= 0) {
      if (e.cancelable) e.preventDefault();
      dragY = pull;
      if (!rafId) rafId = requestAnimationFrame(applyDrag);
    } else if (fromHeader) {
      if (e.cancelable) e.preventDefault();
      dragY = 0;
      if (!rafId) rafId = requestAnimationFrame(applyDrag);
    } else {
      dragY = 0;
      dragging = false;
      sheet.style.transition = '';
      sheet.style.transform = '';
      sheet.style.willChange = '';
      layer = null; sheet = null; body = null; innerScroller = null;
    }
  }, { passive: false });

  document.addEventListener('touchend', reset, { passive: true });
  document.addEventListener('touchcancel', reset, { passive: true });
}
installSheetSwipeDismiss();
