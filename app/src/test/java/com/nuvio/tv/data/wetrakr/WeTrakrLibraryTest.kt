package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.tracking.TrackingAccount
import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.core.tracking.TrackingHistoryItem
import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.core.tracking.TrackingMediaKind
import com.nuvio.tv.core.tracking.TrackingMediaReference
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.data.simkl.FakeClock
import com.nuvio.tv.data.simkl.accountStore
import com.nuvio.tv.domain.model.LibraryEntryInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 166 W2a: WeTrakr as the Library source (every status list, safe adds, moves and removals, transfer reads). */
@OptIn(ExperimentalCoroutinesApi::class)
class WeTrakrLibraryTest {
    @get:Rule val folder = TemporaryFolder()

    private val engine = FakeWeTrakrEngine()
    private val clock = FakeClock()
    private val client = weTrakrClient(engine, clock)
    private val accounts = accountStore()
    private val quota = WeTrakrQuota { clock.now }
    private val session = WeTrakrSession(client, WeTrakrTokens(client, accounts, quota) { clock.now }, quota)
    private val store by lazy { WeTrakrSyncStore(folder.root, Dispatchers.Unconfined) }
    private val pending by lazy { WeTrakrPendingMarks(folder.root, Dispatchers.Unconfined) }
    private val writer by lazy { WeTrakrHistoryWriter(session, pending, { clock.now }) }

    /** Run as the sync's replay step: a mark that goes after a Library write read the send count, before its turn. */
    private var markDuringSync = false
    private val sync by lazy {
        WeTrakrSync(session, store, accounts, replayPending = {
            if (markDuringSync) {
                markDuringSync = false
                writer.addToHistory(1, listOf(TrackingHistoryItem(TrackingMediaReference(TrackingMediaKind.MOVIE, ids = TrackingExternalIds(imdb = "tt0000009")))))
            }
        }) { clock.now }
    }

    private fun TestScope.library() =
        WeTrakrTrackingLibraryProvider(store, sync, writer, MutableStateFlow(1), backgroundScope, Dispatchers.Unconfined) { clock.now }

    /** Signed in, with a synced snapshot the next user-asked sync finds quiet (one activities call, [quiet]). */
    private suspend fun synced(snapshot: WeTrakrSnapshot) {
        accounts.save(1, TrackingProviderId.WETRAKR, TrackingAccount("at", "rt", clock.now + 7 * DAY_MS, "arshad"))
        store.saveIf(1, store.generation(1), snapshot.copy(activities = mapOf("all" to MARK), journalMark = MARK, lastFullSyncEpochMs = clock.now))
    }

    private fun quiet() = engine.reply(200, """{"all":"$MARK","movies":{}}""")

    private fun posts() = engine.calls.filter { it.method == WeTrakrHttpMethod.POST }

    private fun body(call: WeTrakrSentCall) = Json.parseToJsonElement(call.body!!)

    private fun json(text: String) = Json.parseToJsonElement(text)

    private fun entry(type: WeTrakrMediaType, ids: WeTrakrIds, title: String, at: String, poster: String? = null) =
        WeTrakrListEntry(type, ids, title, 2020, poster, at)

    private val matrix = entry(WeTrakrMediaType.MOVIE, WeTrakrIds(10, "tt0133093", 603), "The Matrix", "2026-03-01T00:00:00Z", "/m.jpg")
    private val bluey = entry(WeTrakrMediaType.SHOW, WeTrakrIds(20, "tt7678620"), "Bluey", "2026-02-01T00:00:00Z")
    private val gumball = entry(WeTrakrMediaType.SHOW, WeTrakrIds(30, tvdb = 85), "Gumball", "2026-01-01T00:00:00Z")

    private fun input(id: String, type: String = "series", title: String = "Title") =
        LibraryEntryInput(itemId = id, itemType = type, title = title, releaseInfo = "2021")

    // Reads

