package com.strembox.app

import android.content.Context
import org.json.JSONObject

object PlayerPrefs {

    // The player runs in its own process (KING
    // 2026-12-23): progress/CW, last link, decoder mode
    // and volume are written there and read back by the
    // home process. Plain MODE_PRIVATE serves a stale
    // per-process cache, so CW/resume would not see the
    // player's saves. Multi-process mode reloads when
    // the file changed, and writes commit() to disk
    // before returning instead of apply()'s async flush
    // the other process could read ahead of.
    @Suppress("DEPRECATION")
    private fun prefs(ctx: Context, name: String) =
        ctx.getSharedPreferences(
            name,
            Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS,
        )

    private const val PREFS_NAME = "strembox_prefs"
    private const val PROGRESS_NAME = "strembox_progress"
    private const val LAST_LINK_NAME = "strembox_last_link"

    private const val KEY_HW_DECODE_MPV = "hwDecodeMpv"
    private const val KEY_PLAYER_ENGINE = "playerEngine"

    const val ENGINE_MPV = "mpv"
    const val ENGINE_EXO = "exo"

    // Second player (KING 2026-12-27): MPV stays the
    // default; Exo (Media3 + NextLib) is a Settings pick.
    fun getPlayerEngine(ctx: Context): String =
        if (prefs(ctx, PREFS_NAME).getString(KEY_PLAYER_ENGINE, ENGINE_MPV) == ENGINE_EXO) {
            ENGINE_EXO
        } else {
            ENGINE_MPV
        }

    fun setPlayerEngine(ctx: Context, engine: String) {
        prefs(ctx, PREFS_NAME).edit()
            .putString(
                KEY_PLAYER_ENGINE,
                if (engine == ENGINE_EXO) ENGINE_EXO else ENGINE_MPV,
            )
            .commit()
    }
    private const val KEY_DECODER_MODE = "decoderModeMpv"

    const val DECODER_AUTO = "auto"
    const val DECODER_HW = "hw"
    const val DECODER_HW_PLUS = "hwplus"
    const val DECODER_SW = "sw"

    // KING 2026-12-23: decoder switch Auto / HW / HW+ / SW.
    // Auto (default): selects automatically based on the source.
    // HW+: zero-copy mediacodec_embed for lower 4K RAM usage.
    // Manual pick sticks. Migration from the old Settings
    // HW switch value: off becomes SW, on becomes Auto.
    fun getDecoderMode(ctx: Context): String {
        val prefs = prefs(ctx, PREFS_NAME)
        val mode = prefs.getString(KEY_DECODER_MODE, null)
        if (mode == DECODER_AUTO || mode == DECODER_HW || mode == DECODER_HW_PLUS || mode == DECODER_SW) {
            return mode
        }
        return if (prefs.getBoolean(KEY_HW_DECODE_MPV, true)) DECODER_HW_PLUS else DECODER_SW
    }

    fun setDecoderMode(ctx: Context, mode: String) {
        val m = if (mode == DECODER_HW || mode == DECODER_HW_PLUS || mode == DECODER_SW) {
            mode
        } else {
            DECODER_AUTO
        }
        prefs(ctx, PREFS_NAME)
            .edit()
            .putString(KEY_DECODER_MODE, m)
            // Settings HW switch sync: off for SW, on for Auto/HW/HW+.
            .putBoolean(KEY_HW_DECODE_MPV, m != DECODER_SW)
            .commit()
    }

    fun getHwDecodeMpv(ctx: Context): Boolean = getDecoderMode(ctx) != DECODER_SW

    fun setHwDecodeMpv(ctx: Context, on: Boolean) {
        setDecoderMode(ctx, if (on) DECODER_HW_PLUS else DECODER_SW)
    }

    // mpv hwdec value for the picked mode.
    // HW+ uses vo=mediacodec_embed with true zero-copy "mediacodec"
    // to cut 4K frame-copy RAM overhead; Auto/HW stay on vo=gpu with
    // "mediacodec-copy" for full zoom/aspect/subtitle compatibility.
    fun hwdecValue(ctx: Context): String = when (getDecoderMode(ctx)) {
        DECODER_HW_PLUS -> "mediacodec"
        DECODER_HW -> "mediacodec-copy"
        DECODER_SW -> "no"
        else -> "mediacodec-copy"
    }

    fun voValue(ctx: Context): String = when (getDecoderMode(ctx)) {
        DECODER_HW_PLUS -> "mediacodec_embed"
        else -> "gpu"
    }

