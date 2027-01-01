package com.nuvio.tv.ui.screens.detail.artwork

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.artwork.ArtworkImage
import com.nuvio.tv.core.artwork.drawPosterColour
import com.nuvio.tv.domain.artwork.ArtworkLanguage
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkSource
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterTitle
import com.nuvio.tv.ui.components.marquee.MarqueeFilterPicker
import com.nuvio.tv.ui.components.marquee.MarqueeGlassTextButton
import com.nuvio.tv.ui.components.marquee.MarqueePickerOption
import com.nuvio.tv.ui.components.marquee.MarqueeTab
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import kotlinx.coroutines.launch

/** By [PosterImage.Colour.index]. */
internal val POSTER_COLOUR_NAMES: List<Int> = listOf(
    R.string.poster_maker_colour_midnight,
    R.string.theme_color_ocean,
    R.string.poster_maker_colour_forest,
    R.string.poster_maker_colour_plum,
    R.string.profile_background_arch_ember,
    R.string.theme_color_gold,
    R.string.poster_maker_colour_slate,
    R.string.sub_colour_black
)

private val COLOURS: List<PosterImage.Colour> = List(PosterImage.COLOURS) { checkNotNull(PosterImage.colour(it)) }

/** A tile of a page, known by its [key]. */
internal interface GridTile {
    val key: String
}

/** [part] is what OK takes. */
private class PosterTile(override val key: String, val part: PosterPart, val image: ArtworkImage? = null) : GridTile

/**
 * The maker's Image page: backdrops, posters, plain colours, the viewer's own photos. [keys] are the title's. The focus opens on the image in use, or waits on the open
 * tab until there is something to go to, then goes there by itself unless the viewer moved on.
 */
