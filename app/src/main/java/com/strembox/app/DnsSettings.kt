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

    // Multi-process + commit like PlayerPrefs: the player
    // process builds its own CS3 client for episode-switch
    // fetches and must read the same pick the home process
    // saved, not a stale per-process cache.
    @Suppress("DEPRECATION")
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS,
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

    private var cachedDnsId: String? = null
    private var cachedDns: Dns? = null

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
            val bootstrap = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .cache(
                    Cache(
                        directory = File(ctx.cacheDir, "dns_bootstrap_cache"),
                        maxSize = 5L * 1024L * 1024L,
                    ),
                )
                .build()
            val doh = DnsOverHttps.Builder()
                .client(bootstrap)
                .url(url.toHttpUrl())
                .bootstrapDnsHosts(
                    provider.bootstrap.map { InetAddress.getByName(it) },
                )
                .includeIPv6(false)
                .build()
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    runCatching { doh.lookup(hostname) }
                        .getOrElse { Dns.SYSTEM.lookup(hostname) }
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

    fun evictIdleConnections() {
        val c = synchronized(this) { sharedClient } ?: return
        runCatching { c.connectionPool.evictAll() }
    }
}
