package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.profile.ActiveRatingCap
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tracking.TrackingAccount
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.simkl.FakeClock
import com.nuvio.tv.data.simkl.accountStore
import com.nuvio.tv.domain.model.ContentRatingCap
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 166 W3e: the active profile's WeTrakr Home rows (mockup G2), what they read, and their pages. */
class WeTrakrHomeRowsTest {
    @get:Rule val folder = TemporaryFolder()

    private val engine = FakeWeTrakrEngine()
    private val clock = FakeClock()
    private val client = weTrakrClient(engine, clock)
    private val accounts = accountStore()
    private val quota = WeTrakrQuota { clock.now }
    private val session = WeTrakrSession(client, WeTrakrTokens(client, accounts, quota) { clock.now }, quota)
    private val store by lazy { WeTrakrSyncStore(folder.root, Dispatchers.Unconfined) }
    private val profile = MutableStateFlow(1)
    private val profileManager = mockk<ProfileManager> {
        every { activeProfileId } returns profile
        every { activeProfileReady } returns MutableStateFlow(true)
    }
    private var cap: ContentRatingCap? = null
    private val ratingCap = mockk<ActiveRatingCap> { coEvery { current() } answers { cap } }
    private val admitted = mutableListOf<List<String>>()
    private var hidden = emptySet<String>()
    private val layout = mockk<LayoutPreferenceDataStore> {
        coEvery { admitMdbListKeys(any(), any()) } answers { admitted += secondArg<List<String>>(); hidden }
    }

    private fun TestScope.homeRows() =
        WeTrakrHomeRows(session, store, accounts, profileManager, ratingCap, layout, this) { clock.now }

    private suspend fun signedIn(revoked: Boolean = false, profileId: Int = 1) {
        accounts.save(profileId, TrackingProviderId.WETRAKR, TrackingAccount("at", "rt", clock.now + 7 * DAY_MS, "arshad", revoked = revoked))
    }

    private fun paths() = engine.calls.map { it.path }

    @Test
    fun `a refresh admits the own lists, then reads only the shown lists' first pages`() = runTest {
        signedIn()
        hidden = setOf("wetrakr_8")
        engine.reply(200, INDEX)
        engine.reply(200, PAGE, mapOf("X-Pagination-Page-Count" to "2"))
        engine.reply(200, "[]")
        val rows = homeRows()
        rows.refresh()
        advanceUntilIdle()

        assertEquals(listOf(listOf("wetrakr_7", "wetrakr_8", "wetrakr_10")), admitted)
        assertEquals(listOf("/sync/lists", "/sync/lists/7/items", "/sync/lists/10/items"), paths())
        assertEquals("1", engine.calls[1].query("page"))
        assertEquals("100", engine.calls[1].query("limit"))
        val state = rows.rows().first { it.rows.size == 2 }
        assertEquals(listOf("wetrakr_7", "wetrakr_8", "wetrakr_10"), state.keys)
        val sunday = state.rows.getValue("wetrakr_7")
        assertEquals("Sunday night films", sunday.catalogName)
        assertEquals("WeTrakr", sunday.addonName)
        assertEquals(listOf("tt0133093", "tmdb:1396"), sunday.items.map { it.id })
        assertEquals(listOf("movie", "series"), sunday.items.map { it.apiType })
        assertEquals("https://image.tmdb.org/t/p/w500/m.jpg", sunday.items[0].poster)
        assertTrue(sunday.hasMore)
        assertTrue(sunday.supportsSkip)
        assertEquals(1, sunday.currentPage)
        assertTrue(sunday.isWeTrakrHomeRow())
        assertFalse(state.rows.getValue("wetrakr_10").hasMore)
        assertEquals(listOf(7L, 8L, 10L), rows.index().first()!!.map { it.id })
    }

    @Test
    fun `a capped profile shows no row and sends nothing`() = runTest {
        signedIn()
        cap = ContentRatingCap.STRICTEST
        val rows = homeRows()
        rows.refresh()
        advanceUntilIdle()
        assertEquals(WeTrakrHomeRowsState(), rows.rows().first())
        assertEquals(null, rows.index().first())
        assertTrue(engine.calls.isEmpty())
        assertTrue(admitted.isEmpty())
    }

    @Test
    fun `a revoked sign-in hides every row at once`() = runTest {
        signedIn()
        hidden = setOf("wetrakr_8", "wetrakr_10")
        engine.reply(200, INDEX)
        engine.reply(200, PAGE)
        val rows = homeRows()
        rows.refresh()
        advanceUntilIdle()
        rows.rows().first { it.rows.size == 1 }
        signedIn(revoked = true)
        assertEquals(WeTrakrHomeRowsState(), rows.rows().first { it.rows.isEmpty() })
        assertEquals(null, rows.index().first())
    }

