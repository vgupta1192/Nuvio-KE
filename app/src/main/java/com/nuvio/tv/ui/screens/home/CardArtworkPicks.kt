package com.nuvio.tv.ui.screens.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import com.nuvio.tv.core.artwork.ArtworkPickFailureMemory
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.artwork.MadePosterDrawing
import com.nuvio.tv.core.artwork.artworkPickFailures
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.address
import com.nuvio.tv.domain.artwork.artworkTitleKeys
import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.isPlaceholder
import com.nuvio.tv.ui.artwork.BackdropArt
import com.nuvio.tv.ui.artwork.pickedBackdrop
import com.nuvio.tv.ui.components.brokenImageUrls

// Spec 211: how a card and a hero draw a title's picked pictures. Decided when drawing, never written into the item.

/** The keys the title's picks are found under; none for folders and placeholder cards. */
internal fun ModernCarouselItem.artworkKeys(): Set<String> = when (val payload = payload) {
    is ModernPayload.ContinueWatching -> artworkTitleKeys(payload.item.contentType(), payload.item.contentId())
    is ModernPayload.Catalog ->
        if (isPlaceholderCard()) emptySet()
        else artworkTitleKeys(payload.itemType, payload.itemId, metaPreview?.imdbId, metaPreview?.tmdbId)
    is ModernPayload.CollectionFolder -> emptySet()
}

/**
 * The picks this card draws, first choice first: a landscape card its landscape pick, then its backdrop pick (D10);
 * a poster card its poster pick. None for a square card (D8).
 */
private fun ModernCarouselItem.pickTypes(landscapeRow: Boolean, continueWatchingPoster: Boolean): List<ArtworkType> {
    val landscape = if (payload is ModernPayload.ContinueWatching) !continueWatchingPoster
    else landscapeRow || cardShape() == PosterShape.LANDSCAPE
    return when {
        landscape -> listOf(ArtworkType.LANDSCAPE, ArtworkType.BACKDROP)
        payload is ModernPayload.ContinueWatching || cardShape() == PosterShape.POSTER -> listOf(ArtworkType.POSTER)
        else -> emptyList()
    }
}

/** The title's own addon image for [ArtworkPick.Own], as this card holds it; Continue Watching has no landscape one. */
private fun ModernCarouselItem.ownArtwork(type: ArtworkType): String? {
    val entry = (payload as? ModernPayload.ContinueWatching)?.item
    val url = when (type) {
        ArtworkType.POSTER -> when (entry) {
            is ContinueWatchingItem.InProgress -> entry.progress.poster?.trim()
            is ContinueWatchingItem.NextUp -> entry.info.poster?.trim()
            null -> metaPreview?.poster
        }
        ArtworkType.LANDSCAPE -> metaPreview?.landscapePoster
        ArtworkType.BACKDROP, ArtworkType.LOGO -> null
    }
    return url?.takeUnless { it.isBlank() || it.isPlaceholder() || it in brokenImageUrls }
}

/**
 * [automatic] with the title's picks before it (P3: pick, rating poster, addon art), each falling through to the next
 * (P4). [automatic] null = the title has no picture of its own; its pick still shows. While it is not known whether the
 * profile may see its picks, the card waits ([MarqueeImageSpec.pending]).
 */
internal fun ModernCarouselItem.withArtworkPicks(
    automatic: MarqueeImageSpec?,
    size: ModernCatalogCardMetrics,
    landscapeRow: Boolean,
    continueWatchingPoster: Boolean,
    picks: ArtworkPicks,
    failures: ArtworkPickFailureMemory
): MarqueeImageSpec? {
    if (picks.state != ArtworkPickState.Waiting && picks.state !is ArtworkPickState.On) return automatic
    val types = pickTypes(landscapeRow, continueWatchingPoster)
    val keys = if (types.isEmpty()) emptySet() else artworkKeys()
    if (keys.isEmpty()) return automatic
    if (picks.state == ArtworkPickState.Waiting) return automatic?.copy(pending = true)
    return automatic.behindPicks(
        types, keys, title, size.width, size.height, payload is ModernPayload.ContinueWatching, picks, failures, ::ownArtwork
    )
}

