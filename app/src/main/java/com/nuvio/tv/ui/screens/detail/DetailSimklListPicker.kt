package com.nuvio.tv.ui.screens.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingSourceController
import com.nuvio.tv.data.simkl.SimklLibraryTarget
import com.nuvio.tv.data.simkl.SimklListing
import com.nuvio.tv.data.simkl.SimklRelated
import com.nuvio.tv.data.simkl.SimklTrackingLibraryProvider
import com.nuvio.tv.data.wetrakr.WeTrakrListing
import com.nuvio.tv.data.wetrakr.WeTrakrTrackingLibraryProvider
import com.nuvio.tv.data.wetrakr.isWeTrakrMovieType
import com.nuvio.tv.domain.model.LibraryEntryInput
import com.nuvio.tv.ui.components.CompactPanel
import com.nuvio.tv.ui.components.PanelEyebrow
import com.nuvio.tv.ui.components.PanelEyebrowText
import com.nuvio.tv.ui.components.PanelRule
import com.nuvio.tv.ui.components.PlayerPanelRow
import com.nuvio.tv.ui.components.marquee.MarqueeCentredPanel
import com.nuvio.tv.ui.components.marquee.MarqueeGlassTextButton
import com.nuvio.tv.ui.components.marquee.MarqueePanelActions
import com.nuvio.tv.ui.components.marquee.MarqueeVeilDialog
import com.nuvio.tv.ui.screens.library.libraryTrackerListLabel
import com.nuvio.tv.ui.screens.settings.trackers.TrackerLogo
import com.nuvio.tv.ui.screens.settings.trackers.TrackerLogoSize
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import javax.inject.Inject
import kotlinx.coroutines.flow.first

/**
 * The detail page's tracker lists (Spec 106 D2, F1-F3; WeTrakr's statuses, Spec 166 W2b): with Simkl or WeTrakr as the
 * active profile's Library source, OK on the Library button opens a list picker instead of toggling (each keeps a title
 * on one list). Reads come from this TV's view of the tracker; each write decides again from its rows
 * ([SimklTrackingLibraryProvider], [WeTrakrTrackingLibraryProvider]).
 */
class DetailSimklLists @Inject constructor(
    private val sources: TrackingSourceController,
    private val library: SimklTrackingLibraryProvider,
    private val weTrakr: WeTrakrTrackingLibraryProvider,
    private val related: SimklRelated,
    private val profileManager: ProfileManager
) {
    /** True while Simkl or WeTrakr is the Library source in use (chosen and connected): OK opens the picker. */
    suspend fun isLibrarySource(): Boolean = source() != null

    suspend fun picker(item: LibraryEntryInput): SimklListPickerUi? = when (source()) {
        TrackingProviderId.SIMKL -> SimklListPickerUi(
            isMovie = SimklLibraryTarget.of(item.itemId, item.itemType).isMovie,
            listing = library.listing(profileId(), item)
        )
        TrackingProviderId.WETRAKR -> weTrakrPickerUi(isWeTrakrMovieType(item.itemType), weTrakr.listing(profileId(), item))
        else -> null
    }

    /** Simkl's page for the title (its link line); WeTrakr's picker shows the credit line instead. */
    suspend fun pageAddress(item: LibraryEntryInput): String? = related.pageAddress(item.itemId, item.itemType)

    /** Returns the list the title was on before, null for none. */
    suspend fun move(picker: SimklListPickerUi, item: LibraryEntryInput, to: TrackingListStatus): TrackingListStatus? =
        if (picker.isWeTrakr) weTrakr.moveToList(profileId(), item, to) else library.moveToList(profileId(), item, to)

    suspend fun remove(item: LibraryEntryInput, agreed: SimklListing?) = library.removeFromSimkl(profileId(), item, agreed)

    suspend fun removeFromWeTrakr(item: LibraryEntryInput, agreed: WeTrakrListing?) =
        weTrakr.removeFromWeTrakr(profileId(), item, agreed)

    private suspend fun source(): TrackingProviderId? =
        sources.activeLibraryProvider.first()?.providerId?.takeIf { it == TrackingProviderId.SIMKL || it == TrackingProviderId.WETRAKR }

    private fun profileId(): Int = profileManager.activeProfileId.value
}

