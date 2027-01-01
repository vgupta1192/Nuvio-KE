package com.nuvio.tv.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.outlined.Info
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.player.PlayerEvent
import com.nuvio.tv.core.player.OUTLINE_WIDTH_MAX
import com.nuvio.tv.core.player.OUTLINE_WIDTH_MIN
import com.nuvio.tv.core.player.PlayerSubtitleUtils
import com.nuvio.tv.core.player.TrackInfo
import com.nuvio.tv.core.player.UserSubtitleTypefaces
import com.nuvio.tv.core.player.SubtitleHoldNotice
import com.nuvio.tv.core.player.addonSubtitleKey
import com.nuvio.tv.data.local.BuiltInSubtitleFont
import com.nuvio.tv.data.local.SUBTITLE_LANGUAGE_FORCED
import com.nuvio.tv.data.local.SubtitleBoxCorners
import com.nuvio.tv.data.local.SubtitleEdgeStyle
import com.nuvio.tv.data.local.SubtitleStylePreset
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.data.local.UserSubtitleFont
import com.nuvio.tv.data.mapper.dropFileExtension
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.ui.components.PanelActionRow
import com.nuvio.tv.ui.components.PanelAdjustRow
import com.nuvio.tv.ui.components.PanelColorDots
import com.nuvio.tv.ui.components.PanelSegments
import com.nuvio.tv.ui.components.PanelStepperRow
import com.nuvio.tv.ui.components.PanelToggle
import com.nuvio.tv.ui.components.PlayerPanelRow
import com.nuvio.tv.ui.screens.settings.SUBTITLE_MIN_OPACITY
import com.nuvio.tv.ui.screens.settings.SubtitleColorTarget
import com.nuvio.tv.ui.screens.settings.subtitleFontChoice
import com.nuvio.tv.ui.screens.settings.subtitleFontLabel
import com.nuvio.tv.ui.screens.settings.subtitleColorWithOpacity
import com.nuvio.tv.ui.screens.settings.subtitleOpacityPercent
import com.nuvio.tv.ui.screens.settings.subtitlePickSwatch
import com.nuvio.tv.ui.screens.settings.subtitleSwatchFor
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlin.math.roundToInt

private const val SubtitleOffLanguageKey = "__off__"
private const val SubtitleUnknownLanguageKey = "__unknown__"

/** Font size, opacity and bottom offset steps (the store clamps size 50..200, offset -20..50). */
private const val SubtitleSizeStepPercent = 10
private const val SubtitleOpacityStepPercent = 10
private const val SubtitleOffsetStep = 5

private val OverlayTextColors = listOf(
    Color.White,
    Color(0xFFD9D9D9),
    // Settings' Yellow, the High contrast preset's text, so that preset's dot rings (Spec 172 S2 review).
    Color(SubtitleColorTarget.TEXT.swatches.first { it.name == R.string.sub_colour_yellow }.argb),
    Color(0xFF00E5FF),
    Color(0xFFFF5C5C),
    Color(0xFF00FF88)
)

private val OverlayOutlineColors = listOf(
    Color.Black,
    Color.White,
    Color(0xFF00E5FF),
    Color(0xFFFF5C5C)
)

/**
 * Subtitles panel (approved sandbox `u6-player-panels-marquee` stages 6-7): the compact panel
 * bottom-end over clear video (Spec 25 Q1), eyebrow, the "Subtitle Style" / "Back to tracks"
 * action row, "Second subtitle" and "Send from your phone" (Spec 222 X3-11, X3-09), then the track rows (None first, then
 * the phone's file, the source at the row end), the style view, the second subtitle's page or the page to scan.
 */
