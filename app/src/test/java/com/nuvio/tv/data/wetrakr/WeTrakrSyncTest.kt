package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.tracking.TrackingAccount
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingRefreshIntent
import com.nuvio.tv.data.simkl.FakeClock
import com.nuvio.tv.data.simkl.accountStore
import com.nuvio.tv.data.simkl.assertFailsSuspend
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 166 W1c: the activities-gated sync (quiet checks, journal, compact watched rows, status lists, playing). */
class WeTrakrSyncTest {
    @get:Rule val folder = TemporaryFolder()

    /**
     * Answers by path (compact reads apart from full ones on the same path): a queue per route whose last answer repeats
     * until a new one is queued, `[]` for a route with none. Records every call.
     */
    private class RoutedEngine : WeTrakrHttpEngine {
        val calls = mutableListOf<WeTrakrSentCall>()
        private val answers = mutableMapOf<String, ArrayDeque<WeTrakrRawResponse>>()
        private val repeating = mutableSetOf<String>()
        var onCall: suspend (WeTrakrSentCall) -> Unit = {}

        fun on(path: String, status: Int = 200, body: String, headers: Map<String, String> = emptyMap(), compact: Boolean = false) {
            val route = route(path, compact)
            if (repeating.remove(route)) answers.remove(route)
            answers.getOrPut(route) { ArrayDeque() } += WeTrakrRawResponse(status, body, headers.mapKeys { it.key.lowercase() })
        }

        override suspend fun execute(method: WeTrakrHttpMethod, url: String, headers: Map<String, String>, body: String?): WeTrakrRawResponse {
            val call = WeTrakrSentCall(method, url, headers, body)
            calls += call
            onCall(call)
            val route = route(call.path, call.query("compact") == "true")
            val queue = answers[route] ?: return WeTrakrRawResponse(200, "[]", emptyMap())
            if (queue.size > 1) return queue.removeFirst()
            repeating += route
            return queue.first()
        }

        private fun route(path: String, compact: Boolean) = if (compact) "$path#compact" else path

        fun paths(): List<String> = calls.map { it.path }
    }

    private val engine = RoutedEngine()
    private val clock = FakeClock()
    private val client = WeTrakrClient(engine, WETRAKR_TEST_CONFIG, monotonicMs = { clock.now }, sleep = clock.sleep, jitterMs = { 0L })
    private val accounts = accountStore()
    private val quota = WeTrakrQuota { clock.now }
    private val tokens = WeTrakrTokens(client, accounts, quota) { clock.now }
    private val session = WeTrakrSession(client, tokens, quota)
    private val store by lazy { WeTrakrSyncStore(folder.root, Dispatchers.Unconfined) }
    /** The device clock set back or forward; the client's monotonic pacing clock never moves with it. */
    private var wallShift = 0L
    private val sync by lazy { WeTrakrSync(session, store, accounts) { clock.now + wallShift } }

    private suspend fun signedIn(lastSynced: Long? = null) = accounts.save(
        1, TrackingProviderId.WETRAKR, TrackingAccount("at", "rt", clock.now + 7 * DAY, "arshad", lastSyncedAtEpochMs = lastSynced)
    )

    private fun activities(
        all: String = T1,
        visible: String = T1,
        moviesPlanning: String = T0,
        moviesWatched: String = T0,
        moviesRemoved: String = T0,
        episodesWatched: String = T0,
        episodesRemoved: String = T0,
        showsWatching: String = T0,
        showsRemoved: String = T0,
        moviesPlayback: String = T0,
        ratingsUpdated: String = T0,
        ratingsRemoved: String = T0
    ) = """{"all":"$all","journal_visible_until":"$visible",
        "ratings":{"last_updated_at":"$ratingsUpdated","last_removed_at":"$ratingsRemoved"},
        "movies":{"all":"$all","last_tracking_planning_at":"$moviesPlanning","last_tracking_watched_at":"$moviesWatched",
          "last_tracking_removed_at":"$moviesRemoved","last_playback_at":"$moviesPlayback"},
        "shows":{"all":"$all","last_tracking_watching_at":"$showsWatching","last_tracking_removed_at":"$showsRemoved"},
        "episodes":{"all":"$all","last_tracking_watched_at":"$episodesWatched","last_tracking_removed_at":"$episodesRemoved"}}"""

    private fun movie(id: Long, imdb: String, extra: String = "") =
        """{"type":"movie","id":$id,"ids":{"imdb":"$imdb","tmdb":"${id + 1000}"},"title":"Film $id","release_date":"2001-05-01"$extra}"""

    private fun show(id: Long, imdb: String) = """{"type":"show","id":$id,"ids":{"imdb":"$imdb","tmdb":${id + 2000}},"title":"Show $id"}"""

