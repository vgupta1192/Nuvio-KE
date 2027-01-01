package com.nuvio.tv.ui.screens.detail.artwork

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.artwork.ArtworkRequest
import com.nuvio.tv.core.artwork.MadePosterDrawing
import com.nuvio.tv.core.artwork.artworkPickFailures
import com.nuvio.tv.core.posters.RatingPosterState
import com.nuvio.tv.core.posters.RatingPosters
import com.nuvio.tv.core.posters.ratingPosterFailures
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.artworkKindOf
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.ui.artwork.LocalArtworkPicks
import com.nuvio.tv.ui.artwork.pickedAddress
import com.nuvio.tv.ui.screens.home.MarqueeImageSpec
import com.nuvio.tv.ui.screens.home.withRatingPoster
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull

/** What Details needs of the title's artwork (Spec 211 S4): the pictures to draw, and the panel. */
internal class DetailArtwork(
    private val content: ArtworkPanelContent,
    private val picks: ArtworkPicks,
    private val viewModel: ArtworkPanelViewModel?,
    private val maker: PosterMakerViewModel?,
    val isOpen: Boolean,
    val preview: ArtworkTile?,
    /** Null = this profile may not pick, so there is no button. */
    val open: (() -> Unit)?
) {
    /** The picture to draw over the title's own: the one tried out, else the pick; null = Automatic. */
    fun address(type: ArtworkType): String? =
        if (preview?.type == type) preview.address else picks.pickedAddress(content.title.keys, type)

    /** Reads the panel's state itself, so a move in the grid does not recompose the page. */
    @Composable
    fun Panel(accent: () -> Color) {
        if (viewModel == null || maker == null) return
        val open = viewModel.state.collectAsStateWithLifecycle().value ?: return
        ArtworkScreens(
            viewModel, maker, open, preview, content, picks,
            backdrop = address(ArtworkType.BACKDROP) ?: content.title.request.automatic[ArtworkType.BACKDROP],
            accent = accent
        )
    }
}

/**
 * The artwork panel, or in its place the poster maker (Spec 212 C15, C16). Never both: each keeps the focus inside.
 * [backdrop] is the one the page draws.
 */
@Composable
internal fun ArtworkScreens(
    viewModel: ArtworkPanelViewModel,
    maker: PosterMakerViewModel,
    open: ArtworkPanelState,
    preview: ArtworkTile?,
    content: ArtworkPanelContent,
    picks: ArtworkPicks,
    backdrop: String?,
    accent: () -> Color
) {
    val making = maker.state.collectAsStateWithLifecycle().value
    val latestPicks by rememberUpdatedState(picks)
    val latestKeys by rememberUpdatedState(open.keys)
    val made = picks.madeToEdit(open.keys, open.type)
    LaunchedEffect(making?.end) {
        val end = making?.end ?: return@LaunchedEffect
        val type = making.target.type
        // The tile must be there to take the focus: the maker stays until the picks show what was written.
        withTimeoutOrNull(PICKS_WAIT_MS) {
            snapshotFlow { latestPicks to latestKeys }.first { (picks, keys) ->
                when (end) {
                    PosterMakerEnd.Left -> true
                    is PosterMakerEnd.Saved -> picks.madeFor(keys, type)?.poster == end.poster
                    PosterMakerEnd.Deleted -> picks.madeToEdit(keys, type) == null
                }
            }
        }
        viewModel.returnFromMaker(
            when (end) {
                PosterMakerEnd.Left -> ArtworkReturn.MAKER_BUTTON
                is PosterMakerEnd.Saved -> ArtworkReturn.YOURS
                PosterMakerEnd.Deleted -> ArtworkReturn.CURRENT
            }
        )
        maker.close()
    }

    FocusPark(making == null)
    if (making != null) {
        PosterMaker(
            maker = maker,
            state = making,
            title = PosterMakerTitle(
                keys = open.keys,
                hasUnseen = made != null && made.poster != making.target.saved,
                deleteShowsAutomatic = made?.inUse == true && picks.pickFor(open.keys, open.type) == null
            ),
            addonName = content.addonName,
            backdrop = backdrop,
            accent = accent
        )
        return
    }
    val failures by artworkPickFailures.version.collectAsState()
    val ownPoster = content.title.request.own[ArtworkType.POSTER]
    val tile = remember(made, content.name, ownPoster) {
        made?.let { MadeTile(it, MadePosterDrawing.of(it, content.name, ownPoster)?.address()) }
    }
    val state = remember(open, failures, tile) { open.withFailedLargeOnes(artworkPickFailures).withMade(tile?.made, tile?.address) }
    val profileName by viewModel.profileName.collectAsState()
    ArtworkPanel(
        viewModel, state, preview, content, picks, tile, profileName, accent,
        onMake = {
            if (picks.isFullFor(open.keys)) {
                viewModel.sayFull()
            } else {
                maker.open(
                    PosterMakerTarget(
                        type = open.type,
                        name = content.name,
                        profileId = open.profileId,
                        request = content.title.request,
                        page = pagePictures(content, picks),
                        ownPoster = ownPoster,
                        saved = made?.poster
                    )
                )
            }
        },
        onClose = viewModel::close
    )
}

/** How long the maker waits for its save to show; the focus then goes to Automatic. */
private const val PICKS_WAIT_MS = 1_000L

/**
 * Holds the focus while one screen gives way to another, each time [swap] changes, so no key reaches the page behind.
 * Asked for in the composition that removed the old screen: before that, the old one keeps it. It takes every key but
 * Back, and cannot be reached with the arrows.
 */
