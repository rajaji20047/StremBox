package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.SubtitleFile

/**
 * Stateless subtitle class for external subtitles.
 *
 * All non-null [AuthToken] will be non-expired when each function is called.
 */
abstract class SubtitleAPI : AuthAPI() {
    @Throws
    open suspend fun search(auth: AuthData?, query: String): List<SubtitleFile>? =
        throw NotImplementedError()

    @Throws
    open suspend fun load(auth: AuthData?, subtitle: SubtitleFile): String? =
        throw NotImplementedError()
}

/** Stateless safe abstraction of [SubtitleAPI]. */
class SubtitleRepo(override val api: SubtitleAPI) : AuthRepo(api) {
    suspend fun search(query: String): Result<List<SubtitleFile>?> =
        runCatching { api.search(freshAuth(), query) }

    suspend fun load(subtitle: SubtitleFile): Result<String?> =
        runCatching { api.load(freshAuth(), subtitle) }
}

/** Work in progress. */
abstract class BackupAPI : AuthAPI()
