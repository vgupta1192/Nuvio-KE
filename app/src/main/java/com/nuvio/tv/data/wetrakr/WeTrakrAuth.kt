package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.tracking.TrackingAccount
import com.nuvio.tv.core.tracking.TrackingAccountStore
import com.nuvio.tv.core.tracking.TrackingDeviceAuth
import com.nuvio.tv.core.tracking.TrackingDeviceCode
import com.nuvio.tv.core.tracking.TrackingDevicePoll
import com.nuvio.tv.core.tracking.TrackingProviderId
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * A profile's WeTrakr tokens (Spec 166 W1b; API Authentication read 2026-11-30). The access token lasts 7 days and is
 * refreshed a day before it runs out, or after a 401. Each refresh ROTATES the refresh token (the old one works for
 * about a minute more), so refreshes run one at a time per profile, the call and its save finish even if the caller is
 * cancelled (a rotated token that was never saved would sign the profile out), and the save only lands while the stored
 * account still holds the refresh token that was spent ([TrackingAccountStore.update]). A refused refresh (`401`: revoked,
 * expired after 180 idle days, rotated over a minute ago; `400`: no token sent) marks the account
 * [TrackingAccount.revoked]. Refreshes carry no user token, so only the app key's pause stops them.
 */
class WeTrakrTokens(
    private val client: WeTrakrClient,
    private val accounts: TrackingAccountStore,
    private val quota: WeTrakrQuota,
    private val nowEpochMs: () -> Long = System::currentTimeMillis
) {
    private val locksGuard = Mutex()
    private val locks = mutableMapOf<Int, Mutex>()

    /** A token to send for [profileId], refreshed first when it is close to running out; null = signed out. */
    suspend fun accessToken(profileId: Int): String? {
        val account = usable(accounts.get(profileId, TrackingProviderId.WETRAKR)) ?: return null
        val expiresAt = account.expiresAtEpochMs ?: return account.accessToken
        if (expiresAt - nowEpochMs() > REFRESH_AHEAD_MS) return account.accessToken
        return try {
            refresh(profileId, account.accessToken)
        } catch (failure: WeTrakrException) {
            // WeTrakr unreachable or paused: a token that has not run out yet still works; an expired one would only 401.
            if (nowEpochMs() < expiresAt) account.accessToken else throw failure
        }
    }

    /**
     * Replaces [staleAccessToken]; returns the token to use now, or null when the grant is gone (now marked revoked).
     * Throws [WeTrakrException] when WeTrakr could not be reached or the app key is paused (the account is left as it was).
     */
    suspend fun refresh(profileId: Int, staleAccessToken: String): String? = lockFor(profileId).withLock {
        val current = usable(accounts.get(profileId, TrackingProviderId.WETRAKR)) ?: return@withLock null
        if (current.accessToken != staleAccessToken) return@withLock current.accessToken
        val refreshToken = current.refreshToken ?: run {
            markRevoked(profileId, current)
            return@withLock null
        }
        withContext(NonCancellable) { refreshLocked(profileId, current, refreshToken) }
    }

    private suspend fun refreshLocked(profileId: Int, current: TrackingAccount, refreshToken: String): String? {
        val body = buildJsonObject { put("refresh_token", refreshToken) }.toString()
        val tokens = try {
            parseWeTrakrTokens(appKeyCall(client, quota, WeTrakrRequest(WeTrakrHttpMethod.POST, "/oauth/token/refresh", jsonBody = body)).body)
        } catch (failure: WeTrakrApiException) {
            if (failure.status == 400 || failure.status == 401) {
                markRevoked(profileId, current)
                // A sign-in that landed during the call is kept by markRevoked: use it.
                return usable(accounts.get(profileId, TrackingProviderId.WETRAKR))?.accessToken
            }
            throw failure
        }
        var saved: String? = null
        accounts.update(profileId, TrackingProviderId.WETRAKR) { stored ->
            stored?.takeIf { it.refreshToken == refreshToken && !it.revoked }
                ?.copy(
                    accessToken = tokens.accessToken,
                    // WeTrakr always rotates; a reply without one keeps the spent token, whose next refresh then 401s.
                    refreshToken = tokens.refreshToken ?: refreshToken,
                    expiresAtEpochMs = tokens.expiresAtEpochMs(nowEpochMs())
                )
                ?.also { saved = it.accessToken }
        }
        // Not written: a sign-in or sign-out landed during the call. Use whatever the profile holds now.
        return saved ?: usable(accounts.get(profileId, TrackingProviderId.WETRAKR))?.accessToken
    }

    private suspend fun markRevoked(profileId: Int, seen: TrackingAccount) {
        accounts.update(profileId, TrackingProviderId.WETRAKR) { stored ->
            stored?.takeIf { it.accessToken == seen.accessToken }?.copy(revoked = true)
        }
    }

    private suspend fun lockFor(profileId: Int): Mutex = locksGuard.withLock { locks.getOrPut(profileId) { Mutex() } }

    /**
     * Runs [block] with no refresh in flight for [profileId], handing it the usable account (its access token refreshed
     * first when it has run out; null when there is none, or the refresh was refused): disconnect logs out with the
     * refresh token a refresh would otherwise rotate under it. That refresh must finish once sent (NonCancellable), so a
     * caller's timeout can run past its limit by one refresh.
     */
    internal suspend fun <T> withSettledTokens(profileId: Int, block: suspend (TrackingAccount?) -> T): T = lockFor(profileId).withLock {
        val account = usable(accounts.get(profileId, TrackingProviderId.WETRAKR))
        val expiresAt = account?.expiresAtEpochMs
        val refreshToken = account?.refreshToken
        if (account == null || refreshToken == null || expiresAt == null || nowEpochMs() < expiresAt) return@withLock block(account)
        try {
            withContext(NonCancellable) { refreshLocked(profileId, account, refreshToken) }
        } catch (_: WeTrakrException) {
            // Unreachable or paused: the stored account is unchanged and its logout fails the same way, harmlessly.
        }
        // Refreshed: the new pair. Refused: revoked, so null (its refresh token is spent). Unreachable: unchanged.
        block(usable(accounts.get(profileId, TrackingProviderId.WETRAKR)))
    }

    private companion object {
        const val REFRESH_AHEAD_MS = 24L * 60 * 60 * 1_000
    }
}

