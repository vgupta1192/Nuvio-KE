package com.nuvio.tv.ui.screens.detail.artwork

import android.icu.text.ListFormatter
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.artwork.ArtworkFilters
import com.nuvio.tv.core.artwork.ArtworkImage
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.artwork.ArtworkSort
import com.nuvio.tv.core.artwork.MadePosterDrawing
import com.nuvio.tv.domain.artwork.ArtworkLanguage
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkSource
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MADE_POSTER_TYPES
import com.nuvio.tv.domain.artwork.MadeArtwork
import com.nuvio.tv.domain.artwork.address
import com.nuvio.tv.ui.artwork.pickedAddress
import com.nuvio.tv.ui.components.marquee.MarqueeCardTitle
import com.nuvio.tv.ui.components.marquee.MarqueeFilterPicker
import com.nuvio.tv.ui.components.marquee.MarqueeGlassTextButton
import com.nuvio.tv.ui.components.marquee.MarqueePickerOption
import com.nuvio.tv.ui.components.marquee.MarqueeSpinner
import com.nuvio.tv.ui.components.marquee.MarqueeTab
import com.nuvio.tv.ui.screens.home.MarqueeImageSpec
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.isoDisplayNames
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import java.util.Locale

/** What the panel says and draws of the title itself. */
@Immutable
internal class ArtworkPanelContent(
    val title: ArtworkPanelTitle,
    val name: String,
    /** The poster a Home card draws without a pick, the rating poster included. */
    val automaticPoster: MarqueeImageSpec?,
    /** The addon that sent the title, when known. */
    val addonName: String?,
    /** Whether Automatic's backdrop is that addon's (Home may have handed over another one). */
    val backdropFromAddon: Boolean
)

/** The poster this profile made for the open tab's kind of card (Spec 212). [address] null = this page lacks a part of it. */
@Immutable
internal class MadeTile(val made: MadeArtwork, val address: String?)

/**
 * Artwork panel (Spec 211 P7, sandbox `spec-211-artwork-picker` v3 direction A): a shelf over the lower part of
 * Details, drawn in its tree; the page above is the preview. Tabs, filters, then the pictures, Automatic always
 * first and the pick that was saved at opening second (D14). Focus opens on the pick and cannot leave; OK saves and
 * keeps the panel open; Back closes ([onClose]). [picks] says which tile is ticked. In the two tabs that can have a
 * made poster [onMake] opens its maker, and [made] is the tile right after Automatic.
 */