/**
 * The open list picker (F1/F2), or its Remove confirm (F1b) when [confirmingRemoval]. [pageAddress] fills in when Simkl
 * answers (the link back). [focusRemove]: the picker reopens on Remove (the confirm's Cancel). [weTrakr]: WeTrakr's
 * picker (Spec 166 W2b), its listing as WeTrakr gives it (a removal's consent); [listing] then carries its list and plays.
 */
data class SimklListPickerUi(
    val isMovie: Boolean,
    val listing: SimklListing,
    val pageAddress: String? = null,
    val confirmingRemoval: Boolean = false,
    val focusRemove: Boolean = false,
    val weTrakr: WeTrakrListing? = null
) {
    val isWeTrakr: Boolean get() = weTrakr != null

    /** The picker's tracker: its toasts, labels and logo. */
    val tracker: TrackingProviderId get() = if (isWeTrakr) TrackingProviderId.WETRAKR else TrackingProviderId.SIMKL

    /** Remove asks first (F1b): WeTrakr's when it deletes plays (D13); Simkl's on a loss, unless it refuses anyway. */
    val removalNeedsConfirm: Boolean
        get() = weTrakr?.removalNeedsConfirm ?: (listing.removalNeedsConfirm && !listing.duplicated)

    /** The offered lists: WeTrakr's statuses, or Simkl's. */
    val lists: List<TrackingListStatus>
        get() = if (isWeTrakr) weTrakrPickerLists(isMovie, listing.list) else simklPickerLists(isMovie)
}

/** WeTrakr's picker on [listing] (its list and plays mirrored into [SimklListPickerUi.listing] for the shared rows). */
internal fun weTrakrPickerUi(isMovie: Boolean, listing: WeTrakrListing, base: SimklListPickerUi? = null): SimklListPickerUi =
    (base ?: SimklListPickerUi(isMovie, SimklListing(null))).copy(
        listing = SimklListing(listing.list, watched = listing.watched),
        weTrakr = listing
    )

/**
 * WeTrakr's statuses as F1/F2 show them (Spec 166 mockup): a film's three, a series' Watching, Plan to watch, Waiting, On
 * hold, Watched, Dropped. Waiting only when it is the [current] one (D14: WeTrakr sets it, an app cannot pick it).
 */
internal fun weTrakrPickerLists(isMovie: Boolean, current: TrackingListStatus?): List<TrackingListStatus> =
    if (isMovie) {
        listOf(TrackingListStatus.PLAN_TO_WATCH, TrackingListStatus.COMPLETED, TrackingListStatus.DROPPED)
    } else {
        listOfNotNull(
            TrackingListStatus.WATCHING,
            TrackingListStatus.PLAN_TO_WATCH,
            TrackingListStatus.WAITING.takeIf { current == TrackingListStatus.WAITING },
            TrackingListStatus.ON_HOLD,
            TrackingListStatus.COMPLETED,
            TrackingListStatus.DROPPED
        )
    }

/** A row the user may pick: every list but WeTrakr's Waiting (shown ticked, not pickable, D14). */
internal fun SimklListPickerUi.isPickable(list: TrackingListStatus): Boolean = !(isWeTrakr && list == TrackingListStatus.WAITING)

/** A film's Simkl lists (Simkl has no Watching or On hold for films), else all five in Simkl's order (no Waiting: WeTrakr's). */
internal fun simklPickerLists(isMovie: Boolean): List<TrackingListStatus> =
    if (isMovie) {
        listOf(TrackingListStatus.PLAN_TO_WATCH, TrackingListStatus.COMPLETED, TrackingListStatus.DROPPED)
    } else {
        TrackingListStatus.entries - TrackingListStatus.WAITING
    }