@Composable
internal fun ColumnScope.PosterImagePage(
    maker: PosterMakerViewModel,
    state: PosterMakerState,
    keys: Set<String>,
    addonName: String?,
    accent: () -> Color
) {
    val tab = state.tab
    val type = tab.type
    val tabFocus = remember { PosterImageTab.entries.associateWith { FocusRequester() } }
    val filterFocus = remember { FocusRequester() }
    // The image in use, else the first one, else a message's first button.
    val entry = remember(tab) { FocusRequester() }
    var entering by remember { mutableStateOf(true) }
    // Counts the times a button sent the focus back here: the grid then opens anew where the image in use is.
    var visit by remember { mutableIntStateOf(0) }
    val pictures = remember(state.offers, state.languages, type) { type?.let(state::pictures) }
    // With no picture yet nothing is said while any source is still asked: its answer would take the message, and the
    // focus on its button, away.
    val isWaiting = when {
        tab == PosterImageTab.PHOTOS -> state.photos == null
        pictures == null -> false
        else -> state.isWaiting || (pictures.all == 0 && state.pending.isNotEmpty())
    }
    LaunchedEffect(tab, isWaiting, entering) {
        if (!entering) return@LaunchedEffect
        if (isWaiting) {
            tabFocus.getValue(tab).requestFocusAfterFrames()
        } else {
            entry.requestFocusAfterFrames()
            entering = false
        }
    }
    /** What was pressed goes away with [act]: the focus must have moved by then. */
    fun leaveButton(act: () -> Unit) {
        tabFocus.getValue(tab).requestFocus()
        entering = true
        visit++
        act()
    }

    TabRow(tab, tabFocus) { each ->
        if (each != tab) {
            entering = false
            maker.showTab(each)
        }
    }
    val chosen = state.draft?.image ?: state.chosenImage
    if (tab == PosterImageTab.PHOTOS) {
        state.photos?.let { PosterPhotos(maker, state, it, chosen as? PosterImage.Photo, keys, entry, tabFocus.getValue(tab), accent) }
        return
    }
    if (type == null || pictures == null) {
        Spacer(Modifier.height(16.dp))
        TileGrid(
            tiles = remember { COLOURS.map { PosterTile(it.index.toString(), PosterPart.Image(it)) } },
            chosen = COLOURS.indexOfFirst { it == chosen },
            columns = 3,
            entry = entry,
            up = tabFocus.getValue(tab),
            onLeft = { maker.tryOut(null) }
        ) { tile, isChosen, width, modifier ->
            val colour = (tile.part as PosterPart.Image).image as PosterImage.Colour
            ArtworkTileCard(
                width = width,
                height = COLOUR_HEIGHT,
                captions = listOf(stringResource(POSTER_COLOUR_NAMES[colour.index])),
                isPick = isChosen,
                broken = false,
                accent = accent,
                onFocused = { maker.tryOut(tile.part) },
                onClick = { maker.take(tile.part) },
                modifier = modifier
            ) { ColourPicture(colour) }
        }
        return
    }

    val failed = state.failed(type)
    val hasFilters = !isWaiting && pictures.all > 0
    Spacer(Modifier.height(14.dp))
    if (isWaiting || hasFilters) {
        FilterRow(
            pictures = pictures.takeIf { hasFilters },
            canRetry = hasFilters && failed.isNotEmpty(),
            count = pluralStringResource(R.plurals.artwork_count, pictures.tiles.size, pictures.tiles.size),
            focus = filterFocus,
            up = tabFocus.getValue(tab),
            onLanguage = { maker.showLanguage(type, it) },
            onRetry = { leaveButton { maker.retry(type) } }
        )
        if (hasFilters && failed.isNotEmpty()) FailedLine(failed)
        Spacer(Modifier.height(8.dp))
    }
    val colours: @Composable (Modifier) -> Unit = { modifier ->
        MessageButton(stringResource(R.string.poster_maker_tab_colours), modifier) { leaveButton { maker.showTab(PosterImageTab.COLOURS) } }
    }
    val needsKey: (@Composable () -> Unit)? = if (state.needsTmdbKey) ({ NeedsKeyLine() }) else null
    when {
        isWaiting || pictures.tiles.isNotEmpty() -> {
            val tiles = remember(pictures, isWaiting) {
                if (isWaiting) emptyList() else pictures.tiles.mapNotNull { image ->
                    image.posterImage(type)?.let { PosterTile(image.pick.imageKey, PosterPart.Image(it), image) }
                }
            }
            val isPoster = type == ArtworkType.POSTER
            key(type, pictures.language, isWaiting, visit) {
                TileGrid(
                    tiles = tiles,
                    chosen = tiles.indexOfFirst { chosen != null && (it.part as PosterPart.Image).image.isSameAs(chosen) },
                    columns = if (isPoster) 3 else 2,
                    entry = entry,
                    up = filterFocus,
                    onLeft = { maker.tryOut(null) },
                    skeletonHeight = if (isPoster) POSTER_HEIGHT else BACKDROP_HEIGHT,
                    skeletons = if (isWaiting) 6 else 0,
                    note = needsKey.takeIf { !isWaiting }
                ) { tile, isChosen, width, modifier ->
                    PictureTile(maker, state, type, tile, isChosen, width, if (isPoster) POSTER_HEIGHT else BACKDROP_HEIGHT, addonName, accent, modifier)
                }
            }
        }
        pictures.all > 0 -> PageMessage(
            title = stringResource(R.string.poster_maker_all_with_text),
            body = stringResource(R.string.poster_maker_all_with_text_body)
        ) {
            MessageButton(stringResource(R.string.poster_maker_show_all, pictures.all), Modifier.focusRequester(entry)) {
                leaveButton { maker.showLanguage(type, null) }
            }
        }
        failed.isNotEmpty() -> PageMessage(
            title = stringResource(R.string.artwork_offline_title),
            body = if (failed.size == state.sources.orEmpty().size) stringResource(R.string.poster_maker_offline_body) else failedText(failed)
        ) {
            MessageButton(stringResource(R.string.action_retry), Modifier.focusRequester(entry)) { leaveButton { maker.retry(type) } }
            colours(Modifier)
        }
        else -> {
            PageMessage(
                title = stringResource(
                    if (type == ArtworkType.POSTER) R.string.artwork_no_other_posters else R.string.artwork_no_other_backdrops
                ),
                body = null
            ) { colours(Modifier.focusRequester(entry)) }
            needsKey?.invoke()
        }
    }
}

