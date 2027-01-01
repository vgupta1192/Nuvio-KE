package com.nuvio.tv.ui.screens.profile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.livetv.data.LiveChannelChoice
import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.ui.LiveChannelCatalog
import com.nuvio.tv.livetv.ui.LiveTvChannelTile
import com.nuvio.tv.livetv.ui.LiveTvFilter
import com.nuvio.tv.livetv.ui.shownName
import com.nuvio.tv.ui.components.AvatarArt
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.theme.forContent
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import kotlinx.coroutines.launch
import java.text.NumberFormat

// Sandbox spec-220-live-tv-features v1 stages A2, A3 (`.chr`, `.cht`, `.bx`); the rest is the Content filters page's.
private val CHANNEL_HEIGHT = 44.dp
private val CHANNEL_RADIUS = 10.dp
private val CHANNEL_PADDING_H = 10.dp
private val CHANNEL_GAP = 12.dp
private val CHANNEL_SPACING = 2.dp
private val TILE = 30.dp
private val TILE_RADIUS = 9.dp
private val BOX = 20.dp
private val BOX_RADIUS = 6.dp
private val BOX_EDGE = 1.5.dp
private val BOX_CHECK = 15.dp
private val BOX_EDGE_COLOR = Color.White.copy(alpha = 0.4f)
private val BOX_EDGE_FOCUSED = Color.Black.copy(alpha = 0.5f)
private val NUMBER_FOCUSED = Color.Black.copy(alpha = 0.6f)

/** The names Single channels spells out; the row cuts what does not fit. */
private const val SINGLE_NAMES_SHOWN = 8

private const val LIMITED_KEY = "limited"
private const val SINGLES_KEY = "singles"
private const val CATEGORY_PREFIX = "category:"

/** Only chosen channels, Single channels and the Categories heading. */
private const val ROWS_ABOVE_CATEGORIES = 3

/**
 * The Live TV channels page (Spec 220 D4, stages A2 and A3; full screen over the profile editor, the shape of
 * [ContentFiltersPage]): Only chosen channels, Single channels, then the categories of [catalog] (and the ones
 * [choice] opened with that no channel has now). OK flips a category; Right from one that is off moves into its
 * channels, where OK ticks one ([onEdit]; a pick also switches the limit on). The pane on the right shows the
 * focused row: its channels, or what the limit does; [unreadable]: that the saved limit could not be read. Left or
 * Back from the pane returns to its row; Back on the list calls [onDismiss]; the editor's Save writes.
 */