@Composable
internal fun SubtitleSelectionOverlay(
    visible: Boolean,
    internalTracks: List<TrackInfo>,
    selectedInternalIndex: Int,
    addonSubtitles: List<Subtitle>,
    selectedAddonSubtitle: Subtitle?,
    subtitleStyle: SubtitleStyleSettings,
    /** Spec 62 H2c: HDR output with the HDR style on; [subtitleStyle] then carries the HDR text colour. */
    isEditingHdrStyle: Boolean,
    subtitleDelayMs: Int,
    installedSubtitleAddonOrder: List<String>,
    isLoadingAddons: Boolean,
    useLibass: Boolean,
    isUsingMpv: Boolean,
    playingFileName: String?,
    accent: () -> Color,
    onInternalTrackSelected: (Int) -> Unit,
    onAddonSubtitleSelected: (Subtitle) -> Unit,
    onDisableSubtitles: () -> Unit,
    onEvent: (PlayerEvent) -> Unit,
    modifier: Modifier = Modifier,
    /** Spec 97 X6 H3: addon subtitles show no source name ("Built in" stays). */
    hideSourceNames: Boolean = false,
    /** Spec 108: addonSubtitleKey AutoSync retimed (PlayerUiState.autoSyncedSubtitleKey); its selected row gets the chip. */
    autoSyncedSubtitleKey: String? = null,
    /** Spec 172 S3: the phone-sent fonts (Spec 132) the Font row steps through after the built-ins; null until read. */
    userSubtitleFonts: List<UserSubtitleFont>? = null,
    /** Spec 222 X3-11: the second subtitle, and which of [addonSubtitles] can be it beside the main one. */
    secondSubtitle: Subtitle? = null,
    canBeSecondSubtitle: (Subtitle) -> Boolean = { true },
    /** Spec 222 X3-09: the file sent from a phone for this video, and the page to send one ([PhoneSubtitlePage]). */
    phoneSubtitle: Subtitle? = null,
    phoneSubtitleArrivals: Int = 0,
    phonePageOpen: Boolean = false,
    phonePageUrl: String? = null,
    onPhonePage: (open: Boolean) -> Unit = {},
    /** The player has listed the file's tracks: until then an empty list does not mean there are none. */
    tracksListed: Boolean = true
) {
    val noneLabel = stringResource(R.string.subtitle_none)
    val unknownLabel = stringResource(R.string.subtitle_language_unknown)
    val builtInLabel = stringResource(R.string.subtitle_built_in)
    val forcedLabel = stringResource(R.string.sub_forced_lang)
    val defaultLabel = stringResource(R.string.subtitle_track_default)
    val sdhLabel = stringResource(R.string.subtitle_track_sdh)
    val matchesFileLabel = stringResource(R.string.subtitle_matches_file)
    val autoSyncedChip: @Composable (Boolean) -> Unit = { focused -> AutoSyncedChip(focused) }

    // Session snapshots: the open panel works from the state at open time, like the
    // three-rail predecessor, so mid-session addon arrivals don't reshuffle focus.
    // Taken again when the built-in tracks first arrive: the panel can open before the player has listed them. Only
    // then: a rebuild empties the list for a moment under an open panel.
    val internalTracksCame = remember(visible) { booleanArrayOf(false) }
    if (internalTracks.isNotEmpty()) internalTracksCame[0] = true
    val hasInternalTracks = internalTracksCame[0]
    val sessionInternalTracks = remember(visible, hasInternalTracks) { internalTracks.map(TrackInfo::copy) }
    // Live keys (0.8.3): addon subtitles now arrive progressively (sidecar
    // pipeline), so the snapshot re-takes when the list grows; the selection id
    // and open-time scroll position stay frozen so focus does not reshuffle.
    // The selected one always has its row: a hold can bring back a subtitle this stream's list does not hold (Spec 222).
    val sessionSelectedAddon = remember(visible) { selectedAddonSubtitle }
    val sessionAddonSubtitles = remember(visible, addonSubtitles) {
        val unlisted = sessionSelectedAddon?.takeIf { selected ->
            !selected.isFromPhone && addonSubtitles.none { addonSubtitleOptionId(it) == addonSubtitleOptionId(selected) }
        }
        (addonSubtitles + listOfNotNull(unlisted)).map(Subtitle::copy)
    }
    val sessionInstalledOrder = remember(visible) { installedSubtitleAddonOrder.toList() }
    val sessionSelectedOptionId = remember(visible, hasInternalTracks) {
        selectedSubtitleOptionId(
            internalTracks = sessionInternalTracks,
            selectedInternalIndex = selectedInternalIndex,
            selectedAddonSubtitle = selectedAddonSubtitle
        )
    }
    // Flat track list: every language's options concatenated in the language order the
    // rail builder already encodes (preferred languages first, showOnlyPreferredLanguages
    // honoured, alphabetical within). The drill-down rails are gone (finding #3); the
    // language ordering machinery is reused as the flat sort. Recomputes on progressive
    // addon arrival (0.8.3 sidecar pipeline) via the sessionAddonSubtitles key.
    fun options(tracks: List<TrackInfo>, addons: List<Subtitle>, currentLanguageKey: String): List<SubtitleOptionRailItem> {
        val languageItems = buildSubtitleLanguageRailItems(
            internalTracks = tracks,
            addonSubtitles = addons,
            preferredLanguage = subtitleStyle.preferredLanguage,
            secondaryPreferredLanguage = subtitleStyle.secondaryPreferredLanguage,
            showOnlyPreferredLanguages = subtitleStyle.showOnlyPreferredLanguages,
            currentLanguageKey = currentLanguageKey,
            unknownLabel = unknownLabel
        )
        return languageItems
            .flatMap { language ->
                buildSubtitleOptionRailItems(
                    selectedLanguageKey = language.key,
                    internalTracks = tracks,
                    addonSubtitles = addons,
                    installedAddonOrder = sessionInstalledOrder,
                    builtInLabel = builtInLabel,
                    forcedLabel = forcedLabel,
                    defaultLabel = defaultLabel,
                    sdhLabel = sdhLabel,
                    unknownLabel = unknownLabel,
                    playingFileName = playingFileName,
                    hideSourceNames = hideSourceNames
                ).map { item ->
                    item.copy(title = flatSubtitleTitle(language.label, language.key, item.title))
                }
            }
            // One file listed under two languages is one row, in the first of them: the id is the list's key.
            .distinctBy { it.id }
    }
    val phoneLabel = stringResource(R.string.sub_phone_row)
    val phoneOption = phoneSubtitle?.let {
        SubtitleOptionRailItem(
            id = addonSubtitleOptionId(it),
            kind = SubtitleOptionKind.ADDON,
            title = phoneLabel,
            sourceLabel = "",
            meta = it.releaseName,
            addonSubtitle = it
        )
    }
    val flatOptions = remember(visible, sessionInternalTracks, sessionAddonSubtitles, hideSourceNames, phoneOption) {
        listOfNotNull(phoneOption) + options(
            sessionInternalTracks,
            sessionAddonSubtitles,
            selectedSubtitleLanguageKey(
                internalTracks = sessionInternalTracks,
                selectedInternalIndex = selectedInternalIndex,
                selectedAddonSubtitle = selectedAddonSubtitle
            )
        )
    }

    var ownPage by remember(visible) { mutableStateOf(SubtitlePanelPage.TRACKS) }
    val page = if (phonePageOpen) SubtitlePanelPage.PHONE else ownPage
    // A file that arrives while the panel is open is picked as it lands; mpv names it as selected only once it has loaded.
    val arrivalsTicked = remember(visible) { intArrayOf(phoneSubtitleArrivals) }
    var currentSelectedOptionId by remember(visible, phoneSubtitleArrivals, hasInternalTracks) {
        val arrived = phoneSubtitleArrivals != arrivalsTicked[0]
        arrivalsTicked[0] = phoneSubtitleArrivals
        mutableStateOf(if (arrived) phoneOption?.id else sessionSelectedOptionId)
    }
    val isSelectedSubtitleAss = remember(
        flatOptions,
        currentSelectedOptionId,
        sessionInternalTracks,
        selectedInternalIndex,
        selectedAddonSubtitle
    ) {
        val selectedOption = flatOptions.firstOrNull { it.id == currentSelectedOptionId }
        when (selectedOption?.kind) {
            SubtitleOptionKind.INTERNAL -> {
                val track = selectedOption.internalTrackIndex?.let { sessionInternalTracks.getOrNull(it) }
                PlayerSubtitleUtils.isAssOrSsaTrack(track?.codec, track?.name)
            }
            SubtitleOptionKind.ADDON -> PlayerSubtitleUtils.isAssOrSsaUrl(selectedOption.addonSubtitle?.url)
            // Subtitles off in-panel: fall back to live state.
            null -> PlayerSubtitleUtils.isSelectedSubtitleAssOrSsa(
                selectedAddonSubtitle,
                sessionInternalTracks.getOrNull(selectedInternalIndex)
            )
        }
    }
    // Upstream 0.9.0: style controls are disabled while an ASS/SSA track is selected
    // under libass or MPV (they render the embedded styling themselves).
    // The phone's file never goes through libass (canAttachAddonSubtitleViaSidecar).
    val phoneSelected = phoneOption != null && currentSelectedOptionId == phoneOption.id
    val drawnByLibass = useLibass && !phoneSelected
    val isStyleDisabledByLibass = isSelectedSubtitleAss && (drawnByLibass || isUsingMpv)
    // Without libass, Media3 draws the file's own sizes and colours (exoSubtitleLook).
    val isOwnSsaStyle = isSelectedSubtitleAss && !drawnByLibass && !isUsingMpv
    val listFocusRequester = remember { FocusRequester() }
    val delayFocusRequester = remember { FocusRequester() }
    val phoneBackFocusRequester = remember { FocusRequester() }
    // Back from the phone's page the focus goes to the selected row, so the list opens on it again.
    val listState = remember(visible, phoneSubtitleArrivals, hasInternalTracks, phonePageOpen) {
        val selectedIndex = flatOptions.indexOfFirst { it.id == currentSelectedOptionId }
        // The first row leaves None in view above it.
        LazyListState(firstVisibleItemIndex = if (selectedIndex <= 0) 0 else selectedIndex + 1)
    }

    LaunchedEffect(visible, page, hasInternalTracks, phoneSubtitleArrivals) {
        if (!visible) return@LaunchedEffect
        kotlinx.coroutines.delay(120)
        val target = when (page) {
            SubtitlePanelPage.STYLE -> delayFocusRequester
            SubtitlePanelPage.PHONE -> phoneBackFocusRequester
            SubtitlePanelPage.TRACKS, SubtitlePanelPage.SECOND -> listFocusRequester
        }
        runCatching { target.requestFocus() }
    }

    PlayerCompactPanel(
        visible = visible,
        title = stringResource(
            when (page) {
                SubtitlePanelPage.SECOND -> R.string.subtitle_second
                SubtitlePanelPage.PHONE -> R.string.sub_phone_send
                SubtitlePanelPage.TRACKS, SubtitlePanelPage.STYLE -> R.string.subtitle_dialog_title
            }
        ),
        modifier = modifier
    ) {
        if (page == SubtitlePanelPage.PHONE) {
            PhoneSubtitleScanPage(phonePageUrl, phoneBackFocusRequester, onBack = { onPhonePage(false) })
            return@PlayerCompactPanel
        }

        PanelActionRow(
            label = stringResource(
                if (page == SubtitlePanelPage.TRACKS) R.string.subtitle_style_title else R.string.panel_back_to_tracks
            ),
            icon = if (page == SubtitlePanelPage.TRACKS) Icons.Default.TextFields else Icons.AutoMirrored.Filled.ArrowBack,
            onClick = {
                ownPage = if (page == SubtitlePanelPage.TRACKS) SubtitlePanelPage.STYLE else SubtitlePanelPage.TRACKS
            }
        )

        Spacer(modifier = Modifier.height(NuvioTheme.spacing.sm))

        if (page == SubtitlePanelPage.TRACKS) {
            SecondSubtitleButton(
                value = secondSubtitle?.let { if (it.isFromPhone) phoneLabel else subtitleLanguageLabel(normalizeOverlayLanguageKey(it.lang), unknownLabel) }
                    ?: stringResource(R.string.subtitle_style_off),
                unavailable = when {
                    isUsingMpv -> stringResource(R.string.subtitle_second_not_mpv)
                    // The live choice: the automatic pick can land while the panel is open.
                    selectedAddonSubtitle == null && selectedInternalIndex < 0 ->
                        stringResource(R.string.subtitle_second_needs_main)
                    else -> null
                },
                onClick = { ownPage = SubtitlePanelPage.SECOND }
            )
            Spacer(modifier = Modifier.height(NuvioTheme.spacing.sm))
            PanelActionRow(
                label = stringResource(R.string.sub_phone_send),
                icon = Icons.Default.PhoneAndroid,
                onClick = { onPhonePage(true) }
            )
            Spacer(modifier = Modifier.height(NuvioTheme.spacing.sm))
        }

        if (page == SubtitlePanelPage.SECOND) {
            val secondOptions = remember(sessionAddonSubtitles, selectedAddonSubtitle, hideSourceNames, phoneOption) {
                listOfNotNull(phoneOption?.takeIf { it.addonSubtitle?.let(canBeSecondSubtitle) == true }) + options(
                    emptyList(),
                    sessionAddonSubtitles.filter(canBeSecondSubtitle),
                    normalizeOverlayLanguageKey(secondSubtitle?.lang)
                )
            }
            SecondSubtitleList(
                options = secondOptions,
                selectedId = secondSubtitle?.let(::addonSubtitleOptionId),
                isLoadingAddons = isLoadingAddons,
                selectedFocusRequester = listFocusRequester,
                matchesFileLabel = matchesFileLabel,
                accent = accent,
                onSelect = { onEvent(PlayerEvent.OnSelectSecondSubtitle(it)) }
            )
        } else if (page == SubtitlePanelPage.STYLE) {
            SubtitleStyleContent(
                subtitleStyle = subtitleStyle,
                isEditingHdrStyle = isEditingHdrStyle,
                subtitleDelayMs = subtitleDelayMs,
                delayFocusRequester = delayFocusRequester,
                onEvent = onEvent,
                isStyleDisabledByLibass = isStyleDisabledByLibass,
                isOwnSsaStyle = isOwnSsaStyle,
                isUsingMpv = isUsingMpv,
                userSubtitleFonts = userSubtitleFonts
            )
        } else {
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(top = NuvioTheme.spacing.sm, bottom = NuvioTheme.spacing.sm),
                modifier = Modifier
                    .heightIn(max = 500.dp)
                    .fillMaxWidth()
            ) {
                item(key = "subtitle_off") {
                    PlayerPanelRow(
                        title = noneLabel,
                        // Spec 222 X3-08: how people learn the hold; only where there is something to switch.
                        subtitle = stringResource(R.string.subtitle_none_hold_hint).takeIf { flatOptions.isNotEmpty() },
                        selected = currentSelectedOptionId == null,
                        onClick = {
                            currentSelectedOptionId = null
                            onDisableSubtitles()
                        },
                        focusRequester = if (currentSelectedOptionId == null) listFocusRequester else null
                    )
                }
                if (flatOptions.isEmpty() && isLoadingAddons) {
                    item(key = "subtitle_loading") { SubtitlesLoadingLine() }
                } else if (flatOptions.isEmpty() && tracksListed) {
                    item(key = "subtitle_none_found") {
                        Text(
                            text = stringResource(R.string.sub_none_found),
                            style = MaterialTheme.typography.bodySmall,
                            color = NuvioTheme.marquee.onImage2,
                            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 2.dp)
                        )
                    }
                }
                items(items = flatOptions, key = { it.id }) { item ->
                    PlayerPanelRow(
                        title = item.title,
                        titleIsContent = true,
                        titleEnd = item.sourceLabel,
                        subtitle = item.meta,
                        titleTag = item.tag,
                        subtitleMark = matchesFileLabel.takeIf { item.matchesFile },
                        markColor = accent,
                        markLeading = true,
                        selected = item.id == currentSelectedOptionId,
                        // Null guard: an internal row's null key must not match a null autoSyncedSubtitleKey.
                        subtitleTrailing = if (
                            item.id == currentSelectedOptionId &&
                            autoSyncedSubtitleKey != null &&
                            item.addonSubtitle?.let(::addonSubtitleKey) == autoSyncedSubtitleKey
                        ) autoSyncedChip else null,
                        onClick = {
                            when (item.kind) {
                                SubtitleOptionKind.INTERNAL -> item.internalTrackIndex?.let { trackIndex ->
                                    currentSelectedOptionId = item.id
                                    onInternalTrackSelected(trackIndex)
                                }
                                SubtitleOptionKind.ADDON -> item.addonSubtitle?.let { subtitle ->
                                    currentSelectedOptionId = item.id
                                    onAddonSubtitleSelected(subtitle)
                                }
                            }
                        },
                        focusRequester = if (item.id == currentSelectedOptionId) listFocusRequester else null
                    )
                }
            }
        }
    }
}