/** The tabs, [shown] being the open one. In some languages they are wider than the panel: the row then scrolls. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TabRow(shown: PosterImageTab, focus: Map<PosterImageTab, FocusRequester>, onShow: (PosterImageTab) -> Unit) {
    val scroll = rememberScrollState()
    val latestShown by rememberUpdatedState(shown)
    LaunchedEffect(Unit) {
        // Known once it is laid out.
        withFrameNanos {}
        if (latestShown == PosterImageTab.entries.last()) scroll.scrollTo(scroll.maxValue)
    }
    // The focused one comes into view with its pill, which is drawn outside it.
    val pillPx = with(LocalDensity.current) { NuvioTheme.marquee.topBar.pillPaddingHorizontal.toPx() }
    val withPill = remember(pillPx) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) = when {
                offset < pillPx -> offset - pillPx
                offset + size + pillPx > containerSize -> offset + size + pillPx - containerSize
                else -> 0f
            }
        }
    }
    CompositionLocalProvider(LocalBringIntoViewSpec provides withPill) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.marquee.artwork.tabGap),
            modifier = Modifier
                .focusGroup()
                // Wider on both sides, as the scroll would cut the first pill's end.
                .requiredWidth(GRID_WIDTH + PILL_ROOM * 2)
                .horizontalScroll(scroll)
                .padding(horizontal = TEXT_INSET + PILL_ROOM)
        ) {
            PosterImageTab.entries.forEach { each ->
                MarqueeTab(
                    label = stringResource(tabName(each)),
                    selected = each == shown,
                    onClick = { onShow(each) },
                    modifier = Modifier
                        .focusRequester(focus.getValue(each))
                        .focusProperties { up = FocusRequester.Cancel }
                        .onFocusChanged { if (it.isFocused) onShow(each) }
                )
            }
        }
    }
}

/** The maker's Logo page: the title as text, or none, then its logos. */
@Composable
internal fun ColumnScope.PosterLogoPage(maker: PosterMakerViewModel, state: PosterMakerState, addonName: String?, accent: () -> Color) {
    val type = ArtworkType.LOGO
    val pictures = remember(state.offers, state.languages) { state.pictures(type) }
    val failed = state.failed(type)
    val isWaiting = state.isWaiting
    val filterFocus = remember { FocusRequester() }
    val entry = remember { FocusRequester() }
    val first = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    var toFirst by remember { mutableStateOf(false) }
    val chosen = state.draft?.title ?: state.chosenTitle
    val tiles = remember(pictures, isWaiting) {
        val logos = if (isWaiting) emptyList() else pictures.tiles.mapNotNull { image ->
            PosterTitle.logo(image.pick)?.let { PosterTile(image.pick.imageKey, PosterPart.Title(it), image) }
        }
        listOf(PosterTile("text", PosterPart.Title(PosterTitle.Text)), PosterTile("none", PosterPart.Title(PosterTitle.None))) + logos
    }
    val chosenIndex = tiles.indexOfFirst { chosen != null && (it.part as PosterPart.Title).title.isSameAs(chosen) }
    val grid = key(pictures.language) { rememberGridAt(chosenIndex, columns = 2) }
    val latestGrid by rememberUpdatedState(grid)
    val latestEntry by rememberUpdatedState(chosenIndex.coerceAtLeast(0))
    LaunchedEffect(Unit) {
        if (entry.requestFocusAfterFrames()) return@LaunchedEffect
        // The logos came within these frames, with the one in use far down.
        latestGrid.scrollToItem(latestEntry)
        entry.requestFocusAfterFrames()
    }

    val hasLogos = !isWaiting && pictures.all > 0
    FilterRow(
        pictures = pictures.takeIf { hasLogos },
        canRetry = failed.isNotEmpty(),
        count = pluralStringResource(R.plurals.poster_maker_logo_count, pictures.tiles.size, pictures.tiles.size),
        focus = filterFocus,
        up = FocusRequester.Cancel,
        onLanguage = { maker.showLanguage(type, it) },
        onRetry = {
            // The button goes, and so may the filter: the focus must be on the first tile by then, which may be far up.
            scope.launch {
                toFirst = true
                grid.scrollToItem(0)
                first.requestFocusAfterFrames()
                maker.retry(type)
                toFirst = false
            }
        }
    )
    if (failed.isNotEmpty()) FailedLine(failed)
    Spacer(Modifier.height(8.dp))

    val note: (@Composable () -> Unit)? = when {
        isWaiting -> null
        state.needsTmdbKey -> ({ NeedsKeyLine() })
        pictures.all == 0 && failed.isEmpty() -> ({ GridLine(stringResource(R.string.artwork_no_logos), NuvioTheme.marquee.onImage2) })
        else -> null
    }
    key(pictures.language) {
        TileGrid(
            tiles = tiles,
            chosen = chosenIndex,
            columns = 2,
            grid = grid,
            entry = entry,
            up = if (hasLogos || failed.isNotEmpty()) filterFocus else FocusRequester.Cancel,
            onLeft = { maker.tryOut(null) },
            first = first,
            restores = !toFirst,
            skeletonHeight = LOGO_HEIGHT,
            skeletons = if (isWaiting) 4 else 0,
            note = note
        ) { tile, isChosen, width, modifier ->
            if (tile.image != null) {
                PictureTile(maker, state, type, tile, isChosen, width, LOGO_HEIGHT, addonName, accent, modifier)
                return@TileGrid
            }
            val isText = tile.part == PosterPart.Title(PosterTitle.Text)
            ArtworkTileCard(
                width = width,
                height = LOGO_HEIGHT,
                captions = listOf(stringResource(if (isText) R.string.poster_maker_plain_text else R.string.poster_maker_no_title)),
                isPick = isChosen,
                broken = false,
                fill = NuvioTheme.marquee.artwork.logoFill,
                accent = accent,
                onFocused = { maker.tryOut(tile.part) },
                onClick = { maker.take(tile.part) },
                modifier = modifier
            ) {
                if (isText) {
                    NameInTile(state.target.name)
                } else {
                    Icon(
                        imageVector = Icons.Filled.Block,
                        contentDescription = null,
                        tint = NuvioPrimitives.white.copy(alpha = 0.7f),
                        modifier = Modifier.align(Alignment.Center).size(26.dp)
                    )
                }
            }
        }
    }
}

