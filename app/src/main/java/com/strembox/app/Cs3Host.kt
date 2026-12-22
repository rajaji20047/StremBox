package com.strembox.app

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.content.res.Resources
import com.lagradost.api.setContext
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.initClient
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.utils.extractorApis
import dalvik.system.PathClassLoader
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.zip.ZipFile

// CS3 (CloudStream) host: user khud repo/provider add karta hai,
// pehle se kuch bundle nahi. Plugin .cs3 file app ke private
// folder me rehti hai, DexClassLoader se load hoti hai.
object Cs3Host {
    private val io = Executors.newCachedThreadPool { r -> Thread(r, "cs3").apply { isDaemon = true } }
    private val loaded = linkedMapOf<String, Loaded>()
    private var hostReady = false
    private var activityRef: WeakReference<Activity>? = null

    private class Loaded(val file: File, val instance: BasePlugin, val providers: List<MainAPI>)

    private class IdentityContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = "com.lagradost.cloudstream3"
        override fun getApplicationContext(): Context = this
    }

    fun attach(activity: Activity) {
        activityRef = WeakReference(activity)
        CommonActivity.setActivityInstance(activity)
    }

    private fun dir(ctx: Context): File = File(ctx.filesDir, "cs3").apply { mkdirs() }
    private fun fileFor(ctx: Context, id: String): File =
        File(dir(ctx), id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".cs3")

    private fun prepare(ctx: Context) {
        CloudStreamApp.context = ctx.applicationContext
        setContext(WeakReference(ctx.applicationContext))
        if (!hostReady) {
            runCatching { app.initClient(ctx.applicationContext) }
            runCatching { app.defaultTimeOut = 60L }
            hostReady = true
        }
    }

    // JS bridge: har call background me, jawab callback se.
    fun call(activity: Activity, requestId: String, json: String, reply: (String, String) -> Unit) {
        io.execute {
            val out = try {
                handle(activity, JSONObject(json))
            } catch (t: Throwable) {
                JSONObject().put("ok", false).put("error", t.message ?: t.javaClass.simpleName)
            }
            reply(requestId, out.toString())
        }
    }

    private fun handle(activity: Activity, req: JSONObject): JSONObject {
        val ctx = activity.applicationContext
        prepare(ctx)
        return when (req.optString("op")) {
            "install" -> install(ctx, req)
            "remove" -> remove(ctx, req)
            "providers" -> providers(ctx, req)
            "mainPage" -> mainPage(ctx, req)
            "search" -> search(ctx, req)
            "load" -> load(ctx, req)
            "links" -> links(ctx, req)
            "settings" -> openSettings(activity, req)
            else -> JSONObject().put("ok", false).put("error", "unknown op")
        }
    }

    private fun install(ctx: Context, req: JSONObject): JSONObject {
        val id = req.getString("id")
        val url = req.getString("url")
        val dest = fileFor(ctx, id)
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20000
        conn.readTimeout = 60000
        conn.setRequestProperty("User-Agent", "StremBox")
        conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
        // .cs3 = zip, manifest.json zaroor ho.
        ZipFile(tmp).use { zip ->
            require(zip.getEntry("manifest.json") != null) { "Invalid plugin file" }
        }
        unload(id)
        if (dest.exists()) dest.delete()
        require(tmp.renameTo(dest)) { "Save failed" }
        dest.setReadOnly()
        val loadedPlugin = loadPlugin(ctx, id, req.optString("name", id), url)
        return JSONObject().put("ok", true)
            .put("providers", providerNames(loadedPlugin))
    }

    private fun remove(ctx: Context, req: JSONObject): JSONObject {
        val id = req.getString("id")
        unload(id)
        val f = fileFor(ctx, id)
        f.setWritable(true)
        f.delete()
        return JSONObject().put("ok", true)
    }

    private fun unload(id: String) {
        synchronized(loaded) { loaded.remove(id) }?.let { lp ->
            runCatching { lp.instance.beforeUnload() }
            lp.providers.forEach { api ->
                runCatching { APIHolder.allProviders.remove(api) }
                runCatching { APIHolder.removePluginMapping(api) }
            }
            PluginManager.unregister(lp.file.absolutePath)
        }
    }

    private fun loadPlugin(ctx: Context, id: String, name: String, url: String?): Loaded {
        synchronized(loaded) { loaded[id]?.let { return it } }
        val file = fileFor(ctx, id)
        require(file.isFile) { "Plugin not installed" }
        val manifest = ZipFile(file).use { zip ->
            val entry = zip.getEntry("manifest.json") ?: error("No manifest.json")
            JSONObject(zip.getInputStream(entry).bufferedReader().readText())
        }
        val className = manifest.optString("pluginClassName").ifBlank { error("No pluginClassName") }
        val loader = PathClassLoader(file.absolutePath, ctx.applicationInfo.nativeLibraryDir, ctx.classLoader)
        val cls = loader.loadClass(className)
        require(BasePlugin::class.java.isAssignableFrom(cls)) { "Not a CS3 plugin" }
        @Suppress("UNCHECKED_CAST")
        val instance = (cls as Class<out BasePlugin>).getDeclaredConstructor().newInstance()
        instance.filename = file.absolutePath
        val identity = IdentityContext(ctx)
        CloudStreamApp.context = identity
        setContext(WeakReference(identity))
        if (manifest.optBoolean("requiresResources") && instance is Plugin) {
            runCatching {
                val assets = AssetManager::class.java.getDeclaredConstructor().newInstance()
                AssetManager::class.java.getMethod("addAssetPath", String::class.java)
                    .invoke(assets, file.absolutePath)
                instance.resources = Resources(assets, ctx.resources.displayMetrics, ctx.resources.configuration)
            }
        }
        val before = APIHolder.allProviders.toSet()
        PluginManager.currentlyLoading = name
        PluginManager.register(
            PluginData(name, url, true, file.absolutePath, manifest.optInt("version", 0)),
            instance,
        )
        try {
            if (instance is Plugin) instance.load(identity) else instance.load()
        } finally {
            PluginManager.currentlyLoading = null
        }
        val providers = APIHolder.allProviders
            .filter { it !in before || it.sourcePlugin == file.absolutePath }
            .distinct()
        providers.forEach { runCatching { it.init() } }
        val lp = Loaded(file, instance, providers)
        synchronized(loaded) { loaded[id] = lp }
        return lp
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
        val lp = loadPlugin(ctx, req.getString("id"), req.optString("name"), null)
        return JSONObject().put("ok", true).put("providers", providerNames(lp))
    }

    private fun api(ctx: Context, req: JSONObject): MainAPI {
        val lp = loadPlugin(ctx, req.getString("id"), req.optString("name"), null)
        val wanted = req.optString("provider")
        return lp.providers.firstOrNull { it.name == wanted }
            ?: lp.providers.firstOrNull()
            ?: error("No provider in plugin")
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
            .put("cs3Plugin", pluginId)
            .put("cs3Provider", provider)

    private fun mainPage(ctx: Context, req: JSONObject): JSONObject {
        val api = api(ctx, req)
        val page = req.optInt("page", 1)
        val rows = JSONArray()
        if (api.hasMainPage) {
            val pages = api.mainPage
            val targets = if (pages.isEmpty()) listOf(null) else pages
            for (data in targets) {
                val request = if (data == null) MainPageRequest("", "", false)
                    else MainPageRequest(data.name, data.data, data.horizontalImages)
                val resp = runCatching {
                    runBlocking { withTimeout(45000) { api.getMainPage(page, request) } }
                }.getOrNull() ?: continue
                resp.items.forEach { list ->
                    val items = JSONArray()
                    list.list.forEach { items.put(itemJson(it, req.getString("id"), api.name)) }
                    if (items.length() > 0) {
                        rows.put(JSONObject()
                            .put("title", list.name.ifBlank { data?.name ?: api.name })
                            .put("items", items))
                    }
                }
            }
        }
        return JSONObject().put("ok", true).put("rows", rows)
    }

    private fun search(ctx: Context, req: JSONObject): JSONObject {
        val api = api(ctx, req)
        val query = req.getString("query")
        val results = runBlocking { withTimeout(45000) { api.search(query) } } ?: emptyList()
        val items = JSONArray()
        results.forEach { items.put(itemJson(it, req.getString("id"), api.name)) }
        return JSONObject().put("ok", true).put("items", items)
    }

    private fun load(ctx: Context, req: JSONObject): JSONObject {
        val api = api(ctx, req)
        val resp: LoadResponse = runBlocking { withTimeout(60000) { api.load(req.getString("url")) } }
            ?: error("Nothing found")
        val out = JSONObject()
            .put("ok", true)
            .put("name", resp.name)
            .put("poster", resp.posterUrl ?: "")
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

    // Player episode switch ke liye synchronous links
    // (addon episode-fetch jaisa hi rasta).
    fun fetchLinks(ctx: Context, pluginId: String, pluginName: String, provider: String, data: String): JSONArray {
        prepare(ctx)
        val req = JSONObject()
            .put("id", pluginId).put("name", pluginName)
            .put("provider", provider).put("data", data)
        return links(ctx, req).optJSONArray("links") ?: JSONArray()
    }

    private fun links(ctx: Context, req: JSONObject): JSONObject {
        val api = api(ctx, req)
        val found = mutableListOf<JSONObject>()
        val subs = mutableListOf<JSONObject>()
        runBlocking {
            withTimeout(90000) {
                api.loadLinks(req.getString("data"), false,
                    { sub ->
                        synchronized(subs) {
                            subs.add(JSONObject().put("lang", sub.lang).put("url", sub.url))
                        }
                    },
                    { link ->
                        // Sirf asal media links; mismatch/page links nahi.
                        val u = link.url
                        if (u.startsWith("http://") || u.startsWith("https://")) {
                            synchronized(found) {
                                found.add(JSONObject()
                                    .put("name", link.name)
                                    .put("source", link.source)
                                    .put("url", u)
                                    .put("quality", link.quality)
                                    .put("referer", link.referer)
                                    .put("headers", JSONObject(link.headers ?: emptyMap<String, String>())))
                            }
                        }
                    })
            }
        }
        val arr = JSONArray()
        synchronized(found) { found.forEach { arr.put(it) } }
        val sarr = JSONArray()
        synchronized(subs) { subs.forEach { sarr.put(it) } }
        return JSONObject().put("ok", true).put("links", arr).put("subs", sarr)
    }

    private fun openSettings(activity: Activity, req: JSONObject): JSONObject {
        val lp = loadPlugin(activity.applicationContext, req.getString("id"), req.optString("name"), null)
        val plugin = lp.instance as? Plugin
        val open = plugin?.openSettings
            ?: return JSONObject().put("ok", false).put("error", "No plugin settings")
        activity.runOnUiThread { runCatching { open(activity) } }
        return JSONObject().put("ok", true)
    }
}
