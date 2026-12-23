package com.lagradost.cloudstream3.syncproviders

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.base64Encode
import java.net.URLDecoder
import java.security.SecureRandom

/**
 * Auth ABI for sync/subtitle providers, mirroring upstream CloudStream.
 *
 * This host has no sync accounts: providers exist so plugin dex resolves
 * and installs. Login flows stay inert unless a plugin drives them.
 */
data class AuthLoginPage(
    val url: String,
    val payload: String? = null,
)

data class AuthToken(
    @JsonProperty("accessToken") val accessToken: String? = null,
    @JsonProperty("refreshToken") val refreshToken: String? = null,
    @JsonProperty("accessTokenLifetime") val accessTokenLifetime: Long? = null,
    @JsonProperty("refreshTokenLifetime") val refreshTokenLifetime: Long? = null,
    @JsonProperty("payload") val payload: String? = null,
) {
    fun isAccessTokenExpired(marginSec: Long = 10L): Boolean =
        accessTokenLifetime != null && APIHolder.unixTime + marginSec >= accessTokenLifetime

    fun isRefreshTokenExpired(marginSec: Long = 10L): Boolean =
        refreshTokenLifetime != null && APIHolder.unixTime + marginSec >= refreshTokenLifetime
}

data class AuthUser(
    @JsonProperty("name") val name: String?,
    @JsonProperty("id") val id: Int,
    @JsonProperty("profilePicture") val profilePicture: String? = null,
    @JsonProperty("profilePictureHeaders")
    @JsonAlias("profilePictureHeader")
    val profilePictureHeaders: Map<String, String>? = null,
)

data class AuthData(
    val user: AuthUser,
    val token: AuthToken,
)

data class AuthPinData(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val expiresIn: Int,
    val interval: Int,
)

data class AuthLoginRequirement(
    val password: Boolean = false,
    val username: Boolean = false,
    val email: Boolean = false,
    val server: Boolean = false,
)

data class AuthLoginResponse(
    @JsonProperty("password") val password: String?,
    @JsonProperty("username") val username: String?,
    @JsonProperty("email") val email: String?,
    @JsonProperty("server") val server: String?,
)

abstract class AuthAPI {
    open var name: String = "NONE"
    open val idPrefix: String = "NONE"
    open val icon: Int? = null
    open val requiresLogin: Boolean = true
    open val createAccountUrl: String? = null
    open val redirectUrlIdentifier: String? = null
    open val hasOAuth2: Boolean = false
    open val hasPin: Boolean = false
    open val hasInApp: Boolean = false
    open val inAppLoginRequirement: AuthLoginRequirement? = null

    @Throws
    open fun isValidRedirectUrl(url: String): Boolean {
        val identifier = redirectUrlIdentifier ?: return false
        return url.contains("/$identifier")
    }

    @Throws
    open suspend fun login(redirectUrl: String, payload: String?): AuthToken? =
        throw NotImplementedError()

    @Throws
    open fun loginRequest(): AuthLoginPage? = throw NotImplementedError()

    @Throws
    open suspend fun pinRequest(): AuthPinData? = throw NotImplementedError()

    @Throws
    open suspend fun refreshToken(token: AuthToken): AuthToken? =
        throw NotImplementedError()

    @Throws
    open suspend fun login(payload: AuthPinData): AuthToken? =
        throw NotImplementedError()

    @Throws
    open suspend fun login(form: AuthLoginResponse): AuthToken? =
        throw NotImplementedError()

    @Throws
    open suspend fun user(token: AuthToken?): AuthUser? =
        throw NotImplementedError()

    @Throws
    open suspend fun invalidateToken(token: AuthToken): Nothing =
        throw NotImplementedError()

    @Deprecated("Use AuthRepo instead")
    fun toRepo(): AuthRepo = when (this) {
        is SubtitleAPI -> SubtitleRepo(this)
        is SyncAPI -> SyncRepo(this)
        else -> throw NotImplementedError()
    }

    @Deprecated("Use AuthRepo instead")
    fun loginInfo(): LoginInfo? {
        val repo = toRepo()
        val user = repo.authUser() ?: return null
        val index = repo.accounts.indexOfFirst { it.user.id == user.id }
        return LoginInfo(user.profilePicture, user.name, index)
    }

    @Deprecated("Use SyncRepo instead")
    suspend fun getPersonalLibrary(): SyncAPI.LibraryMetadata? =
        (toRepo() as? SyncRepo)?.library()?.getOrThrow()

    class LoginInfo(
        val profilePicture: String? = null,
        val name: String?,
        val accountIndex: Int,
    )

    companion object {
        @JvmField
        val `$stable`: Int = 0

        @Deprecated("Use APIHolder.unixTime instead")
        val unixTime: Long
            get() = APIHolder.unixTime

        @Deprecated("Use APIHolder.unixTimeMS instead")
        val unixTimeMs: Long
            get() = APIHolder.unixTimeMS

        fun splitRedirectUrl(redirectUrl: String): Map<String, String> {
            val normalized = redirectUrl
                .replace(AccountManager.APP_STRING, "https")
                .replace("/#", "?")
            val query = normalized.substringAfter('?', "")
            if (query.isEmpty()) return emptyMap()
            return query.split('&').mapNotNull { pair ->
                val key = pair.substringBefore('=', "")
                if (key.isEmpty()) return@mapNotNull null
                val value = pair.substringAfter('=', "")
                runCatching {
                    URLDecoder.decode(key, "UTF-8") to
                        URLDecoder.decode(value, "UTF-8")
                }.getOrElse { key to value }
            }.toMap()
        }

        fun generateCodeVerifier(): String {
            val bytes = ByteArray(96)
            SecureRandom().nextBytes(bytes)
            return base64Encode(bytes)
                .replace("=", "")
                .replace("+", "-")
                .replace("/", "_")
                .replace("\n", "")
                .replace("\r", "")
        }
    }
}
