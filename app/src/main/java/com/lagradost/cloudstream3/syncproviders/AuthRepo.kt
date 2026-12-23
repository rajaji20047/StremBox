package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.mvvm.safeAsync

/** General-purpose repo. */
class PlainAuthRepo(api: AuthAPI) : AuthRepo(api)

/**
 * Safe abstraction for [AuthAPI] that provides both a catching interface,
 * and automatic token management.
 */
abstract class AuthRepo(open val api: AuthAPI) {
    fun isValidRedirectUrl(url: String): Boolean =
        safe { api.isValidRedirectUrl(url) } ?: false

    val idPrefix: String
        get() = api.idPrefix

    val name: String
        get() = api.name

    val icon: Int?
        get() = api.icon

    val requiresLogin: Boolean
        get() = api.requiresLogin

    val createAccountUrl: String?
        get() = api.createAccountUrl

    val hasOAuth2: Boolean
        get() = api.hasOAuth2

    val hasPin: Boolean
        get() = api.hasPin

    val hasInApp: Boolean
        get() = api.hasInApp

    val inAppLoginRequirement: AuthLoginRequirement?
        get() = api.inAppLoginRequirement

    val isAvailable: Boolean
        get() = !api.requiresLogin || authUser() != null

    val accounts: Array<AuthData>
        get() = AccountManager.accounts(idPrefix)

    var accountId: Int
        get() = synchronized(AccountManager.cachedAccountIds) {
            AccountManager.cachedAccountIds[idPrefix] ?: AccountManager.NONE_ID
        }
        set(value) {
            AccountManager.updateAccountsId(idPrefix, value)
        }

    protected suspend fun freshAuth(): AuthData? {
        val auth = authData() ?: return null
        if (!auth.token.isAccessTokenExpired()) return auth
        val newToken = safeAsync { api.refreshToken(auth.token) } ?: return auth
        var newAuth = AuthData(auth.user, newToken)
        safeAsync { api.user(newToken) }?.let { user ->
            newAuth = AuthData(user, newToken)
        }
        refreshUser(newAuth)
        return newAuth
    }

    fun openOAuth2Page(): Boolean {
        val page = safe { api.loginRequest() } ?: return false
        synchronized(oauthPayload) {
            oauthPayload[idPrefix] = page.payload
        }
        return CloudStreamApp.openBrowser(page.url)
    }

    fun openOAuth2PageWithToast() {
        val opened = runCatching { openOAuth2Page() }
            .onFailure { logError(it) }
            .getOrDefault(false)
        if (!opened) {
            CommonActivity.showToast("Failed to open ${api.name} login")
        }
    }

    suspend fun logout(from: AuthUser) {
        accounts.firstOrNull { it.user.id == from.id }?.let { auth ->
            runCatching { api.invalidateToken(auth.token) }
        }
        AccountManager.updateAccounts(
            idPrefix,
            accounts.filter { it.user.id != from.id }.toTypedArray(),
        )
        if (accountId == from.id) {
            accountId = AccountManager.NONE_ID
        }
    }

    fun refreshUser(newAuth: AuthData) {
        val current = accounts
        val index = current.indexOfFirst { it.user.id == newAuth.user.id }
        val updated = if (index >= 0) {
            current.copyOf().also { it[index] = newAuth }
        } else {
            current + newAuth
        }
        AccountManager.updateAccounts(idPrefix, updated)
    }

    fun authData(): AuthData? = synchronized(AccountManager.cachedAccountIds) {
        val id = AccountManager.cachedAccountIds[idPrefix]
            ?: return@synchronized null
        accounts.firstOrNull { it.user.id == id }
    }

    fun authToken(): AuthToken? = authData()?.token

    fun authUser(): AuthUser? = authData()?.user

    suspend fun pinRequest(): AuthPinData? = api.pinRequest()

    private suspend fun setupLogin(token: AuthToken): Boolean {
        val user = api.user(token) ?: return false
        if (accounts.any { it.user.id == user.id }) {
            throw ErrorLoadingException("Already logged into this account")
        }
        AccountManager.updateAccounts(idPrefix, accounts + AuthData(user, token))
        accountId = user.id
        if (this is SyncRepo) {
            requireLibraryRefresh = true
        }
        return true
    }

    suspend fun login(form: AuthLoginResponse): Boolean =
        runCatching {
            val token = api.login(form) ?: return@runCatching false
            setupLogin(token)
        }.onFailure { logError(it) }.getOrDefault(false)

    suspend fun login(payload: AuthPinData): Boolean =
        runCatching {
            val token = api.login(payload) ?: return@runCatching false
            setupLogin(token)
        }.onFailure { logError(it) }.getOrDefault(false)

    suspend fun login(redirectUrl: String): Boolean =
        runCatching {
            val payload = synchronized(oauthPayload) { oauthPayload[idPrefix] }
            val token = api.login(redirectUrl, payload)
                ?: return@runCatching false
            setupLogin(token)
        }.onFailure { logError(it) }.getOrDefault(false)

    companion object {
        @JvmField
        val `$stable`: Int = 0

        private val oauthPayload: MutableMap<String, String?> = mutableMapOf()
    }
}