@Composable
internal fun LiveChannelsPage(
    crumbs: List<String>,
    profileName: String,
    avatarColorHex: String,
    avatarArt: AvatarArt?,
    catalog: LiveChannelCatalog,
    choice: LiveChannelChoice,
    unreadable: Boolean,
    onEdit: ((LiveChannelChoice) -> LiveChannelChoice) -> Unit,
    onDismiss: () -> Unit
) {
    val name = profileName.trim().ifEmpty { stringResource(R.string.profile_live_tv_unnamed) }
    val numbers = remember { NumberFormat.getIntegerInstance() }
    val requesters = remember { HashMap<String, FocusRequester>() }
    fun requester(key: String) = requesters.getOrPut(key) { FocusRequester() }
    val paneEntry = remember { FocusRequester() }
    var focusedKey by remember { mutableStateOf(LIMITED_KEY) }
    var paneFocused by remember { mutableStateOf(false) }
    val focusedRow = requester(focusedKey)
    val opened = remember { choice.categories }
    val label = categoryLabel(catalog)
    val locale = LocalConfiguration.current.locales[0]
    val categories = remember(catalog, locale) { categoryOrder(catalog.categories + opened, locale, label) }
    val count = remember(catalog, choice) { catalog.count(choice) }
    val singles = remember(catalog, choice.channels) { catalog.singles(choice) }
    // While its row or pane is the shown one, Single channels stays as it was on the way in: a channel unticked there
    // stays listed, so a slip is one OK away from back.
    val singlesOpen = focusedKey == SINGLES_KEY
    val listedSingles = remember(singlesOpen) { singles }.takeIf { singlesOpen } ?: singles
    val listState = rememberLazyListState()
    val limitText = when {
        !choice.limited -> stringResource(R.string.live_channels_only_off, name)
        choice.nothingPicked -> stringResource(R.string.live_channels_only_none, name)
        else -> pluralStringResource(R.plurals.live_channels_only_on, count, name, numbers.format(count))
    }
    fun onRowFocused(key: String) {
        focusedKey = key
        paneFocused = false
    }

    BackHandler(onBack = onDismiss)
    // Composed later, so it runs first: Back from the pane returns to its row.
    BackHandler(enabled = paneFocused) { runCatching { focusedRow.requestFocus() } }
    LaunchedEffect(Unit) { requester(LIMITED_KEY).requestFocusAfterFrames() }
    val scope = rememberCoroutineScope()

    /**
     * Brings the row the page is on into the list's view, where Back and Left find it, and with [focus] focuses it.
     * In the page's scope: when a focused channel goes, Android focuses another row at once, which ends the pane.
     */
    fun returnToRow(focus: Boolean) {
        val key = focusedKey
        val index = when (key) {
            LIMITED_KEY -> 0
            SINGLES_KEY -> 1
            else -> categories.indexOf(key.removePrefix(CATEGORY_PREFIX)).takeIf { it >= 0 }?.plus(ROWS_ABOVE_CATEGORIES) ?: return
        }
        scope.launch {
            // The list lays the changed catalog out in the first frame.
            repeat(2) { withFrameNanos { } }
            if (listState.layoutInfo.visibleItemsInfo.none { it.key == key }) listState.scrollToItem(index)
            if (focus) requester(key).requestFocusAfterFrames(frames = 0)
        }
    }
    // The catalog is live (iptv-org's data landing moves channels to their categories): new categories can push the
    // page's row out of view, and a category that went under focus, in its row or its pane, gives it to the first row.
    // Not a LaunchedEffect: by the time one runs, Android may have focused another row.
    DisposableEffect(categories) {
        val gone = focusedKey.startsWith(CATEGORY_PREFIX) && focusedKey.removePrefix(CATEGORY_PREFIX) !in categories
        if (gone) focusedKey = LIMITED_KEY
        returnToRow(focus = gone)
        onDispose { }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(PAGE_FILL)
            .focusProperties { onExit = { cancelFocusChange() } }
            .focusGroup()
    ) {
        PageTopRow(
            crumbs = crumbs,
            profileName = profileName,
            avatarColorHex = avatarColorHex,
            avatarArt = avatarArt,
            status = pluralStringResource(R.plurals.live_channels_page_count, count, numbers.format(count))
        )
        Box(
            modifier = Modifier
                .padding(start = PAGE_START, top = BODY_TOP)
                .width(LIST_WIDTH)
                .fillMaxHeight()
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                // The last row clears the fade.
                contentPadding = PaddingValues(bottom = LIST_FADE),
                verticalArrangement = Arrangement.spacedBy(LIST_GAP)
            ) {
                item(LIMITED_KEY) {
                    ListRow(
                        title = stringResource(R.string.live_channels_only),
                        subtitle = limitText,
                        trailing = RowTrailing.Switch(choice.limited),
                        focusRequester = requester(LIMITED_KEY),
                        onFocused = { onRowFocused(LIMITED_KEY) },
                        onClick = { onEdit { it.toggleLimited() } }
                    )
                }
                item(SINGLES_KEY) {
                    ListRow(
                        title = stringResource(R.string.live_channels_single),
                        subtitle = if (singles.isEmpty()) {
                            stringResource(R.string.live_channels_single_none)
                        } else {
                            singles.take(SINGLE_NAMES_SHOWN).joinToString { it.name }
                        },
                        trailing = RowTrailing.Open(numbers.format(singles.size).takeIf { singles.isNotEmpty() }),
                        focusRequester = requester(SINGLES_KEY),
                        onFocused = { onRowFocused(SINGLES_KEY) },
                        onClick = { if (listedSingles.isNotEmpty()) paneEntry.requestFocus() },
                        modifier = Modifier.focusProperties {
                            end = if (listedSingles.isEmpty()) FocusRequester.Cancel else paneEntry
                            if (categories.isEmpty()) down = FocusRequester.Cancel
                        },
                        resting = paneFocused && focusedKey == SINGLES_KEY
                    )
                }
                if (categories.isNotEmpty()) item {
                    ListSectionHeader(
                        title = stringResource(R.string.live_channels_categories),
                        detail = stringResource(R.string.live_channels_categories_note)
                    )
                }
                items(categories, key = { CATEGORY_PREFIX + it }) { category ->
                    val rowKey = CATEGORY_PREFIX + category
                    val size = catalog.inCategory(category).size
                    val enterable = size > 0 && category !in choice.categories
                    ListRow(
                        title = label(category),
                        subtitle = pluralStringResource(R.plurals.live_tv_scan_channels, size, numbers.format(size)),
                        trailing = RowTrailing.Switch(category in choice.categories),
                        focusRequester = requester(rowKey),
                        onFocused = { onRowFocused(rowKey) },
                        onClick = { onEdit { it.toggleCategory(category) } },
                        modifier = Modifier.focusProperties {
                            end = if (enterable) paneEntry else FocusRequester.Cancel
                            // Else Down from the last row lands on a channel beside it.
                            if (category == categories.last()) down = FocusRequester.Cancel
                        },
                        resting = paneFocused && focusedKey == rowKey
                    )
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .height(LIST_FADE)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, LIST_FADE_COLOR)))
            )
        }
        key(focusedKey) {
            when (focusedKey) {
                LIMITED_KEY -> EditablePane(focusedRow, { paneFocused = it }, foot = {}) {
                    PaneTitle(stringResource(R.string.live_channels_only), choice.limited)
                    PaneText(if (unreadable) stringResource(R.string.live_channels_unreadable, name) else limitText)
                }
                SINGLES_KEY -> {
                    EditablePane(
                        backTo = focusedRow,
                        onFocusChanged = { paneFocused = it },
                        foot = { if (listedSingles.isNotEmpty()) TickFoot(listedSingles.size, numbers) },
                        scrolls = false
                    ) {
                        PaneTitle(stringResource(R.string.live_channels_single))
                        if (listedSingles.isEmpty()) {
                            PaneText(stringResource(R.string.live_channels_single_hint))
                        } else {
                            ChannelList(paneEntry, listedSingles, key = { it.key }, paneFocused, { returnToRow(focus = true) }) { single, rowModifier ->
                                ChannelRow(
                                    name = single.name,
                                    channel = single.entry?.channel,
                                    number = single.entry?.number,
                                    ticked = single.key in choice.channels,
                                    onClick = { onEdit { it.toggleChannel(single.key, single.name) } },
                                    modifier = rowModifier
                                )
                            }
                        }
                    }
                }
                else -> {
                    val category = focusedKey.removePrefix(CATEGORY_PREFIX)
                    val on = category in choice.categories
                    val listed = remember(catalog, category) { catalog.inCategory(category) }
                    EditablePane(
                        backTo = focusedRow,
                        onFocusChanged = { paneFocused = it },
                        foot = {
                            if (on) {
                                PaneText(
                                    pluralStringResource(R.plurals.live_channels_category_on_foot, listed.size, numbers.format(listed.size)),
                                    foot = true
                                )
                            } else {
                                TickFoot(listed.size, numbers)
                            }
                        },
                        scrolls = false
                    ) {
                        PaneTitle(label(category), on)
                        PaneText(
                            if (on) {
                                stringResource(R.string.live_channels_category_on, name, label(category))
                            } else {
                                stringResource(R.string.live_channels_category_off)
                            }
                        )
                        ChannelList(paneEntry, listed, key = { it.channel.key }, paneFocused, { returnToRow(focus = true) }) { entry, rowModifier ->
                            val shown = remember(entry) { entry.channel.shownName }
                            ChannelRow(
                                name = shown,
                                channel = entry.channel,
                                number = entry.number,
                                ticked = if (on) LiveChannelCatalog.admits(choice, entry) else entry.channel.key in choice.channels,
                                // Off only: with the category on there is nothing to pick here.
                                onClick = if (on) null else ({ onEdit { it.toggleChannel(entry.channel.key, shown) } }),
                                modifier = rowModifier
                            )
                        }
                    }
                }
            }
        }
    }
}

