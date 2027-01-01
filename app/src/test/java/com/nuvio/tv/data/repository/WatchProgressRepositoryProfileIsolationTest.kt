package com.nuvio.tv.data.repository

import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.ContinueWatchingSettingsDataStore
import com.nuvio.tv.data.local.WatchProgressPreferences
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Spec 48 P2 (upstream NM 198acd375): poster-menu watched toggles stay with the profile that
 * made them; a revert after a profile switch still clears the toggle. Spec 201 L16-11: a toggle ends when the stored
 * state agrees with it or a later mark or unmark says the opposite. L8-11: a watched film also shows under its known
 * TMDB id.
 */
class WatchProgressRepositoryProfileIsolationTest {

    private val profileFlow = MutableStateFlow(1)
    private val profileManager = mockk<ProfileManager> {
        every { activeProfileId } returns profileFlow
    }
    private val watchedItems = MutableStateFlow<List<WatchedItem>>(emptyList())
    private val progress = MutableStateFlow<List<WatchProgress>>(emptyList())
    private val progressPreferences = mockk<WatchProgressPreferences>(relaxed = true) {
        every { allProgress } returns progress
    }
    private val watchedPreferences = mockk<WatchedItemsPreferences>(relaxed = true) {
        every { allItems } returns watchedItems
    }
    private val tmdbService = mockk<TmdbService>(relaxed = true) {
        every { cachedTmdbId(any()) } returns null
    }
    private val continueWatchingSettings = mockk<ContinueWatchingSettingsDataStore>(relaxed = true)

    init {
        listOf(progressPreferences, watchedPreferences, continueWatchingSettings)
            .forEach { it.injectProfileManager(profileManager) }
    }

    private val repository = WatchProgressRepositoryImpl(
        watchProgressPreferences = progressPreferences,
        continueWatchingSettings = continueWatchingSettings,
        layoutPreferenceDataStore = mockk(relaxed = true),
        watchProgressSyncService = mockk(relaxed = true),
        watchedItemsPreferences = watchedPreferences,
        watchedItemsSyncService = mockk(relaxed = true),
        authManager = mockk<AuthManager> { every { isAuthenticated } returns false },
        metaRepository = mockk(relaxed = true),
        tmdbService = tmdbService,
        profileManager = profileManager,
        tvRecommendationManager = mockk(relaxed = true),
        trackingRouter = noTrackingRouter()
    )

    @Test
    fun `optimistic watched toggle only applies to the profile that made it`() = runTest {
        repository.applyOptimisticWatchedMovie(setOf(MOVIE_ID), add = true)
        assertEquals(setOf(MOVIE_ID), repository.observeWatchedMovieIds().first())

        profileFlow.value = 2
        assertEquals(emptySet<String>(), repository.observeWatchedMovieIds().first())

        profileFlow.value = 1
        assertEquals(setOf(MOVIE_ID), repository.observeWatchedMovieIds().first())
    }

    @Test
    fun `a running collector follows the profile switch`() = runTest {
        val seen = mutableListOf<Set<String>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            repository.observeWatchedMovieIds().toList(seen)
        }
        repository.applyOptimisticWatchedMovie(setOf(MOVIE_ID), add = true)
        settle()
        assertEquals(setOf(MOVIE_ID), seen.last())