/**
 * Signed-in WeTrakr calls for one profile: the quota gate (the app key's and the profile's), the token (refreshed once
 * after a 401) and the allowance headers.
 */
class WeTrakrSession(
    private val client: WeTrakrClient,
    val tokens: WeTrakrTokens,
    val quota: WeTrakrQuota
) {
    suspend fun call(profileId: Int, request: WeTrakrRequest): WeTrakrResponse {
        quota.checkAvailable(profileId)
        val token = tokens.accessToken(profileId) ?: throw WeTrakrSignedOutException()
        return try {
            send(profileId, request, token)
        } catch (failure: WeTrakrApiException) {
            if (failure.status != 401) throw failure
            val fresh = tokens.refresh(profileId, token) ?: throw WeTrakrSignedOutException()
            send(profileId, request, fresh)
        }
    }

    private suspend fun send(profileId: Int, request: WeTrakrRequest, token: String): WeTrakrResponse = client.execute(
        request,
        token,
        beforeSend = { quota.checkAvailable(profileId) },
        onAnswer = { response, failure ->
            response?.let { quota.record(profileId, it.headers) }
            failure?.let { quota.recordFailure(profileId, it) }
        }
    )
}

/**
 * WeTrakr's device sign-in behind Spec 104's sign-in screen: `POST /oauth/device/code`, then `POST /oauth/device/token`
 * every interval (200 tokens, 400 pending, 429 slow down, 418 denied, 404/409/410 start again). [onGrantChange] runs
 * once an approval is saved and after a disconnect: it drops the profile's synced WeTrakr data, which belonged to the
 * previous grant (maybe another WeTrakr account). The app key's pause (a `423`, the app's day spent) stops every call.
 */