    private const val KEY_LAST_VOLUME = "lastVolumePct"
    private val ioLock = Any()

    fun getLastVolumePct(ctx: Context): Int =
        prefs(ctx, PREFS_NAME)
            .getInt(KEY_LAST_VOLUME, 50).coerceIn(1, 100)

    fun setLastVolumePct(ctx: Context, pct: Int) {
        if (pct <= 0) return
        prefs(ctx, PREFS_NAME)
            .edit().putInt(KEY_LAST_VOLUME, pct.coerceIn(1, 100)).commit()
    }

    fun saveLastLink(ctx: Context, key: String, url: String, label: String = "") {
        if (key.isBlank() || url.isBlank()) return
        synchronized(ioLock) {
            val prefs = prefs(ctx, LAST_LINK_NAME)
            val prev = try {
                val raw = prefs.getString(key, null)
                if (raw != null) JSONObject(raw) else null
            } catch (_: Throwable) { null }
            val prevUrl = prev?.optString("url").orEmpty()
            val prevLabel = if (prevUrl == url) prev?.optString("label").orEmpty() else ""
            val finalLabel = label.ifBlank { prevLabel }
            // Skip redundant synchronous flash commit when link is unchanged.
            if (prevUrl == url && prev?.optString("label").orEmpty() == finalLabel) return
            val obj = JSONObject()
                .put("url", url)
                .put("label", finalLabel)
                .put("at", System.currentTimeMillis())
            prefs.edit().putString(key, obj.toString()).commit()
        }
    }

    fun getLastLinkJson(ctx: Context, key: String): String {
        if (key.isBlank()) return ""
        return prefs(ctx, LAST_LINK_NAME)
            .getString(key, "").orEmpty()
    }

    fun getAllLastLinksJson(ctx: Context): String {
        val all = prefs(ctx, LAST_LINK_NAME).all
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
        val prefs = prefs(ctx, PROGRESS_NAME)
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
        prefs.edit().putString(key, existing.toString()).commit()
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
        updateLastLink: Boolean = true,
        allowNearZeroReset: Boolean = false,
    ) {
        if (key.isBlank()) return
        if (updateLastLink && url.isNotBlank()) saveLastLink(ctx, key, url, label)
        synchronized(ioLock) {
            val prefs = prefs(ctx, PROGRESS_NAME)
            val existing = try {
                val raw = prefs.getString(key, null)
                if (raw != null) JSONObject(raw) else JSONObject()
            } catch (_: Throwable) {
                JSONObject()
            }
            val prevSec = existing.optDouble("t", 0.0)
            val prevDurSec = existing.optDouble("d", 0.0)
            val effectiveDurMs = if (durationMs > 0L) durationMs else (prevDurSec * 1000.0).toLong()
            if (effectiveDurMs > 0L) {
                val pct = (positionMs.toDouble() / effectiveDurMs.toDouble()).coerceIn(0.0, 1.0)
                if (effectiveDurMs > 60_000L && pct >= 0.96) {
                    prefs.edit().remove(key).commit()
                    return
                }
                if (positionMs >= 3000L || allowNearZeroReset || prevSec < 3.0) {
                    existing
                        .put("t", positionMs / 1000.0)
                        .put("d", effectiveDurMs / 1000.0)
                        .put("p", pct)
                }
            } else if (positionMs >= 3000L || allowNearZeroReset) {
                // Save seek position even before duration is reported (loading/switch/reconnect).
                existing.put("t", positionMs / 1000.0)
            }
            existing
                .put("title", title.ifBlank { existing.optString("title", "") })
                .put("poster", poster.ifBlank { existing.optString("poster", "") })
                .put("url", url.ifBlank { existing.optString("url", "") })
                .put("label", label.ifBlank { existing.optString("label", "") })
                .put("started", true)
                .put("at", System.currentTimeMillis())
            prefs.edit().putString(key, existing.toString()).commit()
        }
    }

    fun hasProgress(ctx: Context, key: String): Boolean {
        if (key.isBlank()) return false
        val raw = prefs(ctx, PROGRESS_NAME).getString(key, null) ?: return false
        return try {
            JSONObject(raw).has("t")
        } catch (_: Throwable) {
            false
        }
    }

    fun getPositionMs(ctx: Context, key: String): Long {
        if (key.isBlank()) return 0L
        val raw = prefs(ctx, PROGRESS_NAME)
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
        val all = prefs(ctx, PROGRESS_NAME).all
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
        prefs(ctx, PROGRESS_NAME).edit().remove(key).commit()
    }
}