private enum class SubtitlePanelPage { TRACKS, STYLE, SECOND, PHONE }

/** Spec 222 X3-11 (stage two-pick): Off, then what can be the second subtitle; a pick shows at once and the page stays. */
@Composable
private fun SecondSubtitleList(
    options: List<SubtitleOptionRailItem>,
    selectedId: String?,
    isLoadingAddons: Boolean,
    selectedFocusRequester: FocusRequester,
    matchesFileLabel: String,
    accent: () -> Color,
    onSelect: (Subtitle?) -> Unit
) {
    val selectedIndex = options.indexOfFirst { it.id == selectedId }
    val listState = remember { LazyListState(firstVisibleItemIndex = selectedIndex + 1) }
    LazyColumn(
        state = listState,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = PaddingValues(top = NuvioTheme.spacing.sm, bottom = NuvioTheme.spacing.sm),
        modifier = Modifier
            .heightIn(max = 500.dp)
            .fillMaxWidth()
    ) {
        item(key = "second_off") {
            PlayerPanelRow(
                title = stringResource(R.string.subtitle_style_off),
                selected = selectedIndex < 0,
                onClick = { onSelect(null) },
                focusRequester = selectedFocusRequester.takeIf { selectedIndex < 0 }
            )
        }
        if (options.isEmpty() && isLoadingAddons) {
            item(key = "second_loading") { SubtitlesLoadingLine() }
        }
        items(items = options, key = { it.id }) { item ->
            PlayerPanelRow(
                title = item.title,
                titleIsContent = true,
                titleEnd = item.sourceLabel,
                subtitle = item.meta,
                titleTag = item.tag,
                subtitleMark = matchesFileLabel.takeIf { item.matchesFile },
                markColor = accent,
                markLeading = true,
                selected = item.id == selectedId,
                onClick = { onSelect(item.addonSubtitle) },
                focusRequester = selectedFocusRequester.takeIf { item.id == selectedId }
            )
        }
        item(key = "second_note") {
            Text(
                text = stringResource(R.string.subtitle_second_note),
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.marquee.onImage2,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 2.dp)
            )
        }
    }
}