// --- The tiles ---

private val GRID_PADDING = 8.dp
private val GRID_GAP = 10.dp
private val LINE_GAP = 12.dp
/** Lets the last line come up to the first one's place. */
private val GRID_BOTTOM_ROOM = 260.dp
/** Under a picture: its caption, two lines at most. */
private val CAPTION_ROOM = 38.dp
/** This many lines are composed when the grid opens at its top, whatever the tab. */
private const val LINES_IN_VIEW = 2
private val GRID_WIDTH = 368.dp
private val PILL_ROOM = 4.dp
internal val BACKDROP_HEIGHT = 96.dp
internal val POSTER_HEIGHT = 165.dp
private val COLOUR_HEIGHT = 84.dp
private val LOGO_HEIGHT = 74.dp

/**
 * [tiles], opened where the [chosen] one is seen, -1 = none. [entry] is on the tile at [entryIndex]; [first], when given, on
 * the first, and reached only while not [restores]: a restorer enters the grid at [entry] or where the focus was. [onLeft]: the focus went elsewhere. [note] follows the last line.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun <T : GridTile> ColumnScope.TileGrid(
    tiles: List<T>,
    chosen: Int,
    columns: Int,
    entry: FocusRequester,
    up: FocusRequester,
    onLeft: () -> Unit,
    entryIndex: Int = chosen.coerceAtLeast(0),
    grid: LazyGridState = rememberGridAt(chosen, columns),
    first: FocusRequester? = null,
    restores: Boolean = true,
    skeletonHeight: Dp = COLOUR_HEIGHT,
    skeletons: Int = 0,
    note: (@Composable () -> Unit)? = null,
    tile: @Composable (tile: T, isChosen: Boolean, width: Dp, modifier: Modifier) -> Unit
) {
    val width = (GRID_WIDTH - GRID_PADDING * 2 - GRID_GAP * (columns - 1)) / columns
    val roomPx = with(LocalDensity.current) { GRID_PADDING.toPx() }
    val captionPx = with(LocalDensity.current) { CAPTION_ROOM.toPx() }
    // A line that is in view stays where it is; another one comes to the top.
    val lineInView = remember(roomPx, captionPx) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) =
                if (offset >= roomPx / 2 && offset + size + captionPx <= containerSize) 0f else offset - roomPx
        }
    }
    CompositionLocalProvider(LocalBringIntoViewSpec provides lineInView) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            state = grid,
            contentPadding = PaddingValues(start = GRID_PADDING, end = GRID_PADDING, top = GRID_PADDING, bottom = GRID_BOTTOM_ROOM),
            horizontalArrangement = Arrangement.spacedBy(GRID_GAP),
            verticalArrangement = Arrangement.spacedBy(LINE_GAP),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .then(if (restores) Modifier.focusRestorer(entry) else Modifier)
                .onFocusChanged { if (!it.hasFocus) onLeft() }
        ) {
            itemsIndexed(tiles, key = { _, it -> it.key }) { index, each ->
                tile(
                    each,
                    index == chosen,
                    width,
                    Modifier
                        .then(if (index == entryIndex) Modifier.focusRequester(entry) else Modifier)
                        .then(if (index == 0 && first != null) Modifier.focusRequester(first) else Modifier)
                        .then(if (index < columns) Modifier.focusProperties { this.up = up } else Modifier)
                )
            }
            items(skeletons) { ArtworkSkeletonTile(skeletonHeight) }
            if (note != null) item(span = { GridItemSpan(maxLineSpan) }) { note() }
        }
    }
}

/** A grid that opens where tile [index] is seen, -1 = at its top. */
@Composable
internal fun rememberGridAt(index: Int, columns: Int): LazyGridState {
    val line = index.coerceAtLeast(0) / columns
    return rememberLazyGridState(initialFirstVisibleItemIndex = if (line < LINES_IN_VIEW) 0 else line * columns)
}

