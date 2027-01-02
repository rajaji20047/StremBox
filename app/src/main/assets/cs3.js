'use strict';
/* CS3 (CloudStream) inbuilt: catalog, search, sources, config.
   Providers are not bundled upfront — the user adds them from a repo.
   No button on the homepage; Home long press = plugin list.
   Same rules as addons (KING 2026-12-22): Play direct, no link box,
   long press = link box, 3GB cap + CW last-link exempt/first,
   fastest least-buffering probe, PAGE/WEB out, duplicates
   out, mismatch out, CAM last, dead poster hide, metadata
   race, catalog manager off/on/order/layout, search history
   + pause history, manual source auto-play + false-failed guard
   (player native, from the shared source list). */

const Cs3 = (() => {
  // App Logs (KING 2026-12-25: every app process except
  // the player): repo/plugin/provider/catalog/search/
  // detail/link operation summaries with timing.
  const alog = (tag, message) => {
    try { window.Native?.logApp?.(tag, String(message)); } catch (_) {}
  };
  let seq = 0;
  const pending = new Map();
  const detailCache = new Map();
  let detailCacheGen = 0;
  const detailLoadGen = new Map();
  const prefetchSkip = new Map();
  const PREFETCH_SKIP_MS = 10 * 60 * 1000;
  const prefetchPluginFails = new Map();
  const prefetchPluginSkip = new Map();
  const PREFETCH_PLUGIN_SKIP_MS = 5 * 60 * 1000;
  function markPrefetchSkip(k) {
    if (!k) return;
    if (!prefetchSkip.has(k)) {
      while (prefetchSkip.size >= 100) {
        prefetchSkip.delete(prefetchSkip.keys().next().value);
      }
    }
    prefetchSkip.set(k, Date.now());
  }
  function notePrefetchPluginFail(pluginId) {
    if (!pluginId) return;
    const n = (prefetchPluginFails.get(pluginId) || 0) + 1;
    if (n >= 2) {
      prefetchPluginFails.delete(pluginId);
      prefetchPluginSkip.set(pluginId, Date.now());
    } else {
      prefetchPluginFails.set(pluginId, n);
    }
  }
  // Detail cache survives restart (KING 2026-12-23 CS3 details
  // slow): reopening a title paints episodes/description from
  // disk at once, fresh plugin load refreshes behind. Without
  // this every restart paid the full native load again.
  // v5: v4 entries can carry a metadata match that was
  // never rechecked against the detail's own name/year, so
  // a wrong poster/logo/rating could stick on the page.
  const DETAIL_CACHE_KEY = 'strembox_cs3_detail_cache_v5';
  try {
    localStorage.removeItem('strembox_cs3_detail_cache_v3');
    localStorage.removeItem('strembox_cs3_detail_cache_v4');
  } catch (_) {}
  let detailPersistTimer = 0;
  try {
    const savedDetails = JSON.parse(localStorage.getItem(DETAIL_CACHE_KEY) || '{}');
    const entries = savedDetails && typeof savedDetails === 'object'
      ? Object.entries(savedDetails).slice(-40) : [];
    for (const [k, v] of entries) {
      if (v && v.ok && v.name) {
        if (!Array.isArray(v.episodes)) v.episodes = [];
        if (!Array.isArray(v.recommendations)) v.recommendations = [];
        detailCache.set(k, v);
      }
    }
  } catch (_) {}
  function writeDetailCache() {
    try {
      const out = {};
      for (const [k, v] of [...detailCache.entries()].slice(-40)) {
        const { metaPromise, metaReady, plugin, ...rest } = v;
        out[k] = rest;
      }
      localStorage.setItem(DETAIL_CACHE_KEY, JSON.stringify(out));
    } catch (_) {}
  }
  function persistDetailCache() {
    clearTimeout(detailPersistTimer);
    detailPersistTimer = setTimeout(writeDetailCache, 800);
  }
  // Same launch flush as the meta cache: the debounced
  // write must land before the home WebView is destroyed,
  // or player return reloads the whole CS3 detail.
  function flushDetailCache() {
    clearTimeout(detailPersistTimer);
    if (detailCache.size) writeDetailCache();
  }
  const linksCache = new Map();
  const linksInflight = new Map();
  const linksFetchGen = new Map();
  const searchCache = new Map();
  window.__cs3Result = (id, json) => {
    const p = pending.get(id);
    if (!p) return;
    let v;
    try { v = JSON.parse(json); } catch (_) { v = { ok: false, error: 'Bad reply' }; }
    // Live catalog (KING 2026-12-23): native mainPage streams
    // each section as it lands, marked partial, then sends the
    // final reply on the same id. A partial never resolves the
    // call; callers without a partial listener just ignore it
    // and still get the complete final rows.
    if (v && v.partial) {
      if (p.onPartial) { try { p.onPartial(v); } catch (_) {} }
      return;
    }
    pending.delete(id);
    p.resolve(v);
  };
  function call(req, timeoutMs = 120000, onPartial = null) {
    return new Promise((resolve) => {
      if (!native?.cs3Call) { resolve({ ok: false, error: 'CS3 not available' }); return; }
      const id = 'cs3' + (++seq);
      const timer = setTimeout(() => {
        pending.delete(id);
        if (req?.op === 'links') {
          try { native.cs3Call('cancel-' + id, JSON.stringify({ op: 'cancel', targetId: id })); } catch (_) {}
        }
        resolve({ ok: false, error: 'Timeout' });
      }, timeoutMs);
      pending.set(id, {
        onPartial,
        resolve: (v) => { clearTimeout(timer); resolve(v); },
      });
      native.cs3Call(id, JSON.stringify(req));
    });
  }

  // Same as addon enabled/disabled: a disabled plugin will not
  // appear anywhere in home/search/sources/switch box.
  const normName = (n) => String(n || '').trim().toLowerCase();
  const normId = (id) => normName(String(id || '').replace(/[^A-Za-z0-9._-]/g, '_'));
  const isPluginEnabled = (p) =>
    !!p && p.enabled !== false && p.enabled !== 'false' && p.enabled !== 0 && p.enabled !== null;
  const mergeDisabled = (a, b) => {
    const out = [];
    const seen = new Set();
    for (const raw of [...(Array.isArray(a) ? a : []), ...(Array.isArray(b) ? b : [])]) {
      const k = normName(raw);
      if (!k || seen.has(k)) continue;
      seen.add(k);
      out.push(String(raw).trim());
    }
    return out;
  };
  // Canonicalize repo URLs consistently: cloudstreamrepo://, refs/heads/,
  // trailing slashes, #fragments, and scheme/host case collapse to one entry.
  function canonicalRepoUrl(rawUrl) {
    let url = String(rawUrl || '').trim()
      .replace(/^cloudstreamrepo:\/\//i, 'https://')
      .replace(/#.*$/, '');
    if (url && !/^https?:\/\//i.test(url)) url = 'https://' + url;
    if (!url) return '';
    url = url.replace(
      /^(https:\/\/raw\.githubusercontent\.com\/[^/]+\/[^/]+)\/refs\/heads\//i, '$1/');
    try {
      const u = new URL(url);
      u.hash = '';
      let path = u.pathname.replace(/\/+$/, '');
      if (!path) path = '';
      return u.protocol.toLowerCase() + '//' + u.host.toLowerCase() + path + u.search;
    } catch (_) {
      return url.replace(/\/+$/, '');
    }
  }
  const dedupeRepos = (list) => {
    const byUrl = new Map();
    for (const r of list || []) {
      if (!r || !r.url) continue;
      const cu = canonicalRepoUrl(r.url);
      if (!cu) continue;
      const old = byUrl.get(cu);
      if (!old) byUrl.set(cu, { url: cu, name: String(r.name || cu).trim() || cu });
      else if ((!old.name || old.name === cu) && r.name && r.name !== cu) old.name = String(r.name).trim();
    }
    return [...byUrl.values()];
  };
  const dedupePlugins = (list) => {
    const byKey = new Map();
    for (const p of list || []) {
      if (!p || (!p.id && !p.name)) continue;
      const k = normId(p.id || p.name);
      const repoSet = new Set(
        (Array.isArray(p.repoUrls) && p.repoUrls.length ? p.repoUrls : (p.repoUrl ? [p.repoUrl] : []))
          .map(canonicalRepoUrl).filter(Boolean),
      );
      const old = byKey.get(k);
      if (!old) {
        p.repoUrls = [...repoSet];
        if (p.repoUrl) p.repoUrl = canonicalRepoUrl(p.repoUrl) || p.repoUrls[0] || '';
        else if (p.repoUrls.length) p.repoUrl = p.repoUrls[0];
        p.providers = dedupeProviders(p.providers);
        p.disabledProviders = mergeDisabled(p.disabledProviders, []);
        if (p.enabled !== undefined) p.enabled = isPluginEnabled(p);
        byKey.set(k, p);
      } else {
        // Prefer installed copy and preserve disabled plugin/provider state.
        const keep = (!old.installed && p.installed) ? p : old;
        const drop = keep === old ? p : old;
        const mergedRepos = new Set([...(old.repoUrls || []), ...repoSet]);
        keep.repoUrls = [...mergedRepos];
        keep.repoUrl = keep.repoUrl ? canonicalRepoUrl(keep.repoUrl) : (keep.repoUrls[0] || '');
        if (!keep.providers?.length && drop.providers?.length) keep.providers = dedupeProviders(drop.providers);
        else keep.providers = dedupeProviders(keep.providers);
        keep.disabledProviders = mergeDisabled(old.disabledProviders, p.disabledProviders);
        if (old.installed && p.installed) {
          keep.enabled = isPluginEnabled(old) && isPluginEnabled(p);
        } else if (keep.enabled === undefined && drop.enabled !== undefined) {
          keep.enabled = isPluginEnabled(drop);
        } else if (keep.enabled !== undefined) {
          keep.enabled = isPluginEnabled(keep);
        }
        if (Number(drop.version || 0) > Number(keep.version || 0)) {
          keep.version = drop.version;
          if (drop.url) keep.url = drop.url;
        }
        byKey.set(k, keep);
      }
    }
    return [...byKey.values()];
  };
  // Normalize saved CS3 state once per load / mutation so duplicates from
  // older versions or two repo URL forms never skew counts or switch box.
  let _cs3Normalized = false;
  function normalizeState() {
    if (!S.cs3 || typeof S.cs3 !== 'object') S.cs3 = { repos: [], plugins: [], active: '', activeProvider: '', catalogs: [] };
    if (typeof S.cs3.activeProvider !== 'string') S.cs3.activeProvider = '';
    if (!Array.isArray(S.cs3.repos)) S.cs3.repos = [];
    if (!Array.isArray(S.cs3.plugins)) S.cs3.plugins = [];
    if (!Array.isArray(S.cs3.catalogs)) S.cs3.catalogs = [];
    if (!_cs3Normalized) {
      _cs3Normalized = true;
      const beforeR = S.cs3.repos.length;
      const beforeP = S.cs3.plugins.length;
      S.cs3.repos = dedupeRepos(S.cs3.repos);
      S.cs3.plugins = dedupePlugins(S.cs3.plugins);
      if (S.cs3.active) {
        const match = S.cs3.plugins.find((x) => normId(x.id) === normId(S.cs3.active));
        if (match) S.cs3.active = match.id;
      }
      if (S.cs3.repos.length !== beforeR || S.cs3.plugins.length !== beforeP) {
        try { save(); } catch (_) {}
      }
    }
    return S.cs3;
  }
  function state() { return normalizeState(); }
  // Installed & enabled plugins (used for home/search/sources/switch box).
  const installed = () => {
    const seen = new Set();
    return state().plugins.filter((p) => {
      const k = normId(p.id || p.name);
      if (!p.installed || !isPluginEnabled(p) || seen.has(k)) return false;
      seen.add(k);
      return true;
    });
  };
  // All installed plugins (including disabled) for Settings / Installed counts.
  const allInstalled = () => {
    const seen = new Set();
    return state().plugins.filter((p) => {
      const k = normId(p.id || p.name);
      if (!p.installed || seen.has(k)) return false;
      seen.add(k);
      return true;
    });
  };
  // Per-provider switch (KING 2026-12-23): one plugin can carry
  // two providers (Vega = Rog + Vega); off provider appears
  // nowhere — catalog, search, sources. Name compare is
  // trimmed/case-folded so a saved off name always matches.
  const providerOn = (p, name) =>
    !(p?.disabledProviders || []).some((n) => normName(n) === normName(name));
  // Native can hand back the same provider twice; keep one
  // entry per name, preferring the main-page copy.
  const dedupeProviders = (list) => {
    const byName = new Map();
    for (const x of list || []) {
      if (!x || !x.name) continue;
      const k = normName(x.name);
      const old = byName.get(k);
      if (!old || (x.hasMainPage && !old.hasMainPage)) byName.set(k, x);
    }
    return [...byName.values()];
  };
  const providerEnabled = (pluginId, name) =>
    providerOn(state().plugins.find((x) => x.id === pluginId), name);
  const hasUsableProv = (p) => {
    const all = dedupeProviders(p?.providers);
    if (!all.length) return !providersFresh(p);
    const en = all.filter((x) => providerOn(p, x.name));
    return all.some((x) => x.hasMainPage) ? en.some((x) => x.hasMainPage) : en.length > 0;
  };
  const activePlugin = () => {
    const list = installed();
    const cur = list.find((p) => normId(p.id) === normId(state().active));
    if (cur && hasUsableProv(cur)) return cur;
    return list.find(hasUsableProv) || cur || list[0] || null;
  };
  // Home switch is per provider (KING 2026-12-23): one plugin
  // can carry three providers and each one is its own switch
  // entry; picking one makes the home catalog that provider's
  // alone. '' = never picked, legacy all-providers home.
  const activeProvider = () => state().activeProvider || '';
  // Memory pressure (OOM kill, KING 2026-12-23): drop the
  // big in-memory row/search/link caches; the disk detail
  // cache stays so details still open fast on return.
  function trimMemory() {
    alog('APP', 'cs3 trim memory');
    homeRowsMemory.clear();
    searchCache.clear(); linksCache.clear(); crossLaunch.clear();
  }
  function clearCaches() {
    alog('CS3', 'caches cleared');
    detailCacheGen++;
    // A provider/plugin switch mid-fetch must not let the old
    // fetch be joined by the next home load or write its rows
    // into the cache over the new pick.
    homeRowsGen++;
    homeRowsInflight.clear();
    homeRowsFreshAt.clear();
    providersFreshAt.clear();
    homeRowsMemory.clear();
    detailCache.clear(); linksCache.clear(); detailInflight.clear();
    detailMetaSubs.clear(); detailMetaLast.clear();
    searchCache.clear(); crossLaunch.clear();
    try { localStorage.removeItem(DETAIL_CACHE_KEY); } catch (_) {}
    try { localStorage.removeItem('strembox_cs3_home_fresh'); } catch (_) {}
  }
  // Provider on/off clears only that plugin/provider
  // (KING log 2026-12-26): clearCaches() wiped every
  // cache + the whole disk home cache, so one toggle
  // re-fetched mainPage three times in 20s and every
  // other provider lost its rows too.
  function clearProviderCaches(p, provName) {
    if (!p) return;
    alog('CS3', 'provider caches cleared ' + p.name + '/' + provName);
    homeRowsGen++;
    const prefix = p.id + '|';
    for (const map of [homeRowsInflight, homeRowsFreshAt, homeRowsMemory, homeRowsSeq]) {
      for (const k of [...map.keys()]) {
        if (k.startsWith(prefix)) map.delete(k);
      }
    }
    for (const [k, v] of [...detailCache.entries()]) {
      if (v?.plugin?.id === p.id &&
          normName(v.provider) === normName(provName)) {
        detailCache.delete(k);
      }
    }
    for (const k of [...linksCache.keys()]) {
      if (k.startsWith(p.id + '|' + provName + '|')) linksCache.delete(k);
    }
    try {
      for (const storeKey of [HOME_CACHE_KEY, HOME_FRESH_KEY]) {
        const raw = JSON.parse(localStorage.getItem(storeKey) || 'null');
        if (!raw || typeof raw !== 'object' || Array.isArray(raw)) continue;
        for (const k of Object.keys(raw)) {
          if (k.startsWith(prefix)) delete raw[k];
        }
        localStorage.setItem(storeKey, JSON.stringify(raw));
      }
    } catch (_) {}
  }

  // Repo URL canonicalizer moved above normalizeState().
  async function fetchRepoJson(url, force = false) {
    // One 15s deadline for both attempts: without a timeout a
    // dead repo host held the native fetch for its full 60s,
    // then the retry held it another 60s -- adding a repo
    // looked stuck for up to two minutes. The abort signal
    // cancels the native call too (dns-fetch bridge).
    const deadlineAt = Date.now() + 15000;
    let lastErr = null;
    for (let attempt = 0; attempt < 2; attempt++) {
      const remaining = deadlineAt - Date.now();
      if (attempt > 0 && remaining < 3000) break;
      const ac = new AbortController();
      const timer = setTimeout(() => ac.abort(), Math.max(1, remaining));
      try {
        // Repo JSON rides the HTTP cache (raw hosts send
        // max-age=300): re-adding / re-opening a repo is
        // instant instead of a fresh DNS+TLS+download every
        // time (KING 2026-12-27 repo load slow). Explicit
        // Check updates forces no-store for fresh versions.
        const res = await fetch(url, {
          cache: force ? 'no-store' : 'default', signal: ac.signal,
        });
        if (!res.ok) {
          const err = new Error('HTTP ' + res.status);
          err.status = res.status;
          throw err;
        }
        return await res.json();
      } catch (e) {
        lastErr = e;
        // A definitive client error will not fix itself on
        // retry; a timeout already burned the budget.
        if ((typeof e.status === 'number' && e.status >= 400 && e.status < 500) ||
            e.name === 'AbortError') break;
      } finally { clearTimeout(timer); }
    }
    throw lastErr || new Error('Fetch failed');
  }
  async function fetchRepo(rawUrl, force = false) {
    const url = canonicalRepoUrl(rawUrl);
    if (!url) throw new Error('Empty URL');
    const data = await fetchRepoJson(url, force);
    if (Array.isArray(data)) return { name: url, plugins: data };
    if (Array.isArray(data.plugins)) return { name: data.name || url, plugins: data.plugins };
    if (Array.isArray(data.pluginLists)) {
      // Lists in parallel, not one after another: a repo
      // with several plugin lists paid every list's latency
      // in sequence before the add finished.
      const settled = await Promise.allSettled(data.pluginLists.map(
        (listUrl) => fetchRepoJson(new URL(listUrl, url).href, force)));
      const all = [];
      let lastErr = null;
      for (const s of settled) {
        if (s.status === 'fulfilled') {
          if (Array.isArray(s.value)) all.push(...s.value);
        } else lastErr = s.reason;
      }
      // A failed plugin list must not save an empty repo that
      // looks added but never shows plugins; surface the error
      // so the user can retry (refresh keeps old plugins).
      if (!all.length) throw lastErr || new Error('Repo has no plugins');
      return { name: data.name || url, plugins: all };
    }
    throw new Error('Invalid repo');
  }

  function normalizePlugin(p, repoUrl) {
    const name = p.name || p.internalName || 'Plugin';
    return {
      id: (p.internalName || name).replace(/[^A-Za-z0-9._-]/g, '_'),
      name,
      version: p.version || 0,
      url: p.url || '',
      iconUrl: p.iconUrl || '',
      description: p.description || '',
      language: p.language || '',
      repoUrl,
      repoUrls: [repoUrl],
      installed: false,
      enabled: true,
      providers: [],
      disabledProviders: [],
    };
  }

  async function addRepo(rawUrl, force = false) {
    const startedAt = Date.now();
    const url = canonicalRepoUrl(rawUrl);
    let repo;
    try {
      repo = await fetchRepo(url, force);
    } catch (e) {
      alog('CS3', 'repo fetch fail ' + url + ' ms=' +
        (Date.now() - startedAt) + ' ' + ((e && e.message) || e));
      throw e;
    }
    const st = state();
    st.repos = dedupeRepos(st.repos);
    st.plugins = dedupePlugins(st.plugins);
    // The same repo will not be added again (canonical URL match).
    const existingRepo = st.repos.find((r) => canonicalRepoUrl(r.url) === url);
    if (!existingRepo) st.repos.push({ url, name: repo.name });
    else if ((!existingRepo.name || existingRepo.name === url) && repo.name && repo.name !== url) {
      existingRepo.name = repo.name;
    }
    const seenIds = new Set();
    for (const raw of repo.plugins) {
      const p = normalizePlugin(raw, url);
      const pk = normId(p.id);
      if (seenIds.has(pk)) continue;
      seenIds.add(pk);
      const old = st.plugins.find((x) => normId(x.id) === pk);
      if (old) {
        old.version = p.version; old.url = p.url; old.name = p.name;
        old.iconUrl = p.iconUrl; old.description = p.description;
        old.language = p.language;
        const known = (Array.isArray(old.repoUrls) && old.repoUrls.length
          ? old.repoUrls : (old.repoUrl ? [old.repoUrl] : []))
          .map(canonicalRepoUrl).filter(Boolean);
        old.repoUrls = [...new Set([...known, url])];
        old.repoUrl = url;
      } else st.plugins.push(p);
    }
    save();
    alog('CS3', 'repo ' + repo.name + ' plugins=' + seenIds.size +
      ' ms=' + (Date.now() - startedAt));
    return seenIds.size;
  }

  async function refreshRepos() {
    const startedAt = Date.now();
    const repos = [...state().repos];
    // All repos at once: checking updates used to pay every
    // repo's fetch latency in sequence.
    const settled = await Promise.allSettled(
      repos.map((repo) => addRepo(repo.url, true)));
    const ok = settled.filter((x) => x.status === 'fulfilled').length;
    alog('CS3', 'repos refresh done ok=' + ok + '/' +
      repos.length + ' ms=' + (Date.now() - startedAt));
    lastRepoRefreshAt = Date.now();
    return ok;
  }

  // Background repo refresh (KING 2026-12-27): opening
  // the CS3 page revalidates repos behind the already
  // painted saved list, at most every 5 minutes, so
  // versions/counts are fresh without the user waiting
  // on a fetch or tapping Check updates first.
  let lastRepoRefreshAt = 0;
  let repoRefreshInflight = null;
  async function refreshReposIfStale() {
    if (!state().repos.length) return false;
    if (Date.now() - lastRepoRefreshAt < 300000) return false;
    if (!repoRefreshInflight) {
      repoRefreshInflight = refreshRepos()
        .then((ok) => ok > 0)
        .catch(() => false)
        .finally(() => { repoRefreshInflight = null; });
    }
    return repoRefreshInflight;
  }

  const pluginRepos = (p) => [...new Set(
    (Array.isArray(p.repoUrls) && p.repoUrls.length
      ? p.repoUrls : (p.repoUrl ? [p.repoUrl] : []))
      .map(canonicalRepoUrl).filter(Boolean),
  )];

  // Remove a repository (KING 2026-12-23): plugins that live
  // only in this repo go with it — native files, list entry,
  // catalogs, active pick. A plugin also present in another
  // repo stays, pointed at the remaining repo.
  async function removeRepo(rawUrl) {
    const url = canonicalRepoUrl(rawUrl);
    const st = state();
    st.repos = dedupeRepos(st.repos).filter((r) => canonicalRepoUrl(r.url) !== url);
    const remaining = new Set(st.repos.map((r) => canonicalRepoUrl(r.url)));
    const doomed = [];
    for (const p of st.plugins) {
      const mine = pluginRepos(p);
      if (!mine.includes(url)) continue;
      const left = mine.filter((u) => remaining.has(u));
      if (left.length) {
        p.repoUrls = left;
        if (canonicalRepoUrl(p.repoUrl) === url) p.repoUrl = left[0];
      } else doomed.push(p);
    }
    await Promise.allSettled(doomed.filter((p) => p.installed)
      .map((p) => call({ op: 'remove', id: p.id })));
    const gone = new Set(doomed.map((p) => normId(p.id)));
    st.plugins = st.plugins.filter((p) => !gone.has(normId(p.id)));
    st.catalogs = st.catalogs.filter((c) => !gone.has(normId(c.pluginId)));
    if (gone.has(normId(st.active))) {
      st.active = installed()[0]?.id || '';
      st.activeProvider = '';
    }
    try { localStorage.removeItem('strembox_cs3_home_cache'); } catch (_) {}
    clearCaches();
    save();
    alog('CS3', 'repo removed pluginsRemoved=' + doomed.length);
    return doomed.length;
  }

  async function installPlugin(p) {
    const startedAt = Date.now();
    const wasInstalled = !!p.installed;
    alog('CS3', 'install start ' + p.name + ' update=' + wasInstalled);
    const r = await call({ op: 'install', id: p.id, name: p.name, url: p.url }, 150000);
    if (!r.ok) {
      alog('CS3', 'install fail ' + p.name + ' ms=' +
        (Date.now() - startedAt) + ' ' + (r.error || 'Install failed'));
      throw new Error(r.error || 'Install failed');
    }
    p.installed = true;
    if (p.enabled === undefined) p.enabled = true;
    p.providers = dedupeProviders(r.providers);
    if (p.providers.length) providersFreshAt.set(p.id, Date.now());
    p.installedVersion = p.version;
    if (!wasInstalled) {
      // Install must not steal the home pick (KING
      // 2026-12-24): whatever plugin/provider the user
      // selected manually stays selected. The new plugin
      // becomes active only when there is no valid pick
      // yet (first plugin), picking its first main-page
      // provider so the home catalog can load at all.
      const first = p.providers.find((x) => x.hasMainPage &&
        providerOn(p, x.name));
      const hasPick = installed().some((x) =>
        x.id === state().active && x.id !== p.id);
      if (!hasPick && (first || !state().active)) {
        state().active = p.id;
        state().activeProvider = first ? first.name : '';
      }
      p.enabled = true;
    } else if (!state().active) {
      state().active = p.id;
    }
    // Installed/updated plugin = new catalog code: the
    // pick's 5-minute fresh stamp and any in-flight fetch
    // from the old build must not serve the home load that
    // follows, or the change waits for a restart/refresh.
    // Cached rows stay for instant paint behind the fetch.
    homeRowsGen++;
    for (const k of [...homeRowsInflight.keys()]) {
      if (k.startsWith(p.id + '|')) homeRowsInflight.delete(k);
    }
    for (const k of [...homeRowsFreshAt.keys()]) {
      if (k.startsWith(p.id + '|')) homeRowsFreshAt.delete(k);
    }
    save();
    alog('CS3', 'install done ' + p.name + ' providers=' +
      p.providers.length + ' active=' + (state().active === p.id) +
      ' ms=' + (Date.now() - startedAt));
    return p;
  }

  async function removePlugin(p) {
    providersFreshAt.delete(p.id);
    await call({ op: 'remove', id: p.id });
    p.installed = false;
    p.providers = [];
    state().catalogs = state().catalogs.filter((c) => c.pluginId !== p.id);
    try { localStorage.removeItem('strembox_cs3_home_cache'); } catch (_) {}
    clearCaches();
    if (state().active === p.id) { state().active = installed()[0]?.id || ''; state().activeProvider = ''; }
    save();
    alog('CS3', 'plugin removed ' + p.name);
  }

  function artUrl(u, base) {
    const t = String(u || '').trim();
    if (!t) return '';
    if (t.startsWith('//')) return 'https:' + t;
    if (/^(https?:|data:image\/)/i.test(t)) return t;
    try { return new URL(t, base).href; } catch (_) { return ''; }
  }

  function toItem(m) {
    return {
      id: 'cs3:' + m.cs3Plugin + ':' + encodeURIComponent(m.cs3Provider || '') + ':' + encodeURIComponent(m.url),
      type: m.type === 'series' ? 'series' : 'movie',
      name: m.name,
      poster: artUrl(m.poster, m.url),
      background: artUrl(m.poster, m.url),
      genres: Array.isArray(m.genres) ? m.genres : [],
      year: Number(m.year) || 0,
      releaseInfo: m.year ? String(m.year) : '',
      cs3Plugin: m.cs3Plugin,
      cs3Provider: m.cs3Provider,
      cs3Url: m.url,
    };
  }

  // Dead poster hide + duplicates out (addon catalog rule).
  function cleanItems(list, keepNoPoster = false) {
    const seen = new Set();
    const out = [];
    for (const m of list || []) {
      if (!m || !m.name || !m.url) continue;
      if (!artUrl(m.poster, m.url) && !keepNoPoster) continue;
      const item = toItem(m);
      const k = item.type + ':' + item.id;
      if (seen.has(k)) continue;
      seen.add(k);
      out.push(item);
    }
    return out;
  }

  // Provider lists only change on install/update, so a list
  // fetched this session stays fresh for a few minutes. The
  // switch sheet and home fetch used to pay a native providers
  // call for every plugin on every open/switch, even when the
  // saved list was already complete (KING 2026-12-23 switch
  // smoother/faster). First force fetch after boot still goes
  // native, so a stale/partial saved list gets completed once.
  const providersFreshAt = new Map();
  const providersFresh = (p) =>
    Date.now() - (providersFreshAt.get(p.id) || 0) < 5 * 60 * 1000;
  // One native providers call per plugin at a time: switch
  // warm-up, catalog fetch and plugin settings used to queue
  // duplicate calls on the native pool, delaying the catalog
  // fetch queued behind them.
  const providersInflight = new Map();
  async function providersOf(p, force = false, hard = false) {
    if (p.providers?.length && !hard && (!force || providersFresh(p))) return p.providers;
    const hit = providersInflight.get(p.id);
    if (hit) return hit;
    const task = (async () => {
      const r = await call({ op: 'providers', id: p.id, name: p.name });
      if (!r.ok) alog('CS3', 'providers fail ' + p.name + ' ' + (r.error || ''));
      // A failed fetch must not wipe the saved provider list.
      if (r.ok && r.providers?.length) {
        const oldSig = dedupeProviders(p.providers)
          .map((x) => normName(x.name) + ':' + (x.hasMainPage ? '1' : '0')).sort().join('|');
        const fresh = dedupeProviders(r.providers);
        const newSig = fresh
          .map((x) => normName(x.name) + ':' + (x.hasMainPage ? '1' : '0')).sort().join('|');
        p.providers = fresh;
        providersFreshAt.set(p.id, Date.now());
        if (normId(state().active) === normId(p.id) && state().activeProvider) {
          const hasAct = fresh.some((x) => normName(x.name) === normName(state().activeProvider));
          if (!hasAct) {
            const en = fresh.filter((x) => providerOn(p, x.name));
            state().activeProvider = (en.find((x) => x.hasMainPage) || en[0])?.name || '';
          }
        }
        save();
        if (oldSig !== newSig) {
          try { window.__refreshCs3Page?.(); } catch (_) {}
          try { window.__refreshCs3Switch?.(); } catch (_) {}
        }
      }
      return p.providers || [];
    })();
    providersInflight.set(p.id, task);
    try { return await task; } finally {
      if (providersInflight.get(p.id) === task) providersInflight.delete(p.id);
    }
  }
  // Long-press starts on finger-down: warm stale provider
  // lists behind the press so the sheet opens complete.
  function warmSwitch() {
    for (const p of installed()) {
      if (!providersFresh(p)) providersOf(p, true).catch(() => {});
    }
  }

  function registerCatalog(row) {
    const st = state();
    const found = st.catalogs.find((c) => c.key === row.key);
    const desc = {
      key: row.key, title: row.title, provider: row.addonName,
      pluginId: row.cs3Plugin, type: row.type,
    };
    if (found) Object.assign(found, desc);
    else st.catalogs.push(desc);
  }

  // Catalog rows of the active plugin (home). Providers in parallel,
  // one slow provider will not block the other rows (addon rule).
  // Restart fix (KING 2026-12-23): the first plugin load +
  // catalog sections take time, so a long timeout,
  // one retry, and a rows cache — on restart the catalog must not
  // disappear; it shows instantly from cache, fresh data follows behind.
  const HOME_CACHE_KEY = 'strembox_cs3_home_cache';
  // Per-pick rows cache (KING 2026-12-23 switch smoother/
  // faster): one shared slot meant switching provider always
  // waited on the network, and switching back fetched again.
  // Now each plugin/provider pick keeps its own rows (memory
  // first, disk behind), so a switch paints instantly and
  // fresh rows swap in behind. Capped at 4 picks.
  const homeRowsMemory = new Map();
  const homePickKey = () => {
    const p = activePlugin();
    return p ? p.id + '|' + activeProvider() : '';
  };
  function cachedHomeRows() {
    const p = activePlugin();
    if (!p) return [];
    const want = activeProvider();
    const filt = (rows) => (Array.isArray(rows) ? rows : [])
      .filter((r) => r && r.cs3Plugin === p.id && r.items?.length &&
        providerOn(p, r.cs3Provider) && (!want || r.cs3Provider === want));
    const key = homePickKey();
    let rows = filt(homeRowsMemory.get(key));
    if (!rows.length) {
      // Rows fetched under a legacy all-providers pick (or the
      // reverse) still belong to this provider: scan the
      // other picks before giving up.
      for (const v of homeRowsMemory.values()) {
        rows = filt(v);
        if (rows.length) break;
      }
    }
    if (rows.length) return rows;
    try {
      const raw = JSON.parse(localStorage.getItem(HOME_CACHE_KEY) || 'null');
      if (Array.isArray(raw)) rows = filt(raw);
      else if (raw && typeof raw === 'object') {
        rows = filt(raw[key]);
        if (!rows.length) {
          for (const v of Object.values(raw)) {
            rows = filt(v);
            if (rows.length) break;
          }
        }
      }
    } catch (_) { rows = []; }
    if (rows.length) homeRowsMemory.set(key, rows);
    return rows;
  }
  // Disk fresh stamp per pick (KING log 2026-12-26): rows
  // already persisted and painted on restart, but the
  // fresh stamp lived only in memory, so every kill/
  // cold restart still ran the full ~10.6s catalog fetch
  // behind the cached paint. Persist the stamp with the
  // rows; a recent pick serves from disk, refresh forces.
  const HOME_FRESH_KEY = 'strembox_cs3_home_fresh';
  function homeCacheFreshAt(key) {
    try {
      const raw = JSON.parse(localStorage.getItem(HOME_FRESH_KEY) || 'null');
      return (raw && typeof raw === 'object' && Number(raw[key])) || 0;
    } catch (_) { return 0; }
  }
  function writeHomeCache(rows, pluginId) {
    if (!rows?.length || !pluginId) return;
    const trimmed = rows.slice(0, 14);
    const provs = new Set(trimmed.map((r) => r.cs3Provider));
    const key = pluginId + '|' + (provs.size === 1 ? [...provs][0] : '');
    homeRowsMemory.delete(key);
    homeRowsMemory.set(key, trimmed);
    while (homeRowsMemory.size > 4) {
      homeRowsMemory.delete(homeRowsMemory.keys().next().value);
    }
    try {
      const raw = JSON.parse(localStorage.getItem(HOME_CACHE_KEY) || 'null');
      const map = raw && !Array.isArray(raw) && typeof raw === 'object' ? raw : {};
      delete map[key];
      // Disk copy trims items per row: full rows could
      // blow the localStorage quota and the write failed
      // silently, leaving restart with no cache at all.
      map[key] = trimmed.map((r) => ({ ...r, items: (r.items || []).slice(0, 40) }));
      while (Object.keys(map).length > 4) delete map[Object.keys(map)[0]];
      localStorage.setItem(HOME_CACHE_KEY, JSON.stringify(map));
      const freshRaw = JSON.parse(localStorage.getItem(HOME_FRESH_KEY) || 'null');
      const fresh = freshRaw && typeof freshRaw === 'object' ? freshRaw : {};
      fresh[key] = Date.now();
      // Legacy all-providers pick key alias, same rows.
      if (provs.size === 1) fresh[pluginId + '|'] = fresh[key];
      for (const k of Object.keys(fresh)) {
        if (k === pluginId + '|') continue;
        if (!(k in map)) delete fresh[k];
      }
      localStorage.setItem(HOME_FRESH_KEY, JSON.stringify(fresh));
    } catch (e) {
      alog('CATALOG', 'cs3 home cache write fail ' + ((e && e.message) || e));
    }
  }
  // Live catalog rows (KING 2026-12-23): native streams each
  // mainPage section as it lands, so the first rows paint in
  // seconds instead of waiting for the slowest section /
  // provider (one section can hold a 45-90s timeout, the
  // whole fetch up to ~100s, and nothing showed meanwhile).
  // onRows receives the full row set so far, in provider
  // order, every time a chunk lands; the final return is the
  // complete set and stays authoritative.
  async function fetchHomeRowsOnce(p, onRows = null, forceProviders = false) {
    // A picked provider already in the saved list needs no
    // native providers call before its catalog fetch; the
    // list refreshes behind. Legacy all-providers home only
    // trusts the saved list once it was fetched this session,
    // so a partial saved list cannot hide a provider.
    const wantPick = activeProvider();
    const saved = p.providers || [];
    const savedUsable = wantPick
      ? saved.some((x) => x.hasMainPage && x.name === wantPick && providerOn(p, x.name))
      : (providersFresh(p) &&
          saved.some((x) => x.hasMainPage && providerOn(p, x.name)));
    let providers = saved;
    if (forceProviders || !savedUsable) providers = await providersOf(p, true);
    else if (!providersFresh(p)) {
      // Behind the catalog fetch, never ahead of it in the
      // native queue.
      setTimeout(() => providersOf(p, true).catch(() => {}), 0);
    }
    let eligible = providers.filter((x) => x.hasMainPage && providerOn(p, x.name));
    const want = activeProvider();
    if (want) {
      const chosen = eligible.find((x) => x.name === want);
      if (chosen) eligible = [chosen];
      else if (eligible.length) {
        // Chosen provider vanished (turned off / plugin update):
        // stay in single-provider home on the first eligible one
        // instead of silently mixing every provider back in.
        state().activeProvider = eligible[0].name;
        eligible = [eligible[0]];
      }
    }
    const toRows = (prov, rawRows) => {
      const rows = [];
      for (const row of rawRows || []) {
        let items = cleanItems(row.items);
        if (!items.length) items = cleanItems(row.items, true);
        if (!items.length) continue;
        const types = new Set(items.map((m) => m.type));
        const out = {
          key: 'cs3:' + p.id + ':' + prov.name + ':' + row.title,
          title: row.title,
          addonName: prov.name,
          type: types.size > 1 ? 'mixed' : items[0].type,
          cs3: true,
          cs3Plugin: p.id,
          cs3Provider: prov.name,
          cs3RowTitle: row.title,
          cs3Page: 1,
          hasSkip: true,
          items,
        };
        registerCatalog(out);
        rows.push(out);
      }
      return rows;
    };
    // No main-page provider can ever produce rows: null
    // tells the caller not to burn a retry fetch on it.
    if (!eligible.length) return null;
    // Two sections can carry the same title; duplicate row
    // keys on home confused the in-place row sync (one copy
    // kept, one rebuilt every publish). Merge by key.
    const dedupeRows = (rows) => {
      const byKey = new Map();
      for (const row of rows) {
        const old = byKey.get(row.key);
        if (!old) { byKey.set(row.key, row); continue; }
        const seen = new Set(old.items.map((m) => m.id));
        for (const m of row.items) {
          if (!seen.has(m.id)) { seen.add(m.id); old.items.push(m); }
        }
      }
      return [...byKey.values()];
    };
    // Rows per provider, merged by row key: a partial chunk
    // adds its sections, the provider's final reply replaces
    // its set whole (same rows, complete).
    const byProvider = eligible.map(() => new Map());
    const emitLive = () => {
      if (!onRows) return;
      const all = byProvider.flatMap((m) => [...m.values()]);
      if (all.length) { try { onRows(all); } catch (_) {} }
    };
    const perProvider = await Promise.all(eligible
      .map(async (prov, provIdx) => {
        const r = await call(
          { op: 'mainPage', id: p.id, name: p.name, provider: prov.name, page: 1 },
          120000,
          (partial) => {
            const merged = dedupeRows([
              ...byProvider[provIdx].values(),
              ...toRows(prov, partial.rows),
            ]);
            byProvider[provIdx] = new Map(merged.map((row) => [row.key, row]));
            emitLive();
          });
        if (!r.ok) {
          // Sections that already streamed live are real rows:
          // a late failure on the tail must not throw away the
          // catalog the user is already looking at.
          return [...byProvider[provIdx].values()];
        }
        const rows = dedupeRows(toRows(prov, r.rows));
        byProvider[provIdx] = new Map(rows.map((row) => [row.key, row]));
        emitLive();
        return rows;
      }));
    return dedupeRows(perProvider.flat());
  }
  // One in-flight home fetch per pick, shared by every caller:
  // install, refresh tap, logo tap and tab return used to each
  // queue a fresh native mainPage behind the previous one on
  // the 4-thread pool, so impatient taps made the catalog
  // later, not sooner. Joiners replay the rows streamed so
  // far at once, then follow live like the first caller.
  const homeRowsInflight = new Map();
  const homeRowsFreshAt = new Map();
  const homeRowsSeq = new Map();
  let homeRowsGen = 0;
  function homeRows(onRows = null, force = false) {
    const p = activePlugin();
    if (!p) return Promise.resolve([]);
    const key = p.id + '|' + activeProvider();
    const hit = homeRowsInflight.get(key);
    // The refresh button (force) must adapt whatever
    // changed since a fetch started: joining a non-forced
    // in-flight fetch returned its pre-change rows and the
    // change waited for the next refresh/restart. A forced
    // call starts its own fetch; the sequence guard below
    // keeps the older fetch from overwriting its cache.
    if (hit && (!force || hit.force)) {
      if (onRows) {
        hit.listeners.add(onRows);
        if (hit.rows.length) {
          try { onRows(hit.rows); } catch (_) {}
        }
      }
      return hit.promise;
    }
    // Rows fetched moments ago are still the catalog: mode /
    // genre / catalog-manager taps filter client-side, yet
    // each one used to re-scrape the whole native catalog
    // (spin, site load, sometimes an empty reply replacing
    // good rows). Within 5 minutes serve the rows already
    // fetched; the refresh button forces a real fetch.
    if (!force &&
        Date.now() - (homeRowsFreshAt.get(key) || 0) < 5 * 60 * 1000) {
      const cached = cachedHomeRows();
      if (cached.length) return Promise.resolve(cached);
    }
    // Restart within 15 minutes of the last fetch: disk
    // rows are the catalog, no 10s re-scrape behind them.
    // Older than that, cached rows paint and fresh rows
    // stream in behind as before; refresh always forces.
    if (!force) {
      const diskFreshAt = homeCacheFreshAt(key);
      const ageMs = Date.now() - diskFreshAt;
      if (diskFreshAt && ageMs < 15 * 60 * 1000) {
        const cached = cachedHomeRows();
        if (cached.length) {
          homeRowsFreshAt.set(key, diskFreshAt);
          alog('CATALOG', 'cs3 home cache fresh ageMs=' + ageMs +
            ' rows=' + cached.length);
          return Promise.resolve(cached);
        }
      }
    }
    const seq = (homeRowsSeq.get(key) || 0) + 1;
    homeRowsSeq.set(key, seq);
    const isLatest = () => homeRowsSeq.get(key) === seq;
    const entry = { listeners: new Set(onRows ? [onRows] : []), rows: [], promise: null, force };
    const emit = (rows) => {
      entry.rows = rows;
      for (const fn of entry.listeners) {
        try { fn(rows); } catch (_) {}
      }
    };
    const gen = homeRowsGen;
    const markFresh = (rows) => {
      homeRowsFreshAt.set(key, Date.now());
      const provs = new Set(rows.map((r) => r.cs3Provider));
      if (provs.size === 1) {
        homeRowsFreshAt.set(p.id + '|' + [...provs][0], Date.now());
      }
    };
    entry.promise = (async () => {
      const startedAt = Date.now();
      alog('CATALOG', 'cs3 home fetch ' + p.name + '/' +
        (activeProvider() || 'all') + ' force=' + !!force);
      let rows = await fetchHomeRowsOnce(p, emit).catch(() => []);
      // Null = no main-page provider at all; a retry fetch
      // can never produce rows, so skip straight to cache.
      const noEligible = rows === null;
      if (noEligible) rows = [];
      if (!rows.length && cachedHomeRows().length) {
        // Cached rows paint now; the retry runs behind and only
        // refreshes the cache — home must not wait a second full
        // catalog fetch when it already has rows to show.
        // Retry forces a fresh providers fetch without wiping
        // the saved list: clearing it here persisted an empty
        // provider list on a transient failure, and the next
        // catalog load started from nothing again.
        if (!noEligible) {
          providersFreshAt.delete(p.id);
          fetchHomeRowsOnce(p, null, true).then((fresh) => {
            if (fresh?.length && gen === homeRowsGen && isLatest()) {
              writeHomeCache(fresh, p.id);
              markFresh(fresh);
            }
          }).catch(() => {});
        }
        return cachedHomeRows();
      }
      if (!rows.length && !noEligible &&
          Date.now() - startedAt < 15000) {
        // Fast failure (plugin still loading after restart /
        // fresh install): fetch providers fresh and try once
        // more, the plugin will have loaded by then. A slow
        // failure already burned the native deadline; retrying
        // it doubled the wait to minutes with nothing on
        // screen, so a slow empty stays empty until the next
        // refresh instead of fetching again at once.
        providersFreshAt.delete(p.id);
        rows = await fetchHomeRowsOnce(p, emit, true).catch(() => []);
        if (rows === null) rows = [];
      }
      if (rows.length) {
        if (gen === homeRowsGen && isLatest()) {
          writeHomeCache(rows, p.id);
          markFresh(rows);
        }
      } else {
        rows = cachedHomeRows();
      }
      save();
      alog('CATALOG', 'cs3 home done rows=' + rows.length +
        ' ms=' + (Date.now() - startedAt));
      return rows;
    })();
    homeRowsInflight.set(key, entry);
    const done = () => {
      if (homeRowsInflight.get(key) === entry) homeRowsInflight.delete(key);
    };
    entry.promise.then(done, done);
    return entry.promise;
  }

  // Catalog page Load more: the next page of titles for the same row.
  async function homeRowPage(row, page) {
    const p = installed().find((x) => x.id === row.cs3Plugin) || activePlugin();
    if (!p || !providerOn(p, row.cs3Provider)) return [];
    const r = await call(
      { op: 'mainPage', id: p.id, name: p.name, provider: row.cs3Provider, page }, 120000);
    if (!r.ok) return [];
    const match = (r.rows || []).find((x) => x.title === row.cs3RowTitle) || (r.rows || [])[0];
    return match ? cleanItems(match.items) : [];
  }

  // Search: all enabled plugins/providers in parallel (addon rule),
  // dead poster + duplicates out. Matching/ranking happens in runSearch
  // together with addon results under one rule.
  async function searchAll(query, keepNoPoster = false, exclude = null) {
    const searchStartedAt = Date.now();
    // 60s cache + inflight share: cross-link search runs on
    // every Play tap otherwise. Key carries plugin/provider
    // on-off state (and excluded own provider) so a disabled
    // or excluded provider never leaks back in.
    const exclKey = exclude?.pluginId ? `|x:${exclude.pluginId}:${exclude.provider || ''}` : '';
    const sig = installed().map((p) =>
      p.id + ':' + (p.disabledProviders || []).join(',')).join('|');
    const cacheKey = sig + '|' + keepNoPoster + exclKey + '|' + query;
    const hit = searchCache.get(cacheKey);
    if (hit && Date.now() - hit.at < 60000) return hit.items;
    if (hit?.promise) return hit.promise;
    const task = (async () => {
      // providersOf in parallel: serial await meant one slow
      // plugin load delayed every other plugin's search.
      let incomplete = false;
      const perPlugin = await Promise.all(installed().map(async (p) => {
        // A saved provider list searches at once; forcing a
        // native providers call for every plugin first queued
        // them on the 2-thread catalog pool, so one slow plugin
        // load held up every plugin's search and results looked
        // missing (KING 2026-12-24). Refresh stale lists behind.
        let providers = p.providers || [];
        if (providers.length) {
          if (!providersFresh(p)) {
            setTimeout(() => providersOf(p, true).catch(() => {}), 0);
          }
        } else {
          providers = await providersOf(p, true)
            .catch(() => { incomplete = true; return []; });
        }
        if (!providers.length) incomplete = true;
        return providers.filter((x) =>
            providerOn(p, x.name) &&
            !(exclude && p.id === exclude.pluginId && x.name === exclude.provider))
          .map((prov) => ({ p, prov }));
      }));
      // Dispatch gate: native search runs on a 4-thread pool,
      // and the JS timeout used to start at enqueue — queued
      // providers timed out before ever running, so their
      // cross links silently never came. Queue here instead:
      // the timeout starts when a worker actually sends it.
      const jobs = perPlugin.flat();
      if (!jobs.length) {
        if (searchCache.get(cacheKey)?.promise === task) searchCache.delete(cacheKey);
        return [];
      }
      const found = new Array(jobs.length).fill(null);
      let cursor = 0;
      await Promise.all(Array.from(
        { length: Math.min(4, jobs.length) }, async () => {
          while (cursor < jobs.length) {
            const i = cursor++;
            const { p, prov } = jobs[i];
            found[i] = await call(
              { op: 'search', id: p.id, name: p.name, provider: prov.name, query }, 95000)
              .then((r) => {
                if (!r.ok) { incomplete = true; return []; }
                const items = cleanItems(r.items, keepNoPoster);
                // Same rule as top search: a provider whose
                // results carry no poster at all still has
                // results; dropping them read as "not finding".
                return items.length ? items : cleanItems(r.items, true);
              })
              .catch(() => { incomplete = true; return []; });
          }
        }));
      const all = found.flat();
      const seen = new Set();
      const items = all.filter((m) => {
        const k = m.type + ':' + m.id;
        if (seen.has(k)) return false;
        seen.add(k);
        return true;
      });
      // An incomplete search (a provider timed out/failed)
      // is never cached (KING 2026-12-23): caching it hid
      // that plugin's cross links for 60s and loading ended
      // with links missing. Next fetch searches again. Empty
      // search is not cached either: one empty answer hid
      // cross links for 60s after the site recovered.
      if (incomplete || !items.length) {
        if (searchCache.get(cacheKey)?.promise === task) searchCache.delete(cacheKey);
      } else {
        if (searchCache.size > 40) searchCache.delete(searchCache.keys().next().value);
        searchCache.set(cacheKey, { at: Date.now(), items });
      }
      alog('SEARCH', 'cs3 all "' + query + '" items=' + items.length +
        ' incomplete=' + incomplete + ' ms=' +
        (Date.now() - searchStartedAt));
      return items;
    })();
    searchCache.set(cacheKey, { at: 0, promise: task });
    task.catch(() => searchCache.delete(cacheKey));
    return task;
  }

  // Home top-corner search (KING 2026-12-23): only the CS3
  // plugin active on home, and only its picked provider when
  // one is picked. No other plugin, no Stremio addon results.
  // Returns { items, provider }: provider is the label the
  // results actually came from (a vanished/off pick repicks
  // the first enabled provider, home catalog rule). Throws
  // when the search itself failed with nothing landed, so
  // the UI can say "failed" instead of a false "no results".
  async function searchActive(query, onPartial = null) {
    const searchStartedAt = Date.now();
    const p = activePlugin();
    if (!p) return { items: [], provider: '' };
    const want = activeProvider();
    const sig = p.id + '|' + want + '|' +
      (p.disabledProviders || []).join(',');
    const cacheKey = 'active|' + sig + '|' +
      String(query || '').trim().toLowerCase();
    const hit = searchCache.get(cacheKey);
    if (hit && Date.now() - hit.at < 60000 && hit.result) return hit.result;
    if (hit?.promise) {
      if (onPartial) {
        if (!hit.listeners) hit.listeners = new Set();
        hit.listeners.add(onPartial);
        if (hit.partialItems?.length) {
          try { onPartial(hit.partialItems, hit.partialLabel || ''); } catch (_) {}
        }
      }
      return hit.promise;
    }
    const entry = { at: 0, promise: null, listeners: new Set(),
      partialItems: null, partialLabel: '' };
    if (onPartial) entry.listeners.add(onPartial);
    const task = (async () => {
      let incomplete = false;
      // A picked provider already in the saved list needs no
      // native providers call ahead of the search (catalog
      // rule); the list refreshes behind it.
      let providers = p.providers || [];
      const savedPick = want && providers.some((x) =>
        normName(x.name) === normName(want) && providerOn(p, x.name));
      if (savedPick) {
        if (!providersFresh(p)) {
          setTimeout(() => providersOf(p, true).catch(() => {}), 0);
        }
      } else {
        providers = await providersOf(p, true)
          .catch(() => { incomplete = true; return providers; });
      }
      if (!providers.length) incomplete = true;
      const enabled = providers.filter((x) => providerOn(p, x.name));
      let eligible = enabled;
      let label = want || p.name;
      if (want) {
        const chosen = enabled.find((x) =>
          normName(x.name) === normName(want));
        if (chosen) {
          eligible = [chosen];
          label = chosen.name;
        } else if (enabled.length) {
          // Picked provider vanished or was turned off: stay
          // in single-provider home on the first enabled one
          // (main-page first, home catalog rule) instead of
          // silently returning no results forever.
          const next = enabled.find((x) => x.hasMainPage) || enabled[0];
          state().activeProvider = next.name;
          save();
          eligible = [next];
          label = next.name;
        } else {
          eligible = [];
        }
      }
      if (!eligible.length) incomplete = true;
      // Dispatch gate + live partials: native search runs on
      // a 4-thread pool, and the JS timeout used to start at
      // enqueue, so queued providers in an all-providers
      // pick timed out before ever running; and Promise.all
      // held every landed result until the slowest provider
      // answered. Queue here, emit as each provider lands.
      const found = new Array(eligible.length).fill(null);
      const emitPartial = () => {
        const seen = new Set();
        const items = found.flatMap((x) => x || []).filter((m) => {
          const k = m.type + ':' + m.id;
          if (seen.has(k)) return false;
          seen.add(k);
          return true;
        });
        if (!items.length) return;
        entry.partialItems = items;
        entry.partialLabel = label;
        entry.listeners.forEach((fn) => {
          try { fn(items, label); } catch (_) {}
        });
      };
      let cursor = 0;
      await Promise.all(Array.from(
        { length: Math.min(4, eligible.length) }, async () => {
          while (cursor < eligible.length) {
            const i = cursor++;
            const prov = eligible[i];
            found[i] = await call(
              { op: 'search', id: p.id, name: p.name, provider: prov.name, query }, 95000)
              .then((r) => {
                if (!r.ok) { incomplete = true; return []; }
                const items = cleanItems(r.items);
                // A provider whose results carry no poster at
                // all still has results: keep them (catalog
                // rule) instead of a false "no results".
                return items.length ? items : cleanItems(r.items, true);
              })
              .catch(() => { incomplete = true; return []; });
            emitPartial();
          }
        }));
      const seen = new Set();
      const items = found.flatMap((x) => x || []).filter((m) => {
        const k = m.type + ':' + m.id;
        if (seen.has(k)) return false;
        seen.add(k);
        return true;
      });
      const result = { items, provider: label };
      // Incomplete and empty answers are never cached (search
      // rule): caching either hid results for 60s after the
      // site recovered.
      if (incomplete || !items.length) {
        if (searchCache.get(cacheKey) === entry) searchCache.delete(cacheKey);
      } else {
        if (searchCache.size > 40) searchCache.delete(searchCache.keys().next().value);
        searchCache.set(cacheKey, { at: Date.now(), result });
      }
      alog('SEARCH', 'cs3 active "' + query + '" provider=' + label +
        ' items=' + items.length + ' incomplete=' + incomplete +
        ' ms=' + (Date.now() - searchStartedAt));
      if (incomplete && !items.length) {
        throw new Error('Search failed');
      }
      return result;
    })();
    entry.promise = task;
    searchCache.set(cacheKey, entry);
    task.catch(() => {
      if (searchCache.get(cacheKey) === entry) searchCache.delete(cacheKey);
    });
    return task;
  }

  // Detail: fetch once, cache. Strict TMDB/IMDb match by
  // title/year/type (like Stremio details); episodes/sources stay
  // CS3's own. If no match, plugin data goes into the UI as-is.
  function yearFrom(item, detail) {
    const y = Number(detail?.year) || Number(item?.year) ||
      Number(String(item?.releaseInfo || '').slice(0, 4)) ||
      Stremio.yearHint(detail?.name) || Stremio.yearHint(item?.name) || 0;
    return y > 1900 ? y : 0;
  }
  const detailInflight = new Map();
  // Meta paint subscribers: fast TMDB/Cinemeta match must paint
  // the open details page even while the native plugin load
  // (serial site scrape) is still running (KING 2026-12-23).
  const detailMetaSubs = new Map();
  // Last meta that landed per title, replayed to a details
  // page that joins a warm/prefetch load late: its partials
  // already fired before the tap, and without replay the
  // page waited for the final merge despite logo/cast
  // already being in.
  const detailMetaLast = new Map();
  function notifyDetailMeta(cacheKey, meta) {
    if (!meta) return;
    if (meta._clearMeta) detailMetaLast.delete(cacheKey);
    else {
      if (!detailMetaLast.has(cacheKey)) {
        while (detailMetaLast.size >= 40) {
          detailMetaLast.delete(detailMetaLast.keys().next().value);
        }
      }
      detailMetaLast.set(cacheKey, meta);
    }
    detailMetaSubs.get(cacheKey)?.forEach((fn) => { try { fn(meta); } catch (_) {} });
  }
  function loadDetail(item, force = false, onMeta = null, opts = {}) {
    const cacheKey = item.type + ':' + item.id;
    if (onMeta) {
      if (!detailMetaSubs.has(cacheKey)) {
        // Cap subscribers: every details open used to retain
        // its layer closure forever in a long session.
        while (detailMetaSubs.size >= 40) {
          detailMetaSubs.delete(detailMetaSubs.keys().next().value);
        }
        detailMetaSubs.set(cacheKey, new Set());
      }
      const subs = detailMetaSubs.get(cacheKey);
      while (subs.size >= 4 && !subs.has(onMeta)) subs.delete(subs.values().next().value);
      subs.add(onMeta);
    }
    // Cached detail must obey the same plugin/provider gate
    // as a fresh load: an off provider stays off everywhere.
    const plugin = installed().find((x) => x.id === item.cs3Plugin);
    if (!plugin) return Promise.reject(new Error('Plugin not installed'));
    if (!providerOn(plugin, item.cs3Provider)) {
      return Promise.reject(new Error('Provider is off'));
    }
    if (onMeta && !opts.cacheOnly && detailMetaLast.has(cacheKey)) {
      try { onMeta(detailMetaLast.get(cacheKey)); } catch (_) {}
    }
    const cachedDetail = detailCache.get(cacheKey);
    if (cachedDetail) {
      // The disk cache strips `plugin` before saving, so a
      // detail restored after restart has none — link
      // fetching then died on plugin.id (KING 2026-12-23).
      // Reattach the live plugin/provider on every return.
      cachedDetail.plugin = plugin;
      if (!cachedDetail.provider) cachedDetail.provider = item.cs3Provider;
    }
    // Player return (KING 2026-12-25): the cached detail
    // is the page, full stop. Stale/logo-less SWR below
    // reloaded the plugin detail + metadata behind the
    // return paint and re-applied everything, which read
    // as the whole details page loading again. No cache
    // still falls through to a normal load.
    if (opts.cacheOnly && cachedDetail) {
      return Promise.resolve(cachedDetail);
    }
    if (opts.prefetch && !force) {
      const skippedAt = prefetchSkip.get(cacheKey);
      if (skippedAt && Date.now() - skippedAt < PREFETCH_SKIP_MS) {
        return Promise.resolve(cachedDetail || null);
      }
      const pSkipAt = prefetchPluginSkip.get(plugin.id);
      if (pSkipAt && Date.now() - pSkipAt < PREFETCH_PLUGIN_SKIP_MS) {
        return Promise.resolve(cachedDetail || null);
      }
    }
    // Fresh cached detail returns at once only with a logo:
    // logo-less cache goes through stale-while-revalidate so
    // the title logo keeps fetching until it lands (KING
    // 2026-12-23) instead of settling on plain text.
    if (!force && cachedDetail && cachedDetail.logo &&
        Date.now() - (cachedDetail._cachedAt || 0) < 15 * 60 * 1000) {
      return Promise.resolve(cachedDetail);
    }
    const startLoad = () => {
      const gen = (detailLoadGen.get(cacheKey) || 0) + 1;
      detailLoadGen.set(cacheKey, gen);
      return loadDetailOnce(item, cacheKey, gen, !!opts.prefetch);
    };
    if (!force && cachedDetail) {
      // Stale-while-revalidate: paint now, refresh behind; the
      // open page re-applies when metaReady/metaPromise land.
      if (!detailInflight.has(cacheKey)) {
        const syncFresh = (fresh) => {
          // A fresh load whose match has not landed yet must
          // not erase the logo/art already known.
          const keepLogo = cachedDetail.logo;
          const keepBg = cachedDetail.background;
          Object.assign(cachedDetail, fresh);
          if (!cachedDetail.logo && keepLogo) cachedDetail.logo = keepLogo;
          if (!cachedDetail.background && keepBg) cachedDetail.background = keepBg;
          cachedDetail.metaReady = fresh.metaReady;
          return cachedDetail;
        };
        const p = startLoad()
          .then((fresh) => {
            syncFresh(fresh);
            // Late metadata mutates the fresh object, not this
            // cached copy: sync again when it lands or the
            // logo/rating never reaches the open page/cache.
            return Promise.resolve(fresh.metaPromise)
              .then(() => { syncFresh(fresh); persistDetailCache(); return cachedDetail; })
              .catch(() => cachedDetail);
          })
          .catch(() => cachedDetail)
          .finally(() => {
            if (detailInflight.get(cacheKey) === p) detailInflight.delete(cacheKey);
          });
        detailInflight.set(cacheKey, p);
        cachedDetail.metaPromise = p;
        cachedDetail.metaReady = p;
      }
      return Promise.resolve(cachedDetail);
    }
    // Prefetch + tap share one native load; two parallel plugin
    // loads on the same site made details crawl.
    if (!force && detailInflight.has(cacheKey)) return detailInflight.get(cacheKey);
    const p = startLoad().finally(() => {
      if (detailInflight.get(cacheKey) === p) detailInflight.delete(cacheKey);
    });
    detailInflight.set(cacheKey, p);
    return p;
  }
  async function loadDetailOnce(item, cacheKey, loadGen = 0, isPrefetch = false) {
    const cacheGenAtStart = detailCacheGen;
    // Exact plugin + provider gate: falling back to the active
    // plugin fetched another provider's detail under this name,
    // and an off provider must stay off everywhere.
    const p = installed().find((x) => x.id === item.cs3Plugin);
    if (!p) throw new Error('Plugin not installed');
    if (!providerOn(p, item.cs3Provider)) throw new Error('Provider is off');
    const addons = S.addons.filter((a) => a.enabled !== false);
    // Progressive metadata (KING 2026-12-23): the first valid
    // source (or even a search hit) paints at once through
    // onPartial; the full merge follows. metaReady resolves
    // on the first paint so the open page updates then, not
    // only when the slowest source finishes.
    let detailRef = null;
    const pendingMetas = [];
    let metaReadyResolve;
    const metaReady = new Promise((res) => { metaReadyResolve = res; });
    // The catalog name/year is only a hint: once the plugin
    // detail lands, its own name/year/type is the truth. A
    // match that fits the catalog hint but not the detail is
    // another title's metadata and must never paint/apply
    // (logo-retry partials included).
    const metaFitsDetail = (meta, detail) => !!meta && !!detail &&
      Stremio.validStrictMeta(meta,
        detail.episodes?.length ? 'series' : (detail.type || item.type),
        item.id, detail.name || item.name,
        { year: yearFrom(item, detail) });
    const onPartial = (meta) => {
      if (!meta) return;
      if (detailRef && !metaFitsDetail(meta, detailRef)) return;
      pendingMetas.push(meta);
      // Apply before notify: the open page re-applies the
      // detail on notify, and must see this meta in it
      // (episode thumb/title fill included).
      if (detailRef) { applyMeta(meta, detailRef); metaReadyResolve(); }
      notifyDetailMeta(cacheKey, meta);
    };
    const matchOpts = { strict: true, year: yearFrom(item, null), onPartial };
    // Some providers carry the IMDb id in the title URL.
    // It is only a hint: a wrong/related tt in the URL used
    // to attach another title's poster/logo/episodes with
    // no title check at all. Strict validation (title +
    // year) still runs; a rejected tt falls back to the
    // title search below.
    const ttInUrl = String(item.cs3Url || '').match(/\btt\d{7,10}\b/)?.[0] || '';
    const metaPromise = (ttInUrl
      ? Stremio.fetchMeta(addons, item.type, ttInUrl, item.name, matchOpts)
      : Stremio.fetchMeta(addons, item.type, item.id, item.name, matchOpts))
      .catch(() => null);
    let r;
    try {
      r = await call(
        { op: 'load', id: p.id, name: p.name, provider: item.cs3Provider, url: item.cs3Url, ...(isPrefetch ? { prefetch: true } : {}) },
        // Native detail cap is 15s (8s prefetch); JS budget
        // only adds queue headroom, not another minute.
        isPrefetch ? 10000 : 25000,
      );
    } catch (e) {
      if (isPrefetch) { markPrefetchSkip(cacheKey); notePrefetchPluginFail(p.id); }
      throw e;
    }
    detailRef = r;
    r.metaReady = metaReady;
    if (!r.ok) {
      if (isPrefetch) { markPrefetchSkip(cacheKey); notePrefetchPluginFail(p.id); }
      throw new Error(r.error || 'Load failed');
    }
    if (isPrefetch) prefetchPluginFails.delete(p.id);
    r.plugin = p;
    r.provider = item.cs3Provider;
    if (!String(r.name || '').trim() && item?.name) r.name = item.name;
    r.recommendations = cleanItems(r.recommendations)
      .filter((m) => providerOn(p, m.cs3Provider));
    r.episodes = (r.episodes || []).filter((e) => e && e.data);
    if (isPrefetch && (item.type === 'series' || r.type === 'series') && !r.episodes.length) {
      markPrefetchSkip(cacheKey);
    }
    // Duplicate S/E rows (anime dub/sub): details picked the
    // first, player switch maps kept the last, so the same
    // episode fetched links from different data. First wins
    // everywhere now.
    const seenEp = new Set();
    r.episodes = r.episodes.filter((e) => {
      const k = (e.season ?? 1) + ':' + (e.episode || 0);
      if (seenEp.has(k)) return false;
      seenEp.add(k);
      return true;
    });
    r.poster = artUrl(r.poster, item.cs3Url);
    r.background = artUrl(r.background, item.cs3Url) || r.poster;
    r.logo = artUrl(r.logo, item.cs3Url);
    for (const e of r.episodes) e.poster = artUrl(e.poster, item.cs3Url);
    r.cast = Array.isArray(r.cast) ? r.cast : [];
    r.director = [];
    r.writer = [];
    r.country = '';
    // Plugin rating is 0-100; show it on the same 0-10 scale.
    if (Number(r.rating) > 10) r.rating = (Number(r.rating) / 10).toFixed(1);
    // The match must not hold the details page hostage: it used
    // to block rendering for up to 7s, and a match arriving after
    // that cap was thrown away, so the title logo never showed
    // (cached detail had none). Now the page renders from plugin
    // data at once; the match merges in whenever it lands and
    // the open page re-applies logo/background/meta then.
    const applyMeta = (meta, r) => {
      if (!meta || !r) return;
      r.meta = meta;
      const foundImdb = meta.imdbId || (/^tt\d+$/.test(String(meta.id)) ? String(meta.id) : '');
      if (foundImdb) r.imdbId = foundImdb;
      // Stremio-like look: background/logo/rating/cast from the
      // match, plugin art as fallback. Name stays the plugin's.
      r.background = meta.background || r.background || meta.poster || '';
      r.poster = meta.poster || r.poster || '';
      r.logo = meta.logo || r.logo || '';
      // IMDb id known but neither source gave a logo: the
      // Stremio logo CDN has one by id, use it instead of
      // leaving the details page with plain text.
      if (!r.logo && r.imdbId) {
        r.logo = 'https://images.metahub.space/logo/medium/' + r.imdbId + '/img';
      }
      if (!r.plot && meta.description) r.plot = meta.description;
      if (!r.year && meta.releaseInfo) r.year = Number(String(meta.releaseInfo).slice(0, 4)) || 0;
      const rawGenres = meta.genres?.length ? meta.genres : meta.genre;
      const metaGenres = Array.isArray(rawGenres) ? rawGenres : (rawGenres ? [rawGenres] : []);
      if (!r.tags?.length && metaGenres?.length) r.tags = metaGenres;
      r.rating = meta.imdbRating || r.rating || '';
      r.runtime = meta.runtime || r.runtime || '';
      if (Array.isArray(meta.cast) && meta.cast.length) r.cast = meta.cast;
      if (Array.isArray(meta.director) && meta.director.length) r.director = meta.director;
      if (Array.isArray(meta.writer) && meta.writer.length) r.writer = meta.writer;
      if (meta.country) r.country = meta.country;
      // From the episode thumb/title/overview match, fill only
      // the empty spots — CS3 episode data/order stays as-is.
      if (Array.isArray(meta.videos) && r.episodes.length) {
        const bySE = new Map();
        for (const v of meta.videos) {
          const k = (Number(v.season ?? 1)) + ':' +
            (Number(v.episode ?? v.number ?? 0));
          if (!bySE.has(k)) bySE.set(k, v);
        }
        for (const e of r.episodes) {
          // Season 0 specials match S0 only, never S1E1's thumb.
          const v = bySE.get((Number(e.season ?? 1)) + ':' + (e.episode || 0));
          if (!v) continue;
          // Meta-filled values stay replaceable: an early
          // partial match's thumb used to stick even after
          // the settled match corrected it. Provider values
          // are never overwritten.
          if ((!e.poster || e._metaThumb === e.poster) && v.thumbnail) {
            e.poster = v.thumbnail; e._metaThumb = v.thumbnail;
          }
          if ((!e.description || e._metaDesc === e.description) && v.overview) {
            e.description = v.overview; e._metaDesc = v.overview;
          }
          if ((!e.name || /^episode \d+$/i.test(e.name) ||
               e._metaName === e.name) && (v.title || v.name)) {
            e.name = v.title || v.name; e._metaName = e.name;
          }
        }
      }
    };
    // Plugin-original snapshot: a match applied from the
    // catalog hint can still be overturned by the detail's
    // own name/year/type, and reverting must restore the
    // provider's poster/logo/rating/episodes whole, not
    // leave the wrong title's fields behind in the cache.
    const pluginOrig = {
      poster: r.poster, background: r.background, logo: r.logo,
      plot: r.plot, year: r.year, tags: r.tags, rating: r.rating,
      runtime: r.runtime, cast: r.cast, director: r.director,
      writer: r.writer, country: r.country,
      imdbId: r.imdbId || '', meta: r.meta,
    };
    const episodeOrig = r.episodes.map((e) => ({
      poster: e.poster, description: e.description, name: e.name,
    }));
    const revertMeta = () => {
      Object.assign(r, pluginOrig);
      r.episodes.forEach((e, i) => {
        Object.assign(e, episodeOrig[i]);
        delete e._metaThumb; delete e._metaDesc; delete e._metaName;
      });
    };
    if (pendingMetas.length) {
      pendingMetas.filter((m) => metaFitsDetail(m, r))
        .forEach((m) => applyMeta(m, r));
      metaReadyResolve();
    }
    r.metaPromise = (async () => {
      try {
      let meta = await metaPromise;
      // No match from the catalog name: one more strict try
      // with the plugin detail's own name/year/type. The
      // catalog year is often a season/re-release year and
      // the catalog type can be wrong; the detail knows both.
      const detailType = r.episodes?.length ? 'series' : (r.type || item.type);
      const detailYear = yearFrom(item, r);
      // A match with an IMDb id used to settle here unchecked
      // against the detail: catalog name/year wrong (or the
      // URL tt another same-name title) meant the wrong
      // poster/logo/rating/episodes stayed and were cached.
      // Recheck against the detail itself; a contradiction
      // reverts to plugin data and rematches on detail truth.
      let metaRejected = false;
      if (meta && !metaFitsDetail(meta, r)) {
        metaRejected = true;
        meta = null;
        revertMeta();
        notifyDetailMeta(cacheKey, { _clearMeta: true });
      }
      if ((!meta || !meta.imdbId) &&
          (metaRejected || ttInUrl ||
           (r.name && (r.name !== item.name ||
             detailYear !== matchOpts.year ||
             detailType !== item.type)))) {
        // URL tt failed the title/year check, the catalog
        // match was overturned, or it landed without an IMDb
        // id (cross links): one strict retry on the detail's
        // own name/year/type. Missing episode fill alone no
        // longer triggers a second full metadata race —
        // cross-fill and TMDB seasons already tried, and the
        // retry made series metadata land twice as late
        // (KING 2026-12-23).
        const retry = await Stremio.fetchMeta(addons, detailType, item.id,
          r.name || item.name,
          { strict: true, year: detailYear, onPartial }).catch(() => null);
        if (retry && metaFitsDetail(retry, r) &&
            (!meta || retry.imdbId || retry.videos?.length)) {
          meta = retry;
        } else {
          // Retry partials may have painted/applied over the
          // settled match: restore plugin data, then the
          // settled match reapplies below.
          revertMeta();
          if (!meta) notifyDetailMeta(cacheKey, { _clearMeta: true });
        }
      }
      applyMeta(meta, r);
      alog('DETAILS', 'cs3 meta ' + (meta ? 'matched' : 'no match') +
        ' "' + String(item.name || '').slice(0, 60) + '"');
      persistDetailCache();
      notifyDetailMeta(cacheKey, meta);
      metaReadyResolve();
      } catch (_) {}
      return r;
    })();
    // No fixed wait for the match: plugin data renders at
    // once, meta merges in through metaReady/metaPromise.
    // (The old 250ms race taxed every details open.)
    r._cachedAt = Date.now();
    // An older parallel load finishing last must not overwrite
    // a newer load's cached detail.
    if (detailLoadGen.get(cacheKey) === loadGen && cacheGenAtStart === detailCacheGen) {
      if (detailCache.size > 60 && !detailCache.has(cacheKey)) {
        detailCache.delete(detailCache.keys().next().value);
      }
      detailCache.set(cacheKey, r);
      persistDetailCache();
    }
    return r;
  }

  // Links into addon stream format: dedupe, mismatch episodes
  // out, quality/size in the name so score/3GB/probe rules
  // apply exactly like addons. Order is not built here — auto
  // pick by probe, link box by arrival order (addon rule).
  function normalizeCs3Links(rawLinks, rawSubs, plugin, provider, title, playKey) {
    const epMatch = String(playKey || '').match(/\|s(\d+)e(\d+)$/i);
    const byUrl = new Map();
    const entries = [];
    const cs3Subs = (Array.isArray(rawSubs) ? rawSubs : [])
      .filter((x) => x && /^https?:\/\//i.test(x.url || ''))
      .slice(0, 20)
      .map((x) => ({ lang: String(x.lang || 'Subtitle'), url: x.url }));
    for (const l of rawLinks || []) {
      const url = String(l?.url || '').trim();
      if (!/^(https?|rtsp):\/\//i.test(url)) continue;
      const text = [l.name, l.source].filter(Boolean).join(' ');
      if (epMatch) {
        const wantS = Number(epMatch[1]); const wantE = Number(epMatch[2]);
        const range = text.match(/\bs(\d{1,2})[ ._-]?e(\d{1,3})\s*[-–]\s*(?:e)?(\d{1,3})\b/i);
        if (range) {
          if (!(Number(range[1]) === wantS && wantE >= Number(range[2]) && wantE <= Number(range[3]))) continue;
        } else {
          const m = text.match(/\bs(\d{1,2})[ ._-]?e(\d{1,3})\b/i) ||
            text.match(/\b(\d{1,2})x(\d{1,3})\b/) ||
            text.match(/season\s*(\d{1,2})[^0-9]{0,12}episode\s*(\d{1,3})/i);
          if (m && (Number(m[1]) !== wantS || Number(m[2]) !== wantE)) {
            const pack = /\b(pack|complete|full\s*(season|series))\b/i.test(text);
            if (!(pack && Number(m[1]) === wantS)) continue;
          }
        }
      }
      const linkName = l.name || l.source || provider;
      const nameLow = String(linkName).toLowerCase();
      const detail = [
        l.quality && !nameLow.includes(l.quality + 'p') ? l.quality + 'p' : '',
        l.type === 'm3u8' && !nameLow.includes('hls') ? 'HLS'
          : (l.type === 'dash' && !nameLow.includes('dash') ? 'DASH' : ''),
        l.source && !nameLow.includes(String(l.source).toLowerCase()) ? l.source : '',
        provider && provider !== plugin.name &&
          !nameLow.includes(String(provider).toLowerCase()) ? provider : '',
      ].filter(Boolean).join(' · ');
      const reqHeaders = {};
      const seenH = new Set();
      for (const [k, v] of Object.entries(l.headers || {})) {
        const key = String(k).trim();
        const low = key.toLowerCase();
        if (!key || seenH.has(low) || v == null || String(v).trim() === '') continue;
        if (['host', 'range', 'content-length', 'connection', 'transfer-encoding'].includes(low)) continue;
        seenH.add(low);
        reqHeaders[key] = String(v).trim();
      }
      if (l.referer && !seenH.has('referer')) reqHeaders.Referer = l.referer;
      const sizeM = text.match(/(\d+(?:\.\d+)?)\s*(GiB|GB|MiB|MB)\b/i);
      const videoSize = sizeM
        ? Math.round(parseFloat(sizeM[1]) * (/g/i.test(sizeM[2]) ? 1073741824 : 1048576)) : 0;
      const entry = {
        stream: {
          url,
          name: linkName,
          title: detail,
          ...(cs3Subs.length ? { subtitles: cs3Subs } : {}),
          behaviorHints: {
            ...(videoSize ? { videoSize } : {}),
            proxyHeaders: { request: reqHeaders },
          },
        },
        addonName: plugin.name,
        displayTitle: title,
        playKey,
        imdbId: '',
        cs3: { pluginId: plugin.id, pluginName: plugin.name, provider },
      };
      const richness = Object.keys(reqHeaders).length * 2 + (Number(l.quality) || 0) / 10000;
      const oldEntry = byUrl.get(url);
      if (!oldEntry) {
        byUrl.set(url, { entry, richness });
        entries.push(entry);
      } else if (richness > oldEntry.richness) {
        entries[entries.indexOf(oldEntry.entry)] = entry;
        byUrl.set(url, { entry, richness });
      }
    }
    return entries;
  }

  const linksPartialSubs = new Map();
  const isFatalLinkError = (msg) => {
    const s = String(msg || '');
    return /Timeout|JSONObject|Empty details|Provider not found|Plugin not installed|Provider is off|NoSuchMethodError|ClassNotFoundException|Canceled/i.test(s);
  };

  async function linkEntries(plugin, provider, data, title, playKey, force = false, onPartial = null) {
    if (!plugin) throw new Error('Plugin not installed');
    if (!providerOn(plugin, provider)) return [];
    // playKey in the key: episode filtering and entry stamps
    // differ per episode, a shared cache served wrong ones.
    const cacheKey = plugin.id + '|' + provider + '|' + data + '|' + (playKey || '');
    if (!force && linksCache.has(cacheKey)) {
      const hit = linksCache.get(cacheKey);
      // Clone: cross-link code stamps title/playKey on entries,
      // the cached copy must not carry another title's stamps.
      if (Date.now() - hit.at < 90000) return hit.entries.map((e) => ({ ...e }));
    }
    if (onPartial) {
      if (!linksPartialSubs.has(cacheKey)) linksPartialSubs.set(cacheKey, new Set());
      linksPartialSubs.get(cacheKey).add(onPartial);
    }
    // Double tap / picker+play share one native loadLinks.
    if (!force && linksInflight.has(cacheKey)) {
      return linksInflight.get(cacheKey).finally(() => {
        if (onPartial) linksPartialSubs.get(cacheKey)?.delete(onPartial);
      });
    }
    const gen = (linksFetchGen.get(cacheKey) || 0) + 1;
    linksFetchGen.set(cacheKey, gen);
    const emit = (fresh) => {
      if (!fresh?.length) return;
      linksPartialSubs.get(cacheKey)?.forEach((fn) => {
        try { fn(fresh.map((e) => ({ ...e }))); } catch (_) {}
      });
    };
    const task = (async () => {
      let emittedAny = false;
      const emitTrack = (fresh) => {
        if (fresh?.length) { emittedAny = true; emit(fresh); }
      };
      try {
        return await linkEntriesOnce(plugin, provider, data, title, playKey, cacheKey, gen, emitTrack);
      } catch (e) {
        // Never blindly retry timeouts, deterministic parse errors, or calls
        // that already streamed links.
        if (emittedAny || isFatalLinkError(e?.message)) throw e;
        return linkEntriesOnce(plugin, provider, data, title, playKey, cacheKey, gen, emitTrack);
      }
    })();
    linksInflight.set(cacheKey, task);
    task.finally(() => {
      if (linksInflight.get(cacheKey) === task) linksInflight.delete(cacheKey);
      if (onPartial) linksPartialSubs.get(cacheKey)?.delete(onPartial);
      if (linksPartialSubs.get(cacheKey)?.size === 0) linksPartialSubs.delete(cacheKey);
    }).catch(() => {});
    return task;
  }
  async function linkEntriesOnce(plugin, provider, data, title, playKey, cacheKey, gen, onPartial) {
    const startedAt = Date.now();
    const partialEntries = [];
    const r = await call(
      { op: 'links', id: plugin.id, name: plugin.name, provider, data },
      50000,
      (chunk) => {
        const fresh = normalizeCs3Links(chunk?.links, [], plugin, provider, title, playKey);
        if (fresh.length) {
          partialEntries.push(...fresh);
          if (onPartial) onPartial(fresh);
        }
      },
    );
    alog('LINKS', 'cs3 ' + plugin.name + '/' + provider + ' ok=' + !!r.ok +
      ' count=' + (Array.isArray(r.links) ? r.links.length : partialEntries.length) +
      ' ms=' + (Date.now() - startedAt) +
      (r.ok ? '' : ' ' + (r.error || '')));
    if (!r.ok) {
      // Keep any links that already arrived before a timeout.
      if (partialEntries.length) return partialEntries;
      throw new Error(r.error || 'No links');
    }
    const entries = normalizeCs3Links(r.links, r.subs, plugin, provider, title, playKey);
    // Empty results are not cached: the next attempt tries again,
    // dead/empty will not stay stuck for 90s.
    // Partial (early-return/timeout) results are not cached:
    // the slow extractor's remaining links must not stay
    // hidden for 90s.
    if (entries.length && !r.partial && linksFetchGen.get(cacheKey) === gen) {
      if (linksCache.size > 60) linksCache.delete(linksCache.keys().next().value);
      linksCache.set(cacheKey, { at: Date.now(), entries });
    }
    return entries;
  }


  // --- Cross links: Stremio <-> CS3 both ways (KING 2026-12-23) ---
  const crossLaunch = new Map();
  // Provider titles carry season/quality/language tags the
  // catalog title never has ("Dark Season 2 Hindi Dubbed"):
  // exact-match on the raw name dropped every such plugin
  // from cross links, so a catalog-addon title got no CS3
  // links at all (KING 2026-12-23).
  const normT = (x) => String(x || '').toLowerCase()
    .replace(/\(([^)]*)\)/g, (m, inner) => /^(us|uk|usa|in|india|kr|jp|cn|au|ca|nz|ie|za)$/i.test(inner.trim()) ? ' ' + inner.trim() + ' ' : ' ')
    .replace(/\[[^\]]*\]/g, ' ')
    .replace(/\b(season\s*\d+|s\d{1,2}e\d{1,3}|s\d{1,2}|complete|pack|full series|full movie)\b/g, ' ')
    .replace(/\b(hindi|dubbed|dual audio|multi audio|web[- ]?dl|webrip|bluray|blu[- ]ray|hdrip|brrip|dvdrip|hdtv|camrip|hdcam|hdts|predvd|esubs?|subs?|org|amzn|nf|hotstar|zee5|sonyliv|jiocinema|prime video|netflix|4k|uhd|2160p|1080p|720p|480p|360p|hevc|x264|x265|h264|h265|10bit)\b/g, ' ')
    .replace(/\b(19|20)\d{2}\b/g, ' ').replace(/[^a-z0-9]+/g, ' ').trim();
  const cleanT = (x) => String(x || '').replace(/\s*·\s*S\d+\s*E\d+.*$/i, '').trim();

  // If an IMDb match is found on a CS3 detail, addon streams too.
  async function addonEntries(detail, title, playKey, force = false, onPartial, onError, signal = null, onProgress = null) {
    const imdb = detail?.imdbId || '';
    if (!/^tt\d+$/.test(imdb)) return [];
    const eps = detail.episodes || [];
    const m = String(playKey || '').match(/\|s(\d+)e(\d+)$/i);
    const type = (eps.length || detail.type === 'series') ? 'series' : 'movie';
    // Series without an episode id: a bare tt id gets no
    // streams from any addon, it only burns their timeout.
    if (type === 'series' && !m) return [];
    const sid = type === 'series' ? `${imdb}:${m[1]}:${m[2]}` : imdb;
    const eligible = S.addons.filter((a) => Stremio.addonSupports(a, 'stream', type, sid));
    // Source counting for the link box: every eligible addon
    // joins the total, each landing moves the done count.
    if (onProgress && eligible.length) {
      try { onProgress({ totalDelta: eligible.length }); } catch (_) {}
    }
    const out = [];
    // Each addon lands on its own: a slow addon never holds
    // back links that are already in (KING 2026-12-23).
    await Promise.all(eligible.map(async (addon) => {
      try {
        const r = await Stremio.fetchStreamsFromAddon(addon, type, sid, { force, imdbId: imdb, signal });
        const fresh = [];
        for (const st of r.streams || []) {
          fresh.push({ stream: st, addonName: r.addonName, playKey, displayTitle: title, imdbId: imdb });
        }
        if (fresh.length) {
          out.push(...fresh);
          if (onPartial) { try { onPartial(fresh); } catch (_) {} }
        }
      } catch (e) {
        // Same Failed line the Stremio picker shows: a dead
        // addon on a CS3 title used to vanish silently.
        if (onError && !signal?.aborted) { try { onError(e?.message || `${addon.name}: failed`); } catch (_) {} }
      } finally {
        if (onProgress) { try { onProgress({ doneDelta: 1 }); } catch (_) {} }
      }
    }));
    return out;
  }

  // On a Stremio detail, CS3 links too via strict title match.
  async function crossEntries(opts) {
    const { type, title, year, yearEnd, season, episode, playKey, displayTitle, imdbId, force, onPartial, exclude } = opts || {};
    if (!installed().length || !title) return [];
    if (exclude) {
      const hasOther = installed().some((p) => {
        const provs = p.providers || [];
        if (!provs.length) return p.id !== exclude.pluginId;
        return provs.some((x) => providerOn(p, x.name) &&
          !(p.id === exclude.pluginId && x.name === exclude.provider));
      });
      if (!hasOther) return [];
    }
    const clean = cleanT(title);
    const want = normT(clean);
    if (!want) return [];
    // Year compatibility: series releaseInfo is a range and
    // a provider year is often a season year inside it.
    const yearGate = (y) => {
      const n = Number(y) || 0;
      if (!year || !n) return true;
      const end = Math.max(Number(year), Number(yearEnd) || 0);
      if (n >= Number(year) - 1 && n <= end + 1) return true;
      // Season 2+ only: one side's year can be a season year
      // and the other's first-air (Dark 2019 vs 2017), with
      // room for multi-year gaps between seasons. A remake
      // decades away (Charmed 1998 vs 2018) never fits.
      if (type === 'series' && Number(season) >= 2) {
        const tol = Number(season) * 3 + 2;
        if (n < Number(year) && n >= Number(year) - tol) return true;
        if (n > end + 1 && n <= Number(year) + tol) return true;
      }
      return false;
    };
    // Exact title, or one side carrying a subtitle the other
    // lacks ("Pushpa 2" / "Pushpa 2: The Rule") — the prefix
    // form only counts with a compatible year, so a spin-off
    // or same-name remake never attaches.
    const titleFits = (name, y) => {
      const a = normT(name);
      if (!a) return false;
      // Exact title still needs a compatible year: a newer
      // remake with the same name must not serve its links.
      if (a === want) return yearGate(y);
      const short = a.length < want.length ? a : want;
      const long = a.length < want.length ? want : a;
      return short.length >= 6 && long.startsWith(short + ' ') &&
        !!year && !!Number(y) && yearGate(y);
    };
    let found = await searchAll(clean, true, exclude).catch(() => []);
    let matches = found.filter((m) =>
      m.type === type && titleFits(m.name, m.year));
    if (!matches.length && want !== clean.toLowerCase()) {
      // Punctuation/year in the Stremio title can make plugin
      // search miss; one retry with the plain normalized title.
      const more = await searchAll(want, true, exclude).catch(() => []);
      const seenIds = new Set(found.map((m) => m.type + ':' + m.id));
      found = found.concat(more.filter((m) => !seenIds.has(m.type + ':' + m.id)));
      matches = found.filter((m) => m.type === type && titleFits(m.name, m.year));
    }
    if (!matches.length) {
      // Provider type can be wrong (series tagged movie); exact
      // title still counts, verified by episodes below.
      matches = found.filter((m) => titleFits(m.name, m.year));
    }
    // No match cap: every exact-title plugin's links belong
    // in the list (KING 2026-12-23); workers below stay
    // capped at 4 parallel so sites are not hammered.
    // The title's own plugin+provider already fetched its
    // links directly; cross search must not fetch it twice.
    if (exclude) {
      matches = matches.filter((m) =>
        !(m.cs3Plugin === exclude.pluginId && m.cs3Provider === exclude.provider));
    }
    matches = matches
      .sort((a, b) => (b.type === type) - (a.type === type));
    const out = [];
    // Capped parallel: 12 simultaneous detail+links loads
    // hammered provider sites and slowed every match down.
    let cursor = 0;
    const workers = Array.from({ length: Math.min(4, matches.length) }, async () => {
      while (cursor < matches.length) {
        const item = matches[cursor++];
        await (async () => {
      try {
        let detail = await loadDetail(item, !!force);
        // Empty episodes lost the cross links (KING log
        // 2026-12-26, Movies4u episodes=0 -> cross skip
        // ep): one forced reload before giving up, a
        // transient empty load must not lose the
        // provider's links for the whole picker.
        if (type === 'series' && !(detail.episodes || []).length && !force) {
          detail = await loadDetail(item, true).catch(() => detail);
        }
        if (!titleFits(detail.name, detail.year) &&
            !titleFits(item.name, item.year)) {
          alog('LINKS', 'cs3 cross skip title ' + item.cs3Provider + ' "' + String(detail.name || item.name).slice(0, 40) + '" y=' + (detail.year || 0));
          return;
        }
        const dy = Number(detail.year) || 0;
        let data = detail.data;
        if (type === 'movie' && (detail.episodes || []).length) {
          alog('LINKS', 'cs3 cross skip type ' + item.cs3Provider + ' eps=' + detail.episodes.length);
          return;
        }
        if (type === 'series') {
          const ep = (detail.episodes || []).find((e) =>
            (Number(e.season ?? 1)) === Number(season) && (e.episode || 0) === Number(episode));
          if (!ep) {
            alog('LINKS', 'cs3 cross skip ep ' + item.cs3Provider + ' S' + season + 'E' + episode);
            return;
          }
          data = ep.data;
        }
        if (!data) {
          alog('LINKS', 'cs3 cross skip nodata ' + item.cs3Provider);
          return;
        }
        // Year gate after the episode check, same gate as
        // the search match. One allowance: the search year
        // already fit and the detail year is newer -- that
        // is a latest-season year on the provider page, not
        // a remake (a remake's search year would not fit).
        const iy = Number(item.year) || 0;
        if (year && dy && !yearGate(dy) &&
            !(iy && yearGate(iy) && dy > Number(year))) {
          alog('LINKS', 'cs3 cross skip year ' + item.cs3Provider + ' want=' + year + ' got=' + dy);
          return;
        }
        if (type === 'series') {
          const baseKey = String(playKey || '').split('|')[0];
          if (baseKey) crossLaunch.set(baseKey, {
            pluginId: detail.plugin.id, pluginName: detail.plugin.name,
            provider: detail.provider, imdbId: imdbId || detail.imdbId || '',
            episodes: Object.fromEntries((detail.episodes || []).map((e) => [
              's' + (e.season ?? 1) + 'e' + (e.episode || 0), e.data])),
          });
        }
        const stamp = (list) => {
          const fresh = [];
          for (const e of list || []) {
            e.imdbId = imdbId || detail.imdbId || '';
            e.displayTitle = displayTitle || title;
            e.playKey = playKey;
            fresh.push(e);
          }
          return fresh;
        };
        const entries = await linkEntries(detail.plugin, detail.provider, data,
          displayTitle || title, playKey, !!force, (chunk) => {
            if (onPartial) { try { onPartial(stamp(chunk)); } catch (_) {} }
          });
        const fresh = stamp(entries);
        if (fresh.length) {
          out.push(...fresh);
          if (onPartial) { try { onPartial(fresh); } catch (_) {} }
        }
      } catch (_) {}
        })();
      }
    });
    await Promise.all(workers);
    alog('LINKS', 'cs3 cross "' + String(title).slice(0, 60) +
      '" matches=' + matches.length + ' count=' + out.length);
    return out;
  }
  const getCrossLaunch = (baseKey) => crossLaunch.get(baseKey) || null;

  // One link system both ways (KING 2026-12-23): a Stremio
  // title gets every addon + every CS3 plugin, so a CS3 title
  // gets its own plugin + every other CS3 plugin + every
  // addon. The shared picker/pick will dedupe.
  async function mergedEntries(detail, data, title, playKey, force = false, onPartial, onError, signal = null, onProgress = null) {
    const mergedStartedAt = Date.now();
    // All sides start together and report as they land:
    // no fetch waits for another (KING 2026-12-23).
    const emit = (fresh) => {
      // Own-plugin entries carry the IMDb id too, like addon
      // and cross entries: without it the player logo/id was
      // empty whenever the own plugin's link won the pick.
      for (const e of fresh || []) {
        if (!e.imdbId && detail.imdbId) e.imdbId = detail.imdbId;
      }
      if (onPartial && fresh && fresh.length) {
        try { onPartial(fresh); } catch (_) {}
      }
    };
    const fail = (msg) => {
      if (onError && msg) { try { onError(msg); } catch (_) {} }
    };
    // Source counting: own plugin is 1, cross side is every
    // other installed plugin, addons report their own total.
    const progress = (doneDelta) => {
      if (onProgress && doneDelta > 0) {
        try { onProgress({ doneDelta }); } catch (_) {}
      }
    };
    const cs3P = linkEntries(detail.plugin, detail.provider, data, title, playKey, force, emit)
      .then((entries) => { emit(entries); return entries; })
      .catch((e) => {
        fail(`${detail.plugin?.name || 'CloudStream'}: ${e?.message || 'No links'}`);
        throw e;
      })
      .finally(() => progress(1));
    const mEp = String(playKey || '').match(/\|s(\d+)e(\d+)$/i);
    const crossP = crossEntries({
      type: (detail.episodes?.length || detail.type === 'series') ? 'series' : 'movie',
      title: detail.name || title,
      year: Number(detail.year) || 0,
      season: mEp ? Number(mEp[1]) : 0,
      episode: mEp ? Number(mEp[2]) : 0,
      playKey, displayTitle: title,
      imdbId: detail.imdbId || '',
      force: !!force,
      onPartial: emit,
      exclude: { pluginId: detail.plugin?.id, provider: detail.provider },
    }).catch(() => [])
      .finally(() => progress(Math.max(0, installed().length - 1)));
    // Addon fetch starts the moment the IMDb match lands,
    // in parallel with CS3 — capped at 12s so a slow meta
    // lookup never spins the manual picker for a full minute.
    const addonP = (async () => {
      if (detail.metaPromise && !detail.imdbId) {
        await Promise.race([
          detail.metaPromise.catch(() => null),
          new Promise((res) => setTimeout(res, 12000)),
        ]);
      }
      return addonEntries(detail, title, playKey, force, emit, fail, signal, onProgress);
    })();
    const [cs3, cross, addon] = await Promise.allSettled([cs3P, crossP, addonP]);
    const out = [
      ...(cs3.status === 'fulfilled' ? cs3.value : []),
      ...(cross.status === 'fulfilled' ? cross.value : []),
      ...(addon.status === 'fulfilled' ? addon.value : []),
    ];
    for (const e of out) if (!e.imdbId && detail.imdbId) e.imdbId = detail.imdbId;
    alog('LINKS', 'merged "' + String(title).slice(0, 60) + '" count=' +
      out.length + ' ms=' + (Date.now() - mergedStartedAt));
    if (!out.length && cs3.status === 'rejected') throw cs3.reason;
    return out;
  }

  function cancelPrefetch() {
    try { native?.cs3Call?.('pf-cancel-' + (++seq), JSON.stringify({ op: 'cancelPrefetch' })); } catch (_) {}
  }

  return {
    call, state, installed, allInstalled, activePlugin, isPluginEnabled, addRepo, refreshRepos, refreshReposIfStale, removeRepo, pluginRepos, canonicalRepoUrl, dedupeRepos, dedupePlugins,
    installPlugin, removePlugin, homeRows, homeRowPage, searchAll, searchActive,
    loadDetail, flushDetailCache, linkEntries, mergedEntries, crossEntries, getCrossLaunch, toItem, cleanItems, clearCaches, clearProviderCaches, trimMemory, cancelPrefetch, providersOf, providersFresh, warmSwitch, cachedHomeRows, providerEnabled, activeProvider, normName, normId, dedupeProviders, providerOn,
  };
})();

// --- Settings: CS3 Plugins page ---
function openCs3Page() {
  const body = `<div class="pad">
    <div class="group">
      <button type="button" class="setting" id="tgAdult" role="switch" aria-checked="${adultOn()}">
        ${icon('info', 22)}
        <span class="flex">Adult content<small>Allow CS3 plugins to show adult-flagged titles.</small></span>
        <i class="switch${adultOn() ? ' yes' : ''}"></i>
      </button>
    </div>
    <h2 class="sub">Repositories</h2>
    <div class="group" id="cs3Repos"></div>
    <div style="display:flex;gap:10px;margin:14px 0;">
      <input id="cs3RepoUrl" type="url" placeholder="Repo URL (plugins.json / repo.json)" style="flex:1;min-width:0;padding:14px 16px;border-radius:12px;font-size:15px;border:1px solid rgba(255,255,255,.16);background:rgba(255,255,255,.06);color:#fff;">
      <button type="button" class="cta primary" id="cs3AddRepo" style="padding:0 22px;flex:none;">Add</button>
    </div>
    <button type="button" class="cta" id="cs3Refresh" style="width:100%;padding:0 20px;">Check updates</button>
    <h2 class="sub" id="cs3InstalledHead" hidden>Installed</h2>
    <div class="group" id="cs3InstalledList" hidden></div>
    <h2 class="sub" id="cs3AvailHead">Available</h2>
    <div class="group" id="cs3List"></div>
  </div>`;
  const layer = openPage('CS3 Plugins', body);
  const tgAdult = $('#tgAdult', layer);
  if (tgAdult) tgAdult.addEventListener('click', () => {
    const on = !adultOn();
    let ok = false;
    try { ok = !!native?.setAdultContent?.(on); } catch (_) {}
    if (!ok) {
      appLog('SETTINGS', 'adult content change fail');
      notify('Could not change Adult content'); return;
    }
    tgAdult.setAttribute('aria-checked', String(on));
    $('.switch', tgAdult).classList.toggle('yes', on);
    Cs3.clearCaches();
    if (typeof syncLiveCatalogs === 'function') syncLiveCatalogs({ reload: true, force: true });
    else loadHomeCatalogs(true);
    notify(on ? 'Adult content on' : 'Adult content off');
  });
  const renderRepos = () => {
    const box = $('#cs3Repos', layer);
    if (!box) return;
    const repos = Cs3.dedupeRepos(Cs3.state().repos);
    Cs3.state().repos = repos;
    box.innerHTML = repos.length ? repos.map((r, i) => `
      <div class="setting">${icon('link', 22)}
        <span class="flex"><span class="cs3RepoName">${html(r.name)}</span><small>${html(r.url)}</small></span>
        <button type="button" class="cta" style="padding:0 16px;flex:none;color:#ff6b6b;"
          data-cs3-remove-repo="${i}">Remove</button>
      </div>`).join('')
      : '<div class="setting"><span class="flex">No repository added<small>Add a CS3 repo URL below</small></span></div>';
    $$('[data-cs3-remove-repo]', box).forEach((b) => b.addEventListener('click', () => {
      const repo = repos[Number(b.dataset.cs3RemoveRepo)];
      if (!repo) return;
      const repoKey = Cs3.canonicalRepoUrl(repo.url);
      const others = new Set(repos.map((r) => Cs3.canonicalRepoUrl(r.url)).filter((u) => u !== repoKey));
      const gone = Cs3.dedupePlugins(Cs3.state().plugins).filter((p) => {
        const mine = Cs3.pluginRepos(p);
        return mine.includes(repoKey) && !mine.some((u) => others.has(u));
      }).length;
      const sheet = openSheet('Remove repository?', `
        <p style="font-size:14px;line-height:1.55;margin:2px 2px 0;">
          <strong>${html(repo.name)}</strong> will be removed${gone
            ? ` along with its ${gone} plugin${gone === 1 ? '' : 's'}`
            : ''}. Plugins also present in another repository will stay.</p>
        <div style="display:flex;gap:10px;margin-top:16px;">
          <button type="button" class="cta" id="cs3RepoCancel" style="flex:1;padding:0 16px;">Cancel</button>
          <button type="button" class="cta" id="cs3RepoConfirm" style="flex:1;padding:0 16px;color:#ff6b6b;">Remove</button>
        </div>`);
      $('#cs3RepoCancel', sheet)?.addEventListener('click', () => pop());
      $('#cs3RepoConfirm', sheet)?.addEventListener('click', async (e) => {
        e.currentTarget.disabled = true;
        e.currentTarget.textContent = 'Removing…';
        const n = await Cs3.removeRepo(repo.url);
        pop(true);
        notify('Repository removed' + (n ? ' · ' + n + ' plugin' + (n === 1 ? '' : 's') + ' removed' : ''));
        renderRepos(); renderList();
        if (typeof syncLiveCatalogs === 'function') syncLiveCatalogs({ reload: true, force: false });
        else loadHomeCatalogs(false);
      });
    }));
  };
  const renderList = () => {
    const instHead = $('#cs3InstalledHead', layer);
    const instBox = $('#cs3InstalledList', layer);
    const availHead = $('#cs3AvailHead', layer);
    const availBox = $('#cs3List', layer);
    if (!availBox) return;
    const plugins = Cs3.dedupePlugins(Cs3.state().plugins);
    Cs3.state().plugins = plugins;
    const installedList = plugins.filter((p) => p.installed);
    const availableList = plugins.filter((p) => !p.installed);
    const cs3Sub = document.getElementById('cs3SummarySub');
    if (cs3Sub) {
      const offCount = installedList.filter((p) => !Cs3.isPluginEnabled(p)).length;
      const repoCount = Cs3.dedupeRepos(Cs3.state().repos).length;
      cs3Sub.textContent = `${installedList.length} installed${offCount ? ` (${offCount} off)` : ''} · ${repoCount} repo${repoCount === 1 ? '' : 's'}`;
    }

    if (instHead && instBox) {
      const hasInst = installedList.length > 0;
      instHead.hidden = !hasInst;
      instBox.hidden = !hasInst;
      instHead.textContent = hasInst ? `Installed (${installedList.length})` : 'Installed';
      instBox.innerHTML = hasInst ? installedList.map((p) => {
        const isOn = Cs3.isPluginEnabled(p);
        const isAct = isOn && Cs3.normId(Cs3.state().active) === Cs3.normId(p.id);
        return `
        <div class="setting">
          ${p.iconUrl ? `<img src="${html(p.iconUrl)}" alt="" loading="lazy" decoding="async" style="width:40px;height:40px;border-radius:10px;object-fit:cover;flex:none;">` : icon('link', 22)}
          <span class="flex">${html(p.name)}<small>v${html(String(p.version))}${p.language ? ' · ' + html(p.language) : ''}${isAct ? ' · Active' + (Cs3.activeProvider() ? ' · ' + html(Cs3.activeProvider()) : '') : ''}</small></span>
        </div>
        <div style="display:flex;align-items:center;gap:10px;padding:0 0 15px 53px;">
          <button type="button" class="addonToggle" data-cs3-toggle="${html(p.id)}" role="switch" aria-checked="${isOn}" aria-label="Toggle ${html(p.name)}"><i class="switch${isOn ? ' yes' : ''}"></i></button>
          <button type="button" class="cta" style="padding:0 16px;flex:1;" data-cs3-settings="${html(p.id)}">Settings</button>
          <button type="button" class="cta" style="padding:0 16px;flex:1;" data-cs3-remove="${html(p.id)}">Remove</button>
        </div>`;
      }).join('') : '';
    }

    if (availHead) {
      availHead.textContent = availableList.length ? `Available (${availableList.length})` : 'Available';
    }
    availBox.innerHTML = availableList.length ? availableList.map((p) => `
      <div class="setting">
        ${p.iconUrl ? `<img src="${html(p.iconUrl)}" alt="" loading="lazy" decoding="async" style="width:40px;height:40px;border-radius:10px;object-fit:cover;flex:none;">` : icon('link', 22)}
        <span class="flex">${html(p.name)}<small>v${html(String(p.version))}${p.language ? ' · ' + html(p.language) : ''}</small></span>
        <button type="button" class="cta primary" style="padding:0 20px;flex:none;" data-cs3-install="${html(p.id)}">Install</button>
      </div>`).join('')
      : (plugins.length
          ? '<div class="setting"><span class="flex">All plugins installed<small>Installed plugins are listed above</small></span></div>'
          : '<div class="setting"><span class="flex">No plugins yet<small>Add a repository first</small></span></div>');

    $$('[data-cs3-install]', availBox).forEach((b) => b.addEventListener('click', async () => {
      const p = Cs3.state().plugins.find((x) => Cs3.normId(x.id) === Cs3.normId(b.dataset.cs3Install));
      if (!p || b.disabled) return;
      b.textContent = 'Installing…'; b.disabled = true;
      try {
        await Cs3.installPlugin(p);
        notify(p.name + ' installed');
        if (typeof syncLiveCatalogs === 'function') syncLiveCatalogs({ reload: true, force: false });
        else loadHomeCatalogs(false);
      }
      catch (e) { notify(e.message); }
      renderList();
    }));
    const bindInst = instBox || layer;
    $$('[data-cs3-toggle]', bindInst).forEach((b) => b.addEventListener('click', () => {
      const p = Cs3.state().plugins.find((x) => Cs3.normId(x.id) === Cs3.normId(b.dataset.cs3Toggle));
      if (!p) return;
      const wasOn = Cs3.isPluginEnabled(p);
      p.enabled = !wasOn;
      appLog('CS3', 'plugin ' + p.name + ' enabled=' + p.enabled);
      const firstMainProv = (pl) => {
        const all = Cs3.dedupeProviders(pl?.providers);
        const en = all.filter((x) => Cs3.providerOn(pl, x.name));
        return (en.find((x) => x.hasMainPage) || en[0])?.name || '';
      };
      if (!p.enabled && Cs3.normId(Cs3.state().active) === Cs3.normId(p.id)) {
        const next = Cs3.installed().find((pl) => firstMainProv(pl)) || Cs3.installed()[0] || null;
        Cs3.state().active = next ? next.id : '';
        Cs3.state().activeProvider = next ? firstMainProv(next) : '';
      } else if (p.enabled && !Cs3.state().active) {
        Cs3.state().active = p.id;
        Cs3.state().activeProvider = firstMainProv(p);
      }
      save(); Cs3.clearCaches(); renderList();
      if (typeof syncLiveCatalogs === 'function') syncLiveCatalogs({ reload: true, force: !!p.enabled });
      else loadHomeCatalogs(false);
    }));
    $$('[data-cs3-remove]', bindInst).forEach((b) => b.addEventListener('click', async () => {
      const p = Cs3.state().plugins.find((x) => Cs3.normId(x.id) === Cs3.normId(b.dataset.cs3Remove));
      if (!p) return;
      await Cs3.removePlugin(p); notify(p.name + ' removed'); renderList();
      if (typeof syncLiveCatalogs === 'function') syncLiveCatalogs({ reload: true, force: false });
      else loadHomeCatalogs(false);
    }));
    $$('[data-cs3-settings]', bindInst).forEach((b) => b.addEventListener('click', () => {
      const p = Cs3.state().plugins.find((x) => Cs3.normId(x.id) === Cs3.normId(b.dataset.cs3Settings));
      if (p) openCs3PluginSettings(p);
    }));
  };
  renderRepos();
  renderList();
  window.__refreshCs3Page = () => {
    if (!layer.isConnected) { window.__refreshCs3Page = null; return; }
    renderList();
  };
  Cs3.refreshReposIfStale().then((changed) => {
    if (changed) { renderRepos(); renderList(); }
  }).catch(() => {});
  $('#cs3AddRepo', layer)?.addEventListener('click', async (e) => {
    // Capture before await: e.currentTarget is null once the
    // handler yields (app log 2026-12-25 09:21:03 unhandled
    // "Cannot set properties of null (setting 'disabled')").
    const btn = e.currentTarget;
    const input = $('#cs3RepoUrl', layer);
    const url = input.value.trim();
    if (!url || btn.disabled) return;
    btn.disabled = true;
    btn.textContent = 'Adding…';
    notify('Adding repo…');
    try {
      const n = await Cs3.addRepo(url);
      notify(n + ' plugins found');
      input.value = '';
      // Refresh in place: closing and reopening the whole
      // page replayed the page animation and re-rendered
      // every plugin row, which read as add delay.
      renderRepos(); renderList();
    } catch (err) { notify(err.message); }
    btn.disabled = false;
    btn.textContent = 'Add';
  });
  $('#cs3Refresh', layer)?.addEventListener('click', async () => {
    appLog('CS3', 'check updates start');
    notify('Checking updates…');
    await Cs3.refreshRepos();
    // Update only if there is a new version (addon refresh
    // rule), all at once instead of one download at a time.
    await Promise.allSettled(Cs3.state().plugins
      .filter((x) => x.installed && Number(x.version) > Number(x.installedVersion || 0))
      .map((p) => Cs3.installPlugin(p)));
    Cs3.clearCaches();
    appLog('CS3', 'check updates done');
    notify('Updated'); renderRepos(); renderList();
    if (typeof syncLiveCatalogs === 'function') syncLiveCatalogs({ reload: true, force: true });
    else loadHomeCatalogs(false);
  });
}

// --- Plugin Settings: provider on/off + own settings ---
// One plugin can carry two providers (Vega = Rog + Vega);
// each provider gets its own switch here (KING 2026-12-23).
async function openCs3PluginSettings(p) {
  const livePlugin = () =>
    Cs3.state().plugins.find((x) => Cs3.normId(x.id) === Cs3.normId(p.id)) || p;
  const layer = openSheet(p.name + ' Settings', `
    <h2 class="sub">Providers</h2>
    <div class="group" id="cs3ProvList">
      <div class="setting"><span class="flex">Loading providers…</span></div>
    </div>
    <p style="font-size:12px;line-height:1.5;opacity:.65;margin:10px 2px 0;">
      An off provider will not appear in catalog, search or sources.</p>
    <button type="button" class="cta" id="cs3OwnSettings"
      style="width:100%;padding:0 20px;margin-top:14px;">Plugin settings</button>`);
  let providers = Cs3.dedupeProviders(livePlugin().providers || []);
  const render = () => {
    const cur = livePlugin();
    const box = $('#cs3ProvList', layer);
    if (!box) return;
    providers = Cs3.dedupeProviders(providers);
    box.innerHTML = providers.length ? providers.map((prov, i) => {
      const on = Cs3.providerOn(cur, prov.name);
      return `<div class="setting">
        <span class="flex">${html(prov.name)}<small>${on ? 'On' : 'Off'}</small></span>
        <button type="button" class="addonToggle" data-cs3-prov="${i}" role="switch"
          aria-checked="${on}" aria-label="Toggle ${html(prov.name)}">
          <i class="switch${on ? ' yes' : ''}"></i></button>
      </div>`;
    }).join('')
      : '<div class="setting"><span class="flex">No providers found</span></div>';
    $$('[data-cs3-prov]', box).forEach((b) => b.addEventListener('click', () => {
      const curP = livePlugin();
      const prov = providers[Number(b.dataset.cs3Prov)];
      if (!prov) return;
      if (!Array.isArray(curP.disabledProviders)) curP.disabledProviders = [];
      const pNorm = Cs3.normName(prov.name);
      const wasOn = Cs3.providerOn(curP, prov.name);
      curP.disabledProviders = wasOn
        ? [...new Set([...curP.disabledProviders.filter((n) => Cs3.normName(n) !== pNorm), prov.name])]
        : curP.disabledProviders.filter((n) => Cs3.normName(n) !== pNorm);
      if (Cs3.normId(Cs3.state().active) === Cs3.normId(curP.id) &&
          Cs3.normName(Cs3.activeProvider()) === pNorm && wasOn) {
        const nextOnCur = providers.find((x) => x.hasMainPage && Cs3.providerOn(curP, x.name));
        if (nextOnCur) {
          Cs3.state().activeProvider = nextOnCur.name;
        } else {
          // No enabled main-page provider left on this plugin: hand active to another enabled plugin.
          const pickFrom = (pl) => {
            const en = Cs3.dedupeProviders(pl?.providers).filter((x) => Cs3.providerOn(pl, x.name));
            return en.find((x) => x.hasMainPage)?.name || '';
          };
          const other = Cs3.installed().find((pl) =>
            Cs3.normId(pl.id) !== Cs3.normId(curP.id) && pickFrom(pl));
          Cs3.state().active = other ? other.id : '';
          Cs3.state().activeProvider = other ? pickFrom(other) : '';
        }
      }
      appLog('CS3', 'provider ' + curP.name + '/' + prov.name + ' on=' + !wasOn);
      save(); Cs3.clearProviderCaches(curP, prov.name);
      render();
      try { window.__refreshCs3Page?.(); } catch (_) {}
      if (typeof syncLiveCatalogs === 'function') syncLiveCatalogs({ reload: true, force: !wasOn });
      else loadHomeCatalogs(false);
    }));
  };
  render();
  // Attach before the providers fetch: the button used to
  // stay dead until that native call returned (plugin load
  // can take seconds), so tapping Plugin settings did
  // nothing (KING 2026-12-26).
  $('#cs3OwnSettings', layer)?.addEventListener('click', async () => {
    const curP = livePlugin();
    const r = await Cs3.call({ op: 'settings', id: curP.id, name: curP.name });
    appLog('CS3', 'plugin own settings ' + curP.name + ' ok=' + !!r.ok);
    if (!r.ok) notify(r.error || 'No plugin settings');
  });
  providers = await Cs3.providersOf(livePlugin(), true, true).catch(() => providers);
  if (layer.isConnected) render();
}

// --- Home button long press: provider switch list (no button) ---
// One entry per enabled provider (KING 2026-12-23): a plugin
// with three providers shows all three entries, not one
// plugin row. Picking a provider makes the home catalog
// that provider's alone.
async function openCs3Switch() {
  if ($('#cs3SwitchList')) return;
  const allInst = Cs3.allInstalled();
  if (!allInst.length) { notify('No CS3 plugin installed — add one from Settings'); return; }
  const initialEnabled = Cs3.installed();
  if (!initialEnabled.length) { notify('No CS3 plugin enabled — turn one on in Settings'); return; }
  const layer = openSheet('CS3 Plugin',
    '<div class="group" id="cs3SwitchList"></div>');
  const box = $('#cs3SwitchList', layer);
  if (!box) return;
  // Paint the saved provider list immediately and always refresh from live
  // state (never a stale snapshot); lastSig starts null so emptying the list
  // always clears stale rows instead of matching ''.
  let lastSig = null;
  const render = () => {
    const livePlugins = Cs3.installed();
    const entries = [];
    const seenEntry = new Set();
    const pushEntry = (p, prov) => {
      const pn = prov ? Cs3.normName(prov.name) : '';
      const keys = [
        Cs3.normId(p.id) + '|' + pn,
        Cs3.normName(p.name) + '|' + pn,
      ];
      if (keys.some((k) => seenEntry.has(k))) return;
      keys.forEach((k) => seenEntry.add(k));
      entries.push({ p, prov });
    };
    for (const p of livePlugins) {
      if (!p.installed || !Cs3.isPluginEnabled(p)) continue;
      const allProvs = Cs3.dedupeProviders(p.providers);
      const enabled = allProvs.filter((x) => Cs3.providerOn(p, x.name));
      const hasAnyMain = allProvs.some((x) => x.hasMainPage);
      const main = enabled.filter((x) => x.hasMainPage);
      // If the plugin has main-page providers and all of them are off, do not
      // leak search-only providers into the home switch list.
      const list = hasAnyMain ? main : enabled;
      if (list.length) {
        for (const prov of list) pushEntry(p, prov);
      } else if (!allProvs.length && !Cs3.providersFresh(p)) {
        // Providers not loaded yet for an enabled plugin: keep placeholder row until loaded.
        pushEntry(p, null);
      }
    }
    const actP = Cs3.activePlugin();
    const actId = Cs3.normId(actP ? actP.id : Cs3.state().active);
    const actProv = Cs3.normName(Cs3.activeProvider());
    const sig = entries.map(({ p, prov }) =>
      Cs3.normId(p.id) + '|' + (prov ? Cs3.normName(prov.name) : '') + '|' +
      (actId === Cs3.normId(p.id) && actProv === (prov ? Cs3.normName(prov.name) : '') ? '1' : '0')
    ).join(';');
    if (sig === lastSig) return;
    lastSig = sig;
    if (!entries.length) {
      box.innerHTML = '<div class="setting"><span class="flex">No enabled CS3 providers<small>Turn on a plugin or provider in Settings</small></span></div>';
      return;
    }
    box.innerHTML = entries.map(({ p, prov }) => {
      const title = prov ? prov.name : p.name;
      const sub = prov && Cs3.normName(prov.name) !== Cs3.normName(p.name) ? p.name : '';
      const on = actId === Cs3.normId(p.id) && actProv === (prov ? Cs3.normName(prov.name) : '');
      return `<button type="button" class="setting" data-cs3-pick="${html(p.id)}" data-cs3-provider="${html(prov ? prov.name : '')}"><span class="flex">${html(title)}${sub ? `<small>${html(sub)}</small>` : ''}</span>${on ? '<strong>✓</strong>' : ''}</button>`;
    }).join('');
    $$('[data-cs3-pick]', box).forEach((b) => b.addEventListener('click', () => {
      const pickId = b.dataset.cs3Pick;
      const pickProv = b.dataset.cs3Provider || '';
      const target = Cs3.installed().find((x) => Cs3.normId(x.id) === Cs3.normId(pickId));
      if (!target || (pickProv && !Cs3.providerOn(target, pickProv))) {
        notify('Plugin or provider is turned off');
        render();
        return;
      }
      const same = Cs3.normId(Cs3.state().active) === Cs3.normId(pickId) &&
        Cs3.normName(Cs3.activeProvider()) === Cs3.normName(pickProv);
      pop(true);
      if (same) {
        if (tab !== 'home') { tab = 'home'; renderDock(); renderHomeShell(false); }
        return;
      }
      Cs3.state().active = target.id;
      Cs3.state().activeProvider = pickProv;
      appLog('CS3', 'home pick ' + target.id + '/' + (pickProv || 'all'));
      save();
      switchCs3Home();
    }));
  };
  render();
  window.__refreshCs3Switch = () => {
    if (!layer.isConnected) { window.__refreshCs3Switch = null; return; }
    render();
  };
  const stale = Cs3.installed().filter((p) => !Cs3.providersFresh(p));
  if (stale.length) {
    Promise.all(stale.map((p) => Cs3.providersOf(p, true).catch(() => [])))
      .then(() => { if (layer.isConnected) render(); });
  }
}

// --- CS3 play: same rules as addons ---
// Tap = direct fastest play (no link box), long press/manual
// = link box. CW/resume = last link first, outside the cap.
async function cs3Play(detail, data, title, playKey, manual, refreshDetail = null) {
  let curDetail = detail;
  let curData = data;
  const fetchEntries = async (force, onPartial, onError, signal, onProgress) => {
    // Refresh must reload the detail too: links fetched from
    // a stale detail's episode data stay stale however often
    // the link box refreshes.
    if (force && refreshDetail) {
      const fresh = await refreshDetail().catch(() => null);
      if (fresh && fresh.detail) { curDetail = fresh.detail; curData = fresh.data; }
    }
    return Cs3.mergedEntries(curDetail, curData, title, playKey, force, onPartial, onError, signal, onProgress);
  };
  if (manual) {
    // Source total starts with every installed CS3 plugin;
    // eligible addons join the total when the IMDb match
    // lands (addonEntries reports them).
    await openEntriesPicker(title, playKey, fetchEntries, Cs3.installed().length);
    return;
  }
  if (streamSheetOpen() || $('.layer.playLoading')) return;
  const sheetLayer = makePlayLoading(title, playKey);
  // Addon and CS3 fetch in parallel and land progressively:
  // pick after a short grace once a playable link is in,
  // capped, instead of waiting for the slowest side
  // (KING 2026-12-23).
  const entries = [];
  let fetchError = null;
  let fetchDone = false;
  const startedAt = Date.now();
  let firstPickableAt = 0;
  const merged = Cs3.mergedEntries(detail, data, title, playKey, false,
    (fresh) => { entries.push(...fresh); })
    .then((all) => {
      for (const e of all || []) if (!entries.includes(e)) entries.push(e);
    })
    .catch((e) => { fetchError = e; })
    .finally(() => { fetchDone = true; });
  // Same grace-clock rule as addon auto-play: a wrong-episode
  // or CAM link must not start the clock, or the pick runs
  // before the right links land (that fix existed only on
  // the Stremio side).
  const epReq = playKeyEpisode(playKey);
  const hasPickable = () => entries.some((e) => {
    const st = e.stream;
    if (!st?.url || !/^https?:\/\//i.test(st.url) || isLandingPageUrl(st.url)) return false;
    if (epReq && episodeMismatch(st, epReq.season, epReq.episode)) return false;
    if (isCamStream(st)) return false;
    return true;
  });
  await Promise.race([
    merged,
    new Promise((r) => setTimeout(r, 20000)),
    (async () => {
      while (!fetchDone) {
        if (hasPickable()) {
          if (!firstPickableAt) firstPickableAt = Date.now();
          if (Date.now() - firstPickableAt >= 1800) return;
          if (Date.now() - startedAt >= 8000) return;
        }
        await new Promise((r) => setTimeout(r, 200));
      }
    })(),
  ]);
  if (!entries.length && fetchError) {
    sheetLayer.remove();
    notify(fetchError.message || 'No sources found');
    return;
  }
  if (!sheetLayer.isConnected) return;
  if (!entries.length) {
    sheetLayer.remove();
    notify('No sources found');
    return;
  }
  await pickFastestAndLaunch(entries, sheetLayer, playKey, Promise.resolve(), () =>
    openEntriesPicker(title, playKey, fetchEntries, Cs3.installed().length));
}

function cs3EpisodeId(e) { return 's' + (e.season ?? 1) + 'e' + (e.episode || 0); }

function rememberCs3Episodes(item, detail) {
  if (!detail.episodes?.length) return;
  const baseKey = item.type + ':' + item.id;
  seriesEpisodesMap.set(baseKey, {
    seriesId: item.id,
    seriesName: detail.name,
    background: detail.background || detail.poster || item.background || '',
    poster: detail.poster || item.poster || '',
    videos: detail.episodes.map((e) => ({
      id: cs3EpisodeId(e),
      season: e.season ?? 1,
      episode: e.episode || 0,
      title: e.name || '',
      overview: e.description || '',
      thumbnail: e.poster || '',
      cs3Data: e.data,
    })),
    cs3: {
      pluginId: detail.plugin.id,
      pluginName: detail.plugin.name,
      provider: detail.provider,
      imdbId: detail.imdbId || '',
      episodes: Object.fromEntries(detail.episodes.map((e) => [cs3EpisodeId(e), e.data])),
    },
  });
  // Match can land after launch payload is built; keep the
  // cached imdbId fresh so player episode switch also gets
  // Stremio addon links (cross both ways, KING 2026-12-23).
  if (detail.metaPromise && !detail.imdbId) {
    detail.metaPromise.then(() => {
      const cached = seriesEpisodesMap.get(item.type + ':' + item.id);
      if (cached?.cs3 && detail.imdbId) cached.cs3.imdbId = detail.imdbId;
    }).catch(() => {});
  }
}

// Hero/details Play (tap direct, long press manual) — in a series,
// the last played episode, otherwise the first (addon resolve rule).
async function playTitleCs3(key, manual) {
  const item = getItem(key);
  if (!item) return;
  let detail;
  try { detail = await Cs3.loadDetail(item); }
  catch (e) { notify(e.message); return; }
  rememberCs3Episodes(item, detail);
  if (detail.episodes?.length) {
    const baseKey = item.type + ':' + item.id;
    const lastEpId = getLastPlayedEpisodeId(baseKey);
    const sorted = [...detail.episodes].sort((a, b) =>
      ((a.season ?? 1) - (b.season ?? 1)) || ((a.episode || 0) - (b.episode || 0)));
    const ep = sorted.find((e) => cs3EpisodeId(e) === lastEpId) ||
      sorted.find((e) => (e.season ?? 1) > 0) || sorted[0];
    const title = detail.name + ' · S' + (ep.season ?? 1) + ' E' + (ep.episode || 0);
    const epId = cs3EpisodeId(ep);
    await cs3Play(detail, ep.data, title, baseKey + '|' + epId, manual, async () => {
      const fresh = await Cs3.loadDetail(item, true);
      rememberCs3Episodes(item, fresh);
      const fep = (fresh.episodes || []).find((e) => cs3EpisodeId(e) === epId);
      return fep ? { detail: fresh, data: fep.data } : null;
    });
  } else {
    await cs3Play(detail, detail.data, detail.name, key, manual, async () => {
      const fresh = await Cs3.loadDetail(item, true);
      rememberCs3Episodes(item, fresh);
      return { detail: fresh, data: fresh.data };
    });
  }
}

// CW tap/manual: same episode, last link first (shared pick).
async function playContinueCs3(pk, manual) {
  const baseKey = pk.includes('|') ? pk.split('|')[0] : pk;
  const item = getItem(baseKey);
  if (!item) return;
  let detail;
  try { detail = await Cs3.loadDetail(item); }
  catch (e) { notify(e.message); return; }
  rememberCs3Episodes(item, detail);
  const v = progressMap[pk] || {};
  if (pk.includes('|') && detail.episodes?.length) {
    const epId = pk.split('|')[1];
    const ep = detail.episodes.find((e) => cs3EpisodeId(e) === epId);
    // CW episode gone from the provider list: say so instead
    // of silently playing episode 1 under the old playKey
    // (progress then recorded on the wrong episode).
    if (!ep) { notify('Episode not found'); return; }
    const title = v.title || (detail.name + ' · S' + (ep.season ?? 1) + ' E' + (ep.episode || 0));
    await cs3Play(detail, ep.data, title, pk, manual, async () => {
      const fresh = await Cs3.loadDetail(item, true);
      rememberCs3Episodes(item, fresh);
      const fep = (fresh.episodes || []).find((e) => cs3EpisodeId(e) === epId);
      return fep ? { detail: fresh, data: fep.data } : null;
    });
  } else {
    await cs3Play(detail, detail.data, v.title || detail.name, pk, manual, async () => {
      const fresh = await Cs3.loadDetail(item, true);
      rememberCs3Episodes(item, fresh);
      return { detail: fresh, data: fresh.data };
    });
  }
}

// --- CS3 details: exactly like the Stremio details page ---
// Same artTop/logo/meta/Play/action-bar/tabs. If a match is found,
// poster/background/logo/cast/rating come from there; if not,
// the same UI from plugin data. Sources/episodes from CS3 only.
function cs3DetailMeta(item, detail) {
  const eps = detail?.episodes || [];
  return {
    id: item.id,
    type: eps.length ? 'series' : item.type,
    name: detail?.name || item.name,
    poster: normalizeImgUrl(detail?.poster) || normalizeImgUrl(item.poster),
    background: normalizeImgUrl(detail?.background) || normalizeImgUrl(detail?.poster) || normalizeImgUrl(item.background) || normalizeImgUrl(item.poster),
    logo: detail?.logo || item.logo ||
      (detail?.imdbId ? 'https://images.metahub.space/logo/medium/' + detail.imdbId + '/img' : ''),
    description: detail?.plot || item.description || '',
    releaseInfo: detail?.year ? String(detail.year) : '',
    runtime: detail?.runtime || (detail?.duration ? detail.duration + ' min' : ''),
    imdbRating: detail?.rating || '',
    genres: detail?.tags?.length ? detail.tags : (item.genres || []),
    cast: detail?.cast || [],
    director: detail?.director || [],
    writer: detail?.writer || [],
    country: detail?.country || '',
    imdbId: detail?.imdbId || '',
    cs3Provider: detail?.provider || item.cs3Provider || '',
    recommendations: detail?.recommendations || [],
    videos: eps.map((e) => ({
      id: cs3EpisodeId(e),
      season: e.season ?? 1,
      episode: e.episode || 0,
      title: e.name || '',
      overview: e.description || '',
      thumbnail: normalizeImgUrl(e.poster),
    })),
  };
}

async function playCs3EpisodeByKey(epKey, manual) {
  const baseKey = epKey.includes('|') ? epKey.split('|')[0] : epKey;
  const item = getItem(baseKey);
  if (!item) return;
  let detail;
  try { detail = await Cs3.loadDetail(item); }
  catch (e) { notify(e.message); return; }
  rememberCs3Episodes(item, detail);
  const epId = epKey.split('|')[1] || '';
  const ep = (detail.episodes || []).find((e) => cs3EpisodeId(e) === epId);
  if (!ep) { notify('Episode not found'); return; }
  const title = detail.name + ' · S' + (ep.season ?? 1) + ' E' + (ep.episode || 0);
  await cs3Play(detail, ep.data, title, epKey, manual, async () => {
    const fresh = await Cs3.loadDetail(item, true);
    rememberCs3Episodes(item, fresh);
    const fep = (fresh.episodes || []).find((e) => cs3EpisodeId(e) === epId);
    return fep ? { detail: fresh, data: fep.data } : null;
  });
}

async function openCs3Detail(key, opts = {}) {
  const item = getItem(key);
  if (!item) return;
  if (!S.pauseHistory) {
    if (!Array.isArray(S.history)) S.history = [];
    S.history = [item.name, ...S.history.filter((h) => h !== item.name)].slice(0, 30);
    saveSoon();
  }
  const saved = isSaved(key);
  const liked = isLiked(key);
  const watched = isWatched(key);
  let currentMeta = Object.assign(cs3DetailMeta(item, null), { _pending: true });
  // Cached match paints in the first frame: logo/background/
  // rating/cast must not wait for the native plugin load
  // when the metadata is already on the phone.
  try {
    const cm = Stremio.cachedMeta(item.type, item.id, item.name,
      { strict: true, year: Number(item.year) ||
        Number(String(item.releaseInfo || '').slice(0, 4)) ||
        Stremio.yearHint(item.name) });
    if (cm) {
      currentMeta = {
        ...currentMeta,
        poster: cm.poster || currentMeta.poster,
        background: cm.background || currentMeta.background,
        logo: cm.logo || currentMeta.logo,
        description: cm.description || currentMeta.description,
        releaseInfo: cm.releaseInfo || currentMeta.releaseInfo,
        runtime: cm.runtime || currentMeta.runtime,
        imdbRating: cm.imdbRating || currentMeta.imdbRating,
        genres: cm.genres?.length ? cm.genres : (cm.genre?.length ? cm.genre : currentMeta.genres),
        cast: cm.cast?.length ? cm.cast : currentMeta.cast,
        director: cm.director?.length ? cm.director : currentMeta.director,
        writer: cm.writer?.length ? cm.writer : currentMeta.writer,
        country: cm.country || currentMeta.country,
        imdbId: cm.imdbId || (/^tt\d+$/.test(String(cm.id)) ? String(cm.id) : currentMeta.imdbId),
      };
    }
  } catch (_) {}
  let isSeries = item.type === 'series';
  let activeTab = isSeries ? 'episodes' : 'similar';
  const { src: cover, imdb: coverImdb, fallbacks: coverFb } = resolveInitialImg(currentMeta.background, [currentMeta.poster, item.poster], currentMeta.imdbId, 'bg');
  const genreText = currentMeta.genres.length
    ? currentMeta.genres.slice(0, 4).map(html).join(' &bull; ')
    : (isSeries ? 'TV Series' : 'Movie');

  const layer = document.createElement('section');
  layer.className = 'layer detail';
  layer.dataset.detailKey = key;
  layer.innerHTML = `<div class="dtFloating">
      ${tool('back', 'closeLayer', 'Back', '', 'dtBack', 24)}
    </div>
    <div class="scroll">
      <div class="artTop">
        ${cover ? `<img alt="" fetchpriority="high" decoding="async" data-img-kind="bg" ${coverImdb ? `data-imdb="${html(coverImdb)}"` : ''}${imgFbAttr(coverFb)} src="${html(cover)}">` : ''}
        <div class="vignette"></div>
        <div class="dtTitleWrap">
          ${currentMeta.logo ? `<img class="dtLogo" alt="${html(item.name)}" data-title="${html(item.name)}" fetchpriority="high" decoding="async" data-img-kind="logo" src="${html(currentMeta.logo)}">` : `<h1 class="dtTitle">${html(item.name)}</h1>`}
        </div>
      </div>
      <div class="dtInfo">
        <div class="dtMetaLine" id="dtMetaLine">${formatMetaRow(currentMeta)}</div>
        <p class="dtGenreText" id="dtGenreText">${genreText}</p>
        ${btn('playTitle', 'Play', icon('play', 20, true) + '<span>Play</span>', 'dtPlayBtn', key)}
        <p class="dtOverview" id="dtDesc">${html(currentMeta.description || 'Loading details…')}</p>
        <div id="dtCreditsBox">${[
          currentMeta.cast.length ? `<div class="dtCredits"><b>Cast</b>${html(currentMeta.cast.slice(0, 6).join(', '))}</div>` : '',
          currentMeta.director.length ? `<div class="dtCredits"><b>Directed by</b>${html(currentMeta.director.slice(0, 3).join(', '))}</div>` : '',
        ].join('')}</div>
        <div class="dtActionBar">
          ${btn('toggleSave', 'My List', icon(saved ? 'tick' : 'plus', 25) + '<span>My List</span>', 'dtActBtn' + (saved ? ' on' : ''), key)}
          ${btn('toggleLike', 'Like', icon('like', 24, liked) + '<span>Like</span>', 'dtActBtn' + (liked ? ' on' : ''), key)}
          ${btn('toggleWatched', 'Mark watched', icon('seen', 25, watched) + '<span>' + (watched ? 'Watched' : 'Mark watched') + '</span>', 'dtActBtn' + (watched ? ' on' : ''), key)}
          ${btn('shareTitle', 'Share', icon('share', 23) + '<span>Share</span>', 'dtActBtn', key)}
        </div>
      </div>
      <div class="dtTabs" id="dtTabs"></div>
      <div class="dtTabPane" id="dtTabPane"></div>
    </div>`;
  $('#layers').appendChild(layer);

  const renderTabs = () => {
    const tabs = $('#dtTabs', layer);
    if (!tabs) return;
    const tabSig = (isSeries ? 's' : 'm') + activeTab;
    if (tabs.dataset.sig === tabSig && tabs.innerHTML) return;
    tabs.dataset.sig = tabSig;
    tabs.innerHTML = `
      ${isSeries ? `<button type="button" class="dtTabBtn${activeTab === 'episodes' ? ' on' : ''}" data-dtab="episodes">Episodes</button>` : ''}
      <button type="button" class="dtTabBtn${activeTab === 'similar' ? ' on' : ''}" data-dtab="similar">More Like This</button>
      <button type="button" class="dtTabBtn${activeTab === 'details' ? ' on' : ''}" data-dtab="details">Details</button>`;
    $$('.dtTabBtn', tabs).forEach((tb) => {
      tb.addEventListener('click', () => {
        activeTab = tb.dataset.dtab;
        renderDetailTab(layer, currentMeta, activeTab);
      });
    });
  };
  renderTabs();
  renderDetailTab(layer, currentMeta, activeTab);

  // Early meta paint: the match paints logo/background/meta
  // as soon as it lands, even while the native plugin load
  // is still running. Without this subscriber the logo only
  // appeared after the whole load finished (or never, when
  // the load was slow/failed).
  let detail = null;
  let applyDetailFn = null;
  const paintMetaEarly = (meta) => {
    if (!layer.isConnected || !meta) return;
    if (meta._clearMeta) {
      // Wrong-type early match was overturned: drop its art/
      // logo/meta back to the plugin item before rematching.
      currentMeta = cs3DetailMeta(item, null);
      const bg0 = $('.artTop > img:first-child', layer);
      if (bg0 && currentMeta.background) {
        setImgSrc(bg0, normalizeImgUrl(currentMeta.background),
          [normalizeImgUrl(currentMeta.poster)].filter(Boolean), currentMeta.imdbId);
      }
      swapDetailTitle(layer, '', item.name);
      const ml0 = $('#dtMetaLine', layer);
      if (ml0) fadeSwapDetailContent(ml0, formatMetaRow(currentMeta), true);
      const desc0 = $('#dtDesc', layer);
      if (desc0) {
        fadeSwapDetailContent(desc0,
          currentMeta.description || 'Loading details…');
      }
      const credits0 = $('#dtCreditsBox', layer);
      if (credits0) fadeSwapDetailContent(credits0, '', true);
      return;
    }
    const imdbId = meta.imdbId || (/^tt\d+$/.test(String(meta.id)) ? String(meta.id) : currentMeta.imdbId);
    currentMeta = {
      ...currentMeta,
      poster: meta.poster || currentMeta.poster,
      background: meta.background || currentMeta.background,
      logo: meta.logo || currentMeta.logo ||
        (imdbId ? 'https://images.metahub.space/logo/medium/' + imdbId + '/img' : ''),
      description: meta.description || currentMeta.description,
      releaseInfo: meta.releaseInfo || currentMeta.releaseInfo,
      runtime: meta.runtime || currentMeta.runtime,
      imdbRating: meta.imdbRating || currentMeta.imdbRating,
      genres: meta.genres?.length ? meta.genres : (meta.genre?.length ? meta.genre : currentMeta.genres),
      cast: meta.cast?.length ? meta.cast : currentMeta.cast,
      director: meta.director?.length ? meta.director : currentMeta.director,
      writer: meta.writer?.length ? meta.writer : currentMeta.writer,
      country: meta.country || currentMeta.country,
      imdbId,
    };
    const bgImg = $('.artTop > img:first-child', layer);
    if (bgImg && currentMeta.background && bgImg.getAttribute('src') !== currentMeta.background) {
      setImgSrc(bgImg, normalizeImgUrl(currentMeta.background),
        [normalizeImgUrl(currentMeta.poster)].filter(Boolean), imdbId);
    }
    if (currentMeta.logo) {
      swapDetailTitle(layer, currentMeta.logo, item.name);
    }
    const ml = $('#dtMetaLine', layer);
    if (ml) fadeSwapDetailContent(ml, formatMetaRow(currentMeta), true);
    const gt = $('#dtGenreText', layer);
    if (gt && currentMeta.genres.length) {
      fadeSwapDetailContent(gt,
        currentMeta.genres.slice(0, 4).map(html).join(' &bull; '), true);
    }
    const descEl = $('#dtDesc', layer);
    if (descEl && currentMeta.description) {
      fadeSwapDetailContent(descEl, currentMeta.description);
    }
    const credits = $('#dtCreditsBox', layer);
    if (credits && (currentMeta.cast.length || currentMeta.director.length)) {
      fadeSwapDetailContent(credits, [
        currentMeta.cast.length ? `<div class="dtCredits"><b>Cast</b>${html(currentMeta.cast.slice(0, 6).join(', '))}</div>` : '',
        currentMeta.director.length ? `<div class="dtCredits"><b>Directed by</b>${html(currentMeta.director.slice(0, 3).join(', '))}</div>` : '',
      ].join(''), true);
    }
    // Meta that lands after the plugin detail (settled /
    // cross-fill / seasons partials) also carries episode
    // thumb/title/overview fill: re-apply the detail now
    // instead of waiting for the whole meta promise.
    if (detail && applyDetailFn) applyDetailFn();
  };
  try { detail = await Cs3.loadDetail(item, false, paintMetaEarly,
    { cacheOnly: !!opts.fromPlayer }); }
  catch (e) {
    if (!layer.isConnected) return;
    currentMeta._pending = false;
    const d0 = $('#dtDesc', layer);
    if (d0) {
      fadeSwapDetailContent(d0,
        e.message || 'Details not available for this title yet.');
    }
    renderDetailTab(layer, currentMeta, activeTab);
    return;
  }
  if (!layer.isConnected) return;
  const applyDetail = () => {
  const earlyLogo = currentMeta.logo;
  const earlyBg = currentMeta.background;
  currentMeta = cs3DetailMeta(item, detail);
  if (!currentMeta.logo && earlyLogo) currentMeta.logo = earlyLogo;
  if (!currentMeta.background && earlyBg) currentMeta.background = earlyBg;
  isSeries = currentMeta.type === 'series';
  if (isSeries && activeTab === 'similar' && !detail.recommendations?.length) {
    activeTab = 'episodes';
  }
  rememberItem({
    ...currentMeta,
    cs3Plugin: item.cs3Plugin,
    cs3Provider: item.cs3Provider,
    cs3Url: item.cs3Url,
  });
  rememberCs3Episodes(item, detail);

  const { src: bg, imdb: bgImdb, fallbacks: bgFb } = resolveInitialImg(
    currentMeta.background, [currentMeta.poster, item.poster], currentMeta.imdbId, 'bg');
  if (bg) {
    let topImg = $('.artTop > img:first-child', layer);
    if (!topImg) {
      topImg = document.createElement('img');
      topImg.alt = '';
      topImg.dataset.imgKind = 'bg';
      $('.artTop', layer)?.prepend(topImg);
    }
    if (topImg && topImg.getAttribute('src') !== bg) {
      setImgSrc(topImg, bg, bgFb, bgImdb);
    }
  }
  if (currentMeta.logo) {
    swapDetailTitle(layer, currentMeta.logo, currentMeta.name);
  } else {
    swapDetailTitle(layer, '', currentMeta.name);
  }
  const ml = $('#dtMetaLine', layer);
  if (ml) fadeSwapDetailContent(ml, formatMetaRow(currentMeta), true);
  const gt = $('#dtGenreText', layer);
  if (gt && currentMeta.genres.length) {
    const gHtml = currentMeta.genres.slice(0, 4).map(html).join(' &bull; ');
    fadeSwapDetailContent(gt, gHtml, true);
  }
  const descEl = $('#dtDesc', layer);
  const descText = currentMeta.description || 'No description available.';
  if (descEl) fadeSwapDetailContent(descEl, descText);
  const credits = $('#dtCreditsBox', layer);
  if (credits) {
    const cast = currentMeta.cast.slice(0, 6).join(', ');
    const dirs = currentMeta.director.slice(0, 3).join(', ');
    const creditsHtml = [
      cast ? `<div class="dtCredits"><b>Cast</b>${html(cast)}</div>` : '',
      dirs ? `<div class="dtCredits"><b>Directed by</b>${html(dirs)}</div>` : '',
    ].join('');
    fadeSwapDetailContent(credits, creditsHtml, true);
  }
  renderTabs();
  renderDetailTab(layer, currentMeta, activeTab);
  };
  applyDetailFn = applyDetail;
  applyDetail();
  // Match landed after first render: logo/background/rating/
  // cast update in place instead of staying missing.
  detail.metaReady?.then(() => { if (layer.isConnected) applyDetail(); }).catch(() => {});
  detail.metaPromise?.then(() => { if (layer.isConnected) applyDetail(); }).catch(() => {});
}