@Composable
private fun SubtitlesLoadingLine() {
    Text(
        text = stringResource(R.string.subtitle_loading_addon),
        style = NuvioTheme.textStyles.meta,
        color = NuvioTheme.marquee.onImage3,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
    )
}

/**
 * Spec 108 D4 (sandbox spec-108-autosync stage 3): "Auto synced", sync icon + label in a glass pill;
 * black on black 8 % on the [focused] white row.
 */
@Composable
private fun AutoSyncedChip(focused: Boolean) {
    val content = if (focused) Color.Black.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.9f)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(if (focused) Color.Black.copy(alpha = 0.08f) else NuvioTheme.marquee.glassFill)
            .padding(start = 6.dp, end = 8.dp, top = 1.dp, bottom = 1.dp)
    ) {
        Icon(
            imageVector = Icons.Default.Sync,
            contentDescription = null,
            tint = content,
            modifier = Modifier.size(12.dp)
        )
        Text(
            text = stringResource(R.string.autosync_label_synced),
            // 14 sp line + 1 dp padding = the 16 sp subtitle line, so the row keeps its height when the chip lands.
            style = NuvioTheme.textStyles.caption.copy(fontSize = 11.sp, lineHeight = 14.sp),
            color = content,
            maxLines = 1
        )
    }
}

/**
 * Style view (stage 7), one control per line: Delay (opens the delay strip), Preset (Spec 172 S2), Font Size,
 * Font (Spec 172 S3), Bold, Text Color, Text Opacity, Background with its Opacity line (Spec 172 S3), Corners (Spec 213), Text edge
 * (outline colours on its line, the edge segments under it), Width (outline, Spec 172 S4), Bottom Offset, Reset
 * Defaults. A control that does not apply dims and leaves focus (Reset dims to
 * PanelActionRow's own .45). [isEditingHdrStyle] (Spec 62 H2c, sandbox spec-62-h2-hdr-subtitles
 * stage 5): Text Color and Text Opacity read "(HDR)" and set the HDR colour, and Brightness (HDR)
 * follows Text Opacity; the rest stays shared.
 */
