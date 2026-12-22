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
  const streamCache = new Map();
  const inflight = new Map();
  const CACHE_TTL_MS = 10 * 60 * 1000;
  // Lambe session me memory na badhe: har cache ki had, purana pehle bahar.
  function cacheSet(map, key, value, cap) {
    if (map.has(key)) map.delete(key);
    map.set(key, value);
    while (map.size > cap) map.delete(map.keys().next().value);
  }
  const STREAM_CACHE_TTL_MS = 90 * 1000;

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
      const text = await res.text();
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
          if (nonRetry || badJson || attempt >= retries) break;
          await sleep(450 * (attempt + 1));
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
      // Ek manifest me ek hi catalog (type + id) do baar aaye to
      // pehla hi rakho, duplicate row nahi banegi.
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
    // Row ke andar ek hi title (type + id) ek hi baar; addon
    // duplicate bheje to pehla rakho, order waise hi rahega.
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
    if (!k) return { ok: false, msg: 'Key khaali hai' };
    const isV4 = k.length > 60 || k.startsWith('eyJ');
    try {
      const res = await fetch(
        `https://api.themoviedb.org/3/configuration${isV4 ? '' : `?api_key=${encodeURIComponent(k)}`}`,
        { headers: isV4 ? { Authorization: `Bearer ${k}` } : {} });
      if (res.ok) return { ok: true, msg: isV4 ? 'v4 token connect ho gaya' : 'v3 key connect ho gayi' };
      return { ok: false, msg: `TMDB ne mana kiya (${res.status}) — key galat ya adhoori hai` };
    } catch (_) { return { ok: false, msg: 'Net se TMDB tak nahi pahuncha' }; }
  }
  // CS3 title saaf: saal/bracket/language-quality tag hatao,
  // asal title hi bache taaki galat match na ho.
  function cleanTitleHint(nameHint) {
    return String(nameHint || '')
      .replace(/\([^)]*\)/g, ' ').replace(/\[[^\]]*\]/g, ' ')
      .replace(/\b(19|20)\d{2}\b/g, ' ')
      .replace(/\b(hindi|dubbed|dual audio|multi audio|english|web[- ]?dl|webrip|hdrip|bluray|brrip|dvdrip|hdtv|season \d+|s\d{1,2}e\d{1,3}|complete|full movie)\b/gi, ' ')
      .replace(/\s+/g, ' ').trim();
  }
  const normTitle = (x) => String(x || '').toLowerCase().replace(/[^a-z0-9]+/g, ' ').trim();
  function yearOk(candidateYear, wantYear) {
    if (!wantYear) return true;
    const y = Number(String(candidateYear || '').slice(0, 4));
    return y > 0 && Math.abs(y - Number(wantYear)) <= 1;
  }

  async function tmdbMeta(type, id, nameHint, opts = {}) {
    if (!tmdbKey()) return null;
    const kind = type === 'series' ? 'tv' : 'movie';
    let tmdbId = null;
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
      // Strict (CS3): sirf wahi type, exact title, saal check.
      // Loose (addon): purana tareeka, dusra type bhi try.
      const kinds = opts.strict ? [kind] : [kind, kind === 'tv' ? 'movie' : 'tv'];
      const yearQ = opts.year
        ? (kind === 'tv' ? `&first_air_date_year=${opts.year}` : `&year=${opts.year}`) : '';
      const searches = await Promise.all(kinds.map((k) =>
        tmdbFetch(`/search/${k}?query=${encodeURIComponent(clean)}${opts.strict ? yearQ : ''}`).catch(() => null)));
      for (const found of searches) {
        const results = found?.results || [];
        const exact = results.filter((r) =>
          norm(r.title || r.name) === norm(clean) ||
          norm(r.original_title || r.original_name) === norm(clean));
        const hit = opts.strict
          ? (exact.find((r) => yearOk(r.release_date || r.first_air_date, opts.year)) ||
             (opts.year ? null : exact[0]))
          : (exact[0] || results.find((r) => norm(r.title || r.name).startsWith(norm(clean))));
        if (hit) { tmdbId = hit.id; break; }
      }
      // Saal filter se kuch na mile to bina saal filter exact+saal
      // check dobara (TMDB saal kabhi ek aage-peeche hota hai).
      if (!tmdbId && opts.strict && opts.year) {
        const found = await tmdbFetch(`/search/${kind}?query=${encodeURIComponent(clean)}`).catch(() => null);
        const hit = (found?.results || []).find((r) =>
          (norm(r.title || r.name) === norm(clean) ||
           norm(r.original_title || r.original_name) === norm(clean)) &&
          yearOk(r.release_date || r.first_air_date, opts.year));
        if (hit) tmdbId = hit.id;
      }
    }
    if (!tmdbId) return null;
    const d = await tmdbFetch(`/${kind}/${tmdbId}?append_to_response=images,credits,videos,external_ids&include_image_language=en,hi,null`);
    if (!d) return null;
    const img = (p, size) => (p ? `https://image.tmdb.org/t/p/${size}${p}` : '');
    const logos = d.images?.logos || [];
    const logo = logos.find((l) => l.iso_639_1 === 'en') || logos.find((l) => l.iso_639_1 === 'hi') || logos[0];
    const year = String(d.release_date || d.first_air_date || '').slice(0, 4);
    return {
      id: String(id),
      type,
      name: d.title || d.name || nameHint || '',
      poster: img(d.poster_path, 'w500'),
      background: img(d.backdrop_path, 'w1280'),
      logo: logo ? img(logo.file_path, 'w300') : '',
      description: d.overview || '',
      imdbRating: d.vote_average ? d.vote_average.toFixed(1) : '',
      releaseInfo: year,
      runtime: d.runtime ? `${d.runtime} min` : (d.episode_run_time?.[0] ? `${d.episode_run_time[0]} min` : ''),
      genres: (d.genres || []).map((g) => g.name),
      cast: (d.credits?.cast || []).slice(0, 12).map((c) => c.name),
      director: (d.credits?.crew || []).filter((c) => c.job === 'Director').map((c) => c.name),
      // Trailers only: episodes come from IMDb/addons, TMDB
      // trailer list must not block the episode list.
      imdbId: d.external_ids?.imdb_id || (/^tt\d+$/.test(String(id)) ? String(id) : ''),
      trailers: (d.videos?.results || []).filter((v) => v.site === 'YouTube')
        .map((v) => ({ id: v.key, title: v.name, ytId: v.key })),
    };
  }

  async function fetchMeta(addons, type, id, nameHint, opts = {}) {
    const cacheKey = `${type}:${id}${opts.strict ? ':strict' : ''}`;
    const hit = metaCache.get(cacheKey);
    if (hit) return hit.data;
    // Once fetched, never background-refetch (KING 2026-12-22):
    // persistent cache survives app restart.
    try {
      const saved = JSON.parse(localStorage.getItem('strembox_meta_cache') || '{}');
      if (saved[cacheKey]) {
        cacheSet(metaCache, cacheKey, { at: Date.now(), data: saved[cacheKey] }, 60);
        return saved[cacheKey];
      }
    } catch (_) {}

    // Sequential rule (KING 2026-12-22): TMDB mila to baki
    // sab skip; na mile to IMDb, phir addons. Series episodes
    // TMDB par nahi hote, wo IMDb/addon se aayenge.
    const saveMeta = (out) => {
      cacheSet(metaCache, cacheKey, { at: Date.now(), data: out }, 60);
      try {
        const saved = JSON.parse(localStorage.getItem('strembox_meta_cache') || '{}');
        saved[cacheKey] = out;
        const keys = Object.keys(saved);
        while (keys.length > 300) delete saved[keys.shift()];
        localStorage.setItem('strembox_meta_cache', JSON.stringify(saved));
      } catch (_) {}
      return out;
    };
    const imdbFetch = async () => {
      if (/^tt\d+$/.test(String(id))) {
        try {
          const d = await fetchJson(
            `https://v3-cinemeta.strem.io/meta/${encodeURIComponent(type)}/${id}.json`, 10000);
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
            `https://v3-cinemeta.strem.io/catalog/${t}/top/search=${encodeURIComponent(clean)}.json`, 10000);
          const metas = Array.isArray(found?.metas) ? found.metas : [];
          const hitM = opts.strict
            ? metas.find((m) => norm(m.name) === norm(clean) &&
                yearOk(m.releaseInfo, opts.year))
            : (metas.find((m) => norm(m.name) === norm(clean)) ||
               metas.find((m) => norm(m.name).startsWith(norm(clean))));
          if (!hitM || !/^tt\d+$/.test(String(hitM.id))) continue;
          const d = await fetchJson(
            `https://v3-cinemeta.strem.io/meta/${t}/${hitM.id}.json`, 10000);
          if (d?.meta && d.meta.id) return d.meta;
        } catch (_) {}
      }
      return null;
    };
    const addonFetch = async () => {
      // Strict (CS3 id): addon meta is id par milega hi nahi,
      // bekaar wait nahi.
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

    // Teeno ek saath (KING 2026-12-22): TMDB, IMDb, addons
    // parallel; priority TMDB > IMDb > addon. Mil jaye to
    // cache, baar-baar try nahi.
    // Details loading slow ki asal wajah (KING 2026-12-22):
    // Promise.all sabse slow addon ka wait karta tha. Ab jo
    // pehle mile wahi, TMDB ko 800ms ki pehle-waali chhoot.
    const tagged = (p, k) => p.then((v) => ({ k, v })).catch(() => ({ k, v: null }));
    const pTmdb = tagged(tmdbMeta(type, id, nameHint, opts), 'tmdb');
    const pImdb = tagged(imdbFetch(), 'imdb');
    const pAddon = tagged(addonFetch(), 'addon');
    let tmdb = null; let imdbMeta = null; let meta = null;
    // Recheck 2026-12-22: pehla jawab null (addon 404) aaye to
    // bhi slow ka wait nahi -- jo pehle SACH me mile wahi.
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
    if (opts.strict) {
      // Aakhiri jaanch: exact title + saal + type, warna match
      // radd — galat poster/cast kabhi nahi lagega.
      const okMeta = (m) => !!m &&
        normTitle(m.name) === normTitle(cleanTitleHint(nameHint)) &&
        yearOk(m.releaseInfo, opts.year);
      if (!okMeta(tmdb)) tmdb = null;
      if (!okMeta(imdbMeta)) imdbMeta = null;
      meta = null;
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
    const hasValidHash = !!(out.infoHash && /^[0-9a-f]{32,40}$/i.test(out.infoHash));
    if (!hasValidUrl) out.url = '';
    if (!hasValidExt) out.externalUrl = '';
    if (!hasValidYt) out.ytId = '';
    if (!hasValidHash) out.infoHash = '';
    if (!out.url && !out.externalUrl && !out.ytId && !out.infoHash) return null;
    return out;
  }

  function buildStreamIdCandidates(type, stremioId, fallbackImdbId) {
    const ids = [];
    const primary = String(stremioId || '').trim();
    if (primary) ids.push(primary);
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

  async function fetchStreamsFromAddon(addon, type, stremioId, opts = {}) {
    const force = !!opts.force;
    const signal = opts.signal || null;
    const fallbackImdb = opts.imdbId || '';
    const cacheKey = `${addon.baseUrl}|${type}|${stremioId}`;

    if (!force) {
      const hit = streamCache.get(cacheKey);
      if (hit && Date.now() - hit.at < STREAM_CACHE_TTL_MS) {
        return { addonName: addon.name, streams: hit.streams, cached: true };
      }
    }

    const urls = buildStreamUrlCandidates(addon, type, stremioId, fallbackImdb);
    let lastErr = null;
    for (let i = 0; i < urls.length; i++) {
      const url = urls[i];
      if (signal?.aborted) throw new DOMException('Aborted', 'AbortError');
      try {
        const data = await fetchJson(url, 18000, { retries: i === 0 ? 1 : 0, signal });
        const rawList = Array.isArray(data?.streams) ? data.streams : [];
        const clean = rawList.map(sanitizeStream).filter(Boolean);
        if (clean.length || i === urls.length - 1) {
          // Khali result cache nahi: agli play par phir try.
          if (clean.length) cacheSet(streamCache, cacheKey, { at: Date.now(), streams: clean }, 60);
          return { addonName: addon.name, streams: clean, cached: false };
        }
      } catch (e) {
        if (signal?.aborted || e?.name === 'AbortError' && signal?.aborted) throw e;
        const msg = e?.name === 'AbortError' ? 'Timed out' : (e?.message || 'Network error');
        lastErr = new Error(`${addon.name}: ${msg}`);
      }
    }
    throw lastErr || new Error(`${addon.name}: No streams`);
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
    streamCache.clear();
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
    fetchStreamsFromAddon,
    buildMagnet,
    streamFormatBadges,
    clearCaches,
    tmdbTest,
    tmdbMeta,
  };
})();