/**
 * This picture, null = none, with the title's picks of [types] before it, first choice first, and before each pick the
 * poster made of that type (Spec 212 T2). [name] is the title's, for a poster that writes it.
 */
private fun MarqueeImageSpec?.behindPicks(
    types: List<ArtworkType>,
    keys: Set<String>,
    name: String?,
    width: Dp,
    height: Dp,
    continueWatching: Boolean,
    picks: ArtworkPicks,
    failures: ArtworkPickFailureMemory,
    own: (ArtworkType) -> String?
): MarqueeImageSpec? {
    fun MarqueeImageSpec?.behind(url: String?, titled: Boolean): MarqueeImageSpec? {
        if (url == null || url in failures) return this
        return MarqueeImageSpec(
            url = url,
            width = width,
            height = height,
            blur = false,
            continueWatching = continueWatching,
            // The same picture twice is no fallback.
            fallback = if (this?.url == url) this.fallback else this,
            isPick = true,
            titled = titled
        )
    }
    return types.asReversed().fold(this) { next, type ->
        val picked = picks.pickFor(keys, type)?.let { pick ->
            next.behind(
                url = if (pick == ArtworkPick.Own) own(type) else pick.address(type, ArtworkSize.PREVIEW),
                titled = type == ArtworkType.LANDSCAPE || (pick as? ArtworkPick.Tmdb)?.language != null
            )
        } ?: next
        // A recipe on the addon's own poster is made for that one address, on a landscape card too.
        picks.madeFor(keys, type)
            ?.let { MadePosterDrawing.of(it, name, own(ArtworkType.POSTER)) }
            ?.let { picked.behind(it.address(), it.titled) }
            ?: picked
    }
}

private val LANDSCAPE_CARD_PICKS = listOf(ArtworkType.LANDSCAPE, ArtworkType.BACKDROP)

/**
 * The picked or made picture of a landscape card of the title [name] outside Home's rows (the calendar, More like this),
 * [automaticUrl] following it; null = none, so the card draws [automaticUrl] as it always did. These cards hold no addon
 * landscape image or poster: a tracker's or TMDB's item has its plain backdrop in that field, so [ArtworkPick.Own], and a
 * poster made on the addon's own, leave the turn to the next (P1).
 */
internal fun landscapePickSpec(
    automaticUrl: String?,
    titleKeys: Set<String>,
    name: String,
    width: Dp,
    height: Dp,
    picks: ArtworkPicks,
    failures: ArtworkPickFailureMemory = artworkPickFailures
): MarqueeImageSpec? {
    if (titleKeys.isEmpty()) return null
    val automatic = automaticUrl?.let { MarqueeImageSpec(it, width, height, blur = false, continueWatching = false) }
    return automatic
        .behindPicks(LANDSCAPE_CARD_PICKS, titleKeys, name, width, height, continueWatching = false, picks, failures, own = { null })
        ?.takeIf { it.isPick }
}

/**
 * Whether a titled picture of [spec]'s chain is what the card really shows, so it drops its own title text (D11). Only the finished
 * load says so, through the value's setter (the loader swaps a fallback in silently); a decoded copy under [model]'s
 * key is one already, so a card scrolled back never flashes text.
 */
@Composable
internal fun rememberTitledPickShown(spec: MarqueeImageSpec?, model: ImageRequest?): MutableState<Boolean> {
    val context = LocalContext.current
    return remember(model) {
        mutableStateOf(
            spec?.titled == true &&
                model?.memoryCacheKey?.let { context.imageLoader.memoryCache?.get(MemoryCache.Key(it)) } != null
        )
    }
}

/**
 * The big background of [item]: [url], the original address, with the title's ids; null when there is neither a picture
 * nor a pick, so the caller keeps the one it shows. [url] may be another title's (a row's first backdrop).
 */
internal fun backdropArtOf(item: ModernCarouselItem?, url: String?, picks: ArtworkPicks): BackdropArt? {
    val art = BackdropArt(url, item?.artworkKeys().orEmpty())
    return art.takeIf { url != null || picks.pickedBackdrop(it) != null }
}
