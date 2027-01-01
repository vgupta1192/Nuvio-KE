package com.nuvio.tv.core.profile

import com.nuvio.tv.core.contentfilter.ActiveContentFilter
import com.nuvio.tv.core.contentfilter.ActiveFilter
import com.nuvio.tv.data.local.ProfileDataStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Spec 158: whether a launch that skips Detail (launcher Watch Next, external-player auto-play
 * next) must go through Detail instead, so Detail's own block decides the title (64/D13, 117/P8).
 * The rule is "the active profile limits what it sees", not a per-title verdict: Detail keeps the
 * only title rule. Both reads fail closed in their stores (64/D1, 117/P1), so a read failure gates.
 */
@Singleton
class LaunchProfileGate @Inject constructor(
    private val ratingCap: ActiveRatingCap,
    private val contentFilter: ActiveContentFilter,
    private val profileDataStore: ProfileDataStore
) {
    /** True when the active profile has a rating cap or a content filter it applies (not a preview). */
    suspend fun mustOpenDetail(): Boolean =
        ratingCap.current() != null || filtersLaunches(contentFilter.current())

    /**
     * External-player auto-play next of an episode [startedProfileId] started (D1, E3): Detail only when the
     * active profile is limited and is not that profile, e.g. a replay after the picker switched. An unknown
     * id on either side fails closed.
     */
    suspend fun autoNextMustOpenDetail(startedProfileId: Int?): Boolean =
        mustOpenDetail() && (startedProfileId == null || profileDataStore.activeProfileIdOrNull() != startedProfileId)
}

/** A preview hit opens normally (122/V2), so only the profile's own filter gates a launch. */
internal fun filtersLaunches(active: ActiveFilter?): Boolean =
    active != null && !active.preview && active.filter != null
