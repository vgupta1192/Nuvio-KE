package com.nuvio.tv.ui.screens.home

import android.content.Context
import com.nuvio.tv.core.contentfilter.ActiveFilter
import com.nuvio.tv.core.contentfilter.TagState
import com.nuvio.tv.core.contentfilter.TitleTagLookup
import com.nuvio.tv.core.scout.ScoutRowItem
import com.nuvio.tv.data.repository.CatalogRatingFilter
import com.nuvio.tv.domain.contentfilter.ContentFilter
import com.nuvio.tv.domain.contentfilter.FilterPack
import com.nuvio.tv.domain.contentfilter.PackWord
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.CollectionFolder
import com.nuvio.tv.domain.model.ContentRatingCap
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.legacyKey
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 206: what Home draws, from loaded catalogs through the limits and filters to [homeSurface]. */
class HomeSurfaceTest {

    private val context = mockk<Context>(relaxed = true)
    private val ratingFilter = CatalogRatingFilter(mockk(), mockk())
    private val words = ContentFilter(listOf(FilterPack("gambling", words = listOf(PackWord("casino")))))
    private val keywords = ContentFilter(listOf(FilterPack("horror", keywordIds = setOf(1))))

    private fun item(id: String, rating: String?, name: String = id) = MetaPreview(
        id = id, type = ContentType.MOVIE, name = name, poster = null, posterShape = PosterShape.POSTER,
        background = "https://img.example/$id.jpg", logo = null, description = null, releaseInfo = null,
        imdbRating = null, genres = emptyList(), ageRating = rating
    )

    private fun row(catalogId: String, vararg items: MetaPreview) = CatalogRow(
        addonId = "addon", addonName = "Addon", addonBaseUrl = "https://addon.example", catalogId = catalogId,
        catalogName = catalogId, type = ContentType.MOVIE, items = items.toList()
    )

    private val cw = ContinueWatchingItem.InProgress(
        WatchProgress(
            contentId = "tt9", contentType = "movie", name = "Spring", poster = null, backdrop = null, logo = null,
            videoId = "tt9", season = null, episode = null, episodeTitle = null, position = 1, duration = 10,
            lastWatched = 1
        )
    )

    private fun active(filter: ContentFilter, preview: Boolean = false) = ActiveFilter(filter, preview)

    /** Tags are never cached; [waiting] = a lookup may still come, else words alone judge a title. */
    private fun drawFilter(active: ActiveFilter, waiting: Boolean): HomeDrawFilter? {
        val lookup = mockk<TitleTagLookup>(relaxed = true) {
            every { state(any()) } returns if (waiting) TagState.Undecided else TagState.WordsOnly
            every { tmdbKey(any()) } returns null
        }
        return HomeDrawFilter.of(active, lookup)
    }

    /** Home's state once every catalog in [loaded] has loaded, as updateCatalogRowsPipeline publishes it. */
    private suspend fun settledState(
        loaded: List<CatalogRow>,
        cap: ContentRatingCap? = null,
        filter: ActiveFilter? = null,
        waitingForTags: Boolean = false,
        continueWatching: List<ContinueWatchingItem> = emptyList(),
        collections: List<Collection> = emptyList(),
    ): HomeUiState {
        val drawn = drawCatalogRows(loaded.map { ratingFilter.filter(it, cap, lookUpUnratedSeries = false) }, filter?.let { drawFilter(it, waitingForTags) })
        val homeRows = collections.map(HomeRow::CollectionRow) + drawn.displayRows.mapNotNull {
            catalogHomeRow(it, held = it.legacyKey() in drawn.heldRowKeys, lazyPlaceholder = null, "Movie", "Series")
        }
        return HomeUiState(
            catalogRows = drawn.displayRows,
            heroItems = drawn.heroItems,
            homeRows = homeRows,
            continueWatchingItems = continueWatching,
            isLoading = false,
            layoutPreferencesReady = true,
            installedAddonsCount = 1,
            homeCatalogsExpected = true,
            collectionsLoaded = true,
            firstCatalogsSettled = firstCatalogsSettled(homeRows, laterCatalogKeys = emptySet()),
            titlesLimited = titlesLimited(cap, filter)
        )
    }