class WeTrakrDeviceAuth(
    private val client: WeTrakrClient,
    private val configuration: WeTrakrApiConfiguration,
    private val accounts: TrackingAccountStore,
    private val session: WeTrakrSession,
    private val onGrantChange: suspend (profileId: Int) -> Unit = {},
    private val spareCode: WeTrakrSpareCode = WeTrakrSpareCode(),
    private val nowEpochMs: () -> Long = System::currentTimeMillis
) : TrackingDeviceAuth {

    /** The setup check's code when it is still good for this key (K3), else a new one. */
    override suspend fun start(profileId: Int): TrackingDeviceCode {
        val clientId = configuration.requireClientId()
        spareCode.take(clientId, nowEpochMs())?.let { return it }
        return parseWeTrakrDeviceCode(appKeyCall(client, session.quota, weTrakrDeviceCodeRequest(clientId), clientId).body, nowEpochMs())
    }

    override suspend fun poll(profileId: Int, code: TrackingDeviceCode): TrackingDevicePoll {
        val clientId = configuration.requireClientId()
        val body = buildJsonObject {
            put("code", code.deviceCode)
            put("client_id", clientId)
        }.toString()
        val request = WeTrakrRequest(WeTrakrHttpMethod.POST, "/oauth/device/token", jsonBody = body, retryRateLimit = false)
        val tokens = try {
            parseWeTrakrTokens(appKeyCall(client, session.quota, request, clientId).body)
        } catch (failure: WeTrakrApiException) {
            // WeTrakr answers by status; the RFC 8628 codes in a 400 body are read too, in case it moves to them.
            val error = failure.error?.lowercase()
            return when (failure.status) {
                400 if error == null || error == "authorization_pending" -> TrackingDevicePoll.Pending
                400 if error == "slow_down" -> TrackingDevicePoll.SlowDown
                400 if error == "access_denied" -> TrackingDevicePoll.Denied
                400 if error == "expired_token" -> TrackingDevicePoll.Expired
                429 -> TrackingDevicePoll.SlowDown
                418 -> TrackingDevicePoll.Denied
                404, 409, 410 -> TrackingDevicePoll.Expired
                else -> throw failure
            }
        }
        // A sign-in must leave a refresh token: without one the profile would be signed out within 7 days.
        val refreshToken = tokens.refreshToken ?: throw unexpectedShape()
        // A new grant, maybe another WeTrakr account: the old account's allowance (a pause) and data are not its.
        session.quota.clear(profileId)
        // Together: a sign-in closed mid-way must not leave the new account over the old account's data. Cleared before
        // too, so a process killed between the two cannot either; after, so a sync that read the old account cannot.
        withContext(NonCancellable) {
            onGrantChange(profileId)
            accounts.save(
                profileId,
                TrackingProviderId.WETRAKR,
                TrackingAccount(
                    accessToken = tokens.accessToken,
                    refreshToken = refreshToken,
                    expiresAtEpochMs = tokens.expiresAtEpochMs(nowEpochMs())
                )
            )
            onGrantChange(profileId)
        }
        fillAccountName(profileId)
        return TrackingDevicePoll.Approved
    }

    /**
     * Logs the grant out at WeTrakr (`POST /oauth/logout`, best effort, 10 s; skipped while the app key is paused or gone),
     * then forgets it on this TV whatever happened (Spec 166 R5). With no refresh in flight, and with an access token
     * refreshed first if it ran out (logout needs a valid bearer). Never throws a WeTrakr failure: the setup's sign-out
     * of every profile relies on that.
     */
    override suspend fun disconnect(profileId: Int) {
        try {
            val clientId = configuration.clientId()?.takeIf(String::isNotBlank) ?: return
            withTimeoutOrNull(LOGOUT_TIMEOUT_MS) {
                session.tokens.withSettledTokens(profileId) { account ->
                    val refreshToken = account?.refreshToken ?: return@withSettledTokens
                    val body = buildJsonObject { put("refresh_token", refreshToken) }.toString()
                    try {
                        client.execute(
                            WeTrakrRequest(WeTrakrHttpMethod.POST, "/oauth/logout", jsonBody = body),
                            account.accessToken,
                            clientId,
                            beforeSend = { session.quota.checkAvailable(null) },
                            onAnswer = { _, failure -> failure?.let { session.quota.recordFailure(null, it) } }
                        )
                    } catch (_: WeTrakrException) {
                        // The grant stays on wetrakr.com (its connected apps can remove it); this TV forgets it below.
                    }
                    Unit
                }
            }
        } finally {
            // Even when the caller is cancelled mid-logout: Disconnect must never leave the account behind.
            withContext(NonCancellable) {
                accounts.clear(profileId, TrackingProviderId.WETRAKR)
                session.quota.clear(profileId)
                onGrantChange(profileId)
            }
        }
    }

    /** The hub shows the WeTrakr name (`/account/settings`); a failure leaves it blank until a later sign-in. */
    private suspend fun fillAccountName(profileId: Int) {
        val name = try {
            weTrakrAccountName(session.call(profileId, WeTrakrRequest(WeTrakrHttpMethod.GET, "/account/settings")).body)
        } catch (_: WeTrakrException) {
            null
        } ?: return
        accounts.update(profileId, TrackingProviderId.WETRAKR) { stored -> stored?.copy(accountName = name) }
    }

    private companion object {
        const val LOGOUT_TIMEOUT_MS = 10_000L
    }
}

