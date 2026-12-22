package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.ui.SyncWatchType

/** Stateless safe abstraction of [SyncAPI]. */
class SyncRepo(override val api: SyncAPI) : AuthRepo(api) {
    var requireLibraryRefresh: Boolean
        get() = api.requireLibraryRefresh
        set(value) {
            api.requireLibraryRefresh = value
        }

    val syncIdName: SyncIdName?
        get() = api.syncIdName

    val mainUrl: String
        get() = api.mainUrl

    val supportedWatchTypes: Set<SyncWatchType>
        get() = api.supportedWatchTypes

    suspend fun updateStatus(
        id: String,
        newStatus: SyncAPI.AbstractSyncStatus,
    ): Result<Boolean> = runCatching {
        api.updateStatus(freshAuth(), id, newStatus)
    }

    suspend fun status(id: String): Result<SyncAPI.AbstractSyncStatus?> =
        runCatching { api.status(freshAuth(), id) }

    suspend fun load(id: String): Result<SyncAPI.SyncResult?> =
        runCatching { api.load(freshAuth(), id) }

    suspend fun search(query: String): Result<List<SyncAPI.SyncSearchResult>?> =
        runCatching { api.search(freshAuth(), query) }

    suspend fun library(): Result<SyncAPI.LibraryMetadata?> =
        runCatching { api.library(freshAuth()) }

    fun urlToId(url: String): String? = api.urlToId(url)
}