@Composable
private fun SubtitleStyleContent(
    subtitleStyle: SubtitleStyleSettings,
    isEditingHdrStyle: Boolean,
    subtitleDelayMs: Int,
    delayFocusRequester: FocusRequester,
    onEvent: (PlayerEvent) -> Unit,
    isStyleDisabledByLibass: Boolean,
    isOwnSsaStyle: Boolean,
    isUsingMpv: Boolean,
    userSubtitleFonts: List<UserSubtitleFont>?
) {
    // Upstream 0.9.0 (68e943f77/e96a94748): libass and MPV render ASS/SSA styling themselves,
    // so every style control is inert for those tracks.
    // Fork divergence: Delay stays active: it is timing, not styling, and works under
    // libass/MPV (SubtitleOffsetRenderer / mpv sub-delay); upstream gates it, which orphans the
    // delay strip's only entry point for ASS tracks.
    val styleEnabled = !isStyleDisabledByLibass
    // SSA without libass: the file's sizes and colours win, so those controls go inert too.
    val sizeColorEnabled = styleEnabled && !isOwnSsaStyle
    val textOpacity = textOpacityPercent(subtitleStyle.textColor)
    val edgeStyles = SubtitleEdgeStyle.entries
    val sizeMinus = remember { FocusRequester() }
    val sizePlus = remember { FocusRequester() }
    val opacityMinus = remember { FocusRequester() }
    val opacityPlus = remember { FocusRequester() }
    val brightnessMinus = remember { FocusRequester() }
    val brightnessPlus = remember { FocusRequester() }
    val offsetMinus = remember { FocusRequester() }
    val offsetPlus = remember { FocusRequester() }
    val fontPrevious = remember { FocusRequester() }
    val fontNext = remember { FocusRequester() }
    val backgroundMinus = remember { FocusRequester() }
    val backgroundPlus = remember { FocusRequester() }
    val outlineMinus = remember { FocusRequester() }
    val outlinePlus = remember { FocusRequester() }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
    ) {
        SubtitleDelayRow(
            value = formatSubtitleDelay(subtitleDelayMs),
            focusRequester = delayFocusRequester,
            onClick = { onEvent(PlayerEvent.OnShowSubtitleDelayOverlay) }
        )
        if (isOwnSsaStyle) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .background(NuvioTheme.marquee.playerPanel.segmentFill, RoundedCornerShape(NuvioTheme.radii.md))
                    .padding(horizontal = NuvioTheme.spacing.md, vertical = NuvioTheme.spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
            ) {
                Icon(
                    imageVector = Icons.Default.Info,
                    contentDescription = null,
                    tint = NuvioTheme.marquee.onImage2,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = stringResource(R.string.subtitle_ssa_own_style),
                    style = NuvioTheme.textStyles.panelHelper,
                    color = NuvioTheme.marquee.onImage2
                )
            }
        }
        // Spec 172 S2 (stage player): one press sets a whole look; marks the preset the style still matches.
        // Presets leave the HDR style alone, so the view editing it offers none (its colour would never match).
        val presets = SubtitleStylePreset.entries
        PanelAdjustRow(
            label = stringResource(R.string.sub_preset),
            helper = stringResource(R.string.sub_preset_not_hdr).takeIf { isEditingHdrStyle },
            below = {
                PanelSegments(
                    options = presets.map { subtitlePresetLabel(it) },
                    selectedIndex = if (isEditingHdrStyle) -1 else presets.indexOf(SubtitleStylePreset.matching(subtitleStyle)),
                    enabled = sizeColorEnabled && !isEditingHdrStyle,
                    onSelect = { onEvent(PlayerEvent.OnSetSubtitlePreset(presets[it])) }
                )
            }
        ) {}
        PanelStepperRow(
            label = stringResource(R.string.subtitle_style_font_size),
            value = "${subtitleStyle.size}%",
            enabled = sizeColorEnabled,
            canDecrease = true,
            canIncrease = true,
            minusFocusRequester = sizeMinus,
            plusFocusRequester = sizePlus,
            onDecrease = { onEvent(PlayerEvent.OnSetSubtitleSize(subtitleStyle.size - SubtitleSizeStepPercent)) },
            onIncrease = { onEvent(PlayerEvent.OnSetSubtitleSize(subtitleStyle.size + SubtitleSizeStepPercent)) }
        )
        SubtitleFontStepper(
            subtitleStyle = subtitleStyle,
            userSubtitleFonts = userSubtitleFonts,
            enabled = styleEnabled,
            isUsingMpv = isUsingMpv,
            previousFocusRequester = fontPrevious,
            nextFocusRequester = fontNext,
            onEvent = onEvent
        )
        PanelAdjustRow(label = stringResource(R.string.subtitle_style_bold)) {
            PanelToggle(
                text = stringResource(
                    if (subtitleStyle.bold) R.string.subtitle_style_on else R.string.subtitle_style_off
                ),
                enabled = styleEnabled,
                onClick = { onEvent(PlayerEvent.OnSetSubtitleBold(!subtitleStyle.bold)) }
            )
        }
        PanelAdjustRow(
            label = stringResource(
                if (isEditingHdrStyle) R.string.subtitle_style_text_color_hdr else R.string.subtitle_style_text_color
            )
        ) {
            PanelColorDots(
                colors = OverlayTextColors,
                selectedArgb = subtitleStyle.textColor,
                enabled = sizeColorEnabled,
                onSelect = { onEvent(PlayerEvent.OnSetSubtitleTextColor(it, hdr = isEditingHdrStyle)) }
            )
        }
        PanelStepperRow(
            label = stringResource(
                if (isEditingHdrStyle) R.string.subtitle_style_text_opacity_hdr else R.string.subtitle_style_text_opacity
            ),
            value = "$textOpacity%",
            enabled = sizeColorEnabled,
            canDecrease = true,
            canIncrease = true,
            minusFocusRequester = opacityMinus,
            plusFocusRequester = opacityPlus,
            onDecrease = {
                onEvent(
                    PlayerEvent.OnSetSubtitleTextColor(
                        stepTextOpacity(subtitleStyle.textColor, -SubtitleOpacityStepPercent),
                        hdr = isEditingHdrStyle
                    )
                )
            },
            onIncrease = {
                onEvent(
                    PlayerEvent.OnSetSubtitleTextColor(
                        stepTextOpacity(subtitleStyle.textColor, SubtitleOpacityStepPercent),
                        hdr = isEditingHdrStyle
                    )
                )
            }
        )
        if (isEditingHdrStyle) {
            val brightness = subtitleStyle.hdrBrightnessPercent
            PanelStepperRow(
                label = stringResource(R.string.subtitle_style_brightness_hdr),
                value = "$brightness%",
                enabled = sizeColorEnabled,
                canDecrease = brightness > SubtitleStyleSettings.HDR_BRIGHTNESS_MIN,
                canIncrease = brightness < SubtitleStyleSettings.HDR_BRIGHTNESS_MAX,
                minusFocusRequester = brightnessMinus,
                plusFocusRequester = brightnessPlus,
                // A stepper at its limit leaves focus (PanelStepperRow): hand it to the other one first.
                // No canIncrease/canDecrease guard (unlike AudioSelectionOverlay): the store snaps the
                // value to 10 % steps in MIN..MAX, so the opposite stepper is always enabled here.
                onDecrease = {
                    val next = brightness - SubtitleStyleSettings.HDR_BRIGHTNESS_STEP
                    if (next <= SubtitleStyleSettings.HDR_BRIGHTNESS_MIN) runCatching { brightnessPlus.requestFocus() }
                    onEvent(PlayerEvent.OnSetSubtitleHdrBrightness(next))
                },
                onIncrease = {
                    val next = brightness + SubtitleStyleSettings.HDR_BRIGHTNESS_STEP
                    if (next >= SubtitleStyleSettings.HDR_BRIGHTNESS_MAX) runCatching { brightnessMinus.requestFocus() }
                    onEvent(PlayerEvent.OnSetSubtitleHdrBrightness(next))
                }
            )
        }
        SubtitleBackgroundRows(
            backgroundColor = subtitleStyle.backgroundColor,
            enabled = sizeColorEnabled,
            minusFocusRequester = backgroundMinus,
            plusFocusRequester = backgroundPlus,
            onEvent = onEvent
        )
        SubtitleCornersRow(
            subtitleStyle = subtitleStyle,
            styleEnabled = styleEnabled,
            isOwnSsaStyle = isOwnSsaStyle,
            isUsingMpv = isUsingMpv,
            onEvent = onEvent
        )
        PanelAdjustRow(
            label = stringResource(R.string.subtitle_edge_style),
            below = {
                PanelSegments(
                    options = edgeStyles.map { subtitleEdgeLabel(it) },
                    selectedIndex = edgeStyles.indexOf(subtitleStyle.edgeStyle),
                    enabled = styleEnabled,
                    onSelect = { onEvent(PlayerEvent.OnSetSubtitleEdgeStyle(edgeStyles[it])) }
                )
            }
        ) {
            // Outline colour applies to Outline only; dimmed and inert otherwise.
            PanelColorDots(
                colors = OverlayOutlineColors,
                selectedArgb = subtitleStyle.outlineColor,
                small = true,
                enabled = styleEnabled && subtitleStyle.edgeStyle == SubtitleEdgeStyle.OUTLINE,
                onSelect = { onEvent(PlayerEvent.OnSetSubtitleOutlineColor(it)) }
            )
        }
        // Spec 172 S4 (D6, stage player-outline): the outline width under the edge chips, dimmed unless Outline.
        // mpv redraws at once; ExoPlayer from the next cue (embedded tracks) or tick (addon subtitles).
        val outlineWidth = subtitleStyle.outlineWidth.coerceIn(OUTLINE_WIDTH_MIN, OUTLINE_WIDTH_MAX)
        fun stepOutline(delta: Int, other: FocusRequester) =
            stepHandingFocusAtEnds(outlineWidth + delta, OUTLINE_WIDTH_MIN, OUTLINE_WIDTH_MAX, other) {
                onEvent(PlayerEvent.OnSetSubtitleOutlineWidth(it))
            }
        PanelStepperRow(
            label = stringResource(R.string.subtitle_style_outline_width),
            value = outlineWidth.toString(),
            enabled = styleEnabled && subtitleStyle.edgeStyle == SubtitleEdgeStyle.OUTLINE,
            canDecrease = outlineWidth > OUTLINE_WIDTH_MIN,
            canIncrease = outlineWidth < OUTLINE_WIDTH_MAX,
            minusFocusRequester = outlineMinus,
            plusFocusRequester = outlinePlus,
            onDecrease = { stepOutline(-1, outlinePlus) },
            onIncrease = { stepOutline(1, outlineMinus) }
        )
        PanelStepperRow(
            label = stringResource(R.string.subtitle_style_bottom_offset),
            value = subtitleStyle.verticalOffset.toString(),
            enabled = styleEnabled,
            canDecrease = true,
            canIncrease = true,
            minusFocusRequester = offsetMinus,
            plusFocusRequester = offsetPlus,
            onDecrease = {
                onEvent(PlayerEvent.OnSetSubtitleVerticalOffset(subtitleStyle.verticalOffset - SubtitleOffsetStep))
            },
            onIncrease = {
                onEvent(PlayerEvent.OnSetSubtitleVerticalOffset(subtitleStyle.verticalOffset + SubtitleOffsetStep))
            }
        )
        PanelActionRow(
            label = stringResource(R.string.subtitle_reset_defaults),
            enabled = styleEnabled,
            onClick = { onEvent(PlayerEvent.OnResetSubtitleDefaults(hdr = isEditingHdrStyle)) },
            modifier = Modifier
                .padding(top = NuvioTheme.marquee.playerPanel.actionTop)
                .focusProperties { canFocus = styleEnabled }
        )
    }
}

/** One Font row step (Spec 172 S3): [id] null = Default; [name] what the row shows (null = Default); [family] for mpv. */
internal data class SubtitleFontStep(val id: String?, val name: String?, val family: String?)

/** The Font row's order (sandbox spec-172-subtitle-style stage player): Default, the built-ins, then the user's fonts. */
internal fun subtitleFontSteps(userFonts: List<UserSubtitleFont>?): List<SubtitleFontStep> =
    listOf(SubtitleFontStep(null, null, null)) +
        BuiltInSubtitleFont.entries.map { SubtitleFontStep(it.id, it.label, it.family) } +
        userFonts.orEmpty().map { SubtitleFontStep(it.id, it.family, it.family) }

/**
 * Spec 172 S3 Font row (stages player, player-mpv): ‹ name ›, the name drawn in its font. Steps stop at the
 * ends (focus moves to the other arrow there). A stored font not on the list (a removed file, or the fonts not read
 * yet) reads as Settings shows it and steps from Default. ExoPlayer redraws at once; mpv loads fonts only when a
 * video starts (Spec 132 D2), which the line under the row says.
 */