    /** A full sync: two watched films, one watched episode, one planned film, one show watching, one film paused. */
    private suspend fun initialSync() {
        engine.on("/sync/last_activities", body = activities())
        engine.on("/sync/tracking/watched/movies", compact = true, body = """[{"type":"movie","id":10,"ids":{"imdb":"tt0000010"},"last_watched_at":"$T0","plays":2},
            {"type":"movie","id":11,"ids":{"imdb":"tt0000011"},"last_watched_at":"$T0","plays":1}]""")
        engine.on("/sync/tracking/watched/episodes", compact = true, body = """[{"type":"episode","id":500,"ids":{"tvdb":9},"show_id":20,
            "show_ids":{"imdb":"tt0000020"},"season_number":1,"number":3,"last_watched_at":"$T0","plays":1}]""")
        engine.on("/sync/tracking/watched/movies", body = "[${movie(10, "tt0000010")}, ${movie(11, "tt0000011")}]")
        engine.on("/sync/tracking/planning/movies", body = "[${movie(12, "tt0000012")}]")
        engine.on("/sync/tracking/watching/shows", body = "[${show(20, "tt0000020")}]")
        engine.on("/sync/tracking/watched/shows", body = "[]")
        engine.on("/sync/tracking/playing/movies", body = """[${movie(13, "tt0000013",
            ""","playback":{"status":"paused","progress_percent":42.5,"runtime_seconds":6000,"tracked_at":"$T0"}""")}]""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        engine.calls.clear()
    }

    @Test
    fun `a first sync reads activities first, then every section, and marks the journal where activities says`() = runTest {
        signedIn()
        initialSync()
        val snapshot = store.get(1)!!
        assertEquals(T1, snapshot.journalMark)
        assertEquals(T1, snapshot.activities["all"])
        assertEquals(T0, snapshot.activities["movies.last_tracking_planning_at"])
        assertEquals(listOf(10L, 11L), snapshot.watchedMovies.map { it.ids.wetrakr })
        assertEquals(2, snapshot.watchedMovies.first().plays)
        val episode = snapshot.watchedEpisodes.single()
        assertEquals(WeTrakrWatchedEpisode(500, 20, WeTrakrIds(20, "tt0000020"), 1, 3, T0, 1), episode)
        assertEquals(WeTrakrListEntry(WeTrakrMediaType.MOVIE, WeTrakrIds(12, "tt0000012", 1012), "Film 12", 2001), snapshot.list(WeTrakrStatus.PLANNING).single())
        assertEquals(20L, snapshot.list(WeTrakrStatus.WATCHING).single().ids.wetrakr)
        assertEquals(listOf(10L, 11L), snapshot.list(WeTrakrStatus.WATCHED).map { it.ids.wetrakr })
        val playing = snapshot.playing.single()
        assertEquals(42.5, playing.progressPercent, 0.0)
        assertEquals("paused", playing.status)
        assertEquals(6000L, playing.runtimeSeconds)
        assertEquals(clock.now, accounts.get(1, TrackingProviderId.WETRAKR)!!.lastSyncedAtEpochMs)
    }

    @Test
    fun `kept marks are replayed before the pull, and a failed replay still pulls but does not settle`() = runTest {
        signedIn()
        val order = mutableListOf<String>()
        engine.onCall = { order += it.path }
        var fail = true
        val replaying = WeTrakrSync(session, store, accounts, replayPending = {
            order += "replay"
            if (fail) throw WeTrakrException("down")
        }) { clock.now + wallShift }
        engine.on("/sync/last_activities", body = activities())

        assertFalse(replaying.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(listOf("replay", "/sync/last_activities"), order.take(2))
        assertTrue(store.get(1) != null)

        fail = false
        assertTrue(replaying.refresh(1, TrackingRefreshIntent.USER_INITIATED))
    }

    @Test
    fun `a held-marks run replays the kept marks and reads nothing, D21`() = runTest {
        signedIn()
        var replays = 0
        val replaying = WeTrakrSync(session, store, accounts, replayPending = { replays++ }) { clock.now + wallShift }

        assertFalse(replaying.refresh(1, TrackingRefreshIntent.HELD_MARKS))
        assertEquals(1, replays)
        assertTrue(engine.calls.isEmpty())
        assertEquals(null, store.get(1))
    }

    @Test
    fun `the first sync sends the bearer and the compact and paged queries`() = runTest {
        signedIn()
        engine.on("/sync/last_activities", body = activities())
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals("/sync/last_activities", engine.paths().first())
        assertEquals("Bearer at", engine.calls.first().headers["Authorization"])
        val watched = engine.calls.first { it.path == "/sync/tracking/watched/movies" && it.query("compact") == "true" }
        assertEquals("5000", watched.query("limit"))
        assertNull(watched.query("from_date"))
        val planning = engine.calls.single { it.path == "/sync/tracking/planning/shows" }
        assertEquals(listOf("show_level_1", "100", "1"), listOf(planning.query("extended"), planning.query("limit"), planning.query("page")))
        // Two watched compact lists, 9 status-list targets, two playing lists, two compact ratings lists.
        assertEquals(1 + 2 + 9 + 2 + 2, engine.calls.size)
    }

    @Test
    fun `compact pages are walked with the cursor and a cursor sent twice fails the sync`() = runTest {
        signedIn()
        engine.on("/sync/last_activities", body = activities())
        engine.on("/sync/tracking/watched/movies", compact = true, body = """[{"id":1,"last_watched_at":"$T0"}]""", headers = mapOf("X-Pagination-Next" to "c1"))
        engine.on("/sync/tracking/watched/movies", compact = true, body = """[{"id":2,"last_watched_at":"$T0"}]""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        val pages = engine.calls.filter { it.path == "/sync/tracking/watched/movies" && it.query("compact") == "true" }
        assertEquals(listOf(null, "c1"), pages.map { it.query("after") })
        assertEquals(listOf(1L, 2L), store.get(1)!!.watchedMovies.map { it.ids.wetrakr })

        store.clear(1)
        engine.on("/sync/tracking/watched/episodes", compact = true, body = "[]", headers = mapOf("X-Pagination-Next" to "same"))
        assertFailsSuspend<WeTrakrException> { sync.refresh(1, TrackingRefreshIntent.USER_INITIATED) }
        assertNull(store.get(1))
    }

    @Test
    fun `full-mode lists follow the page count`() = runTest {
        signedIn()
        engine.on("/sync/last_activities", body = activities())
        engine.on("/sync/tracking/planning/movies", body = "[${movie(1, "tt0000001")}]", headers = mapOf("X-Pagination-Page-Count" to "2"))
        engine.on("/sync/tracking/planning/movies", body = "[${movie(2, "tt0000002")}]", headers = mapOf("X-Pagination-Page-Count" to "2"))
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(listOf("1", "2"), engine.calls.filter { it.path == "/sync/tracking/planning/movies" }.map { it.query("page") })
        assertEquals(listOf(1L, 2L), store.get(1)!!.list(WeTrakrStatus.PLANNING).map { it.ids.wetrakr })
    }

    @Test
    fun `an unchanged stamp the journal has caught up with is a quiet check that saves only the check time`() = runTest {
        signedIn()
        initialSync()
        val before = store.get(1)!!
        clock.now += 60 * 60_000L
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(listOf("/sync/last_activities"), engine.paths())
        assertSame(before, store.get(1))
        assertEquals(clock.now, accounts.get(1, TrackingProviderId.WETRAKR)!!.lastSyncedAtEpochMs)
    }

    @Test
    fun `an unchanged stamp past the journal mark still reads the journal`() = runTest {
        signedIn()
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T1))
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        engine.calls.clear()
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T3))
        engine.on("/sync/journal", body = """{"visible_until":"$T3","journal":[]}""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(listOf("/sync/last_activities", "/sync/journal"), engine.paths())
        assertEquals(T3, store.get(1)!!.journalMark)
    }

    @Test
    fun `the new mark is the activities read, not the later journal reply, so a change between them is read next run`() = runTest {
        signedIn()
        initialSync()
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2))
        engine.on("/sync/journal", body = """{"visible_until":"$T3","journal":[]}""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(T2, store.get(1)!!.journalMark)

        // Planned between the activities read and the journal read: its stamp moves by the next run, read from T2 - 5 s.
        engine.calls.clear()
        engine.on("/sync/last_activities", body = activities(all = T3, visible = T3, moviesPlanning = T3))
        engine.on("/sync/tracking/planning/movies", body = "[${movie(14, "tt0000014")}]")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals("2026-11-30T10:59:55Z", engine.calls.single { it.path == "/sync/tracking/planning/movies" }.query("from_date"))
        assertEquals(listOf(14L, 12L), store.get(1)!!.list(WeTrakrStatus.PLANNING).map { it.ids.wetrakr })
    }

    @Test
    fun `an arrival leaves the other lists, except a show staying on the watched shelf`() {
        val film = WeTrakrListEntry(WeTrakrMediaType.MOVIE, WeTrakrIds(1))
        val show = WeTrakrListEntry(WeTrakrMediaType.SHOW, WeTrakrIds(1))
        val start = WeTrakrSnapshot(lists = mapOf(
            WeTrakrStatus.PLANNING to listOf(film, show),
            WeTrakrStatus.WATCHING to listOf(show),
            WeTrakrStatus.WATCHED to listOf(show)
        ))
        // Same WeTrakr id, other type: a film and a show never displace each other.
        val filmWatched = start.withArrivals(WeTrakrStatus.WATCHED, listOf(film))
        assertEquals(listOf(show), filmWatched.list(WeTrakrStatus.PLANNING))
        assertEquals(listOf(film, show), filmWatched.list(WeTrakrStatus.WATCHED))

        val dropped = start.withArrivals(WeTrakrStatus.DROPPED, listOf(show))
        assertEquals(listOf(film), dropped.list(WeTrakrStatus.PLANNING))
        assertTrue(dropped.list(WeTrakrStatus.WATCHING).isEmpty())
        assertEquals(listOf(show), dropped.list(WeTrakrStatus.WATCHED))

        val watching = start.withArrivals(WeTrakrStatus.WATCHING, listOf(show.copy(title = "New")))
        assertEquals(listOf(film), watching.list(WeTrakrStatus.PLANNING))
        assertEquals(listOf("New"), watching.list(WeTrakrStatus.WATCHING).map { it.title })
        assertEquals(listOf(show), watching.list(WeTrakrStatus.WATCHED))
    }

    @Test
    fun `the journal's paused and hold take a show off hold, and a film's paused or watched entry is no departure`() {
        val show = WeTrakrListEntry(WeTrakrMediaType.SHOW, WeTrakrIds(5))
        val film = WeTrakrListEntry(WeTrakrMediaType.MOVIE, WeTrakrIds(6))
        val start = WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.HOLD to listOf(show), WeTrakrStatus.WATCHED to listOf(film)))
        fun entry(id: String, category: String, type: String, wetrakr: Long) =
            WeTrakrJournalEntry(id, category, "removed", T1, type, WeTrakrIds(wetrakr))
        for (category in listOf("paused", "hold")) {
            assertTrue(start.withDepartures(listOf(entry("a", category, "show", 5))).list(WeTrakrStatus.HOLD).isEmpty())
        }
        val kept = start.withDepartures(listOf(entry("b", "paused", "movie", 6), entry("c", "watched", "movie", 6)))
        assertEquals(start, kept)
    }

    @Test
    fun `a removal the journal shows late leaves a title listed again after it`() {
        val removal = WeTrakrJournalEntry("r", "planning", "removed", "2026-12-03T10:00:00Z", "show", WeTrakrIds(5))
        val again = WeTrakrListEntry(WeTrakrMediaType.SHOW, WeTrakrIds(5), listedAt = "2026-12-03T10:00:02Z")
        val before = again.copy(listedAt = "2026-12-03T09:00:00Z")
        val undated = again.copy(listedAt = null)

        for ((held, stays) in listOf(again to true, before to false, undated to false)) {
            val start = WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.PLANNING to listOf(held)))
            assertEquals(stays, start.withDepartures(listOf(removal)).list(WeTrakrStatus.PLANNING).isNotEmpty())
        }
    }

    @Test
    fun `a journal that repeats its page, or expires on a later page, falls back to a full sync`() = runTest {
        signedIn()
        initialSync()
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[{"entry_id":"x","category":"planning",
            "status":"added","action_at":"$T2","type":"movie","id":12}]}""", headers = mapOf("X-Pagination-Page-Count" to "99"))
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(2, engine.calls.count { it.path == "/sync/journal" })
        assertTrue(engine.calls.any { it.path == "/sync/tracking/dropped/shows" })

        engine.calls.clear()
        engine.on("/sync/last_activities", body = activities(all = T3, visible = T3))
        engine.on("/sync/journal", body = """{"visible_until":"$T3","journal":[{"entry_id":"y","category":"planning",
            "status":"added","action_at":"$T3","type":"movie","id":12}]}""", headers = mapOf("X-Pagination-Page-Count" to "2"))
        engine.on("/sync/journal", status = 400, body = """{"error":"JOURNAL_EXPIRED"}""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(2, engine.calls.count { it.path == "/sync/journal" })
        assertTrue(engine.calls.any { it.path == "/sync/tracking/dropped/shows" })
        assertEquals(T3, store.get(1)!!.journalMark)
    }

    @Test
    fun `the journal is read from 5 s before the mark, paged, and its departures leave their lists`() = runTest {
        signedIn()
        initialSync()
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[
            {"entry_id":"e1","category":"planning","status":"removed","action_at":"$T1","type":"movie","id":12},
            {"entry_id":"e2","category":"watching","status":"removed","action_at":"$T1","type":"show","id":20},
            {"entry_id":"e3","category":"watching","status":"added","action_at":"$T2","type":"show","id":20}]}""",
            headers = mapOf("X-Pagination-Page-Count" to "2"))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[]}""", headers = mapOf("X-Pagination-Page-Count" to "2"))
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))

        val journal = engine.calls.filter { it.path == "/sync/journal" }
        assertEquals(listOf("1", "2"), journal.map { it.query("page") })
        assertEquals("2026-11-30T10:00:00Z", journal.first().query("from_date"))
        assertEquals("1000", journal.first().query("limit"))
        val snapshot = store.get(1)!!
        assertTrue(snapshot.list(WeTrakrStatus.PLANNING).isEmpty())
        // Removed then added back in the same read: the latest entry wins.
        assertEquals(20L, snapshot.list(WeTrakrStatus.WATCHING).single().ids.wetrakr)
        assertEquals(T2, snapshot.journalMark)
        // Entries older than the next read's overlap are not remembered.
        assertEquals(listOf("e3"), snapshot.appliedEntryIds)
    }

    @Test
    fun `an entry already applied is skipped when the overlap brings it again`() = runTest {
        signedIn()
        initialSync()
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[
            {"entry_id":"e9","category":"planning","status":"removed","action_at":"$T2","type":"movie","id":12}]}""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertTrue(store.get(1)!!.list(WeTrakrStatus.PLANNING).isEmpty())

        // Planned again: the list read brings it back, and the old removal (re-read in the overlap) must not drop it.
        engine.calls.clear()
        engine.on("/sync/last_activities", body = activities(all = T3, visible = T3, moviesPlanning = T3))
        engine.on("/sync/journal", body = """{"visible_until":"$T3","journal":[
            {"entry_id":"e9","category":"planning","status":"removed","action_at":"$T2","type":"movie","id":12}]}""")
        engine.on("/sync/tracking/planning/movies", body = "[${movie(12, "tt0000012")}]")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(12L, store.get(1)!!.list(WeTrakrStatus.PLANNING).single().ids.wetrakr)
    }

    @Test
    fun `a moved list stamp reads only that list and target since the overlap, replacing the copy held`() = runTest {
        signedIn()
        initialSync()
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2, moviesPlanning = T2))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[]}""")
        engine.on("/sync/tracking/planning/movies", body = "[${movie(12, "tt0000012").replace("Film 12", "Film twelve")}, ${movie(14, "tt0000014")}]")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))

        assertEquals(listOf("/sync/last_activities", "/sync/journal", "/sync/tracking/planning/movies"), engine.paths())
        assertEquals("2026-11-30T10:00:00Z", engine.calls.last().query("from_date"))
        assertEquals(listOf("Film twelve", "Film 14"), store.get(1)!!.list(WeTrakrStatus.PLANNING).map { it.title })
    }

    @Test
    fun `a watched stamp merges the changed compact rows and a removed stamp reads them all again`() = runTest {
        signedIn()
        initialSync()
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2, moviesWatched = T2, episodesWatched = T2))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[]}""")
        engine.on("/sync/tracking/watched/movies", compact = true, body = """[{"id":11,"ids":{"imdb":"tt0000011"},"last_watched_at":"$T2","plays":2}]""")
        engine.on("/sync/tracking/watched/movies", body = "[]")
        engine.on("/sync/tracking/watched/episodes", compact = true, body = """[{"id":501,"show_id":20,"show_ids":{"imdb":"tt0000020"},
            "season_number":1,"number":4,"last_watched_at":"$T2"}]""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertTrue(engine.calls.filter { it.path.startsWith("/sync/tracking/watched/") }.all { it.query("from_date") == "2026-11-30T10:00:00Z" })
        var snapshot = store.get(1)!!
        assertEquals(listOf(11L to 2, 10L to 2), snapshot.watchedMovies.map { it.ids.wetrakr to it.plays })
        assertEquals(listOf(501L, 500L), snapshot.watchedEpisodes.map { it.episodeId })

        engine.calls.clear()
        engine.on("/sync/last_activities", body = activities(all = T3, visible = T3, moviesWatched = T2, moviesRemoved = T3, episodesWatched = T2))
        engine.on("/sync/journal", body = """{"visible_until":"$T3","journal":[]}""")
        engine.on("/sync/tracking/watched/movies", compact = true, body = """[{"id":10,"ids":{"imdb":"tt0000010"},"last_watched_at":"$T0"}]""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertNull(engine.calls.single { it.path == "/sync/tracking/watched/movies" }.query("from_date"))
        snapshot = store.get(1)!!
        assertEquals(listOf(10L), snapshot.watchedMovies.map { it.ids.wetrakr })
        // Film 11 has no play left: off the watched shelf too.
        assertEquals(listOf(10L), snapshot.list(WeTrakrStatus.WATCHED).map { it.ids.wetrakr })
    }

    @Test
    fun `the watched shelf keeps only films with a play, and every show`() = runTest {
        signedIn()
        val shelf = WeTrakrSnapshot(
            watchedMovies = listOf(WeTrakrWatchedMovie(WeTrakrIds(10))),
            lists = mapOf(WeTrakrStatus.WATCHED to listOf(
                WeTrakrListEntry(WeTrakrMediaType.MOVIE, WeTrakrIds(10)),
                WeTrakrListEntry(WeTrakrMediaType.MOVIE, WeTrakrIds(99)),
                WeTrakrListEntry(WeTrakrMediaType.SHOW, WeTrakrIds(99))
            )),
            journalMark = T1,
            lastFullSyncEpochMs = clock.now,
            activities = decodeWeTrakrActivities(activities())
        )
        store.saveIf(1, store.generation(1), shelf)
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[]}""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(listOf(WeTrakrMediaType.MOVIE to 10L, WeTrakrMediaType.SHOW to 99L),
            store.get(1)!!.list(WeTrakrStatus.WATCHED).map { it.type to it.ids.wetrakr })
    }

    @Test
    fun `a moved playback stamp reads both playing lists again`() = runTest {
        signedIn()
        initialSync()
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2, moviesPlayback = T2))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[]}""")
        engine.on("/sync/tracking/playing/movies", body = "[]")
        engine.on("/sync/tracking/playing/episodes", body = """[{"type":"episode","id":501,"ids":{},"title":"Pilot","season_number":1,
            "number":1,"show":{"id":20,"title":"Show 20","ids":{"imdb":"tt0000020"}},"playback":{"progress_percent":"12.5","tracked_at":"$T2"}}]""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        val playing = store.get(1)!!.playing.single()
        assertTrue(playing.isEpisode)
        assertEquals(WeTrakrShowRef(WeTrakrIds(20, "tt0000020"), "Show 20"), playing.show)
        assertEquals(listOf(1, 1), listOf(playing.season, playing.number))
        assertEquals(12.5, playing.progressPercent, 0.0)
    }

    @Test
    fun `an expired journal falls back to a full sync`() = runTest {
        signedIn()
        initialSync()
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2))
        engine.on("/sync/journal", status = 400, body = """{"error":"JOURNAL_EXPIRED","message":"too old","oldest":"$T0"}""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertTrue(engine.calls.any { it.path == "/sync/tracking/dropped/shows" })
        assertEquals(T2, store.get(1)!!.journalMark)
    }

    @Test
    fun `another 400 from the journal fails the run and keeps the snapshot`() = runTest {
        signedIn()
        initialSync()
        val before = store.get(1)
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2))
        engine.on("/sync/journal", status = 400, body = """{"error":"INVALID_FROM_DATE"}""")
        assertFailsSuspend<WeTrakrApiException> { sync.refresh(1, TrackingRefreshIntent.USER_INITIATED) }
        assertSame(before, store.get(1))
    }

    @Test
    fun `automatic runs skip within the floor, user runs do not`() = runTest {
        signedIn()
        initialSync()
        clock.now += 60_000L
        assertFalse(sync.refresh(1, TrackingRefreshIntent.AUTOMATIC))
        assertTrue(engine.calls.isEmpty())
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(1, engine.calls.size)
    }

    @Test
    fun `signed out, revoked or paused sends nothing`() = runTest {
        assertFalse(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        accounts.save(1, TrackingProviderId.WETRAKR, TrackingAccount("at", "rt", clock.now + 7 * DAY, revoked = true))
        assertFalse(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        signedIn()
        quota.recordFailure(1, WeTrakrApiException(429, WETRAKR_ERROR_USER_QUOTA))
        assertFalse(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertTrue(engine.calls.isEmpty())
    }

    @Test
    fun `a failed automatic run is not tried again within the floor`() = runTest {
        signedIn()
        engine.on("/sync/last_activities", status = 400, body = "{}")
        assertFailsSuspend<WeTrakrApiException> { sync.refresh(1, TrackingRefreshIntent.AUTOMATIC) }
        clock.now += 60_000L
        assertFalse(sync.refresh(1, TrackingRefreshIntent.AUTOMATIC))
        assertEquals(1, engine.calls.size)
        clock.now += WeTrakrSync.AUTOMATIC_FLOOR_MS
        assertFailsSuspend<WeTrakrApiException> { sync.refresh(1, TrackingRefreshIntent.AUTOMATIC) }
        assertEquals(2, engine.calls.size)
    }

    @Test
    fun `a stamp field the saved reply had and the new one lacks takes a full sync instead of never moving again`() = runTest {
        signedIn()
        initialSync()
        val renamed = activities(all = T2, visible = T2).replace("last_tracking_watching_at", "last_watching_at")
        engine.on("/sync/last_activities", body = renamed)
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        // Decided before the journal: no journal call, a full read, and the new reply is the baseline.
        assertFalse("/sync/journal" in engine.paths())
        assertEquals(1 + 2 + 9 + 2 + 2, engine.calls.size)
        assertEquals(decodeWeTrakrActivities(renamed), store.get(1)!!.activities)

        engine.calls.clear()
        engine.on("/sync/last_activities", body = activities(all = T3, visible = T3).replace("last_tracking_watching_at", "last_watching_at"))
        engine.on("/sync/journal", body = """{"visible_until":"$T3","journal":[]}""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(listOf("/sync/last_activities", "/sync/journal"), engine.paths())
    }

    @Test
    fun `a due full sync that fails gives way to incremental runs for a day`() = runTest {
        signedIn()
        initialSync()
        clock.now += WeTrakrSync.FULL_RESYNC_MS
        // One section no longer decodes (R1): the full read fails on it.
        engine.on("/sync/tracking/dropped/shows", body = """[{"media":1},{"media":2}]""")
        assertFailsSuspend<WeTrakrException> { sync.refresh(1, TrackingRefreshIntent.USER_INITIATED) }

        // The next run syncs what moved instead of paying for the same failing full read again; the try is on disk, so a
        // restarted app (a new sync over the same store) holds back too.
        engine.calls.clear()
        val restartedStore = WeTrakrSyncStore(folder.root, Dispatchers.Unconfined)
        val restarted = WeTrakrSync(session, restartedStore, accounts) { clock.now }
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2, moviesPlanning = T2))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[]}""")
        engine.on("/sync/tracking/planning/movies", body = "[${movie(14, "tt0000014")}]")
        assertTrue(restarted.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(listOf("/sync/last_activities", "/sync/journal", "/sync/tracking/planning/movies"), engine.paths())
        assertEquals(T2, restartedStore.get(1)!!.journalMark)

        // A journal that cannot be read then fails the run cheaply rather than falling back to the full read.
        engine.calls.clear()
        engine.on("/sync/last_activities", body = activities(all = T3, visible = T3))
        engine.on("/sync/journal", status = 400, body = """{"error":"JOURNAL_EXPIRED"}""")
        assertFailsSuspend<WeTrakrException> { restarted.refresh(1, TrackingRefreshIntent.USER_INITIATED) }
        assertEquals(listOf("/sync/last_activities", "/sync/journal"), engine.paths())

        // A day after the failed try, the full sync is tried again; once it succeeds the daily cadence resumes.
        engine.calls.clear()
        clock.now += WeTrakrSync.FULL_RESYNC_MS
        engine.on("/sync/tracking/dropped/shows", body = "[]")
        assertTrue(restarted.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertTrue(engine.calls.any { it.path == "/sync/tracking/dropped/shows" })
        assertFalse("/sync/journal" in engine.paths())
    }

    @Test
    fun `a key the sync does not read may go, and hold counts as present while either of its names is`() = runTest {
        signedIn()
        val holdAndPaused = activities().replace("\"shows\":{", "\"shows\":{\"last_tracking_hold_at\":\"$T0\",\"last_tracking_paused_at\":\"$T0\",")
        store.saveIf(1, store.generation(1), WeTrakrSnapshot(
            activities = decodeWeTrakrActivities(holdAndPaused), journalMark = T1, lastFullSyncEpochMs = clock.now
        ))
        // The old paused alias and the unread movies.all are gone: neither fails the run.
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2)
            .replace("\"shows\":{", "\"shows\":{\"last_tracking_hold_at\":\"$T0\",")
            .replace("\"movies\":{\"all\":\"$T2\",", "\"movies\":{"))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[]}""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        // The alias going reads as a moved hold stamp once (one list read); the new reply is the baseline after.
        assertEquals(listOf("/sync/last_activities", "/sync/journal", "/sync/tracking/hold/shows"), engine.paths())
        assertEquals(T2, store.get(1)!!.journalMark)
    }

    @Test
    fun `a full sync runs again a day after the last one, even when nothing moved`() = runTest {
        signedIn()
        val firstStart = clock.now
        initialSync()
        assertEquals(firstStart, store.get(1)!!.lastFullSyncEpochMs)

        clock.now += WeTrakrSync.FULL_RESYNC_MS - 60_000L
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(listOf("/sync/last_activities"), engine.paths())

        engine.calls.clear()
        clock.now += 60_000L
        // A title left the planning list but the journal never said so: the full read repairs it.
        engine.on("/sync/tracking/planning/movies", body = "[]")
        val secondStart = clock.now
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(1 + 2 + 9 + 2 + 2, engine.calls.size)
        val snapshot = store.get(1)!!
        assertTrue(snapshot.list(WeTrakrStatus.PLANNING).isEmpty())
        // The run's start, not its end: the fake clock moves while the client paces its calls.
        assertEquals(secondStart, snapshot.lastFullSyncEpochMs)

        // A device clock set back before the last full sync: due again, then settled.
        engine.calls.clear()
        wallShift = -2 * DAY
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertTrue(engine.calls.any { it.path == "/sync/tracking/dropped/shows" })
        engine.calls.clear()
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(listOf("/sync/last_activities"), engine.paths())
    }

    @Test
    fun `journal rows that all fail to decode fail the run instead of losing every departure`() = runTest {
        signedIn()
        initialSync()
        val before = store.get(1)
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[
            {"id":"e1","category":"planning","status":"removed","created_at":"$T1","type":"movie"},
            {"id":"e2","category":"planning","status":"removed","created_at":"$T1","type":"movie"}]}""")
        assertFailsSuspend<WeTrakrException> { sync.refresh(1, TrackingRefreshIntent.USER_INITIATED) }
        assertSame(before, store.get(1))

        // Counted across the read: one undecodable row a page, over two pages, fails too.
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[{"id":"e1","created_at":"$T1"}]}""",
            headers = mapOf("X-Pagination-Page-Count" to "2"))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[{"id":"e2","created_at":"$T1"}]}""",
            headers = mapOf("X-Pagination-Page-Count" to "2"))
        assertFailsSuspend<WeTrakrException> { sync.refresh(1, TrackingRefreshIntent.USER_INITIATED) }
        assertSame(before, store.get(1))
    }

    @Test
    fun `an empty first journal page still caps the mark at its visible_until`() = runTest {
        signedIn()
        initialSync()
        // No journal_visible_until in the reply: the anchor falls back to all (T3), ahead of what the journal showed (T2).
        engine.on("/sync/last_activities", body = activities(all = T3, visible = T3).replace("\"journal_visible_until\":\"$T3\",", ""))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[]}""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(T2, store.get(1)!!.journalMark)
    }

    @Test
    fun `a show's history removed reads the episode rows again`() = runTest {
        signedIn()
        initialSync()
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2, showsRemoved = T2))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[]}""")
        engine.on("/sync/tracking/watched/episodes", compact = true, body = "[]")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertNull(engine.calls.single { it.path == "/sync/tracking/watched/episodes" }.query("from_date"))
        assertTrue(store.get(1)!!.watchedEpisodes.isEmpty())
    }

    @Test
    fun `a new sign-in syncs at once even after a recent automatic attempt`() = runTest {
        signedIn()
        engine.on("/sync/last_activities", status = 400, body = "{}")
        assertFailsSuspend<WeTrakrApiException> { sync.refresh(1, TrackingRefreshIntent.AUTOMATIC) }
        store.clear(1)
        engine.on("/sync/last_activities", body = activities())
        assertTrue(sync.refresh(1, TrackingRefreshIntent.AUTOMATIC))
    }

    @Test
    fun `a grant change during a quiet check does not stamp the new account`() = runTest {
        signedIn()
        initialSync()
        accounts.update(1, TrackingProviderId.WETRAKR) { it?.copy(lastSyncedAtEpochMs = null) }
        engine.onCall = { store.clear(1) }
        assertFalse(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertNull(accounts.get(1, TrackingProviderId.WETRAKR)!!.lastSyncedAtEpochMs)
    }

    @Test
    fun `a reply whose rows all fail to decode, or activities of an unknown shape, fail the sync instead of saving it empty`() = runTest {
        signedIn()
        engine.on("/sync/last_activities", body = activities())
        // One unusable row is skipped like any other; several with none usable are a changed shape.
        engine.on("/sync/tracking/watched/movies", compact = true, body = """[{"media_id":1,"watched":"$T0"}]""")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertTrue(store.get(1)!!.watchedMovies.isEmpty())
        store.clear(1)
        engine.on("/sync/tracking/watched/movies", compact = true, body = """[{"media_id":1},{"media_id":2}]""")
        assertFailsSuspend<WeTrakrException> { sync.refresh(1, TrackingRefreshIntent.USER_INITIATED) }
        assertNull(store.get(1))

        engine.on("/sync/last_activities", body = """{"data":{"all":"$T1"}}""")
        assertFailsSuspend<WeTrakrException> { sync.refresh(1, TrackingRefreshIntent.USER_INITIATED) }
        assertNull(store.get(1))
    }

    @Test
    fun `full-mode pages without a count follow the served page size and stop on an empty or repeated page`() = runTest {
        signedIn()
        engine.on("/sync/last_activities", body = activities())
        // WeTrakr capped the page at 2 rows (X-Pagination-Limit): a 2-row page means more, a shorter one is the last.
        val capped = mapOf("X-Pagination-Limit" to "2")
        engine.on("/sync/tracking/planning/movies", body = "[${movie(1, "tt0000001")}, ${movie(2, "tt0000002")}]", headers = capped)
        engine.on("/sync/tracking/planning/movies", body = "[${movie(3, "tt0000003")}, ${movie(4, "tt0000004")}]", headers = capped)
        engine.on("/sync/tracking/planning/movies", body = "[${movie(5, "tt0000005")}]", headers = capped)
        // A count that runs on past the rows: the empty page ends it.
        engine.on("/sync/tracking/planning/shows", body = "[${show(6, "tt0000006")}]", headers = mapOf("X-Pagination-Page-Count" to "50"))
        engine.on("/sync/tracking/planning/shows", body = "[]", headers = mapOf("X-Pagination-Page-Count" to "50"))
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertEquals(3, engine.calls.count { it.path == "/sync/tracking/planning/movies" })
        assertEquals(2, engine.calls.count { it.path == "/sync/tracking/planning/shows" })
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), store.get(1)!!.list(WeTrakrStatus.PLANNING).map { it.ids.wetrakr })

        // A server that ignores `page` sends the same page again: that fails the run, it does not walk 200 pages.
        store.clear(1)
        engine.calls.clear()
        engine.on("/sync/tracking/watching/shows", body = "[${show(7, "tt0000007")}]", headers = mapOf("X-Pagination-Page-Count" to "200"))
        assertFailsSuspend<WeTrakrException> { sync.refresh(1, TrackingRefreshIntent.USER_INITIATED) }
        assertEquals(2, engine.calls.count { it.path == "/sync/tracking/watching/shows" })
    }

    @Test
    fun `a grant change during a sync drops what it read`() = runTest {
        signedIn()
        engine.on("/sync/last_activities", body = activities())
        engine.onCall = { call -> if (call.path == "/sync/tracking/playing/episodes") store.clear(1) }
        assertFalse(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertNull(store.get(1))
        assertNull(accounts.get(1, TrackingProviderId.WETRAKR)!!.lastSyncedAtEpochMs)
    }

    @Test
    fun `the store keeps a snapshot on disk and drops a save from before a clear`() = runTest {
        val snapshot = WeTrakrSnapshot(journalMark = T1, lists = mapOf(WeTrakrStatus.HOLD to listOf(WeTrakrListEntry(WeTrakrMediaType.SHOW, WeTrakrIds(1)))))
        val generation = store.generation(1)
        assertTrue(store.saveIf(1, generation, snapshot))
        assertEquals(snapshot, WeTrakrSyncStore(folder.root, Dispatchers.Unconfined).get(1))
        store.clear(1)
        assertFalse(store.saveIf(1, generation, snapshot))
        assertNull(store.get(1))
        assertFalse(File(folder.root, "snapshot_1.json").exists())

        File(folder.root, "snapshot_2.json").writeText("{not json")
        assertNull(WeTrakrSyncStore(folder.root, Dispatchers.Unconfined).get(2))
    }

    // Decoding (R1)

    @Test
    fun `a full sync reads both ratings lists compact, and a moved ratings stamp reads them since the overlap`() = runTest {
        signedIn()
        engine.on("/sync/ratings/movies", compact = true, body = """[{"type":"movie","id":10,"ids":{"imdb":"tt0000010"},"rating":7.5,"rated_at":"$T0"}]""")
        engine.on("/sync/ratings/shows", compact = true, body = """[{"type":"show","id":20,"ids":{"imdb":"tt0000020"},
            "interactions":{"user":{"rating":9,"rated_at":"$T0"}}}]""")
        initialSync()
        assertEquals(
            listOf(WeTrakrRating(WeTrakrMediaType.MOVIE, WeTrakrIds(10, "tt0000010"), 7.5, T0), WeTrakrRating(WeTrakrMediaType.SHOW, WeTrakrIds(20, "tt0000020"), 9.0, T0)),
            store.get(1)!!.ratings
        )

        // The film's rating removed, a new one for film 11: only the ratings lists are read, from the overlap.
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2, ratingsUpdated = T2, ratingsRemoved = T2))
        engine.on("/sync/journal", body = """{"visible_until":"$T2","journal":[]}""")
        engine.on("/sync/ratings/movies", compact = true, body = """[{"type":"movie","id":10,"ids":{"imdb":"tt0000010"},"status":"removed"},
            {"type":"movie","id":11,"ids":{"imdb":"tt0000011"},"rating":3}]""")
        engine.on("/sync/ratings/shows", compact = true, body = "[]")
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))

        assertEquals(listOf("/sync/last_activities", "/sync/journal", "/sync/ratings/movies", "/sync/ratings/shows"), engine.paths())
        assertEquals("2026-11-30T10:00:00Z", engine.calls.last().query("from_date"))
        assertEquals(listOf(11L to 3.0, 20L to 9.0), store.get(1)!!.ratings.map { it.ids.wetrakr to it.rating })
    }

    @Test
    fun `rating rows decode leniently and a renamed ratings stamp takes a full sync`() = runTest {
        val rows = decodeWeTrakrRatings(weTrakrRows("""[{"id":1,"ids":{"tmdb":5},"rating":11},{"id":2,"ids":{"tmdb":6}},
            {"type":"show","id":3,"ids":{"tmdb":7},"rating":4},{"id":4,"ids":{"tmdb":8},"rating":"6.5"}]"""), WeTrakrMediaType.MOVIE)
        assertEquals(listOf(WeTrakrRatingRow(WeTrakrMediaType.MOVIE, WeTrakrIds(4, tmdb = 8), WeTrakrRating(WeTrakrMediaType.MOVIE, WeTrakrIds(4, tmdb = 8), 6.5))), rows)

        signedIn()
        initialSync()
        engine.on("/sync/last_activities", body = activities(all = T2, visible = T2).replace("\"last_removed_at\"", "\"last_deleted_at\""))
        assertTrue(sync.refresh(1, TrackingRefreshIntent.USER_INITIATED))
        assertFalse("/sync/journal" in engine.paths())
        assertEquals(1 + 2 + 9 + 2 + 2, engine.calls.size)
    }

    @Test
    fun `rows decode leniently and skip what they cannot use`() {
        val movies = decodeWeTrakrWatchedMovies(weTrakrRows("""[{"id":"7","ids":{"imdb":"nm123","tmdb":"0"},"plays":0},
            {"ids":{}},{"id":8,"ids":{"tmdb":"55","tvdb":null},"watched_count":3},"x"]"""))
        assertEquals(listOf(WeTrakrWatchedMovie(WeTrakrIds(7), null, 1), WeTrakrWatchedMovie(WeTrakrIds(8, tmdb = 55), null, 3)), movies)
        // An episode needs its show and its numbers.
        assertTrue(decodeWeTrakrWatchedEpisodes(weTrakrRows("""[{"id":1,"season_number":1,"number":1},
            {"id":2,"show_id":3,"number":1}]""")).isEmpty())
        // A list row of another type is not this list's.
        assertTrue(decodeWeTrakrListEntries(weTrakrRows("[${show(1, "tt0000001")}]"), WeTrakrMediaType.MOVIE).isEmpty())
        // A playing episode without its show, or a row without a playback block, is skipped.
        assertTrue(decodeWeTrakrPlaying(weTrakrRows("""[{"id":1,"season_number":1,"number":1,"playback":{"progress_percent":5}}]"""), WeTrakrMediaType.SHOW).isEmpty())
        assertTrue(decodeWeTrakrPlaying(weTrakrRows("[${movie(1, "tt0000001")}]"), WeTrakrMediaType.MOVIE).isEmpty())
    }

    @Test
    fun `activities flatten by section and a reply of the wrong shape fails`() = runTest {
        // A null stamp stays (as ""), so one going back to null is not taken for a renamed field.
        assertEquals(mapOf("all" to T1, "movies.last_playback_at" to T0, "movies.x" to ""), decodeWeTrakrActivities("""{"all":"$T1","movies":{"last_playback_at":"$T0","x":null},"people":[]}"""))
        assertFailsSuspend<WeTrakrException> { decodeWeTrakrActivities("[]") }
        assertFailsSuspend<WeTrakrException> { weTrakrRows("{}") }
        assertFailsSuspend<WeTrakrException> { decodeWeTrakrJournal("""{"visible_until":"$T1"}""") }
        val page = decodeWeTrakrJournal("""{"visible_until":"$T1","journal":[{"entry_id":"a","category":"Planning","status":"REMOVED",
            "action_at":"$T0","type":"Movie","id":4},{"entry_id":"b"}]}""")
        assertEquals(listOf(WeTrakrJournalEntry("a", "planning", "removed", T0, "movie", WeTrakrIds(4))), page.entries)
        assertEquals(2, page.rowCount)
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1_000
        const val T0 = "2026-11-01T00:00:00.000Z"
        const val T1 = "2026-11-30T10:00:05.000Z"
        const val T2 = "2026-11-30T11:00:00.000Z"
        const val T3 = "2026-11-30T12:00:00.000Z"
    }
}

