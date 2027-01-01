package com.nuvio.tv.ui.screens.calendar

import com.nuvio.tv.core.calendar.FollowedSeries
import com.nuvio.tv.core.contentfilter.ActiveFilter
import com.nuvio.tv.core.contentfilter.TitleTagLookup
import com.nuvio.tv.domain.model.ContentRatingCap
import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.NextUpInfo
import com.nuvio.tv.ui.screens.home.ContinueWatchingContentFilterGate
import com.nuvio.tv.ui.screens.home.ContinueWatchingRatingGate
import com.nuvio.tv.ui.screens.home.CwRatingLookup
import com.nuvio.tv.ui.screens.home.HomeUiState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** What the active profile may see: its age limit and content filters, null where it has none. */
internal data class CalendarLimits(val cap: ContentRatingCap?, val filter: ActiveFilter?) {
    val hidesNothing: Boolean get() = cap == null && filter?.filter == null
}

/**
 * Spec 203 D2: hides from the Calendar the series Continue Watching would hide, by passing them
 * through its own two gates as Next Up cards. A series is shown only once both have let it through
 * (fails closed), so its rating or tags may bring it in late. Works on [scope] until cancelled.
 */
internal class CalendarTitleGate(
    scope: CoroutineScope,
    val limits: CalendarLimits,
    lookUpRating: suspend (contentType: String, contentId: String) -> CwRatingLookup,
    tagLookup: TitleTagLookup,
    verdictDispatcher: CoroutineDispatcher
) {
    private val titles = MutableStateFlow(HomeUiState())
    private val gated = ContinueWatchingContentFilterGate(
        scope = scope,
        readFilter = { limits.filter },
        lookup = tagLookup,
        verdictDispatcher = verdictDispatcher
    ).gate(
        ContinueWatchingRatingGate(
            scope = scope,
            readCap = { limits.cap },
            lookUpRating = lookUpRating
        ).gate(titles)
    )

    /** The content ids of [series] that may be shown, again whenever that changes. */
    fun allowed(series: List<FollowedSeries>): Flow<Set<String>> {
        val cards = series.map { it.asNextUp() }
        val asked = cards.mapTo(HashSet()) { it.info }
        titles.value = HomeUiState(continueWatchingItems = cards)
        return gated
            .map { state ->
                // The state can still be the previous call's: a series counts only as named now.
                state.continueWatchingItems
                    .map { (it as ContinueWatchingItem.NextUp).info }
                    .filter { it in asked }
                    .mapTo(HashSet<String>()) { it.contentId }
            }
            .distinctUntilChanged()
    }

    private fun FollowedSeries.asNextUp() = ContinueWatchingItem.NextUp(
        NextUpInfo(
            contentId = contentId,
            contentType = "series",
            name = name,
            poster = null,
            backdrop = null,
            logo = null,
            videoId = contentId,
            season = 1,
            episode = 1,
            episodeTitle = null,
            thumbnail = null,
            lastWatched = 0L,
            sortTimestamp = 0L,
            genres = genres
        )
    )
}
