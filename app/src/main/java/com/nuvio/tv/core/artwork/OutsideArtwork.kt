package com.nuvio.tv.core.artwork

import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.address
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * The picked picture other apps are given for the title known by [titleKeys] (the launcher, remotes; Spec 224): the
 * first of [types] with a pick that has an address of its own and is not known to be dead; null = Automatic. One that only
 * failed just now is given: the other app loads it itself, later. Never a made poster (D3, D4): only our
 * image loader can draw one, its address holds the addon's, and it can be a viewer's own photo.
 */
internal fun ArtworkPicks.addressForOtherApps(
    titleKeys: Set<String>,
    types: List<ArtworkType>,
    failures: ArtworkPickFailureMemory = artworkPickFailures
): String? = types.firstNotNullOfOrNull { type ->
    pickFor(titleKeys, type)?.address(type, ArtworkSize.PREVIEW)?.takeUnless(failures::isDead)
}

/**
 * The poster the media session is given while a title plays: [profileId]'s pick, as it changes; null = the title's own.
 * [profileId] is the profile the playback began under, never "the active one"; null = not known, so nobody's picks.
 */
internal fun sessionPosterOf(
    profileId: Int?,
    titleKeys: Set<String>,
    picksFor: (profileId: Int) -> Flow<ArtworkPicks>,
    failures: ArtworkPickFailureMemory = artworkPickFailures
): Flow<String?> =
    if (profileId == null) flowOf(null)
    else picksFor(profileId).map { it.addressForOtherApps(titleKeys, listOf(ArtworkType.POSTER), failures) }.distinctUntilChanged()