@Composable
internal fun ArtworkPanel(
    viewModel: ArtworkPanelViewModel,
    state: ArtworkPanelState,
    preview: ArtworkTile?,
    content: ArtworkPanelContent,
    picks: ArtworkPicks,
    made: MadeTile?,
    profileName: String,
    accent: () -> Color,
    onMake: () -> Unit,
    onClose: () -> Unit
) {
    val tokens = NuvioTheme.marquee.artwork
    val safe = NuvioTheme.layout.tvSafeHorizontal
    val currentKey = picks.currentTileKey(state.keys, state.type)
    val tabFocus = remember { ArtworkType.entries.associateWith { FocusRequester() } }
    val filterFocus = remember { FocusRequester() }
    val entryFocus = remember(state.type) { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val makeFocus = remember { FocusRequester() }
    // Nothing to filter: the pictures move up and a message says why (`s-none`, `s-offline`).
    val bare = !state.loading && !state.hasImages
    val offline = bare && state.failed.isNotEmpty()
    var onTabs by remember { mutableStateOf(false) }
    var onMakeButton by remember { mutableStateOf(false) }
    // Before the picks are read a made poster could be replaced unseen. Under the focus the button stays.
    val canMake = state.type in MADE_POSTER_TYPES && (picks.isRead || onMakeButton)

    BackHandler(onBack = onClose)
    LaunchedEffect(Unit) {
        when (state.returnTo) {
            null -> entryFocus.requestFocusAfterFrames()
            ArtworkReturn.MAKER_BUTTON -> {
                makeFocus.requestFocusAfterFrames()
                viewModel.onReturned()
            }
            // The grid's.
            ArtworkReturn.YOURS, ArtworkReturn.CURRENT -> Unit
        }
    }
    // The filters go with the pictures, and a focus on one of them with it: it would land on the page behind.
    LaunchedEffect(bare, offline) {
        if (!bare || onTabs || onMakeButton || state.returnTo != null) return@LaunchedEffect
        if (offline) retryFocus.requestFocusAfterFrames() else if (viewModel.state.value?.focused == null) entryFocus.requestFocusAfterFrames()
    }

    Box(modifier = Modifier.fillMaxSize().focusProperties { onExit = { cancelFocusChange() } }.focusGroup()) {
        OnHomePreview(state, preview, content, picks, made, modifier = Modifier.align(Alignment.TopEnd).padding(end = safe))
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = tokens.shelfTop)
                .clip(RoundedCornerShape(topStart = tokens.shelfRadius, topEnd = tokens.shelfRadius))
                .background(tokens.shelfFill)
        ) {
            var pickerOpen by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = safe, end = safe, top = tokens.tabsTop),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(tokens.tabGap),
                    modifier = Modifier.onFocusChanged { onTabs = it.hasFocus }.focusGroup()
                ) {
                    ArtworkType.entries.forEach { type ->
                        MarqueeTab(
                            label = tabLabel(type),
                            selected = type == state.type,
                            onClick = { viewModel.showType(type) },
                            modifier = Modifier
                                .focusRequester(tabFocus.getValue(type))
                                .focusProperties { up = FocusRequester.Cancel }
                                .onFocusChanged { if (it.isFocused) viewModel.showType(type) }
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                if (!pickerOpen) HintLine(panelHint(state, currentKey), state.type, profileName)
            }
            if (!bare || canMake) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = safe, end = safe, top = tokens.filtersTop),
                    horizontalArrangement = Arrangement.spacedBy(NuvioTheme.marquee.search.filterPillGap),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!bare) {
                        ArtworkFilterPills(
                            state = state,
                            ownName = content.addonName,
                            firstFocus = filterFocus,
                            upFocus = tabFocus.getValue(state.type),
                            onFilters = viewModel::setFilters,
                            onRetry = viewModel::retry,
                            onOpenChange = { pickerOpen = it }
                        )
                    }
                    if (canMake) {
                        MarqueeGlassTextButton(
                            label = stringResource(if (made == null) R.string.poster_maker_open else R.string.poster_maker_open_edit),
                            icon = if (made == null) Icons.Filled.Add else Icons.Filled.Edit,
                            onClick = { if (picks.isRead) onMake() },
                            height = NuvioTheme.marquee.search.filterPillHeight,
                            horizontalPadding = MAKE_PADDING,
                            modifier = Modifier
                                .focusRequester(makeFocus)
                                .focusProperties { up = tabFocus.getValue(state.type) }
                                .onFocusChanged {
                                    if (onMakeButton && !it.isFocused) viewModel.dropFull()
                                    onMakeButton = it.isFocused
                                }
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (!bare) {
                        val hasPickUnder = currentKey == ArtworkTile.YOURS && picks.pickFor(state.keys, state.type) != null
                        StatusLine(panelStatus(state, currentKey.takeUnless { hasPickUnder }, listOpen = pickerOpen), content.addonName)
                    }
                }
            }
            val posters = state.type == ArtworkType.POSTER
            val columns = if (posters) tokens.posterColumns else tokens.columns
            val tileWidth = (maxWidth - safe * 2 - tokens.tileGap * (columns - 1)) / columns
            key(state.type) {
                ArtworkGrid(
                    viewModel = viewModel,
                    state = state,
                    content = content,
                    picks = picks,
                    made = made,
                    currentKey = currentKey,
                    columns = columns,
                    tileWidth = tileWidth,
                    tileHeight = if (posters) tokens.posterTileHeight else tokens.tileHeight,
                    top = if (bare && !canMake) tokens.bareGridTop else tokens.gridTop,
                    entryFocus = entryFocus,
                    upFocus = if (!bare) filterFocus else if (canMake) makeFocus else tabFocus.getValue(state.type),
                    accent = accent
                )
            }
            if (bare) {
                val tiles = 1 + (if (made == null) 0 else 1) + state.shelf.tiles.size
                PanelMessage(
                    state = state,
                    hasAutomatic = state.type in content.title.request.automatic,
                    retryFocus = retryFocus,
                    upFocus = if (canMake) makeFocus else tabFocus.getValue(state.type),
                    onRetry = {
                        // The button goes with the message: the focus must have moved by then.
                        entryFocus.requestFocus()
                        viewModel.retry()
                    },
                    modifier = Modifier.padding(
                        start = safe + tileWidth * tiles + tokens.tileGap * (tiles - 1) + tokens.messageGap,
                        top = tokens.messageTop + if (canMake) tokens.gridTop - tokens.bareGridTop else 0.dp
                    )
                )
            }
        }
    }
}

// --- The pictures ---

/** The last tile that can be in the opening view at every width: Automatic, Yours, the pick saved at opening. */
private const val LAST_ENTRY = 2

