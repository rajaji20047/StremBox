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
    const val ENGINE_MPV2 = "mpv2"

    private const val KEY_ENGINE = "engine"
    private const val KEY_HW_DECODE_MPV = "hwDecodeMpv"
    private const val KEY_HW_DECODE_EXO = "hwDecodeExo"

    // KING 2026-12-21: Settings hardware decoding on/off,
    // MPV family and EXO family separately.
    // On (default): HW first, auto SW fallback. Off: SW only.
    fun getHwDecodeMpv(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HW_DECODE_MPV, true)

    fun setHwDecodeMpv(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_HW_DECODE_MPV, on).apply()
    }

    fun getHwDecodeExo(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HW_DECODE_EXO, true)

    fun setHwDecodeExo(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_HW_DECODE_EXO, on).apply()
    }

    private const val KEY_PLAYER_FALLBACK = "playerFallback"

    // KING 2026-12-21: player fallback switch. On (default):
    // error switches source and player. Off: only source
    // changes, the chosen player stays.
    fun getPlayerFallback(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PLAYER_FALLBACK, true)

    fun setPlayerFallback(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PLAYER_FALLBACK, on).apply()
    }

    fun normalizeEngine(raw: String?): String = when (raw?.trim()?.lowercase()) {
        ENGINE_MPV -> ENGINE_MPV
        ENGINE_EXO -> ENGINE_EXO
        ENGINE_EXN -> ENGINE_EXN
        ENGINE_MPV2 -> ENGINE_MPV2
        // FS was replaced by MPV2; a saved FS choice lands there.
        "fs" -> ENGINE_MPV2
        // Old NEXT/VLC choices and anything unknown return to Auto,
        // which is MPV first.
        else -> ENGINE_AUTO
    }

    fun getEngine(ctx: Context): String = normalizeEngine(
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ENGINE, ENGINE_AUTO),
    )

    private const val KEY_LAST_VOLUME = "lastVolumePct"

    fun getLastVolumePct(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_LAST_VOLUME, 50).coerceIn(1, 100)

    fun setLastVolumePct(ctx: Context, pct: Int) {
        if (pct <= 0) return
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_LAST_VOLUME, pct.coerceIn(1, 100)).apply()
    }

    fun setEngine(ctx: Context, engine: String) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_ENGINE, normalizeEngine(engine)).apply()
    }

    fun toJson(ctx: Context): String {
        return JSONObject()
            .put(KEY_ENGINE, getEngine(ctx))
            .toString()
    }

    fun updateFromJson(ctx: Context, json: String) {
        try {
            val obj = JSONObject(json)
            if (obj.has(KEY_ENGINE)) setEngine(ctx, obj.optString(KEY_ENGINE, ENGINE_AUTO))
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
            val obj = JSONObject(raw)
            val sec = obj.optDouble("t", 0.0)
            val dur = obj.optDouble("d", 0.0)
            val pct = obj.optDouble("p", 0.0)
            // A resume point at/past the end (or >=96%) handed to
            // every engine makes all four fail at the same seek.
            if (pct >= 0.96 || (dur > 60.0 && sec >= dur - 30.0)) {
                0L
            } else if (sec >= 3.0) {
                (sec * 1000.0).toLong()
            } else {
                0L
            }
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