/** The row the picker opens on: Remove when asked, else the current list if pickable, else Plan to watch (F2). */
internal fun simklPickerFocus(picker: SimklListPickerUi): TrackingListStatus? {
    val current = picker.listing.list
    return when {
        picker.focusRemove && current != null -> null
        current != null && current in picker.lists && picker.isPickable(current) -> current
        else -> TrackingListStatus.PLAN_TO_WATCH
    }
}

/** WeTrakr's F1b body (D13: only plays go; ratings stay): the episodes, the film, or the watch history. */
internal enum class WeTrakrRemovalBody { EPISODES, FILM, HISTORY }

internal fun weTrakrRemovalBody(listing: SimklListing, isMovie: Boolean): WeTrakrRemovalBody = when {
    isMovie -> WeTrakrRemovalBody.FILM
    listing.watched > 0 -> WeTrakrRemovalBody.EPISODES
    else -> WeTrakrRemovalBody.HISTORY
}

/** What F1b's body names (each part only when there is one). */
internal enum class SimklRemovalBody { EPISODES_AND_RATING, EPISODES, RATING, FILM_AND_RATING, FILM, LIST }

internal fun simklRemovalBody(listing: SimklListing, isMovie: Boolean): SimklRemovalBody {
    val rated = listing.rating != null
    return when {
        listing.watched > 0 && isMovie -> if (rated) SimklRemovalBody.FILM_AND_RATING else SimklRemovalBody.FILM
        listing.watched > 0 -> if (rated) SimklRemovalBody.EPISODES_AND_RATING else SimklRemovalBody.EPISODES
        rated -> SimklRemovalBody.RATING
        else -> SimklRemovalBody.LIST
    }
}

/** "To keep them, choose Dropped instead": only when the body names something and the title is not on Dropped already. */
internal fun simklRemovalKeepHint(listing: SimklListing, isMovie: Boolean): Boolean =
    simklRemovalBody(listing, isMovie) != SimklRemovalBody.LIST && listing.list != TrackingListStatus.DROPPED

/** F1/F2's panel: right of centre over the hero (drawn at x 500 of 960, 340 wide), on F1's .55 veil. */
private val PICKER_WIDTH = 340.dp
private val PICKER_OFFSET_X = 190.dp

/** F1b: drawn 460 wide over a .78 veil (the picker is closed under it). */
private val CONFIRM_WIDTH = 460.dp
private const val CONFIRM_VEIL_ALPHA = 0.78f