    /** A catalog of the running load that has not answered. */
    private fun waiting(catalogId: String) = HomeRow.PlaceholderCatalog(
        catalogKey = catalogId, stableCatalogKey = catalogId, addonId = "addon", addonName = "Addon",
        addonBaseUrl = "https://addon.example", catalogId = catalogId, catalogName = catalogId, apiType = "movie",
        displayTitle = catalogId
    )

    private fun presentationOf(state: HomeUiState) = buildModernHomePresentation(
        input = ModernHomePresentationInput(
            homeRows = state.homeRows,
            catalogRows = state.catalogRows,
            continueWatchingItems = state.continueWatchingItems,
            upcomingItems = state.upcomingItems,
            useLandscapePosters = false,
            showCatalogTypeSuffix = false,
            showAddonName = false,
            showFullReleaseDate = false,
            localeTag = "",
            heroItems = state.heroItems,
            scoutPicks = state.scoutPicks
        ),
        cache = ModernCarouselRowBuildCache(),
        context = context
    )

    private fun surfaceOf(state: HomeUiState, gateReleased: Boolean = true) = homeSurface(
        uiState = state,
        noAddonsError = NO_ADDONS,
        noCatalogAddonsError = NO_CATALOG_ADDONS,
        gateReleased = gateReleased,
        presentationReady = presentationOf(state).rows.list.isNotEmpty()
    )

    private val teenRows = listOf(row("top", item("tt1", "PG-13"), item("tt2", null)), row("new", item("tt3", "TV-14")))

    @Test
    fun `an age limit that hides every title says so once the gate releases`() = runTest {
        val state = settledState(teenRows, cap = ContentRatingCap.ALL_AGES)
        assertTrue(state.catalogRows.size == 2 && state.catalogRows.all { it.items.isEmpty() })
        assertEquals(HomeSurface.LIMITED, surfaceOf(state))
        assertEquals(HomeSurface.LOADING, surfaceOf(state, gateReleased = false))
    }

    @Test
    fun `content filters that hide every title say so`() = runTest {
        val rows = listOf(row("top", item("tt1", "G", name = "Casino Night")))
        val state = settledState(rows, filter = active(words))
        assertEquals(HomeSurface.LIMITED, surfaceOf(state))
    }

    @Test
    fun `catalogs with no titles never blame limits the profile does not have`() = runTest {
        assertEquals(HomeSurface.EMPTY, surfaceOf(settledState(listOf(row("top")))))
        // Previewing another profile's filters marks titles, it hides none.
        assertEquals(HomeSurface.EMPTY, surfaceOf(settledState(listOf(row("top")), filter = active(words, preview = true))))
    }

    @Test
    fun `no addons left is said even with hidden rows still in memory`() = runTest {
        val state = settledState(teenRows, cap = ContentRatingCap.ALL_AGES).copy(error = NO_ADDONS, homeCatalogsExpected = false)
        assertEquals(HomeSurface.NO_ADDONS, surfaceOf(state))
    }

    @Test
    fun `catalogs that all failed never blame the limits`() = runTest {
        assertEquals(HomeSurface.EMPTY, surfaceOf(settledState(emptyList(), cap = ContentRatingCap.ALL_AGES)))
    }

    @Test
    fun `no message while a catalog has not answered`() = runTest {
        val hidden = settledState(teenRows, cap = ContentRatingCap.ALL_AGES)
        assertEquals(HomeSurface.CONTENT, surfaceOf(hidden.copy(homeRows = listOf(waiting("later")))))
        // A reload has started and its first row pass has not run.
        assertEquals(HomeSurface.LOADING, surfaceOf(hidden.copy(firstCatalogsSettled = false)))
    }

