package com.nuvio.tv.data.wetrakr

import java.util.Calendar
import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Why calls stopped (Spec 166 R3): the key is off (`423`), the app key's day is spent, or the user's is. */
enum class WeTrakrPause { KEY_SUSPENDED, APP_QUOTA, USER_QUOTA }

/**
 * One daily allowance as WeTrakr last reported it ([limit] / [remaining] from the reply headers, never a local count),
 * and the pause, if any: until [pausedUntilEpochMs] nothing is sent.
 */
data class WeTrakrQuotaState(
    val limit: Int? = null,
    val remaining: Int? = null,
    val pause: WeTrakrPause? = null,
    val pausedUntilEpochMs: Long? = null
) {
    fun isPaused(nowEpochMs: Long): Boolean = pausedUntilEpochMs != null && nowEpochMs < pausedUntilEpochMs
}

/**
 * WeTrakr's allowances, in memory: after a restart the first call learns them again (a refused call costs nothing, API
 * Limits read 2026-11-30). Two kinds: this TV's app key ([app]: `X-App-Quota-*`, the `APP_QUOTA_EXCEEDED` pause and a
 * `423` key-off), shared by every profile; and each signed-in profile's account ([users]: `X-Quota-*`, paused by
 * `QUOTA_EXCEEDED` or `APP_USER_QUOTA_EXCEEDED`). Every daily count resets at midnight UTC. A key-off holds until a
 * new key is pasted ([clearApp]) or the app restarts (one call then learns it again): `KEY_SUSPENDED_UNTIL_EPOCH_MS`.
 * `420` (a plan cap on one action) and `426` (VIP only) pause nothing: they refuse that action alone (API Limits).
 */
class WeTrakrQuota(private val nowEpochMs: () -> Long = System::currentTimeMillis) {
    private val appState = MutableStateFlow(WeTrakrQuotaState())
    private val userStates = MutableStateFlow<Map<Int, WeTrakrQuotaState>>(emptyMap())

    val app: StateFlow<WeTrakrQuotaState> = appState.asStateFlow()
    val users: StateFlow<Map<Int, WeTrakrQuotaState>> = userStates.asStateFlow()

    fun user(profileId: Int): WeTrakrQuotaState = userStates.value[profileId] ?: WeTrakrQuotaState()

    /** True while nothing may be sent for [profileId] (its own pause, or the app key's). */
    fun isPaused(profileId: Int): Boolean {
        val now = nowEpochMs()
        return appState.value.isPaused(now) || user(profileId).isPaused(now)
    }

    /**
     * Throws [WeTrakrPausedException] while the app key, or [profileId]'s account (null = a call with no user token),
     * is paused. A pause past its reset is dropped with its "0 left", in one atomic edit so a newer pause is kept.
     */
    fun checkAvailable(profileId: Int?) {
        val now = nowEpochMs()
        appState.value.let { if (it.isPaused(now)) throw WeTrakrPausedException(it.pause!!, it.pausedUntilEpochMs!!) }
        appState.update { it.unpausedAfter(now) }
        if (profileId == null) return
        user(profileId).let { if (it.isPaused(now)) throw WeTrakrPausedException(it.pause!!, it.pausedUntilEpochMs!!) }
        if (user(profileId).pausedUntilEpochMs != null) editUser(profileId) { it.unpausedAfter(now) }
    }

    /** The allowance headers of any answer. `X-Quota-*` on a call without a token is the app key's anonymous count: skipped. */
    fun record(profileId: Int?, headers: Map<String, String>) {
        allowance(headers, "x-app-quota")?.let { (limit, remaining) ->
            appState.update { it.copy(limit = limit, remaining = remaining) }
        }
        if (profileId == null) return
        allowance(headers, "x-quota")?.let { (limit, remaining) ->
            editUser(profileId) { it.copy(limit = limit, remaining = remaining) }
        }
    }

    /** Called with every refused call: records its headers, then pauses for a `423` or a daily `429`. */
    fun recordFailure(profileId: Int?, failure: WeTrakrApiException) {
        record(profileId, failure.headers)
        val now = nowEpochMs()
        val reset = dailyResetEpochMs(now, failure.headers)
        when {
            failure.isKeySuspended ->
                appState.update { it.copy(pause = WeTrakrPause.KEY_SUSPENDED, pausedUntilEpochMs = KEY_SUSPENDED_UNTIL_EPOCH_MS) }
            !failure.isDailyLimit -> Unit
            failure.error == WETRAKR_ERROR_APP_QUOTA ->
                appState.update { it.copy(remaining = 0, pause = WeTrakrPause.APP_QUOTA, pausedUntilEpochMs = reset) }
            // A user's daily refusal on a call without a token (the device-code check) has no profile to pause.
            profileId != null -> editUser(profileId) {
                val remaining = if (failure.error == WETRAKR_ERROR_USER_QUOTA) 0 else it.remaining
                it.copy(remaining = remaining, pause = WeTrakrPause.USER_QUOTA, pausedUntilEpochMs = reset)
            }
        }
    }

    fun clear(profileId: Int) {
        userStates.update { it - profileId }
    }

    /** A new or removed app key: the old key's count, pause and key-off are not the new one's. */
    fun clearApp() {
        appState.value = WeTrakrQuotaState()
    }

    private fun editUser(profileId: Int, transform: (WeTrakrQuotaState) -> WeTrakrQuotaState) {
        userStates.update { all -> all + (profileId to transform(all[profileId] ?: WeTrakrQuotaState())) }
    }
}

private fun WeTrakrQuotaState.unpausedAfter(now: Long): WeTrakrQuotaState =
    if (pausedUntilEpochMs != null && !isPaused(now)) copy(remaining = null, pause = null, pausedUntilEpochMs = null) else this

/** `<prefix>-limit` and `<prefix>-remaining` (lower-case keys), both present and the limit positive; remaining floored at 0. */
private fun allowance(headers: Map<String, String>, prefix: String): Pair<Int, Int>? {
    val limit = headers.intHeader("$prefix-limit")?.takeIf { it > 0 } ?: return null
    val remaining = headers.intHeader("$prefix-remaining") ?: return null
    return limit to remaining.coerceAtLeast(0)
}

/**
 * The daily reset: `X-Quota-Reset` seconds from now when it is plausible (it counts down to midnight UTC, and does not
 * depend on this TV's clock being right), else the next midnight UTC.
 */
private fun dailyResetEpochMs(now: Long, headers: Map<String, String>): Long =
    headers["x-quota-reset"]?.trim()?.toLongOrNull()?.takeIf { it in 1..MAX_RESET_SECONDS }?.let { now + it * 1_000L }
        ?: nextUtcMidnightEpochMs(now)

private const val MAX_RESET_SECONDS = 25L * 60 * 60

/**
 * How long a `423` key-off stops calls: until a new key is pasted, with every profile still signed in (Spec 166 D7,
 * Arshad 2026-11-30; rejected: lifting at the next midnight UTC).
 */
private const val KEY_SUSPENDED_UNTIL_EPOCH_MS = Long.MAX_VALUE

/** `java.util` keeps it working on minSdk 24, which has no `java.time`. */
internal fun nextUtcMidnightEpochMs(nowEpochMs: Long): Long {
    val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
    calendar.timeInMillis = nowEpochMs
    calendar.set(Calendar.HOUR_OF_DAY, 0)
    calendar.set(Calendar.MINUTE, 0)
    calendar.set(Calendar.SECOND, 0)
    calendar.set(Calendar.MILLISECOND, 0)
    calendar.add(Calendar.DAY_OF_MONTH, 1)
    return calendar.timeInMillis
}
