package com.lagradost.cloudstream3.network

import android.content.Context
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.nicehttp.Requests
import com.strembox.app.DnsSettings
import okhttp3.Cache
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import org.conscrypt.Conscrypt
import java.io.File
import java.security.Security
import java.util.concurrent.TimeUnit

private val defaultHeaders = mapOf("user-agent" to USER_AGENT)

/**
 * Initializes the NiceHttp global client expected by CloudStream extensions.
 *
 * CloudStream performs this from its Application/Activity lifecycle. Mew hosts
 * the CloudStream runtime inside its own process, so the same initialization
 * must be performed explicitly here.
 */
fun Requests.initClient(context: Context) {
    this.baseClient = buildDefaultClient(context)
}

fun buildDefaultClient(context: Context): OkHttpClient {
    // Match CloudStream's Android networking setup. Conscrypt is important for
    // modern TLS interoperability on Android and is installed before OkHttp
    // creates connections.
    runCatching { Security.insertProviderAt(Conscrypt.newProvider(), 1) }

    // DNS from the app-wide DNS system (KING 2026-12-23):
    // the Settings pick (unfiltered DoH providers only)
    // drives CS3 plugins here, addons/metadata through the
    // JS fetch bridge, and the app's own HTTP. The carrier
    // DNS answered blocked plugin hosts with a dead
    // intercept address; DoH resolves the real one, with
    // system DNS as fallback if the endpoint is unreachable.
    val dns = DnsSettings.dns(context)

    return OkHttpClient.Builder()
        .apply { if (dns != null) dns(dns) }
        // Same tuning the app client got 2026-12-24, which
        // the CS3 client missed (KING 2026-12-27: net
        // theek, CS3 loading/install slow): OkHttp's
        // default 5-per-host queued parallel mainPage
        // sections and plugin-internal requests to the
        // same host behind each other, and the 5-idle pool
        // dropped connections so repeat calls paid
        // DNS+TCP+TLS again.
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequestsPerHost = 12
        })
        .connectionPool(
            okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES),
        )
        // Fail fast on dead/blocked hosts: default connect
        // waits held catalog sections for a full minute
        // (KING log 2026-12-23). Per-request plugin timeouts
        // still override these.
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .cache(
            Cache(
                directory = File(context.cacheDir, "cloudstream_http_cache"),
                maxSize = 50L * 1024L * 1024L,
            ),
        )
        .build()
}

fun getHeaders(headers: Map<String, String>, cookie: Map<String, String>): Headers {
    val merged = LinkedHashMap<String, Pair<String, String>>()
    fun putAllNormalized(src: Map<String, String>) {
        for ((k, v) in src) {
            val key = k.trim()
            if (key.isEmpty()) continue
            merged[key.lowercase()] = key to v
        }
    }
    putAllNormalized(defaultHeaders)
    putAllNormalized(headers)
    if (cookie.isNotEmpty()) {
        val cookieValue = cookie.entries.joinToString("; ") { "${it.key}=${it.value}" }
        merged["cookie"] = "Cookie" to cookieValue
    }
    val builder = Headers.Builder()
    for ((_, entry) in merged) {
        runCatching { builder.add(entry.first, entry.second) }
    }
    return builder.build()
}