@Composable
internal fun FocusPark(swap: Any) {
    val focus = remember { FocusRequester() }
    val park = remember { Park() }
    DisposableEffect(swap) {
        if (park.isReady) {
            park.isOpen = true
            focus.requestFocus()
        }
        park.isReady = true
        onDispose {}
    }
    Box(
        Modifier
            .size(1.dp)
            .focusRequester(focus)
            .focusProperties { canFocus = park.isOpen }
            .onFocusChanged { if (!it.isFocused) park.isOpen = false }
            .onPreviewKeyEvent { it.key != Key.Back }
            .focusable()
    )
}

private class Park {
    /** False until the first screen is up. */
    var isReady = false
    var isOpen = false
}

/**
 * [onPanel] is told when the panel opens and closes. The panel belongs to one profile: another id under the open page,
 * a rating limit set, or leaving the page closes it, and what was only tried out goes (P2, P7).
 */
@Composable
internal fun rememberDetailArtwork(content: ArtworkPanelContent, onPanel: (open: Boolean) -> Unit): DetailArtwork {
    val picks = LocalArtworkPicks.current
    val mayPick = picks.allowed && picks.profileId != null && content.title.keys.isNotEmpty()
    // Not asked for otherwise: most pages of a limited profile never need it.
    val viewModel: ArtworkPanelViewModel? = if (mayPick) hiltViewModel() else null
    val maker: PosterMakerViewModel? = if (mayPick) hiltViewModel() else null
    if (viewModel != null) {
        DisposableEffect(viewModel, maker, picks.profileId) {
            onDispose {
                maker?.close()
                viewModel.close()
            }
        }
    }
    val isOpen = remember(viewModel) { viewModel?.state?.map { it != null }?.distinctUntilChanged() ?: flowOf(false) }
        .collectAsStateWithLifecycle(false).value
    val preview = viewModel?.preview?.collectAsStateWithLifecycle()?.value
    val latestOnPanel by rememberUpdatedState(onPanel)
    LaunchedEffect(isOpen) { latestOnPanel(isOpen) }
    val latestContent by rememberUpdatedState(content)
    val latestPicks by rememberUpdatedState(picks)
    val open = remember(viewModel) { viewModel?.let { { it.open(latestContent.title, latestPicks) } } }
    return DetailArtwork(content, picks, viewModel, maker, isOpen, preview, open)
}

/** [backdropUrl] is the page's Automatic backdrop, which Home may have handed over. */
@Composable
internal fun rememberArtworkPanelContent(meta: Meta, routeType: String, routeId: String, backdropUrl: String?): ArtworkPanelContent {
    val home = NuvioTheme.marquee.home
    val language = LocalConfiguration.current.locales[0].toLanguageTag()
    val ratingPosters by RatingPosters.state.collectAsState()
    return remember(meta, routeType, routeId, backdropUrl, language, ratingPosters, home) {
        artworkPanelContent(meta, routeType, routeId, backdropUrl, language, ratingPosters, home.portraitCardWidth, home.portraitCardHeight)
    }
}

internal fun artworkPanelContent(
    meta: Meta,
    routeType: String,
    routeId: String,
    backdropUrl: String?,
    language: String,
    ratingPosters: RatingPosterState,
    posterWidth: Dp,
    posterHeight: Dp
): ArtworkPanelContent {
    fun String?.orNone() = this?.trim()?.takeIf { it.isNotEmpty() }
    val poster = meta.poster.orNone()?.let {
        MarqueeImageSpec(it, posterWidth, posterHeight, blur = false, continueWatching = false)
            .withRatingPoster(ratingPosters, ratingPosterFailures, routeId, meta.imdbId, routeType)
    }
    val automatic = mapOf(
        ArtworkType.BACKDROP to backdropUrl.orNone(),
        ArtworkType.POSTER to poster?.url,
        ArtworkType.LANDSCAPE to (meta.landscapeBackdropUrl ?: meta.poster.orNone()),
        ArtworkType.LOGO to meta.logo.orNone()
    )
    // Only these two can differ from what the app draws by itself (P1).
    val own = mapOf(ArtworkType.POSTER to meta.poster.orNone(), ArtworkType.LANDSCAPE to meta.landscapePoster.orNone())
    val imdbId = listOf(meta.imdbId, routeId.substringBefore(':'), meta.id.substringBefore(':')).firstOrNull { it?.startsWith("tt") == true }
    val tmdbId = listOf(routeId, meta.id).firstNotNullOfOrNull { id ->
        id.takeIf { it.startsWith("tmdb:") }?.split(':')?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
    }
    return ArtworkPanelContent(
        title = ArtworkPanelTitle(
            type = routeType,
            ownId = routeId,
            imdbId = imdbId,
            tmdbId = tmdbId,
            request = ArtworkRequest(
                kind = artworkKindOf(routeType),
                imdbId = imdbId,
                tmdbId = tmdbId,
                automatic = automatic.withoutNulls(),
                own = own.withoutNulls(),
                appLanguage = language
            )
        ),
        name = meta.name,
        automaticPoster = poster,
        addonName = meta.sourceAddonName.orNone(),
        backdropFromAddon = backdropUrl == null || backdropUrl == meta.backdropUrl
    )
}

private fun Map<ArtworkType, String?>.withoutNulls(): Map<ArtworkType, String> =
    entries.mapNotNull { (type, address) -> address?.let { type to it } }.toMap()