    @Test
    fun `the first catalogs settle once only later ones are waiting`() {
        val rows = listOf(waiting("first"), waiting("later"))
        assertFalse(firstCatalogsSettled(rows, laterCatalogKeys = setOf("later")))
        assertTrue(firstCatalogsSettled(rows.drop(1), laterCatalogKeys = setOf("later")))
    }

    @Test
    fun `no message while the rows to draw are still being built`() = runTest {
        val state = settledState(teenRows, ContentRatingCap.ALL_AGES, continueWatching = listOf(cw))
        assertEquals(HomeSurface.LOADING, homeSurface(state, NO_ADDONS, NO_CATALOG_ADDONS, gateReleased = true, presentationReady = false))
    }

    @Test
    fun `Upcoming or Picked for you beside hidden catalogs shows Home's rows`() = runTest {
        val hidden = settledState(teenRows, cap = ContentRatingCap.ALL_AGES)
        assertEquals(HomeSurface.CONTENT, surfaceOf(hidden.copy(upcomingItems = listOf(cw))))
        assertEquals(HomeSurface.CONTENT, surfaceOf(hidden.copy(scoutPicks = listOf(ScoutRowItem(item("tt5", "G"), reason = "Spring")))))
    }

    @Test
    fun `titles still waiting for their tags keep their rows as placeholders`() = runTest {
        val state = settledState(teenRows, filter = active(keywords), waitingForTags = true)
        assertTrue(state.homeRows.all { it is HomeRow.PlaceholderCatalog })
        assertFalse(state.firstCatalogsSettled)
        assertEquals(HomeSurface.CONTENT, surfaceOf(state))
        assertEquals(HomeSurface.LOADING, surfaceOf(state, gateReleased = false))
    }

    @Test
    fun `Continue Watching or a title in the limit shows Home's rows`() = runTest {
        val capped = ContentRatingCap.ALL_AGES
        assertEquals(HomeSurface.CONTENT, surfaceOf(settledState(teenRows, capped, continueWatching = listOf(cw))))
        assertEquals(HomeSurface.CONTENT, surfaceOf(settledState(teenRows + row("kids", item("tt4", "G")), capped)))
    }

    @Test
    fun `a collection beside hidden catalogs shows Home's rows`() = runTest {
        val family = Collection(id = "c1", title = "Family night", folders = listOf(CollectionFolder(id = "f1", title = "Shorts")))
        val state = settledState(teenRows, ContentRatingCap.ALL_AGES, collections = listOf(family))
        assertEquals(HomeSurface.CONTENT, surfaceOf(state))
    }

    @Test
    fun `an imported collection with no folders counts as nothing to show`() = runTest {
        val state = settledState(emptyList(), collections = listOf(Collection(id = "c1", title = "Family night")))
        assertFalse(state.hasOtherRows())
        assertEquals(HomeSurface.EMPTY, surfaceOf(state))
    }

    @Test
    fun `with nothing loaded each message waits for the gate, an error does not`() {
        val none = HomeUiState(isLoading = false, layoutPreferencesReady = true)
        val cases = mapOf(
            none to HomeSurface.EMPTY,
            none.copy(error = NO_ADDONS) to HomeSurface.NO_ADDONS,
            none.copy(error = NO_CATALOG_ADDONS) to HomeSurface.NO_CATALOG_ADDONS
        )
        cases.forEach { (state, surface) ->
            assertEquals(surface, surfaceOf(state))
            assertEquals(HomeSurface.LOADING, surfaceOf(state, gateReleased = false))
        }
        assertEquals(HomeSurface.ERROR, surfaceOf(none.copy(error = "timeout"), gateReleased = false))
        assertEquals(HomeSurface.LOADING, surfaceOf(none.copy(isLoading = true)))
        assertEquals(HomeSurface.LOADING, surfaceOf(none.copy(layoutPreferencesReady = false)))
    }

    private companion object {
        const val NO_ADDONS = "No addons installed"
        const val NO_CATALOG_ADDONS = "No catalog addons installed"
    }
}
