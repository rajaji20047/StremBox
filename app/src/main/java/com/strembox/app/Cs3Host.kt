package com.strembox.app

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.content.res.Resources
import com.lagradost.api.setContext
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SettingsJson
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.initClient
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.utils.extractorApis
import dalvik.system.DexClassLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.ZipFile

// CS3 (CloudStream) host: the user adds repos/providers
// themselves; nothing is bundled. The plugin .cs3 file lives in the
// app's private folder and is loaded with DexClassLoader.
object Cs3Host {
    // Bounded pool: a cached pool grows a thread per queued
    // op, and every plugin scrape holds its page/DOM in
    // memory -- during playback that stack of catalog/link
    // scrapes is memory the player needs (OOM kill, KING
    // 2026-12-23). Four concurrent ops is plenty; the rest
    // queue. Coroutine work inside an op runs on its own
    // dispatchers, so this cannot deadlock an op.
    private val io = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "cs3").apply { isDaemon = true }
    }
    // Catalog ops get their own small pool: mainPage queued
    // behind detail warming / search / link scrapes on the
    // shared pool, so the home catalog started late and its
    // JS timeout burned while it sat in the queue (KING
    // 2026-12-23 catalog loading problem). Two threads so a
    // provider switch fetch is not stuck behind the previous
    // pick's fetch either.
    private val catalogIo = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "cs3-catalog").apply { isDaemon = true }
    }
    // Background detail warming gets its own single low-priority
    // thread so prefetch loads/timeouts never queue user taps,
    // cross-searches, or link fetching behind them.
    private val prefetchIo = Executors.newFixedThreadPool(1) { r ->
        Thread(r, "cs3-prefetch").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    // Links/search get their own priority pool (KING log
    // 2026-12-26): detail loads of titles browsed earlier
    // ran 40-48s on the shared pool and the link picker
    // queued 28s behind them (picker 42s total). Four
    // threads matches the JS cross-link worker cap, so a
    // picker/search never waits on a detail scrape.
    private val priorityIo = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "cs3-priority").apply { isDaemon = true }
    }
    // Installs get their own pool (KING 2026-12-27): they
    // queued on the shared io pool behind detail loads
    // whose threads wait out a 15s load budget, so tapping
    // Install could sit idle before the download even
    // started. Two threads: parallel update installs still
    // run together, a third queues briefly.
    private val installIo = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "cs3-install").apply { isDaemon = true }
    }
    // In-flight plugin download calls, tracked so player
    // open cancels them like every other CS3 network call
    // (KING log 2026-12-27: an install download ran 125s
    // straight through playback; cancelNetwork only
    // cancelled the NiceHttp client, and the download
    // rides the app client on an untracked pool thread).
    private val activeInstallCalls =
        ConcurrentHashMap.newKeySet<okhttp3.Call>()
    private val installGen = java.util.concurrent.atomic.AtomicInteger(0)
    private val linkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private class ActiveLink(val job: Job, val done: CompletableDeferred<Unit>)
    private val activeLinkJobs = ConcurrentHashMap<String, ActiveLink>()
    private val prefetchGen = java.util.concurrent.atomic.AtomicInteger(0)
    private val activePrefetchJobs = ConcurrentHashMap.newKeySet<ActiveLink>()
    // Non-prefetch detail loads, tracked so a picker/tab
    // switch can cancel the stale ones (titles browsed
    // earlier) instead of only prefetch-flagged loads.
    private val activeDetailJobs = ConcurrentHashMap.newKeySet<ActiveLink>()
    private val activeCatalogJobs = ConcurrentHashMap.newKeySet<ActiveLink>()
    private val loaded = linkedMapOf<String, Loaded>()
    private val loadLocks = ConcurrentHashMap<String, Any>()
    // Serializes all mutations to CloudStream's shared PluginManager /
    // APIHolder.allProviders globals so concurrent plugin loads never
    // capture or remove another plugin's providers.
    private val pluginRegistryLock = Any()
    @Volatile private var hostReady = false
    @Volatile private var extractorInitDone = false
    private val prepareLock = Any()
    private var activityRef: WeakReference<Activity>? = null
    // Strong reference to the identity context is essential:
    // CloudStreamApp and setContext both keep a WeakReference, so
    // once the local context variable was GC'd, the plugin's
    // catalog/links calls got a null context and fetches came back
    // empty/failed (KING 2026-12-23: catalog+links not fetching).
    @Volatile private var identityContext: Context? = null

    private fun identity(ctx: Context): Context {
        identityContext?.let { return it }
        val made = IdentityContext(ctx.applicationContext)
        identityContext = made
        return made
    }

    private class Loaded(val file: File, val instance: BasePlugin, val providers: List<MainAPI>)

    private class IdentityContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = "com.lagradost.cloudstream3"
        override fun getApplicationContext(): Context = this
    }

    // Player opening: drop every in-flight/queued CS3 HTTP
    // call in this (home) process. A catalog fetch started
    // before Play kept connecting through playback (KING log
    // 2026-12-23 22:52:43, op fail mid-playback) holding
    // sockets/threads/pages in the home process while the
    // vendor killer counted the app. Episode-switch fetches
    // run in the player process on its own client, untouched.
    fun cancelPrefetch(): Int {
        prefetchGen.incrementAndGet()
        val list = activePrefetchJobs.toList()
        activePrefetchJobs.clear()
        list.forEach {
            it.done.complete(Unit)
            runCatching { it.job.cancel() }
        }
        if (list.isNotEmpty()) {
            AppLogs.log("CS3", "prefetch cancelled count=" + list.size)
        }
        // Stale detail loads too (KING log 2026-12-26): the
        // loads that starved the picker were touch-down /
        // detail loads, not prefetch-flagged, so cancelling
        // prefetch alone freed nothing. Snapshot only: cross
        // detail loads started after the picker opened are
        // not in this list and keep running.
        val stale = activeDetailJobs.toList()
        activeDetailJobs.clear()
        stale.forEach {
            it.done.complete(Unit)
            runCatching { it.job.cancel() }
        }
        if (stale.isNotEmpty()) {
            AppLogs.log("CS3", "stale detail cancelled count=" + stale.size)
        }
        return list.size + stale.size
    }

    fun cancelNetwork() {
        AppLogs.log("CS3", "network cancel (player open)")
        cancelPrefetch()
        val jobs = activeLinkJobs.values.toList()
        activeLinkJobs.clear()
        jobs.forEach {
            it.done.complete(Unit)
            runCatching { it.job.cancel() }
        }
        val catJobs = activeCatalogJobs.toList()
        activeCatalogJobs.clear()
        catJobs.forEach {
            it.done.complete(Unit)
            runCatching { it.job.cancel() }
        }
        runCatching { app.baseClient.dispatcher.cancelAll() }
        // Plugin installs too: bump the generation so a
        // queued install never starts and a running one's
        // retry loop stops, then cancel its download calls.
        installGen.incrementAndGet()
        val installCalls = activeInstallCalls.toList()
        installCalls.forEach { runCatching { it.cancel() } }
        if (installCalls.isNotEmpty()) {
            AppLogs.log("CS3", "install cancelled count=" + installCalls.size)
        }
        // Unload loaded plugins for playback (KING log
        // 2026-12-26): they stayed resident through
        // playback while the vendor cap counts the whole
        // app. Player and home share one process now
        // (KING 2026-12-27); an episode-switch link fetch
        // reloads its plugin on demand in this same host,
        // and the next op after return does the same.
        val ids = synchronized(loaded) { loaded.keys.toList() }
        ids.forEach { runCatching { unload(it) } }
        if (ids.isNotEmpty()) {
            AppLogs.log("CS3", "plugins unloaded for playback count=" + ids.size)
        }
    }

    // DNS pick changed in Settings (KING 2026-12-23): the
    // NiceHttp client holds its Dns from build time, so
    // rebuild it live -- no app restart, the next catalog/
    // link fetch already resolves through the new provider.
    // In-flight calls on the old client are cancelled; they
    // were resolving through the old DNS anyway.
    fun refreshDns(ctx: Context) {
        if (!hostReady) return
        runCatching { app.baseClient.dispatcher.cancelAll() }
        runCatching { app.initClient(ctx.applicationContext) }
            .onSuccess { AppLogs.log("CS3", "dns refresh ok") }
            .onFailure { AppLogs.log("CS3", "dns refresh fail: " + it.message) }
    }

    fun attach(activity: Activity) {
        activityRef = WeakReference(activity)
        CommonActivity.setActivityInstance(activity)
    }

    private fun dir(ctx: Context): File = File(ctx.filesDir, "cs3").apply { mkdirs() }
    private fun fileFor(ctx: Context, id: String): File =
        File(dir(ctx), id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".cs3")

    // Adult content (KING 2026-12-25): some plugins check
    // MainAPI.settingsForProvider.enableAdult and throw
    // "Content blocked by the NSFW filter" when it is off.
    // The host never set it, so it stayed at the library
    // default (off) with no way to turn it on. Settings
    // toggle drives it now; default off, KING turns it on.
    // Multi-process prefs + commit: episode-switch link
    // fetch runs in the player process and must read the
    // same value.
    fun adultEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(
            "cs3_settings",
            Context.MODE_PRIVATE,
        ).getBoolean("adult_content", false)

    fun setAdultEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(
            "cs3_settings",
            Context.MODE_PRIVATE,
        ).edit().putBoolean("adult_content", on).commit()
        AppLogs.log("SETTINGS", "adult content=" + if (on) "on" else "off")
        applyAdultSetting(ctx)
    }

    private fun applyAdultSetting(ctx: Context) {
        runCatching {
            MainAPI.settingsForProvider =
                SettingsJson(enableAdult = adultEnabled(ctx))
        }
    }

    private fun prepare(ctx: Context) {
        // Every op, not just first init: a Settings toggle
        // (or the player process starting later) must take
        // effect on the very next plugin call, no restart.
        applyAdultSetting(ctx)
        val identity = identity(ctx)
        CloudStreamApp.context = identity
        setContext(WeakReference(identity))
        // Double-checked under lock (KING log 2026-12-26):
        // parallel first ops both saw hostReady=false and
        // initClient ran twice on restart.
        if (!hostReady) synchronized(prepareLock) {
        if (!hostReady) {
            // If init fails, do not set hostReady true; otherwise
            // the NiceHttp client is never created and every
            // catalog/link fetch keeps failing.
            val initStartedAt = System.currentTimeMillis()
            val ok = runCatching { app.initClient(ctx.applicationContext) }
                .onSuccess {
                    AppLogs.log("CS3", "host init ok ms=" +
                        (System.currentTimeMillis() - initStartedAt))
                }
                .onFailure { AppLogs.log("CS3", "initClient fail: " + it.message) }
                .isSuccess
            // 30s, not 60: a dead/blocked host burned a full
            // minute per section connect (KING log 2026-12-23
            // 22:44-22:54, HDHub4U/Hdmovie2 ETIMEDOUT after
            // 60000ms again and again) and the socket stayed
            // open past the 45s section cap. One HTTP request
            // still gets a generous 30s; plugins that pass
            // their own timeout keep it.
            runCatching { app.defaultTimeOut = 30L }
            hostReady = ok
        }
        }
    }

    // JS bridge: every call in the background, reply via callback.
    fun call(activity: Activity, requestId: String, json: String, reply: (String, String) -> Unit) {
        val req = runCatching { JSONObject(json) }.getOrElse { JSONObject() }
        val op = req.optString("op")
        // Cancel runs inline so it never queues behind the hung op it stops.
        if (op == "cancel") {
            val targetId = req.optString("targetId")
            val cancelled = targetId.isNotBlank() && activeLinkJobs.remove(targetId)?.let {
                it.done.complete(Unit)
                it.job.cancel()
                true
            } == true
            if (cancelled) AppLogs.log("CS3", "links cancelled id=$targetId")
            reply(requestId, JSONObject().put("ok", true).put("cancelled", cancelled).toString())
            return
        }
        if (op == "cancelPrefetch") {
            val count = cancelPrefetch()
            reply(requestId, JSONObject().put("ok", true).put("cancelled", count).toString())
            return
        }
        val isPrefetch = op == "load" && req.optBoolean("prefetch", false)
        val pfGen = if (isPrefetch) prefetchGen.get() else 0
        val pool = when {
            op == "mainPage" || op == "providers" -> catalogIo
            isPrefetch -> prefetchIo
            op == "links" || op == "search" -> priorityIo
            op == "install" -> installIo
            else -> io
        }
        // Install generation at enqueue: if the player opens
        // while this install sits in the queue, the bumped
        // generation stops it starting during playback.
        val genAtEnqueue = installGen.get()
        // The JS timeout starts when the call is made, not
        // when a thread picks it up: mainPage budgets from
        // enqueue so queue + plugin load cannot push the
        // final reply past the JS timeout, where it would be
        // dropped and the catalog lost despite succeeding.
        val enqueuedAt = System.currentTimeMillis()
        pool.execute {
            if (isPrefetch && pfGen != prefetchGen.get()) {
                reply(requestId, JSONObject().put("ok", false).put("error", "cancelled").toString())
                return@execute
            }
            val startedAt = System.currentTimeMillis()
            val queueMs = startedAt - enqueuedAt
            val who = listOf(req.optString("name"), req.optString("provider"))
                .filter { it.isNotBlank() }.joinToString("/")
            // Install timing evidence (KING 2026-12-25): the
            // queue wait is part of why install feels slow.
            if (op == "install" || queueMs >= 1000) {
                AppLogs.log("CS3", "op start " + op + " " + who +
                    " queueMs=" + queueMs)
            }
            val out = try {
                // Live catalog (KING 2026-12-23): mainPage emits
                // each section as it lands on this same request
                // id, marked partial; the return value is still
                // the complete final reply.
                handle(activity, req, requestId, enqueuedAt, genAtEnqueue) { partial ->
                    reply(requestId, partial.toString())
                }
            } catch (t: Throwable) {
                AppLogs.log(
                    "CS3",
                    "op fail " + op + " " + who + " ms=" +
                        (System.currentTimeMillis() - startedAt) + ": " +
                        (t.message ?: t.javaClass.simpleName),
                )
                val chain = generateSequence(t) { it.cause }.take(4)
                    .map { it.message ?: it.javaClass.simpleName }.distinct()
                    .joinToString(" <- ")
                JSONObject().put("ok", false).put("error", chain)
            }
            if (op == "install" || op == "remove" || op == "providers" ||
                op == "load" || op == "settings"
            ) {
                AppLogs.log("CS3", "op done " + op + " " + who +
                    " ok=" + out.optBoolean("ok") + " ms=" +
                    (System.currentTimeMillis() - startedAt))
            }
            reply(requestId, out.toString())
        }
    }

    private fun handle(
        activity: Activity,
        req: JSONObject,
        requestId: String,
        enqueuedAt: Long,
        genAtEnqueue: Int,
        emit: (JSONObject) -> Unit,
    ): JSONObject {
        val ctx = activity.applicationContext
        prepare(ctx)
        return when (req.optString("op")) {
            "install" -> install(ctx, req, genAtEnqueue)
            "remove" -> remove(ctx, req)
            "providers" -> providers(ctx, req)
            "mainPage" -> mainPage(ctx, req, emit, enqueuedAt)
            "search" -> search(ctx, req)
            "load" -> load(ctx, req)
            "links" -> links(ctx, req, requestId, emit)
            "settings" -> openSettings(activity, req)
            else -> JSONObject().put("ok", false).put("error", "unknown op")
        }
    }

    // Plugin download (KING log 2026-12-27): 289 KB took
    // 125s of body time on one connection (~2.3 KB/s
    // trickle; the 20s read timeout never fired because
    // bytes kept arriving). Repo hosts throttle per
    // connection, so a range-capable server gets parallel
    // segment downloads, and every stream carries a
    // throughput watchdog: a connection crawling under the
    // floor after 6s is aborted and retried fresh instead
    // of trickling for minutes.
    private fun <T> trackedInstallCall(
        client: okhttp3.OkHttpClient,
        request: okhttp3.Request,
        block: (okhttp3.Response) -> T,
    ): T {
        val call = client.newCall(request)
        activeInstallCalls.add(call)
        try {
            return call.execute().use(block)
        } finally {
            activeInstallCalls.remove(call)
        }
    }

    private fun copyWithWatchdog(
        input: java.io.InputStream,
        outFile: File,
        expectedBytes: Long,
        gen: Int,
        minBytesPerSec: Long,
    ): Long {
        var total = 0L
        val startedAt = System.currentTimeMillis()
        val buf = ByteArray(32768)
        input.use { ins ->
            outFile.outputStream().use { outs ->
                while (true) {
                    if (gen != installGen.get()) {
                        throw PluginDownloadException("cancelled", false)
                    }
                    val n = ins.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    outs.write(buf, 0, n)
                    total += n
                    val elapsed = System.currentTimeMillis() - startedAt
                    if (elapsed > 6000 &&
                        total * 1000 / elapsed < minBytesPerSec &&
                        (expectedBytes < 0 || expectedBytes - total > 16384)
                    ) {
                        throw PluginDownloadException(
                            "Download slow " + (total * 1000 / elapsed) + " B/s",
                            true,
                        )
                    }
                }
            }
        }
        return total
    }

    private fun downloadPlugin(
        ctx: Context,
        name: String,
        url: String,
        tmp: File,
        attempt: Int,
        gen: Int,
    ) {
        if (gen != installGen.get()) {
            throw PluginDownloadException("cancelled", false)
        }
        // Plugin download through the app DNS system too: a
        // blocked repo host must resolve like catalogs do.
        val client = DnsSettings.client(ctx).newBuilder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(75, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        fun makeRequest(range: String?): okhttp3.Request {
            val builder = okhttp3.Request.Builder()
                .url(url)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36",
                )
                .header("Accept", "*/*")
                // Retry must not serve a stale cached copy.
                .apply { if (attempt > 1) header("Cache-Control", "no-cache") }
            if (range != null) builder.header("Range", range)
            return builder.build()
        }
        val startedAt = System.currentTimeMillis()
        var expected = -1L
        var segments = 1
        var done = false
        tmp.delete()
        // Probe range support with one byte: a 206 reply
        // carries the total size for segmenting; a 200
        // reply is the whole file and streams as-is.
        trackedInstallCall(client, makeRequest("bytes=0-0")) { response ->
            if (!response.isSuccessful) {
                val retryable = response.code == 408 || response.code == 429 ||
                    response.code in 500..504
                throw PluginDownloadException(
                    "Download failed HTTP ${response.code}", retryable,
                )
            }
            if (response.code == 206) {
                expected = response.header("Content-Range")
                    ?.substringAfter('/')?.toLongOrNull() ?: -1L
            } else {
                val body = response.body
                    ?: error("Download failed: empty body")
                expected = body.contentLength()
                copyWithWatchdog(body.byteStream(), tmp, expected, gen, 4096)
                done = true
            }
        }
        if (!done && expected >= 131072) {
            segments = if (expected >= 262144) 8 else 4
            val partSize = (expected + segments - 1) / segments
            val pool = Executors.newFixedThreadPool(segments) { r ->
                Thread(r, "cs3-dl").apply { isDaemon = true }
            }
            try {
                val futures = (0 until segments).map { i ->
                    pool.submit(java.util.concurrent.Callable<Long> {
                        val start = i * partSize
                        val end = minOf(expected - 1, start + partSize - 1)
                        val part = File(tmp.parentFile, tmp.name + ".part" + i)
                        var lastErr: Throwable? = null
                        for (segAttempt in 1..2) {
                            try {
                                trackedInstallCall(
                                    client,
                                    makeRequest("bytes=$start-$end"),
                                ) { resp ->
                                    if (resp.code != 206) {
                                        throw PluginDownloadException(
                                            "Range not honoured HTTP " + resp.code,
                                            true,
                                        )
                                    }
                                    val body = resp.body
                                        ?: error("Download failed: empty body")
                                    val got = copyWithWatchdog(
                                        body.byteStream(), part,
                                        end - start + 1, gen, 1024,
                                    )
                                    if (got != end - start + 1) {
                                        throw PluginDownloadException(
                                            "Segment incomplete " + got +
                                                "/" + (end - start + 1),
                                            true,
                                        )
                                    }
                                }
                                lastErr = null
                                break
                            } catch (t: Throwable) {
                                lastErr = t
                                if (gen != installGen.get()) throw t
                                if (segAttempt < 2) Thread.sleep(500)
                            }
                        }
                        lastErr?.let { throw it }
                        end - start + 1
                    })
                }
                futures.forEach { it.get() }
                tmp.outputStream().use { outs ->
                    for (i in 0 until segments) {
                        val part = File(tmp.parentFile, tmp.name + ".part" + i)
                        part.inputStream().use { it.copyTo(outs) }
                    }
                }
                done = true
            } catch (e: java.util.concurrent.ExecutionException) {
                throw e.cause ?: e
            } finally {
                pool.shutdownNow()
                for (i in 0 until segments) {
                    File(tmp.parentFile, tmp.name + ".part" + i).delete()
                }
            }
        }
        if (!done) {
            // Small file or unknown total: one plain stream.
            trackedInstallCall(client, makeRequest(null)) { response ->
                if (!response.isSuccessful) {
                    val retryable = response.code == 408 ||
                        response.code == 429 || response.code in 500..504
                    throw PluginDownloadException(
                        "Download failed HTTP ${response.code}", retryable,
                    )
                }
                val body = response.body
                    ?: error("Download failed: empty body")
                if (expected < 0) expected = body.contentLength()
                copyWithWatchdog(body.byteStream(), tmp, expected, gen, 4096)
            }
        }
        AppLogs.log("CS3", "install " + name +
            " download attempt=" + attempt +
            " bytes=" + tmp.length() + " expected=" + expected +
            " segments=" + segments +
            " bodyMs=" + (System.currentTimeMillis() - startedAt) +
            " ms=" + (System.currentTimeMillis() - startedAt))
        // Adhoori file zip-validate par jaakar fail hoti thi;
        // length pehle check ho to retry turant trigger hota hai.
        if (expected > 0 && tmp.length() != expected) {
            throw PluginDownloadException(
                "Download incomplete " + tmp.length() + "/" + expected, true,
            )
        }
        if (tmp.length() == 0L) {
            throw PluginDownloadException("Download failed: empty file", true)
        }
    }

    private class PluginDownloadException(
        message: String,
        val retryable: Boolean,
    ) : Exception(message)

    private fun install(ctx: Context, req: JSONObject, gen: Int): JSONObject {
        // Player opened while this install queued: never
        // start a download during playback.
        if (gen != installGen.get()) {
            throw PluginDownloadException("cancelled", false)
        }
        val installStartedAt = System.currentTimeMillis()
        val id = req.getString("id")
        val url = req.getString("url")
        require(url.startsWith("http://") || url.startsWith("https://")) { "Invalid plugin URL" }
        val dest = fileFor(ctx, id)
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        val bak = File(dest.parentFile, dest.name + ".bak")
        // Auto-retry (KING log 2026-12-27): download
        // abort / adhoori file par install seedha fail ho
        // jata tha aur manual retry par ho jata tha. Ab wahi
        // retry khud chalta hai; genuine invalid plugin
        // (manifest/dex/class missing) retry nahi hota.
        var attempt = 0
        while (true) {
            attempt++
            try {
                downloadPlugin(ctx, req.optString("name", id), url, tmp, attempt, gen)
                // .cs3 = zip: manifest.json + classes.dex are both required,
                // and pluginClassName must not be empty. A bad file must not kill
                // the running plugin, so check before swapping.
                ZipFile(tmp).use { zip ->
                    val manifestEntry = zip.getEntry("manifest.json")
                        ?: error("Invalid plugin file: no manifest.json")
                    require(zip.getEntry("classes.dex") != null) { "Invalid plugin file: no classes.dex" }
                    val manifest = JSONObject(zip.getInputStream(manifestEntry).bufferedReader().readText())
                    require(manifest.optString("pluginClassName").isNotBlank()) {
                        "Invalid plugin file: no pluginClassName"
                    }
                }
                break
            } catch (t: Throwable) {
                val retryable = when (t) {
                    is PluginDownloadException -> t.retryable
                    // Truncated download: zip cannot even open.
                    is java.util.zip.ZipException -> true
                    is java.io.IOException -> true
                    else -> false
                }
                if (!retryable || attempt >= 3 || gen != installGen.get()) throw t
                AppLogs.log("CS3", "install " + req.optString("name", id) +
                    " retry attempt=" + (attempt + 1) +
                    " after " + (t.message ?: t.javaClass.simpleName))
                tmp.delete()
                Thread.sleep(500)
            }
        }
        AppLogs.log("CS3", "install " + req.optString("name", id) +
            " validate ok ms=" +
            (System.currentTimeMillis() - installStartedAt))
        unload(id)
        bak.delete()
        val hadOld = dest.exists()
        if (hadOld) {
            dest.setWritable(true)
            dest.renameTo(bak)
        }
        try {
            require(tmp.renameTo(dest)) { "Save failed" }
            // Android 14+: a dynamically loaded dex must be
            // read-only, otherwise loading fails.
            dest.setReadOnly()
            val loadStartedAt = System.currentTimeMillis()
            val loadedPlugin = loadPlugin(ctx, id, req.optString("name", id), url)
            AppLogs.log("CS3", "install " + req.optString("name", id) +
                " load providers=" + loadedPlugin.providers.size +
                " loadMs=" + (System.currentTimeMillis() - loadStartedAt) +
                " totalMs=" + (System.currentTimeMillis() - installStartedAt))
            bak.delete()
            return JSONObject().put("ok", true)
                .put("providers", providerNames(loadedPlugin))
        } catch (t: Throwable) {
            // If the new plugin did not load, restore the old one.
            unload(id)
            dest.setWritable(true)
            dest.delete()
            if (hadOld && bak.exists()) {
                bak.renameTo(dest)
                dest.setReadOnly()
            }
            throw t
        }
    }

    private fun remove(ctx: Context, req: JSONObject): JSONObject {
        val id = req.getString("id")
        unload(id)
        val f = fileFor(ctx, id)
        f.setWritable(true)
        f.delete()
        File(f.parentFile, f.name + ".tmp").delete()
        File(f.parentFile, f.name + ".bak").delete()
        File(dir(ctx), "native/" + id.replace(Regex("[^A-Za-z0-9._-]"), "_"))
            .deleteRecursively()
        AppLogs.log("CS3", "plugin removed " + req.optString("name", id))
        return JSONObject().put("ok", true)
    }

    private fun unload(id: String) {
        val lp = synchronized(pluginRegistryLock) {
            synchronized(loaded) { loaded.remove(id) }?.also { removed ->
                val filePath = removed.file.absolutePath
                removed.providers.forEach { api ->
                    if (api.sourcePlugin.isNullOrBlank() || api.sourcePlugin == filePath) {
                        runCatching { APIHolder.allProviders.remove(api) }
                        runCatching { APIHolder.removePluginMapping(api) }
                    }
                }
                PluginManager.unregister(filePath)
            }
        }
        if (lp != null) runCatching { lp.instance.beforeUnload() }
    }

    private fun loadPlugin(ctx: Context, id: String, name: String, url: String?): Loaded {
        // Load a plugin only once; parallel calls must not create
        // duplicate providers.
        val lock = loadLocks.computeIfAbsent(id) { Any() }
        synchronized(lock) {
            synchronized(loaded) { loaded[id]?.let { return it } }
            return loadPluginLocked(ctx, id, name, url)
        }
    }

    private fun loadPluginLocked(ctx: Context, id: String, name: String, url: String?): Loaded {
        val loadStartedAt = System.currentTimeMillis()
        val file = fileFor(ctx, id)
        require(file.isFile) { "Plugin not installed" }
        // Android 14+ dynamic dex and Android 17 native libs
        // must be read-only; older installs may still be writable.
        if (file.canWrite()) file.setReadOnly()
        var hasResources = false
        val manifest = ZipFile(file).use { zip ->
            val entry = zip.getEntry("manifest.json") ?: error("No manifest.json")
            hasResources = zip.getEntry("resources.arsc") != null
            JSONObject(zip.getInputStream(entry).bufferedReader().readText())
        }
        val className = manifest.optString("pluginClassName").ifBlank { error("No pluginClassName") }
        // Extract the plugin's bundled native libs (jni/<abi>/*.so)
        // into the library search path; otherwise loadLibrary fails.
        val nativeDir = extractNativeLibs(ctx, id, file)
        AppLogs.log("CS3", "plugin load " + name + " manifest/native ms=" +
            (System.currentTimeMillis() - loadStartedAt))
        val optimizedDir = File(ctx.codeCacheDir, "cs3").apply { mkdirs() }
        val loader = DexClassLoader(
            file.absolutePath,
            optimizedDir.absolutePath,
            nativeDir?.absolutePath ?: ctx.applicationInfo.nativeLibraryDir,
            ctx.classLoader,
        )
        val cls = loader.loadClass(className)
        require(BasePlugin::class.java.isAssignableFrom(cls)) { "Not a CS3 plugin" }
        @Suppress("UNCHECKED_CAST")
        val instance = (cls as Class<out BasePlugin>).getDeclaredConstructor().newInstance()
        instance.filename = file.absolutePath
        AppLogs.log("CS3", "plugin load " + name + " dex/class ms=" +
            (System.currentTimeMillis() - loadStartedAt))
        val identity = identity(ctx)
        CloudStreamApp.context = identity
        setContext(WeakReference(identity))
        if ((hasResources || manifest.optBoolean("requiresResources")) && instance is Plugin) {
            runCatching {
                val assets = AssetManager::class.java.getDeclaredConstructor().newInstance()
                AssetManager::class.java.getMethod("addAssetPath", String::class.java)
                    .invoke(assets, file.absolutePath)
                instance.resources = Resources(assets, ctx.resources.displayMetrics, ctx.resources.configuration)
            }
        }
        val filePath = file.absolutePath
        val providers: List<MainAPI>
        synchronized(pluginRegistryLock) {
            val before = APIHolder.allProviders.toSet()
            PluginManager.currentlyLoading = name
            PluginManager.register(
                PluginData(name, url, true, filePath, manifest.optInt("version", 0)),
                instance,
            )
            try {
                if (instance is Plugin) instance.load(identity) else instance.load()
            } catch (t: Throwable) {
                // A half-loaded plugin must not stay in the registry; only
                // remove providers owned by this plugin.
                PluginManager.unregister(filePath)
                APIHolder.allProviders
                    .filter {
                        it.sourcePlugin == filePath ||
                            (it !in before && it.sourcePlugin.isNullOrBlank())
                    }
                    .forEach { api ->
                        runCatching { APIHolder.allProviders.remove(api) }
                        runCatching { APIHolder.removePluginMapping(api) }
                    }
                runCatching { instance.beforeUnload() }
                throw t
            } finally {
                PluginManager.currentlyLoading = null
            }
            AppLogs.log("CS3", "plugin load " + name + " plugin load() ms=" +
                (System.currentTimeMillis() - loadStartedAt))
            val tagged = APIHolder.allProviders.filter { it.sourcePlugin == filePath }
            val newlyOwned = APIHolder.allProviders
                .filter { it !in before && it.sourcePlugin.isNullOrBlank() }
            providers = (tagged + newlyOwned).distinct()
            if (providers.isEmpty()) {
                PluginManager.unregister(filePath)
                runCatching { instance.beforeUnload() }
                error("Plugin loaded but no provider found")
            }
            providers.forEach { runCatching { it.init() } }
            // Keep the host extractor/provider map ready too, otherwise
            // some plugins' loadExtractor calls return empty.
            // Once only: initAll re-inits every provider on
            // every plugin load, so each later install paid
            // for all the plugins before it (KING log
            // 2026-12-27: plugin load() 2032ms). This plugin's
            // own providers are init-ed just above.
            if (!extractorInitDone) {
                runCatching { extractorApis.size }
                runCatching { APIHolder.initAll() }
                extractorInitDone = true
            }
            val lp = Loaded(file, instance, providers)
            synchronized(loaded) { loaded[id] = lp }
            AppLogs.log("CS3", "plugin load " + name + " done providers=" +
                providers.size + " init/total ms=" +
                (System.currentTimeMillis() - loadStartedAt))
            return lp
        }
    }

    private fun extractNativeLibs(ctx: Context, id: String, file: File): File? {
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: return null
        val outDir = File(dir(ctx), "native/" + id.replace(Regex("[^A-Za-z0-9._-]"), "_"))
        var found = false
        runCatching {
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory) continue
                    val parts = e.name.split('/')
                    // jni/<abi>/lib*.so or lib/<abi>/lib*.so
                    if (parts.size == 3 && (parts[0] == "jni" || parts[0] == "lib") &&
                        parts[1] == abi && parts[2].endsWith(".so")
                    ) {
                        outDir.mkdirs()
                        val out = File(outDir, parts[2])
                        // Cold plugin load copied every .so again;
                        // same-size file already there is enough.
                        if (!(out.isFile && e.size > 0 && out.length() == e.size)) {
                            out.setWritable(true)
                            zip.getInputStream(e).use { input ->
                                out.outputStream().use { input.copyTo(it) }
                            }
                        }
                        out.setExecutable(true, false)
                        // Android 17: System.load of a writable
                        // .so fails; plugin libs stay read-only.
                        out.setReadOnly()
                        found = true
                    }
                }
            }
        }
        return if (found) outDir else null
    }

    private fun providerNames(lp: Loaded): JSONArray {
        val arr = JSONArray()
        lp.providers.forEach { api ->
            arr.put(JSONObject()
                .put("name", api.name)
                .put("lang", api.lang)
                .put("hasMainPage", api.hasMainPage)
                .put("types", JSONArray(api.supportedTypes.map { it.name })))
        }
        return arr
    }

    private fun providers(ctx: Context, req: JSONObject): JSONObject {
        val startedAt = System.currentTimeMillis()
        val lp = loadPlugin(ctx, req.getString("id"), req.optString("name"), null)
        AppLogs.log("CS3", "providers " + req.optString("name") +
            " count=" + lp.providers.size + " ms=" +
            (System.currentTimeMillis() - startedAt))
        return JSONObject().put("ok", true).put("providers", providerNames(lp))
    }

    private fun api(ctx: Context, req: JSONObject): MainAPI {
        val lp = loadPlugin(ctx, req.getString("id"), req.optString("name"), null)
        val wanted = req.optString("provider")
        lp.providers.firstOrNull { it.name == wanted }?.let { return it }
        // Named provider must match exactly: single-provider
        // fallback bypassed the provider on/off switch.
        if (wanted.isBlank()) return lp.providers.first()
        error("Provider not found: $wanted")
    }

    private fun typeName(t: TvType?): String = when (t) {
        TvType.TvSeries, TvType.Anime, TvType.AsianDrama, TvType.Cartoon -> "series"
        else -> "movie"
    }

    private fun itemJson(m: SearchResponse, pluginId: String, provider: String): JSONObject =
        JSONObject()
            .put("name", m.name)
            .put("url", m.url)
            .put("poster", m.posterUrl ?: "")
            .put("type", typeName(m.type))
            // Catalog year is the strongest match signal; dropping
            // it forced metadata matching to guess from the title.
            .put("year", when (m) {
                is MovieSearchResponse -> m.year ?: 0
                is TvSeriesSearchResponse -> m.year ?: 0
                is AnimeSearchResponse -> m.year ?: 0
                else -> 0
            })
            .put("cs3Plugin", pluginId)
            .put("cs3Provider", provider)

    private fun mainPage(
        ctx: Context,
        req: JSONObject,
        emit: (JSONObject) -> Unit,
        enqueuedAt: Long,
    ): JSONObject {
        val startedAt = System.currentTimeMillis()
        val api = api(ctx, req)
        val page = req.optInt("page", 1)
        val rows = JSONArray()
        if (api.hasMainPage) {
            val pages = api.mainPage
            val targets = if (pages.isEmpty()) listOf(null) else pages
            // Cap one section at 45s: a provider asking 90s
            // held a sequential catalog blank for that long
            // and squeezed every later section into the tail
            // of the deadline. A dropped slow section beats a
            // catalog that shows nothing.
            val sectionTimeout = (api.getMainPageTimeoutMs ?: 45000L)
                .coerceIn(10000L, 45000L)
            // On a sequential provider, parallel sections come back
            // blocked/empty from the site (upstream sequentialMainPage
            // rule); capped parallel on the rest. After the overall deadline,
            // whatever rows have arrived are the ones that will be used.
            // Overall deadline is hard: JS waits 120s, so the
            // native side must finish inside 100s whatever the
            // per-section timeouts add up to.
            val nowMs = System.currentTimeMillis()
            val deadline = minOf(nowMs + 100000L, enqueuedAt + 112000L)
                .coerceAtLeast(nowMs + 1000L)
            fun remainingMs(): Long =
                (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
            var itemCount = 0
            // Live rows (KING 2026-12-23): a section is converted
            // and emitted the moment it lands. Waiting for every
            // section before replying trapped the first rows
            // behind the slowest section (45-90s timeout each),
            // so after install/refresh the catalog showed
            // nothing for a minute or more. The final reply
            // below still carries the complete set.
            val emitLock = Any()
            val mainPageReturned = java.util.concurrent.atomic.AtomicBoolean(false)
            // Final rows in the provider's section order, not
            // landing order: parallel sections used to shuffle
            // the catalog rows on every load.
            val landedRows = arrayOfNulls<MutableList<JSONObject>>(targets.size)
            fun landed(
                index: Int,
                data: com.lagradost.cloudstream3.MainPageData?,
                resp: com.lagradost.cloudstream3.HomePageResponse?,
            ) {
                resp ?: return
                if (mainPageReturned.get()) return
                val chunk = JSONArray()
                resp.items.forEach { list ->
                    val items = JSONArray()
                    list.list.forEach { items.put(itemJson(it, req.getString("id"), api.name)) }
                    if (items.length() > 0) {
                        chunk.put(JSONObject()
                            .put("title", list.name.ifBlank { data?.name ?: api.name })
                            .put("items", items))
                    }
                }
                if (chunk.length() == 0) return
                synchronized(emitLock) {
                    if (mainPageReturned.get()) return
                    val slot = landedRows[index]
                        ?: mutableListOf<JSONObject>().also { landedRows[index] = it }
                    for (i in 0 until chunk.length()) {
                        val row = chunk.getJSONObject(i)
                        itemCount += row.getJSONArray("items").length()
                        slot.add(row)
                    }
                    runCatching {
                        emit(JSONObject().put("ok", true)
                            .put("partial", true).put("rows", chunk))
                    }
                }
            }
            val done = CompletableDeferred<Unit>()
            val job = linkScope.launch {
                if (api.sequentialMainPage) {
                    for ((index, data) in targets.withIndex()) {
                        if (System.currentTimeMillis() > deadline || mainPageReturned.get()) break
                        val request = if (data == null) MainPageRequest("", "", false)
                            else MainPageRequest(data.name, data.data, data.horizontalImages)
                        val resp = runCatching {
                            withTimeout(minOf(sectionTimeout, remainingMs())) {
                                api.getMainPage(page, request)
                            }
                        }.onFailure {
                            AppLogs.log("CS3", "mainPage section fail " +
                                api.name + ": " + (it.message ?: it.javaClass.simpleName))
                        }.getOrNull()
                        landed(index, data, resp)
                        val delayMs = if (page > 1) api.sequentialMainPageScrollDelay
                            else api.sequentialMainPageDelay
                        if (delayMs > 0 && index < targets.lastIndex) {
                            kotlinx.coroutines.delay(minOf(delayMs, remainingMs()))
                        }
                    }
                } else {
                    // Detached on Dispatchers.IO so sections genuinely run
                    // in parallel (capped by Semaphore(4)) and a blocking
                    // plugin scrape cannot trap catalogIo past the deadline.
                    withTimeoutOrNull(remainingMs()) {
                        coroutineScope {
                            val gate = kotlinx.coroutines.sync.Semaphore(4)
                            targets.mapIndexed { index, data ->
                                async {
                                    gate.acquire()
                                    try {
                                        if (mainPageReturned.get()) return@async
                                        val request = if (data == null) {
                                            MainPageRequest("", "", false)
                                        } else {
                                            MainPageRequest(data.name, data.data, data.horizontalImages)
                                        }
                                        val resp = runCatching {
                                            withTimeout(minOf(sectionTimeout, remainingMs())) {
                                                api.getMainPage(page, request)
                                            }
                                        }.onFailure {
                                            AppLogs.log("CS3", "mainPage section fail " +
                                                api.name + ": " + (it.message ?: it.javaClass.simpleName))
                                        }.getOrNull()
                                        landed(index, data, resp)
                                    } finally {
                                        gate.release()
                                    }
                                }
                            }.awaitAll()
                        }
                    }
                }
            }
            job.invokeOnCompletion { done.complete(Unit) }
            val catEntry = ActiveLink(job, done)
            activeCatalogJobs.add(catEntry)
            try {
                val finished = runBlocking {
                    withTimeoutOrNull(remainingMs() + 500L) {
                        done.await()
                        true
                    } ?: false
                }
                if (!finished || !job.isCompleted) job.cancel()
            } finally {
                mainPageReturned.set(true)
                activeCatalogJobs.remove(catEntry)
            }
            val totalItems: Int
            synchronized(emitLock) {
                totalItems = itemCount
                for (slot in landedRows) {
                    slot?.forEach { rows.put(it) }
                }
            }
            AppLogs.log("CS3", "mainPage " + api.name + " page=" + page +
                " rows=" + rows.length() + " items=" + totalItems +
                " ms=" + (System.currentTimeMillis() - startedAt))
            // If every section fails/is empty, return an error so JS
            // takes the retry + cache path and no empty catalog shows.
            if (rows.length() == 0) error("Catalog empty from " + api.name)
        }
        return JSONObject().put("ok", true).put("rows", rows)
    }

    // Which search entry points the provider actually overrides.
    // Newer providers implement only the paged search(query, page)
    // (or only quickSearch); the base search(query) then returns
    // null and the plugin looked like it found nothing (KING
    // 2026-12-24). Suspend functions compile to a trailing
    // Continuation parameter, so arity tells them apart.
    private fun overridesSearch(api: MainAPI, name: String, params: Int): Boolean {
        var cls: Class<*>? = api.javaClass
        while (cls != null && cls != MainAPI::class.java) {
            if (cls.declaredMethods.any { it.name == name && it.parameterTypes.size == params }) {
                return true
            }
            cls = cls.superclass
        }
        return false
    }

    private fun search(ctx: Context, req: JSONObject): JSONObject {
        val startedAt = System.currentTimeMillis()
        val api = api(ctx, req)
        val query = req.getString("query")
        val budget = (api.searchTimeoutMs ?: 45000L).coerceIn(10000L, 90000L)
        val paged = overridesSearch(api, "search", 3)
        val plain = overridesSearch(api, "search", 2)
        val quick = overridesSearch(api, "quickSearch", 2)
        val resultRef = java.util.concurrent.atomic.AtomicReference<Result<List<SearchResponse>>?>(null)
        val done = CompletableDeferred<Unit>()
        val job = linkScope.launch {
            val res = try {
                Result.success(
                    withTimeout(budget) {
                        var found: List<SearchResponse>? = null
                        if (paged) found = api.search(query, 1)?.items
                        if (found.isNullOrEmpty() && plain) {
                            found = api.search(query) ?: found
                        }
                        if (found.isNullOrEmpty() && quick) {
                            found = api.quickSearch(query) ?: found
                        }
                        if (found == null && !paged && !plain && !quick) {
                            found = api.search(query)
                        }
                        found ?: emptyList()
                    },
                )
            } catch (e: CancellationException) {
                Result.failure(e)
            } catch (t: Throwable) {
                Result.failure(t)
            }
            resultRef.set(res)
            done.complete(Unit)
        }
        job.invokeOnCompletion { done.complete(Unit) }
        runBlocking {
            withTimeoutOrNull(budget + 500L) { done.await() }
        }
        val r = resultRef.get()
        if (r == null) {
            job.cancel()
            error("Search timed out")
        }
        val results = r.getOrThrow()
        val items = JSONArray()
        results.forEach { items.put(itemJson(it, req.getString("id"), api.name)) }
        AppLogs.log("CS3", "search " + api.name + " items=" + items.length() +
            " ms=" + (System.currentTimeMillis() - startedAt))
        return JSONObject().put("ok", true).put("items", items)
    }

    private fun load(ctx: Context, req: JSONObject): JSONObject {
        val startedAt = System.currentTimeMillis()
        val api = api(ctx, req)
        val isPrefetch = req.optBoolean("prefetch", false)
        // 15s cap (KING log 2026-12-26): detail loads ran
        // 40-48s under a 60-110s budget and starved the
        // link picker; a load that slow serves nobody.
        // Prefetch stays tighter at 8s.
        val baseTimeout = (api.loadTimeoutMs ?: 60000L).coerceIn(10000L, 110000L)
        val loadTimeout = if (isPrefetch) minOf(baseTimeout, 8000L)
            else minOf(baseTimeout, 15000L)
        // Every load runs detached + tracked, not only
        // prefetch: a stale detail load must be cancellable
        // from cancelPrefetch (picker/tab switch) so its
        // pool thread frees at once. A plugin scrape blocked
        // in native HTTP may still finish behind; the reply
        // and the thread no longer wait for it.
        val resp: LoadResponse = run {
            val resultRef = java.util.concurrent.atomic.AtomicReference<Result<LoadResponse>?>(null)
            val done = CompletableDeferred<Unit>()
            val job = linkScope.launch {
                val res = try {
                    Result.success(
                        withTimeout(loadTimeout) { api.load(req.getString("url")) }
                            ?: error("Nothing found"),
                    )
                } catch (e: CancellationException) {
                    Result.failure(e)
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                resultRef.set(res)
                done.complete(Unit)
            }
            val entry = ActiveLink(job, done)
            if (isPrefetch) activePrefetchJobs.add(entry)
            else activeDetailJobs.add(entry)
            try {
                runBlocking {
                    withTimeoutOrNull(loadTimeout + 500L) { done.await() }
                }
                val r = resultRef.get()
                if (r == null) {
                    job.cancel()
                    error("cancelled")
                }
                r.getOrThrow()
            } finally {
                activePrefetchJobs.remove(entry)
                activeDetailJobs.remove(entry)
            }
        }
        val out = JSONObject()
            .put("ok", true)
            .put("name", resp.name)
            .put("poster", resp.posterUrl ?: "")
            // Plugin art must reach the details page: many
            // providers set logo/background themselves, and
            // dropping them left movies with a plain title
            // whenever the TMDB match was slow or missing.
            .put("logo", runCatching { resp.logoUrl ?: "" }.getOrDefault(""))
            .put("background", runCatching { resp.backgroundPosterUrl ?: "" }.getOrDefault(""))
            .put("rating", runCatching { resp.score?.toString() ?: "" }.getOrDefault(""))
            .put("duration", runCatching { resp.duration ?: 0 }.getOrDefault(0))
            .put("cast", JSONArray(runCatching {
                (resp.actors ?: emptyList()).mapNotNull { it.actor.name }
            }.getOrDefault(emptyList<String>())))
            .put("year", resp.year ?: 0)
            .put("plot", resp.plot ?: "")
            .put("type", typeName(resp.type))
            .put("tags", JSONArray(resp.tags ?: emptyList<String>()))
        when (resp) {
            is MovieLoadResponse -> out.put("data", resp.dataUrl)
            is LiveStreamLoadResponse -> out.put("data", resp.dataUrl)
            is TvSeriesLoadResponse -> out.put("episodes", episodesJson(resp.episodes))
            is AnimeLoadResponse -> {
                val eps = JSONArray()
                resp.episodes.values.flatten().forEach { eps.put(episodeJson(it)) }
                out.put("episodes", eps)
            }
            else -> out.put("data", resp.url)
        }
        val recs = JSONArray()
        (resp.recommendations ?: emptyList()).forEach {
            recs.put(itemJson(it, req.getString("id"), api.name))
        }
        out.put("recommendations", recs)
        val epCount = out.optJSONArray("episodes")?.length() ?: 0
        if (resp.name.isBlank() && out.optString("data").isBlank() && epCount == 0) {
            AppLogs.log("CS3", "load " + api.name + " empty response ms=" +
                (System.currentTimeMillis() - startedAt))
            error("Empty details from " + api.name)
        }
        AppLogs.log("CS3", "load " + api.name + " " + typeName(resp.type) +
            " \"" + resp.name.take(60) + "\" episodes=" + epCount +
            " recs=" + recs.length() + " ms=" +
            (System.currentTimeMillis() - startedAt))
        return out
    }

    private fun episodeJson(e: com.lagradost.cloudstream3.Episode): JSONObject = JSONObject()
        .put("data", e.data)
        .put("name", e.name ?: "")
        .put("season", e.season ?: 1)
        .put("episode", e.episode ?: 0)
        .put("poster", e.posterUrl ?: "")
        .put("description", e.description ?: "")

    private fun episodesJson(list: List<com.lagradost.cloudstream3.Episode>): JSONArray {
        val arr = JSONArray()
        list.forEach { arr.put(episodeJson(it)) }
        return arr
    }

    // Synchronous links for the player episode switch
    // (the same path as the addon episode fetch).
    fun fetchLinks(ctx: Context, pluginId: String, pluginName: String, provider: String, data: String): JSONObject {
        prepare(ctx)
        val req = JSONObject()
            .put("id", pluginId).put("name", pluginName)
            .put("provider", provider).put("data", data)
        return links(ctx, req, "", null)
    }

    private fun links(
        ctx: Context,
        req: JSONObject,
        requestId: String,
        emit: ((JSONObject) -> Unit)?,
    ): JSONObject {
        val startedAt = System.currentTimeMillis()
        val api = api(ctx, req)
        val found = mutableListOf<JSONObject>()
        val subs = mutableListOf<JSONObject>()
        var partial = false
        val loadErrorRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
        // Stream links live as each extractor returns them, and run
        // loadLinks on a detached IO scope so a blocking extractor call
        // can never trap runBlocking past deadlineMs and trigger the 50s
        // JS Timeout.
        val deadlineMs = (api.loadLinksTimeoutMs ?: 30000L).coerceIn(15000L, 45000L)
        val returned = java.util.concurrent.atomic.AtomicBoolean(false)
        val done = CompletableDeferred<Unit>()
        val job = linkScope.launch {
            try {
                api.loadLinks(req.getString("data"), false,
                    { sub ->
                        if (!returned.get()) {
                            synchronized(subs) {
                                subs.add(JSONObject().put("lang", sub.lang).put("url", sub.url))
                            }
                        }
                    },
                    { link ->
                        if (!returned.get()) {
                        val u = link.url.trim()
                        if (u.startsWith("http://") || u.startsWith("https://")) {
                            var emitRow: JSONObject? = null
                            synchronized(found) {
                                val newHeaders = JSONObject(
                                    runCatching { link.getAllHeaders() }
                                        .getOrDefault(link.headers ?: emptyMap())
                                )
                                val existingIdx = found.indexOfFirst {
                                    it.optString("url") == u
                                }
                                val existingHeaders = if (existingIdx >= 0) {
                                    found[existingIdx].optJSONObject("headers")?.length() ?: 0
                                } else {
                                    -1
                                }
                                if (existingIdx < 0 || newHeaders.length() > existingHeaders) {
                                    val row = JSONObject()
                                        .put("name", link.name)
                                        .put("source", link.source)
                                        .put("url", u)
                                        .put("quality", link.quality)
                                        .put("referer", link.referer)
                                        .put("type", when {
                                            link.isM3u8 -> "m3u8"
                                            link.isDash -> "dash"
                                            else -> "video"
                                        })
                                        .put("headers", newHeaders)
                                    if (existingIdx < 0) found.add(row)
                                    else found[existingIdx] = row
                                    emitRow = row
                                }
                            }
                            if (emitRow != null && emit != null && !returned.get()) {
                                runCatching {
                                    emit(
                                        JSONObject()
                                            .put("ok", true)
                                            .put("partial", true)
                                            .put("links", JSONArray().put(emitRow)),
                                    )
                                }
                            }
                        }
                        }
                    })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Failure must not read as genuinely no links:
                // log it, and report error when nothing came.
                val errMsg = e.message ?: e.javaClass.simpleName
                loadErrorRef.set(errMsg)
                AppLogs.log("CS3", "links " + api.name + " error " + errMsg)
            }
        }
        job.invokeOnCompletion { done.complete(Unit) }
        val activeEntry = ActiveLink(job, done)
        if (requestId.isNotBlank()) activeLinkJobs[requestId] = activeEntry
        try {
            val finished = runBlocking {
                withTimeoutOrNull(deadlineMs) {
                    done.await()
                    true
                } ?: false
            }
            if (!finished || !job.isCompleted) {
                partial = true
                job.cancel()
            } else if (job.isCancelled) {
                partial = true
            }
        } finally {
            returned.set(true)
            if (requestId.isNotBlank()) activeLinkJobs.remove(requestId, activeEntry)
        }
        val arr = JSONArray()
        synchronized(found) { found.forEach { arr.put(it) } }
        AppLogs.log("CS3", "links " + api.name + " count=" + arr.length() +
            " subs=" + subs.size + " ms=" +
            (System.currentTimeMillis() - startedAt) +
            if (partial) " partial" else "")
        val sarr = JSONArray()
        synchronized(subs) { subs.forEach { sarr.put(it) } }
        val loadError = loadErrorRef.get()
        if (arr.length() == 0 && loadError != null) {
            return JSONObject().put("ok", false).put("error", loadError)
        }
        return JSONObject().put("ok", true).put("links", arr)
            .put("subs", sarr).put("partial", partial || loadError != null)
    }

    private fun openSettings(activity: Activity, req: JSONObject): JSONObject {
        val lp = loadPlugin(activity.applicationContext, req.getString("id"), req.optString("name"), null)
        val plugin = lp.instance as? Plugin
        val open = plugin?.openSettings
        if (open == null) {
            AppLogs.log("CS3", "plugin settings none " + req.optString("name"))
            return JSONObject().put("ok", false).put("error", "No plugin settings")
        }
        AppLogs.log("CS3", "plugin settings open " + req.optString("name"))
        activity.runOnUiThread {
            // Plugins read CommonActivity.activity for their
            // dialog host; after playback it can still point
            // at the player activity.
            CommonActivity.setActivityInstance(activity)
            runCatching {
                open(activity)
                // Plugin settings are usually a dialog
                // fragment shown with an async commit: force
                // it now so the dialog actually appears and a
                // view-build failure is caught/logged here
                // instead of crashing later on the main thread.
                (activity as? androidx.fragment.app.FragmentActivity)
                    ?.supportFragmentManager?.executePendingTransactions()
            }.onFailure {
                val chain = generateSequence(it) { e -> e.cause }.take(3)
                    .map { e -> e.message ?: e.javaClass.simpleName }
                    .distinct().joinToString(" <- ")
                AppLogs.log("CS3", "plugin settings fail " +
                    req.optString("name") + ": " + chain)
                CommonActivity.showToast("Plugin settings unavailable")
            }
        }
        return JSONObject().put("ok", true)
    }
}
