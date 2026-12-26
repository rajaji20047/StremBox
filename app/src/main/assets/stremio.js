'use strict';

/*
 * StremBox Stremio Addon Protocol Client
 * ZERO bundled catalog — all catalogs, metadata, search, episodes, and streams
 * are fetched live from installed Stremio addons.
 * Default on first launch: Cinemeta (catalog & meta only — user adds stream addons).
 */

const CINEMETA_URL = 'https://v3-cinemeta.strem.io/manifest.json';

const DEFAULT_CINEMETA = {
  url: CINEMETA_URL,
  baseUrl: 'https://v3-cinemeta.strem.io',
  id: 'com.linvo.cinemeta',
  name: 'Cinemeta',
  version: '3.0.13',
  description: 'Official Stremio catalog & metadata addon for movies and series.',
  resources: ['catalog', 'meta', 'addon_catalog'],
  types: ['movie', 'series'],
  idPrefixes: ['tt'],
  catalogs: [
    { type: 'movie', id: 'top', name: 'Popular', extra: [{ name: 'search' }, { name: 'genre' }, { name: 'skip' }] },
    { type: 'series', id: 'top', name: 'Popular', extra: [{ name: 'search' }, { name: 'genre' }, { name: 'skip' }] },
    { type: 'movie', id: 'year', name: 'New', extra: [{ name: 'genre' }, { name: 'skip' }] },
    { type: 'series', id: 'year', name: 'New', extra: [{ name: 'genre' }, { name: 'skip' }] },
    { type: 'movie', id: 'imdbRating', name: 'Featured', extra: [{ name: 'genre' }, { name: 'skip' }] },
    { type: 'series', id: 'imdbRating', name: 'Featured', extra: [{ name: 'genre' }, { name: 'skip' }] },
  ],
  enabled: true,
  isDefault: true,
  addedAt: 0,
};

