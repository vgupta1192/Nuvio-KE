package com.nuvio.tv.data.repository

import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.recommendations.TvRecommendationManager
import com.nuvio.tv.core.sync.WatchProgressSyncService
import com.nuvio.tv.core.sync.WatchedItemsSyncService
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.ContinueWatchingSettingsDataStore
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.WatchProgressPreferences
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.data.local.watchedItemKey
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.core.tracking.TrackingHistoryWriterRegistry
import com.nuvio.tv.core.tracking.TrackingProgressRouter
import com.nuvio.tv.core.tracking.TrackingProviderRegistry
import io.mockk.Ordering
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Pins how many Supabase calls each WatchProgressRepositoryImpl write makes today
 * (authenticated session, fresh repository). A change in these counts changes the
 * remote traffic/payloads, so it must be deliberate.
 */
class WatchProgressRepositoryImplRemoteCallsTest {

    private val profileManager = mockk<ProfileManager> {
        every { activeProfileId } returns MutableStateFlow(PROFILE_ID)
    }
    private val prefs = mockk<WatchProgressPreferences>(relaxed = true) {
        coEvery { getAllRawEntries(any()) } returns emptyMap()
        coEvery { removeProgress(any(), any(), any(), true, any()) } returns setOf("p1", "p2")
    }
    private val watchedItemsPreferences = mockk<WatchedItemsPreferences>(relaxed = true) {
        coEvery { unmarkAsWatched(any(), any(), any(), true, any()) } returns setOf("w1", "w2")
    }
    private val progressSync = mockk<WatchProgressSyncService>(relaxed = true) {
        coEvery { pushUnsentToRemote(any(), any()) } returns Result.success(Unit)
        coEvery { sendDeletesToRemote(any(), any()) } returns Result.success(Unit)
    }
    private val watchedSync = mockk<WatchedItemsSyncService>(relaxed = true) {
        coEvery { pushUnsentToRemote(any(), any()) } returns Result.success(Unit)
        coEvery { sendDeletesToRemote(any(), any()) } returns Result.success(Unit)
    }
    private val authManager = mockk<AuthManager> {
        every { isAuthenticated } returns true
    }
    private val continueWatchingSettings = mockk<ContinueWatchingSettingsDataStore>(relaxed = true)

    init {
        // Production code calls some of these with a defaulted profileId whose default
        // reads the class's own profileManager field; a mock has that field unset.
        listOf(prefs, watchedItemsPreferences, progressSync, watchedSync, continueWatchingSettings)
            .forEach { it.injectProfileManager(profileManager) }
    }

    private val repository = WatchProgressRepositoryImpl(
        watchProgressPreferences = prefs,
        continueWatchingSettings = continueWatchingSettings,
        layoutPreferenceDataStore = mockk<LayoutPreferenceDataStore>(relaxed = true),
        watchProgressSyncService = progressSync,
        watchedItemsPreferences = watchedItemsPreferences,
        watchedItemsSyncService = watchedSync,
        authManager = authManager,
        metaRepository = mockk<MetaRepository>(relaxed = true),
        tmdbService = mockk<TmdbService>(relaxed = true),
        profileManager = profileManager,
        tvRecommendationManager = mockk<TvRecommendationManager>(relaxed = true),
        trackingRouter = noTrackingRouter()
    )