        profileFlow.value = 2
        settle()
        assertEquals(emptySet<String>(), seen.last())
    }

    @Test
    fun `reverting an optimistic toggle after a profile switch clears it`() = runTest {
        repository.applyOptimisticWatchedMovie(setOf(MOVIE_ID), add = true)
        profileFlow.value = 2
        repository.revertOptimisticWatchedMovie(setOf(MOVIE_ID), add = true)

        profileFlow.value = 1
        assertEquals(emptySet<String>(), repository.observeWatchedMovieIds().first())
    }

    @Test
    fun `an optimistic removal stays with its profile`() = runTest {
        repository.applyOptimisticWatchedMovie(setOf(MOVIE_ID), add = false)
        repository.applyOptimisticWatchedMovie(setOf(MOVIE_ID), add = true)
        profileFlow.value = 2
        repository.applyOptimisticWatchedMovie(setOf(MOVIE_ID), add = false)

        profileFlow.value = 1
        assertEquals(setOf(MOVIE_ID), repository.observeWatchedMovieIds().first())
    }

    @Test
    fun `a toggle ends once the stored state agrees, so a later unmark elsewhere shows`() = runTest {
        val seen = collectWatched()
        repository.applyOptimisticWatchedMovie(setOf(MOVIE_ID), add = true)
        settle()
        assertEquals(setOf(MOVIE_ID), seen.last())
        watchedItems.value = listOf(film(MOVIE_ID))
        settle()
        assertEquals(setOf(MOVIE_ID), seen.last())

        watchedItems.value = emptyList()
        settle()
        assertEquals(emptySet<String>(), seen.last())

        // The other way round: unmarked here, then watched elsewhere.
        watchedItems.value = listOf(film(MOVIE_ID))
        settle()
        repository.applyOptimisticWatchedMovie(setOf(MOVIE_ID), add = false)
        settle()
        assertEquals(emptySet<String>(), seen.last())
        watchedItems.value = emptyList()
        settle()
        watchedItems.value = listOf(film(MOVIE_ID))
        settle()
        assertEquals(setOf(MOVIE_ID), seen.last())
    }

    @Test
    fun `no screen falls back to the old state while another settles the toggle`() = runTest {
        val screens = List(2) { collectWatched() }
        settle()
        repository.applyOptimisticWatchedMovie(setOf(MOVIE_ID), add = true)
        settle()
        watchedItems.value = listOf(film(MOVIE_ID))
        settle()
        repository.applyOptimisticWatchedMovie(setOf(MOVIE_ID), add = false)
        settle()
        watchedItems.value = emptyList()
        settle()

        val expected = listOf(emptySet(), setOf(MOVIE_ID), emptySet())
        screens.forEach { assertEquals(expected, it) }
        // A screen opened later sees the stored state, not the settled toggle.
        watchedItems.value = listOf(film(MOVIE_ID))
        assertEquals(setOf(MOVIE_ID), repository.observeWatchedMovieIds().first())
    }

    @Test
    fun `an id the stores do not know keeps its toggle, until an unmark of any of its ids`() = runTest {
        val seen = collectWatched()
        repository.applyOptimisticWatchedMovie(setOf(MOVIE_ID, TMDB_ID), add = true)
        watchedItems.value = listOf(film(MOVIE_ID))
        settle()
        assertEquals(setOf(MOVIE_ID, TMDB_ID), seen.last())

        repository.removeFromHistory(MOVIE_ID, contentType = "movie")
        watchedItems.value = emptyList()
        settle()

        assertEquals(emptySet<String>(), seen.last())
    }

    @Test
    fun `watching a film to its end or marking it drops an unmark toggle, its own mark toggle stays`() = runTest {
        val seen = collectWatched()
        val finished = play(MOVIE_ID, position = 100L)
        val writes = listOf<suspend () -> Unit>({ repository.saveProgress(finished, syncRemote = false) }, { repository.markAsCompleted(finished) })
        writes.forEach { write ->
            // The stores still hold another variant, so agreement alone would not end this toggle.
            watchedItems.value = listOf(film(TMDB_ID))
            repository.applyOptimisticWatchedMovie(setOf(MOVIE_ID, TMDB_ID), add = false)
            settle()
            assertEquals(emptySet<String>(), seen.last())
            write()
            settle()
            assertEquals(setOf(TMDB_ID), seen.last())
        }
        repository.applyOptimisticWatchedMovie(setOf(MOVIE_ID), add = true)
        repository.markAsCompleted(finished)
        settle()
        assertEquals(setOf(MOVIE_ID, TMDB_ID), seen.last())
    }

    @Test
    fun `a watched film also shows under its known TMDB id, a series or a film being replayed does not`() = runTest {
        every { tmdbService.cachedTmdbId(any()) } answers { firstArg<String>().removePrefix("tt").toInt() }
        progress.value = listOf(play("tt1", position = 100L), play("tt2", position = 100L, type = "series"), play("tt4", position = 50L))
        watchedItems.value = listOf(film("tt3"), film("tt4"), film("tt5").copy(contentType = "series"), film("kitsu:6"))

        assertEquals(
            setOf("tt1", "tmdb:1", "tt2", "tt3", "tmdb:3", "tt5", "kitsu:6"),
            repository.observeWatchedMovieIds().first()
        )
    }

    @Test
    fun `a mark made on a TMDB poster ends once the film is stored under its IMDb id, and an unmark takes both ids`() = runTest {
        every { tmdbService.cachedTmdbId(MOVIE_ID) } returns 7
        listOf(setOf(TMDB_ID), setOf(TMDB_ID, MOVIE_ID)).forEach { ids ->
            val seen = collectWatched()
            repository.applyOptimisticWatchedMovie(ids, add = true)
            watchedItems.value = listOf(film(MOVIE_ID))
            settle()
            assertEquals(setOf(MOVIE_ID, TMDB_ID), seen.last())
            // Unmarked on another device: only a settled toggle lets both ids go.
            watchedItems.value = emptyList()
            settle()
            assertEquals(emptySet<String>(), seen.last())

            watchedItems.value = listOf(film(MOVIE_ID))
            settle()
            repository.applyOptimisticWatchedMovie(ids, add = false)
            settle()
            assertEquals(false, TMDB_ID in seen.last())
            watchedItems.value = emptyList()
            settle()
            watchedItems.value = listOf(film(MOVIE_ID))
            settle()
            assertEquals(setOf(MOVIE_ID, TMDB_ID), seen.last())
            watchedItems.value = emptyList()
            settle()
        }
    }

    /** Past the 500 ms debounce; advanceUntilIdle does not advance a background collector's delays. */
    private fun TestScope.settle() {
        advanceTimeBy(1_000L)
        runCurrent()
    }

    private fun TestScope.collectWatched(): List<Set<String>> {
        val seen = mutableListOf<Set<String>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { repository.observeWatchedMovieIds().toList(seen) }
        return seen
    }

    private fun film(id: String) =
        WatchedItem(contentId = id, contentType = "movie", title = "", season = null, episode = null, watchedAt = 1L)

    private fun play(id: String, position: Long, type: String = "movie") = WatchProgress(
        contentId = id, contentType = type, name = "", poster = null, backdrop = null, logo = null, videoId = id,
        season = null, episode = null, episodeTitle = null, position = position, duration = 100L, lastWatched = 1L
    )

    private companion object {
        const val TMDB_ID = "tmdb:7"
        const val MOVIE_ID = "tt0000001"
    }
}
