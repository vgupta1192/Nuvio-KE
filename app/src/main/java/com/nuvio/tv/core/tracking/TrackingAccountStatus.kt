package com.nuvio.tv.core.tracking

import androidx.annotation.StringRes

/**
 * What a tracker reports about the account's allowance (Simkl's daily quota, Spec 106 E2/E5), drawn by the Trackers
 * panel for any tracker (Spec 105 A2: MDBList's limits and plan). Null fields are not shown. A tracker that counts
 * twice adds [second] (WeTrakr's app key, Spec 166 D6/A2); [keyOff] says the service turned off this TV's app key
 * (WeTrakr's `423`, D7/A4): every call stops until it is replaced, and the panel shows no allowance.
 */
data class TrackingAccountStatus(
    val limit: Int? = null,
    val remaining: Int? = null,
    val resetsAtEpochMs: Long? = null,
    /** Set while the service refuses calls until then (E4/E5): sync is paused. */
    val pausedUntilEpochMs: Long? = null,
    /** The service's page where the owner sees each app's use ("simkl.com/settings/connected-apps"). */
    val usagePage: String? = null,
    /** The account's plan as the service names it (MDBList's "free"); drawn as A2's Plan line. */
    val plan: String? = null,
    val second: TrackingSecondAllowance? = null,
    val keyOff: Boolean = false
) {
    /** The pause's end while it lasts at [nowEpochMs], else null. */
    fun pausedUntil(nowEpochMs: Long): Long? = pausedUntilEpochMs?.takeIf { nowEpochMs < it }

    fun isPaused(nowEpochMs: Long): Boolean = pausedUntil(nowEpochMs) != null
}

/**
 * A second daily allowance drawn under the first (Spec 166 A2: "Your app key  1,412 of 2,000"). [spent] = the pause is
 * this one's (A3: it reads 0 in amber, the first keeps its count). [sharedNote] says who shares each allowance.
 */
data class TrackingSecondAllowance(
    @StringRes val label: Int,
    @StringRes val sharedNote: Int,
    val limit: Int? = null,
    val remaining: Int? = null,
    val spent: Boolean = false
)
