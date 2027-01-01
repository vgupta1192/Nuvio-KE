package com.nuvio.tv.ui.screens.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.nuvio.tv.core.contentfilter.ActiveFilter
import com.nuvio.tv.domain.model.ContentRatingCap
import kotlinx.coroutines.delay

private const val HOME_STABLE_GATE_TIMEOUT_MS = 5_000L

/**
 * Spec 145: whether Home's first-paint gate may release before its timeout. It waits until
 * installed addons have been seen ([addonsSeen]), loading is done, the CW pipeline has emitted
 * once and the presentation is built, with the Continue Watching row in it if Home has one
 * ([continueWatchingDrawn], Spec 232 F53: focus starts on the first row drawn). Then:
 * - home catalogs expected ([homeCatalogsExpected]): one catalog row must hold items, so Home
 *   never flashes without its catalog rows; or, once the first catalogs show nothing
 *   ([firstCatalogsSettled], Spec 206) and the collections are read, Home must have another row
 *   to show ([hasOtherRows]);
 * - none expected (Continue Watching, Picked for you and collections only, F18): Home's rows
 *   must reflect the collections' first load ([collectionsLoaded]; D3), so Home never shows
 *   the "no catalog addons" message while its collections are still being read.
 *
 * Input contracts: [HomeUiState.homeCatalogsExpected], [HomeUiState.collectionsLoaded],
 * [HomeUiState.firstCatalogsSettled].
 * A profile with no addons never sets [addonsSeen] and is released by the timeout. So is a Home with
 * nothing to show: Continue Watching (its age ratings may still be looked up) and Picked for you get
 * that long to arrive before a message stands in for them.
 */
internal fun homeGateReady(
    addonsSeen: Boolean,
    isLoading: Boolean,
    initialCwResolved: Boolean,
    modernPresentationReady: Boolean,
    continueWatchingDrawn: Boolean,
    hasCatalogContent: Boolean,
    homeCatalogsExpected: Boolean,
    collectionsLoaded: Boolean,
    firstCatalogsSettled: Boolean,
    hasOtherRows: Boolean,
): Boolean =
    addonsSeen &&
        !isLoading &&
        initialCwResolved &&
        modernPresentationReady &&
        continueWatchingDrawn &&
        (hasCatalogContent ||
            (collectionsLoaded && (!homeCatalogsExpected || (firstCatalogsSettled && hasOtherRows))))

/**
 * Whether [presentation] has caught up with Continue Watching: it is built apart from the state, a little later, so it
 * can hold Picked for you or a collection alone while the state already has titles to continue.
 */
internal fun HomeUiState.continueWatchingDrawn(presentation: ModernHomePresentationState): Boolean =
    !continueWatchingEnabled || continueWatchingItems.isEmpty() ||
        presentation.rows.list.any { it.key == MODERN_CONTINUE_WATCHING_ROW_KEY }

/**
 * Home's first-paint gate: opens once [ready], or after [timeoutMs] whatever is missing, and stays open.
 * [onOpen] says whether it was the timeout.
 */
@Composable
internal fun rememberHomeGateReleased(
    ready: Boolean,
    timeoutMs: Long = HOME_STABLE_GATE_TIMEOUT_MS,
    onOpen: (timedOut: Boolean) -> Unit
): Boolean {
    var released by rememberSaveable { mutableStateOf(false) }
    val currentOnOpen by rememberUpdatedState(onOpen)
    LaunchedEffect(ready) {
        if (ready && !released) {
            currentOnOpen(false)
            released = true
        }
    }
    LaunchedEffect(Unit) {
        // Covers a clean cache (addons still loading from remote sync) and users with no addons at all.
        delay(timeoutMs)
        if (!released) {
            currentOnOpen(true)
            released = true
        }
    }
    return released
}

/** Whether Home has a row of its own to show besides the addon catalogs and tracker lists. */
internal fun HomeUiState.hasOtherRows(): Boolean =
    (continueWatchingEnabled && (continueWatchingItems.isNotEmpty() || upcomingItems.isNotEmpty())) ||
        scoutPicks.isNotEmpty() ||
        hasVisibleCollections()

private fun HomeUiState.hasVisibleCollections(): Boolean =
    homeRows.any { it is HomeRow.CollectionRow && it.collection.hasVisibleFolders() }

/** [HomeUiState.firstCatalogsSettled] for [homeRows]: no placeholder but those of [laterCatalogKeys]. */
internal fun firstCatalogsSettled(homeRows: List<HomeRow>, laterCatalogKeys: Set<String>): Boolean =
    homeRows.none { it is HomeRow.PlaceholderCatalog && it.catalogKey !in laterCatalogKeys }

/** [HomeUiState.titlesLimited]: an age limit, or content filters that hide (a preview only marks titles). */
internal fun titlesLimited(cap: ContentRatingCap?, activeFilter: ActiveFilter?): Boolean =
    cap != null || (activeFilter?.filter != null && !activeFilter.preview)

/** What Home draws under the top bar. */
internal enum class HomeSurface { LOADING, NO_ADDONS, NO_CATALOG_ADDONS, ERROR, EMPTY, LIMITED, CONTENT }

/**
 * Picks Home's surface: the skeleton ([HomeSurface.LOADING]), one of the messages, or the rows.
 * The messages other than [HomeSurface.ERROR] and the rows wait for [gateReleased], since addons may
 * still be loading from remote after a cache clear. The rows also need [presentationReady].
 *
 * Spec 206: content is what the presentation can draw, never a row the limits or filters emptied.
 * With nothing to draw and nothing pending, [HomeSurface.LIMITED] names the profile's limits when it
 * has some and a catalog did answer, else [HomeSurface.EMPTY].
 * [noAddonsError] / [noCatalogAddonsError]: the localized texts [HomeUiState.error] is compared with.
 */
internal fun homeSurface(
    uiState: HomeUiState,
    noAddonsError: String,
    noCatalogAddonsError: String,
    gateReleased: Boolean,
    presentationReady: Boolean,
): HomeSurface {
    val noTitles = uiState.catalogRows.none { it.items.isNotEmpty() }
    val hasHero = uiState.heroItems.isNotEmpty()
    val drawsRows = uiState.hasOtherRows() ||
        resolveVisibleHomeRows(uiState.homeRows, uiState.catalogRows).isNotEmpty() ||
        (uiState.heroSectionEnabled && hasHero)
    fun onceReleased(surface: HomeSurface) = if (gateReleased) surface else HomeSurface.LOADING
    return when {
        !uiState.layoutPreferencesReady -> HomeSurface.LOADING
        uiState.isLoading && !drawsRows -> HomeSurface.LOADING
        uiState.error == noAddonsError && noTitles -> onceReleased(HomeSurface.NO_ADDONS)
        uiState.error == noCatalogAddonsError && noTitles && !uiState.hasVisibleCollections() && !hasHero ->
            onceReleased(HomeSurface.NO_CATALOG_ADDONS)
        uiState.error != null && noTitles -> HomeSurface.ERROR
        drawsRows -> if (presentationReady) onceReleased(HomeSurface.CONTENT) else HomeSurface.LOADING
        uiState.homeCatalogsExpected && !uiState.firstCatalogsSettled -> HomeSurface.LOADING
        uiState.titlesLimited && uiState.catalogRows.isNotEmpty() -> onceReleased(HomeSurface.LIMITED)
        else -> onceReleased(HomeSurface.EMPTY)
    }
}