/** A category key's label: as first written ([LiveChannelCatalog.categoryLabels]), "Other", or a category no channel has now. */
@Composable
internal fun categoryLabel(catalog: LiveChannelCatalog?): (String) -> String {
    val other = stringResource(R.string.live_tv_category_other)
    return remember(catalog, other) {
        { key -> if (key == LiveTvFilter.OTHER) other else catalog?.categoryLabels?.get(key) ?: key.replaceFirstChar(Char::uppercaseChar) }
    }
}

@Composable
private fun TickFoot(count: Int, numbers: NumberFormat) {
    PaneText(pluralStringResource(R.plurals.live_channels_tick_foot, count, numbers.format(count)), foot = true)
}

/**
 * `.cht`: a pane's channels. [entry] is on the row last focused, else on the first one in view: the pane's own exit
 * redirects focus, which `focusRestorer` does not survive. [onFocusedGone]: a channel went while it had focus
 * ([focused]: the pane does). [row] puts the modifier it gets on its row.
 */
@Composable
private fun <T> ColumnScope.ChannelList(
    entry: FocusRequester,
    channels: List<T>,
    key: (T) -> String,
    focused: Boolean,
    onFocusedGone: () -> Unit,
    row: @Composable (T, Modifier) -> Unit
) {
    val state = rememberLazyListState()
    var last by remember { mutableStateOf<IndexedValue<String>?>(null) }
    val entryIndex by remember(channels) {
        derivedStateOf {
            last?.takeIf { (index, lastKey) -> channels.getOrNull(index)?.let(key) == lastKey }?.index ?: state.firstVisibleItemIndex
        }
    }
    // Read in the composition that drops the row: once it is gone the pane's focus is too.
    val wasFocused = remember(channels) { focused }
    // Not a LaunchedEffect: the pane may be gone before a coroutine of its own runs.
    DisposableEffect(channels) {
        val lastKey = last?.value
        if (wasFocused && lastKey != null && channels.none { key(it) == lastKey }) onFocusedGone()
        onDispose { }
    }
    LazyColumn(
        state = state,
        modifier = Modifier
            .weight(1f)
            .bleed(CHANNEL_PADDING_H)
            .focusGroup(),
        verticalArrangement = Arrangement.spacedBy(CHANNEL_SPACING)
    ) {
        itemsIndexed(channels, key = { _, channel -> key(channel) }) { index, channel ->
            row(
                channel,
                Modifier
                    .then(if (index == entryIndex) Modifier.focusRequester(entry) else Modifier)
                    .onFocusChanged { if (it.isFocused) last = IndexedValue(index, key(channel)) }
            )
        }
    }
}

