'use strict';

/*
 * DNS system (KING 2026-12-23): WebView fetch resolves with
 * system/carrier DNS, which answers blocked addon/metadata
 * hosts with a dead intercept address. Route every http(s)
 * fetch through the native bridge instead, where OkHttp
 * resolves through the Settings-picked unfiltered DoH
 * provider -- Stremio addons, TMDB/Cinemeta metadata, CS3
 * repo lists and the update check all ride the same DNS as
 * CS3 plugins. Non-http, non-string-body and bridge-less
 * (desktop preview) calls keep the real fetch untouched.
 */
(function () {
  const nativeBridge = window.Native || null;
  if (!nativeBridge || typeof nativeBridge.httpFetch !== 'function') return;
  const realFetch = window.fetch.bind(window);
  const pending = new Map();
  let seq = 0;

  window.__httpFetchResult = function (requestId, json) {
    const entry = pending.get(requestId);
    if (!entry) return;
    pending.delete(requestId);
    let data = null;
    try { data = JSON.parse(json); } catch (_) {}
    if (!data || data.error || typeof data.status !== 'number') {
      entry.reject(new TypeError('Failed to fetch'));
      return;
    }
    const status = data.status;
    const body = (status === 204 || status === 304) ? null : (data.body || '');
    try {
      entry.resolve(new Response(body, {
        status,
        headers: data.headers || {},
      }));
    } catch (_) {
      entry.reject(new TypeError('Failed to fetch'));
    }
  };

  function headerMap(headers) {
    const out = {};
    if (!headers) return out;
    try {
      if (typeof Headers !== 'undefined' && headers instanceof Headers) {
        headers.forEach((v, k) => { out[k] = v; });
      } else if (Array.isArray(headers)) {
        for (const pair of headers) {
          if (pair && pair.length >= 2) out[String(pair[0])] = String(pair[1]);
        }
      } else if (typeof headers === 'object') {
        for (const k of Object.keys(headers)) out[k] = String(headers[k]);
      }
    } catch (_) {}
    return out;
  }

  window.fetch = function (input, init) {
    const opts = init || {};
    let url = '';
    let method = 'GET';
    let headers = null;
    try {
      if (typeof input === 'string') {
        url = input;
      } else if (input && typeof input.url === 'string') {
        url = input.url;
        method = input.method || method;
        headers = input.headers || null;
      }
    } catch (_) {}
    if (!/^https?:\/\//i.test(url)) return realFetch(input, init);
    if (opts.method) method = String(opts.method);
    if (opts.headers) headers = opts.headers;
    const body = opts.body;
    if (body != null && typeof body !== 'string') return realFetch(input, init);
    const signal = opts.signal || (input && input.signal) || null;
    if (signal && signal.aborted) {
      return Promise.reject(new DOMException('Aborted', 'AbortError'));
    }
    const requestId = 'hf' + (++seq) + '_' + Date.now();
    return new Promise((resolve, reject) => {
      const entry = { resolve, reject };
      pending.set(requestId, entry);
      const onAbort = () => {
        if (!pending.has(requestId)) return;
        pending.delete(requestId);
        try { nativeBridge.cancelHttpFetch?.(requestId); } catch (_) {}
        reject(new DOMException('Aborted', 'AbortError'));
      };
      if (signal) signal.addEventListener('abort', onAbort, { once: true });
      const settle = (fn) => (value) => {
        if (signal) signal.removeEventListener('abort', onAbort);
        fn(value);
      };
      entry.resolve = settle(resolve);
      entry.reject = settle(reject);
      try {
        nativeBridge.httpFetch(requestId, JSON.stringify({
          url,
          method: String(method || 'GET').toUpperCase(),
          headers: headerMap(headers),
          body: typeof body === 'string' ? body : '',
          cache: opts.cache || '',
          timeoutMs: 60000,
        }));
      } catch (_) {
        pending.delete(requestId);
        if (signal) signal.removeEventListener('abort', onAbort);
        // Bridge died mid-call: real fetch is still better
        // than a dead catalog.
        realFetch(input, init).then(resolve, reject);
      }
    });
  };
})();
