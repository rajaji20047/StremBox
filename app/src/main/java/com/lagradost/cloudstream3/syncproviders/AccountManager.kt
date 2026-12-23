package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.syncproviders.providers.Addic7ed
import com.lagradost.cloudstream3.syncproviders.providers.AniListApi
import com.lagradost.cloudstream3.syncproviders.providers.KitsuApi
import com.lagradost.cloudstream3.syncproviders.providers.LocalList
import com.lagradost.cloudstream3.syncproviders.providers.MALApi
import com.lagradost.cloudstream3.syncproviders.providers.OpenSubtitlesApi
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi
import com.lagradost.cloudstream3.syncproviders.providers.SubDlApi
import com.lagradost.cloudstream3.syncproviders.providers.SubSourceApi
import com.lagradost.cloudstream3.utils.videoskip.AnimeSkipAuth

/**
 * Account registry ABI used by sync/subtitle providers.
 *
 * This host has no sync accounts: caches start empty and only fill if a
 * plugin drives a login through [AuthRepo]. Storage stays inside the
 * host sandbox via [CloudStreamApp] keys.
 */
abstract class AccountManager {
    companion object {
        @JvmField
        val `$stable`: Int = 0

        const val NONE_ID: Int = -1

        val malApi: MALApi = MALApi()
        val kitsuApi: KitsuApi = KitsuApi()
        val aniListApi: AniListApi = AniListApi()
        val simklApi: SimklApi = SimklApi()
        val localListApi: LocalList = LocalList()
        val openSubtitlesApi: OpenSubtitlesApi = OpenSubtitlesApi()
        val addic7ed: Addic7ed = Addic7ed()
        val subDlApi: SubDlApi = SubDlApi()
        val subSourceApi: SubSourceApi = SubSourceApi()
        val animeSkipApi: AnimeSkipAuth = AnimeSkipAuth()

        var cachedAccounts: MutableMap<String, Array<AuthData>> = mutableMapOf()
        var cachedAccountIds: MutableMap<String, Int> = mutableMapOf()

        const val ACCOUNT_TOKEN: String = "auth_token"
        const val ACCOUNT_IDS: String = "auth_ids"

        const val APP_STRING: String = "cloudstreamapp"
        const val APP_STRING_REPO: String = "cloudstreamrepo"
        const val APP_STRING_PLAYER: String = "cloudstreamplayer"
        const val APP_STRING_SEARCH: String = "cloudstreamsearch"
        const val APP_STRING_RESUME_WATCHING: String =
            "cloudstreamcontinuewatching"

        val allApis: Array<AuthRepo> = arrayOf(
            SyncRepo(malApi),
            SyncRepo(kitsuApi),
            SyncRepo(aniListApi),
            SyncRepo(simklApi),
            SyncRepo(localListApi),
            SubtitleRepo(openSubtitlesApi),
            SubtitleRepo(addic7ed),
            SubtitleRepo(subDlApi),
            PlainAuthRepo(animeSkipApi),
            SubtitleRepo(subSourceApi),
        )

        val subtitleProviders: Array<SubtitleRepo> = arrayOf(
            SubtitleRepo(openSubtitlesApi),
            SubtitleRepo(addic7ed),
            SubtitleRepo(subDlApi),
            SubtitleRepo(subSourceApi),
        )

        val syncApis: Array<SyncRepo> = arrayOf(
            SyncRepo(malApi),
            SyncRepo(kitsuApi),
            SyncRepo(aniListApi),
            SyncRepo(simklApi),
            SyncRepo(localListApi),
        )

        init {
            runCatching {
                allApis.forEach { repo ->
                    cachedAccounts[repo.idPrefix] = loadAccounts(repo.idPrefix)
                }
                updateAccountIds()
            }
        }

        private fun loadAccounts(prefix: String): Array<AuthData> {
            return runCatching {
                CloudStreamApp.getKeyClass(
                    "$ACCOUNT_TOKEN/$prefix",
                    Array<AuthData>::class.java,
                )
            }.getOrNull() ?: emptyArray()
        }

        fun accounts(prefix: String): Array<AuthData> {
            require(prefix != "NONE") { "Invalid account prefix" }
            return synchronized(cachedAccounts) {
                cachedAccounts.getOrPut(prefix) { loadAccounts(prefix) }
            }
        }

        fun updateAccounts(prefix: String, array: Array<AuthData>) {
            require(prefix != "NONE") { "Invalid account prefix" }
            synchronized(cachedAccounts) {
                cachedAccounts[prefix] = array
            }
            runCatching {
                CloudStreamApp.setKey("$ACCOUNT_TOKEN/$prefix", array)
            }
        }

        fun updateAccountsId(prefix: String, id: Int) {
            synchronized(cachedAccountIds) {
                cachedAccountIds[prefix] = id
                runCatching {
                    CloudStreamApp.setKey(ACCOUNT_IDS, HashMap(cachedAccountIds))
                }
            }
        }

        fun updateAccountIds() {
            val stored = runCatching {
                CloudStreamApp.getKeyClass(
                    ACCOUNT_IDS,
                    HashMap::class.java,
                )
            }.getOrNull()
            synchronized(cachedAccountIds) {
                cachedAccountIds.clear()
                stored?.forEach { (key, value) ->
                    val prefix = key as? String ?: return@forEach
                    val id = (value as? Number)?.toInt() ?: return@forEach
                    cachedAccountIds[prefix] = id
                }
            }
        }

        fun initMainAPI() {
            LoadResponse.malIdPrefix = malApi.idPrefix
            LoadResponse.kitsuIdPrefix = kitsuApi.idPrefix
            LoadResponse.aniListIdPrefix = aniListApi.idPrefix
            LoadResponse.simklIdPrefix = simklApi.idPrefix
        }

        fun secondsToReadable(seconds: Int, completedValue: String): String {
            if (seconds <= 0) return completedValue
            val hours = seconds / 3600
            val minutes = (seconds % 3600) / 60
            val secs = seconds % 60
            return when {
                hours > 0 -> "${hours}h ${minutes}m"
                minutes > 0 -> "${minutes}m ${secs}s"
                else -> "${secs}s"
            }
        }
    }
}