@Composable
internal fun SimklListPickerPanel(
    picker: SimklListPickerUi,
    onPick: (TrackingListStatus) -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit
) {
    val tokens = NuvioTheme.marquee.stream
    val context = LocalContext.current
    val lists = picker.lists
    val weTrakr = picker.isWeTrakr
    val focus = simklPickerFocus(picker)
    val requesters = remember(lists) { lists.associateWith { FocusRequester() } }
    val removeRequester = remember { FocusRequester() }
    val initial = focus?.let(requesters::get) ?: removeRequester
    MarqueeVeilDialog(onDismissRequest = onDismiss, veil = tokens.confirmDim, initialFocus = initial) {
        CompactPanel(
            modifier = Modifier
                .align(Alignment.Center)
                .offset(x = PICKER_OFFSET_X)
                .width(PICKER_WIDTH),
            contentPadding = PaddingValues(
                start = tokens.panelPaddingHorizontal,
                top = tokens.panelPaddingTop,
                end = tokens.panelPaddingHorizontal,
                bottom = tokens.panelPaddingHorizontal
            )
        ) {
            Row(
                modifier = Modifier.padding(start = 10.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (weTrakr) {
                    TrackerLogo(logoRes = R.drawable.ic_tracker_wetrakr, name = "WeTrakr", size = TrackerLogoSize.LABEL)
                    PanelEyebrowText(text = stringResource(R.string.detail_wetrakr_list_title))
                } else {
                    TrackerLogo(logoRes = R.drawable.ic_tracker_simkl, name = "Simkl", size = TrackerLogoSize.LABEL)
                    PanelEyebrowText(text = stringResource(R.string.detail_simkl_list_title))
                }
            }
            PanelRule()
            lists.forEach { list ->
                val marksWatched = stringResource(R.string.detail_simkl_completed_marks_watched)
                    .takeIf { picker.isMovie && list == TrackingListStatus.COMPLETED }
                PlayerPanelRow(
                    title = libraryTrackerListLabel(context, list, picker.tracker),
                    selected = list == picker.listing.list,
                    onClick = { onPick(list) },
                    // WeTrakr's notes sit under the title (mockup F1/F2); Simkl's inline (Spec 106 F2).
                    subtitle = if (weTrakr) weTrakrRowNote(list, picker.isMovie) else null,
                    titleEnd = marksWatched.takeUnless { weTrakr },
                    titleEndInline = true,
                    enabled = picker.isPickable(list),
                    focusRequester = requesters.getValue(list)
                )
            }
            if (picker.listing.list != null) {
                PlayerPanelRow(
                    title = stringResource(if (weTrakr) R.string.detail_wetrakr_remove else R.string.detail_simkl_remove),
                    selected = false,
                    onClick = onRemove,
                    destructive = true,
                    focusRequester = removeRequester
                )
            }
            if (weTrakr) WeTrakrCredit()
            picker.pageAddress?.takeUnless { weTrakr }?.let { address ->
                Text(
                    text = styled(stringResource(R.string.detail_simkl_page, address), listOf(address), LINK_ADDRESS),
                    style = NuvioTheme.textStyles.caption.copy(fontWeight = FontWeight.Normal),
                    color = NuvioPrimitives.white.copy(alpha = 0.5f),
                    modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 10.dp)
                )
            }
        }
    }
}

/** A WeTrakr row's note (mockup F1/F2, D15): Waiting's meaning, Watched's marks. */
@Composable
private fun weTrakrRowNote(list: TrackingListStatus, isMovie: Boolean): String? = when (list) {
    TrackingListStatus.WAITING -> stringResource(R.string.detail_wetrakr_waiting_note)
    TrackingListStatus.COMPLETED -> stringResource(
        if (isMovie) R.string.detail_simkl_completed_marks_watched else R.string.detail_wetrakr_watched_marks_episodes
    )
    else -> null
}

/** WeTrakr's attribution credit (R5, mockup `.s166cr`): its 16 dp mark (D9) and "Data from WeTrakr". */
@Composable
internal fun WeTrakrCredit() {
    Row(
        modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TrackerLogo(logoRes = R.drawable.ic_tracker_wetrakr, name = "WeTrakr", size = TrackerLogoSize.LABEL)
        Text(
            text = stringResource(R.string.wetrakr_credit),
            style = NuvioTheme.textStyles.caption.copy(fontWeight = FontWeight.Normal),
            color = NuvioPrimitives.white.copy(alpha = 0.5f)
        )
    }
}

/** F1b: Cancel focused; Back and Cancel return to the picker ([onCancel]). */
@Composable
internal fun SimklRemoveConfirmPanel(
    title: String,
    picker: SimklListPickerUi,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    val tokens = NuvioTheme.marquee.stream
    val cancelFocus = remember { FocusRequester() }
    val body = removalBody(title, picker)
    MarqueeCentredPanel(
        onDismissRequest = onCancel,
        veil = Color.Black.copy(alpha = CONFIRM_VEIL_ALPHA),
        width = CONFIRM_WIDTH,
        initialFocus = cancelFocus
    ) {
        PanelEyebrow(
            text = stringResource(if (picker.isWeTrakr) R.string.detail_wetrakr_remove_title else R.string.detail_simkl_remove_title, title)
        )
        Text(
            text = body,
            style = NuvioTheme.textStyles.panelBody,
            color = tokens.dialogBody,
            modifier = Modifier.padding(horizontal = tokens.dialogTextInset)
        )
        MarqueePanelActions {
            MarqueeGlassTextButton(
                label = stringResource(R.string.action_cancel),
                onClick = onCancel,
                modifier = Modifier.focusRequester(cancelFocus)
            )
            MarqueeGlassTextButton(
                label = stringResource(R.string.detail_simkl_remove_confirm),
                onClick = onConfirm,
                restingLabelColor = NuvioPrimitives.errorOnImage
            )
        }
    }
}