@Composable
private fun PictureTile(
    maker: PosterMakerViewModel,
    state: PosterMakerState,
    type: ArtworkType,
    tile: PosterTile,
    isChosen: Boolean,
    width: Dp,
    height: Dp,
    addonName: String?,
    accent: () -> Color,
    modifier: Modifier
) {
    val image = tile.image ?: return
    var doesNotLoad by remember { mutableStateOf(false) }
    val isLargeBroken = when (val part = tile.part) {
        is PosterPart.Image -> state.isBroken(part.image)
        is PosterPart.Title -> state.isBroken(part.title)
    }
    ArtworkTileCard(
        width = width,
        height = height,
        captions = tileCaptions(image, type, state, addonName),
        isPick = isChosen,
        broken = doesNotLoad || isLargeBroken,
        fill = if (type == ArtworkType.LOGO) NuvioTheme.marquee.artwork.logoFill else NuvioTheme.marquee.artwork.tileFill,
        accent = accent,
        onFocused = { maker.tryOut(tile.part) },
        onClick = { maker.take(tile.part) },
        modifier = modifier
    ) {
        image.address(type, ArtworkSize.TILE)?.let {
            TilePicture(it, type, width, height, onLoaded = { doesNotLoad = false }, onBroken = { doesNotLoad = true })
        }
    }
}

/** Source, language, size. A picture without text says nothing of it: that is what the page opens on. */
@Composable
private fun tileCaptions(image: ArtworkImage, type: ArtworkType, state: PosterMakerState, addonName: String?): List<String> {
    val isAddons = image.pick == ArtworkPick.Own || state.offers.isFromAddon(type, image)
    val source = sourceName(if (isAddons) ArtworkSource.OWN else image.pick.source, addonName)
    val language = (image.language as? ArtworkLanguage.Tagged)?.let { displayLanguage(it.code, LocalConfiguration.current.locales[0]) }
    val rest = listOfNotNull(language, if (type == ArtworkType.LOGO) null else sizeLabel(image, type))
    return if (type == ArtworkType.POSTER) listOf(source, rest.joinToString(" · ")) else listOf((listOf(source) + rest).joinToString(" · "))
}

@Composable
internal fun ColourPicture(colour: PosterImage.Colour) {
    Canvas(Modifier.fillMaxSize().border(1.dp, NuvioPrimitives.white.copy(alpha = 0.12f), CARD_SHAPE)) {
        drawIntoCanvas { it.nativeCanvas.drawPosterColour(colour, size) }
    }
}

// --- The filter row and what stands in for pictures ---

