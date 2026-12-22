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
  const catalogCache = new Map();
  const metaCache = new Map();
  const metaInflight = new Map();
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
    try { savedMetaCache = JSON.parse(localStorage.getItem('strembox_meta_cache') || '{}') || {}; }
    catch (_) { savedMetaCache = {}; }
    return savedMetaCache;
  }
  function persistSavedMeta() {
    clearTimeout(savedMetaTimer);
    savedMetaTimer = setTimeout(() => {
      try { localStorage.setItem('strembox_meta_cache', JSON.stringify(loadSavedMeta())); } catch (_) {}
    }, 800);
  }

  function normalizeAddonUrl(raw) {
    let u = String(raw || '').trim();
    if (!u) return '';
    if (/^stremio:\/\//i.test(u)) u = 'https://' + u.slice(10);
    if (!/^https?:\/\//i.test(u)) u = 'https://' + u;
    u = u.replace(/[#?].*$/, '').replace(/\/+$/, '');
    if (!u.endsWith('/manifest.json')) u += '/manifest.json';
    return u;
  }

  function addonBaseUrl(manifestUrl) {
    return String(manifestUrl || '').replace(/\/manifest\.json$/i, '').replace(/\/+$/, '');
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
      ok = !Array.isArray(res);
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
      const declared = Number(res.headers.get('content-length') || 0);
      if (declared > 4 * 1024 * 1024) throw new Error('Response too large');
      const text = await res.text();
      if (text.length > 4 * 1024 * 1024) throw new Error('Response too large');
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
      for (let attempt = 0; attempt <= retries; attempt++) {
        if (outerSignal?.aborted) throw new DOMException('Aborted', 'AbortError');
        try {
          return await fetchJsonOnce(url, timeoutMs, outerSignal);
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
          await sleep(350 * (attempt + 1));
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
    const manifestUrl = normalizeAddonUrl(rawUrl);
    if (!manifestUrl) throw new Error('Invalid addon URL');
    const m = await fetchJson(manifestUrl, 15000);
    if (!m || typeof m !== 'object' || !m.id || !m.name) {
      throw new Error('Invalid Stremio manifest');
    }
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
    return `${addon.baseUrl}/catalog/${encodeURIComponent(type)}/${encodeURIComponent(catalogId)}${suffix}.json`;
  }

  async function fetchCatalog(addon, type, catalogId, extraObj = null, useCache = true) {
    const url = buildCatalogUrl(addon, type, catalogId, extraObj);
    if (useCache) {
      const hit = catalogCache.get(url);
      if (hit && Date.now() - hit.at < CACHE_TTL_MS) return hit.data;
    }
    const data = await fetchJson(url, 15000);
    // Each title (type + id) once per row; if the addon
    // sends duplicates keep the first, order stays as-is.
    const seenMeta = new Set();
    const metas = (Array.isArray(data?.metas) ? data.metas : []).filter((m) => {
      if (!m || !m.id || !m.name) return false;
      // Dead title: no poster/background fetched = not shown
      // in the row (KING 2026-12-22).
      if (!m.poster && !m.background) return false;
      const k = `${m.type || type}:${String(m.id).trim()}`;
      if (seenMeta.has(k)) return false;
      seenMeta.add(k);
      return true;
    });
    cacheSet(catalogCache, url, { at: Date.now(), data: metas }, 40);
    return metas;
  }


  // TMDB metadata (KING 2026-12-22): v3 API key AND v4 read
  // token both work; app detects by shape. Key stays on phone.
  function tmdbKey() {
    // Secret-only key, hardened in native (KING 2026-12-22).
    try { return String(window.Native?.getTmdbKey?.() || '').trim(); } catch (_) { return ''; }
  }
  async function tmdbFetch(path) {
    const key = tmdbKey();
    if (!key) return null;
    const isV4 = key.length > 60 || key.startsWith('eyJ');
    const url = `https://api.themoviedb.org/3${path}${path.includes('?') ? '&' : '?'}language=en-US` +
      (isV4 ? '' : `&api_key=${encodeURIComponent(key)}`);
    const ac = new AbortController();
    const timer = setTimeout(() => ac.abort(), 6000);
    try {
      const res = await fetch(url, {
        signal: ac.signal,
        headers: isV4 ? { Authorization: `Bearer ${key}`, accept: 'application/json' }
                      : { accept: 'application/json' },
      });
      if (!res.ok) return null;
      return await res.json();
    } catch (_) { return null; } finally { clearTimeout(timer); }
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
      .replace(/\([^)]*\)/g, ' ').replace(/\[[^\]]*\]/g, ' ')
      .replace(/\b(ddp|eac3|ac3|aac|dd)\s?\d[.\s]\d\b/gi, ' ')
      .replace(/\bh[.\s]?(264|265)\b/gi, ' ')
      .replace(/[._]+/g, ' ')
      .replace(/\b(19|20)\d{2}\b/g, ' ')
      .replace(/\b(hindi|dubbed|dual[- ]audio|multi[- ]audio|english|web[- ]?dl|webrip|hdrip|bluray|blu[- ]ray|brrip|dvdrip|dvdscr|hdtv|camrip|hdcam|hdts|predvd|4k|uhd|2160p|1080p|720p|480p|360p|hdr10|hdr|dolby|atmos|hevc|x264|x265|h264|h265|10bit|aac|ac3|ddp|esubs?|subs?|org|amzn|nf|dsnp|hotstar|zee5|sonyliv|jiocinema|prime video|netflix|remastered|extended|unrated|uncut|proper|repack|internal|limited|director'?s cut|season \d+|season|s\d{1,2}e\d{1,3}|s\d{1,2}|complete pack|complete|full movie)\b/gi, ' ')
      .replace(/\s+/g, ' ').trim();
  }
  // Accents fold (Amelie == Amélie) and non-Latin titles keep
  // their letters instead of normalising to an empty string.
  const normTitle = (x) => String(x || '').toLowerCase()
    .normalize('NFD').replace(/[\u0300-\u036f]/g, '')
    .replace(/&/g, ' and ').replace(/[^\p{L}\p{N}]+/gu, ' ').trim();
  function yearOk(candidateYear, wantYear) {
    if (!wantYear) return true;
    const y = Number(String(candidateYear || '').slice(0, 4));
    return y > 0 && Math.abs(y - Number(wantYear)) <= 1;
  }
  // Strict title match (CS3): exact, or one title is the other
  // plus a subtitle ("Pushpa 2" -> "Pushpa 2: The Rule") — the
  // prefix form only counts with a matching year, so a same-name
  // different-year title never attaches.
  function titleMatch(candidate, cleanHint, candidateYear, wantYear) {
    const a = normTitle(candidate);
    const b = normTitle(cleanHint);
    if (!a || !b) return false;
    if (a === b) return true;
    if (!wantYear || !yearOk(candidateYear, wantYear)) return false;
    const short = a.length < b.length ? a : b;
    const long = a.length < b.length ? b : a;
    return short.length >= 6 && long.startsWith(short + ' ');
  }

  async function tmdbMeta(type, id, nameHint, opts = {}) {
    if (!tmdbKey()) return null;
    const kind = type === 'series' ? 'tv' : 'movie';
    let tmdbId = null;
    let searchHit = null;
    let yearRelaxed = false;
    const m = String(id).match(/^tmdb:(\d+)$/i) || String(id).match(/^(\d+)$/);
    if (m) tmdbId = m[1];
    if (!tmdbId && /^tt\d+$/.test(String(id))) {
      const found = await tmdbFetch(`/find/${id}?external_source=imdb_id`);
      const hit = (kind === 'tv' ? found?.tv_results : found?.movie_results)?.[0] ||
        found?.movie_results?.[0] || found?.tv_results?.[0];
      if (hit) tmdbId = hit.id;
    }
    if (!tmdbId && nameHint) {
      const clean = cleanTitleHint(nameHint);
      const norm = normTitle;
      // Strict (CS3): only that type, exact title, year check.
      // Loose (addon): old way, try the other type too.
      const kinds = opts.strict ? [kind] : [kind, kind === 'tv' ? 'movie' : 'tv'];
      const yearQ = opts.year
        ? (kind === 'tv' ? `&first_air_date_year=${opts.year}` : `&year=${opts.year}`) : '';
      const searches = await Promise.all(kinds.map((k) =>
        tmdbFetch(`/search/${k}?query=${encodeURIComponent(clean)}${opts.strict ? yearQ : ''}`).catch(() => null)));
      const pickStrict = (results, target = clean) => {
        const yr = (r) => r.release_date || r.first_air_date;
        const exact = results.filter((r) =>
          norm(r.title || r.name) === norm(target) ||
          norm(r.original_title || r.original_name) === norm(target));
        const byYear = exact.find((r) => yearOk(yr(r), opts.year));
        if (byYear) return byYear;
        // One exact title only: the hint year is a season or
        // re-release year (series especially), not a different
        // title. Several exact titles still need the year.
        if (exact.length === 1) { yearRelaxed = true; return exact[0]; }
        if (exact.length > 1) return null;
        return results.find((r) =>
          titleMatch(r.title || r.name, target, yr(r), opts.year) ||
          titleMatch(r.original_title || r.original_name, target, yr(r), opts.year)) || null;
      };
      for (const found of searches) {
        const results = found?.results || [];
        const exact = results.filter((r) =>
          norm(r.title || r.name) === norm(clean) ||
          norm(r.original_title || r.original_name) === norm(clean));
        const hit = opts.strict
          ? pickStrict(results)
          : (exact[0] || results.find((r) => norm(r.title || r.name).startsWith(norm(clean))));
        if (hit) { tmdbId = hit.id; searchHit = hit; break; }
      }
      // If year filter finds nothing, retry without it (TMDB
      // year is sometimes off, series hint year is season year).
      if (!tmdbId && opts.strict && opts.year) {
        const found = await tmdbFetch(`/search/${kind}?query=${encodeURIComponent(clean)}`).catch(() => null);
        const hit = pickStrict(found?.results || []);
        if (hit) { tmdbId = hit.id; searchHit = hit; }
      }
      // Subtitle / leading-The variants: "Pushpa 2: The Rule"
      // is filed as "Pushpa 2" by some providers and the other
      // way round; "The Family Man" drops its The. Retry with
      // the short form, same strict year/exact rules.
      if (!tmdbId && opts.strict) {
        const alts = [...new Set([
          clean.split(':')[0].trim(),
          clean.replace(/^the\s+/i, '').trim(),
        ])].filter((a) => a && a !== clean && a.length >= 3);
        for (const alt of alts) {
          const found = await tmdbFetch(
            `/search/${kind}?query=${encodeURIComponent(alt)}${yearQ}`).catch(() => null);
          const hit = pickStrict(found?.results || [], alt);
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
        });
      } catch (_) {}
    }
    const d = await tmdbFetch(`/${kind}/${tmdbId}?append_to_response=images,credits,external_ids&include_image_language=en,hi,null`);
    if (!d) return null;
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
      return pool[0] || null;
    };
    const logo = bestArt(d.images?.logos, ['en', 'hi', null]);
    const posterArt = bestArt(d.images?.posters, ['en', null, 'hi']);
    const backdropArt = bestArt(d.images?.backdrops, [null, 'en']);
    const year = String(d.release_date || d.first_air_date || '').slice(0, 4);
    return {
      id: String(id),
      type,
      name: d.title || d.name || nameHint || '',
      altName: d.original_title || d.original_name || '',
      poster: img(posterArt?.file_path || d.poster_path, 'w780'),
      background: img(backdropArt?.file_path || d.backdrop_path, 'w1280'),
      logo: logo ? img(logo.file_path, 'w500') : '',
      description: d.overview || '',
      imdbRating: d.vote_average ? d.vote_average.toFixed(1) : '',
      releaseInfo: year,
      runtime: d.runtime ? `${d.runtime} min`
        : (d.episode_run_time?.length
          ? `${Math.round(d.episode_run_time.reduce((a, b) => a + b, 0) / d.episode_run_time.length)} min` : ''),
      genres: (d.genres || []).map((g) => g.name),
      cast: (d.credits?.cast || []).slice(0, 15).map((c) => c.name),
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
    };
  }

  function metaCacheKey(type, id, nameHint, opts = {}) {
    // Strict key carries the cleaned title/year: the detail
    // retry uses a different name/year and must not read the
    // catalog attempt's cached miss.
    return opts.strict
      ? `${type}:${id}:strict2:${cleanTitleHint(nameHint).toLowerCase()}:${opts.year || ''}`
      : `${type}:${id}:v2`;
  }
  // Sync cached metadata for the first details paint: no
  // waiting for the native plugin load when a match is
  // already on the phone.
  function cachedMeta(type, id, nameHint, opts = {}) {
    const cacheKey = metaCacheKey(type, id, nameHint, opts);
    const hit = metaCache.get(cacheKey);
    if (hit?.data) return hit.data;
    return loadSavedMeta()[cacheKey] || null;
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
      if (opts.onPartial) existing.subs.add(opts.onPartial);
      return existing.task;
    }
    const subs = new Set(opts.onPartial ? [opts.onPartial] : []);
    const wrapped = {
      ...opts,
      onPartial: (meta) => { subs.forEach((fn) => { try { fn(meta); } catch (_) {} }); },
    };
    const task = fetchMetaOnce(addons, type, id, nameHint, wrapped, cacheKey)
      .finally(() => metaInflight.delete(cacheKey));
    metaInflight.set(cacheKey, { task, subs });
    return task;
  }
  async function fetchMetaOnce(addons, type, id, nameHint, opts, cacheKey) {
    const hit = metaCache.get(cacheKey);
    // Positive hit: forever. Miss: 10 minutes, so a title
    // with no match does not refetch on every open.
    if (hit && (hit.data || Date.now() - hit.at < 10 * 60 * 1000)) return hit.data;
    // Once fetched, never background-refetch (KING 2026-12-22):
    // persistent cache survives app restart.
    try {
      const saved = loadSavedMeta();
      if (saved[cacheKey]) {
        cacheSet(metaCache, cacheKey, { at: Date.now(), data: saved[cacheKey] }, 60);
        return saved[cacheKey];
      }
    } catch (_) {}

    // Sequential rule (KING 2026-12-22): if TMDB hits, skip
    // the rest; else IMDb, then addons. Series episodes
    // aren't on TMDB, they come from IMDb/addon.
    const saveMeta = (out) => {
      cacheSet(metaCache, cacheKey, { at: Date.now(), data: out }, 60);
      try {
        const saved = loadSavedMeta();
        saved[cacheKey] = out;
        const keys = Object.keys(saved);
        while (keys.length > 300) delete saved[keys.shift()];
        persistSavedMeta();
      } catch (_) {}
      return out;
    };
    const imdbFetch = async () => {
      if (/^tt\d+$/.test(String(id))) {
        try {
          const d = await fetchJson(
            `https://v3-cinemeta.strem.io/meta/${encodeURIComponent(type)}/${id}.json`, 6000, { retries: 0 });
          if (d?.meta && d.meta.id) return d.meta;
        } catch (_) {}
        return null;
      }
      if (!nameHint) return null;
      const clean = cleanTitleHint(nameHint);
      const norm = normTitle;
      const types = opts.strict ? [type]
        : (type === 'series' ? ['series', 'movie'] : ['movie', 'series']);
      for (const t of types) {
        try {
          const found = await fetchJson(
            `https://v3-cinemeta.strem.io/catalog/${t}/top/search=${encodeURIComponent(clean)}.json`, 6000, { retries: 0 });
          const metas = Array.isArray(found?.metas) ? found.metas : [];
          let relaxed = false;
          let hitM;
          if (opts.strict) {
            const exact = metas.filter((m) => norm(m.name) === norm(clean));
            hitM = exact.find((m) => yearOk(m.releaseInfo, opts.year));
            if (!hitM && exact.length === 1) { hitM = exact[0]; relaxed = true; }
            if (!hitM && !exact.length) {
              hitM = metas.find((m) => titleMatch(m.name, clean, m.releaseInfo, opts.year));
            }
          } else {
            hitM = metas.find((m) => norm(m.name) === norm(clean)) ||
              metas.find((m) => norm(m.name).startsWith(norm(clean)));
          }
          if (!hitM || !/^tt\d+$/.test(String(hitM.id))) continue;
          // Catalog hit already has art/logo/rating: paint it
          // now, full meta (cast/episodes) follows behind.
          if (opts.strict && opts.onPartial) {
            try { opts.onPartial({ ...hitM, imdbId: String(hitM.id) }); } catch (_) {}
          }
          const d = await fetchJson(
            `https://v3-cinemeta.strem.io/meta/${t}/${hitM.id}.json`, 6000, { retries: 0 });
          if (d?.meta && d.meta.id) {
            if (relaxed) d.meta._yearRelaxed = true;
            return d.meta;
          }
        } catch (_) {}
      }
      return null;
    };
    const addonFetch = async () => {
      // Strict (CS3 id): addon meta won't exist for this id,
      // so no pointless wait.
      if (opts.strict) return null;
      const eligible = addons.filter((a) => addonSupports(a, 'meta', type, id));
      const attempts = eligible.map(async (addon) => {
        const urls = [
          `${addon.baseUrl}/meta/${encodeURIComponent(type)}/${id}.json`,
          `${addon.baseUrl}/meta/${encodeURIComponent(type)}/${encodeURIComponent(id)}.json`,
        ];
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
    const pTmdb = tagged(tmdbMeta(type, id, nameHint, opts), 'tmdb');
    const pImdb = tagged(imdbFetch(), 'imdb');
    const pAddon = tagged(addonFetch(), 'addon');
    if (opts.strict) {
      // CS3 strict match, progressive (KING 2026-12-23 late
      // metadata): Promise.all waited for the slower source,
      // so a fast TMDB reply still painted late behind a slow
      // Cinemeta search+meta chain. Now the first valid source
      // paints at once through onPartial; the other merges in
      // behind it. Merge order stays: TMDB art/cast first,
      // Cinemeta fills logo, IMDb id, real IMDb rating and
      // series episodes. Neither source is thrown away.
      const clean = cleanTitleHint(nameHint);
      const okMeta = (m) => !!m &&
        (titleMatch(m.name, clean, m.releaseInfo, opts.year) ||
         titleMatch(m.altName, clean, m.releaseInfo, opts.year)) &&
        (yearOk(m.releaseInfo, opts.year) || m._yearRelaxed);
      const mergeStrict = (tmdb, imdbMeta) => {
        if (!tmdb && !imdbMeta) return null;
        if (!tmdb) return imdbMeta;
        if (!imdbMeta) return tmdb;
        const out = { ...tmdb };
        out.imdbId = tmdb.imdbId ||
          (/^tt\d+$/.test(String(imdbMeta.id)) ? String(imdbMeta.id) : '');
        out.logo = tmdb.logo || imdbMeta.logo ||
          (out.imdbId ? `https://images.metahub.space/logo/medium/${out.imdbId}/img` : '');
        out.background = tmdb.background || imdbMeta.background || '';
        out.poster = tmdb.poster || imdbMeta.poster || '';
        out.description = tmdb.description || imdbMeta.description || '';
        if (imdbMeta.imdbRating) out.imdbRating = imdbMeta.imdbRating;
        out.runtime = tmdb.runtime || imdbMeta.runtime || '';
        const union = (...lists) => [...new Set(lists.flatMap((l) => l || []).filter(Boolean))];
        out.genres = union(tmdb.genres, imdbMeta.genres, imdbMeta.genre);
        out.cast = (tmdb.cast?.length || 0) >= (imdbMeta.cast?.length || 0)
          ? (tmdb.cast || []) : imdbMeta.cast;
        out.director = union(tmdb.director, imdbMeta.director);
        out.writer = union(tmdb.writer, imdbMeta.writer);
        out.country = tmdb.country || imdbMeta.country || '';
        if ((imdbMeta.description || '').length > (out.description || '').length)
          out.description = imdbMeta.description;
        out.altName = tmdb.altName || imdbMeta.altName || '';
        if (type === 'series' && imdbMeta.videos?.length) out.videos = imdbMeta.videos;
        return out;
      };
      let tmdb = null; let imdbMeta = null;
      let tmdbDone = false; let imdbDone = false;
      const emitPartial = () => {
        if (tmdbDone && imdbDone) return;
        const m = mergeStrict(tmdb, imdbMeta);
        if (m && opts.onPartial) { try { opts.onPartial(m); } catch (_) {} }
      };
      await Promise.all([
        pTmdb.then((r) => { tmdb = okMeta(r.v) ? r.v : null; tmdbDone = true; emitPartial(); }),
        pImdb.then((r) => { imdbMeta = okMeta(r.v) ? r.v : null; imdbDone = true; emitPartial(); }),
      ]);
      const out = mergeStrict(tmdb, imdbMeta);
      if (!out) {
        cacheSet(metaCache, cacheKey, { at: Date.now(), data: null }, 60);
        return null;
      }
      return saveMeta(out);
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
    if (tmdb) {
      if (type === 'series' && !tmdb.videos?.length) {
        const eps = imdbMeta?.videos?.length ? imdbMeta : meta;
        if (eps?.videos?.length) tmdb.videos = eps.videos;
      }
      return saveMeta(tmdb);
    }
    if (imdbMeta) return saveMeta(imdbMeta);
    if (!meta) return null;
    const out = meta;
    return saveMeta(out);
  }

  function sanitizeStream(s) {
    if (!s || typeof s !== 'object') return null;
    const out = Object.assign({}, s);
    if (typeof out.url === 'string') out.url = out.url.trim();
    if (typeof out.externalUrl === 'string') out.externalUrl = out.externalUrl.trim();
    if (typeof out.ytId === 'string') out.ytId = out.ytId.trim();
    if (typeof out.infoHash === 'string') out.infoHash = out.infoHash.trim().toLowerCase();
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
    const base = addonBaseUrl(addon.baseUrl || addon.url);
    const ids = buildStreamIdCandidates(type, stremioId, fallbackImdbId);
    const urls = [];
    for (const sid of ids) {
      // Standard Stremio protocol uses literal ':' (e.g. /stream/series/tt0944947:1:1.json)
      urls.push(`${base}/stream/${type}/${sid}.json`);
      // Fallback for addons/proxies expecting URL-encoded '%3A'
      if (sid.includes(':')) {
        urls.push(`${base}/stream/${type}/${encodeURIComponent(sid)}.json`);
      }
    }
    return [...new Set(urls)];
  }

  const streamInflight = new Map();
  async function fetchStreamsFromAddon(addon, type, stremioId, opts = {}) {
    const force = !!opts.force;
    const signal = opts.signal || null;
    const fallbackImdb = opts.imdbId || '';
    const cacheKey = `${addon.baseUrl}|${type}|${stremioId}|${fallbackImdb}`;
    if (!force) {
      const hit = streamCache.get(cacheKey);
      if (hit) {
        const age = Date.now() - hit.at;
        if (hit.streams.length && age < STREAM_CACHE_TTL_MS) {
          return { addonName: addon.name, streams: hit.streams, cached: true };
        }
        // Short negative cache: a dead/slow addon must not burn
        // its full timeout on every Play tap.
        if (!hit.streams.length && age < 20000) {
          if (hit.error) throw new Error(hit.error);
          return { addonName: addon.name, streams: [], cached: true };
        }
      }
      // Picker + auto-play / double tap share one fetch; one
      // caller aborting does not kill the shared request.
      if (streamInflight.has(cacheKey)) {
        const shared = streamInflight.get(cacheKey);
        if (!signal) return shared;
        return Promise.race([shared, new Promise((_, rej) => {
          if (signal.aborted) rej(new DOMException('Aborted', 'AbortError'));
          else signal.addEventListener('abort', () =>
            rej(new DOMException('Aborted', 'AbortError')), { once: true });
        })]);
      }
    }
    const task = (async () => {
      const urls = buildStreamUrlCandidates(addon, type, stremioId, fallbackImdb);
      let lastErr = null;
      const startedAt = Date.now();
      for (let i = 0; i < urls.length; i++) {
        // Per-addon deadline: one slow addon cannot hold Play
        // hostage through every id variant.
        const remaining = 14000 - (Date.now() - startedAt);
        if (remaining < 1500) break;
        try {
          const data = await fetchJson(urls[i], Math.min(9000, remaining),
            { retries: i === 0 ? 1 : 0 });
          const rawList = Array.isArray(data?.streams) ? data.streams : [];
          const clean = rawList.map(sanitizeStream).filter(Boolean);
          if (clean.length || i === urls.length - 1) {
            cacheSet(streamCache, cacheKey,
              { at: Date.now(), streams: clean, error: '' }, 60);
            return { addonName: addon.name, streams: clean, cached: false };
          }
          // Empty: try the encoded/fallback id variant.
        } catch (e) {
          lastErr = new Error(`${addon.name}: ${e?.name === 'AbortError' ? 'Timed out' : (e?.message || 'Network error')}`);
          // Only a 404 can be fixed by another id spelling;
          // timeout/5xx on the next variant just doubles the wait.
          if (e?.status !== 404) break;
        }
      }
      const err = lastErr || new Error(`${addon.name}: No streams`);
      cacheSet(streamCache, cacheKey,
        { at: Date.now(), streams: [], error: err.message }, 60);
      throw err;
    })();
    if (!force) {
      streamInflight.set(cacheKey, task);
      task.finally(() => streamInflight.delete(cacheKey)).catch(() => {});
    }
    if (!signal) return task;
    return Promise.race([task, new Promise((_, rej) => {
      if (signal.aborted) rej(new DOMException('Aborted', 'AbortError'));
      else signal.addEventListener('abort', () =>
        rej(new DOMException('Aborted', 'AbortError')), { once: true });
    })]);
  }

  function buildMagnet(s, dn) {
    let uri = 'magnet:?xt=urn:btih:' + s.infoHash;
    if (dn) uri += '&dn=' + encodeURIComponent(dn);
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

  function clearCaches() {
    catalogCache.clear();
    metaCache.clear();
    metaInflight.clear();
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
    cachedMeta,
    fetchStreamsFromAddon,
    buildMagnet,
    streamFormatBadges,
    clearCaches,
    tmdbTest,
    tmdbMeta,
  };
})();
