package com.strembox.app

import android.content.Context
import okhttp3.Cache
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit

// DNS system (KING 2026-12-23: "Dns system add kro fully
// wire kro. Usme list vhi dns ho jo unblock kre").
//
// The carrier DNS answers blocked plugin/addon hosts with a
// dead intercept address, so catalogs and links die while
// the sites are up. Every provider in this list is an
// unfiltered resolver (no category/malware filtering that
// would block the same hosts again) reached over DNS over
// HTTPS, so the carrier never sees or rewrites the query.
// One pick drives the whole app: CS3 plugins (NiceHttp
// client), Stremio addons + TMDB/Cinemeta metadata (JS
// fetch routed through the native bridge), CS3 repo/plugin
// downloads, link probing and poster images.
//
// If the chosen DoH endpoint itself is unreachable the
// lookup falls back to system DNS, so no provider pick can
// make the app worse than no DNS system at all. "system"
// is the off switch.
object DnsSettings {

    data class Provider(
        val id: String,
        val name: String,
        val sub: String,
        val dohUrl: String?,
        val bootstrap: List<String>,
    )

    val providers = listOf(
        Provider(
            "cloudflare", "Cloudflare",
            "1.1.1.1 · fast, unfiltered",
            "https://cloudflare-dns.com/dns-query",
            listOf("1.1.1.1", "1.0.0.1"),
        ),
        Provider(
            "google", "Google",
            "8.8.8.8 · unfiltered",
            "https://dns.google/dns-query",
            listOf("8.8.8.8", "8.8.4.4"),
        ),
        Provider(
            "quad9", "Quad9 Unfiltered",
            "9.9.9.10 · no filtering",
            "https://dns10.quad9.net/dns-query",
            listOf("9.9.9.10", "149.112.112.10"),
        ),
        Provider(
            "adguard", "AdGuard Unfiltered",
            "94.140.14.140 · no filtering",
            "https://unfiltered.adguard-dns.com/dns-query",
            listOf("94.140.14.140", "94.140.14.141"),
        ),
        Provider(
            "mullvad", "Mullvad",
            "194.242.2.2 · no filtering",
            "https://dns.mullvad.net/dns-query",
            listOf("194.242.2.2"),
        ),
        Provider(
            "system", "System DNS",
            "Off · phone / carrier DNS",
            null,
            emptyList(),
        ),
    )

