package com.lagradost.cloudstream3.network

import android.content.Context
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.nicehttp.Requests
import okhttp3.Cache
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import org.conscrypt.Conscrypt
import java.io.File
import java.net.InetAddress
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

    // DNS over HTTPS first, system DNS as fallback (KING
    // 2026-12-23): the carrier DNS answered two unrelated
    // plugin hosts with the same dead intercept address, so
    // every catalog section timed out connecting while the
    // sites themselves were up - cached rows were all that
    // showed, then nothing. DoH resolves the real address;
    // if the DoH endpoint itself is unreachable the lookup
    // falls back to system DNS, so no plugin gets worse
    // than before. Short bootstrap timeouts keep that
    // fallback fast, and the bootstrap cache honours DNS
    // TTLs so repeat lookups stay local.
    val dns = runCatching {
        val bootstrap = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .cache(
                Cache(
                    directory = File(context.cacheDir, "cloudstream_dns_cache"),
                    maxSize = 5L * 1024L * 1024L,
                ),
            )
            .build()
        val doh = DnsOverHttps.Builder()
            .client(bootstrap)
            .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("1.1.1.1"),
                InetAddress.getByName("1.0.0.1"),
            )
            .includeIPv6(false)
            .build()
        object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                runCatching { doh.lookup(hostname) }
                    .getOrElse { Dns.SYSTEM.lookup(hostname) }
        }
    }.getOrNull()

    return OkHttpClient.Builder()
        .apply { if (dns != null) dns(dns) }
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
    val cookieHeader = if (cookie.isEmpty()) {
        emptyMap()
    } else {
        mapOf("Cookie" to cookie.entries.joinToString(" ") { "${it.key}=${it.value};" })
    }
    return (defaultHeaders + headers + cookieHeader).toHeaders()
}