    @Test
    fun `within its floors nothing is sent, past them the index is read again and a page only when its list changed`() = runTest {
        signedIn()
        hidden = setOf("wetrakr_8", "wetrakr_10")
        engine.reply(200, INDEX)
        engine.reply(200, PAGE)
        val rows = homeRows()
        rows.refresh()
        advanceUntilIdle()
        val sent = engine.calls.size

        rows.refresh()
        advanceUntilIdle()
        assertEquals(sent, engine.calls.size)

        clock.now += WeTrakrHomeRows.INDEX_FLOOR_MS
        engine.reply(200, INDEX) // same stamps: the first page kept
        rows.refresh()
        advanceUntilIdle()
        assertEquals(listOf("/sync/lists"), paths().drop(sent))

        clock.now += WeTrakrHomeRows.INDEX_FLOOR_MS
        engine.reply(200, INDEX.replace("\"items_count\":41", "\"items_count\":42"))
        engine.reply(200, PAGE)
        rows.refresh()
        advanceUntilIdle()
        assertEquals(listOf("/sync/lists", "/sync/lists", "/sync/lists/7/items"), paths().drop(sent))
    }

    @Test
    fun `a failed index serves nothing and waits the retry floor`() = runTest {
        signedIn()
        engine.reply(404, "{}")
        val rows = homeRows()
        rows.refresh()
        advanceUntilIdle()
        val sent = engine.calls.size
        assertEquals(emptyList<WeTrakrHomeList>(), rows.index().first())
        rows.refresh()
        advanceUntilIdle()
        assertEquals(sent, engine.calls.size)

        clock.now += WeTrakrHomeRows.RETRY_MS
        engine.reply(200, "[]")
        rows.refresh()
        advanceUntilIdle()
        assertEquals(listOf("/sync/lists"), paths().drop(sent))
    }

    @Test
    fun `a new sign-in on the profile drops the old rows and reads again, and no page is sent for the old grant`() = runTest {
        signedIn()
        hidden = setOf("wetrakr_8", "wetrakr_10")
        engine.reply(200, INDEX)
        engine.reply(200, PAGE, mapOf("X-Pagination-Page-Count" to "2"))
        val rows = homeRows()
        rows.refresh()
        advanceUntilIdle()
        rows.rows().first { it.rows.size == 1 }
        val sent = engine.calls.size

        store.clear(1) // what a new grant does
        rows.loadMore("wetrakr_7") // the row belongs to the old grant
        advanceUntilIdle()
        assertEquals(sent, engine.calls.size)

        engine.reply(200, "[]")
        rows.refresh()
        advanceUntilIdle()
        assertEquals(listOf("/sync/lists"), paths().drop(sent))
        assertEquals(WeTrakrHomeRowsState(), rows.rows().first())
    }

    @Test
    fun `another profile shows none of this one's rows, and coming back re-sends nothing inside the floors`() = runTest {
        signedIn()
        signedIn(profileId = 2)
        hidden = setOf("wetrakr_8", "wetrakr_10")
        engine.reply(200, INDEX)
        engine.reply(200, PAGE)
        val rows = homeRows()
        rows.refresh()
        advanceUntilIdle()
        rows.rows().first { it.rows.size == 1 }

        profile.value = 2
        assertEquals(WeTrakrHomeRowsState(), rows.rows().first())
        val before = engine.calls.size
        engine.reply(200, "[]")
        rows.refresh()
        advanceUntilIdle()
        assertEquals(listOf("/sync/lists"), paths().drop(before)) // profile 2's own index
        assertEquals(WeTrakrHomeRowsState(), rows.rows().first())
        val sent = engine.calls.size

        profile.value = 1
        rows.refresh()
        advanceUntilIdle()
        assertEquals(sent, engine.calls.size)
        assertEquals(listOf("tt0133093", "tmdb:1396"), rows.rows().first { it.rows.size == 1 }.rows.getValue("wetrakr_7").items.map { it.id })
    }

    @Test
    fun `a page of only episodes reads on, a page of titles all seen ends the row`() = runTest {
        signedIn()
        hidden = setOf("wetrakr_8", "wetrakr_10")
        engine.reply(200, INDEX)
        engine.reply(200, """[{"type":"episode","id":5,"title":"Pilot","ids":{"tmdb":62085}}]""", mapOf("X-Pagination-Page-Count" to "3"))
        val rows = homeRows()
        rows.refresh()
        advanceUntilIdle()
        assertTrue(rows.rows().first { it.rows.size == 1 }.rows.getValue("wetrakr_7").hasMore)

        engine.reply(200, PAGE, mapOf("X-Pagination-Page-Count" to "3"))
        rows.loadMore("wetrakr_7")
        advanceUntilIdle()
        assertTrue(rows.rows().first { it.rows["wetrakr_7"]?.currentPage == 2 }.rows.getValue("wetrakr_7").hasMore)

        engine.reply(200, PAGE, mapOf("X-Pagination-Page-Count" to "3")) // page ignored: the same titles again
        rows.loadMore("wetrakr_7")
        advanceUntilIdle()
        val ended = rows.rows().first { it.rows["wetrakr_7"]?.currentPage == 3 }.rows.getValue("wetrakr_7")
        assertFalse(ended.hasMore)
        assertEquals(2, ended.items.size)
    }

