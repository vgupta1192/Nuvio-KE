package com.nuvio.tv.ui.artwork

import com.nuvio.tv.core.artwork.ArtworkPickIndex
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadeArtwork
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PickedArtwork
import com.nuvio.tv.domain.artwork.PickedTitle
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterShade
import com.nuvio.tv.domain.artwork.PosterTitle

/** What profile [profileId] sees with [picks], and with posters made of [made] in use, for the title [key] (Spec 224's tests). */
fun picksOf(
    key: String,
    picks: Map<ArtworkType, ArtworkPick>,
    made: Map<ArtworkType, PosterImage> = emptyMap(),
    profileId: Int = 1
): ArtworkPicks {
    val title = PickedTitle(
        keys = setOf(key),
        picks = picks.mapValues { PickedArtwork(it.value, savedOrder = 1) },
        made = made.mapValues {
            val poster = MadePoster.of(it.value, 100, 500, 500, PosterTitle.Text, 50, 500, 850, PosterShade.MEDIUM)!!
            MadeArtwork(poster, inUse = true, savedOrder = 2)
        }
    )
    return ArtworkPicks(profileId, ArtworkPickState.On(ArtworkPickIndex(listOf(title))), allowed = true)
}

/** TMDB's picture `/<name>.jpg`; [name] has 8 to 64 letters. */
fun tmdbPick(name: String): ArtworkPick = ArtworkPick.tmdb("/$name.jpg", null)!!