/**
 * A device code reply as the sign-in screen shows it. Read for the sign-in and for the setup check (K3), whose code the
 * first Connect then reuses ([WeTrakrSpareCode]).
 */
internal fun parseWeTrakrDeviceCode(body: String, nowEpochMs: Long): TrackingDeviceCode {
    val reply = decodeWeTrakr(WeTrakrDeviceCodeReply.serializer(), body)
    val deviceCode = reply.deviceCode?.takeIf(TOKEN_SHAPE::matches) ?: throw unexpectedShape()
    val userCode = reply.userCode?.takeIf(USER_CODE_SHAPE::matches) ?: throw unexpectedShape()
    return TrackingDeviceCode(
        deviceCode = deviceCode,
        userCode = userCode,
        verificationUri = reply.verificationUrl?.takeIf(::isWeTrakrPage) ?: VERIFICATION_URL,
        verificationUriComplete = "$VERIFICATION_URL?code=$userCode",
        expiresAtEpochMs = nowEpochMs + (reply.expiresIn?.toLong()?.takeIf { it in 1..MAX_CODE_SECONDS } ?: DEFAULT_CODE_SECONDS) * 1_000L,
        intervalSeconds = reply.interval?.toInt()?.takeIf { it in 1..MAX_INTERVAL_SECONDS } ?: DEFAULT_INTERVAL_SECONDS
    )
}

/**
 * The sign-in code the setup check got (K3: each check spends one of the 5 codes WeTrakr gives an address per 15
 * minutes), kept for the first Connect on this TV while it has [MIN_LEFT_MS] to run and the key is the one it was asked
 * for; taken once. A device code belongs to no profile until one polls it, so whichever profile connects first uses it.
 */
class WeTrakrSpareCode {
    private val held = AtomicReference<Pair<String, TrackingDeviceCode>?>(null)

    fun offer(clientId: String, code: TrackingDeviceCode) = held.set(clientId to code)

    fun take(clientId: String, nowEpochMs: Long): TrackingDeviceCode? {
        val (heldFor, code) = held.getAndSet(null) ?: return null
        return code.takeIf { heldFor == clientId && it.expiresAtEpochMs - nowEpochMs >= MIN_LEFT_MS }
    }

    fun clear() = held.set(null)

    private companion object {
        /** Long enough to read the code off the TV and type it in on a phone. */
        const val MIN_LEFT_MS = 3L * 60_000L
    }
}

private const val VERIFICATION_URL = "https://wetrakr.com/activate"
private const val DEFAULT_CODE_SECONDS = 600L
private const val MAX_CODE_SECONDS = 3_600L
private const val DEFAULT_INTERVAL_SECONDS = 5
private const val MAX_INTERVAL_SECONDS = 60
private val USER_CODE_SHAPE = Regex("[A-Za-z0-9-]{4,32}")

/** A call made with the app key alone (`/oauth/`): gated and recorded against the app key's allowance only. */
private suspend fun appKeyCall(
    client: WeTrakrClient,
    quota: WeTrakrQuota,
    request: WeTrakrRequest,
    clientId: String? = null
): WeTrakrResponse = client.execute(
    request,
    accessToken = null,
    clientId = clientId,
    beforeSend = { quota.checkAvailable(null) },
    onAnswer = { response, failure ->
        response?.let { quota.record(null, it.headers) }
        failure?.let { quota.recordFailure(null, it) }
    }
)

/** `https://wetrakr.com/...` or `www.`, nothing else: the address shown and encoded into the QR. */
internal fun isWeTrakrPage(value: String): Boolean {
    val url = value.toHttpUrlOrNull() ?: return false
    return url.isHttps && url.host in WETRAKR_HOSTS && url.username.isEmpty() && url.password.isEmpty()
}

