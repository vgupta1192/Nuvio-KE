package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.tracking.TrackingAccount
import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.data.simkl.FakeClock
import com.nuvio.tv.data.simkl.accountStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 166 W2d: detail Rate's WeTrakr ratings (Spec 139 C2 with WeTrakr in Simkl's place). */
class WeTrakrRatingsTest {
    @get:Rule val folder = TemporaryFolder()

    private val engine = FakeWeTrakrEngine()
    private val clock = FakeClock()
    private val client = weTrakrClient(engine, clock)
    private val accounts = accountStore()
    private val quota = WeTrakrQuota { clock.now }
    private val session = WeTrakrSession(client, WeTrakrTokens(client, accounts, quota) { clock.now }, quota)
    private val store by lazy { WeTrakrSyncStore(folder.root, Dispatchers.Unconfined) }
    private val sync by lazy { WeTrakrSync(session, store, accounts) { clock.now } }
    private val ratings by lazy { WeTrakrRatings(accounts, sync, store, session) }

    private val matrix = TrackingExternalIds(imdb = "tt0133093", tmdb = 603)
    private val got = TrackingExternalIds(imdb = "tt0944947")

    /** Signed in, with a synced snapshot the next user-asked sync finds quiet (one activities call). */
    private suspend fun synced(snapshot: WeTrakrSnapshot) {
        accounts.save(1, TrackingProviderId.WETRAKR, TrackingAccount("at", "rt", clock.now + 7 * DAY_MS, "arshad"))
        store.saveIf(1, store.generation(1), snapshot.copy(activities = mapOf("all" to MARK), journalMark = MARK, lastFullSyncEpochMs = clock.now))
    }

    private fun quiet() = engine.reply(200, """{"all":"$MARK","movies":{}}""")

    private val watched = WeTrakrSnapshot(
        watchedMovies = listOf(WeTrakrWatchedMovie(WeTrakrIds(10, "tt0133093"))),
        watchedEpisodes = listOf(WeTrakrWatchedEpisode(500, 20, WeTrakrIds(20, "tt0944947"), 1, 1)),
        ratings = listOf(WeTrakrRating(WeTrakrMediaType.MOVIE, WeTrakrIds(10, "tt0133093"), 7.5))
    )

    @Test
    fun `a watched film is rated by its WeTrakr id, deciding from the user's own value, and the snapshot keeps it`() = runTest {
        synced(watched)
        quiet()
        engine.reply(200, """{"added":{"movies":1}}""")
        var seen: Pair<Long, Double?>? = null

        val outcome = ratings.update(1, matrix, movie = true) { id, before ->
            seen = id to before
            WeTrakrRatingChange.Set(10.0)
        }

        assertEquals(10L to 7.5, seen)
        assertEquals(WeTrakrRatingOutcome.Done(10, 7.5, WeTrakrRatingChange.Set(10.0)), outcome)
        val sent = engine.calls.last()
        assertEquals("/sync/ratings", sent.path)
        assertEquals(Json.parseToJsonElement("""{"movies":[{"id":10,"rating":10.0}]}"""), Json.parseToJsonElement(sent.body!!))
        assertEquals(listOf(10.0), store.get(1)!!.ratings.map { it.rating })
    }

    @Test
    fun `a show with a watched episode is rated under shows, and a clear removes the rating`() = runTest {
        synced(watched.copy(ratings = listOf(WeTrakrRating(WeTrakrMediaType.SHOW, WeTrakrIds(20), 7.0))))
        quiet()
        engine.reply(200, "{}")

        val outcome = ratings.update(1, got, movie = false) { _, _ -> WeTrakrRatingChange.Remove }

        assertEquals(WeTrakrRatingOutcome.Done(20, 7.0, WeTrakrRatingChange.Remove), outcome)
        assertEquals("/sync/ratings/remove", engine.calls.last().path)
        assertEquals(Json.parseToJsonElement("""{"shows":[{"id":20}]}"""), Json.parseToJsonElement(engine.calls.last().body!!))
        assertTrue(store.get(1)!!.ratings.isEmpty())
    }

    @Test
    fun `a decision to keep sends nothing`() = runTest {
        synced(watched)
        quiet()
        assertEquals(WeTrakrRatingOutcome.Done(10, 7.5, null), ratings.update(1, matrix, movie = true) { _, _ -> null })
        assertEquals(1, engine.calls.size)
    }