@Composable
private fun SubtitleFontStepper(
    subtitleStyle: SubtitleStyleSettings,
    userSubtitleFonts: List<UserSubtitleFont>?,
    enabled: Boolean,
    isUsingMpv: Boolean,
    previousFocusRequester: FocusRequester,
    nextFocusRequester: FocusRequester,
    onEvent: (PlayerEvent) -> Unit
) {
    val context = LocalContext.current
    val steps = remember(userSubtitleFonts) { subtitleFontSteps(userSubtitleFonts) }
    val index = steps.indexOfFirst { it.id == subtitleStyle.fontId }
    val name = subtitleFontLabel(subtitleFontChoice(subtitleStyle.fontId, userSubtitleFonts), subtitleStyle)
    // The same cached load ExoPlayer draws the cue with (main thread, once per file).
    val typeface = remember(subtitleStyle.fontId) {
        UserSubtitleTypefaces.forStyle(context, subtitleStyle.fontId, isBold = false)
    }
    val tokens = NuvioTheme.marquee.playerPanel
    val baseStyle = NuvioTheme.textStyles.osdTime.copy(
        fontSize = tokens.fontValueSize,
        lineHeight = tokens.fontValueLineHeight,
        fontFeatureSettings = null
    )
    val position = index.coerceAtLeast(0)
    fun stepTo(next: Int) {
        val step = steps[next]
        onEvent(PlayerEvent.OnSetSubtitleFont(step.id, step.family))
    }
    PanelStepperRow(
        label = stringResource(R.string.sub_font),
        value = name,
        enabled = enabled,
        canDecrease = position > 0,
        canIncrease = position < steps.lastIndex,
        minusFocusRequester = previousFocusRequester,
        plusFocusRequester = nextFocusRequester,
        decreaseIcon = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
        increaseIcon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
        valueStyle = typeface?.let { baseStyle.copy(fontFamily = FontFamily(it)) } ?: baseStyle,
        valueMinWidth = tokens.fontValueMinWidth,
        valueMaxWidth = tokens.fontValueMaxWidth,
        // A stepper at its end leaves focus: hand it to the other one first.
        onDecrease = {
            val next = position - 1
            if (next < 0) return@PanelStepperRow
            if (next == 0) runCatching { nextFocusRequester.requestFocus() }
            stepTo(next)
        },
        onIncrease = {
            val next = position + 1
            if (next > steps.lastIndex) return@PanelStepperRow
            if (next == steps.lastIndex) runCatching { previousFocusRequester.requestFocus() }
            stepTo(next)
        },
        below = if (isUsingMpv) {
            { SubtitleInfoNote(stringResource(R.string.sub_font_mpv_next_video)) }
        } else {
            null
        }
    )
}

/** The info line under a row: Font on mpv (Spec 172 stage player-mpv), Corners when dimmed (Spec 213). */
@Composable
private fun SubtitleInfoNote(text: String) {
    val tint = NuvioTheme.marquee.settings.infoIconTint
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(
            imageVector = Icons.Outlined.Info,
            contentDescription = null,
            tint = tint,
            modifier = Modifier
                .padding(top = 1.dp)
                .size(13.dp)
        )
        Text(text = text, style = NuvioTheme.textStyles.panelHelper, color = tint)
    }
}

/**
 * Spec 172 S3 Background row (stage player-bg): Settings' four background colours as dots (None first), then an
 * Opacity line in 10 % steps from [SUBTITLE_MIN_OPACITY] to 100, dimmed while the colour is None. A dot keeps the
 * current opacity ([subtitlePickSwatch]); both engines redraw at once.
 */
@Composable
private fun SubtitleBackgroundRows(
    backgroundColor: Int,
    enabled: Boolean,
    minusFocusRequester: FocusRequester,
    plusFocusRequester: FocusRequester,
    onEvent: (PlayerEvent) -> Unit
) {
    val swatches = SubtitleColorTarget.BACKGROUND.swatches
    val opacity = subtitleOpacityPercent(backgroundColor)
    val hasBox = opacity > 0
    fun step(delta: Int, other: FocusRequester) =
        stepHandingFocusAtEnds(opacity + delta * SubtitleOpacityStepPercent, SUBTITLE_MIN_OPACITY, 100, other) {
            onEvent(PlayerEvent.OnSetSubtitleBackgroundColor(subtitleColorWithOpacity(backgroundColor, it)))
        }
    PanelAdjustRow(label = stringResource(R.string.sub_background)) {
        PanelColorDots(
            colors = swatches.map { Color(it.argb) },
            selectedArgb = subtitleSwatchFor(backgroundColor, swatches)?.argb,
            enabled = enabled,
            onSelect = { argb ->
                swatches.firstOrNull { it.argb == argb }?.let { swatch ->
                    onEvent(PlayerEvent.OnSetSubtitleBackgroundColor(subtitlePickSwatch(swatch, backgroundColor)))
                }
            }
        )
    }
    PanelStepperRow(
        label = stringResource(R.string.sub_opacity),
        // Stage player-outline: a dash while None (no box, so no opacity).
        value = if (hasBox) "$opacity%" else "\u2013",
        enabled = enabled && hasBox,
        canDecrease = opacity > SUBTITLE_MIN_OPACITY,
        canIncrease = opacity < 100,
        minusFocusRequester = minusFocusRequester,
        plusFocusRequester = plusFocusRequester,
        secondary = true,
        onDecrease = { step(-1, plusFocusRequester) },
        onIncrease = { step(1, minusFocusRequester) }
    )
}

/**
 * Spec 213 Corners row (sandbox spec-213-subtitle-corners stages 10-13): the background box's corners. Dims and says why
 * with no box to round or none this engine can round; under libass or mpv on an ASS track ([styleEnabled] off) it only
 * dims, like the rows around it.
 */
@Composable
internal fun SubtitleCornersRow(
    subtitleStyle: SubtitleStyleSettings,
    styleEnabled: Boolean,
    isOwnSsaStyle: Boolean,
    isUsingMpv: Boolean,
    onEvent: (PlayerEvent) -> Unit
) {
    val corners = SubtitleBoxCorners.entries
    val reason = when {
        !styleEnabled -> null
        isUsingMpv -> R.string.subtitle_corners_not_libmpv
        isOwnSsaStyle -> R.string.subtitle_corners_not_ass
        subtitleOpacityPercent(subtitleStyle.backgroundColor) == 0 -> R.string.subtitle_corners_needs_background
        else -> null
    }
    PanelAdjustRow(
        label = stringResource(R.string.subtitle_style_corners),
        below = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                PanelSegments(
                    options = corners.map { subtitleCornersLabel(it) },
                    selectedIndex = corners.indexOf(subtitleStyle.boxCorners),
                    enabled = styleEnabled && reason == null,
                    onSelect = { onEvent(PlayerEvent.OnSetSubtitleBoxCorners(corners[it])) }
                )
                if (reason != null) SubtitleInfoNote(stringResource(reason))
            }
        }
    ) {}
}

/**
 * A clamped stepper's press: [next] clamped to [min]..[max] goes to [emit]; a step to an end first hands focus to
 * [other] (the button at the end leaves focus, PanelStepperRow).
 */
private fun stepHandingFocusAtEnds(next: Int, min: Int, max: Int, other: FocusRequester, emit: (Int) -> Unit) {
    val value = next.coerceIn(min, max)
    if (value == min || value == max) runCatching { other.requestFocus() }
    emit(value)
}