/** [pictures] null = nothing to filter. The row keeps its height, so nothing moves when the pictures come. */
@Composable
private fun FilterRow(
    pictures: PosterPictures?,
    canRetry: Boolean,
    count: String,
    focus: FocusRequester,
    up: FocusRequester,
    onLanguage: (ArtworkLanguage?) -> Unit,
    onRetry: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.marquee.search.filterPillGap),
        modifier = Modifier.fillMaxWidth().height(NuvioTheme.marquee.search.filterPillHeight)
    ) {
        val first = Modifier.focusRequester(focus)
        val upward = Modifier.focusProperties { this.up = up }
        if (pictures != null) LanguagePicker(pictures, onLanguage, first.then(upward))
        if (canRetry) {
            MarqueeGlassTextButton(
                label = stringResource(R.string.action_retry),
                icon = Icons.Filled.Refresh,
                onClick = onRetry,
                height = NuvioTheme.marquee.search.filterPillHeight,
                horizontalPadding = 14.dp,
                modifier = (if (pictures == null) first else Modifier).then(upward)
            )
        } else if (pictures != null && pictures.tiles.isNotEmpty()) {
            Spacer(Modifier.weight(1f))
            Text(
                text = count,
                style = NuvioTheme.textStyles.caption,
                color = NuvioTheme.marquee.onImage2,
                maxLines = 1,
                modifier = Modifier.padding(end = 6.dp)
            )
        }
    }
}

private const val ALL = "all"

@Composable
private fun LanguagePicker(pictures: PosterPictures, onLanguage: (ArtworkLanguage?) -> Unit, modifier: Modifier) {
    val all = stringResource(R.string.live_tv_picker_all)
    val noText = stringResource(R.string.artwork_language_none)
    val unknown = stringResource(R.string.type_unknown)
    val locale = LocalConfiguration.current.locales[0]
    fun name(language: ArtworkLanguage?) = when (language) {
        null -> all
        ArtworkLanguage.NoText -> noText
        ArtworkLanguage.Unknown -> unknown
        is ArtworkLanguage.Tagged -> displayLanguage(language.code, locale)
    }
    MarqueeFilterPicker(
        label = stringResource(R.string.live_tv_picker_language),
        value = name(pictures.language),
        options = listOf(MarqueePickerOption(all, ALL, count = pictures.all.toString())) +
            pictures.languages.map { MarqueePickerOption(name(it.value), languageValue(it.value), count = it.count.toString()) },
        selectedValue = pictures.language?.let(::languageValue) ?: ALL,
        onSelect = { value -> onLanguage(pictures.languages.map { it.value }.find { languageValue(it) == value }) },
        modifier = modifier,
        overImages = true
    )
}

@Composable
private fun failedText(failed: List<ArtworkSource>): String =
    stringResource(R.string.artwork_offline_some, joined(failed.map { sourceName(it, null) }))

@Composable
private fun FailedLine(failed: List<ArtworkSource>) {
    Text(
        text = failedText(failed),
        style = NuvioTheme.textStyles.caption,
        color = NuvioPrimitives.warningOnTint,
        modifier = Modifier.padding(start = TEXT_INSET, top = 10.dp, end = TEXT_INSET)
    )
}

@Composable
private fun NeedsKeyLine() = GridLine(stringResource(R.string.artwork_needs_tmdb_key), NuvioPrimitives.warningOnTint)

@Composable
private fun GridLine(text: String, color: Color) {
    Text(text = text, style = NuvioTheme.textStyles.caption, color = color, modifier = Modifier.padding(horizontal = 2.dp, vertical = 6.dp))
}

@Composable
private fun PageMessage(title: String, body: String?, buttons: @Composable () -> Unit) {
    Column(modifier = Modifier.padding(horizontal = TEXT_INSET, vertical = 26.dp)) {
        Text(text = title, style = NuvioTheme.textStyles.panelValueLarge.copy(fontWeight = FontWeight.Bold), color = NuvioPrimitives.white)
        if (body != null) {
            Text(
                text = body,
                style = NuvioTheme.textStyles.panelBody,
                color = NuvioTheme.marquee.onImage2,
                modifier = Modifier.padding(top = 6.dp)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 14.dp)) { buttons() }
    }
}

@Composable
private fun MessageButton(label: String, modifier: Modifier, onClick: () -> Unit) {
    MarqueeGlassTextButton(
        label = label,
        onClick = onClick,
        height = NuvioTheme.marquee.artwork.messageButtonHeight,
        modifier = modifier
    )
}

private fun tabName(tab: PosterImageTab): Int = when (tab) {
    PosterImageTab.BACKDROPS -> R.string.poster_maker_tab_backdrops
    PosterImageTab.POSTERS -> R.string.poster_maker_tab_posters
    PosterImageTab.COLOURS -> R.string.poster_maker_tab_colours
    PosterImageTab.PHOTOS -> R.string.poster_maker_tab_photos
}
