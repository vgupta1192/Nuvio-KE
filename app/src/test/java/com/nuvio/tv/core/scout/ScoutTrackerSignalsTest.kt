package com.nuvio.tv.core.scout

import com.nuvio.tv.core.tracking.TrackingProgressProvider
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingSourceController
import com.nuvio.tv.data.local.ContinueWatchingSettingsDataStore
import com.nuvio.tv.data.simkl.SimklAnimeSeasons
import com.nuvio.tv.data.simkl.SimklEntry
import com.nuvio.tv.data.simkl.SimklEpisode
import com.nuvio.tv.data.simkl.SimklListStatus
import com.nuvio.tv.data.simkl.SimklMedia
import com.nuvio.tv.data.simkl.SimklMediaType
import com.nuvio.tv.data.simkl.SimklSeason
import com.nuvio.tv.data.simkl.SimklSnapshot
import com.nuvio.tv.data.simkl.SimklSyncStore
import com.nuvio.tv.data.simkl.projectSimkl
import com.nuvio.tv.data.wetrakr.WeTrakrIds
import com.nuvio.tv.data.wetrakr.WeTrakrListEntry
import com.nuvio.tv.data.wetrakr.WeTrakrMediaType
import com.nuvio.tv.data.wetrakr.WeTrakrRating
import com.nuvio.tv.data.wetrakr.WeTrakrSnapshot
import com.nuvio.tv.data.wetrakr.WeTrakrStatus
import com.nuvio.tv.data.wetrakr.WeTrakrSyncStore
import com.nuvio.tv.data.wetrakr.WeTrakrWatchedMovie
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScoutTrackerSignalsTest {

    @Test
    fun `a tracker rating maps onto the Rate choices and a 5 says nothing`() {
        val map = listOf(10.0, 9.0, 8.0, 6.0, 5.0, 4.9, 1.0, 0.0, 11.0).map(::scoutRatingFromTracker)

        assertEquals(
            listOf(
                ScoutRating.LOVE, ScoutRating.LOVE, ScoutRating.LIKE, ScoutRating.LIKE, null,
                ScoutRating.NOT_FOR_ME, ScoutRating.NOT_FOR_ME, null, null
            ),
            map
        )
    }

    @Test
    fun `a Simkl snapshot gives ratings with every id and unrated Dropped titles`() {
        val signals = simklScoutSignals(
            SimklSnapshot(
                entries = listOf(
                    movie("tt1", 45745, "Sintel", SimklListStatus.COMPLETED, rating = 9.0),
                    // Rated and Dropped: the rating is the verdict.
                    show("tt2", 2, "Agent 327", SimklListStatus.DROPPED, rating = 2.0),
                    show("tt3", 3, "Cosmos Laundromat", SimklListStatus.DROPPED),
                    movie("tt4", 4, "Spring", SimklListStatus.DROPPED),
                    // Completed and unrated: the history already says it.
                    movie("tt5", 5, "Coffee Run", SimklListStatus.COMPLETED),
                    // A 5 is no rating, and the title is not dropped: nothing.
                    movie("tt6", 6, "Caminandes", SimklListStatus.COMPLETED, rating = 5.0)
                )
            ),
            SimklAnimeSeasons.PER_SHOW
        )

        assertEquals(
            listOf(
                ScoutRatingEntry("tt1", false, "Sintel", ScoutRating.LOVE, AT, imdbId = "tt1", tmdbId = 45745),
                ScoutRatingEntry("tt2", true, "Agent 327", ScoutRating.NOT_FOR_ME, AT, imdbId = "tt2", tmdbId = 2)
            ),
            signals.ratings
        )
        assertEquals(
            listOf(
                ScoutDropped("tt3", true, "Cosmos Laundromat", AT, imdbId = "tt3", tmdbId = 3),
                ScoutDropped("tt4", false, "Spring", AT, imdbId = "tt4", tmdbId = 4)
            ),
            signals.dropped
        )
    }

    @Test
    fun `an anime season is named as the projection names it under the profile's mode`() {
        val season = SimklEntry(
            type = SimklMediaType.ANIME,
            status = SimklListStatus.DROPPED,
            lastWatchedAt = STAMP,
            show = SimklMedia("Big Buck Bunny", ids = mapOf("kitsu" to JsonPrimitive(42), "tmdb" to JsonPrimitive(7)))
        )

        val perSeason = simklScoutSignals(SimklSnapshot(entries = listOf(season)), SimklAnimeSeasons.PER_SEASON)
        val perShow = simklScoutSignals(SimklSnapshot(entries = listOf(season)), SimklAnimeSeasons.PER_SHOW)

        assertEquals("kitsu:42", perSeason.dropped.single().contentId)
        assertEquals("tmdb:7", perShow.dropped.single().contentId)
    }

    @Test
    fun `Plan to watch and On hold titles give no signal unless rated`() {
        val signals = simklScoutSignals(
            SimklSnapshot(
                entries = listOf(
                    movie("tt1", 1, "Sintel", SimklListStatus.PLAN_TO_WATCH),
                    show("tt2", 2, "Agent 327", SimklListStatus.ON_HOLD),
                    movie("tt3", 3, "Spring", SimklListStatus.PLAN_TO_WATCH, rating = 8.0)
                )
            ),
            SimklAnimeSeasons.PER_SHOW
        )

        assertEquals(listOf("tt3"), signals.ratings.map { it.contentId })
        assertTrue(signals.dropped.isEmpty())
    }

    @Test
    fun `no snapshot no signals`() {
        assertEquals(ScoutTrackerSignals.NONE, simklScoutSignals(null, SimklAnimeSeasons.PER_SHOW))
    }

    @Test
    fun `a detail rating wins over the tracker's for the same title, met by one id alone`() {
        fun wins(own: ScoutRatingEntry, tracker: ScoutRatingEntry) = scoutMergeRatings(listOf(own), listOf(tracker)).size == 1
        val love = { id: String -> ScoutRatingEntry(id, false, "Sintel", ScoutRating.LOVE, 2) }
        val mine = { id: String -> ScoutRatingEntry(id, false, "Sintel", ScoutRating.NOT_FOR_ME, 1) }

        // By TMDB id only: the page was tmdb:1 with no IMDb id, Simkl knows it as tt1 with TMDB 1.
        assertTrue(wins(mine("tmdb:1").copy(tmdbId = 1), love("tt1").copy(tmdbId = 1)))
        // By IMDb id only.
        assertTrue(wins(mine("kitsu:5").copy(imdbId = "tt1"), love("tt1")))
        // The same TMDB number on a show is another title: both stay.
        assertTrue(!wins(mine("tmdb:1").copy(tmdbId = 1), love("simkl:9").copy(tv = true, tmdbId = 1)))
    }

    @Test
    fun `seasons Simkl keeps apart count once, the newest rating deciding`() {
        // One show id per anime (PER_SHOW names both seasons tt7): an old 9, a newer 2.
        val s1 = anime(kitsu = 41, rating = 9.0, at = "2026-10-01T00:00:00Z")
        val s2 = anime(kitsu = 42, rating = 2.0, at = "2026-11-01T00:00:00Z")

        listOf(SimklAnimeSeasons.PER_SHOW, SimklAnimeSeasons.PER_SEASON).forEach { mode ->
            val signals = simklScoutSignals(SimklSnapshot(entries = listOf(s1, s2)), mode)
            assertEquals(mode.name, listOf(ScoutRating.NOT_FOR_ME), signals.ratings.map { it.rating })
            assertTrue(mode.name, signals.dropped.isEmpty())
        }
    }

    @Test
    fun `a title is Dropped only when its newest entry is`() {
        val earlyDrop = anime(kitsu = 41, status = SimklListStatus.DROPPED, at = "2026-10-01T00:00:00Z")
        val laterWatch = anime(kitsu = 42, status = SimklListStatus.COMPLETED, at = "2026-11-01T00:00:00Z")
        val laterDrop = anime(kitsu = 43, status = SimklListStatus.DROPPED, at = "2026-11-02T00:00:00Z")

        assertTrue(simklScoutSignals(SimklSnapshot(entries = listOf(earlyDrop, laterWatch)), SimklAnimeSeasons.PER_SHOW).dropped.isEmpty())
        assertEquals(
            1,
            simklScoutSignals(SimklSnapshot(entries = listOf(earlyDrop, laterWatch, laterDrop)), SimklAnimeSeasons.PER_SHOW).dropped.size
        )
    }

    @Test
    fun `titles are named exactly as the projection names the history`() {
        val episode = listOf(SimklSeason(1, listOf(SimklEpisode(1, STAMP))))
        val entries = listOf(
            movie("tt1", 1, "Sintel", SimklListStatus.COMPLETED, rating = 9.0),
            show("tt2", 2, "Agent 327", SimklListStatus.COMPLETED, rating = 8.0).copy(seasons = episode),
            anime(kitsu = 41, rating = 9.0).copy(seasons = episode),
            SimklEntry(
                type = SimklMediaType.ANIME, animeType = "movie", status = SimklListStatus.COMPLETED, lastWatchedAt = STAMP,
                userRating = 10.0, movie = SimklMedia("Spring", ids = mapOf("mal" to JsonPrimitive(77)))
            )
        )

        SimklAnimeSeasons.entries.forEach { mode ->
            val snapshot = SimklSnapshot(entries = entries)
            assertEquals(
                mode.name,
                projectSimkl(snapshot, mode).watchedItems.map { it.contentId }.toSet(),
                simklScoutSignals(snapshot, mode).ratings.map { it.contentId }.toSet()
            )
        }
    }

    @Test
    fun `signals come only from the Continue Watching source's tracker`() = runTest {
        val store = mockk<SimklSyncStore> {
            coEvery { get(1) } returns SimklSnapshot(entries = listOf(movie("tt4", 4, "Spring", SimklListStatus.DROPPED)))
        }
        val weTrakr = mockk<WeTrakrSyncStore> {
            coEvery { get(1) } returns WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.DROPPED to listOf(wtMovie("tt9", "Caminandes"))))
        }
        val settings = mockk<ContinueWatchingSettingsDataStore> {
            every { simklAnimeSeasons(1) } returns flowOf(SimklAnimeSeasons.PER_SHOW)
        }
        fun source(provider: TrackingProviderId?): ScoutTrackerSource {
            val active = provider?.let { id -> mockk<TrackingProgressProvider> { every { providerId } returns id } }
            val sources = mockk<TrackingSourceController> { every { activeProgressProvider } returns flowOf(active) }
            return ScoutTrackerSource(sources, store, weTrakr, settings)
        }

        assertEquals(listOf("tt4"), source(TrackingProviderId.SIMKL).signals(1).dropped.map { it.contentId })
        assertEquals(listOf("tt9"), source(TrackingProviderId.WETRAKR).signals(1).dropped.map { it.contentId })
        assertEquals(ScoutTrackerSignals.NONE, source(null).signals(1))
        assertEquals(ScoutTrackerSignals.NONE, source(TrackingProviderId.MDBLIST).signals(1))
        coVerify(exactly = 1) { store.get(1) }
        coVerify(exactly = 1) { weTrakr.get(1) }
    }

    @Test
    fun `a WeTrakr snapshot gives its ratings and unrated Dropped titles, named as the projection names them`() {
        val signals = weTrakrScoutSignals(
            WeTrakrSnapshot(
                lists = mapOf(
                    WeTrakrStatus.WATCHED to listOf(wtMovie("tt1", "Sintel", tmdb = 45745, wetrakr = 11)),
                    WeTrakrStatus.DROPPED to listOf(
                        wtShow("tt2", "Agent 327", wetrakr = 12),
                        wtShow("tt3", "Cosmos Laundromat"),
                        wtMovie("tt6", "Caminandes", wetrakr = 16),
                        // No id Nuvio can name: left out.
                        WeTrakrListEntry(WeTrakrMediaType.MOVIE, WeTrakrIds(wetrakr = 99), "Unnamed")
                    )
                ),
                ratings = listOf(
                    // Compact rows carry the WeTrakr id only: named through the lists.
                    WeTrakrRating(WeTrakrMediaType.MOVIE, WeTrakrIds(wetrakr = 11), 9.5, STAMP),
                    WeTrakrRating(WeTrakrMediaType.SHOW, WeTrakrIds(wetrakr = 12), 2.0, STAMP),
                    // A 5 says nothing: Caminandes stays Dropped.
                    WeTrakrRating(WeTrakrMediaType.MOVIE, WeTrakrIds(wetrakr = 16), 5.0, STAMP),
                    WeTrakrRating(WeTrakrMediaType.MOVIE, WeTrakrIds(wetrakr = 99), 8.0, STAMP)
                )
            )
        )

        assertEquals(
            listOf(
                ScoutRatingEntry("tt1", false, "Sintel", ScoutRating.LOVE, AT, imdbId = "tt1", tmdbId = 45745),
                ScoutRatingEntry("tt2", true, "Agent 327", ScoutRating.NOT_FOR_ME, AT, imdbId = "tt2")
            ),
            signals.ratings
        )
        assertEquals(
            listOf(
                ScoutDropped("tt3", true, "Cosmos Laundromat", AT, imdbId = "tt3"),
                ScoutDropped("tt6", false, "Caminandes", AT, imdbId = "tt6")
            ),
            signals.dropped
        )
    }

    @Test
    fun `WeTrakr titles without IMDb ids are named tmdb or tvdb, watched-only titles through their watched rows`() {
        val signals = weTrakrScoutSignals(
            WeTrakrSnapshot(
                watchedMovies = listOf(WeTrakrWatchedMovie(WeTrakrIds(wetrakr = 21, tmdb = 45745))),
                lists = mapOf(
                    WeTrakrStatus.DROPPED to listOf(
                        WeTrakrListEntry(WeTrakrMediaType.SHOW, WeTrakrIds(tvdb = 77), "Agent 327", listedAt = STAMP),
                        // A TMDB id past Int: named, but no tmdbId key.
                        WeTrakrListEntry(WeTrakrMediaType.MOVIE, WeTrakrIds(tmdb = 3_000_000_000L), "Spring", listedAt = STAMP)
                    )
                ),
                ratings = listOf(WeTrakrRating(WeTrakrMediaType.MOVIE, WeTrakrIds(wetrakr = 21), 7.0, STAMP))
            )
        )

        assertEquals(
            listOf(ScoutRatingEntry("tmdb:45745", false, "", ScoutRating.LIKE, AT, tmdbId = 45745)),
            signals.ratings
        )
        assertEquals(
            listOf(
                ScoutDropped("tvdb:77", true, "Agent 327", AT),
                ScoutDropped("tmdb:3000000000", false, "Spring", AT)
            ),
            signals.dropped
        )
    }

    @Test
    fun `no WeTrakr snapshot no signals`() {
        assertEquals(ScoutTrackerSignals.NONE, weTrakrScoutSignals(null))
    }

    private fun wtMovie(imdb: String, title: String, tmdb: Long? = null, wetrakr: Long? = null) =
        WeTrakrListEntry(WeTrakrMediaType.MOVIE, WeTrakrIds(wetrakr = wetrakr, imdb = imdb, tmdb = tmdb), title, listedAt = STAMP)

    private fun wtShow(imdb: String, title: String, wetrakr: Long? = null) =
        WeTrakrListEntry(WeTrakrMediaType.SHOW, WeTrakrIds(wetrakr = wetrakr, imdb = imdb), title, listedAt = STAMP)

    @Test
    fun `dropped keys meet history under the IMDb and TMDB ids`() {
        val dropped = ScoutDropped("tt3", true, "Cosmos Laundromat", AT, imdbId = "tt3", tmdbId = 3)

        assertTrue("imdb:tt3" in dropped.keys)
        assertTrue(scoutKey(3, true) in dropped.keys)
        assertNull(dropped.keys.firstOrNull { it == scoutKey(3, false) })
    }

    private fun movie(imdb: String, tmdb: Int, title: String, status: SimklListStatus, rating: Double? = null) = SimklEntry(
        type = SimklMediaType.MOVIES, status = status, lastWatchedAt = STAMP, userRating = rating,
        movie = SimklMedia(title, ids = mapOf("imdb" to JsonPrimitive(imdb), "tmdb" to JsonPrimitive(tmdb.toString())))
    )

    private fun anime(
        kitsu: Int,
        rating: Double? = null,
        status: SimklListStatus = SimklListStatus.COMPLETED,
        at: String = STAMP
    ) = SimklEntry(
        type = SimklMediaType.ANIME, status = status, lastWatchedAt = at, userRating = rating,
        show = SimklMedia(
            "Big Buck Bunny",
            ids = mapOf("kitsu" to JsonPrimitive(kitsu), "imdb" to JsonPrimitive("tt7"), "tmdb" to JsonPrimitive(7))
        )
    )

    private fun show(imdb: String, tmdb: Int, title: String, status: SimklListStatus, rating: Double? = null) = SimklEntry(
        type = SimklMediaType.SHOWS, status = status, lastWatchedAt = STAMP, userRating = rating,
        show = SimklMedia(title, ids = mapOf("imdb" to JsonPrimitive(imdb), "tmdb" to JsonPrimitive(tmdb)))
    )

    private companion object {
        const val STAMP = "2026-11-01T00:00:00Z"
        const val AT = 1_793_491_200_000L
    }
}