/** Stage 7's Delay line: label, value and a chevron; the whole row opens the delay strip. */
@Composable
private fun SubtitleDelayRow(
    value: String,
    focusRequester: FocusRequester,
    onClick: () -> Unit
) {
    val tokens = NuvioTheme.marquee.playerPanel
    val interactionSource = remember { MutableInteractionSource() }
    var isFocused by remember { mutableStateOf(false) }
    val content = if (isFocused) NuvioPrimitives.black else NuvioPrimitives.white
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (isFocused) NuvioPrimitives.white else Color.Transparent)
            .focusRequester(focusRequester)
            .onFocusChanged { isFocused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(
                start = tokens.adjustPaddingHorizontal,
                top = tokens.adjustPaddingTop,
                end = tokens.adjustPaddingHorizontal,
                bottom = tokens.adjustPaddingBottom
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.adjustGap)
    ) {
        Text(
            text = stringResource(R.string.subtitle_tab_delay),
            style = NuvioTheme.textStyles.meta,
            color = if (isFocused) content else NuvioTheme.marquee.onImage2,
            modifier = Modifier.weight(1f)
        )
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(text = value, style = NuvioTheme.textStyles.osdTime, color = content, maxLines = 1)
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = content,
            modifier = Modifier.size(18.dp)
        )
    }
}

/** The opacity percent (0..100) of a stored ARGB subtitle colour. */
internal fun textOpacityPercent(argb: Int): Int = ((argb ushr 24) * 100f / 255f).roundToInt()

/** [argb] with its opacity moved [deltaPercent] points (clamped to 0..100); RGB unchanged. */
internal fun stepTextOpacity(argb: Int, deltaPercent: Int): Int {
    val percent = (textOpacityPercent(argb) + deltaPercent).coerceIn(0, 100)
    val alpha = (percent * 255f / 100f).roundToInt()
    return (argb and 0x00FFFFFF) or (alpha shl 24)
}

private data class SubtitleLanguageRailItem(
    val key: String,
    val label: String
)

private enum class SubtitleOptionKind {
    INTERNAL,
    ADDON
}

private data class SubtitleOptionRailItem(
    val id: String,
    val kind: SubtitleOptionKind,
    val title: String,
    val sourceLabel: String,
    val meta: String?,
    val internalTrackIndex: Int? = null,
    val addonSubtitle: Subtitle? = null,
    val tag: String? = null,
    val matchesFile: Boolean = false
)

private fun buildSubtitleLanguageRailItems(
    internalTracks: List<TrackInfo>,
    addonSubtitles: List<Subtitle>,
    preferredLanguage: String,
    secondaryPreferredLanguage: String?,
    showOnlyPreferredLanguages: Boolean,
    currentLanguageKey: String,
    unknownLabel: String
): List<SubtitleLanguageRailItem> {
    val counts = linkedMapOf<String, Int>()
    internalTracks.forEach { track ->
        val key = normalizeOverlayLanguageKeyForTrack(track)
        counts[key] = (counts[key] ?: 0) + 1
    }
    addonSubtitles.forEach { subtitle ->
        val key = normalizeOverlayLanguageKey(subtitle.lang)
        counts[key] = (counts[key] ?: 0) + 1
    }

    val preferredOrder = preferredOverlayLanguageOrder(
        preferredLanguage = preferredLanguage,
        secondaryPreferredLanguage = secondaryPreferredLanguage
    )

    val languageEntries = if (showOnlyPreferredLanguages) {
        val preferredKeys = preferredOrder.toSet()
        counts.entries.filter { entry ->
            entry.key in preferredKeys || entry.key == currentLanguageKey
        }
    } else {
        counts.entries
    }

    val sortedItems = languageEntries
        .sortedWith(
            compareBy<Map.Entry<String, Int>>(
                { entry ->
                    val preferredIndex = preferredOrder.indexOf(entry.key)
                    if (preferredIndex >= 0) preferredIndex else Int.MAX_VALUE
                },
                { entry -> subtitleLanguageSortLabel(entry.key, unknownLabel) }
            )
        )
        .map { (key, _) ->
            SubtitleLanguageRailItem(key = key, label = subtitleLanguageLabel(key, unknownLabel))
        }

    return sortedItems
}

private fun preferredOverlayLanguageOrder(
    preferredLanguage: String,
    secondaryPreferredLanguage: String?
): List<String> {
    fun toOverlayLanguageKey(language: String?): String? {
        if (language.isNullOrBlank()) return null
        val normalized = PlayerSubtitleUtils.normalizeLanguageCode(language)
        if (normalized == "none" || normalized == SUBTITLE_LANGUAGE_FORCED) return null
        return normalizeOverlayLanguageKey(language)
            .takeUnless { it == SubtitleUnknownLanguageKey }
    }

    return listOfNotNull(
        toOverlayLanguageKey(preferredLanguage),
        toOverlayLanguageKey(secondaryPreferredLanguage)
    ).distinct()
}

private fun buildSubtitleOptionRailItems(
    selectedLanguageKey: String,
    internalTracks: List<TrackInfo>,
    addonSubtitles: List<Subtitle>,
    installedAddonOrder: List<String>,
    builtInLabel: String,
    forcedLabel: String,
    defaultLabel: String,
    sdhLabel: String,
    unknownLabel: String,
    playingFileName: String?,
    hideSourceNames: Boolean
): List<SubtitleOptionRailItem> {
    val internalItems = internalTracks
        .filter { normalizeOverlayLanguageKeyForTrack(it) == selectedLanguageKey }
        .map { track ->
            SubtitleOptionRailItem(
                id = "internal:${track.index}",
                kind = SubtitleOptionKind.INTERNAL,
                title = internalSubtitleTitle(track, selectedLanguageKey, unknownLabel),
                sourceLabel = builtInLabel,
                meta = listOfNotNull(
                    subtitleFormatName(track.codec),
                    forcedLabel.takeIf { track.isForced },
                    defaultLabel.takeIf { track.isDefault }
                ).joinToString(" · ").ifBlank { null },
                internalTrackIndex = track.index,
                tag = sdhLabel.takeIf { track.isSdh }
            )
        }

    val languageAddonSubtitles = addonSubtitles.filter { normalizeOverlayLanguageKey(it.lang) == selectedLanguageKey }
    val addonItems = panelAddonSubtitleOrder(languageAddonSubtitles, installedAddonOrder, playingFileName)
        .map { (subtitle, matchesFile) ->
            SubtitleOptionRailItem(
                id = addonSubtitleOptionId(subtitle),
                kind = SubtitleOptionKind.ADDON,
                title = addonSubtitleTitle(subtitle, unknownLabel),
                sourceLabel = if (hideSourceNames) "" else subtitle.addonName,
                meta = subtitle.releaseName,
                addonSubtitle = subtitle,
                matchesFile = matchesFile
            )
        }

    return internalItems + addonItems
}

private fun selectedSubtitleLanguageKey(
    internalTracks: List<TrackInfo>,
    selectedInternalIndex: Int,
    selectedAddonSubtitle: Subtitle?
): String {
    val selectedAddonKey = selectedAddonSubtitle?.let { normalizeOverlayLanguageKey(it.lang) }
    if (selectedAddonKey != null) return selectedAddonKey

    val selectedInternalKey = internalTracks
        .firstOrNull { it.index == selectedInternalIndex }
        ?.let { normalizeOverlayLanguageKeyForTrack(it) }
        ?: internalTracks.firstOrNull { it.isSelected }
            ?.let { normalizeOverlayLanguageKeyForTrack(it) }
    if (selectedInternalKey != null) return selectedInternalKey

    return SubtitleOffLanguageKey
}

private fun selectedSubtitleOptionId(
    internalTracks: List<TrackInfo>,
    selectedInternalIndex: Int,
    selectedAddonSubtitle: Subtitle?
): String? {
    selectedAddonSubtitle?.let { subtitle ->
        return addonSubtitleOptionId(subtitle)
    }

    internalTracks
        .firstOrNull { it.index == selectedInternalIndex }
        ?.let { track ->
            return "internal:${track.index}"
        }

    internalTracks
        .firstOrNull { it.isSelected }
        ?.let { track ->
            return "internal:${track.index}"
        }

    return null
}

