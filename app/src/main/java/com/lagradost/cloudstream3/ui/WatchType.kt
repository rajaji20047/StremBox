package com.lagradost.cloudstream3.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes

/**
 * Watch-status ABI used by sync providers.
 *
 * Resource ids are placeholders: this host has no matching CloudStream
 * resources, but the enum shape (internalId, stringRes, iconRes) matches
 * upstream so plugin dex resolves.
 */
enum class WatchType(
    val internalId: Int,
    @StringRes val stringRes: Int,
    @DrawableRes val iconRes: Int,
) {
    WATCHING(0, 0, 0),
    COMPLETED(1, 0, 0),
    ONHOLD(2, 0, 0),
    DROPPED(3, 0, 0),
    PLANTOWATCH(4, 0, 0),
    NONE(5, 0, 0);

    companion object {
        fun fromInternalId(id: Int?): WatchType =
            entries.find { it.internalId == id } ?: NONE
    }
}

enum class SyncWatchType(
    val internalId: Int,
    @StringRes val stringRes: Int,
    @DrawableRes val iconRes: Int,
) {
    NONE(-1, 0, 0),
    WATCHING(0, 0, 0),
    COMPLETED(1, 0, 0),
    ONHOLD(2, 0, 0),
    DROPPED(3, 0, 0),
    PLANTOWATCH(4, 0, 0),
    REWATCHING(5, 0, 0);

    companion object {
        fun fromInternalId(id: Int?): SyncWatchType =
            entries.find { it.internalId == id } ?: NONE
    }
}
