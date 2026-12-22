package com.strembox.app

import android.content.Context
import org.json.JSONObject

object PlayerPrefs {
    private const val PREFS_NAME = "strembox_prefs"
    private const val PROGRESS_NAME = "strembox_progress"
    private const val LAST_LINK_NAME = "strembox_last_link"

    private const val KEY_HW_DECODE_MPV = "hwDecodeMpv"
    private const val KEY_DECODER_MODE = "decoderModeMpv"

    const val DECODER_AUTO = "auto"
    const val DECODER_HW = "hw"
    const val DECODER_SW = "sw"

    // KING 2026-12-23: decoder switch Auto / HW / SW.
    // Auto (default): selects automatically based on the source.
    // Manual HW/SW pick sticks. Migration from the old Settings
    // HW switch value: off becomes SW, on becomes Auto.
    fun getDecoderMode(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val mode = prefs.getString(KEY_DECODER_MODE, null)
        if (mode == DECODER_AUTO || mode == DECODER_HW || mode == DECODER_SW) return mode
        return if (prefs.getBoolean(KEY_HW_DECODE_MPV, true)) DECODER_AUTO else DECODER_SW
    }

    fun setDecoderMode(ctx: Context, mode: String) {
        val m = if (mode == DECODER_HW || mode == DECODER_SW) mode else DECODER_AUTO
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DECODER_MODE, m)
            // Settings HW switch sync: off for SW, on for Auto/HW.
            .putBoolean(KEY_HW_DECODE_MPV, m != DECODER_SW)
            .apply()
    }

    fun getHwDecodeMpv(ctx: Context): Boolean = getDecoderMode(ctx) != DECODER_SW

    fun setHwDecodeMpv(ctx: Context, on: Boolean) {
        setDecoderMode(ctx, if (on) DECODER_AUTO else DECODER_SW)
    }

    // mpv hwdec value for the picked mode.
    fun hwdecValue(ctx: Context): String = when (getDecoderMode(ctx)) {
        DECODER_HW -> "mediacodec,mediacodec-copy"
        DECODER_SW -> "no"
        else -> "auto-safe"
    }

    private const val KEY_LAST_VOLUME = "lastVolumePct"

    fun getLastVolumePct(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_LAST_VOLUME, 50).coerceIn(1, 100)

    fun setLastVolumePct(ctx: Context, pct: Int) {
        if (pct <= 0) return
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_LAST_VOLUME, pct.coerceIn(1, 100)).apply()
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
            // A resume point at/past the end (or >=96%) makes
            // playback fail at the same seek every time.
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