@Composable
private fun removalBody(title: String, picker: SimklListPickerUi): AnnotatedString {
    val listing = picker.listing
    val context = LocalContext.current
    val episodes = pluralStringResource(R.plurals.detail_simkl_remove_episodes_count, listing.watched, listing.watched)
    if (picker.isWeTrakr) {
        val text = when (weTrakrRemovalBody(listing, picker.isMovie)) {
            WeTrakrRemovalBody.EPISODES -> stringResource(R.string.detail_wetrakr_remove_body_episodes, episodes, title)
            WeTrakrRemovalBody.FILM -> stringResource(R.string.detail_wetrakr_remove_body_film)
            WeTrakrRemovalBody.HISTORY -> stringResource(R.string.detail_wetrakr_remove_body_history, title)
        }
        val keep = stringResource(R.string.detail_simkl_remove_keep).takeIf { listing.list != TrackingListStatus.DROPPED }
        return styled(if (keep != null) "$text\n\n$keep" else text, listOfNotNull(episodes.takeIf { listing.watched > 0 && !picker.isMovie }), EMPHASIS)
    }
    val rating = listing.rating?.let { stringResource(R.string.detail_simkl_rating, it) }.orEmpty()
    val list = listing.list?.let { libraryTrackerListLabel(context, it) }.orEmpty()
    val text = when (simklRemovalBody(listing, picker.isMovie)) {
        SimklRemovalBody.EPISODES_AND_RATING -> stringResource(R.string.detail_simkl_remove_body_episodes_rating, episodes, title, rating)
        SimklRemovalBody.EPISODES -> stringResource(R.string.detail_simkl_remove_body_episodes, episodes, title)
        SimklRemovalBody.RATING -> stringResource(R.string.detail_simkl_remove_body_rating, rating, title)
        SimklRemovalBody.FILM_AND_RATING -> stringResource(R.string.detail_simkl_remove_body_film_rating, rating)
        SimklRemovalBody.FILM -> stringResource(R.string.detail_simkl_remove_body_film)
        SimklRemovalBody.LIST -> stringResource(R.string.detail_simkl_remove_body_list, title, list)
    }
    val keep = stringResource(R.string.detail_simkl_remove_keep).takeIf { simklRemovalKeepHint(listing, picker.isMovie) }
    val bold = listOfNotNull(episodes.takeIf { listing.watched > 0 && !picker.isMovie }, rating.takeIf(String::isNotEmpty))
    return styled(if (keep != null) "$text\n\n$keep" else text, bold, EMPHASIS)
}

/** [text] with the first match of each of [parts] in [style]. */
private fun styled(text: String, parts: List<String>, style: SpanStyle): AnnotatedString = buildAnnotatedString {
    append(text)
    parts.forEach { part ->
        val at = text.indexOf(part)
        if (at >= 0) addStyle(style, at, at + part.length)
    }
}

/** F1b's count and rating: semibold white. */
private val EMPHASIS = SpanStyle(fontWeight = FontWeight.SemiBold, color = NuvioPrimitives.white)

/** F1's link line: the address in medium white .75 (`.s106link b`). */
private val LINK_ADDRESS = SpanStyle(fontWeight = FontWeight.Medium, color = NuvioPrimitives.white.copy(alpha = 0.75f))