    private const val PREFS_NAME = "strembox_dns"
    private const val KEY_PROVIDER = "dnsProvider"
    const val DEFAULT_ID = "cloudflare"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE,
    )

    fun currentId(ctx: Context): String {
        val id = prefs(ctx).getString(KEY_PROVIDER, null)
        return if (providers.any { it.id == id }) id!! else DEFAULT_ID
    }

    fun current(ctx: Context): Provider =
        providers.first { it.id == currentId(ctx) }

    fun set(ctx: Context, id: String): Boolean {
        if (providers.none { it.id == id }) return false
        prefs(ctx).edit().putString(KEY_PROVIDER, id).commit()
        synchronized(this) {
            cachedDnsId = null
            cachedDns = null
            sharedClient = null
            sharedClientId = null
        }
        AppLogs.log("DNS", "provider=$id")
        return true
    }

    fun optionsJson(ctx: Context): String {
        val cur = currentId(ctx)
        val arr = JSONArray()
        for (p in providers) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("sub", p.sub)
                    .put("selected", p.id == cur),
            )
        }
        return JSONObject()
            .put("current", cur)
            .put("providers", arr)
            .toString()
    }

    private val dnsPool = java.util.concurrent.Executors.newFixedThreadPool(16) { r ->
        Thread(r, "dns-hedge").apply { isDaemon = true }
    }

    private var cachedDnsId: String? = null
    private var cachedDns: Dns? = null

    // One cached DNS answer for the wrapper in dns().
    // Nested here, not inside the object expression --
    // Kotlin prohibits class declarations there.
    private class DnsCacheEntry(
        val atMs: Long,
        val ttlMs: Long,
        val addrs: List<InetAddress>,
    )

    // The Dns for the current pick, or null for system DNS
    // (callers then leave OkHttp's default in place).
    // Cached per provider: rebuilding the DoH bootstrap
    // client per fetch would throw away its DNS cache.
    fun dns(ctx: Context): Dns? {
        val provider = current(ctx)
        val url = provider.dohUrl ?: return null
        synchronized(this) {
            if (cachedDnsId == provider.id) return cachedDns
        }
        val built = runCatching {
            fun buildDoh(p: Provider): DnsOverHttps {
                val bootstrap = OkHttpClient.Builder()
                    .connectTimeout(3, TimeUnit.SECONDS)
                    .readTimeout(3, TimeUnit.SECONDS)
                    .connectionPool(
                        okhttp3.ConnectionPool(8, 5, TimeUnit.MINUTES),
                    )
                    .build()
                return DnsOverHttps.Builder()
                    .client(bootstrap)
                    .url(p.dohUrl!!.toHttpUrl())
                    .bootstrapDnsHosts(
                        p.bootstrap.map { InetAddress.getByName(it) },
                    )
                    .includeIPv6(false)
                    .build()
            }
            val doh = buildDoh(provider)
            // Hedge resolver (KING log 2026-12-27: dns slow
            // 0.9-1.4s on every host even in 2.4.25): the
            // picked provider stays primary, but a lookup
            // still running after 200ms races the next
            // unfiltered provider and the first answer
            // wins. The old 700ms delay meant a slow
            // primary cost 700ms + the hedge's own round
            // trip, so nothing ever landed under ~900ms.
            // 200ms keeps fast primaries single-query and
            // caps a slow one near the faster endpoint.
            val hedge = buildDoh(
                providers.first { it.id != provider.id && it.dohUrl != null },
            )
            // Prewarm both endpoints off-thread: the first
            // real lookup otherwise pays cold TCP+TLS to
            // the DoH host on top of the query itself.
            for (warm in listOf(doh, hedge)) {
                Thread {
                    runCatching { warm.lookup("example.com") }
                }.apply { isDaemon = true; name = "dns-warm"; start() }
            }
            // In-memory answer cache (KING 2026-12-27: net
            // theek, CS3 loading/install slow). OkHttp's
            // DnsOverHttps POSTs every lookup and caches
            // nothing -- the bootstrap HTTP cache never
            // stored those POSTs -- so every connection to a
            // host outside the small idle pool paid a serial
            // DoH round trip before connect even started,
            // and a throttled DoH endpoint burned the full
            // timeout per hostname before system fallback.
            // Answers now live 5 minutes in memory, same-host
            // lookups dedupe behind one lock, and a failed
            // refresh serves the stale answer instead of
            // dying. Provider change rebuilds this wrapper,
            // so the cache never crosses providers.
            object : Dns {
                private val cache =
                    java.util.concurrent.ConcurrentHashMap<String, DnsCacheEntry>()
                private val lockStripes = Array(64) { Any() }

                private fun raceLookup(hostname: String): List<InetAddress>? {
                    val result =
                        java.util.concurrent.atomic.AtomicReference<List<InetAddress>?>(null)
                    val latch = java.util.concurrent.CountDownLatch(1)
                    val hedgeStarted =
                        java.util.concurrent.atomic.AtomicBoolean(false)
                    fun spawn(dns: Dns, onFail: () -> Unit = {}) {
                        dnsPool.execute {
                            val r = runCatching { dns.lookup(hostname) }
                                .getOrNull()?.takeIf { it.isNotEmpty() }
                            if (r != null) {
                                if (result.compareAndSet(null, r)) {
                                    latch.countDown()
                                }
                            } else {
                                onFail()
                            }
                        }
                    }
                    fun startHedge() {
                        if (hedgeStarted.compareAndSet(false, true)) {
                            spawn(hedge)
                        }
                    }
                    spawn(doh) { startHedge() }
                    if (!latch.await(200, TimeUnit.MILLISECONDS)) {
                        startHedge()
                        latch.await(2800, TimeUnit.MILLISECONDS)
                    }
                    return result.get()
                }

                override fun lookup(hostname: String): List<InetAddress> {
                    val now = System.currentTimeMillis()
                    cache[hostname]?.let {
                        if (now - it.atMs < it.ttlMs) return it.addrs
                    }
                    val lock = lockStripes[(hostname.hashCode() and 0x7fffffff) % lockStripes.size]
                    synchronized(lock) {
                        val again = System.currentTimeMillis()
                        cache[hostname]?.let {
                            if (again - it.atMs < it.ttlMs) return it.addrs
                        }
                        val startedAt = System.currentTimeMillis()
                        val dohResult = raceLookup(hostname)
                        val ms = System.currentTimeMillis() - startedAt
                        if (ms >= 800) {
                            AppLogs.log("NET", "dns slow " + hostname +
                                " ms=" + ms + " ok=" + (dohResult != null))
                        }
                        if (dohResult != null) {
                            cache[hostname] = DnsCacheEntry(
                                System.currentTimeMillis(), 600_000L, dohResult,
                            )
                            return dohResult
                        }
                        // DoH failed: stale answer beats a dead
                        // lookup; system DNS is the last resort
                        // and is cached only briefly so a
                        // recovered DoH endpoint takes over fast
                        // (system may return the carrier
                        // intercept address for blocked hosts).
                        cache[hostname]?.let {
                            // Re-stamp briefly so a down DoH
                            // endpoint is retried at most every
                            // 30s per host, not on every call.
                            cache[hostname] = DnsCacheEntry(
                                System.currentTimeMillis(), 30_000L, it.addrs,
                            )
                            return it.addrs
                        }
                        val system = Dns.SYSTEM.lookup(hostname)
                        cache[hostname] = DnsCacheEntry(
                            System.currentTimeMillis(), 30_000L, system,
                        )
                        return system
                    }
                }
            }
        }.getOrNull()
        synchronized(this) {
            cachedDnsId = provider.id
            cachedDns = built
        }
        return built
    }

    private var sharedClient: OkHttpClient? = null
    private var sharedClientId: String? = null

    // Shared client for the app's own HTTP (JS fetch bridge,
    // link probe, share poster, release worker, poster
    // images): one pool + the picked DNS. Callers that need
    // different timeouts/redirects newBuilder() off it.
    fun client(ctx: Context): OkHttpClient {
        val id = currentId(ctx)
        synchronized(this) {
            sharedClient?.let { if (sharedClientId == id) return it }
        }
        val built = OkHttpClient.Builder()
            .apply { dns(ctx)?.let { dns(it) } }
            // OkHttp's default 5-per-host queued addon link
            // fetches behind catalog/metadata calls to the
            // same host; the JS timeout burned in the queue
            // and fetching ended with links missing (KING
            // 2026-12-24). Total cap stays the default 64.
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequestsPerHost = 12
            })
            // Default pool keeps only 5 idle connections;
            // catalog/addon/plugin-download hosts churn past
            // that, so repeat calls paid DNS+TCP+TLS again
            // (KING 2026-12-27 CS3 slow on good net).
            .connectionPool(okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .cache(
                Cache(
                    directory = File(ctx.cacheDir, "app_http_cache"),
                    maxSize = 50L * 1024L * 1024L,
                ),
            )
            .build()
        synchronized(this) {
            sharedClient = built
            sharedClientId = id
        }
        return built
    }

    // Live ping for the Settings picker (KING 2026-12-27:
    // "hr dns pr live ping show honi chahiye"): one timed
    // DoH lookup per provider, all in parallel, repeat
    // while the sheet is open. Per-provider DoH clients
    // are kept so repeat pings measure the warm round
    // trip the app actually pays, not a fresh TLS
    // handshake every time. System DNS pings through the
    // platform resolver. Results land in pingResults;
    // JS polls pingsJson() and re-kicks startPing().
    private val pingClients =
        java.util.concurrent.ConcurrentHashMap<String, Dns>()
    private val pingResults =
        java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var pingRunning = false

    fun startPing() {
        if (pingRunning) return
        pingRunning = true
        val pending = java.util.concurrent.atomic.AtomicInteger(providers.size)
        for (p in providers) {
            Thread {
                try {
                    val dns = runCatching {
                        pingClients.computeIfAbsent(p.id) {
                            if (p.dohUrl == null) Dns.SYSTEM else DnsOverHttps.Builder()
                                .client(
                                    OkHttpClient.Builder()
                                        .connectTimeout(3, TimeUnit.SECONDS)
                                        .readTimeout(3, TimeUnit.SECONDS)
                                        .connectionPool(
                                            okhttp3.ConnectionPool(2, 5, TimeUnit.MINUTES),
                                        )
                                        .build(),
                                )
                                .url(p.dohUrl.toHttpUrl())
                                .bootstrapDnsHosts(
                                    p.bootstrap.map { InetAddress.getByName(it) },
                                )
                                .includeIPv6(false)
                                .build()
                        }
                    }.getOrNull()
                    if (dns == null) {
                        pingResults[p.id] = -1L
                    } else {
                        val t0 = System.nanoTime()
                        val ok = runCatching { dns.lookup("example.com") }
                            .getOrNull()?.isNotEmpty() == true
                        pingResults[p.id] =
                            if (ok) (System.nanoTime() - t0) / 1_000_000 else -1L
                    }
                } finally {
                    if (pending.decrementAndGet() == 0) pingRunning = false
                }
            }.apply { isDaemon = true; name = "dns-ping"; start() }
        }
    }

    fun pingsJson(): String {
        val obj = JSONObject()
        for (p in providers) {
            pingResults[p.id]?.let { obj.put(p.id, it) }
        }
        return obj.toString()
    }

    fun evictIdleConnections() {
        val c = synchronized(this) { sharedClient } ?: return
        runCatching { c.connectionPool.evictAll() }
    }
}
