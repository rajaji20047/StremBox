package com.strembox.app

import android.app.Application
import android.os.Build
import android.webkit.WebView

/**
 * Player runs in its own ":player" process (KING
 * 2026-12-23, memory kill permanent fix): the home/CS3
 * memory and the playback peak no longer share one
 * process, so the low-memory killer takes the stopped
 * home process first and the video keeps playing.
 *
 * A secondary process that uses WebView (the player
 * overlay) must set its own data-directory suffix
 * before any WebView is created in that process,
 * otherwise Android throws "Using WebView from more
 * than one process at once with the same data
 * directory is not supported" and the player crashes
 * on open. The overlay keeps no storage of its own
 * (domStorage off, data arrives via intent/bridge),
 * so a separate directory changes nothing visible.
 */
class StremBoxApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val process = getProcessName()
            if (process != null && process != packageName) {
                try {
                    WebView.setDataDirectorySuffix("player")
                } catch (_: Throwable) {
                }
            }
        }
    }
}