internal data class WeTrakrTokenSet(val accessToken: String, val refreshToken: String?, val expiresInSeconds: Long?) {
    /** WeTrakr's access tokens last 7 days; an absent or implausible lifetime reads as that. */
    fun expiresAtEpochMs(nowEpochMs: Long): Long =
        nowEpochMs + (expiresInSeconds?.takeIf { it in MIN_TOKEN_SECONDS..MAX_TOKEN_SECONDS } ?: DEFAULT_TOKEN_SECONDS) * 1_000L

    override fun toString(): String = "WeTrakrTokenSet(expiresInSeconds=$expiresInSeconds)"
}

/**
 * A token reply: `access_token`, then `refresh_token` (the standard name; a refresh also sends it as `new_refresh_token`,
 * same value). Both go into a header or body later, so only visible ASCII is taken; a `token_type` other than Bearer
 * is not a reply this app understands.
 */
internal fun parseWeTrakrTokens(body: String): WeTrakrTokenSet {
    val reply = decodeWeTrakr(WeTrakrTokenReply.serializer(), body)
    if (reply.tokenType != null && !reply.tokenType.equals("Bearer", ignoreCase = true)) throw unexpectedShape()
    val access = reply.accessToken?.takeIf(TOKEN_SHAPE::matches) ?: throw unexpectedShape()
    val refresh = (reply.refreshToken ?: reply.newRefreshToken)?.takeIf(TOKEN_SHAPE::matches)
    return WeTrakrTokenSet(access, refresh, reply.expiresIn?.toLong())
}

/** `display_name`, else `username`, from the User the account call returns (under `info`, or flat; maybe under `user`). */
internal fun weTrakrAccountName(body: String): String? {
    val root = try {
        weTrakrJson.parseToJsonElement(body) as? JsonObject
    } catch (_: SerializationException) {
        null
    } ?: return null
    val user = root["user"] as? JsonObject ?: root
    val info = user["info"] as? JsonObject
    return listOfNotNull(info, user).firstNotNullOfOrNull { fields ->
        listOf("display_name", "username").firstNotNullOfOrNull { key ->
            (fields[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_NAME_CHARS }
        }
    }
}

/** Decodes a WeTrakr reply; a wrong shape is a [WeTrakrException] whose message never carries the body (KT-JSON-04). */
internal fun <T> decodeWeTrakr(serializer: KSerializer<T>, body: String): T = try {
    weTrakrJson.decodeFromString(serializer, body)
} catch (_: SerializationException) {
    throw unexpectedShape()
} catch (_: IllegalArgumentException) {
    throw unexpectedShape()
}

internal fun unexpectedShape(): WeTrakrException = WeTrakrException("WeTrakr reply has an unexpected shape")

private fun usable(account: TrackingAccount?): TrackingAccount? = account?.takeIf { !it.revoked && it.accessToken.isNotBlank() }

/** Visible ASCII, no spaces, bounded: a token goes into an `Authorization` header or a JSON body. */
private val TOKEN_SHAPE = Regex("[!-~]{1,4096}")
private val WETRAKR_HOSTS = setOf("wetrakr.com", "www.wetrakr.com")
private const val DEFAULT_TOKEN_SECONDS = 7L * 24 * 60 * 60

/**
 * Shorter lifetimes read as the default: the refresh runs a day ahead, so a short one would refresh on every call. A
 * token that really runs out sooner 401s and is refreshed then.
 */
private const val MIN_TOKEN_SECONDS = 2L * 24 * 60 * 60
private const val MAX_TOKEN_SECONDS = 400L * 24 * 60 * 60
private const val MAX_NAME_CHARS = 64

@Serializable
internal data class WeTrakrTokenReply(
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("new_refresh_token") val newRefreshToken: String? = null,
    @SerialName("token_type") val tokenType: String? = null,
    /** A Double so `604800.0` reads too (R1); whole seconds are kept. */
    @SerialName("expires_in") val expiresIn: Double? = null
) {
    override fun toString(): String = "WeTrakrTokenReply(expiresIn=$expiresIn)"
}

@Serializable
internal data class WeTrakrDeviceCodeReply(
    @SerialName("device_code") val deviceCode: String? = null,
    @SerialName("user_code") val userCode: String? = null,
    @SerialName("verification_url") val verificationUrl: String? = null,
    /** Doubles so `600.0` reads too (R1); whole seconds are kept. */
    @SerialName("expires_in") val expiresIn: Double? = null,
    @SerialName("interval") val interval: Double? = null
) {
    override fun toString(): String = "WeTrakrDeviceCodeReply(userCode=$userCode)"
}