    @Test
    fun `the library lists every status, newest first, a show on Watched as the list it is on now`() = runTest {
        synced(
            WeTrakrSnapshot(
                lists = mapOf(
                    WeTrakrStatus.WATCHED to listOf(matrix, bluey.copy(listedAt = "2026-04-01T00:00:00Z")),
                    WeTrakrStatus.WAITING to listOf(bluey),
                    WeTrakrStatus.PLANNING to listOf(gumball),
                    // Only WeTrakr's own id: nothing KE can open.
                    WeTrakrStatus.DROPPED to listOf(entry(WeTrakrMediaType.SHOW, WeTrakrIds(40), "Anime", "2026-05-01T00:00:00Z"))
                )
            )
        )

        val items = library().items.first()

        assertEquals(listOf("tt0133093", "tt7678620", "tvdb:85"), items.map { it.id })
        assertEquals(listOf(TrackingListStatus.COMPLETED, TrackingListStatus.WAITING, TrackingListStatus.PLAN_TO_WATCH), items.map { it.trackerList })
        assertEquals(listOf("movie", "series", "series"), items.map { it.type })
        assertEquals("https://image.tmdb.org/t/p/w500/m.jpg", items.first().poster)
        assertEquals("2020", items.first().releaseInfo)
        assertTrue(library().isInLibrary("tmdb:603", "movie").first())
        // TMDB numbers films and shows apart.
        assertFalse(library().isInLibrary("tmdb:603", "series").first())
        assertFalse(library().isInLibrary("mal:1", "series").first())
    }

    @Test
    fun `the listing counts a show's watched episodes, its ids filled in from the list rows`() = runTest {
        synced(
            WeTrakrSnapshot(
                lists = mapOf(WeTrakrStatus.WATCHING to listOf(bluey)),
                watchedEpisodes = listOf(
                    WeTrakrWatchedEpisode(1, 20, WeTrakrIds(20), 1, 1),
                    WeTrakrWatchedEpisode(2, 20, WeTrakrIds(20), 1, 2)
                )
            )
        )

        val listing = library().listing(1, input("tt7678620"))

        assertEquals(WeTrakrListing(TrackingListStatus.WATCHING, onWatched = false, watched = 2), listing)
        assertTrue(listing.removalNeedsConfirm)
        assertEquals(WeTrakrListing(null), library().listing(1, input("tt0000001")))
    }

