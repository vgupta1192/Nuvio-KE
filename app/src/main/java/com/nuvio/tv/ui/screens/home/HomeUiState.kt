package com.nuvio.tv.ui.screens.home

import androidx.compose.runtime.Immutable
import com.nuvio.tv.core.scout.ScoutRowItem
import com.nuvio.tv.data.local.StartupAuthNotice
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContinueWatchingCardStyle
import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.HomeImdbRatingsVisibility
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.TrailerAutoplayMode

@Immutable
data class HomeUiState(
    val catalogRows: List<CatalogRow> = emptyList(),
    val continueWatchingItems: List<ContinueWatchingItem> = emptyList(),
    val upcomingItems: List<ContinueWatchingItem> = emptyList(),
    val isLoading: Boolean = true,
    val layoutPreferencesReady: Boolean = false,
    val error: String? = null,
    val installedAddonsCount: Int = 0,
    /**
     * Spec 145: the last catalog load found home catalogs to load (an addon catalog that passes
     * the home filter). Written in the same update as [installedAddonsCount], so Home's
     * first-paint gate never sees addons without it (Home's rows can't stand in: they arrive
     * through a debounced pass and can lag a queued load).
     */
    val homeCatalogsExpected: Boolean = false,
    /**
     * Spec 145: [homeRows] reflect the collections pipeline's first pass (published by the row
     * pass that built them; never goes back to false).
     */
    val collectionsLoaded: Boolean = false,
    /**
     * Spec 206: the last catalog load's first (eager) catalogs have all answered and no title waits
     * for its tags, as of [homeRows]. False from the start of a load until the row pass that saw it.
     */
    val firstCatalogsSettled: Boolean = false,
    /** Spec 206: the active profile has an age limit or content filters that hide titles (not a preview). */
    val titlesLimited: Boolean = false,
    val modernLandscapePostersEnabled: Boolean = false,
    val homeImdbRatingsVisibility: HomeImdbRatingsVisibility = HomeImdbRatingsVisibility.SHOW_ALL,
    val heroItems: List<MetaPreview> = emptyList(),
    val heroSectionEnabled: Boolean = true,
    val modernHomePresentation: ModernHomePresentationState = ModernHomePresentationState(),
    val catalogAddonNameEnabled: Boolean = true,
    val catalogTypeSuffixEnabled: Boolean = true,
    val trailerAutoplayMode: TrailerAutoplayMode = TrailerAutoplayMode.OFF,
    val focusedPosterBackdropTrailerMuted: Boolean = true,
    val movieWatchedStatus: Map<String, Boolean> = emptyMap(),
    val hideUnreleasedContent: Boolean = false,
    val showFullReleaseDate: Boolean = true,
    val blurUnwatchedEpisodes: Boolean = false,
    val useEpisodeThumbnailsInCw: Boolean = true,
    val continueWatchingEnabled: Boolean = true,
    val continueWatchingCardStyle: ContinueWatchingCardStyle = ContinueWatchingCardStyle.CARD,
    val heroEnrichmentEnabled: Boolean = false,
    val startupAuthNotice: StartupAuthNotice? = null,
    val homeRows: List<HomeRow> = emptyList(),
    /** Spec 100: the Picked for you row, already capped and filtered (ScoutHomeRow). */
    val scoutPicks: List<ScoutRowItem> = emptyList()
)

@Immutable
sealed class HomeRow {
    @Immutable
    data class Catalog(val row: CatalogRow) : HomeRow()

    @Immutable
    data class CollectionRow(val collection: Collection) : HomeRow()

    /**
     * Placeholder for a catalog row whose data hasn't been fetched yet.
     * Rendered as a shimmer/skeleton row until the user scrolls near it
     * and the actual catalog data is loaded on demand.
     */
    @Immutable
    data class PlaceholderCatalog(
        val catalogKey: String,
        val stableCatalogKey: String,
        val addonId: String,
        val addonName: String,
        val addonBaseUrl: String,
        val catalogId: String,
        val catalogName: String,
        val apiType: String,
        val displayTitle: String
    ) : HomeRow()
}

sealed class HomeEvent {
    data class OnLoadMoreCatalog(val catalogId: String, val addonId: String, val type: String) : HomeEvent()
    data class OnRemoveContinueWatching(
        val contentId: String,
        val season: Int? = null,
        val episode: Int? = null,
        val isNextUp: Boolean = false
    ) : HomeEvent()
    data class OnMarkContinueWatchingWatched(val item: ContinueWatchingItem) : HomeEvent()
    data object OnRetry : HomeEvent()
}

fun homeItemStatusKey(itemId: String, itemType: String): String {
    return "${itemType.lowercase()}|$itemId"
}