/** Room over the first line for a focused tile's scale and ring; no more than the gap between lines, so none shows through. */
private val GRID_TOP_ROOM = 8.dp
/** Lets the last line come up to the first one's place. */
private val GRID_BOTTOM_ROOM = 140.dp
private const val SKELETON_LINES = 2
private val MAKE_PADDING = 16.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ArtworkGrid(
    viewModel: ArtworkPanelViewModel,
    state: ArtworkPanelState,
    content: ArtworkPanelContent,
    picks: ArtworkPicks,
    made: MadeTile?,
    currentKey: String?,
    columns: Int,
    tileWidth: Dp,
    tileHeight: Dp,
    top: Dp,
    entryFocus: FocusRequester,
    upFocus: FocusRequester,
    accent: () -> Color
) {
    val tokens = NuvioTheme.marquee.artwork
    val safe = NuvioTheme.layout.tvSafeHorizontal
    val tiles = remember(state.shelf, state.type, made == null) {
        listOfNotNull(ArtworkTile(state.type, null), if (made == null) null else ArtworkTile(state.type, null, isYours = true)) +
            state.shelf.tiles.map { ArtworkTile(state.type, it) }
    }
    // Back from the poster maker: the tile the focus goes to, and the grid opens on its line.
    val returnKey = remember {
        when (state.returnTo) {
            ArtworkReturn.YOURS -> ArtworkTile.YOURS
            // After Delete: Yours is there only while the picks do not show it yet.
            ArtworkReturn.CURRENT -> currentKey?.takeUnless { it == ArtworkTile.YOURS } ?: ArtworkTile.AUTOMATIC
            ArtworkReturn.MAKER_BUTTON, null -> null
        }
    }
    val returnIndex = remember { tiles.indexOfFirst { it.key == returnKey } }
    val automaticFocus = remember { FocusRequester() }
    val gridState = rememberLazyGridState(initialFirstVisibleItemIndex = returnIndex.coerceAtLeast(0).let { it - it % columns })
    LaunchedEffect(Unit) {
        if (returnKey == null) return@LaunchedEffect
        if (!entryFocus.requestFocusAfterFrames()) {
            gridState.scrollToItem(0)
            automaticFocus.requestFocusAfterFrames()
        }
        viewModel.onReturned()
    }
    val skeletons = if (state.loading && !state.hasImages) (columns * SKELETON_LINES - tiles.size).coerceAtLeast(0) else 0
    // The pick saved at opening comes right after Automatic and Yours (D14).
    // On the way back it is the tile to return to: whatever is asked for in the grid, its restorer enters it here.
    val entryIndex = if (returnKey != null && state.returnTo != null) returnIndex.coerceAtLeast(0)
    else tiles.indexOfFirst { it.key == currentKey }.takeIf { it in 0..LAST_ENTRY } ?: 0
    val topRoomPx = with(LocalDensity.current) { GRID_TOP_ROOM.toPx() }
    // The line in focus sits under the filters.
    val lineOnTop = remember(topRoomPx) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) = offset - topRoomPx
        }
    }
    CompositionLocalProvider(LocalBringIntoViewSpec provides lineOnTop) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            state = gridState,
            contentPadding = PaddingValues(start = safe, end = safe, top = GRID_TOP_ROOM, bottom = GRID_BOTTOM_ROOM),
            horizontalArrangement = Arrangement.spacedBy(tokens.tileGap),
            verticalArrangement = Arrangement.spacedBy(tokens.tileGap),
            modifier = Modifier
                .fillMaxSize()
                .padding(top = top - GRID_TOP_ROOM)
                .focusRestorer(entryFocus)
                .onFocusChanged { if (!it.hasFocus) viewModel.onTilesLeft() }
        ) {
            itemsIndexed(tiles, key = { _, tile -> tile.key }) { index, tile ->
                val image = tile.image
                val broken = tile.key in state.broken
                val isCurrent = tile.key == currentKey
                ArtworkTileCard(
                    width = tileWidth,
                    height = tileHeight,
                    captions = captions(tile, content),
                    isPick = isCurrent,
                    broken = broken,
                    fill = if (state.type == ArtworkType.LOGO) tokens.logoFill else tokens.tileFill,
                    accent = accent,
                    onFocused = { viewModel.onTileFocused(image, tile.isYours) },
                    onClick = {
                        when {
                            tile.isYours -> if (broken || !isCurrent) viewModel.useMade()
                            image != null && broken -> viewModel.tryAgain(image)
                            !isCurrent -> viewModel.save(image)
                        }
                    },
                    modifier = Modifier
                        .then(if (index == entryIndex) Modifier.focusRequester(entryFocus) else Modifier)
                        .then(if (index == 0) Modifier.focusRequester(automaticFocus) else Modifier)
                        .then(if (index < columns) Modifier.focusProperties { up = upFocus } else Modifier)
                ) {
                    val address = image?.address(state.type, ArtworkSize.TILE)
                    when {
                        tile.isYours -> made?.address?.let { url ->
                            // Without a next picture, so a failure is seen here.
                            SpecPicture(
                                spec = cardSpec(url, tileWidth, tileHeight).copy(isPick = true),
                                onLoaded = { viewModel.onTileLoaded(url) },
                                onBroken = { viewModel.onTileBroken(url) }
                            )
                        }
                        address == null -> AutomaticPicture(state, content, picks, tileWidth, tileHeight)
                        else -> TilePicture(
                            address = address,
                            type = state.type,
                            width = tileWidth,
                            height = tileHeight,
                            attempt = state.tries[tile.key] ?: 0,
                            onLoaded = { viewModel.onTileLoaded(tile.key) },
                            onBroken = { viewModel.onTileBroken(tile.key) }
                        )
                    }
                }
            }
            items(skeletons) { ArtworkSkeletonTile(tileHeight) }
        }
    }
}

