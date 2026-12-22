package com.lagradost.cloudstream3.utils.videoskip

import com.lagradost.cloudstream3.syncproviders.AuthAPI

/** AnimeSkip auth identity; inert in this host (no sync accounts). */
class AnimeSkipAuth : AuthAPI() {
    override var name: String = "AnimeSkip"
    override val idPrefix: String = "animeskip"
}
