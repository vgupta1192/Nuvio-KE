package com.nuvio.tv.ui.artwork

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import coil3.request.ImageRequest
import com.nuvio.tv.core.artwork.ArtworkPickFailureMemory
import com.nuvio.tv.core.artwork.ArtworkPickFallback
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.artwork.artworkPickFailures
import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.address
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transformLatest

/** Outside [ProvideArtworkPicks] nothing has a pick. */
internal val NoArtworkPicks = ArtworkPicks(profileId = null, state = ArtworkPickState.NoPicks, allowed = false)

/** The picks of the profile whose screens these are (Spec 211 P2): the only place anything drawn reads them from. */
val LocalArtworkPicks = compositionLocalOf { NoArtworkPicks }

/**
 * Hands [content] the picks of [storedProfileId], the profile the app runs as, and only while [pickedProfileId] (the one
 * just opened) is the same or null (D21); otherwise no profile is certain and nothing is shown or saved.
 *
 * Collected under a key of that id, so another id starts unread in the same frame: `collectAsState` would keep the old
 * profile's picks until the new flow answers. The key never holds [content]: an id can change under screens that stay.
 */
@Composable
fun ProvideArtworkPicks(
    storedProfileId: Int?,
    pickedProfileId: Int?,
    picksFor: (Int) -> Flow<ArtworkPicks>,
    content: @Composable () -> Unit
) {
    val profileId = storedProfileId.takeIf { pickedProfileId == null || pickedProfileId == it }
    val picks = key(profileId) {
        if (profileId == null) {
            ArtworkPicks.NotRead
        } else {
            remember { picksFor(profileId).holdingAtMost(MAX_HOLD_MS) }
                .collectAsState(ArtworkPicks(profileId, ArtworkPickState.NotRead, allowed = false)).value
        }
    }
    CompositionLocalProvider(LocalArtworkPicks provides picks, content = content)
}

/** A card waits on [ArtworkPickState.Waiting] only: after [ms] it reads as unread (Automatic), and a late answer still wins. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<ArtworkPicks>.holdingAtMost(ms: Long): Flow<ArtworkPicks> = transformLatest { picks ->
    emit(picks)
    if (picks.state == ArtworkPickState.Waiting) {
        delay(ms)
        emit(picks.copy(state = ArtworkPickState.NotRead))
    }
}

private const val MAX_HOLD_MS = 500L

/**
 * A title's big background as screens remember it: the original address and the title's ids (`artworkTitleKeys`), never
 * a picked address, so one left from another profile draws this profile's pick or the original (P2).
 */
@Immutable
data class BackdropArt(val url: String?, val titleKeys: Set<String> = emptySet())

/** The picked backdrop to draw over [art]'s own; null = Automatic, or a pick known not to load. */
internal fun ArtworkPicks.pickedBackdrop(
    art: BackdropArt?,
    failures: ArtworkPickFailureMemory = artworkPickFailures
): String? = art?.let { pickedAddress(it.titleKeys, ArtworkType.BACKDROP, failures) }

/** As [pickedBackdrop], for any [type]. Null too for the title's own image, which only its place holds. */
internal fun ArtworkPicks.pickedAddress(
    titleKeys: Set<String>,
    type: ArtworkType,
    failures: ArtworkPickFailureMemory = artworkPickFailures
): String? = pickFor(titleKeys, type)?.address(type, ArtworkSize.PREVIEW)?.takeUnless { it in failures }

/** Loads [pickedUrl] with [url] as what follows when it fails; [url] alone when there is no pick. */
internal fun ImageRequest.Builder.pictureOr(url: String?, pickedUrl: String?): ImageRequest.Builder {
    if (pickedUrl == null) return data(url)
    extras[ArtworkPickFallback.KEY] = ArtworkPickFallback(next = url?.let { ArtworkPickFallback.Next(it) })
    return data(pickedUrl)
}