/** What the app draws by itself. A landscape card without a landscape pick draws the backdrop pick (D10). */
@Composable
private fun BoxScope.AutomaticPicture(state: ArtworkPanelState, content: ArtworkPanelContent, picks: ArtworkPicks, width: Dp, height: Dp) {
    val type = state.type
    if (type == ArtworkType.POSTER) {
        content.automaticPoster?.let { SpecPicture(it.copy(width = width, height = height)) }
        return
    }
    val spec = if (type == ArtworkType.LANDSCAPE) automaticLandscape(state.keys, content, picks, width, height) else null
    if (spec != null) SpecPicture(spec)
    val address = content.title.request.automatic[type]
    when (type) {
        ArtworkType.LANDSCAPE -> if (!picks.hasTitledBackdrop(state.keys)) MarqueeCardTitle(content.name) else Unit
        ArtworkType.LOGO -> if (address == null) NameInTile(content.name) else TilePicture(address, type, width, height)
        else -> if (address != null) TilePicture(address, type, width, height)
    }
}

private fun ArtworkPicks.hasTitledBackdrop(keys: Set<String>): Boolean =
    (pickFor(keys, ArtworkType.BACKDROP) as? ArtworkPick.Tmdb)?.language != null

private fun automaticLandscape(
    keys: Set<String>,
    content: ArtworkPanelContent,
    picks: ArtworkPicks,
    width: Dp,
    height: Dp
): MarqueeImageSpec? {
    val own = content.title.request.automatic[ArtworkType.LANDSCAPE]?.let { cardSpec(it, width, height) }
    val backdrop = picks.pickedAddress(keys, ArtworkType.BACKDROP) ?: return own
    return cardSpec(backdrop, width, height).copy(isPick = true, fallback = own)
}

private fun cardSpec(url: String, width: Dp, height: Dp) =
    MarqueeImageSpec(url, width, height, blur = false, continueWatching = false)

/**
 * The poster or landscape card beside the title: what is tried out, else what is saved, in the order Home's cards use: the
 * made poster, the pick, Automatic. One known not to load is left out.
 */
@Composable
private fun OnHomePreview(
    state: ArtworkPanelState,
    preview: ArtworkTile?,
    content: ArtworkPanelContent,
    picks: ArtworkPicks,
    made: MadeTile?,
    modifier: Modifier
) {
    val home = NuvioTheme.marquee.home
    val landscape = state.type == ArtworkType.LANDSCAPE
    if (!landscape && state.type != ArtworkType.POSTER) return
    val width = if (landscape) home.landscapeCardWidth else home.portraitCardWidth
    val height = if (landscape) home.landscapeCardHeight else home.portraitCardHeight
    val automatic =
        if (landscape) automaticLandscape(state.keys, content, picks, width, height)
        else content.automaticPoster?.copy(width = width, height = height)
    val tried = preview?.takeIf { it.type == state.type }
    val shownKey = tried?.key ?: picks.currentTileKey(state.keys, state.type)
    val pick = if (tried == null || tried.isYours) picks.pickFor(state.keys, state.type) else tried.image?.pick
    val pickAddress = pick?.takeUnless { it.imageKey in state.broken }?.let {
        if (it == ArtworkPick.Own) content.title.request.own[state.type] else it.address(state.type, ArtworkSize.PREVIEW)
    }
    val picked = if (pickAddress == null) automatic else cardSpec(pickAddress, width, height).copy(isPick = true, fallback = automatic)
    val madeAddress = made?.address?.takeIf { shownKey == ArtworkTile.YOURS && ArtworkTile.YOURS !in state.broken }
    val spec = if (madeAddress == null) picked else cardSpec(madeAddress, width, height).copy(isPick = true, fallback = picked)
    val titled = when {
        !landscape -> true
        madeAddress != null -> MadePosterDrawing.isTitled(made.made.poster)
        else -> pickAddress != null || picks.hasTitledBackdrop(state.keys)
    }
    Box(modifier = modifier.height(NuvioTheme.marquee.artwork.homeCardCentre * 2), contentAlignment = Alignment.Center) {
        OnHomeCard(spec, width, height, title = content.name.takeUnless { titled })
    }
}