    @Test
    fun `an unwatched, unknown or ambiguous title is not rated, and nothing is asked when signed out`() = runTest {
        assertEquals(WeTrakrRatingOutcome.NotConnected, ratings.update(1, matrix, movie = true) { _, _ -> error("no") })
        assertTrue(engine.calls.isEmpty())

        // Planned only, and two WeTrakr films sharing a TMDB id.
        synced(
            WeTrakrSnapshot(
                watchedMovies = listOf(WeTrakrWatchedMovie(WeTrakrIds(30, tmdb = 77)), WeTrakrWatchedMovie(WeTrakrIds(31, tmdb = 77))),
                lists = mapOf(WeTrakrStatus.PLANNING to listOf(WeTrakrListEntry(WeTrakrMediaType.MOVIE, WeTrakrIds(10, "tt0133093"))))
            )
        )
        quiet()
        assertEquals(WeTrakrRatingOutcome.NotWatched, ratings.update(1, matrix, movie = true) { _, _ -> error("no") })
        quiet()
        assertEquals(WeTrakrRatingOutcome.NotWatched, ratings.update(1, TrackingExternalIds(tmdb = 77), movie = true) { _, _ -> error("no") })
        // Anime-only ids name nothing WeTrakr's rows are matched by: no call at all.
        assertEquals(WeTrakrRatingOutcome.NotWatched, ratings.update(1, TrackingExternalIds(mal = 5), movie = false) { _, _ -> error("no") })
        assertEquals(2, engine.calls.size)
    }

    @Test
    fun `a title WeTrakr did not find, or a failed write, is a failure and keeps the snapshot`() = runTest {
        synced(watched)
        quiet()
        engine.reply(200, """{"notFound":{"movies":[{"id":10}]}}""")
        assertEquals(WeTrakrRatingOutcome.Failed, ratings.update(1, matrix, movie = true) { _, _ -> WeTrakrRatingChange.Set(3.0) })
        quiet()
        engine.reply(500, """{"error":"SERVER"}""")
        engine.reply(500, """{"error":"SERVER"}""")
        engine.reply(500, """{"error":"SERVER"}""")
        assertEquals(WeTrakrRatingOutcome.Failed, ratings.update(1, matrix, movie = true) { _, _ -> WeTrakrRatingChange.Set(3.0) })
        assertEquals(listOf(7.5), store.get(1)!!.ratings.map { it.rating })
    }

    @Test
    fun `the watched title id is read from plays, episode rows or the watched list`() {
        val snapshot = WeTrakrSnapshot(
            lists = mapOf(WeTrakrStatus.WATCHED to listOf(WeTrakrListEntry(WeTrakrMediaType.SHOW, WeTrakrIds(40, tmdb = 9))))
        )
        assertEquals(40L, weTrakrWatchedTitleId(snapshot, WeTrakrIds(tmdb = 9), WeTrakrMediaType.SHOW))
        assertNull(weTrakrWatchedTitleId(snapshot, WeTrakrIds(tmdb = 9), WeTrakrMediaType.MOVIE))

        // Compact rows with only WeTrakr's id are named through the list rows (a show partway through, a film).
        val compact = WeTrakrSnapshot(
            watchedEpisodes = listOf(WeTrakrWatchedEpisode(500, 20, WeTrakrIds(20), 1, 1)),
            watchedMovies = listOf(WeTrakrWatchedMovie(WeTrakrIds(10))),
            lists = mapOf(
                WeTrakrStatus.WATCHING to listOf(WeTrakrListEntry(WeTrakrMediaType.SHOW, WeTrakrIds(20, "tt0944947"))),
                WeTrakrStatus.DROPPED to listOf(WeTrakrListEntry(WeTrakrMediaType.MOVIE, WeTrakrIds(10, tmdb = 603)))
            )
        )
        assertEquals(20L, weTrakrWatchedTitleId(compact, WeTrakrIds(imdb = "tt0944947"), WeTrakrMediaType.SHOW))
        assertEquals(10L, weTrakrWatchedTitleId(compact, WeTrakrIds(tmdb = 603), WeTrakrMediaType.MOVIE))
    }

    private companion object {
        const val MARK = "2026-11-30T10:00:05.000Z"
        const val DAY_MS = 24L * 60 * 60_000L
    }
}