    @Test
    fun `saveProgress sends its own entry once and nothing else`() = runTest {
        val progress = movieProgress(position = 5_000L)

        repository.saveProgress(progress, syncRemote = true)

        coVerify(timeout = ASYNC_TIMEOUT_MS, exactly = 1) { progressSync.pushUnsentToRemote(setOf(MOVIE_ID), PROFILE_ID) }
        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 1) { progressSync.pushUnsentToRemote(any(), any()) }
        coVerify(exactly = 1) { prefs.saveProgress(progress, PROFILE_ID) }
        coVerify(exactly = 0) { progressSync.sendDeletesToRemote(any(), any()) }
        coVerify(exactly = 0) { watchedSync.pushUnsentToRemote(any(), any()) }
    }

    @Test
    fun `saveProgress with syncRemote false stays local`() = runTest {
        val progress = movieProgress(position = 5_000L)

        repository.saveProgress(progress, syncRemote = false)

        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 1) { prefs.saveProgress(progress, PROFILE_ID) }
        coVerify(exactly = 0) { progressSync.pushUnsentToRemote(any(), any()) }
    }

    @Test
    fun `removeProgress sends the deletes it queued, once, and nothing else`() = runTest {
        repository.removeProgress(SERIES_ID, season = 1, episode = 2)

        coVerify(timeout = ASYNC_TIMEOUT_MS, exactly = 1) { progressSync.sendDeletesToRemote(setOf("p1", "p2"), PROFILE_ID) }
        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 1) { progressSync.sendDeletesToRemote(any(), any()) }
        coVerify(exactly = 0) { watchedSync.sendDeletesToRemote(any(), any()) }
        coVerify(exactly = 0) { progressSync.pushUnsentToRemote(any(), any()) }
    }

    @Test
    fun `removeFromHistory deletes progress, then the watched items, and uploads nothing`() = runTest {
        repository.removeFromHistory(MOVIE_ID)

        coVerify(timeout = ASYNC_TIMEOUT_MS, ordering = Ordering.ORDERED) {
            progressSync.sendDeletesToRemote(setOf("p1", "p2"), PROFILE_ID)
            watchedSync.sendDeletesToRemote(setOf("w1", "w2"), PROFILE_ID)
        }
        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 1) { progressSync.sendDeletesToRemote(any(), any()) }
        coVerify(exactly = 1) { watchedSync.sendDeletesToRemote(any(), any()) }
        coVerify(exactly = 0) { progressSync.pushUnsentToRemote(any(), any()) }
    }

    @Test
    fun `a batch unmark queues and sends both stores' deletes`() = runTest {
        val episodes = listOf(1 to 1, 1 to 2)
        coEvery { prefs.removeProgressBatch(SERIES_ID, episodes, true, PROFILE_ID) } returns setOf("p1")
        coEvery { watchedItemsPreferences.unmarkAsWatchedBatch(SERIES_ID, episodes, true, PROFILE_ID) } returns setOf("w1")

        repository.removeFromHistoryBatch(SERIES_ID, episodes)

        coVerify(timeout = ASYNC_TIMEOUT_MS, ordering = Ordering.ORDERED) {
            progressSync.sendDeletesToRemote(setOf("p1"), PROFILE_ID)
            watchedSync.sendDeletesToRemote(setOf("w1"), PROFILE_ID)
        }
    }

    @Test
    fun `leaving the screen between the two stores does not stop a removal`() = runTest {
        val progressRemoval = CompletableDeferred<Unit>()
        coEvery { prefs.removeProgress(any(), any(), any(), true, any()) } coAnswers {
            progressRemoval.await()
            setOf("p1")
        }
        val caller = launch(start = CoroutineStart.UNDISPATCHED) { repository.removeFromHistory(MOVIE_ID) }

        caller.cancel()
        progressRemoval.complete(Unit)
        caller.join()

        coVerify(exactly = 1) { watchedItemsPreferences.unmarkAsWatched(MOVIE_ID, null, null, true, PROFILE_ID) }
        coVerify(timeout = ASYNC_TIMEOUT_MS, exactly = 1) { watchedSync.sendDeletesToRemote(setOf("w1", "w2"), PROFILE_ID) }
    }

    @Test
    fun `signed out, a removal queues and sends nothing`() = runTest {
        every { authManager.isAuthenticated } returns false

        repository.removeFromHistory(MOVIE_ID)

        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 1) { prefs.removeProgress(MOVIE_ID, null, null, false, PROFILE_ID) }
        coVerify(exactly = 1) { watchedItemsPreferences.unmarkAsWatched(MOVIE_ID, null, null, false, PROFILE_ID) }
        coVerify(exactly = 0) { progressSync.sendDeletesToRemote(any(), any()) }
        coVerify(exactly = 0) { watchedSync.sendDeletesToRemote(any(), any()) }
    }

    @Test
    fun `markAsCompleted sends its entry, then its watched item`() = runTest {
        repository.markAsCompleted(movieProgress(position = 5_000L))

        coVerify(timeout = ASYNC_TIMEOUT_MS, ordering = Ordering.ORDERED) {
            progressSync.pushUnsentToRemote(setOf(MOVIE_ID), PROFILE_ID)
            watchedSync.pushUnsentToRemote(setOf(watchedItemKey(MOVIE_ID, null, null)), PROFILE_ID)
        }
        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 1) { progressSync.pushUnsentToRemote(any(), any()) }
        coVerify(exactly = 1) { watchedSync.pushUnsentToRemote(any(), any()) }
    }

    @Test
    fun `markAsCompletedBatch sends all its entries and items in one call each`() = runTest {
        val batch = listOf(episodeProgress(1), episodeProgress(2), episodeProgress(3))

        repository.markAsCompletedBatch(batch)

        coVerify(timeout = ASYNC_TIMEOUT_MS, exactly = 1) {
            watchedSync.pushUnsentToRemote((1..3).map { watchedItemKey(SERIES_ID, 1, it) }.toSet(), PROFILE_ID)
        }
        coVerify(exactly = 1) {
            progressSync.pushUnsentToRemote((1..3).map { "${SERIES_ID}_s1e$it" }.toSet(), PROFILE_ID)
        }
        coVerify(exactly = 1) { prefs.markAsCompletedBatch(batch, PROFILE_ID) }
    }

    private fun movieProgress(position: Long) = WatchProgress(
        contentId = MOVIE_ID,
        contentType = "movie",
        name = "Movie",
        poster = "poster",
        backdrop = null,
        logo = null,
        videoId = MOVIE_ID,
        season = null,
        episode = null,
        episodeTitle = null,
        position = position,
        duration = 100_000L,
        lastWatched = 1_000L
    )

    private fun episodeProgress(episode: Int) = WatchProgress(
        contentId = SERIES_ID,
        contentType = "series",
        name = "Series",
        poster = "poster",
        backdrop = null,
        logo = null,
        videoId = "$SERIES_ID:1:$episode",
        season = 1,
        episode = episode,
        episodeTitle = null,
        position = 1L,
        duration = 1L,
        lastWatched = 1_000L,
        progressPercent = 100f
    )

    private companion object {
        const val PROFILE_ID = 1
        const val MOVIE_ID = "tt0000001"
        const val SERIES_ID = "tt0000002"
        const val ASYNC_TIMEOUT_MS = 2_000L
        const val SETTLE_MS = 300L
    }
}

/** Sets the mocked class's `profileManager` field so defaulted profileId arguments resolve. */
internal fun Any.injectProfileManager(profileManager: ProfileManager) {
    var type: Class<*>? = javaClass
    while (type != null) {
        val field = type.declaredFields.firstOrNull { it.name == "profileManager" }
        if (field != null) {
            field.isAccessible = true
            field.set(this, profileManager)
            return
        }
        type = type.superclass
    }
    error("No profileManager field on ${javaClass.name}")
}

/** A router for a build with no tracker (Spec 104 S2b): every read is the local one, no tracker writes. */
internal fun noTrackingRouter() = TrackingProgressRouter(
    activeProviderFlow = flowOf(null),
    hasProgressProviders = false,
    historyWriters = TrackingHistoryWriterRegistry(emptySet()),
    registry = TrackingProviderRegistry(emptySet()),
    scope = CoroutineScope(Dispatchers.Unconfined)
)
