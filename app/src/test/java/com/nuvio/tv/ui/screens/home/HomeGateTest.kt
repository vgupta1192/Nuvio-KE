package com.nuvio.tv.ui.screens.home

import androidx.compose.runtime.mutableStateOf
import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.ui.runComposition
import com.nuvio.tv.ui.util.StableList
import com.nuvio.tv.ui.util.asStable
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 145 (F18): the Home first-paint gate's early release. */
class HomeGateTest {

    /** Every precondition met by default; the cases vary the catalog clause or one precondition. */
    private fun ready(
        homeCatalogsExpected: Boolean,
        collectionsLoaded: Boolean = true,
        hasCatalogContent: Boolean = false,
        addonsSeen: Boolean = true,
        isLoading: Boolean = false,
        initialCwResolved: Boolean = true,
        modernPresentationReady: Boolean = true,
        continueWatchingDrawn: Boolean = true,
        firstCatalogsSettled: Boolean = false,
        hasOtherRows: Boolean = false,
    ) = homeGateReady(
        addonsSeen = addonsSeen,
        isLoading = isLoading,
        initialCwResolved = initialCwResolved,
        modernPresentationReady = modernPresentationReady,
        continueWatchingDrawn = continueWatchingDrawn,
        hasCatalogContent = hasCatalogContent,
        homeCatalogsExpected = homeCatalogsExpected,
        collectionsLoaded = collectionsLoaded,
        firstCatalogsSettled = firstCatalogsSettled,
        hasOtherRows = hasOtherRows,
    )

    @Test
    fun `no home catalogs expected (CW, Picked for you, collections only) releases once collections are loaded`() {
        // F18: M x A's Home; the old clause (catalogs || no addons) held this until the timeout.
        assertTrue(ready(homeCatalogsExpected = false))
    }

    @Test
    fun `no home catalogs expected holds the gate while the collections' first load is pending`() {
        // Red team r3 M1: the load's "no catalog addons" error would show before collections land.
        assertFalse(ready(homeCatalogsExpected = false, collectionsLoaded = false))
    }

    @Test
    fun `expected home catalogs hold the gate until a catalog row has items`() {
        // Also the cold-start gap: Home's rows not yet showing the queued catalogs' placeholders.
        assertFalse(ready(homeCatalogsExpected = true))
        assertTrue(ready(homeCatalogsExpected = true, hasCatalogContent = true))
        // Homes with catalogs never wait on collections.
        assertTrue(ready(homeCatalogsExpected = true, hasCatalogContent = true, collectionsLoaded = false))
    }

    @Test
    fun `first catalogs that show nothing release a Home with other rows, without the timeout`() {
        // Spec 206: a limited profile with only Continue Watching or collections left waited 5 s.
        assertTrue(ready(homeCatalogsExpected = true, firstCatalogsSettled = true, hasOtherRows = true))
        assertFalse(ready(homeCatalogsExpected = true, firstCatalogsSettled = false, hasOtherRows = true))
        assertFalse(
            ready(homeCatalogsExpected = true, firstCatalogsSettled = true, hasOtherRows = true, collectionsLoaded = false)
        )
        // Nothing else to show: the timeout decides, so late Continue Watching rows come before a message.
        assertFalse(ready(homeCatalogsExpected = true, firstCatalogsSettled = true, hasOtherRows = false))
    }

    @Test
    fun `each precondition holds the gate on both release branches`() {
        // Branch false: no catalogs expected, collections loaded. Branch true: a catalog row has items.
        for (catalogs in listOf(false, true)) {
            assertFalse(ready(homeCatalogsExpected = catalogs, hasCatalogContent = catalogs, addonsSeen = false))
            assertFalse(ready(homeCatalogsExpected = catalogs, hasCatalogContent = catalogs, isLoading = true))
            assertFalse(ready(homeCatalogsExpected = catalogs, hasCatalogContent = catalogs, initialCwResolved = false))
            assertFalse(
                ready(homeCatalogsExpected = catalogs, hasCatalogContent = catalogs, modernPresentationReady = false)
            )
            assertFalse(ready(homeCatalogsExpected = catalogs, hasCatalogContent = catalogs, continueWatchingDrawn = false))
        }
    }

    private val spring = ContinueWatchingItem.InProgress(
        WatchProgress(
            contentId = "tt9", contentType = "movie", name = "Spring", poster = null, backdrop = null, logo = null,
            videoId = "tt9", season = null, episode = null, episodeTitle = null, position = 1, duration = 10,
            lastWatched = 1
        )
    )

    private fun drawn(vararg keys: String) = ModernHomePresentationState(
        rows = keys.map { HeroCarouselRow(key = it, title = it, globalRowIndex = -1, items = StableList()) }.asStable()
    )

    /** Spec 232 F53: Picked for you was drawn alone, took the focus, and Continue Watching came in above it. */
    @Test
    fun `titles to continue hold the gate until their row is drawn, and only then`() {
        val watching = HomeUiState(continueWatchingItems = listOf(spring))
        assertFalse(watching.continueWatchingDrawn(drawn("scout_picks")))
        assertTrue(watching.continueWatchingDrawn(drawn(MODERN_CONTINUE_WATCHING_ROW_KEY, "scout_picks")))
        // Nothing to continue (never started, or a limit emptied it), or the row is off: nothing to wait for.
        assertTrue(HomeUiState().continueWatchingDrawn(drawn("scout_picks")))
        assertTrue(watching.copy(continueWatchingEnabled = false).continueWatchingDrawn(drawn("scout_picks")))
    }

    @Test
    fun `a Home whose row never comes opens at the timeout`() {
        var released = false
        val opened = mutableListOf<Boolean>()
        runComposition({ released = rememberHomeGateReleased(ready = false, timeoutMs = 1_000) { opened += it } }) {
            settle()
            assertFalse(released)
            delay(1_200)
            settle()
        }
        assertTrue(released)
        assertEquals("timed out, once", listOf(true), opened)
    }

    @Test
    fun `the gate opens as soon as Home is ready and stays open`() {
        val ready = mutableStateOf(false)
        var released = false
        val opened = mutableListOf<Boolean>()
        runComposition({ released = rememberHomeGateReleased(ready.value, timeoutMs = 60_000) { opened += it } }) {
            settle()
            assertFalse(released)
            for (now in listOf(true, false, true)) {
                ready.value = now
                settle()
                settle() // the effect's own write comes a pass later
                assertTrue("ready=$now", released)
            }
        }
        assertEquals("not by the timeout, once", listOf(false), opened)
    }
}