/** Wider than its place by [by] on each side (`margin: 0 -10px`), so the rows' text lines up with the pane's. */
private fun Modifier.bleed(by: Dp): Modifier = layout { measurable, constraints ->
    val extra = by.roundToPx()
    val width = constraints.maxWidth + 2 * extra
    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(constraints.maxWidth, placeable.height) { placeable.place(-extra, 0) }
}

/** `.chr`: tile, name, "CH 63" and the box; no tile or number for a [channel] that is gone, no focus without [onClick]. */
@Composable
private fun ChannelRow(
    name: String,
    channel: Channel?,
    number: String?,
    ticked: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier
) {
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(CHANNEL_HEIGHT)
            .clip(RoundedCornerShape(CHANNEL_RADIUS))
            .background(if (focused) NuvioPrimitives.white else Color.Transparent)
            .onFocusChanged { focused = it.isFocused }
            .then(
                if (onClick != null) {
                    Modifier.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
                } else {
                    Modifier
                }
            )
            .padding(horizontal = CHANNEL_PADDING_H),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CHANNEL_GAP)
    ) {
        if (channel != null) LiveTvChannelTile(channel = channel, size = TILE, radius = TILE_RADIUS, name = name)
        Text(
            text = name,
            style = NuvioTheme.textStyles.cardLabel.copy(fontSize = 14.sp).forContent(),
            color = if (focused) NuvioPrimitives.black else NuvioPrimitives.white,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (!number.isNullOrEmpty()) {
            Text(
                text = stringResource(R.string.live_tv_channel_number, number),
                style = NuvioTheme.textStyles.caption,
                color = if (focused) NUMBER_FOCUSED else NuvioTheme.marquee.onImage3,
                maxLines = 1
            )
        }
        TickBox(ticked, focused)
    }
}

/** `.bx`: outlined, or filled with a check while [ticked]; inverted on the [focused] (white) row. */
@Composable
private fun TickBox(ticked: Boolean, focused: Boolean) {
    val shape = RoundedCornerShape(BOX_RADIUS)
    Box(
        modifier = Modifier
            .size(BOX)
            .then(
                if (ticked) {
                    Modifier.background(if (focused) NuvioPrimitives.black else NuvioPrimitives.white, shape)
                } else {
                    Modifier.border(BOX_EDGE, if (focused) BOX_EDGE_FOCUSED else BOX_EDGE_COLOR, shape)
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        if (ticked) {
            Icon(
                Icons.Filled.Check,
                contentDescription = null,
                tint = if (focused) NuvioPrimitives.white else NuvioPrimitives.black,
                modifier = Modifier.size(BOX_CHECK)
            )
        }
    }
}