const Stremio = (() => {
  // App Logs (KING 2026-12-25: every app process except
  // the player). Operation summaries + timing + failures
  // only; prefetch/image/render noise stays out.
  const alog = (tag, message) => {
    try { window.Native?.logApp?.(tag, String(message)); } catch (_) {}
  };
  // Prefetch can fail the same TMDB path for many titles at
  // once: one line a minute per path/status, not one a title.
  const metaLogAt = new Map();
  const alogMetaOnce = (message) => {
    const now = Date.now();
    if (now - (metaLogAt.get(message) || 0) < 60000) return;
    metaLogAt.set(message, now);
    alog('META', message);
  };
  const catalogCache = new Map();
  const catalogFetchSeq = new Map();
  let catalogCacheGen = 0;
  const metaCache = new Map();
  const metaInflight = new Map();
  const customPosterCache = new Map();
  const customPosterInflight = new Map();
  const logoRetry = new Map();
  const streamCache = new Map();
  const inflight = new Map();
  const CACHE_TTL_MS = 10 * 60 * 1000;
  // Long sessions: cap every cache, oldest out first, no memory growth.
  function cacheSet(map, key, value, cap) {
    if (map.has(key)) map.delete(key);
    map.set(key, value);
    while (map.size > cap) map.delete(map.keys().next().value);
  }
  const STREAM_CACHE_TTL_MS = 90 * 1000;
  // Persistent meta cache kept in memory: parsing + stringifying
  // the whole 300-entry cache on every fetchMeta (96-title home
  // prefetch) blocked the main thread and made home lag while
  // catalogs loaded (KING 2026-12-23). Load once, write debounced.
  let savedMetaCache = null;
  let savedMetaTimer = 0;
  function loadSavedMeta() {
    if (savedMetaCache) return savedMetaCache;
    try {
      const parsed = JSON.parse(localStorage.getItem('strembox_meta_cache') || '{}');
      savedMetaCache = parsed && typeof parsed === 'object' && !Array.isArray(parsed)
        ? parsed : {};
      // Older strict entries predate the current match rules
      // and may hold a wrong match forever: drop them once.
      Object.keys(savedMetaCache).forEach((k) => {
        if (/:strict[2-6]:/.test(k)) delete savedMetaCache[k];
      });
    } catch (_) { savedMetaCache = {}; }
    return savedMetaCache;
  }
  function writeSavedMeta() {
    const saved = loadSavedMeta();
    try {
      localStorage.setItem('strembox_meta_cache', JSON.stringify(saved));
    } catch (_) {
      // Quota full must not silently lose every later save:
      // drop the oldest half and retry once.
      const keys = Object.keys(saved);
      keys.slice(0, Math.ceil(keys.length / 2)).forEach((k) => delete saved[k]);
      try { localStorage.setItem('strembox_meta_cache', JSON.stringify(saved)); } catch (_) {}
    }
  }
  function persistSavedMeta() {
    clearTimeout(savedMetaTimer);
    savedMetaTimer = setTimeout(writeSavedMeta, 800);
  }
  // Player launch destroys the home WebView: a pending
  // debounced write dies with it and the return details
  // page refetched metadata it already had (KING
  // 2026-12-25). Flush synchronously before launch.
  function flushMetaCache() {
    clearTimeout(savedMetaTimer);
    if (savedMetaCache) writeSavedMeta();
  }
  let metaCacheGen = 0;

  function normalizeAddonUrl(raw) {
    let u = String(raw || '').trim();
    if (!u) return '';
    if (/^stremio:\/\//i.test(u)) u = 'https://' + u.slice(10);
    if (!/^https?:\/\//i.test(u)) u = 'https://' + u;
    u = u.replace(/#.*$/, '');
    const qIdx = u.indexOf('?');
    const query = qIdx >= 0 ? u.slice(qIdx) : '';
    let pathPart = (qIdx >= 0 ? u.slice(0, qIdx) : u).replace(/\/+$/, '');
    if (!pathPart.endsWith('/manifest.json')) pathPart += '/manifest.json';
    return pathPart + query;
  }

  function addonBaseUrl(manifestUrl) {
    return String(manifestUrl || '').replace(/[#?].*$/, '').replace(/\/manifest\.json$/i, '').replace(/\/+$/, '');
  }

  function addonQuery(addon) {
    const u = String(addon?.url || '');
    const qIdx = u.indexOf('?');
    return qIdx >= 0 ? u.slice(qIdx).replace(/#.*$/, '') : '';
  }

  function buildAddonUrl(addon, path) {
    const base = addonBaseUrl(addon?.baseUrl || addon?.url);
    const p = String(path || '').startsWith('/') ? String(path) : '/' + String(path || '');
    return `${base}${p}${addonQuery(addon)}`;
  }

  function resolveAddonAssetUrl(raw, baseUrl) {
    const u = String(raw || '').trim();
    if (!u) return '';
    if (/^https?:\/\//i.test(u)) return u;
    if (u.startsWith('//')) return 'https:' + u;
    try {
      return new URL(u, String(baseUrl || '').replace(/\/+$/, '') + '/').href;
    } catch (_) {
      return u;
    }
  }

  function resourceNames(addon) {
    const out = new Set();
    const res = addon?.resources;
    if (!Array.isArray(res)) return out;
    for (const r of res) {
      if (typeof r === 'string') out.add(r);
      else if (r && typeof r === 'object' && r.name) out.add(String(r.name));
    }
    return out;
  }

  function matchesPrefix(prefixes, id) {
    if (!Array.isArray(prefixes) || !prefixes.length || !id) return true;
    return prefixes.some((p) => p && id.startsWith(String(p)));
  }

  function addonSupports(addon, resource, type, id) {
    if (!addon || addon.enabled === false) return false;
    const res = addon.resources;
    let ok = false;
    let matchedObj = null;

    if (Array.isArray(res) && res.length) {
      for (const r of res) {
        if (r === resource) {
          ok = true;
          break;
        }
        if (r && typeof r === 'object' && r.name === resource) {
          if (type && Array.isArray(r.types) && r.types.length && !r.types.includes(type)) continue;
          if (!matchesPrefix(r.idPrefixes, id)) continue;
          ok = true;
          matchedObj = r;
          break;
        }
      }
    } else if (resource === 'catalog' && Array.isArray(addon.catalogs) && addon.catalogs.length) {
      ok = true;
    } else if (resource === 'stream') {
      // Some minimal manifests omit resources array; only allow if they don't explicitly forbid type
      ok = !Array.isArray(res) || res.length === 0;
    }

    if (!ok) return false;
    if (!matchedObj) {
      if (type && Array.isArray(addon.types) && addon.types.length && !addon.types.includes(type)) return false;
      if (!matchesPrefix(addon.idPrefixes, id)) return false;
    }
    return true;
  }

  const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

  function isRetryableStatus(status) {
    return status === 408 || status === 429 || (status >= 500 && status <= 504);
  }

  async function fetchJsonOnce(url, timeoutMs, outerSignal) {
    const ac = new AbortController();
    const timer = setTimeout(() => ac.abort(), timeoutMs);
    const onOuterAbort = () => ac.abort();
    if (outerSignal) {
      if (outerSignal.aborted) { clearTimeout(timer); throw new DOMException('Aborted', 'AbortError'); }
      outerSignal.addEventListener('abort', onOuterAbort, { once: true });
    }
    try {
      const res = await fetch(url, {
        signal: ac.signal,
        credentials: 'omit',
        cache: 'no-store',
        headers: { Accept: 'application/json' },
      });
      if (!res.ok) {
        const err = new Error('HTTP ' + res.status);
        err.status = res.status;
        throw err;
      }
      // Same 8MB cap the native bridge enforces: the old
      // 4MB JS cap threw away a big addon's whole stream
      // list even though native had already delivered it.
      const declared = Number(res.headers.get('content-length') || 0);
      if (declared > 8 * 1024 * 1024) throw new Error('Response too large');
      const text = await res.text();
      if (text.length > 8 * 1024 * 1024) throw new Error('Response too large');
      if (!text || !text.trim()) throw new Error('Empty response');
      try {
        return JSON.parse(text);
      } catch (_) {
        throw new Error('Invalid JSON response');
      }
    } finally {
      clearTimeout(timer);
      if (outerSignal) outerSignal.removeEventListener('abort', onOuterAbort);
    }
  }

  async function fetchJson(url, timeoutMs = 15000, opts = {}) {
    const retries = opts.retries ?? 1;
    const outerSignal = opts.signal || null;
    const dedupeKey = opts.dedupe === false ? null : url;

    if (dedupeKey && inflight.has(dedupeKey) && !outerSignal) {
      return inflight.get(dedupeKey);
    }

    const task = (async () => {
      let lastErr = null;
      // Retry budget lives inside the deadline: a retry after
      // a slow failure must not double the total wait.
      const deadlineAt = opts.deadlineAt || (Date.now() + timeoutMs);
      for (let attempt = 0; attempt <= retries; attempt++) {
        if (outerSignal?.aborted) throw new DOMException('Aborted', 'AbortError');
        const remaining = deadlineAt - Date.now();
        if (attempt > 0 && remaining < 1200) break;
        try {
          return await fetchJsonOnce(url, Math.max(1, Math.min(timeoutMs, remaining)), outerSignal);
        } catch (e) {
          lastErr = e;
          if (outerSignal?.aborted) throw e;
          // Don't retry definitive client errors (400, 401, 403, 404, Invalid JSON)
          const nonRetry = e && typeof e.status === 'number' && !isRetryableStatus(e.status);
          const badJson = e && e.message === 'Invalid JSON response';
          // A timeout already burned the full budget and a 429
          // means back off: retrying either only makes Play slower.
          const noRetry = e?.name === 'AbortError' || e?.status === 429;
          if (nonRetry || badJson || noRetry || attempt >= retries) break;
          const backoff = Math.min(350 * (attempt + 1),
            Math.max(0, deadlineAt - Date.now() - 1200));
          if (backoff <= 0) break;
          await sleep(backoff);
        }
      }
      throw lastErr || new Error('Network error');
    })();

    if (dedupeKey && !outerSignal) {
      inflight.set(dedupeKey, task);
      task.finally(() => inflight.delete(dedupeKey)).catch(() => {});
    }
    return task;
  }

  async function fetchManifest(rawUrl) {
    const manifestStartedAt = Date.now();
    const manifestUrl = normalizeAddonUrl(rawUrl);
    if (!manifestUrl) throw new Error('Invalid addon URL');
    // Hedged fetch: if the first manifest request is still
    // hanging after 4s (slow connection, cold addon server),
    // a second one races it and whichever lands first wins,
    // instead of the add sitting on one stuck request for
    // the full 15s. The 15s ceiling itself stays, so a
    // cold-starting addon still gets its time.
    const deadlineAt = Date.now() + 15000;
    const first = fetchJson(manifestUrl, 15000, { deadlineAt, dedupe: false });
    const hedged = new Promise((resolve, reject) => {
      let settled = false;
      let hedgeTimer = 0;
      const win = (v) => { if (!settled) { settled = true; clearTimeout(hedgeTimer); resolve(v); } };
      const lose = (e) => { if (!settled) { settled = true; clearTimeout(hedgeTimer); reject(e); } };
      first.then(win, (e) => {
        // Fast definitive failure: no point waiting for the
        // hedge timer, surface it now.
        if (Date.now() < deadlineAt - 11000) lose(e);
        else second.then(win, lose);
      });
      const second = new Promise((res2, rej2) => {
        hedgeTimer = setTimeout(() => {
          if (settled) { rej2(new Error('superseded')); return; }
          fetchJson(manifestUrl, Math.max(1, deadlineAt - Date.now()),
            { deadlineAt, dedupe: false }).then(res2, rej2);
        }, 4000);
      });
      second.then(win, (e) => { if (e.message !== 'superseded') first.then(win, lose); });
    });
    const m = await hedged;
    if (!m || typeof m !== 'object' || !m.id || !m.name) {
      alog('ADDON', 'manifest invalid ' + manifestUrl);
      throw new Error('Invalid Stremio manifest');
    }
    alog('ADDON', 'manifest ' + m.name + ' catalogs=' +
      (Array.isArray(m.catalogs) ? m.catalogs.length : 0) +
      ' ms=' + (Date.now() - manifestStartedAt));
    return {
      url: manifestUrl,
      baseUrl: addonBaseUrl(manifestUrl),
      id: String(m.id),
      name: String(m.name),
      version: String(m.version || ''),
      description: String(m.description || '').slice(0, 220),
      resources: Array.isArray(m.resources) ? m.resources : [],
      types: Array.isArray(m.types) ? m.types : [],
      idPrefixes: Array.isArray(m.idPrefixes) ? m.idPrefixes : null,
      configurationRequired: !!m.behaviorHints?.configurationRequired,
      // If one manifest repeats a catalog (type + id), keep
      // only the first, so no duplicate row forms.
      catalogs: (() => {
        const seen = new Set();
        const out = [];
        for (const c of (Array.isArray(m.catalogs) ? m.catalogs : [])) {
          if (!c || !c.type || !c.id) continue;
          const k = `${c.type}|${c.id}`;
          if (seen.has(k)) continue;
          seen.add(k);
          out.push(c);
        }
        return out;
      })(),
      enabled: true,
      addedAt: Date.now(),
    };
  }

  function isExtraRequired(cat, extraName) {
    const extra = Array.isArray(cat?.extra) ? cat.extra : [];
    const found = extra.find((e) => e && e.name === extraName);
    return !!(found && found.isRequired);
  }

  function hasSearchExtra(cat) {
    if (Array.isArray(cat?.extraSupported) && cat.extraSupported.includes('search')) return true;
    const extra = Array.isArray(cat?.extra) ? cat.extra : [];
    return extra.some((e) => e && e.name === 'search');
  }

  function hasGenreExtra(cat) {
    if (Array.isArray(cat?.extraSupported) && cat.extraSupported.includes('genre')) return true;
    const extra = Array.isArray(cat?.extra) ? cat.extra : [];
    return extra.some((e) => e && e.name === 'genre');
  }

  function getGenreOptions(cat) {
    const extra = Array.isArray(cat?.extra) ? cat.extra : [];
    const found = extra.find((e) => e && e.name === 'genre');
    return Array.isArray(found?.options) ? found.options.filter(Boolean).map(String) : [];
  }

  function buildCatalogUrl(addon, type, catalogId, extraObj) {
    const parts = [];
    if (extraObj) {
      for (const [k, v] of Object.entries(extraObj)) {
        if (v !== undefined && v !== null && String(v).trim() !== '') {
          parts.push(`${encodeURIComponent(k)}=${encodeURIComponent(String(v))}`);
        }
      }
    }
    const suffix = parts.length ? '/' + parts.join('&') : '';
    return buildAddonUrl(addon, `/catalog/${encodeURIComponent(type)}/${encodeURIComponent(catalogId)}${suffix}.json`);
  }

  async function fetchCatalog(addon, type, catalogId, extraObj = null, useCache = true) {
    const catalogStartedAt = Date.now();
    const url = buildCatalogUrl(addon, type, catalogId, extraObj);
    if (useCache) {
      const hit = catalogCache.get(url);
      if (hit && Date.now() - hit.at < CACHE_TTL_MS) return hit.data;
    }
    const seq = (catalogFetchSeq.get(url) || 0) + 1;
    catalogFetchSeq.set(url, seq);
    const gen = catalogCacheGen;
    let data;
    try {
      data = await fetchJson(url, 15000);
    } catch (e) {
      alog('CATALOG', 'fetch fail ' + addon.name + ' ' + type + '/' +
        catalogId + (extraObj?.search ? ' search="' + extraObj.search + '"' : '') +
        ' ms=' + (Date.now() - catalogStartedAt) + ' ' +
        ((e && e.message) || e));
      throw e;
    }
    // Each title (type + id) once per row; if the addon
    // sends duplicates keep the first, order stays as-is.
    const seenMeta = new Set();
    const metas = (Array.isArray(data?.metas) ? data.metas : []).map((m) => {
      if (!m) return null;
      const poster = resolveAddonAssetUrl(m.poster, addon.baseUrl);
      const background = resolveAddonAssetUrl(m.background, addon.baseUrl);
      const logo = resolveAddonAssetUrl(m.logo, addon.baseUrl);
      return (poster !== (m.poster || '') || background !== (m.background || '') || logo !== (m.logo || ''))
        ? { ...m, poster, background, logo }
        : m;
    }).filter((m) => {
      if (!m || !m.id || !m.name) return false;
      // Dead title: no poster/background fetched = not shown
      // in the row (KING 2026-12-22).
      if (!m.poster && !m.background) return false;
      const k = `${m.type || type}:${String(m.id).trim()}`;
      if (seenMeta.has(k)) return false;
      seenMeta.add(k);
      return true;
    });
    // Only the newest fetch for this catalog writes the
    // cache: a slow pre-refresh reply landing after the
    // refresh button's fetch used to restore stale rows.
    if (gen === catalogCacheGen && catalogFetchSeq.get(url) === seq) {
      cacheSet(catalogCache, url, { at: Date.now(), data: metas }, 24);
    }
    alog('CATALOG', 'fetch ' + addon.name + ' ' + type + '/' + catalogId +
      (extraObj?.search ? ' search="' + extraObj.search + '"' : '') +
      (extraObj?.skip ? ' skip=' + extraObj.skip : '') +
      (extraObj?.genre ? ' genre=' + extraObj.genre : '') +
      ' items=' + metas.length + ' ms=' + (Date.now() - catalogStartedAt));
    return metas;
  }


  // TMDB metadata (KING 2026-12-22): v3 API key AND v4 read
  // token both work; app detects by shape. Key stays on phone.
  function tmdbKey() {
    // Secret-only key, hardened in native (KING 2026-12-22).
    try { return String(window.Native?.getTmdbKey?.() || '').trim(); } catch (_) { return ''; }
  }
  async function tmdbFetch(path, net = null, lang = 'en-US') {
    const key = tmdbKey();
    if (!key) { if (net) net.unavailable = true; return null; }
    const isV4 = key.length > 60 || key.startsWith('eyJ');
    const url = `https://api.themoviedb.org/3${path}${path.includes('?') ? '&' : '?'}language=${lang}` +
      (isV4 ? '' : `&api_key=${encodeURIComponent(key)}`);
    for (let attempt = 0; attempt < 2; attempt++) {
      const ac = new AbortController();
      const timer = setTimeout(() => ac.abort(), 6000);
      const started = Date.now();
      try {
        const res = await fetch(url, {
          signal: ac.signal,
          headers: isV4 ? { Authorization: `Bearer ${key}`, accept: 'application/json' }
                        : { accept: 'application/json' },
        });
        if (!res.ok) {
          const transient = res.status === 408 || res.status === 429 ||
            (res.status >= 500 && res.status <= 504);
          if (transient && attempt === 0) { await sleep(450); continue; }
          if (net) {
            if (transient) net.failed = true;
            else net.unavailable = true;
          }
          alogMetaOnce('tmdb HTTP ' + res.status + ' ' +
            String(path).split('?')[0].replace(/\/\d+/g, '/:id'));
          return null;
        }
        return await res.json();
      } catch (_) {
        // A full timeout already burned its budget; retrying it
        // only doubles the wait. Quick network/parse failures
        // get one retry so a blip is not a 10-minute miss.
        if (attempt === 0 && Date.now() - started < 2500) { await sleep(350); continue; }
        if (net) net.failed = true;
        alogMetaOnce('tmdb fetch fail ' +
          String(path).split('?')[0].replace(/\/\d+/g, '/:id'));
        return null;
      } finally { clearTimeout(timer); }
    }
    return null;
  }
  async function tmdbTest(key) {
    const k = String(key || '').trim();
    if (!k) return { ok: false, msg: 'Key is empty' };
    const isV4 = k.length > 60 || k.startsWith('eyJ');
    try {
      const res = await fetch(
        `https://api.themoviedb.org/3/configuration${isV4 ? '' : `?api_key=${encodeURIComponent(k)}`}`,
        { headers: isV4 ? { Authorization: `Bearer ${k}` } : {} });
      if (res.ok) return { ok: true, msg: isV4 ? 'v4 token connected' : 'v3 key connected' };
      return { ok: false, msg: `TMDB refused (${res.status}) — key is wrong or incomplete` };
    } catch (_) { return { ok: false, msg: 'Network could not reach TMDB' }; }
  }
  // Clean CS3 title: strip year/bracket/language-quality
  // tags, only the real title stays, no wrong match.
  function cleanTitleHint(nameHint) {
    return String(nameHint || '')
      .replace(/\.(mkv|mp4|avi|mov|webm|m4v)$/i, ' ')
      .replace(/\(([^)]*)\)/g, (m, inner) => /^(us|uk|usa|in|india|kr|jp|cn|au|ca|nz|ie|za)$/i.test(inner.trim()) ? ' ' + inner.trim() + ' ' : ' ')
      .replace(/\[[^\]]*\]/g, ' ')
      .replace(/\b(ddp|eac3|ac3|aac|dd)\s?\d[.\s]\d\b/gi, ' ')
      .replace(/\bh[.\s]?(264|265)\b/gi, ' ')
      .replace(/[._]+/g, ' ')
      .replace(/\b(19|20)\d{2}\b/g, ' ')
      .replace(/\b(hindi|dubbed|dual[- ]audio|multi[- ]audio|english|web[- ]?dl|webrip|hdrip|bluray|blu[- ]ray|brrip|dvdrip|dvdscr|hdtv|camrip|hdcam|hdts|predvd|4k|uhd|2160p|1080p|720p|480p|360p|hdr10|hdr|dolby|atmos|hevc|x264|x265|h264|h265|10bit|aac|ac3|ddp|esubs?|subs?|org|amzn|nf|dsnp|hotstar|zee5|sonyliv|jiocinema|prime video|netflix|remastered|extended|unrated|uncut|proper|repack|internal|limited|director'?s cut|season \d+|season|s\d{1,2}e\d{1,3}|s\d{1,2}|complete pack|complete|full movie)\b/gi, ' ')
      .replace(/\s+/g, ' ').trim();
  }
  // Accents fold (Amelie == Amélie) and non-Latin titles keep
  // their letters instead of normalising to an empty string.
  // Leading article and sequel-number spelling are not identity:
  // "The Family Man" == "Family Man", "Chapter II" == "Chapter 2".
  const NUMBER_WORDS = {
    one: '1', two: '2', three: '3', four: '4', five: '5',
    six: '6', seven: '7', eight: '8', nine: '9', ten: '10',
    ii: '2', iii: '3', iv: '4', vi: '6', vii: '7', viii: '8', ix: '9',
  };
  const normTitle = (x) => {
    let out = String(x || '').toLowerCase()
      .replace(/ß/g, 'ss').replace(/æ/g, 'ae').replace(/œ/g, 'oe')
      .replace(/ø/g, 'o').replace(/đ/g, 'd').replace(/ł/g, 'l')
      .replace(/þ/g, 'th')
      .normalize('NFD').replace(/[\u0300-\u036f]/g, '')
      .replace(/&/g, ' and ').replace(/[^\p{L}\p{N}]+/gu, ' ').trim();
    out = out.split(' ').map((w) => NUMBER_WORDS[w] || w).join(' ');
    const stripped = out.replace(/^(the|a|an)\s+/, '');
    return stripped || out;
  };
  // Release-year hint from a provider title. A year inside the
  // title itself ("1917", "2001: A Space Odyssey (1968)") must
  // not become the release year and poison the match.
  function yearHint(name) {
    const text = String(name || '');
    const paren = [...text.matchAll(/\((19|20)\d{2}\)/g)];
    if (paren.length) return Number(paren[paren.length - 1][0].slice(1, 5));
    const years = [...text.matchAll(/\b(19|20)\d{2}\b/g)];
    if (!years.length) return 0;
    if (years.length > 1) return Number(years[years.length - 1][0]);
    const only = years[0];
    if (only.index === 0) {
      const rest = cleanTitleHint(text.slice(only[0].length));
      if (rest.split(' ').filter(Boolean).length > 1) return 0;
    }
    return Number(only[0]);
  }
  function yearOk(candidateYear, wantYear) {
    if (!wantYear) return true;
    const y = Number(String(candidateYear || '').slice(0, 4));
    return y > 0 && Math.abs(y - Number(wantYear)) <= 1;
  }
  // Strict title match (CS3): exact, or one title is the other
  // plus a subtitle ("Pushpa 2" -> "Pushpa 2: The Rule") — the
  // prefix form only counts with a matching year, so a same-name
  // different-year title never attaches.
  function matchInfo(names, cleanHint, candidateYear, wantYear) {
    const b = normTitle(cleanHint);
    if (!b) return null;
    const y = Number(String(candidateYear || '').slice(0, 4)) || 0;
    const yearDiff = wantYear && y ? Math.abs(y - Number(wantYear)) : null;
    let best = null;
    for (const name of [].concat(names || [])) {
      const a = normTitle(name);
      if (!a) continue;
      let info = null;
      if (a === b) {
        info = { exact: true, prefix: false, score: 100 };
      } else if (wantYear && yearDiff !== null && yearDiff <= 1) {
        const short = a.length < b.length ? a : b;
        const long = a.length < b.length ? b : a;
        if (short.length >= 6 && long.startsWith(short + ' ')) {
          const extraWords = long.slice(short.length + 1).split(' ').length;
          info = {
            exact: false, prefix: true,
            score: 65 - Math.min(20, extraWords * 4 + (long.length - short.length) / 12),
          };
        }
      }
      if (!info) continue;
      info.yearDiff = yearDiff;
      info.yearExact = !!wantYear && yearDiff === 0;
      info.yearOk = !wantYear || (yearDiff !== null && yearDiff <= 1);
      if (wantYear) {
        info.score += yearDiff === 0 ? 30 : yearDiff === 1 ? 22
          : yearDiff === null ? -5 : -45;
      }
      if (!best || info.score > best.score) best = info;
    }
    return best;
  }
  function titleMatch(candidate, cleanHint, candidateYear, wantYear) {
    return !!matchInfo(candidate, cleanHint, candidateYear, wantYear);
  }
  // Pick the strict candidate by score, not API order. An exact
  // title from the wrong year must not beat a subtitle title
  // from the right year; a wrong-year exact title is only a
  // relaxed fallback when it is the sole exact title found.
  function pickStrictCandidate(candidates, cleanHint, wantYear, namesOf, yearOf, tieOf, opts = {}) {
    const scored = [];
    for (const c of candidates || []) {
      const info = matchInfo(namesOf(c), cleanHint, yearOf(c), wantYear);
      if (!info) continue;
      scored.push({ c, info, tie: Number(tieOf?.(c)) || 0 });
    }
    // Score first, popularity only breaks a true tie: the
    // tie bonus used to overturn year exactness, so a popular
    // same-name title from the next year beat the exact-year
    // one and its poster/logo/rating landed on the page.
    const eligible = scored.filter((x) => x.info.yearOk)
      .sort((a, b) => (b.info.score - a.info.score) || (b.tie - a.tie));
    if (eligible.length) {
      const exact = eligible.filter((x) => x.info.exact);
      const exactYears = exact.map((x) =>
        Number(String(yearOf(x.c) || '').slice(0, 4)) || 0);
      // No year hint and several exact titles from different
      // years (Dune 1984 vs 2021, or a remake one year apart):
      // popularity must not pick the poster. Ambiguous means
      // no match; the provider's own poster stays instead of
      // a wrong one.
      if (!wantYear && exact.length > 1 &&
          (exactYears.some((y) => !y) ||
           Math.max(...exactYears) - Math.min(...exactYears) >= 1)) {
        return null;
      }
      // Year hint with exact titles on both sides of it and
      // none on it (2019 + 2021 for a 2020 hint): the hint is
      // off by one either way, so either pick is a guess.
      if (wantYear && exact.length > 1 &&
          !exact.some((x) => x.info.yearExact) &&
          exactYears.some((y) => y && y < Number(wantYear)) &&
          exactYears.some((y) => y > Number(wantYear))) {
        return null;
      }
      const hit = eligible[0].c;
      hit._matchExact = eligible[0].info.exact;
      hit._matchYearExact = eligible[0].info.yearExact;
      hit._yearRelaxed = false;
      return hit;
    }
    // Wrong-year sole exact title: never for a movie (that
    // is a remake's poster). Series only, and only when the
    // candidate starts before the hint year -- the hint is
    // then a season year, not a newer remake.
    const relaxed = scored.filter((x) => x.info.exact);
    if (opts.allowYearRelaxed && relaxed.length === 1 &&
        (Number(String(yearOf(relaxed[0].c) || '').slice(0, 4)) || 0) > 0 &&
        (Number(String(yearOf(relaxed[0].c) || '').slice(0, 4)) || 0) <
          Number(wantYear) &&
        (Number(String(yearOf(relaxed[0].c) || '').slice(0, 4)) || 0) >=
          Number(wantYear) - 12) {
      const hit = relaxed[0].c;
      hit._matchExact = true;
      hit._matchYearExact = false;
      hit._yearRelaxed = true;
      return hit;
    }
    return null;
  }

  async function tmdbMeta(type, id, nameHint, opts = {}) {
    const net = opts._net || null;
    if (!tmdbKey()) { if (net) net.unavailable = true; return null; }
    const kind = type === 'series' ? 'tv' : 'movie';
    let tmdbId = null;
    let searchHit = null;
    let yearRelaxed = false;
    const m = String(id).match(/^tmdb:(\d+)$/i) || String(id).match(/^(\d+)$/);
    if (m && !opts.strict) tmdbId = m[1];
    if (!tmdbId && /^tt\d+$/.test(String(id))) {
      const found = await tmdbFetch(`/find/${id}?external_source=imdb_id`, net);
      // Strict: never fall back to the other type. Movie and TV
      // ids are separate namespaces, so reusing the other
      // type's numeric id fetched an unrelated title.
      const hit = (kind === 'tv' ? found?.tv_results : found?.movie_results)?.[0] ||
        (opts.strict ? null : (found?.movie_results?.[0] || found?.tv_results?.[0]));
      if (hit) { tmdbId = hit.id; searchHit = hit; }
    }
    if (!tmdbId && nameHint) {
      const clean = cleanTitleHint(nameHint);
      const norm = normTitle;
      const yearQ = opts.year
        ? (kind === 'tv' ? `&first_air_date_year=${opts.year}` : `&year=${opts.year}`) : '';
      const tieOf = (r) => Math.min(10,
        Math.log10((Number(r.vote_count) || 0) + 1) * 2 +
        Math.min(3, (Number(r.popularity) || 0) / 100));
      const pickStrict = (results, target = clean) => pickStrictCandidate(
        results, target, opts.year,
        (r) => [r.title || r.name, r.original_title || r.original_name],
        (r) => r.release_date || r.first_air_date, tieOf,
        { allowYearRelaxed: kind === 'tv' });
      // Exact titles can sit past page 1 for common names, and
      // a "unique" wrong-year exact title on page 1 is not
      // unique until later pages are checked. Fetch up to
      // page 3 only when page 1 has no solid match.
      const searchStrict = async (target, useYear) => {
        const base = `/search/${kind}?query=${encodeURIComponent(target)}${useYear ? yearQ : ''}`;
        const first = await tmdbFetch(base, net);
        let results = Array.isArray(first?.results) ? first.results : [];
        let hit = pickStrict(results, target);
        const totalPages = Number(first?.total_pages) || 1;
        if ((!hit || hit._yearRelaxed) && totalPages > 1) {
          const pages = [];
          for (let pg = 2; pg <= Math.min(3, totalPages); pg++) pages.push(pg);
          const more = await Promise.all(pages.map((pg) =>
            tmdbFetch(`${base}&page=${pg}`, net)));
          const seen = new Set(results.map((r) => r.id));
          for (const found of more) {
            for (const r of found?.results || []) {
              if (!seen.has(r.id)) { seen.add(r.id); results.push(r); }
            }
          }
          hit = pickStrict(results, target);
        }
        return hit;
      };
      if (opts.strict) {
        // Series catalog year is often a season/latest year,
        // not first-air year: the year-filtered search then
        // misses and the unfiltered retry added a whole serial
        // round trip (KING 2026-12-23 series metadata late).
        // Series searches unfiltered first (scoring still uses
        // the year); the filtered search only runs when that
        // gives no solid match, e.g. a same-name remake.
        const searchBoth = async (target) => {
          if (kind !== 'tv' || !opts.year) {
            const first = await searchStrict(target, true);
            if (first && !first._yearRelaxed) return first;
            return (opts.year ? await searchStrict(target, false) : null) || first;
          }
          const unfiltered = await searchStrict(target, false);
          if (unfiltered && !unfiltered._yearRelaxed) return unfiltered;
          // "Season 3" in the provider title proves the year
          // is a season year: a first-air-year filtered search
          // cannot match this series, only waste a round trip.
          if (/\bseason\s*\d+|\bs\d{1,2}(?:e\d{1,3})?\b/i.test(String(nameHint || ''))) {
            return unfiltered;
          }
          const filtered = await searchStrict(target, true);
          const solid = [filtered, unfiltered].filter((h) => h && !h._yearRelaxed);
          return solid.find((h) => h._matchYearExact) || solid[0] ||
            filtered || unfiltered || null;
        };
        let hit = await searchBoth(clean);
        if (!hit || hit._yearRelaxed) {
          const alts = [...new Set([
            clean.split(':')[0].trim(),
            clean.replace(/^the\s+/i, '').trim(),
            clean.split(':')[0].replace(/^the\s+/i, '').trim(),
          ])].filter((a) => a && a !== clean && a.length >= 3);
          // Alt titles in parallel: serial retries made a
          // miss take three search round trips in a row.
          const altHits = await Promise.all(alts.map((alt) => searchBoth(alt)));
          // An alt (subtitle-stripped) hit must still match
          // the full title: "Xyz: Chapter 2" must not take
          // the base film "Xyz" poster just because the
          // sequel search missed.
          const altValid = (h) => {
            if (!h) return false;
            const info = matchInfo(
              [h.title || h.name, h.original_title || h.original_name],
              clean, h.release_date || h.first_air_date, opts.year);
            return !!info && (info.yearOk || h._yearRelaxed);
          };
          const altHit = altHits.find((h) => h && !h._yearRelaxed && altValid(h)) ||
            altHits.find(altValid);
          if (altHit && (!hit || !altHit._yearRelaxed)) hit = altHit;
        }
        if (hit) { tmdbId = hit.id; searchHit = hit; yearRelaxed = !!hit._yearRelaxed; }
      } else {
        const kinds = [kind, kind === 'tv' ? 'movie' : 'tv'];
        const searches = await Promise.all(kinds.map((k) =>
          tmdbFetch(`/search/${k}?query=${encodeURIComponent(clean)}`, net)));
        for (const found of searches) {
          const results = found?.results || [];
          const exact = results.filter((r) =>
            norm(r.title || r.name) === norm(clean) ||
            norm(r.original_title || r.original_name) === norm(clean))
            .sort((a, b) => tieOf(b) - tieOf(a));
          const hit = exact[0] ||
            results.find((r) => norm(r.title || r.name).startsWith(norm(clean)));
          if (hit) { tmdbId = hit.id; searchHit = hit; break; }
        }
      }
    }
    if (!tmdbId) return null;
    // Search hit already carries poster/background/rating:
    // show it at once instead of waiting for the detail
    // round trip (CS3 metadata felt late, KING 2026-12-23).
    if (opts.strict && opts.onPartial && searchHit) {
      const img0 = (path, size) => (path ? `https://image.tmdb.org/t/p/${size}${path}` : '');
      try {
        opts.onPartial({
          id: String(id), type,
          name: searchHit.title || searchHit.name || nameHint || '',
          altName: searchHit.original_title || searchHit.original_name || '',
          poster: img0(searchHit.poster_path, 'w500'),
          background: img0(searchHit.backdrop_path, 'w1280'),
          logo: '',
          description: searchHit.overview || '',
          imdbRating: searchHit.vote_average ? searchHit.vote_average.toFixed(1) : '',
          releaseInfo: String(searchHit.release_date || searchHit.first_air_date || '').slice(0, 4),
          runtime: '', genres: [], cast: [], director: [],
          imdbId: '', _yearRelaxed: yearRelaxed,
          _matchExact: !!searchHit._matchExact,
          _matchYearExact: !!searchHit._matchYearExact,
        });
      } catch (_) {}
    }
    const d = await tmdbFetch(
      `/${kind}/${tmdbId}?append_to_response=images,credits,external_ids${kind === 'tv' ? ',aggregate_credits' : ''}` +
      '&include_image_language=en,hi,ta,te,ml,kn,bn,mr,pa,ur,null', net);
    if (!d) {
      // Detail round trip failed but the search hit is already
      // a validated match: keep its art/rating as an incomplete
      // result instead of throwing the match away. It is not
      // persisted forever, so a later open can complete it.
      if (opts.strict && searchHit) {
        const img0 = (path, size) => (path ? `https://image.tmdb.org/t/p/${size}${path}` : '');
        return {
          id: String(id), type,
          name: searchHit.title || searchHit.name || nameHint || '',
          altName: searchHit.original_title || searchHit.original_name || '',
          poster: img0(searchHit.poster_path, 'w500'),
          background: img0(searchHit.backdrop_path, 'w1280'),
          logo: '', description: searchHit.overview || '',
          imdbRating: searchHit.vote_average ? searchHit.vote_average.toFixed(1) : '',
          releaseInfo: String(searchHit.release_date || searchHit.first_air_date || '').slice(0, 4),
          runtime: '', genres: [], cast: [], director: [], writer: [], country: '',
          imdbId: /^tt\d+$/.test(String(id)) ? String(id) : '',
          _yearRelaxed: yearRelaxed, _incomplete: true,
          _matchExact: !!searchHit._matchExact,
          _matchYearExact: !!searchHit._matchYearExact,
        };
      }
      return null;
    }
    // Validate the detail itself, not just the search row: a
    // wrong-type/wrong-id lookup must never attach.
    if (/^tt\d+$/.test(String(id)) && d.external_ids?.imdb_id &&
        d.external_ids.imdb_id !== String(id)) return null;
    if (opts.strict && nameHint && !opts.authoritativeId) {
      const info = matchInfo(
        [d.title || d.name, d.original_title || d.original_name],
        cleanTitleHint(nameHint), d.release_date || d.first_air_date, opts.year);
      const candYear = Number(String(
        d.release_date || d.first_air_date || '').slice(0, 4)) || 0;
      if (!info || (opts.year && !info.yearOk && !yearRelaxed &&
          !(type === 'series' && info.exact && candYear &&
            candYear < Number(opts.year) &&
            candYear >= Number(opts.year) - 12))) return null;
    }
    const img = (p, size) => (p ? `https://image.tmdb.org/t/p/${size}${p}` : '');
    // Best-voted art wins, not whichever the API lists first:
    // en logo first, then hi, then language-neutral.
    const bestArt = (list, langs) => {
      const pool = (list || []).filter((x) => x?.file_path);
      for (const lang of langs) {
        const inLang = pool.filter((x) => (x.iso_639_1 || null) === lang);
        if (inLang.length) return inLang.sort((a, b) =>
          (b.vote_average || 0) - (a.vote_average || 0) ||
          (b.width || 0) - (a.width || 0))[0];
      }
      return pool.slice().sort((a, b) =>
        (b.vote_average || 0) - (a.vote_average || 0) ||
        (b.width || 0) - (a.width || 0))[0] || null;
    };
    const logo = bestArt(d.images?.logos, ['en', 'hi', null, 'ta', 'te', 'ml', 'kn', 'bn', 'mr', 'pa', 'ur']);
    const posterArt = bestArt(d.images?.posters, ['en', null, 'hi']);
    const backdropArt = bestArt(d.images?.backdrops, [null, 'en']);
    const year = String(d.release_date || d.first_air_date || '').slice(0, 4);
    const overview = d.overview || '';
    const endYear = String(d.last_air_date || '').slice(0, 4);
    const releaseInfo = kind === 'tv' && year && endYear && endYear !== year &&
      ['Ended', 'Canceled'].includes(d.status) ? `${year}-${endYear}` : year;
    const aggCast = (d.aggregate_credits?.cast || []).slice().sort((a, b) =>
      (a.order ?? 999) - (b.order ?? 999) ||
      (b.total_episode_count || 0) - (a.total_episode_count || 0));
    const castList = (kind === 'tv' && aggCast.length ? aggCast : (d.credits?.cast || []))
      .slice(0, 15).map((c) => c.name).filter(Boolean);
    const out = {
      id: String(id),
      type,
      name: d.title || d.name || nameHint || '',
      altName: d.original_title || d.original_name || '',
      poster: img(posterArt?.file_path || d.poster_path, 'w500'),
      background: img(backdropArt?.file_path || d.backdrop_path, 'w1280'),
      logo: logo ? img(logo.file_path, logo.file_path.endsWith('.svg') ? 'original' : 'w500') : '',
      description: overview,
      imdbRating: d.vote_average ? d.vote_average.toFixed(1) : '',
      releaseInfo,
      runtime: d.runtime ? `${d.runtime} min`
        : (d.episode_run_time?.length
          ? `${Math.round(d.episode_run_time.reduce((a, b) => a + b, 0) / d.episode_run_time.length)} min`
          : (d.last_episode_to_air?.runtime ? `${d.last_episode_to_air.runtime} min` : '')),
      genres: (d.genres || []).map((g) => g.name),
      cast: castList,
      director: [...new Set([
        ...(d.credits?.crew || []).filter((c) => c.job === 'Director').map((c) => c.name),
        ...(d.created_by || []).map((c) => c.name),
      ])],
      writer: [...new Set((d.credits?.crew || [])
        .filter((c) => ['Writer', 'Screenplay', 'Story', 'Novel'].includes(c.job))
        .map((c) => c.name))],
      country: (d.origin_country || []).join(', ') ||
        (d.production_countries || []).map((c) => c.name).join(', '),
      // Trailers only: episodes come from IMDb/addons, TMDB
      // trailer list must not block the episode list.
      imdbId: d.external_ids?.imdb_id || (/^tt\d+$/.test(String(id)) ? String(id) : ''),
      _yearRelaxed: yearRelaxed,
      _matchExact: searchHit ? !!searchHit._matchExact : !!opts.authoritativeId,
      _matchYearExact: searchHit ? !!searchHit._matchYearExact : false,
      _tmdbId: tmdbId,
      _seasons: kind === 'tv' ? (d.seasons || [])
        .filter((x) => x && x.episode_count > 0 && x.season_number != null)
        .map((x) => x.season_number) : [],
    };
    if (!overview) {
      // English overview is often empty for Indian titles
      // while the Hindi one exists: one extra fetch only on
      // that miss. Logo/cast/rating are already in hand, so
      // paint them now; that fetch must not hold them back.
      if (opts.onPartial) { try { opts.onPartial({ ...out }); } catch (_) {} }
      const hi = await tmdbFetch(`/${kind}/${tmdbId}`, net, 'hi-IN');
      out.description = hi?.overview || '';
    }
    return out;
  }

  function metaCacheKey(type, id, nameHint, opts = {}) {
    // Strict key carries the cleaned title/year: the detail
    // retry uses a different name/year and must not read the
    // catalog attempt's cached miss.
    return opts.strict
      ? `${type}:${id}:strict7:${cleanTitleHint(nameHint).toLowerCase()}:${opts.year || ''}`
      : `${type}:${id}:v2`;
  }
  // A cached/fetched strict match must still prove itself:
  // right type, title and year (or an authoritative IMDb id).
  // Corrupt or stale entries are evicted instead of painting
  // a wrong title forever.
  function validStrictMeta(m, type, id, nameHint, opts = {}) {
    if (!m || typeof m !== 'object' || !m.name) return false;
    if (m.type && m.type !== type) return false;
    const imdb = m.imdbId || (/^tt\d+$/.test(String(m.id)) ? String(m.id) : '');
    if (opts.authoritativeId && /^tt\d+$/.test(String(id))) {
      return imdb === String(id);
    }
    if (m._yearRelaxed && type !== 'series') return false;
    const clean = cleanTitleHint(nameHint);
    if (!clean) return false;
    const info = matchInfo([m.name, m.altName], clean, m.releaseInfo, opts.year);
    if (!info) return false;
    if (info.yearOk || m._yearRelaxed) return true;
    // Series hint year can be a season year after first air
    // (exact title, candidate starts earlier): that is the
    // same show, not a remake.
    const candYear = Number(String(m.releaseInfo || '').slice(0, 4)) || 0;
    return type === 'series' && info.exact && !!candYear &&
      !!opts.year && candYear < Number(opts.year) &&
      candYear >= Number(opts.year) - 12;
  }
  // Sync cached metadata for the first details paint: no
  // waiting for the native plugin load when a match is
  // already on the phone.
  function cachedMeta(type, id, nameHint, opts = {}) {
    const cacheKey = metaCacheKey(type, id, nameHint, opts);
    const hit = metaCache.get(cacheKey);
    if (hit?.data && (!hit.expiresAt || Date.now() < hit.expiresAt)) {
      if (!opts.strict || validStrictMeta(hit.data, type, id, nameHint, opts)) {
        return hit.data;
      }
      metaCache.delete(cacheKey);
    }
    const saved = loadSavedMeta()[cacheKey] || null;
    if (saved && opts.strict && !validStrictMeta(saved, type, id, nameHint, opts)) {
      const all = loadSavedMeta();
      delete all[cacheKey];
      persistSavedMeta();
      return null;
    }
    return saved;
  }
  // Title logo keep-fetching (KING 2026-12-23): a missing or
  // dead logo must not settle on plain text after one try.
  // Visible consumers (hero/details, i.e. onPartial callers)
  // keep retrying with backoff until a logo actually loads;
  // prefetch without a subscriber never starts a retry loop.
  function probeLogo(url) {
    if (!url || typeof Image === 'undefined') return Promise.resolve(!!url);
    return new Promise((resolve) => {
      const img = new Image();
      const timer = setTimeout(() => resolve(false), 8000);
      img.onload = () => { clearTimeout(timer); resolve(true); };
      img.onerror = () => { clearTimeout(timer); resolve(false); };
      img.src = url;
    });
  }
  function scheduleLogoRetry(cacheKey, addons, type, id, nameHint, opts, subs, deadUrl) {
    if (!subs || !subs.size) return;
    let entry = logoRetry.get(cacheKey);
    if (!entry) {
      // Cap live retry loops: oldest title gives up its slot
      // to the one on screen now.
      while (logoRetry.size >= 24) {
        const oldest = logoRetry.keys().next().value;
        clearTimeout(logoRetry.get(oldest)?.timer);
        logoRetry.delete(oldest);
      }
      entry = { attempt: 0, timer: 0, subs: new Set(), dead: new Set(),
        addons, type, id, nameHint, opts: { ...opts }, gen: metaCacheGen };
      delete entry.opts.onPartial;
      logoRetry.set(cacheKey, entry);
    }
    subs.forEach((fn) => entry.subs.add(fn));
    entry.addons = addons; entry.type = type; entry.id = id;
    entry.nameHint = nameHint;
    entry.opts = { ...opts }; delete entry.opts.onPartial;
    if (deadUrl) entry.dead.add(deadUrl);
    if (entry.timer) return;
    const delays = [4000, 10000, 20000, 40000, 60000];
    const delay = delays[Math.min(entry.attempt, delays.length - 1)];
    entry.timer = setTimeout(async () => {
      entry.timer = 0;
      if (entry.gen !== metaCacheGen || logoRetry.get(cacheKey) !== entry) return;
      entry.attempt++;
      const prev = metaCache.get(cacheKey)?.data ||
        loadSavedMeta()[cacheKey] || null;
      const fanout = (meta) => {
        if (meta) entry.subs.forEach((fn) => { try { fn(meta); } catch (_) {} });
      };
      let meta = null;
      try {
        meta = await fetchMeta(entry.addons, entry.type, entry.id,
          entry.nameHint, {
            ...entry.opts, _force: true, _logoRetryInternal: true,
            _deadLogos: [...entry.dead], onPartial: fanout,
          });
      } catch (_) {}
      if (entry.gen !== metaCacheGen || logoRetry.get(cacheKey) !== entry) return;
      if (meta?.logo && entry.dead.has(meta.logo)) meta = { ...meta, logo: '' };
      // Same sources, different logo: IMDb id alone can still
      // give one from the logo CDN when the picked URL is dead.
      if (meta && !meta.logo) {
        const imdb = meta.imdbId ||
          (/^tt\d+$/.test(String(meta.id)) ? String(meta.id) : '');
        const alt = imdb
          ? `https://images.metahub.space/logo/medium/${imdb}/img` : '';
        if (alt && !entry.dead.has(alt)) meta = { ...meta, logo: alt };
      }
      if (meta?.logo && await probeLogo(meta.logo)) {
        // Persist the working logo so restart paints it at once.
        cacheSet(metaCache, cacheKey,
          { at: Date.now(), data: meta }, 40);
        try {
          const saved = loadSavedMeta();
          saved[cacheKey] = meta;
          persistSavedMeta();
        } catch (_) {}
        fanout(meta);
        logoRetry.delete(cacheKey);
        return;
      }
      if (meta?.logo) entry.dead.add(meta.logo);
      // A failed retry must not erase metadata already known.
      if (prev && !meta?.logo) {
        const kept = meta ? { ...prev, ...meta, logo: prev.logo || '' } : prev;
        cacheSet(metaCache, cacheKey, {
          at: Date.now(), data: kept,
          expiresAt: Date.now() + 30 * 60 * 1000,
        }, 40);
        try {
          const saved = loadSavedMeta();
          saved[cacheKey] = kept;
          persistSavedMeta();
        } catch (_) {}
      }
      scheduleLogoRetry(cacheKey, entry.addons, entry.type, entry.id,
        entry.nameHint, entry.opts, entry.subs);
    }, delay);
  }
  async function fetchMeta(addons, type, id, nameHint, opts = {}) {
    const cacheKey = metaCacheKey(type, id, nameHint, opts);
    // Prefetch + tap share one fetch; without this the tap
    // started a second identical TMDB/Cinemeta race. Partial
    // subscribers fan out: a tap joining a prefetch-started
    // fetch still gets progressive meta paint (it used to be
    // silently dropped, so details logo/cast came late).
    const existing = metaInflight.get(cacheKey);
    if (existing) {
      if (opts.onPartial) {
        existing.subs.add(opts.onPartial);
        // Partials that landed before this caller joined
        // (prefetch/warm started the fetch) replay at once:
        // without this the tap waited for the final merge
        // even though logo/cast were already in.
        if (existing.lastPartial) {
          try { opts.onPartial(existing.lastPartial); } catch (_) {}
        }
      }
      const retry = logoRetry.get(cacheKey);
      if (retry && opts.onPartial) retry.subs.add(opts.onPartial);
      return existing.task;
    }
    const subs = new Set(opts.onPartial ? [opts.onPartial] : []);
    const entry = { task: null, subs, lastPartial: null };
    const wrapped = {
      ...opts,
      onPartial: (meta) => {
        if (meta) entry.lastPartial = meta;
        subs.forEach((fn) => { try { fn(meta); } catch (_) {} });
      },
    };
    const task = fetchMetaOnce(addons, type, id, nameHint, wrapped, cacheKey)
      .finally(() => {
        if (metaInflight.get(cacheKey)?.task === task) metaInflight.delete(cacheKey);
      });
    entry.task = task;
    metaInflight.set(cacheKey, entry);
    if (subs.size && !opts._logoRetryInternal) {
      task.then(async (meta) => {
        if (meta?.logo) {
          if (await probeLogo(meta.logo)) {
            const retry = logoRetry.get(cacheKey);
            if (retry) { clearTimeout(retry.timer); logoRetry.delete(cacheKey); }
            return;
          }
          scheduleLogoRetry(cacheKey, addons, type, id, nameHint,
            opts, subs, meta.logo);
          return;
        }
        scheduleLogoRetry(cacheKey, addons, type, id, nameHint, opts, subs);
      }).catch(() => {
        scheduleLogoRetry(cacheKey, addons, type, id, nameHint, opts, subs);
      });
    }
    return task;
  }
  function isCustomMetaAddon(a) {
    return !!a && a.enabled !== false && !a.isDefault &&
      a.id !== 'com.linvo.cinemeta' &&
      !/cinemeta\.strem\.io/i.test(String(a.baseUrl || a.url || ''));
  }

  function hasCustomMetaAddon(addons) {
    return (addons || []).some((a) => isCustomMetaAddon(a) &&
      (Array.isArray(a.resources)
        ? a.resources.some((r) => r === 'meta' || (r && r.name === 'meta'))
        : false));
  }

  function customMetaAddons(addons, type, id) {
    return (addons || []).filter((a) => isCustomMetaAddon(a) && addonSupports(a, 'meta', type, id));
  }

  async function fetchCustomPoster(addons, type, idOrIds) {
    if (!hasCustomMetaAddon(addons)) return '';
    const ids = [...new Set((Array.isArray(idOrIds) ? idOrIds : [idOrIds])
      .map((x) => String(x || '').trim()).filter(Boolean))];
    if (!ids.length) return '';
    const addonSig = (addons || []).filter(isCustomMetaAddon)
      .map((a) => a.id || a.baseUrl).sort().join(',');
    const ck = `${type}:${ids.join('|')}:${addonSig}`;
    const hit = customPosterCache.get(ck);
    if (hit && (!hit.expiresAt || Date.now() < hit.expiresAt)) return hit.poster;
    if (customPosterInflight.has(ck)) return customPosterInflight.get(ck);
    const task = (async () => {
      const slots = [];
      for (const cid of ids) {
        for (const addon of customMetaAddons(addons, type, cid)) {
          slots.push((async () => {
            const urls = [...new Set([
              buildAddonUrl(addon, `/meta/${encodeURIComponent(type)}/${cid}.json`),
              buildAddonUrl(addon, `/meta/${encodeURIComponent(type)}/${encodeURIComponent(cid)}.json`),
            ])];
            for (const u of urls) {
              try {
                const data = await fetchJson(u, 6000);
                const poster = resolveAddonAssetUrl(data?.meta?.poster, addon.baseUrl);
                if (poster && /^https?:\/\//i.test(poster)) return poster;
              } catch (_) {}
            }
            return '';
          })());
        }
      }
      if (!slots.length) return '';
      // Wait for all custom meta attempts so addon list order
      // is respected instead of letting the fastest plain poster win.
      const results = await Promise.allSettled(slots);
      let poster = '';
      for (const res of results) {
        if (res.status === 'fulfilled' && res.value) {
          poster = res.value;
          break;
        }
      }
      cacheSet(customPosterCache, ck, {
        at: Date.now(),
        poster,
        expiresAt: poster ? (Date.now() + 6 * 60 * 60 * 1000) : (Date.now() + 10 * 60 * 1000),
      }, 150);
      return poster;
    })().finally(() => {
      if (customPosterInflight.get(ck) === task) customPosterInflight.delete(ck);
    });
    customPosterInflight.set(ck, task);
    return task;
  }

  async function fetchMetaOnce(addons, type, id, nameHint, opts, cacheKey) {
    const gen = metaCacheGen;
    const useCustomPoster = hasCustomMetaAddon(addons);
    const earlyCustomPosterP = (useCustomPoster && !opts.strict)
      ? fetchCustomPoster(addons, type, [id]).catch(() => '')
      : null;
    const withCustomPoster = async (out) => {
      if (!out || !useCustomPoster) return out;
      const imdb = out.imdbId || (/^tt\d+$/.test(String(out.id || '')) ? String(out.id) : '');
      const tmdbId = /^tmdb:\d+$/i.test(String(id || ''))
        ? String(id)
        : (out._tmdbId ? `tmdb:${out._tmdbId}` : '');
      let cp = earlyCustomPosterP ? await earlyCustomPosterP : '';
      if (!cp) {
        const ids = [imdb, tmdbId, String(id || '')].filter(Boolean);
        if (ids.length) cp = await fetchCustomPoster(addons, type, ids).catch(() => '');
      }
      return cp ? { ...out, poster: cp } : out;
    };
    const hit = opts._force ? null : metaCache.get(cacheKey);
    // Complete positive hit: forever. Incomplete/transient
    // results carry an expiry so a later open can finish them
    // instead of being stuck with half metadata forever.
    if (hit && (!hit.expiresAt || Date.now() < hit.expiresAt)) {
      if (!hit.data || !opts.strict ||
          validStrictMeta(hit.data, type, id, nameHint, opts)) {
        return hit.data ? await withCustomPoster(hit.data) : hit.data;
      }
      metaCache.delete(cacheKey);
    }
    // Once fetched, never background-refetch (KING 2026-12-22):
    // persistent cache survives app restart.
    try {
      const saved = loadSavedMeta();
      if (!opts._force && saved[cacheKey]) {
        if (!opts.strict || validStrictMeta(saved[cacheKey], type, id, nameHint, opts)) {
          cacheSet(metaCache, cacheKey, { at: Date.now(), data: saved[cacheKey] }, 40);
          return await withCustomPoster(saved[cacheKey]);
        }
        delete saved[cacheKey];
        persistSavedMeta();
      }
    } catch (_) {}

    const tmdbNet = {};
    const imdbNet = {};
    const stripInternal = (out) => {
      const cleanOut = { ...out };
      delete cleanOut._incomplete;
      delete cleanOut._matchExact;
      delete cleanOut._matchYearExact;
      delete cleanOut._conflict;
      delete cleanOut._tmdbId;
      delete cleanOut._seasons;
      return cleanOut;
    };
    const saveMeta = (out) => {
      const cleanOut = stripInternal(out);
      if (gen !== metaCacheGen) return cleanOut;
      cacheSet(metaCache, cacheKey, { at: Date.now(), data: cleanOut }, 40);
      try {
        const saved = loadSavedMeta();
        saved[cacheKey] = cleanOut;
        const keys = Object.keys(saved);
        while (keys.length > 200) delete saved[keys.shift()];
        persistSavedMeta();
      } catch (_) {}
      return cleanOut;
    };
    const saveIncomplete = (out) => {
      if (gen === metaCacheGen) {
        cacheSet(metaCache, cacheKey, {
          at: Date.now(), data: out, expiresAt: Date.now() + 30 * 60 * 1000,
        }, 40);
      }
      return out;
    };
    const noteImdbFailure = (e) => {
      const status = Number(e?.status) || 0;
      if (!status || status === 408 || status === 429 || status >= 500) {
        imdbNet.failed = true;
      }
    };
    const imdbFetch = async () => {
      if (/^tt\d+$/.test(String(id))) {
        try {
          const d = await fetchJson(
            `https://v3-cinemeta.strem.io/meta/${encodeURIComponent(type)}/${id}.json`,
            6000, { retries: 1 });
          const meta = d?.meta;
          if (meta && String(meta.id) === String(id) &&
              (!meta.type || meta.type === type)) {
            meta._matchExact = true;
            return meta;
          }
        } catch (e) { noteImdbFailure(e); }
        return null;
      }
      if (!nameHint) return null;
      const clean = cleanTitleHint(nameHint);
      const norm = normTitle;
      const types = opts.strict ? [type]
        : (type === 'series' ? ['series', 'movie'] : ['movie', 'series']);
      for (const t of types) {
        let hitM = null;
        try {
          // Subtitle-stripped / no-article alt search on a
          // miss (strict only): Cinemeta indexes the short
          // title, the provider often sends the long one.
          const targets = opts.strict ? [...new Set([
            clean, clean.split(':')[0].trim(),
            clean.replace(/^the\s+/i, '').trim(),
          ])].filter((a) => a && a.length >= 3) : [clean];
          const searchTarget = async (target) => {
            const found = await fetchJson(
              `https://v3-cinemeta.strem.io/catalog/${t}/top/search=${encodeURIComponent(target)}.json`,
              6000, { retries: 1 });
            const metas = (Array.isArray(found?.metas) ? found.metas : [])
              .filter((m) => m && /^tt\d+$/.test(String(m.id)) &&
                (!m.type || m.type === t));
            if (opts.strict) {
              return pickStrictCandidate(
                metas, target, opts.year, (m) => [m.name],
                (m) => m.releaseInfo,
                (m) => Math.min(3, (Number(m.imdbRating) || 0) / 3),
                { allowYearRelaxed: t === 'series' });
            }
            return metas.find((m) => norm(m.name) === norm(clean)) ||
              metas.find((m) => norm(m.name).startsWith(norm(clean))) || null;
          };
          // Alt (subtitle-stripped) hits must still match the
          // full title, same rule as TMDB: no base-film poster
          // for a sequel the search missed.
          const validHit = (h) => {
            if (!h) return false;
            if (!opts.strict) return true;
            const info = matchInfo([h.name], clean, h.releaseInfo, opts.year);
            return !!info && (info.yearOk || h._yearRelaxed);
          };
          if (opts.strict && targets.length > 1) {
            // Variants together, preference order kept: serial
            // misses cost a round trip each on details.
            const hits = await Promise.all(targets.map((target) =>
              searchTarget(target).catch((e) => { noteImdbFailure(e); return null; })));
            hitM = hits.find(validHit) || null;
          } else {
            for (const target of targets) {
              hitM = await searchTarget(target);
              if (hitM && !validHit(hitM)) hitM = null;
              if (hitM) break;
            }
          }
          if (!hitM) continue;
          // Catalog hit already has art/logo/rating: paint it
          // now, full meta (cast/episodes) follows behind.
          if (opts.strict) {
            try {
              gatedPartial({
                ...hitM, imdbId: String(hitM.id),
                _matchExact: !!hitM._matchExact,
                _matchYearExact: !!hitM._matchYearExact,
                _yearRelaxed: !!hitM._yearRelaxed,
              });
            } catch (_) {}
          }
          const d = await fetchJson(
            `https://v3-cinemeta.strem.io/meta/${t}/${hitM.id}.json`,
            6000, { retries: 1 });
          const meta = d?.meta;
          if (meta && String(meta.id) === String(hitM.id) &&
              (!meta.type || meta.type === t)) {
            meta._yearRelaxed = !!hitM._yearRelaxed;
            meta._matchExact = !!hitM._matchExact;
            meta._matchYearExact = !!hitM._matchYearExact;
            return meta;
          }
          // Returned meta is a different title/type: reject it
          // outright instead of attaching it under this name.
          if (meta) return null;
        } catch (e) {
          noteImdbFailure(e);
          // Search hit was validated; only the detail round
          // trip failed. Keep the catalog art/rating as an
          // incomplete result rather than losing the match.
          if (hitM) {
            return {
              ...hitM, imdbId: String(hitM.id), _incomplete: true,
              _matchExact: !!hitM._matchExact,
              _matchYearExact: !!hitM._matchYearExact,
              _yearRelaxed: !!hitM._yearRelaxed,
            };
          }
        }
      }
      return null;
    };
    const addonFetch = async () => {
      // Strict (CS3 id): addon meta won't exist for this id,
      // so no pointless wait.
      if (opts.strict) return null;
      // Skip Cinemeta here: imdbFetch() already queries v3-cinemeta in parallel.
      const eligible = addons.filter((a) => isCustomMetaAddon(a) && addonSupports(a, 'meta', type, id));
      if (!eligible.length) return null;
      const attempts = eligible.map(async (addon) => {
        const urls = [...new Set([
          buildAddonUrl(addon, `/meta/${encodeURIComponent(type)}/${id}.json`),
          buildAddonUrl(addon, `/meta/${encodeURIComponent(type)}/${encodeURIComponent(id)}.json`),
        ])];
        for (const u of urls) {
          try {
            const data = await fetchJson(u, 8000);
            if (data?.meta && data.meta.id) return data.meta;
          } catch (_) {}
        }
        throw new Error('no meta');
      });
      try { return await Promise.any(attempts); } catch (_) { return null; }
    };

    // All three together (KING 2026-12-22): TMDB, IMDb, addons
    // in parallel; priority TMDB > IMDb > addon. On a hit,
    // cache it, no repeated tries.
    // Real reason details loaded slow (KING 2026-12-22):
    // Promise.all waited for the slowest addon. Now first
    // hit wins, TMDB gets an 800ms head-start grace.
    const tagged = (p, k) => p.then((v) => ({ k, v })).catch(() => ({ k, v: null }));
    // Low-confidence partials (subtitle prefix or relaxed
    // year) are held until both sources settle: painting a
    // maybe-wrong title first and flipping it later is worse
    // than waiting for agreement.
    // A strict-validated exact title paints at once: exact
    // title + year within 1 is a valid strict match, so a
    // movie whose year is off by one must not wait for the
    // slowest source either (series catalog year is a season
    // year, same rule). Prefix (subtitle) and year-relaxed
    // matches stay held until both sources settle; a later
    // source conflict still overturns via the merge.
    const highConfidence = (m) => !!m &&
      (!!opts.authoritativeId || (!!m._matchExact && !m._yearRelaxed));
    const gatedPartial = (m) => {
      if (opts.strict && !highConfidence(m)) return;
      if (opts.onPartial) { try { opts.onPartial(m); } catch (_) {} }
    };
    const pTmdb = tagged(tmdbMeta(type, id, nameHint,
      { ...opts, _net: tmdbNet, onPartial: gatedPartial }), 'tmdb');
    // Strict (CS3) defers Cinemeta: TMDB first, Cinemeta
    // backup only on a TMDB miss/fail (KING 2026-12-25).
    // Non-strict (Stremio) keeps the parallel race as-is.
    const pImdb = opts.strict ? null : tagged(imdbFetch(), 'imdb');
    const pAddon = tagged(addonFetch(), 'addon');
    if (opts.strict) {
      // CS3 only (KING 2026-12-25): TMDB first, Cinemeta
      // backup only. A TMDB match stands alone -- no
      // Cinemeta rating/episodes/poster merged over it.
      // Cinemeta runs only when TMDB misses or fails, and
      // then its result stands alone as the backup.
      const okMeta = (m) => validStrictMeta(m, type, id, nameHint, opts);
      const imdbOf = (m) => m?.imdbId ||
        (/^tt\d+$/.test(String(m?.id)) ? String(m.id) : '');
      const pickStrict = (tmdb, imdbMeta) => {
        const m = tmdb || imdbMeta;
        if (!m) return null;
        const dead = new Set(opts._deadLogos || []);
        const imdb = imdbOf(m);
        const logo = [m.logo,
          imdb ? `https://images.metahub.space/logo/medium/${imdb}/img` : '',
        ].find((u) => u && !dead.has(u)) || '';
        return { ...m, imdbId: imdb, logo };
      };
      let tmdb = null; let imdbMeta = null;
      const tmdbRes = await pTmdb;
      tmdb = okMeta(tmdbRes.v) ? tmdbRes.v : null;
      if (!tmdb) {
        const imdbRes = await tagged(imdbFetch(), 'imdb');
        imdbMeta = okMeta(imdbRes.v) ? imdbRes.v : null;
      }
      let out = pickStrict(tmdb, imdbMeta);
      if (out && opts.onPartial) {
        try { opts.onPartial(out); } catch (_) {}
      }
      // Series episodes on a TMDB match come from TMDB
      // seasons (Cinemeta backup carries its own videos).
      // Seasons fetched in parallel, partial paint done.
      if (out && type === 'series' && !out.videos?.length &&
          tmdb?._tmdbId && tmdb._seasons?.length) {
        const seasons = tmdb._seasons.slice(0, 16);
        const videos = [];
        let seasonFailed = false;
        // All seasons together: batches of 4 made an 8-season
        // series wait two serial round trips for episode fill.
        const batch = await Promise.all(seasons.map((n) =>
          tmdbFetch(`/tv/${tmdb._tmdbId}/season/${n}`, tmdbNet)));
        for (const sd of batch) {
          if (!sd?.episodes?.length) { seasonFailed = true; continue; }
          for (const e of sd.episodes) {
            if (e?.episode_number == null) continue;
            videos.push({
              season: sd.season_number ?? e.season_number ?? 1,
              episode: e.episode_number, number: e.episode_number,
              title: e.name || '', name: e.name || '',
              overview: e.overview || '',
              thumbnail: e.still_path
                ? `https://image.tmdb.org/t/p/w300${e.still_path}` : '',
              released: e.air_date || '',
            });
          }
        }
        if (videos.length) {
          out = { ...out, videos: videos.slice(0, 600) };
          if (opts.onPartial) { try { opts.onPartial(out); } catch (_) {} }
        }
        if (seasonFailed) out._incomplete = true; // partial seasons retry, never cached complete
      }
      const sourceFailed = !!(tmdbNet.failed || imdbNet.failed);
      if (!out) {
        // A network blip is not a definitive no-match: retry
        // soon instead of hiding metadata for 10 minutes.
        if (gen === metaCacheGen) {
          cacheSet(metaCache, cacheKey, {
            at: Date.now(), data: null,
            expiresAt: Date.now() + (sourceFailed ? 45 * 1000 : 10 * 60 * 1000),
          }, 40);
        }
        return null;
      }
      const incomplete = out._incomplete || !out.logo ||
        // Backup used after a transient TMDB failure: retry
        // later so TMDB-first can still take over.
        (imdbMeta && tmdbNet.failed) ||
        (sourceFailed && (!imdbOf(out) ||
          (type === 'series' && !out.videos?.length) ||
          (!out.logo && !out.background && !out.poster)));
      const savedStrict = incomplete ? saveIncomplete(out) : saveMeta(out);
      return await withCustomPoster(savedStrict);
    }
    let tmdb = null; let imdbMeta = null; let meta = null;
    // Recheck 2026-12-22: even if first reply is null (addon
    // 404), no waiting on slow ones -- first real hit wins.
    const pending = new Map([['tmdb', pTmdb], ['imdb', pImdb], ['addon', pAddon]]);
    while (pending.size && !tmdb && !imdbMeta && !meta) {
      const r = await Promise.race(pending.values());
      pending.delete(r.k);
      if (r.k === 'tmdb') tmdb = r.v;
      if (r.k === 'imdb') imdbMeta = r.v;
      if (r.k === 'addon') meta = r.v;
    }
    if (!tmdb && (imdbMeta || meta) && pending.has('tmdb')) {
      const grace = await Promise.race([
        pTmdb,
        new Promise((r) => setTimeout(() => r(null), 800)),
      ]);
      if (grace && grace.v) tmdb = grace.v;
    }
    if (tmdb && type === 'series' && !tmdb.videos?.length && !imdbMeta && !meta) {
      const rest = await Promise.all([pImdb, pAddon]);
      imdbMeta = rest[0].v; meta = rest[1].v;
    }
    const finishMeta = async (out) => {
      if (!out) return null;
      const deadLogos = new Set(opts._deadLogos || []);
      if (out.logo && deadLogos.has(out.logo)) out = { ...out, logo: '' };
      if (!out.logo) {
        const imdb = out.imdbId ||
          (/^tt\d+$/.test(String(out.id)) ? String(out.id) : '');
        const alt = imdb
          ? `https://images.metahub.space/logo/medium/${imdb}/img` : '';
        if (alt && !deadLogos.has(alt)) out = { ...out, logo: alt };
      }
      // Logo-less metadata is never cached forever: the logo
      // retry (and the next open) must be able to complete it.
      const saved = out.logo ? saveMeta(out) : saveIncomplete(out);
      return await withCustomPoster(saved);
    };
    if (tmdb) {
      if (type === 'series' && !tmdb.videos?.length) {
        const eps = imdbMeta?.videos?.length ? imdbMeta : meta;
        if (eps?.videos?.length) tmdb.videos = eps.videos;
      }
      return await finishMeta(tmdb);
    }
    if (imdbMeta) return await finishMeta(imdbMeta);
    if (!meta) return null;
    return await finishMeta(meta);
  }

  function sanitizeStream(s) {
    if (!s || typeof s !== 'object') return null;
    const out = Object.assign({}, s);
    if (typeof out.url === 'string') out.url = out.url.trim();
    if (typeof out.externalUrl === 'string') out.externalUrl = out.externalUrl.trim();
    if (typeof out.ytId === 'string') out.ytId = out.ytId.trim();
    if (typeof out.infoHash === 'string') out.infoHash = out.infoHash.trim().toLowerCase();
    // Magnet-only stream (no infoHash field): keep the hash
    // instead of dropping the link whole. Protocol-relative
    // urls get https so they count as direct links.
    if (out.url && /^magnet:/i.test(out.url)) {
      const m = out.url.match(/xt=urn:btih:([0-9a-f]{40}|[a-z2-7]{32})/i);
      if (m && !out.infoHash) out.infoHash = m[1].toLowerCase();
      out.url = '';
    } else if (out.url && out.url.startsWith('//')) {
      out.url = 'https:' + out.url;
    }
    const hasValidUrl = !!(out.url && /^(https?|rtsp|ftp):\/\//i.test(out.url));
    const hasValidExt = !!(out.externalUrl && /^https?:\/\//i.test(out.externalUrl));
    const hasValidYt = !!(out.ytId && /^[A-Za-z0-9_-]{6,}$/.test(out.ytId));
    const hasValidHash = !!(out.infoHash && (/^[0-9a-f]{32,40}$/i.test(out.infoHash) || /^[a-z2-7]{32}$/i.test(out.infoHash)));
    if (!hasValidUrl) out.url = '';
    if (!hasValidExt) out.externalUrl = '';
    if (!hasValidYt) out.ytId = '';
    if (!hasValidHash) out.infoHash = '';
    if (!out.url && !out.externalUrl && !out.ytId && !out.infoHash) return null;
    // Canonical request headers: case-duplicates (Referer +
    // referer) and hop-by-hop headers break strict hosts.
    const req = out.behaviorHints?.proxyHeaders?.request;
    if (req && typeof req === 'object') {
      const clean = {};
      const seenH = new Set();
      for (const [k, v] of Object.entries(req)) {
        const key = String(k).trim();
        const low = key.toLowerCase();
        if (!key || seenH.has(low) || v == null || String(v).trim() === '') continue;
        if (['host', 'range', 'content-length', 'connection', 'transfer-encoding'].includes(low)) continue;
        seenH.add(low);
        clean[key] = String(v).trim();
      }
      out.behaviorHints = Object.assign({}, out.behaviorHints, {
        proxyHeaders: Object.assign({}, out.behaviorHints.proxyHeaders, { request: clean }),
      });
    }
    return out;
  }

  function buildStreamIdCandidates(type, stremioId, fallbackImdbId) {
    const ids = [];
    const primary = String(stremioId || '').trim();
    if (primary) ids.push(primary);
    // Movie with a non-IMDb id (tmdb:123): addons keyed on tt
    // ids still get their chance via the known IMDb id.
    if (type !== 'series' && fallbackImdbId && primary !== fallbackImdbId) {
      ids.push(String(fallbackImdbId).trim());
    }
    // For series episodes: if primary lacks ':' and fallbackImdbId has it (or vice versa), add safe fallback
    if (type === 'series' && fallbackImdbId && primary && primary !== fallbackImdbId) {
      const m = primary.match(/(\d+)[:_xXeE](\d+)$/);
      if (m && !primary.startsWith(fallbackImdbId + ':')) {
        ids.push(`${fallbackImdbId}:${Number(m[1])}:${Number(m[2])}`);
      }
    }
    return [...new Set(ids)];
  }

  function buildStreamUrlCandidates(addon, type, stremioId, fallbackImdbId) {
    const ids = buildStreamIdCandidates(type, stremioId, fallbackImdbId);
    const urls = [];
    // Literal ids first (primary, then IMDb fallback), encoded
    // spellings after: a slow empty primary must not burn the
    // deadline before the fallback id is ever queried.
    for (const sid of ids) urls.push(buildAddonUrl(addon, `/stream/${type}/${sid}.json`));
    for (const sid of ids) {
      if (sid.includes(':')) {
        urls.push(buildAddonUrl(addon, `/stream/${type}/${encodeURIComponent(sid)}.json`));
      }
    }
    return [...new Set(urls)];
  }

  function hasSubtitleAddon(addons) {
    return (addons || []).some((a) => a && a.enabled !== false &&
      (Array.isArray(a.resources)
        ? a.resources.some((r) => r === 'subtitles' || (r && r.name === 'subtitles'))
        : false));
  }

  async function fetchSubtitlesFromAddons(addons, type, idOrIds) {
    if (!hasSubtitleAddon(addons)) return [];
    const ids = [...new Set((Array.isArray(idOrIds) ? idOrIds : [idOrIds])
      .map((x) => String(x || '').trim()).filter(Boolean))];
    if (!ids.length) return [];
    const attempts = [];
    for (const addon of (addons || [])) {
      if (!addon || addon.enabled === false) continue;
      for (const sid of ids) {
        if (!addonSupports(addon, 'subtitles', type, sid)) continue;
        attempts.push((async () => {
          const urls = [...new Set([
            buildAddonUrl(addon, `/subtitles/${encodeURIComponent(type)}/${sid}.json`),
            buildAddonUrl(addon, `/subtitles/${encodeURIComponent(type)}/${encodeURIComponent(sid)}.json`),
          ])];
          for (const u of urls) {
            try {
              const data = await fetchJson(u, 6000, { retries: 0 });
              if (Array.isArray(data?.subtitles) && data.subtitles.length) {
                return data.subtitles
                  .map((x) => ({
                    lang: String(x?.lang || x?.name || addon.name || 'Subtitle'),
                    url: resolveAddonAssetUrl(x?.url, addon.baseUrl),
                  }))
                  .filter((x) => x.url && /^https?:\/\//i.test(x.url));
              }
            } catch (_) {}
          }
          return [];
        })());
      }
    }
    if (!attempts.length) return [];
    const settled = await Promise.allSettled(attempts);
    const out = [];
    const seen = new Set();
    for (const res of settled) {
      if (res.status !== 'fulfilled') continue;
      for (const sub of res.value) {
        if (seen.has(sub.url)) continue;
        seen.add(sub.url);
        out.push(sub);
        if (out.length >= 20) return out;
      }
    }
    return out;
  }

  const streamInflight = new Map();
  const streamFetchGen = new Map();
  function attachStreamSignal(entry, signal) {
    if (!signal) {
      entry.refs++;
      return entry.promise;
    }
    if (signal.aborted) {
      if (entry.refs === 0) {
        entry.ctrl.abort();
        if (streamInflight.get(entry.key) === entry) streamInflight.delete(entry.key);
      }
      return Promise.reject(new DOMException('Aborted', 'AbortError'));
    }
    entry.refs++;
    return new Promise((resolve, reject) => {
      let done = false;
      const onAbort = () => {
        if (done) return;
        done = true;
        entry.refs--;
        if (entry.refs <= 0) {
          entry.ctrl.abort();
          if (streamInflight.get(entry.key) === entry) streamInflight.delete(entry.key);
        }
        reject(new DOMException('Aborted', 'AbortError'));
      };
      signal.addEventListener('abort', onAbort, { once: true });
      entry.promise.then(
        (v) => {
          if (done) return;
          done = true;
          signal.removeEventListener('abort', onAbort);
          resolve(v);
        },
        (e) => {
          if (done) return;
          done = true;
          signal.removeEventListener('abort', onAbort);
          reject(e);
        },
      );
    });
  }
  async function fetchStreamsFromAddon(addon, type, stremioId, opts = {}) {
    const streamsStartedAt = Date.now();
    const force = !!opts.force;
    const signal = opts.signal || null;
    const fallbackImdb = opts.imdbId || '';
    const cacheKey = `${addon.baseUrl}|${type}|${stremioId}|${fallbackImdb}`;
    if (!force) {
      const hit = streamCache.get(cacheKey);
      if (hit) {
        const age = Date.now() - hit.at;
        if (hit.streams.length && age < STREAM_CACHE_TTL_MS) {
          alog('LINKS', 'addon ' + addon.name + ' cached count=' +
            hit.streams.length);
          return { addonName: addon.name, streams: hit.streams, cached: true };
        }
        // Short negative cache: a dead/slow addon must not burn
        // its full timeout on every Play tap.
        if (!hit.streams.length && age < 8000) {
          if (hit.error) throw new Error(hit.error);
          return { addonName: addon.name, streams: [], cached: true };
        }
      }
      // Picker + auto-play / double tap share one fetch; underlying
      // HTTP calls only abort when ALL callers abort.
      if (streamInflight.has(cacheKey)) {
        return attachStreamSignal(streamInflight.get(cacheKey), signal);
      }
    }
    const gen = (streamFetchGen.get(cacheKey) || 0) + 1;
    streamFetchGen.set(cacheKey, gen);
    const writeCache = (streams, error) => {
      // Only the latest fetch writes, and an empty/error result
      // never overwrites links already cached: a slow old task
      // finishing last used to poison the cache (links one tap,
      // cached error the next).
      if (streamFetchGen.get(cacheKey) !== gen) return;
      const prev = streamCache.get(cacheKey);
      if (!streams.length && prev?.streams.length &&
          Date.now() - prev.at < STREAM_CACHE_TTL_MS) return;
      cacheSet(streamCache, cacheKey,
        { at: Date.now(), streams, error }, 30);
    };
    const ctrl = new AbortController();
    const task = (async () => {
      // Poori links, fetching beech me band nahi (KING
      // 2026-12-24): the old fetch stopped at the first id
      // variant that answered, gave a slow scraper addon
      // one 25s shot inside a 35s deadline, broke whole on
      // 429, and negative-cached the timeout so the next
      // tap failed instantly without fetching at all.
      // Now: every id variant is queried in parallel and
      // merged, a timeout/429/5xx/network failure retries
      // once inside a 60s per-addon deadline (the server
      // scrape is usually warm on the second hit), and a
      // transient failure is never negative-cached.
      const DEADLINE_MS = 60000;
      const startedAt = Date.now();
      const ids = buildStreamIdCandidates(type, stremioId, fallbackImdb);
      let lastErr = null;
      let anySuccess = false;
      const fetchSpelling = async (url) => {
        for (let attempt = 0; attempt < 2; attempt++) {
          if (ctrl.signal.aborted) return null;
          const remaining = DEADLINE_MS - (Date.now() - startedAt);
          if (remaining < 1500) break;
          try {
            // dedupe off: a refresh must not join the old
            // in-flight fetch and inherit its burned budget.
            const data = await fetchJson(url, Math.min(30000, remaining),
              { retries: 0, deadlineAt: startedAt + DEADLINE_MS, dedupe: false, signal: ctrl.signal });
            anySuccess = true;
            const rawList = Array.isArray(data?.streams) ? data.streams : [];
            return rawList.map(sanitizeStream).filter(Boolean);
          } catch (e) {
            if (ctrl.signal.aborted) return null;
            const status = Number(e?.status) || 0;
            const transient = e?.name === 'AbortError' || status === 408 ||
              status === 429 || status >= 500 ||
              (!status && e?.message !== 'Response too large');
            lastErr = new Error(`${addon.name}: ${e?.name === 'AbortError' ? 'Timed out' : (e?.message || 'Network error')}`);
            lastErr.transient = transient;
            const left = DEADLINE_MS - (Date.now() - startedAt);
            if (!transient || attempt === 1 || left < 8000) break;
            if (status === 429) await sleep(Math.min(2500, left - 6000));
          }
        }
        return null;
      };
      const fetchId = async (sid) => {
        const spellings = [buildAddonUrl(addon, `/stream/${type}/${sid}.json`)];
        if (sid.includes(':')) {
          spellings.push(buildAddonUrl(addon, `/stream/${type}/${encodeURIComponent(sid)}.json`));
        }
        let best = null;
        for (const url of spellings) {
          if (ctrl.signal.aborted) break;
          const clean = await fetchSpelling(url);
          if (!clean) continue;
          if (clean.some((s) => s.url || s.infoHash || s.ytId)) return clean;
          // Empty or promo-only (externalUrl cards): the
          // other spelling may still hold the real links.
          if (!best || clean.length > best.length) best = clean;
        }
        return best || [];
      };
      const lists = await Promise.all(ids.map(fetchId));
      if (ctrl.signal.aborted) throw new DOMException('Aborted', 'AbortError');
      const merged = [];
      const seen = new Set();
      for (const list of lists) {
        for (const s of list) {
          const k = s.url ? 'u:' + s.url
            : s.infoHash ? 'h:' + s.infoHash + ':' + (s.fileIdx ?? '')
            : s.ytId ? 'y:' + s.ytId : 'e:' + s.externalUrl;
          if (seen.has(k)) continue;
          seen.add(k);
          merged.push(s);
        }
      }
      if (merged.length) {
        writeCache(merged, '');
        alog('LINKS', 'addon ' + addon.name + ' count=' + merged.length +
          ' ms=' + (Date.now() - streamsStartedAt));
        return { addonName: addon.name, streams: merged, cached: false };
      }
      if (anySuccess) {
        alog('LINKS', 'addon ' + addon.name + ' count=0 ms=' +
          (Date.now() - streamsStartedAt));
        // Empty success is not cached: the next tap retries
        // instead of serving a stuck empty box.
        return { addonName: addon.name, streams: [], cached: false };
      }
      const err = lastErr || new Error(`${addon.name}: No streams`);
      alog('LINKS', 'addon ' + addon.name + ' fail ms=' +
        (Date.now() - streamsStartedAt) + ' ' + err.message);
      // Transient failure (timeout/429/5xx/network) is not
      // negative-cached: the next tap fetches again instead
      // of failing instantly with fetching already over.
      if (!err.transient) writeCache([], err.message);
      // A failed refetch serves the still-fresh cached links
      // instead of throwing them away.
      const prev = streamCache.get(cacheKey);
      if (prev?.streams.length && Date.now() - prev.at < STREAM_CACHE_TTL_MS) {
        return { addonName: addon.name, streams: prev.streams, cached: true };
      }
      throw err;
    })();
    const entry = { key: cacheKey, promise: task, ctrl, refs: 0 };
    streamInflight.set(cacheKey, entry);
    task.finally(() => {
      if (streamInflight.get(cacheKey) === entry) streamInflight.delete(cacheKey);
    }).catch(() => {});
    return attachStreamSignal(entry, signal);
  }

  function buildMagnet(s, dn) {
    let uri = 'magnet:?xt=urn:btih:' + s.infoHash;
    if (dn) uri += '&dn=' + encodeURIComponent(dn);
    if (Number.isInteger(s.fileIdx) && s.fileIdx >= 0) {
      uri += '&so=' + encodeURIComponent(s.fileIdx);
    }
    if (Array.isArray(s.sources)) {
      for (const src of s.sources) {
        if (typeof src === 'string' && src.startsWith('tracker:')) {
          uri += '&tr=' + encodeURIComponent(src.slice(8));
        }
      }
    }
    return uri;
  }

  function streamLanguages(txt) {
    const t = String(txt || '');
    const langs = [];
    const tests = [
      [/\b(multi(?:[- .]?audio)?|multi[- .]?lang)\b/i, 'MULTI'],
      [/\b(dual(?:[- .]?audio)?)\b/i, 'DUAL'],
      [/\b(hindi|hin)\b/i, 'HI'],
      [/\b(english|eng)\b/i, 'EN'],
      [/\b(tamil|tam)\b/i, 'TA'],
      [/\b(telugu|tel)\b/i, 'TE'],
      [/\b(malayalam|mal)\b/i, 'ML'],
      [/\b(kannada|kan)\b/i, 'KN'],
      [/\b(bengali|bangla|ben)\b/i, 'BN'],
      [/\b(punjabi|pun)\b/i, 'PA'],
      [/\b(marathi|mar)\b/i, 'MR'],
      [/\b(gujarati|guj)\b/i, 'GU'],
      [/\b(urdu)\b/i, 'UR'],
      [/\b(japanese|jpn|jap)\b/i, 'JA'],
      [/\b(korean|kor)\b/i, 'KO'],
      [/\b(spanish|spa|esp)\b/i, 'ES'],
      [/\b(french|fre|fra)\b/i, 'FR'],
      [/\b(german|ger|deu)\b/i, 'DE'],
      [/\b(chinese|chi|mandarin|cantonese)\b/i, 'ZH'],
    ];
    for (const [re, code] of tests) {
      if (re.test(t) && !langs.includes(code)) langs.push(code);
      if (langs.length >= 3) break;
    }
    return langs;
  }

  function streamFormatBadges(s) {
    const txt = [s.url, s.name, s.title, s.description, s.behaviorHints?.filename].filter(Boolean).join(' ');
    const badges = [];
    for (const code of streamLanguages(txt)) {
      badges.push({ label: code, cls: 'fmt lang' });
    }
    if (/\.m3u8(\?|$)/i.test(s.url || '')) badges.push({ label: 'HLS', cls: 'fmt' });
    else if (/\.mpd(\?|$)/i.test(s.url || '')) badges.push({ label: 'DASH', cls: 'fmt' });
    else if (/\.mp4(\?|$)/i.test(s.url || '') || /\bmp4\b/i.test(txt)) badges.push({ label: 'MP4', cls: 'fmt good' });
    else if (/\.webm(\?|$)/i.test(s.url || '')) badges.push({ label: 'WEBM', cls: 'fmt good' });
    else if (/\.mkv(\?|$)/i.test(s.url || '') || /\bmkv\b/i.test(txt)) badges.push({ label: 'MKV', cls: 'fmt' });
    if (/\b(hevc|h\.?265|x265)\b/i.test(txt)) badges.push({ label: 'HEVC', cls: 'fmt warn' });
    if (/\b(ac-?3|e-?ac-?3|ddp\d*|dts|truehd|atmos)\b|\bdd\+(?=\s|$|\d)/i.test(txt)) badges.push({ label: 'DD/AC3', cls: 'fmt warn' });
    if (/\b(4k|2160p)\b/i.test(txt)) badges.push({ label: '4K', cls: 'fmt good' });
    else if (/\b1080p\b/i.test(txt)) badges.push({ label: '1080p', cls: 'fmt' });
    else if (/\b720p\b/i.test(txt)) badges.push({ label: '720p', cls: 'fmt' });
    return badges;
  }

  const TMDB_GENRES = {
    28: 'Action', 12: 'Adventure', 16: 'Animation', 35: 'Comedy', 80: 'Crime',
    99: 'Documentary', 18: 'Drama', 10751: 'Family', 14: 'Fantasy', 36: 'History',
    27: 'Horror', 10402: 'Music', 9648: 'Mystery', 10749: 'Romance', 878: 'Sci-Fi',
    53: 'Thriller', 10752: 'War', 37: 'Western', 10759: 'Action & Adventure',
    10762: 'Kids', 10764: 'Reality', 10765: 'Sci-Fi & Fantasy', 10768: 'War & Politics',
  };
  const nhCache = new Map();
  async function tmdbNewAndHot(kind = 'coming') {
    const ck = kind === 'watching' ? 'watching' : 'coming';
    const hit = nhCache.get(ck);
    if (hit && Date.now() - hit.at < 30 * 60 * 1000) return hit.items;
    const mapItem = (r, forcedType = '') => {
      if (!r || !r.id) return null;
      const type = forcedType || (r.media_type === 'tv' || (!r.media_type && r.first_air_date) ? 'series' : 'movie');
      const title = r.title || r.name || '';
      if (!title || (!r.backdrop_path && !r.poster_path)) return null;
      const rel = r.release_date || r.first_air_date || '';
      const genres = (Array.isArray(r.genre_ids) ? r.genre_ids : [])
        .map((id) => TMDB_GENRES[id]).filter(Boolean).slice(0, 3);
      return {
        id: `tmdb:${r.id}`,
        type,
        name: title,
        description: r.overview || '',
        poster: r.poster_path ? `https://image.tmdb.org/t/p/w342${r.poster_path}` : '',
        background: r.backdrop_path ? `https://image.tmdb.org/t/p/w780${r.backdrop_path}` : '',
        releaseInfo: rel ? rel.slice(0, 4) : '',
        releaseDate: rel,
        imdbRating: r.vote_average ? Number(r.vote_average).toFixed(1) : '',
        genres,
        _pop: Number(r.popularity) || 0,
      };
    };
    let items = [];
    if (ck === 'watching') {
      const d = await tmdbFetch('/trending/all/day');
      items = (Array.isArray(d?.results) ? d.results : [])
        .filter((x) => x && (x.media_type === 'movie' || x.media_type === 'tv'))
        .map((x) => mapItem(x))
        .filter(Boolean)
        .sort((a, b) => b._pop - a._pop)
        .slice(0, 24);
    } else {
      const [mv, tv] = await Promise.all([
        tmdbFetch('/movie/upcoming?region=IN'),
        tmdbFetch('/tv/on_the_air'),
      ]);
      const seen = new Set();
      const raw = [
        ...(Array.isArray(mv?.results) ? mv.results.map((x) => mapItem(x, 'movie')) : []),
        ...(Array.isArray(tv?.results) ? tv.results.map((x) => mapItem(x, 'series')) : []),
      ].filter(Boolean);
      const today = new Date().toISOString().slice(0, 10);
      items = raw.filter((x) => {
        const k = `${x.type}:${x.id}`;
        if (seen.has(k)) return false;
        seen.add(k);
        return true;
      }).sort((a, b) => {
        const aFut = a.releaseDate >= today ? 0 : 1;
        const bFut = b.releaseDate >= today ? 0 : 1;
        if (aFut !== bFut) return aFut - bFut;
        if (aFut === 0) return a.releaseDate.localeCompare(b.releaseDate);
        return b.releaseDate.localeCompare(a.releaseDate);
      }).slice(0, 24);
    }
    if (items.length) nhCache.set(ck, { at: Date.now(), items });
    return items;
  }

  function clearCaches(clearSavedMeta) {
    metaCacheGen++;
    // Explicit Clear Cache also drops the persistent meta
    // cache: a wrong match used to survive it forever.
    // Refresh/DNS/trim calls pass nothing and keep it.
    if (clearSavedMeta) {
      savedMetaCache = {};
      clearTimeout(savedMetaTimer);
      try { localStorage.removeItem('strembox_meta_cache'); } catch (_) {}
    }
    catalogCacheGen++;
    catalogFetchSeq.clear();
    logoRetry.forEach((entry) => clearTimeout(entry.timer));
    logoRetry.clear();
    catalogCache.clear();
    metaCache.clear();
    metaInflight.clear();
    customPosterCache.clear();
    customPosterInflight.clear();
    streamCache.clear();
    streamInflight.clear();
  }

  return {
    DEFAULT_CINEMETA,
    normalizeAddonUrl,
    addonBaseUrl,
    resourceNames,
    addonSupports,
    isExtraRequired,
    hasSearchExtra,
    hasGenreExtra,
    getGenreOptions,
    sanitizeStream,
    buildStreamUrlCandidates,
    fetchManifest,
    fetchCatalog,
    fetchMeta,
    hasCustomMetaAddon,
    fetchCustomPoster,
    cachedMeta,
    validStrictMeta,
    flushMetaCache,
    yearHint,
    fetchStreamsFromAddon,
    hasSubtitleAddon,
    fetchSubtitlesFromAddons,
    buildMagnet,
    streamFormatBadges,
    clearCaches,
    // Memory pressure (OOM kill, KING 2026-12-23): same
    // shed as clearCaches; everything refills on use.
    trimMemory: clearCaches,
    tmdbTest,
    tmdbMeta,
    tmdbNewAndHot,
  };
})();