// --- The filters ---

private const val ALL = "all"
private const val NO_TEXT = "no-text"
private const val UNKNOWN = "unknown"

@Composable
private fun ArtworkFilterPills(
    state: ArtworkPanelState,
    ownName: String?,
    firstFocus: FocusRequester,
    upFocus: FocusRequester,
    onFilters: (ArtworkFilters) -> Unit,
    onRetry: (ArtworkSource) -> Unit,
    onOpenChange: (Boolean) -> Unit
) {
    val shelf = state.shelf
    val filters = shelf.filters
    val all = stringResource(R.string.live_tv_picker_all)
    val locale = LocalConfiguration.current.locales[0]
    val noText = stringResource(R.string.artwork_language_none)
    val unknown = stringResource(R.string.type_unknown)
    fun languageName(language: ArtworkLanguage) = when (language) {
        ArtworkLanguage.NoText -> noText
        ArtworkLanguage.Unknown -> unknown
        is ArtworkLanguage.Tagged -> displayLanguage(language.code, locale)
    }
    val sourceNames = ArtworkSource.entries.associateWith { sourceName(it, ownName) }
    val noAnswer = stringResource(R.string.artwork_source_no_answer)
    val sortNames = ArtworkSort.entries.associateWith { sortLabel(it) }
    val up = Modifier.focusProperties { this.up = upFocus }

    Row(
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.marquee.search.filterPillGap),
        modifier = Modifier.focusRestorer(firstFocus).focusGroup()
    ) {
        val sources = shelf.sourceOptions
        // A source without pictures has no row, unless it did not answer or was just asked again from here.
        val others = state.asked.filter { source -> sources.none { it.value == source } && (source in state.failed || source in state.retried) }
        MarqueeFilterPicker(
            label = stringResource(R.string.stream_facet_group_source),
            value = filters.source?.let(sourceNames::getValue) ?: all,
            options = if (!state.hasImages) emptyList() else buildList {
                add(MarqueePickerOption(stringResource(R.string.playback_scope_all), ALL, count = sources.sumOf { it.count }.toString()))
                sources.forEach { add(MarqueePickerOption(sourceNames.getValue(it.value), it.value.name, count = it.count.toString())) }
                others.forEach { source ->
                    val failed = source in state.failed
                    add(
                        MarqueePickerOption(
                            label = sourceNames.getValue(source),
                            value = source.name,
                            count = if (source in state.pending) null else "0",
                            staysOpen = true,
                            warning = noAnswer.takeIf { failed }
                        )
                    )
                }
            },
            selectedValue = filters.source?.name ?: ALL,
            onSelect = { value ->
                val source = ArtworkSource.entries.find { it.name == value }
                if (others.any { it == source }) source?.let(onRetry) else onFilters(filters.copy(source = source))
            },
            modifier = Modifier.focusRequester(firstFocus).then(up),
            overImages = true,
            onOpenChange = onOpenChange
        )
        val languages = shelf.languageOptions
        MarqueeFilterPicker(
            label = stringResource(R.string.live_tv_picker_language),
            value = filters.language?.let(::languageName) ?: all,
            options = if (!state.hasImages) emptyList() else buildList {
                add(MarqueePickerOption(all, ALL, count = languages.sumOf { it.count }.toString()))
                languages.forEach { add(MarqueePickerOption(languageName(it.value), languageValue(it.value), count = it.count.toString())) }
            },
            selectedValue = filters.language?.let(::languageValue) ?: ALL,
            onSelect = { value -> onFilters(filters.copy(language = languages.map { it.value }.find { languageValue(it) == value })) },
            modifier = up,
            overImages = true,
            onOpenChange = onOpenChange
        )
        MarqueeFilterPicker(
            label = stringResource(R.string.library_filter_sort),
            value = sortNames.getValue(filters.sort),
            options = if (!state.hasImages) emptyList() else ArtworkSort.entries.map { MarqueePickerOption(sortNames.getValue(it), it.name) },
            selectedValue = filters.sort.name,
            onSelect = { value -> onFilters(filters.copy(sort = ArtworkSort.valueOf(value))) },
            modifier = up,
            overImages = true,
            onOpenChange = onOpenChange
        )
    }
}