    @Test
    fun `a transfer reads the synced library with its ids`() = runTest {
        synced(WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.WATCHED to listOf(matrix))))
        quiet()

        val read = library().readLibrary(1).single()

        assertEquals("tt0133093", read.entry.id)
        assertEquals(setOf("tt0133093", "tmdb:603"), read.externalIds)
    }

    @Test
    fun `nothing is read or written without a synced library`() = runTest {
        // Never signed in: the sync does not run.
        try {
            library().readLibrary(1)
            fail("read without a sync")
        } catch (_: WeTrakrException) {
        }
        try {
            library().setInLibrary(1, input("tt7678620"), true)
            fail("write without a sync")
        } catch (_: WeTrakrException) {
        }
        assertTrue(engine.calls.isEmpty())
    }

    // Adds

    @Test
    fun `an add puts an unlisted title on planning by its ids and shows it at once`() = runTest {
        synced(WeTrakrSnapshot())
        quiet()
        engine.reply(200, """{"added":{"shows":1}}""")
        val library = library()

        library.setInLibrary(1, input("tt7678620", title = "Bluey"), true)

        val sent = posts().single()
        assertEquals("/sync/tracking", sent.path)
        assertEquals(json("""{"shows":[{"ids":{"imdb":"tt7678620"},"status":"planning"}]}"""), body(sent))
        assertEquals(TrackingListStatus.PLAN_TO_WATCH, library.items.first().single().trackerList)
        assertTrue(library.isInLibrary("tt7678620", "series").first())
    }

    @Test
    fun `an add never moves a listed title`() = runTest {
        synced(WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.WATCHED to listOf(matrix))))
        quiet()
        val library = library()

        library.setInLibrary(1, input("tt0133093", type = "movie"), true)

        assertTrue(posts().isEmpty())
        assertEquals(TrackingListStatus.COMPLETED, library.items.first().single().trackerList)
    }

    @Test
    fun `a mark sent while the add synced makes it decide again from a fresh pull`() = runTest {
        synced(WeTrakrSnapshot())
        markDuringSync = true
        engine.reply(200, "{}") // the mark
        quiet() // the add's sync
        quiet() // the fresh pull under the writer lock
        engine.reply(200, "{}") // the add

        library().setInLibrary(1, input("tt7678620"), true)

        assertEquals(
            listOf("/sync/tracking", "/sync/last_activities", "/sync/last_activities", "/sync/tracking"),
            engine.calls.map { it.path }
        )
    }

    @Test
    fun `a title WeTrakr cannot match fails the add`() = runTest {
        synced(WeTrakrSnapshot())
        quiet()
        engine.reply(200, """{"notFound":{"shows":[{"ids":{"imdb":"tt7678620"}}]}}""")

        try {
            library().setInLibrary(1, input("tt7678620"), true)
            fail("not found")
        } catch (_: WeTrakrUnmatchableException) {
        }
        try {
            library().setInLibrary(1, input("mal:1"), true)
            fail("no id WeTrakr takes")
        } catch (_: WeTrakrUnmatchableException) {
        }
    }

    // Moves

    @Test
    fun `a move writes the new status by WeTrakr's id, a film's Watched as a real watch`() = runTest {
        synced(WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.PLANNING to listOf(matrix))))
        quiet()
        engine.reply(200, "{}")
        val library = library()

        val before = library.moveToList(1, input("tt0133093", type = "movie"), TrackingListStatus.COMPLETED)

        assertEquals(TrackingListStatus.PLAN_TO_WATCH, before)
        assertEquals(json("""{"movies":[{"id":10,"status":"watched"}],"allow_rewatch":true}"""), body(posts().single()))
        assertEquals(TrackingListStatus.COMPLETED, library.items.first().single().trackerList)
    }

    @Test
    fun `a show's Watched marks only unwatched episodes, and its current list sends nothing`() = runTest {
        synced(WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.WATCHING to listOf(bluey))))
        quiet()
        engine.reply(200, "{}")
        quiet()
        val library = library()

        library.moveToList(1, input("tt7678620"), TrackingListStatus.COMPLETED)
        assertEquals(json("""{"shows":[{"id":20,"status":"watched"}],"allow_rewatch":false}"""), body(posts().single()))

        synced(WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.WATCHING to listOf(bluey))))
        library.moveToList(1, input("tt7678620"), TrackingListStatus.WATCHING)
        assertEquals(1, posts().size)
    }

    @Test
    fun `statuses WeTrakr does not let an app write are refused with nothing sent`() = runTest {
        synced(WeTrakrSnapshot())
        val library = library()
        for ((id, type, list) in listOf(
            Triple("tt7678620", "series", TrackingListStatus.WAITING),
            Triple("tt0133093", "movie", TrackingListStatus.WATCHING),
            Triple("tt0133093", "movie", TrackingListStatus.ON_HOLD)
        )) {
            try {
                library.moveToList(1, input(id, type), list)
                fail("$list on $type")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertTrue(engine.calls.isEmpty())
        assertNull(writableStatus(TrackingListStatus.WAITING, WeTrakrMediaType.SHOW))
        assertEquals(WeTrakrStatus.HOLD, writableStatus(TrackingListStatus.ON_HOLD, WeTrakrMediaType.SHOW))
    }

    // Removals

    @Test
    fun `a title without plays leaves its list with one remove of that status`() = runTest {
        synced(WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.PLANNING to listOf(gumball))))
        quiet()
        engine.reply(200, "{}")
        val library = library()

        library.setInLibrary(1, input("tvdb:85"), false)

        val sent = posts().single()
        assertEquals("/sync/tracking/remove", sent.path)
        assertEquals(json("""{"shows":[{"id":30,"status":"planning"}]}"""), body(sent))
        assertTrue(library.items.first().isEmpty())
    }

    @Test
    fun `a removal that deletes plays is refused until the user agreed to exactly that`() = runTest {
        synced(WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.WATCHED to listOf(matrix))))
        quiet()
        val library = library()

        val asked = try {
            library.setInLibrary(1, input("tt0133093", type = "movie"), false)
            null
        } catch (failure: WeTrakrRemovalNeedsConfirmException) {
            failure.listing
        }
        assertEquals(WeTrakrListing(TrackingListStatus.COMPLETED, onWatched = true, watched = 1), asked)
        assertTrue(posts().isEmpty())

        quiet()
        engine.reply(200, "{}")
        library.removeFromWeTrakr(1, input("tt0133093", type = "movie"), agreed = asked)

        assertEquals(json("""{"movies":[{"id":10,"status":"watched"}]}"""), body(posts().single()))
        assertEquals("/sync/tracking/remove/all", posts().single().path)
        assertFalse(library.isInLibrary("tt0133093", "movie").first())
    }

    @Test
    fun `a show with plays loses the status it holds by hand first, its plays last`() = runTest {
        synced(
            WeTrakrSnapshot(
                lists = mapOf(WeTrakrStatus.DROPPED to listOf(bluey), WeTrakrStatus.WATCHED to listOf(bluey)),
                watchedEpisodes = listOf(WeTrakrWatchedEpisode(1, 20, WeTrakrIds(20), 1, 1))
            )
        )
        quiet()
        engine.reply(200, "{}")
        engine.reply(200, "{}")
        val agreed = WeTrakrListing(TrackingListStatus.DROPPED, onWatched = true, watched = 1)

        library().removeFromWeTrakr(1, input("tt7678620"), agreed)

        assertEquals(listOf("/sync/tracking/remove", "/sync/tracking/remove/all"), posts().map { it.path })
        assertEquals(json("""{"shows":[{"id":20,"status":"dropped"}]}"""), body(posts()[0]))
        assertEquals(json("""{"shows":[{"id":20,"status":"watched"}]}"""), body(posts()[1]))
    }

    @Test
    fun `a removal whose plays call fails after the status call says it went partly`() = runTest {
        synced(
            WeTrakrSnapshot(
                lists = mapOf(WeTrakrStatus.DROPPED to listOf(bluey), WeTrakrStatus.WATCHED to listOf(bluey)),
                watchedEpisodes = listOf(WeTrakrWatchedEpisode(1, 20, WeTrakrIds(20), 1, 1))
            )
        )
        quiet()
        engine.reply(200, "{}")
        engine.reply(400, """{"error":"bad_request"}""")
        val agreed = WeTrakrListing(TrackingListStatus.DROPPED, onWatched = true, watched = 1)
        val library = library()

        try {
            library.removeFromWeTrakr(1, input("tt7678620"), agreed)
            fail("the plays call failed")
        } catch (failure: WeTrakrHistoryNotRemovedException) {
            assertEquals(400, (failure.failure as WeTrakrApiException).status)
        }
        assertEquals(listOf("/sync/tracking/remove", "/sync/tracking/remove/all"), posts().map { it.path })
        // Off Dropped, plays kept: shown on Watched, as WeTrakr keeps it.
        assertEquals(WeTrakrListing(TrackingListStatus.COMPLETED, onWatched = true, watched = 1), library.listing(1, input("tt7678620")))
    }

    @Test
    fun `a second status call that fails is a plain failure, not a history one`() = runTest {
        synced(WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.DROPPED to listOf(bluey), WeTrakrStatus.PLANNING to listOf(bluey))))
        quiet()
        engine.reply(200, "{}")
        engine.reply(400, """{"error":"bad_request"}""")

        try {
            library().removeFromWeTrakr(1, input("tt7678620"), agreed = null)
            fail("the second status call failed")
        } catch (failure: WeTrakrApiException) {
            assertEquals(400, failure.status)
        }
        assertEquals(listOf("/sync/tracking/remove", "/sync/tracking/remove"), posts().map { it.path })
    }

    @Test
    fun `a removal whose first call fails is a plain failure`() = runTest {
        synced(
            WeTrakrSnapshot(
                lists = mapOf(WeTrakrStatus.DROPPED to listOf(bluey), WeTrakrStatus.WATCHED to listOf(bluey)),
                watchedEpisodes = listOf(WeTrakrWatchedEpisode(1, 20, WeTrakrIds(20), 1, 1))
            )
        )
        quiet()
        engine.reply(400, """{"error":"bad_request"}""")
        val agreed = WeTrakrListing(TrackingListStatus.DROPPED, onWatched = true, watched = 1)

        try {
            library().removeFromWeTrakr(1, input("tt7678620"), agreed)
            fail("the status call failed")
        } catch (failure: WeTrakrApiException) {
            assertEquals(400, failure.status)
        }
        // The plays call never went.
        assertEquals(listOf("/sync/tracking/remove"), posts().map { it.path })
    }

    @Test
    fun `an agreement to a smaller loss is not consent`() = runTest {
        synced(
            WeTrakrSnapshot(
                lists = mapOf(WeTrakrStatus.WATCHING to listOf(bluey)),
                watchedEpisodes = listOf(WeTrakrWatchedEpisode(1, 20, WeTrakrIds(20), 1, 1), WeTrakrWatchedEpisode(2, 20, WeTrakrIds(20), 1, 2))
            )
        )
        quiet()

        try {
            library().removeFromWeTrakr(1, input("tt7678620"), WeTrakrListing(TrackingListStatus.WATCHING, watched = 1))
            fail("consented to one episode, two would go")
        } catch (failure: WeTrakrRemovalNeedsConfirmException) {
            assertEquals(2, failure.listing.watched)
        }
        assertTrue(posts().isEmpty())
    }

    @Test
    fun `an add right after this TV's removal is sent though the journal still lists the title`() = runTest {
        synced(WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.PLANNING to listOf(gumball))))
        quiet()
        engine.reply(200, "{}")
        val library = library()
        library.setInLibrary(1, input("tvdb:85"), false)

        // The journal shows the departure ~5 s later: the add's sync still reads Gumball on planning.
        quiet()
        engine.reply(200, "{}")
        library.setInLibrary(1, input("tvdb:85"), true)

        assertEquals(listOf("/sync/tracking/remove", "/sync/tracking"), posts().map { it.path })
        assertEquals(json("""{"shows":[{"ids":{"tvdb":85},"status":"planning"}]}"""), body(posts()[1]))
        assertTrue(library.isInLibrary("tvdb:85", "series").first())
    }

    @Test
    fun `a mark after this TV's removal is WeTrakr's word again, so an add then moves nothing`() = runTest {
        synced(WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.PLANNING to listOf(matrix))))
        quiet()
        engine.reply(200, "{}")
        val library = library()
        library.setInLibrary(1, input("tt0133093", type = "movie"), false)
        engine.reply(200, "{}")
        writer.addToHistory(1, listOf(TrackingHistoryItem(TrackingMediaReference(TrackingMediaKind.MOVIE, ids = TrackingExternalIds(imdb = "tt0133093")))))

        quiet()
        library.setInLibrary(1, input("tt0133093", type = "movie"), true)

        assertEquals(listOf("/sync/tracking/remove", "/sync/tracking"), posts().map { it.path })
    }

    @Test
    fun `this TV's removal stops winning once the journal has had time to show it`() = runTest {
        synced(WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.PLANNING to listOf(gumball))))
        quiet()
        engine.reply(200, "{}")
        val library = library()
        library.setInLibrary(1, input("tvdb:85"), false)

        clock.now += WeTrakrTrackingLibraryProvider.JOURNAL_LAG_MS
        quiet()
        library.setInLibrary(1, input("tvdb:85"), true)

        assertEquals(listOf("/sync/tracking/remove"), posts().map { it.path })
    }

    @Test
    fun `a removal is not failed by a notFound for a list the title already left`() = runTest {
        synced(WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.PLANNING to listOf(gumball))))
        quiet()
        engine.reply(200, """{"notFound":{"shows":[{"id":30}]}}""")
        val library = library()

        library.setInLibrary(1, input("tvdb:85"), false)

        assertFalse(library.isInLibrary("tvdb:85", "series").first())
    }

    @Test
    fun `a move to the list a title is on keeps its date, one to Watched asks before a removal`() = runTest {
        synced(WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.PLANNING to listOf(matrix))))
        quiet()
        val library = library()

        library.moveToList(1, input("tt0133093", type = "movie"), TrackingListStatus.PLAN_TO_WATCH)
        assertTrue(posts().isEmpty())
        assertEquals(parseWeTrakrTime(matrix.listedAt), library.items.first().single().listedAt)

        quiet()
        engine.reply(200, "{}")
        library.moveToList(1, input("tt0133093", type = "movie"), TrackingListStatus.COMPLETED)
        val listing = library.listing(1, input("tt0133093", type = "movie"))
        assertEquals(WeTrakrListing(TrackingListStatus.COMPLETED, onWatched = true, watched = 1), listing)
        assertTrue(listing.removalNeedsConfirm)
    }

    @Test
    fun `a grant change forgets this TV's changes`() = runTest {
        synced(WeTrakrSnapshot())
        quiet()
        engine.reply(200, "{}")
        val library = library()
        library.setInLibrary(1, input("tt7678620"), true)
        assertEquals(1, library.items.first().size)

        library.forget(1)
        // The shared view is still subscribed (its 5 s grace): let it take the change before reading its replay.
        runCurrent()

        assertTrue(library.items.first().isEmpty())
    }

    @Test
    fun `the writer flags a Library decision stale once anything was sent after it read the count`() = runTest {
        accounts.save(1, TrackingProviderId.WETRAKR, TrackingAccount("at", "rt", clock.now + 7 * DAY_MS, "arshad"))
        val seen = writer.sendCount()
        engine.reply(200, "{}")
        writer.addToHistory(1, listOf(TrackingHistoryItem(TrackingMediaReference(TrackingMediaKind.MOVIE, ids = TrackingExternalIds(imdb = "tt0133093")))))

        var stale: Boolean? = null
        val replies = writer.listWrite(1, seen) { stale = it; emptyList() }

        assertEquals(true, stale)
        assertTrue(replies.isEmpty())
        writer.listWrite(1, writer.sendCount()) { stale = it; emptyList() }
        assertEquals(false, stale)
    }

    private companion object {
        const val MARK = "2026-11-30T10:00:05.000Z"
        const val DAY_MS = 24L * 60 * 60_000L
    }
}
