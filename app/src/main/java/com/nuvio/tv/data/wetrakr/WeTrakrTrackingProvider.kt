package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.R
import com.nuvio.tv.core.tracking.TrackingAccountStatus
import com.nuvio.tv.core.tracking.TrackingAccountStore
import com.nuvio.tv.core.tracking.TrackingCapability
import com.nuvio.tv.core.tracking.TrackingDeviceAuth
import com.nuvio.tv.core.tracking.TrackingProvider
import com.nuvio.tv.core.tracking.TrackingProviderDescriptor
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingProviderSetup
import com.nuvio.tv.core.tracking.TrackingScrobbler
import com.nuvio.tv.core.tracking.TrackingSecondAllowance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn

/**
 * WeTrakr in the tracker registry (Spec 166), bound in every build (D2). Capabilities grow with the slices that build
 * them: W1 reads progress and watched state, writes marks and scrobbles; W2 adds the Library. [isAuthenticated] follows
 * the active profile's stored account and this TV's app key, so it flips with a profile switch and is false while no key
 * is set up or WeTrakr revoked the grant. [accountStatus] is the active profile's allowance and the app key's (D6, A2-A4).
 */
class WeTrakrTrackingProvider(
    accounts: TrackingAccountStore,
    override val deviceAuth: TrackingDeviceAuth,
    override val setup: TrackingProviderSetup,
    override val scrobbler: TrackingScrobbler,
    quota: WeTrakrQuota,
    activeProfileId: StateFlow<Int>,
    scope: CoroutineScope,
    nowEpochMs: () -> Long = System::currentTimeMillis
) : TrackingProvider {
    override val descriptor = TrackingProviderDescriptor(
        id = TrackingProviderId.WETRAKR,
        displayName = "WeTrakr",
        capabilities = setOf(
            TrackingCapability.PROGRESS_READ,
            TrackingCapability.PROGRESS_WRITE,
            TrackingCapability.WATCHED_READ,
            TrackingCapability.WATCHED_WRITE,
            TrackingCapability.SCROBBLE
        ),
        logoRes = R.drawable.ic_tracker_wetrakr
    )

    override val isAuthenticated: StateFlow<Boolean> =
        combine(accounts.account(TrackingProviderId.WETRAKR), setup.savedHint, ::weTrakrConnected)
            .stateIn(scope, SharingStarted.Eagerly, false)

    override val accountStatus: Flow<TrackingAccountStatus?> =
        combine(quota.users, quota.app, activeProfileId) { users, app, profileId ->
            weTrakrAccountStatus(users[profileId] ?: WeTrakrQuotaState(), app, nowEpochMs())
        }.distinctUntilChanged()
}

/**
 * A2-A4's box from WeTrakr's own counts: the account's allowance ([user], `X-Quota-*`) first, the app key's ([app],
 * `X-App-Quota-*`) as the second; null before any counted reply. A live pause gives the pause (the app key's wins: it
 * stops every profile; both live = both read 0); while paused the reset is the pause's end, else the next midnight UTC. A key-off (`423`,
 * D7) is [TrackingAccountStatus.keyOff] with no counts (A4 shows none). As Simkl's, a pause stays in the status after it
 * ends until the next reply clears it (the panel reads [TrackingAccountStatus.isPaused]).
 */
internal fun weTrakrAccountStatus(user: WeTrakrQuotaState, app: WeTrakrQuotaState, nowEpochMs: Long): TrackingAccountStatus? {
    if (app.pause == WeTrakrPause.KEY_SUSPENDED) {
        return TrackingAccountStatus(pausedUntilEpochMs = app.pausedUntilEpochMs, keyOff = true)
    }
    val known = listOf(user.limit, user.remaining, user.pausedUntilEpochMs, app.limit, app.remaining, app.pausedUntilEpochMs)
    if (known.all { it == null }) return null
    // A pause past its end stays in the quota until the next call clears it: only a live one counts here.
    val appPaused = app.isPaused(nowEpochMs)
    val userPaused = user.isPaused(nowEpochMs)
    val pausedUntil = when {
        appPaused -> app.pausedUntilEpochMs
        userPaused -> user.pausedUntilEpochMs
        else -> null
    }
    return TrackingAccountStatus(
        limit = user.limit,
        // Both spent: the box marks only the second, so the first says its own 0 here.
        remaining = if (appPaused && userPaused) 0 else user.remaining,
        resetsAtEpochMs = pausedUntil ?: nextUtcMidnightEpochMs(nowEpochMs),
        pausedUntilEpochMs = pausedUntil,
        second = TrackingSecondAllowance(
            label = R.string.wetrakr_quota_app_key,
            sharedNote = R.string.wetrakr_quota_shared,
            limit = app.limit,
            remaining = app.remaining,
            spent = appPaused
        )
    )
}