    @Test
    fun `a next page appends only new titles, a failure leaves the row to retry, and an ended row never pages`() = runTest {
        signedIn()
        hidden = setOf("wetrakr_8", "wetrakr_10")
        engine.reply(200, INDEX)
        engine.reply(200, PAGE, mapOf("X-Pagination-Page-Count" to "2"))
        val rows = homeRows()
        rows.refresh()
        advanceUntilIdle()

        engine.reply(404, "{}")
        rows.loadMore("wetrakr_7")
        advanceUntilIdle()
        val failed = rows.rows().first { it.rows["wetrakr_7"]?.isLoading == false }.rows.getValue("wetrakr_7")
        assertEquals(2, failed.items.size)
        assertTrue(failed.hasMore)

        engine.reply(200, NEXT_PAGE, mapOf("X-Pagination-Page-Count" to "2"))
        rows.loadMore("wetrakr_7")
        advanceUntilIdle()
        val paged = rows.rows().first { it.rows["wetrakr_7"]?.currentPage == 2 }.rows.getValue("wetrakr_7")
        assertEquals(listOf("tt0133093", "tmdb:1396", "tt0234215"), paged.items.map { it.id })
        assertFalse(paged.hasMore)
        assertEquals("2", engine.calls.last().query("page"))

        val sent = engine.calls.size
        rows.loadMore("wetrakr_7")
        rows.loadMore("wetrakr_8")
        advanceUntilIdle()
        assertEquals(sent, engine.calls.size)

        rows.refresh() // inside every floor: nothing sent, the loaded pages stay
        advanceUntilIdle()
        assertEquals(sent, engine.calls.size)
        assertEquals(2, rows.rows().first().rows.getValue("wetrakr_7").currentPage)
    }

    @Test
    fun `the index keeps own unlocked lists, static and dynamic`() {
        val lists = weTrakrHomeLists(INDEX)
        assertEquals(listOf(7L, 8L, 10L), lists.map { it.id })
        assertEquals(listOf(false, false, true), lists.map { it.dynamic })
        assertEquals(listOf(41, 12, 80), lists.map { it.itemCount })
        assertEquals("2026-12-01T10:00:00Z", lists[0].updatedAt)
    }

    @Test
    fun `only WeTrakr's own rows count as WeTrakr rows`() {
        assertTrue(isWeTrakrHomeRow("wetrakr", "", "wetrakr_4"))
        assertFalse(isWeTrakrHomeRow("wetrakr", "https://wetrakr.example", "wetrakr_4"))
        assertFalse(isWeTrakrHomeRow("wetrakr", "", "wetrakr_movie_top"))
        assertFalse(isWeTrakrHomeRow("other", "", "wetrakr_4"))
        assertFalse(isWeTrakrHomeRow("wetrakr", "", "wetrakr_0"))
    }

    private companion object {
        const val DAY_MS = 86_400_000L
        const val INDEX = """[
            {"id":7,"name":"Sunday night films","kind":"static","items_count":41,"list_updated_at":"2026-12-01T10:00:00Z",
             "permissions":{"is_owner":true}},
            {"id":8,"name":"Blender shorts","kind":"static","total_items":12},
            {"id":9,"name":"Shared with me","kind":"static","items_count":3,"permissions":{"is_owner":false}},
            {"id":10,"name":"Auto","kind":"dynamic","items_count":80},
            {"id":11,"name":"Over quota","kind":"static","items_count":5,"locked":true},
            {"name":"no id"}
        ]"""
        const val PAGE = """[
            {"type":"movie","id":126,"title":"The Matrix","ids":{"imdb":"tt0133093","tmdb":603},"poster_path":"/m.jpg",
             "release_date":"1999-03-31"},
            {"type":"show","id":900,"title":"Breaking Bad","ids":{"tmdb":1396}},
            {"type":"episode","id":5,"title":"Pilot","ids":{"tmdb":62085}}
        ]"""
        const val NEXT_PAGE = """[
            {"type":"movie","id":126,"title":"The Matrix","ids":{"imdb":"tt0133093"}},
            {"type":"movie","id":127,"title":"The Matrix Reloaded","ids":{"imdb":"tt0234215"}}
        ]"""
    }
}
