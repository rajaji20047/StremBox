package com.strembox.app

import android.app.Application

/**
 * Player and home run in one process (KING
 * 2026-12-27): the separate ":player" process and
 * its WebView data-directory suffix are gone, so
 * there is no per-process setup left here. The
 * class stays because the manifest names it.
 */
class StremBoxApp : Application()