/** MPV reports decoder names; show the format name the ExoPlayer list uses. */
internal fun subtitleFormatName(codec: String?): String? {
    val name = codec?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when (name.lowercase(java.util.Locale.US)) {
        "ass", "ssa" -> "ASS"
        "hdmv_pgs_subtitle", "pgssub" -> "PGS"
        "dvd_subtitle", "dvdsub" -> "VobSub"
        "dvb_subtitle", "dvbsub" -> "DVB"
        else -> name
    }
}

private fun addonSubtitleOptionId(subtitle: Subtitle): String {
    return "addon:${subtitle.addonName}:${subtitle.id}:${subtitle.url}"
}

private fun normalizeOverlayLanguageKey(language: String?): String {
    if (language.isNullOrBlank()) return SubtitleUnknownLanguageKey
    val normalized = PlayerSubtitleUtils.normalizeLanguageCode(language)
    return when (normalized) {
        "pt-br", "es-419" -> normalized
        else -> normalized
            .substringBefore('-')
            .substringBefore('_')
            .ifBlank { SubtitleUnknownLanguageKey }
    }
}

/**
 * Variant-aware language key for embedded tracks. Inspects name/label/trackId
 * to detect regional accents (e.g. Brazilian Portuguese, Latin American Spanish)
 * even when the language field is generic ("por", "spa").
 */
private fun normalizeOverlayLanguageKeyForTrack(track: TrackInfo): String {
    val variant = PlayerSubtitleUtils.detectTrackLanguageVariant(
        language = track.language,
        name = track.name,
        trackId = track.trackId
    )
    return when (variant) {
        "pt-br", "es-419" -> variant
        else -> variant
            .substringBefore('-')
            .substringBefore('_')
            .ifBlank { SubtitleUnknownLanguageKey }
    }
}

/**
 * A built-in track's title: its own label, else its language's name (mpv names an untitled track by its
 * raw code, "pol"), else [unknownLabel]; never the raw code (Spec 162 S10, A8 N7-14, upstream 8efa5ca57).
 * The flat list then drops a title equal to the language label, so "Polish" reads once.
 */
internal fun internalSubtitleTitle(track: TrackInfo, languageKey: String, unknownLabel: String): String {
    track.name.takeUnless { it.isBlank() || it.equals(track.language, ignoreCase = true) }?.let { return it }
    return languageKey
        .takeUnless { track.language.isNullOrBlank() || it == SubtitleUnknownLanguageKey }
        ?.let { Subtitle.languageCodeToName(it, unknownLabel) }
        ?: unknownLabel
}

/**
 * An addon subtitle's title: its Stremio label, else its language's name. The flat list puts the language
 * first, so a label reads "English SDH · Netflix" (Spec 162 S10, A8 N3-16; M1 Q3, escalation e4b6f696).
 */
internal fun addonSubtitleTitle(subtitle: Subtitle, unknownLabel: String): String =
    subtitle.label?.takeUnless { it.equals(subtitle.lang, ignoreCase = true) }
        ?: Subtitle.languageCodeToName(PlayerSubtitleUtils.normalizeLanguageCode(subtitle.lang), unknownLabel)

/**
 * A flat-list row title: the flat list needs the language on every row (the drill-down implied it), so
 * the language label leads and the row's own title follows only when it adds information.
 */
internal fun flatSubtitleTitle(languageLabel: String, languageKey: String, title: String): String {
    val variant = title.takeIf {
        it.isNotBlank() && !it.equals(languageLabel, ignoreCase = true) && !it.equals(languageKey, ignoreCase = true)
    }
    return if (variant != null) "$languageLabel $variant" else languageLabel
}

/** Spec 222 X3-08: the hold message's two parts, "Subtitles on" and "English · Built in". */
@Composable
internal fun subtitleHoldTitle(notice: SubtitleHoldNotice): String = stringResource(
    when (notice) {
        SubtitleHoldNotice.Off -> R.string.player_subtitles_off
        is SubtitleHoldNotice.On -> R.string.player_subtitles_on
    }
)

@Composable
internal fun subtitleHoldDetail(notice: SubtitleHoldNotice, hideSourceNames: Boolean): String {
    if (notice !is SubtitleHoldNotice.On) return stringResource(R.string.player_subtitles_off_hint)
    val unknownLabel = stringResource(R.string.subtitle_language_unknown)
    if (notice.addon?.isFromPhone == true) return stringResource(R.string.sub_phone_row)
    val track = notice.track
    val key = track?.let(::normalizeOverlayLanguageKeyForTrack) ?: normalizeOverlayLanguageKey(notice.addon?.lang)
    val source = if (track != null) {
        stringResource(R.string.subtitle_built_in)
    } else {
        notice.addon?.addonName?.takeUnless { hideSourceNames || it.isBlank() }
    }
    return listOfNotNull(subtitleLanguageLabel(key, unknownLabel), source).joinToString(" · ")
}

internal fun subtitleLanguageLabel(key: String, unknownLabel: String): String {
    return when (key) {
        SubtitleUnknownLanguageKey -> unknownLabel
        else -> Subtitle.languageCodeToName(key, unknownLabel)
    }
}

/** Sorts by the shown label (und/unk read as [unknownLabel]); the no-language row last. */
private fun subtitleLanguageSortLabel(key: String, unknownLabel: String): String = when (key) {
    SubtitleUnknownLanguageKey -> "\uFFFF"
    else -> Subtitle.languageCodeToName(key, unknownLabel).lowercase()
}

/**
 * One language's addon subtitles in panel order, each with whether it matches the playing file: file matches first
 * (Spec 161 S1), then installed addon order, then list order; one row per option id, the first in that order.
 */
internal fun panelAddonSubtitleOrder(
    subtitles: List<Subtitle>,
    installedAddonOrder: List<String>,
    playingFileName: String?
): List<Pair<Subtitle, Boolean>> {
    val addonOrderMap = installedAddonOrder.withIndex().associate { (index, name) -> name to index }
    return subtitles
        .map { it to subtitleMatchesFile(it.releaseName, it.releaseGroup, playingFileName) }
        .withIndex()
        .sortedWith(
            compareBy(
                { (_, row) -> !row.second },
                { (_, row) -> addonOrderMap[row.first.addonName] ?: Int.MAX_VALUE },
                { (index, _) -> index }
            )
        )
        .map { it.value }
        .distinctBy { (subtitle, _) -> addonSubtitleOptionId(subtitle) }
}

/**
 * "Matches your file" (st12): the subtitle's release name is the playing file's name word for word
 * (its extension aside), or the file's name holds the subtitle's release group as whole words
 * ("D-Z0N3" is two). A partial release name is no evidence: "Tears of Steel" alone fits every
 * release of the film.
 */
internal fun subtitleMatchesFile(releaseName: String?, releaseGroup: String?, playingFileName: String?): Boolean {
    val playing = releaseWords(playingFileName?.let(::dropFileExtension))
    if (playing.isEmpty()) return false
    val group = releaseWords(releaseGroup)
    val groupUsable = group.sumOf { it.length } >= 2 && group.any { word -> word.any { it.isLetter() } }
    if (groupUsable && playing.windowed(group.size).any { it == group }) return true
    val release = releaseWords(releaseName)
    return release.isNotEmpty() && release == playing
}

private fun releaseWords(text: String?): List<String> =
    text?.lowercase()?.split(RELEASE_WORD_SEPARATOR)?.filter { it.isNotEmpty() }.orEmpty()

private val RELEASE_WORD_SEPARATOR = Regex("[^\\p{L}\\p{N}]+")