internal fun languageValue(language: ArtworkLanguage): String = when (language) {
    ArtworkLanguage.NoText -> NO_TEXT
    ArtworkLanguage.Unknown -> UNKNOWN
    is ArtworkLanguage.Tagged -> language.code
}

// --- The words ---

/** What Back and OK do now: the line across from the tabs. */
internal enum class ArtworkHint { CLOSES, SAVES, CLEARS, TRIES_AGAIN, SAVED, FULL, FAILED }

/** [currentKey]: [currentTileKey]. */
internal fun panelHint(state: ArtworkPanelState, currentKey: String?): ArtworkHint {
    when (state.notice) {
        ArtworkNotice.SAVED -> return ArtworkHint.SAVED
        ArtworkNotice.FULL -> return ArtworkHint.FULL
        ArtworkNotice.FAILED -> return ArtworkHint.FAILED
        null -> Unit
    }
    val tile = state.focused ?: return ArtworkHint.CLOSES
    return when (tile.key) {
        in state.broken -> ArtworkHint.TRIES_AGAIN
        currentKey -> ArtworkHint.CLOSES
        ArtworkTile.AUTOMATIC -> ArtworkHint.CLEARS
        else -> ArtworkHint.SAVES
    }
}

/** What there is: the line across from the filters. */
internal sealed interface ArtworkStatus {
    data object None : ArtworkStatus
    data class Asking(val sources: Int) : ArtworkStatus
    data object PickBroken : ArtworkStatus
    data class NoAnswer(val sources: List<ArtworkSource>) : ArtworkStatus
    data object NeedsKey : ArtworkStatus
    data class Count(val images: Int) : ArtworkStatus

    /** The picture in focus: its [size] when the source says, and its [place] among [count] when it fits the filters. */
    data class Place(val size: Pair<Int, Int>?, val place: Int?, val count: Int) : ArtworkStatus
}

/** [currentKey]: [currentTileKey], or null when it is a made poster with a pick under it, which then shows and not Automatic. */
internal fun panelStatus(state: ArtworkPanelState, currentKey: String?, listOpen: Boolean): ArtworkStatus {
    val shelf = state.shelf
    val key = state.focused?.image?.pick?.imageKey
    if (state.loading && (key == null || !state.hasImages)) {
        return ArtworkStatus.Asking(state.asked.count { it in state.pending })
    }
    // The list says it itself (`s-failed-list`).
    if (listOpen && state.failed.isNotEmpty()) return ArtworkStatus.None
    val focusedKey = state.focused?.key
    if (focusedKey != null && focusedKey in state.broken && focusedKey == currentKey) return ArtworkStatus.PickBroken
    val index = if (key == null) -1 else shelf.tiles.indexOfFirst { it.pick.imageKey == key }
    if (index >= 0) {
        val image = shelf.tiles[index]
        val size = image.width?.let { width -> image.height?.let { width to it } }
        // The saved pick comes first even when it does not fit, and then it is not counted.
        val place = index + 1 - (shelf.tiles.size - shelf.count)
        if (size != null || place > 0) return ArtworkStatus.Place(size, place.takeIf { it > 0 }, shelf.count)
    }
    return when {
        state.failed.isNotEmpty() -> ArtworkStatus.NoAnswer(state.failed)
        state.needsTmdbKey -> ArtworkStatus.NeedsKey
        else -> ArtworkStatus.Count(shelf.count)
    }
}

@Composable
private fun HintLine(hint: ArtworkHint, type: ArtworkType, profileName: String) {
    val cancels = stringResource(R.string.artwork_hint_back_cancels)
    when (hint) {
        ArtworkHint.CLOSES -> EndLine(listOf(stringResource(R.string.artwork_hint_back_closes)))
        ArtworkHint.SAVES -> EndLine(listOf(stringResource(R.string.artwork_hint_ok_saves), cancels))
        ArtworkHint.CLEARS -> EndLine(listOf(stringResource(R.string.artwork_hint_ok_clears), cancels))
        ArtworkHint.TRIES_AGAIN ->
            EndLine(listOf(stringResource(R.string.artwork_hint_ok_tries_again), stringResource(R.string.artwork_hint_back_closes)))
        ArtworkHint.SAVED -> EndLine(
            parts = listOf(stringResource(savedText(type), profileName.ifBlank { stringResource(R.string.rating_limit_profile_fallback) })),
            icon = Icons.Filled.Check,
            color = NuvioTheme.marquee.readyText,
            strong = true
        )
        ArtworkHint.FULL -> WarningLine(stringResource(R.string.artwork_save_full))
        ArtworkHint.FAILED -> WarningLine(stringResource(R.string.artwork_save_failed))
    }
}

