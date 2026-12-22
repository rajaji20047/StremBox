package com.lagradost.cloudstream3.syncproviders.providers

import com.lagradost.cloudstream3.syncproviders.SubtitleAPI
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.syncproviders.SyncIdName

/**
 * Built-in sync/subtitle provider identities.
 *
 * This host has no sync accounts, so behaviour stays inert (inherited
 * NotImplementedError defaults); the classes exist so plugin dex that
 * references AccountManager providers resolves and installs.
 */
class AniListApi : SyncAPI() {
    override var name: String = "AniList"
    override val idPrefix: String = "anilist"
    override val hasOAuth2: Boolean = true
    override val syncIdName: SyncIdName = SyncIdName.Anilist
}

class MALApi : SyncAPI() {
    override var name: String = "MAL"
    override val idPrefix: String = "mal"
    override val hasOAuth2: Boolean = true
    override val syncIdName: SyncIdName = SyncIdName.MyAnimeList
}

class KitsuApi : SyncAPI() {
    override var name: String = "Kitsu"
    override val idPrefix: String = "kitsu"
    override val hasOAuth2: Boolean = true
    override val syncIdName: SyncIdName = SyncIdName.Kitsu
}

class SimklApi : SyncAPI() {
    override var name: String = "Simkl"
    override val idPrefix: String = "simkl"
    override val hasOAuth2: Boolean = true
    override val syncIdName: SyncIdName = SyncIdName.Simkl
}

class LocalList : SyncAPI() {
    override var name: String = "LocalList"
    override val idPrefix: String = "local"
    override val requiresLogin: Boolean = false
    override val syncIdName: SyncIdName = SyncIdName.LocalList
}

class OpenSubtitlesApi : SubtitleAPI() {
    override var name: String = "OpenSubtitles"
    override val idPrefix: String = "opensubtitles"
}

class Addic7ed : SubtitleAPI() {
    override var name: String = "Addic7ed"
    override val idPrefix: String = "addic7ed"
}

class SubDlApi : SubtitleAPI() {
    override var name: String = "SubDl"
    override val idPrefix: String = "subdl"
}

class SubSourceApi : SubtitleAPI() {
    override var name: String = "SubSource"
    override val idPrefix: String = "subsource"
}
