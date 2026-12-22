'use strict';
/* CS3 (CloudStream) inbuilt: catalog, search, sources, config.
   Providers pehle se bundle nahi — user khud repo se add karta hai.
   Homepage par koi button nahi; Home long press = plugin list.
   Rules addon wale hi (KING 2026-12-22): Play direct no link box,
   long press = link box, 3GB cap + CW last-link exempt/first,
   fastest least-buffering probe, PAGE/WEB bahar, duplicates
   bahar, mismatch bahar, CAM last, dead poster hide, metadata
   race, catalog manager band/chalu/order/layout, search history
   + pause history, manual source auto-play + false-failed guard
   (player native, shared source list se). */

const Cs3 = (() => {
  let seq = 0;
  const pending = new Map();
  const detailCache = new Map();
  const linksCache = new Map();
  window.__cs3Result = (id, json) => {
    const p = pending.get(id);
    if (!p) return;
    pending.delete(id);
    try { p(JSON.parse(json)); } catch (_) { p({ ok: false, error: 'Bad reply' }); }
  };
  function call(req, timeoutMs = 120000) {
    return new Promise((resolve) => {
      if (!native?.cs3Call) { resolve({ ok: false, error: 'CS3 not available' }); return; }
      const id = 'cs3' + (++seq);
      const timer = setTimeout(() => { pending.delete(id); resolve({ ok: false, error: 'Timeout' }); }, timeoutMs);
      pending.set(id, (v) => { clearTimeout(timer); resolve(v); });
      native.cs3Call(id, JSON.stringify(req));
    });
  }

  function state() {
    if (!S.cs3 || typeof S.cs3 !== 'object') S.cs3 = { repos: [], plugins: [], active: '', catalogs: [] };
    if (!Array.isArray(S.cs3.repos)) S.cs3.repos = [];
    if (!Array.isArray(S.cs3.plugins)) S.cs3.plugins = [];
    if (!Array.isArray(S.cs3.catalogs)) S.cs3.catalogs = [];
    return S.cs3;
  }
  // Addon enabled/disabled jaisa hi: band plugin home/search/
  // sources kahin nahi aayega.
  const installed = () => state().plugins.filter((p) => p.installed && p.enabled !== false);
  const activePlugin = () => installed().find((p) => p.id === state().active) || installed()[0] || null;
  function clearCaches() { detailCache.clear(); linksCache.clear(); }

  // Repo URL: plugins.json ya repo.json dono chalte hain.
  async function fetchRepo(rawUrl) {
    let url = String(rawUrl || '').trim();
    if (!url) throw new Error('Empty URL');
    if (!/^https?:\/\//i.test(url)) url = 'https://' + url;
    const res = await fetch(url, { cache: 'no-store' });
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const data = await res.json();
    if (Array.isArray(data)) return { name: url, plugins: data };
    if (Array.isArray(data.pluginLists)) {
      const all = [];
      for (const listUrl of data.pluginLists) {
        try {
          const r = await fetch(listUrl, { cache: 'no-store' });
          if (r.ok) { const arr = await r.json(); if (Array.isArray(arr)) all.push(...arr); }
        } catch (_) {}
      }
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
      installed: false,
      enabled: true,
      providers: [],
    };
  }

  async function addRepo(rawUrl) {
    const url = String(rawUrl || '').trim().replace(/^cloudstreamrepo:\/\//i, 'https://');
    const repo = await fetchRepo(url);
    const st = state();
    // Wahi repo dobara add nahi hoga (addon dedupe rule).
    if (!st.repos.some((r) => r.url === url)) st.repos.push({ url, name: repo.name });
    const seenIds = new Set();
    for (const raw of repo.plugins) {
      const p = normalizePlugin(raw, url);
      if (seenIds.has(p.id)) continue;
      seenIds.add(p.id);
      const old = st.plugins.find((x) => x.id === p.id);
      if (old) {
        // Refresh par installed/enabled/active state bacha rahe,
        // sirf nayi jaankari aaye (addon refresh rule).
        old.version = p.version; old.url = p.url; old.name = p.name;
        old.iconUrl = p.iconUrl; old.description = p.description;
        old.language = p.language; old.repoUrl = url;
      } else st.plugins.push(p);
    }
    save();
    return repo.plugins.length;
  }

  async function refreshRepos() {
    for (const repo of [...state().repos]) {
      try { await addRepo(repo.url); } catch (_) {}
    }
  }

  async function installPlugin(p) {
    const r = await call({ op: 'install', id: p.id, name: p.name, url: p.url });
    if (!r.ok) throw new Error(r.error || 'Install failed');
    p.installed = true;
    if (p.enabled === undefined) p.enabled = true;
    p.providers = r.providers || [];
    p.installedVersion = p.version;
    if (!state().active) state().active = p.id;
    save();
    return p;
  }

  async function removePlugin(p) {
    await call({ op: 'remove', id: p.id });
    p.installed = false;
    p.providers = [];
    state().catalogs = state().catalogs.filter((c) => c.pluginId !== p.id);
    try { localStorage.removeItem('strembox_cs3_home_cache'); } catch (_) {}
    clearCaches();
    if (state().active === p.id) state().active = installed()[0]?.id || '';
    save();
  }

  function toItem(m) {
    return {
      id: 'cs3:' + m.cs3Plugin + ':' + encodeURIComponent(m.url),
      type: m.type === 'series' ? 'series' : 'movie',
      name: m.name,
      poster: m.poster || '',
      background: m.poster || '',
      genres: Array.isArray(m.genres) ? m.genres : [],
      cs3Plugin: m.cs3Plugin,
      cs3Provider: m.cs3Provider,
      cs3Url: m.url,
    };
  }

  // Dead poster hide + duplicate bahar (addon catalog rule).
  function cleanItems(list, keepNoPoster = false) {
    const seen = new Set();
    const out = [];
    for (const m of list || []) {
      if (!m || !m.name || !m.url) continue;
      if (!m.poster && !keepNoPoster) continue;
      const item = toItem(m);
      const k = item.type + ':' + item.id;
      if (seen.has(k)) continue;
      seen.add(k);
      out.push(item);
    }
    return out;
  }

  async function providersOf(p) {
    if (p.providers?.length) return p.providers;
    const r = await call({ op: 'providers', id: p.id, name: p.name });
    p.providers = r.providers || [];
    save();
    return p.providers;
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

  // Active plugin ke catalog rows (home). Providers parallel,
  // ek slow provider baki rows nahi rokega (addon rule).
  // Restart fix (KING 2026-12-23): pehli baar plugin load +
  // catalog sections me samay lagta hai, isliye lamba timeout,
  // ek retry, aur rows ka cache — restart par catalog gayab
  // na hon, cache se turant dikhen, peeche se fresh aayen.
  const HOME_CACHE_KEY = 'strembox_cs3_home_cache';
  function cachedHomeRows() {
    try {
      const rows = JSON.parse(localStorage.getItem(HOME_CACHE_KEY) || '[]');
      const p = activePlugin();
      if (!p || !Array.isArray(rows)) return [];
      return rows.filter((r) => r && r.cs3Plugin === p.id && r.items?.length);
    } catch (_) { return []; }
  }
  async function fetchHomeRowsOnce(p) {
    const providers = await providersOf(p);
    const perProvider = await Promise.all(providers
      .filter((x) => x.hasMainPage)
      .map(async (prov) => {
        const r = await call({ op: 'mainPage', id: p.id, name: p.name, provider: prov.name, page: 1 }, 120000);
        if (!r.ok) return [];
        const rows = [];
        for (const row of r.rows || []) {
          const items = cleanItems(row.items);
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
      }));
    return perProvider.flat();
  }
  async function homeRows() {
    const p = activePlugin();
    if (!p) return [];
    let rows = await fetchHomeRowsOnce(p).catch(() => []);
    if (!rows.length) {
      // Restart par pehla load fail/timeout ho to providers
      // fresh lekar ek baar phir try (plugin ab load ho chuka
      // hoga, dusri baar tez aayega).
      p.providers = [];
      rows = await fetchHomeRowsOnce(p).catch(() => []);
    }
    if (rows.length) {
      try {
        localStorage.setItem(HOME_CACHE_KEY, JSON.stringify(rows.slice(0, 14)));
      } catch (_) {}
    } else {
      rows = cachedHomeRows();
    }
    save();
    return rows;
  }

  // Catalog page Load more: agli page ke wahi row ke titles.
  async function homeRowPage(row, page) {
    const p = installed().find((x) => x.id === row.cs3Plugin) || activePlugin();
    if (!p) return [];
    const r = await call(
      { op: 'mainPage', id: p.id, name: p.name, provider: row.cs3Provider, page }, 60000);
    if (!r.ok) return [];
    const match = (r.rows || []).find((x) => x.title === row.cs3RowTitle) || (r.rows || [])[0];
    return match ? cleanItems(match.items) : [];
  }

  // Search: sab enabled plugins/providers parallel (addon rule),
  // dead poster + duplicate bahar. Matching/ranking runSearch me
  // addon results ke saath ek hi rule se hota hai.
  async function searchAll(query, keepNoPoster = false) {
    const jobs = [];
    for (const p of installed()) {
      const providers = await providersOf(p).catch(() => []);
      for (const prov of providers) {
        jobs.push(call({ op: 'search', id: p.id, name: p.name, provider: prov.name, query }, 45000)
          .then((r) => (r.ok ? cleanItems(r.items, keepNoPoster) : []))
          .catch(() => []));
      }
    }
    const all = (await Promise.all(jobs)).flat();
    const seen = new Set();
    return all.filter((m) => {
      const k = m.type + ':' + m.id;
      if (seen.has(k)) return false;
      seen.add(k);
      return true;
    });
  }

  // Detail: ek baar fetch, cache. Title/saal/type se TMDB/IMDb
  // strict match (Stremio details jaisa), episodes/sources CS3
  // ke hi asal rahenge. Match na mile to plugin data hi UI me.
  function yearFrom(item, detail) {
    const y = Number(detail?.year) ||
      Number(String(item?.name || '').match(/\b(19|20)\d{2}\b/)?.[0]) ||
      Number(String(detail?.name || '').match(/\b(19|20)\d{2}\b/)?.[0]) || 0;
    return y > 1900 ? y : 0;
  }
  async function loadDetail(item, force = false) {
    const cacheKey = item.type + ':' + item.id;
    if (!force && detailCache.has(cacheKey)) return detailCache.get(cacheKey);
    const p = installed().find((x) => x.id === item.cs3Plugin) || activePlugin();
    if (!p) throw new Error('Plugin not installed');
    const matchOpts = { strict: true, year: yearFrom(item, null) };
    const metaPromise = Stremio.fetchMeta(
      S.addons.filter((a) => a.enabled !== false), item.type, item.id, item.name, matchOpts,
    ).catch(() => null);
    const r = await call({ op: 'load', id: p.id, name: p.name, provider: item.cs3Provider, url: item.cs3Url });
    if (!r.ok) throw new Error(r.error || 'Load failed');
    r.plugin = p;
    r.provider = item.cs3Provider;
    r.recommendations = cleanItems(r.recommendations);
    r.episodes = (r.episodes || []).filter((e) => e && e.data);
    let meta = await Promise.race([
      metaPromise,
      new Promise((res) => setTimeout(() => res(null), 4000)),
    ]);
    // Catalog naam se match na mile aur plugin naam alag ho to
    // plugin naam + uske saal se ek aur strict try.
    if (!meta && r.name && r.name !== item.name) {
      meta = await Promise.race([
        Stremio.fetchMeta(S.addons.filter((a) => a.enabled !== false),
          item.type, item.id, r.name,
          { strict: true, year: yearFrom(item, r) }).catch(() => null),
        new Promise((res) => setTimeout(() => res(null), 3000)),
      ]);
    }
    if (meta) {
      r.meta = meta;
      r.imdbId = meta.imdbId || (/^tt\d+$/.test(String(meta.id)) ? String(meta.id) : '');
      // Stremio jaisa look: background/logo/rating/cast match se,
      // plugin poster fallback. Naam plugin wala hi (source wahi).
      r.background = meta.background || r.poster || meta.poster || '';
      r.poster = meta.poster || r.poster || '';
      if (meta.logo) r.logo = meta.logo;
      if (!r.plot && meta.description) r.plot = meta.description;
      if (!r.year && meta.releaseInfo) r.year = Number(String(meta.releaseInfo).slice(0, 4)) || 0;
      if (!r.tags?.length && meta.genres?.length) r.tags = meta.genres;
      r.rating = meta.imdbRating || '';
      r.runtime = meta.runtime || '';
      r.cast = Array.isArray(meta.cast) ? meta.cast : [];
      r.director = Array.isArray(meta.director) ? meta.director : [];
      // Episode thumb/title/overview match se sirf khali jagah
      // bharo — CS3 episode data/order bilkul nahi badlega.
      if (Array.isArray(meta.videos) && r.episodes.length) {
        const bySE = new Map(meta.videos.map((v) => [
          (Number(v.season ?? 1)) + ':' + (Number(v.episode ?? v.number ?? 0)), v]));
        for (const e of r.episodes) {
          const v = bySE.get((e.season || 1) + ':' + (e.episode || 0));
          if (!v) continue;
          if (!e.poster && v.thumbnail) e.poster = v.thumbnail;
          if (!e.description && v.overview) e.description = v.overview;
          if ((!e.name || /^episode \d+$/i.test(e.name)) && (v.title || v.name)) {
            e.name = v.title || v.name;
          }
        }
      }
    } else {
      r.background = r.poster || '';
    }
    if (detailCache.size > 60) detailCache.delete(detailCache.keys().next().value);
    detailCache.set(cacheKey, r);
    return r;
  }

  // Links ko addon stream format me: dedupe, mismatch episode
  // bahar, quality/size naam me taaki score/3GB/probe rules
  // bilkul addon jaise lagein. Order yahan nahi banta — auto
  // pick probe se, link box arrival order se (addon rule).
  async function linkEntries(plugin, provider, data, title, playKey, force = false) {
    const cacheKey = plugin.id + '|' + provider + '|' + data;
    if (!force && linksCache.has(cacheKey)) {
      const hit = linksCache.get(cacheKey);
      if (Date.now() - hit.at < 90000) return hit.entries;
    }
    const r = await call({ op: 'links', id: plugin.id, name: plugin.name, provider, data }, 120000);
    if (!r.ok) throw new Error(r.error || 'No links');
    const epMatch = String(playKey || '').match(/\|s(\d+)e(\d+)$/i);
    const seen = new Set();
    const entries = [];
    for (const l of r.links || []) {
      if (!l.url || seen.has(l.url)) continue;
      const text = [l.name, l.source].filter(Boolean).join(' ');
      if (epMatch) {
        const m = text.match(/\bs(\d{1,2})[ ._-]?e(\d{1,3})\b/i);
        if (m && (Number(m[1]) !== Number(epMatch[1]) || Number(m[2]) !== Number(epMatch[2]))) continue;
      }
      seen.add(l.url);
      // Neeche wali detail me naam dobara nahi (KING 2026-12-23):
      // sirf wo hissa jo upar wale naam me pehle se nahi hai.
      const linkName = l.name || l.source || provider;
      const nameLow = String(linkName).toLowerCase();
      const detail = [
        l.quality && !nameLow.includes(l.quality + 'p') ? l.quality + 'p' : '',
        l.type === 'm3u8' && !nameLow.includes('hls') ? 'HLS'
          : (l.type === 'dash' && !nameLow.includes('dash') ? 'DASH' : ''),
        l.source && !nameLow.includes(String(l.source).toLowerCase()) ? l.source : '',
      ].filter(Boolean).join(' · ');
      entries.push({
        stream: {
          url: l.url,
          name: linkName,
          title: detail,
          behaviorHints: {
            proxyHeaders: {
              request: Object.assign({}, l.headers || {}, l.referer ? { Referer: l.referer } : {}),
            },
          },
        },
        addonName: provider,
        displayTitle: title,
        playKey,
        imdbId: '',
        cs3: { pluginId: plugin.id, pluginName: plugin.name, provider },
      });
    }
    // Khali result cache nahi: agli baar phir try hoga,
    // dead/empty 90s tak chipka nahi rahega.
    if (entries.length) {
      if (linksCache.size > 60) linksCache.delete(linksCache.keys().next().value);
      linksCache.set(cacheKey, { at: Date.now(), entries });
    }
    return entries;
  }


  // --- Cross links: Stremio <-> CS3 dono taraf (KING 2026-12-23) ---
  const crossLaunch = new Map();
  const normT = (x) => String(x || '').toLowerCase()
    .replace(/\b(hindi|dubbed|dual audio|multi audio|web[- ]?dl|bluray|hdrip)\b/g, ' ')
    .replace(/\b(19|20)\d{2}\b/g, ' ').replace(/[^a-z0-9]+/g, ' ').trim();
  const cleanT = (x) => String(x || '').replace(/\s*·\s*S\d+\s*E\d+.*$/i, '').trim();

  // CS3 detail par IMDb match mila to addon streams bhi.
  async function addonEntries(detail, title, playKey, force = false) {
    const imdb = detail?.imdbId || '';
    if (!/^tt\d+$/.test(imdb)) return [];
    const eps = detail.episodes || [];
    const m = String(playKey || '').match(/\|s(\d+)e(\d+)$/i);
    const type = eps.length ? 'series' : 'movie';
    const sid = type === 'series' && m ? `${imdb}:${m[1]}:${m[2]}` : imdb;
    const eligible = S.addons.filter((a) => Stremio.addonSupports(a, 'stream', type, sid));
    const out = [];
    await Promise.all(eligible.map(async (addon) => {
      try {
        const r = await Stremio.fetchStreamsFromAddon(addon, type, sid, { force, imdbId: imdb });
        for (const st of r.streams || []) {
          out.push({ stream: st, addonName: r.addonName, playKey, displayTitle: title, imdbId: imdb });
        }
      } catch (_) {}
    }));
    return out;
  }

  // Stremio detail par title strict match se CS3 links bhi.
  async function crossEntries(opts) {
    const { type, title, year, season, episode, playKey, displayTitle, imdbId, force } = opts || {};
    if (!installed().length || !title) return [];
    const clean = cleanT(title);
    const want = normT(clean);
    if (!want) return [];
    const found = await searchAll(clean, true).catch(() => []);
    const matches = found.filter((m) =>
      m.type === type && normT(m.name) === want).slice(0, 8);
    const out = [];
    await Promise.all(matches.map(async (item) => {
      try {
        const detail = await loadDetail(item, !!force);
        if (normT(detail.name) !== want && normT(item.name) !== want) return;
        const dy = Number(detail.year) || 0;
        if (year && dy && Math.abs(dy - Number(year)) > 1) return;
        let data = detail.data;
        if (type === 'series') {
          const ep = (detail.episodes || []).find((e) =>
            (e.season || 1) === Number(season) && (e.episode || 0) === Number(episode));
          if (!ep) return;
          data = ep.data;
          const baseKey = String(playKey || '').split('|')[0];
          if (baseKey) crossLaunch.set(baseKey, {
            pluginId: detail.plugin.id, pluginName: detail.plugin.name,
            provider: detail.provider, imdbId: imdbId || detail.imdbId || '',
            episodes: Object.fromEntries((detail.episodes || []).map((e) => [
              's' + (e.season || 1) + 'e' + (e.episode || 0), e.data])),
          });
        }
        const entries = await linkEntries(detail.plugin, detail.provider, data,
          displayTitle || title, playKey, !!force);
        for (const e of entries) {
          e.imdbId = imdbId || detail.imdbId || '';
          e.displayTitle = displayTitle || title;
          e.playKey = playKey;
          out.push(e);
        }
      } catch (_) {}
    }));
    return out;
  }
  const getCrossLaunch = (baseKey) => crossLaunch.get(baseKey) || null;

  // CS3 + addon merged, dedupe shared picker/pick karega.
  async function mergedEntries(detail, data, title, playKey, force = false) {
    const [cs3, addon] = await Promise.allSettled([
      linkEntries(detail.plugin, detail.provider, data, title, playKey, force),
      addonEntries(detail, title, playKey, force),
    ]);
    const out = [
      ...(cs3.status === 'fulfilled' ? cs3.value : []),
      ...(addon.status === 'fulfilled' ? addon.value : []),
    ];
    if (!out.length && cs3.status === 'rejected') throw cs3.reason;
    return out;
  }

  return {
    call, state, installed, activePlugin, addRepo, refreshRepos,
    installPlugin, removePlugin, homeRows, homeRowPage, searchAll,
    loadDetail, linkEntries, mergedEntries, crossEntries, getCrossLaunch, toItem, cleanItems, clearCaches, providersOf, cachedHomeRows,
  };
})();

// --- Settings: CS3 Plugins page ---
function openCs3Page() {
  const st = Cs3.state();
  const body = `<div class="pad">
    <h2 class="sub">Repositories</h2>
    <div class="group" id="cs3Repos">
      ${st.repos.length ? st.repos.map((r) => `<div class="setting">${icon('link', 22)}<span class="flex">${html(r.name)}<small>${html(r.url)}</small></span></div>`).join('') : '<div class="setting"><span class="flex">No repository added<small>Add a CS3 repo URL below</small></span></div>'}
    </div>
    <div style="display:flex;gap:10px;margin:14px 0;">
      <input id="cs3RepoUrl" type="url" placeholder="Repo URL (plugins.json / repo.json)" style="flex:1;min-width:0;padding:14px 16px;border-radius:12px;font-size:15px;border:1px solid rgba(255,255,255,.16);background:rgba(255,255,255,.06);color:#fff;">
      <button type="button" class="cta primary" id="cs3AddRepo" style="padding:0 22px;flex:none;">Add</button>
    </div>
    <button type="button" class="cta" id="cs3Refresh" style="width:100%;padding:0 20px;">Check updates</button>
    <h2 class="sub">Plugins</h2>
    <div class="group" id="cs3List"></div>
  </div>`;
  const layer = openPage('CS3 Plugins', body);
  const renderList = () => {
    const box = $('#cs3List', layer);
    if (!box) return;
    const plugins = Cs3.state().plugins;
    box.innerHTML = plugins.length ? plugins.map((p) => `
      <div class="setting">
        ${p.iconUrl ? `<img src="${html(p.iconUrl)}" alt="" style="width:40px;height:40px;border-radius:10px;object-fit:cover;flex:none;">` : icon('link', 22)}
        <span class="flex">${html(p.name)}<small>v${html(String(p.version))}${p.language ? ' · ' + html(p.language) : ''}${p.installed ? ' · Installed' : ''}${Cs3.state().active === p.id ? ' · Active' : ''}</small></span>
        ${p.installed ? '' : `<button type="button" class="cta primary" style="padding:0 20px;flex:none;" data-cs3-install="${html(p.id)}">Install</button>`}
      </div>
      ${p.installed ? `<div style="display:flex;align-items:center;gap:10px;padding:0 0 15px 53px;">
        <button type="button" class="addonToggle" data-cs3-toggle="${html(p.id)}" role="switch" aria-checked="${p.enabled !== false}" aria-label="Toggle ${html(p.name)}"><i class="switch${p.enabled !== false ? ' yes' : ''}"></i></button>
        <button type="button" class="cta" style="padding:0 16px;flex:1;" data-cs3-settings="${html(p.id)}">Settings</button>
        <button type="button" class="cta" style="padding:0 16px;flex:1;" data-cs3-remove="${html(p.id)}">Remove</button>
      </div>` : ''}`).join('')
      : '<div class="setting"><span class="flex">No plugins yet<small>Add a repository first</small></span></div>';
    $$('[data-cs3-install]', box).forEach((b) => b.addEventListener('click', async () => {
      const p = Cs3.state().plugins.find((x) => x.id === b.dataset.cs3Install);
      b.textContent = 'Installing…'; b.disabled = true;
      try { await Cs3.installPlugin(p); notify(p.name + ' installed'); loadHomeCatalogs(false); }
      catch (e) { notify(e.message); }
      renderList();
    }));
    $$('[data-cs3-toggle]', box).forEach((b) => b.addEventListener('click', () => {
      const p = Cs3.state().plugins.find((x) => x.id === b.dataset.cs3Toggle);
      p.enabled = p.enabled === false;
      if (!p.enabled && Cs3.state().active === p.id) {
        Cs3.state().active = Cs3.installed()[0]?.id || '';
      }
      save(); Cs3.clearCaches(); renderList(); loadHomeCatalogs(false);
    }));
    $$('[data-cs3-remove]', box).forEach((b) => b.addEventListener('click', async () => {
      const p = Cs3.state().plugins.find((x) => x.id === b.dataset.cs3Remove);
      await Cs3.removePlugin(p); notify(p.name + ' removed'); loadHomeCatalogs(false); renderList();
    }));
    $$('[data-cs3-settings]', box).forEach((b) => b.addEventListener('click', async () => {
      const p = Cs3.state().plugins.find((x) => x.id === b.dataset.cs3Settings);
      const r = await Cs3.call({ op: 'settings', id: p.id, name: p.name });
      if (!r.ok) notify(r.error || 'No settings');
    }));
  };
  renderList();
  $('#cs3AddRepo', layer)?.addEventListener('click', async () => {
    const url = $('#cs3RepoUrl', layer).value.trim();
    if (!url) return;
    notify('Adding repo…');
    try { const n = await Cs3.addRepo(url); notify(n + ' plugins found'); pop(true); openCs3Page(); }
    catch (e) { notify(e.message); }
  });
  $('#cs3Refresh', layer)?.addEventListener('click', async () => {
    notify('Checking updates…');
    await Cs3.refreshRepos();
    // Sirf naya version ho tabhi update (addon refresh rule).
    for (const p of Cs3.state().plugins.filter((x) => x.installed)) {
      if (Number(p.version) > Number(p.installedVersion || 0)) {
        try { await Cs3.installPlugin(p); } catch (_) {}
      }
    }
    Cs3.clearCaches();
    notify('Updated'); renderList(); loadHomeCatalogs(false);
  });
}

// --- Home button long press: plugin switch list (koi button nahi) ---
function openCs3Switch() {
  const plugins = Cs3.installed();
  if (!plugins.length) { notify('No CS3 plugin installed — Settings se add karo'); return; }
  const layer = openSheet('CS3 Plugin', `<div class="group">${plugins.map((p) =>
    `<button type="button" class="setting" data-cs3-pick="${html(p.id)}"><span class="flex">${html(p.name)}<small>${(p.providers || []).map((x) => html(x.name)).join(' · ')}</small></span>${Cs3.state().active === p.id ? '<strong>✓</strong>' : ''}</button>`).join('')}</div>`);
  $$('[data-cs3-pick]', layer).forEach((b) => b.addEventListener('click', () => {
    Cs3.state().active = b.dataset.cs3Pick;
    save(); pop(true);
    tab = 'home'; renderDock();
    loadHomeCatalogs(false);
  }));
}

// --- CS3 play: addon wale hi rules ---
// Tap = direct fastest play (link box nahi), long press/manual
// = link box. CW/resume = last link pehle, cap se bahar.
async function cs3Play(detail, data, title, playKey, manual) {
  if (manual) {
    await openEntriesPicker(title, playKey, (force) =>
      Cs3.mergedEntries(detail, data, title, playKey, force));
    return;
  }
  const sheetLayer = makePlayLoading(title, playKey);
  let entries;
  try {
    entries = await Cs3.mergedEntries(detail, data, title, playKey);
  } catch (e) {
    if (sheetLayer.isConnected) pop(true);
    notify(e.message || 'No sources found');
    return;
  }
  if (!sheetLayer.isConnected) return;
  if (!entries.length) {
    pop(true);
    notify('No sources found');
    return;
  }
  await pickFastestAndLaunch(entries, sheetLayer, playKey, Promise.resolve(), () =>
    openEntriesPicker(title, playKey, (force) =>
      Cs3.mergedEntries(detail, data, title, playKey, force)));
}

function cs3EpisodeId(e) { return 's' + (e.season || 1) + 'e' + (e.episode || 0); }

function rememberCs3Episodes(item, detail) {
  if (!detail.episodes?.length) return;
  const baseKey = item.type + ':' + item.id;
  seriesEpisodesMap.set(baseKey, {
    seriesId: item.id,
    seriesName: detail.name,
    background: detail.poster || item.background || '',
    videos: detail.episodes.map((e) => ({
      id: cs3EpisodeId(e),
      season: e.season || 1,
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
}

// Hero/details Play (tap direct, long press manual) — series me
// last played episode, warna pehla (addon resolve rule).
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
      ((a.season || 1) - (b.season || 1)) || ((a.episode || 0) - (b.episode || 0)));
    const ep = sorted.find((e) => cs3EpisodeId(e) === lastEpId) ||
      sorted.find((e) => (e.season || 1) > 0) || sorted[0];
    const title = detail.name + ' · S' + (ep.season || 1) + ' E' + (ep.episode || 0);
    await cs3Play(detail, ep.data, title, baseKey + '|' + cs3EpisodeId(ep), manual);
  } else {
    await cs3Play(detail, detail.data, detail.name, key, manual);
  }
}

// CW tap/manual: wahi episode, last link pehle (shared pick).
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
    const ep = detail.episodes.find((e) => cs3EpisodeId(e) === epId) || detail.episodes[0];
    const title = v.title || (detail.name + ' · S' + (ep.season || 1) + ' E' + (ep.episode || 0));
    await cs3Play(detail, ep.data, title, pk, manual);
  } else {
    await cs3Play(detail, detail.data, v.title || detail.name, pk, manual);
  }
}

// --- CS3 details: bilkul Stremio details page jaisa ---
// Wahi artTop/logo/meta/Play/action-bar/tabs. Match mila to
// poster/background/logo/cast/rating wahan se, na mile to
// plugin data se wahi UI. Sources/episodes CS3 se hi.
function cs3DetailMeta(item, detail) {
  const eps = detail?.episodes || [];
  return {
    id: item.id,
    type: eps.length ? 'series' : item.type,
    name: detail?.name || item.name,
    poster: detail?.poster || item.poster || '',
    background: detail?.background || detail?.poster || item.background || item.poster || '',
    logo: detail?.logo || '',
    description: detail?.plot || '',
    releaseInfo: detail?.year ? String(detail.year) : '',
    runtime: detail?.runtime || '',
    imdbRating: detail?.rating || '',
    genres: detail?.tags?.length ? detail.tags : (item.genres || []),
    cast: detail?.cast || [],
    director: detail?.director || [],
    cs3Provider: detail?.provider || item.cs3Provider || '',
    recommendations: detail?.recommendations || [],
    videos: eps.map((e) => ({
      id: cs3EpisodeId(e),
      season: e.season || 1,
      episode: e.episode || 0,
      title: e.name || '',
      overview: e.description || '',
      thumbnail: e.poster || '',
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
  const title = detail.name + ' · S' + (ep.season || 1) + ' E' + (ep.episode || 0);
  await cs3Play(detail, ep.data, title, epKey, manual);
}

async function openCs3Detail(key) {
  const item = getItem(key);
  if (!item) return;
  if (!S.pauseHistory) {
    if (!Array.isArray(S.history)) S.history = [];
    S.history = [item.name, ...S.history.filter((h) => h !== item.name)].slice(0, 30);
    save();
  }
  const saved = isSaved(key);
  const liked = isLiked(key);
  const watched = isWatched(key);
  let currentMeta = cs3DetailMeta(item, null);
  let isSeries = item.type === 'series';
  let activeTab = isSeries ? 'episodes' : 'similar';
  const cover = item.background || item.poster || '';
  const genreText = currentMeta.genres.length
    ? currentMeta.genres.slice(0, 4).map(html).join(' &bull; ')
    : (isSeries ? 'TV Series' : 'Movie');

  const layer = document.createElement('section');
  layer.className = 'layer detail';
  layer.innerHTML = `<div class="dtFloating">
      ${tool('back', 'closeLayer', 'Back', '', 'dtBack', 24)}
    </div>
    <div class="scroll">
      <div class="artTop">
        ${cover ? `<img alt="" fetchpriority="high" decoding="async" data-img-kind="bg" src="${html(cover)}">` : ''}
        <div class="vignette"></div>
        <div class="dtTitleWrap">
          ${item.logo ? `<img class="dtLogo" alt="${html(item.name)}" data-title="${html(item.name)}" fetchpriority="high" decoding="async" data-img-kind="logo" src="${html(item.logo)}">` : `<h1 class="dtTitle">${html(item.name)}</h1>`}
        </div>
      </div>
      <div class="dtInfo">
        <div class="dtMetaLine" id="dtMetaLine">${formatMetaRow(currentMeta)}</div>
        <p class="dtGenreText" id="dtGenreText">${genreText}</p>
        ${btn('playTitle', 'Play', icon('play', 20, true) + '<span>Play</span>', 'dtPlayBtn', key)}
        <p class="dtOverview" id="dtDesc">Loading details…</p>
        <div id="dtCreditsBox"></div>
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

  let detail;
  try { detail = await Cs3.loadDetail(item); }
  catch (e) {
    if (!layer.isConnected) return;
    const d0 = $('#dtDesc', layer);
    if (d0) d0.textContent = e.message || 'Details not available for this title yet.';
    return;
  }
  if (!layer.isConnected) return;
  currentMeta = cs3DetailMeta(item, detail);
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

  const bg = currentMeta.background;
  if (bg && !deadImgUrls.has(bg)) {
    let topImg = $('.artTop > img:first-child', layer);
    if (!topImg) {
      topImg = document.createElement('img');
      topImg.alt = '';
      topImg.dataset.imgKind = 'bg';
      $('.artTop', layer)?.prepend(topImg);
    }
    if (topImg && topImg.getAttribute('src') !== bg) {
      topImg.removeAttribute('data-fb-step');
      topImg.classList.remove('imgDead');
      topImg.src = bg;
    }
  }
  if (currentMeta.logo && !$('.dtLogo', layer)) {
    const tw = $('.dtTitleWrap', layer);
    if (tw) {
      const probe = new Image();
      probe.onload = () => {
        if (layer.isConnected) {
          tw.innerHTML = `<img class="dtLogo" alt="${html(currentMeta.name)}" data-title="${html(currentMeta.name)}" fetchpriority="high" decoding="async" data-img-kind="logo" src="${html(currentMeta.logo)}">`;
        }
      };
      probe.src = currentMeta.logo;
    }
  } else if (!currentMeta.logo) {
    const t = $('.dtTitle', layer);
    if (t) t.textContent = currentMeta.name;
  }
  const ml = $('#dtMetaLine', layer);
  if (ml) ml.innerHTML = formatMetaRow(currentMeta);
  const gt = $('#dtGenreText', layer);
  if (gt && currentMeta.genres.length) {
    gt.innerHTML = currentMeta.genres.slice(0, 4).map(html).join(' &bull; ');
  }
  const descEl = $('#dtDesc', layer);
  if (descEl) descEl.textContent = currentMeta.description || 'No description available.';
  const credits = $('#dtCreditsBox', layer);
  if (credits) {
    const cast = currentMeta.cast.slice(0, 6).join(', ');
    const dirs = currentMeta.director.slice(0, 3).join(', ');
    credits.innerHTML = [
      cast ? `<div class="dtCredits"><b>Cast</b>${html(cast)}</div>` : '',
      dirs ? `<div class="dtCredits"><b>Directed by</b>${html(dirs)}</div>` : '',
    ].join('');
  }
  renderTabs();
  renderDetailTab(layer, currentMeta, activeTab);
}
