package com.strembox.app

import android.content.Context
import org.json.JSONObject

object PlayerPrefs {
    private const val PREFS_NAME = "strembox_prefs"
    private const val PROGRESS_NAME = "strembox_progress"
    private const val LAST_LINK_NAME = "strembox_last_link"

    const val ENGINE_AUTO = "auto"
    const val ENGINE_MPV = "mpv"
    const val ENGINE_EXO = "exo"
    const val ENGINE_EXN = "exn"

    private const val KEY_ENGINE = "engine"
    private const val KEY_MPV_HW = "mpvHwDecode"
    private const val KEY_EXO_HW = "exoHwDecode"

    fun normalizeEngine(raw: String?): String = when (raw?.trim()?.lowercase()) {
        ENGINE_MPV -> ENGINE_MPV
        ENGINE_EXO -> ENGINE_EXO
        ENGINE_EXN -> ENGINE_EXN
        // Old NEXT/VLC choices and anything unknown return to Auto,
        // which is MPV first.
        else -> ENGINE_AUTO
    }

    fun getEngine(ctx: Context): String = normalizeEngine(
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ENGINE, ENGINE_AUTO),
    )

    fun setEngine(ctx: Context, engine: String) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_ENGINE, normalizeEngine(engine)).apply()
    }

    fun isMpvHwDecode(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_MPV_HW, true)

    fun setMpvHwDecode(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_MPV_HW, enabled).apply()
    }

    fun isExoHwDecode(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_EXO_HW, true)

    fun setExoHwDecode(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_EXO_HW, enabled).apply()
    }

    fun toJson(ctx: Context): String {
        return JSONObject()
            .put(KEY_ENGINE, getEngine(ctx))
            .put(KEY_MPV_HW, isMpvHwDecode(ctx))
            .put(KEY_EXO_HW, isExoHwDecode(ctx))
            .toString()
    }

    fun updateFromJson(ctx: Context, json: String) {
        try {
            val obj = JSONObject(json)
            if (obj.has(KEY_ENGINE)) setEngine(ctx, obj.optString(KEY_ENGINE, ENGINE_AUTO))
            if (obj.has(KEY_MPV_HW)) setMpvHwDecode(ctx, obj.optBoolean(KEY_MPV_HW, true))
            if (obj.has(KEY_EXO_HW)) setExoHwDecode(ctx, obj.optBoolean(KEY_EXO_HW, true))
        } catch (_: Throwable) {
        }
    }

    fun saveLastLink(ctx: Context, key: String, url: String, label: String = "") {
        if (key.isBlank() || url.isBlank()) return
        val prefs = ctx.getSharedPreferences(LAST_LINK_NAME, Context.MODE_PRIVATE)
        val prevLabel = try {
            val raw = prefs.getString(key, null)
            if (raw != null) {
                val p = JSONObject(raw)
                if (p.optString("url") == url) p.optString("label", "") else ""
            } else ""
        } catch (_: Throwable) { "" }
        val obj = JSONObject()
            .put("url", url)
            .put("label", label.ifBlank { prevLabel })
            .put("at", System.currentTimeMillis())
        prefs.edit().putString(key, obj.toString()).apply()
    }

    fun getLastLinkJson(ctx: Context, key: String): String {
        if (key.isBlank()) return ""
        return ctx.getSharedPreferences(LAST_LINK_NAME, Context.MODE_PRIVATE)
            .getString(key, "").orEmpty()
    }

    fun getAllLastLinksJson(ctx: Context): String {
        val all = ctx.getSharedPreferences(LAST_LINK_NAME, Context.MODE_PRIVATE).all
        val out = JSONObject()
        for ((k, v) in all) {
            if (v is String) {
                try {
                    out.put(k, JSONObject(v))
                } catch (_: Throwable) {
                }
            }
        }
        return out.toString()
    }

    fun recordLaunch(
        ctx: Context,
        key: String,
        title: String,
        poster: String = "",
        url: String = "",
        label: String = "",
    ) {
        if (key.isBlank()) return
        if (url.isNotBlank()) saveLastLink(ctx, key, url, label)
        val prefs = ctx.getSharedPreferences(PROGRESS_NAME, Context.MODE_PRIVATE)
        val existing = try {
            val raw = prefs.getString(key, null)
            if (raw != null) JSONObject(raw) else JSONObject()
        } catch (_: Throwable) {
            JSONObject()
        }
        existing
            .put("t", existing.optDouble("t", 0.0))
            .put("d", existing.optDouble("d", 0.0))
            .put("p", existing.optDouble("p", 0.0))
            .put("title", title.ifBlank { existing.optString("title", "") })
            .put("poster", poster.ifBlank { existing.optString("poster", "") })
            .put("url", url.ifBlank { existing.optString("url", "") })
            .put("label", label.ifBlank { existing.optString("label", "") })
            .put("started", true)
            .put("at", System.currentTimeMillis())
        prefs.edit().putString(key, existing.toString()).apply()
    }

    fun saveProgress(
        ctx: Context,
        key: String,
        positionMs: Long,
        durationMs: Long,
        title: String,
        poster: String = "",
        url: String = "",
        label: String = "",
    ) {
        if (key.isBlank()) return
        if (url.isNotBlank()) saveLastLink(ctx, key, url, label)
        val prefs = ctx.getSharedPreferences(PROGRESS_NAME, Context.MODE_PRIVATE)
        val existing = try {
            val raw = prefs.getString(key, null)
            if (raw != null) JSONObject(raw) else JSONObject()
        } catch (_: Throwable) {
            JSONObject()
        }
        if (durationMs > 0L) {
            val pct = (positionMs.toDouble() / durationMs.toDouble()).coerceIn(0.0, 1.0)
            if (pct >= 0.96) {
                prefs.edit().remove(key).apply()
                return
            }
            existing
                .put("t", positionMs / 1000.0)
                .put("d", durationMs / 1000.0)
                .put("p", pct)
        }
        existing
            .put("title", title.ifBlank { existing.optString("title", "") })
            .put("poster", poster.ifBlank { existing.optString("poster", "") })
            .put("url", url.ifBlank { existing.optString("url", "") })
            .put("label", label.ifBlank { existing.optString("label", "") })
            .put("started", true)
            .put("at", System.currentTimeMillis())
        prefs.edit().putString(key, existing.toString()).apply()
    }

    fun getPositionMs(ctx: Context, key: String): Long {
        if (key.isBlank()) return 0L
        val raw = ctx.getSharedPreferences(PROGRESS_NAME, Context.MODE_PRIVATE)
            .getString(key, null) ?: return 0L
        return try {
            val sec = JSONObject(raw).optDouble("t", 0.0)
            if (sec >= 3.0) (sec * 1000.0).toLong() else 0L
        } catch (_: Throwable) {
            0L
        }
    }

    fun getAllProgressJson(ctx: Context): String {
        val all = ctx.getSharedPreferences(PROGRESS_NAME, Context.MODE_PRIVATE).all
        val out = JSONObject()
        for ((k, v) in all) {
            if (v is String) {
                try {
                    out.put(k, JSONObject(v))
                } catch (_: Throwable) {
                }
            }
        }
        return out.toString()
    }

    fun clearProgress(ctx: Context, key: String) {
        ctx.getSharedPreferences(PROGRESS_NAME, Context.MODE_PRIVATE).edit().remove(key).apply()
    }
}