@Composable
private fun StatusLine(status: ArtworkStatus, ownName: String?) {
    when (status) {
        ArtworkStatus.None -> Unit
        is ArtworkStatus.Asking -> Row(verticalAlignment = Alignment.CenterVertically) {
            MarqueeSpinner(size = 12.dp)
            Spacer(Modifier.width(NuvioTheme.marquee.artwork.endGap))
            if (status.sources > 0) {
                EndLine(listOf(pluralStringResource(R.plurals.artwork_asking_sources, status.sources, status.sources)))
            }
        }
        ArtworkStatus.PickBroken -> WarningLine(stringResource(R.string.artwork_pick_broken))
        is ArtworkStatus.NoAnswer ->
            WarningLine(stringResource(R.string.artwork_source_failed, joined(status.sources.map { sourceName(it, ownName) })))
        ArtworkStatus.NeedsKey -> WarningLine(stringResource(R.string.artwork_needs_tmdb_key))
        is ArtworkStatus.Count -> EndLine(listOf(pluralStringResource(R.plurals.artwork_count, status.images, status.images)))
        is ArtworkStatus.Place -> EndLine(
            listOfNotNull(
                status.size?.let { (width, height) -> stringResource(R.string.artwork_size, width, height) },
                status.place?.let { stringResource(R.string.artwork_place, it, status.count) }
            )
        )
    }
}

@Composable
private fun WarningLine(text: String) = EndLine(listOf(text), icon = Icons.Filled.Warning, color = NuvioPrimitives.warningOnTint)

/** `.end` */
@Composable
private fun EndLine(parts: List<String>, icon: ImageVector? = null, color: Color = NuvioTheme.marquee.onImage2, strong: Boolean = false) {
    val tokens = NuvioTheme.marquee.artwork
    Row(horizontalArrangement = Arrangement.spacedBy(tokens.endGap), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) Icon(imageVector = icon, contentDescription = null, tint = color, modifier = Modifier.size(tokens.endIcon))
        val style = NuvioTheme.textStyles.caption.let { if (strong) it.copy(fontWeight = FontWeight.SemiBold) else it }
        parts.forEachIndexed { index, part ->
            if (index > 0) Text(text = "·", style = style, color = NuvioTheme.marquee.onImage3)
            Text(text = part, style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** `.msg`: why there is nothing to choose from. */
@Composable
private fun PanelMessage(
    state: ArtworkPanelState,
    hasAutomatic: Boolean,
    retryFocus: FocusRequester,
    upFocus: FocusRequester,
    onRetry: () -> Unit,
    modifier: Modifier
) {
    val tokens = NuvioTheme.marquee.artwork
    val failed = state.failed
    // The addon's own picture is Automatic, or a tile, so it is not named here.
    val names = (state.asked - ArtworkSource.OWN).map { sourceName(it, null) }
    val title = if (failed.isNotEmpty()) stringResource(R.string.artwork_offline_title) else stringResource(noneTitle(state.type, hasAutomatic))
    val body = when {
        failed.isNotEmpty() && failed.size == (state.asked - ArtworkSource.OWN).size -> stringResource(R.string.artwork_offline_body)
        failed.isNotEmpty() -> stringResource(R.string.artwork_offline_some, joined(failed.map { sourceName(it, null) }))
        state.needsTmdbKey -> stringResource(R.string.artwork_needs_tmdb_key)
        names.isEmpty() -> stringResource(R.string.artwork_none_no_source)
        hasAutomatic -> stringResource(R.string.artwork_none_others, joined(names))
        // "... and your addon" ends this list, so the names before it are only separated.
        else -> stringResource(R.string.artwork_none_body, names.joinToString(", "))
    }
    Column(modifier = modifier.width(tokens.messageWidth)) {
        Text(text = title, style = NuvioTheme.textStyles.panelStateTitle, color = NuvioPrimitives.white)
        Text(
            text = body,
            style = NuvioTheme.textStyles.panelBody,
            color = NuvioTheme.marquee.onImage2,
            modifier = Modifier.padding(top = 6.dp).width(440.dp)
        )
        if (failed.isNotEmpty()) {
            MarqueeGlassTextButton(
                label = stringResource(R.string.action_retry),
                icon = Icons.Filled.Refresh,
                onClick = onRetry,
                height = tokens.messageButtonHeight,
                modifier = Modifier.padding(top = 14.dp).focusRequester(retryFocus).focusProperties { up = upFocus }
            )
        }
    }
}

/** "TMDB and MetaHub", as the app's language joins a list. */
@Composable
internal fun joined(names: List<String>): String =
    if (names.size > 1 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        ListFormatter.getInstance(LocalConfiguration.current.locales[0]).format(names)
    } else {
        names.joinToString(", ")
    }

/** Source, language, size; a poster is too narrow for the size, which the line at the end gives for the one in focus. */
@Composable
private fun captions(tile: ArtworkTile, content: ArtworkPanelContent): List<String> {
    val (type, image) = tile
    val (first, second) = if (tile.isYours) {
        stringResource(R.string.poster_maker_yours) to stringResource(R.string.poster_maker_yours_origin)
    } else if (image == null) {
        stringResource(R.string.collections_editor_tmdb_title_auto) to automaticOrigin(type, content)
    } else {
        val language = when (val language = image.language) {
            ArtworkLanguage.NoText -> stringResource(R.string.artwork_language_none)
            // Of the addon's own picture nothing is known, and its name says enough.
            ArtworkLanguage.Unknown -> stringResource(R.string.type_unknown).takeIf { image.pick != ArtworkPick.Own }
            is ArtworkLanguage.Tagged -> displayLanguage(language.code, LocalConfiguration.current.locales[0])
        }
        sourceName(image.pick.source, content.addonName) to language
    }
    if (type == ArtworkType.POSTER) return listOf(first, second.orEmpty())
    return listOf(listOfNotNull(first, second, image?.let { sizeLabel(it, type) }).joinToString(" · "))
}

@Composable
private fun automaticOrigin(type: ArtworkType, content: ArtworkPanelContent): String? = when (type) {
    ArtworkType.BACKDROP -> content.addonName.takeIf { content.backdropFromAddon }
    ArtworkType.POSTER ->
        if (content.automaticPoster?.templateFingerprint != null) stringResource(R.string.artwork_rating_poster) else content.addonName
    ArtworkType.LANDSCAPE -> stringResource(R.string.artwork_backdrop_with_title)
    ArtworkType.LOGO ->
        if (ArtworkType.LOGO in content.title.request.automatic) content.addonName else stringResource(R.string.artwork_title_in_text)
}

/** "4K", "1080p", "720p"; a logo's width ("1200 px"). Null when the source does not say. */
@Composable
internal fun sizeLabel(image: ArtworkImage, type: ArtworkType): String? {
    val width = image.width ?: return null
    val height = image.height ?: return null
    return when {
        type == ArtworkType.LOGO -> stringResource(R.string.artwork_size_pixels, width)
        width >= UHD_WIDTH -> stringResource(R.string.artwork_size_4k)
        else -> stringResource(R.string.artwork_size_lines, height)
    }
}

private const val UHD_WIDTH = 3840

@Composable
internal fun sourceName(source: ArtworkSource, ownName: String?): String = when (source) {
    ArtworkSource.TMDB -> stringResource(R.string.settings_tmdb_name)
    ArtworkSource.METAHUB -> stringResource(R.string.artwork_source_metahub)
    ArtworkSource.OWN -> ownName ?: stringResource(R.string.artwork_source_own)
}

/** A label of its own, so it starts with a capital where the language has them ("deutsch" -> "Deutsch"). */
internal fun displayLanguage(code: String, locale: Locale): String =
    isoDisplayNames(code, isCountry = false, locale = locale).replaceFirstChar { it.titlecase(locale) }

@Composable
private fun tabLabel(type: ArtworkType): String = stringResource(
    when (type) {
        ArtworkType.BACKDROP -> R.string.collections_editor_backdrop
        ArtworkType.POSTER -> R.string.layout_cw_card_style_poster
        ArtworkType.LANDSCAPE -> R.string.layout_card_shape_landscape
        ArtworkType.LOGO -> R.string.playback_osd_title_logo
    }
)

@Composable
private fun sortLabel(sort: ArtworkSort): String = stringResource(
    when (sort) {
        ArtworkSort.BEST_MATCH -> R.string.artwork_sort_best
        ArtworkSort.MOST_LIKED -> R.string.artwork_sort_liked
        ArtworkSort.LARGEST -> R.string.artwork_sort_largest
    }
)

private fun savedText(type: ArtworkType): Int = when (type) {
    ArtworkType.BACKDROP -> R.string.artwork_saved_backdrop
    ArtworkType.POSTER -> R.string.artwork_saved_poster
    ArtworkType.LANDSCAPE -> R.string.artwork_saved_landscape
    ArtworkType.LOGO -> R.string.artwork_saved_logo
}

/** Automatic nearly always has a picture; only a logo is often missing altogether. */
private fun noneTitle(type: ArtworkType, hasAutomatic: Boolean): Int = when (type) {
    ArtworkType.BACKDROP -> R.string.artwork_no_other_backdrops
    ArtworkType.POSTER -> R.string.artwork_no_other_posters
    ArtworkType.LANDSCAPE -> R.string.artwork_no_other_landscapes
    ArtworkType.LOGO -> if (hasAutomatic) R.string.artwork_no_other_logos else R.string.artwork_no_logos
}
