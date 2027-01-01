package com.nuvio.tv.core.tracking

import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ContinueWatchingSettingsDataStore
import com.nuvio.tv.data.mdblist.MdbListHomeRows
import io.mockk.coEvery
import io.mockk.coVerify
import java.io.IOException
import kotlinx.coroutines.CancellationException
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 104 S2d: trackers refresh on app resume at most every 5 minutes, and on every profile switch; never on a timer. */
class TrackingSyncSchedulerTest {

    private val refreshed = mutableListOf<String>()
    private val profileIdFlow = MutableStateFlow<Int?>(1)
    private var now = 0L
    private val mdblist = FakeTrackingProvider(TrackingProviderId.MDBLIST, connected = true)
    private val simkl = FakeTrackingProvider(TrackingProviderId.SIMKL, connected = false)

    private fun progress(id: TrackingProviderId, connected: Boolean) = mockk<TrackingProgressProvider> {
        every { providerId } returns id
        every { isAuthenticated } returns flowOf(connected)
        coEvery { refresh(any()) } answers {
            val held = if (firstArg<TrackingRefreshIntent>() == TrackingRefreshIntent.HELD_MARKS) ":held" else ""
            refreshed += "progress:${id.storageId}:${profileIdFlow.value}$held"
            progressFailure?.let { throw it }
        }
    }

    private fun library(id: TrackingProviderId) = mockk<TrackingLibraryProvider> {
        every { providerId } returns id
        coEvery { refresh(any()) } answers {
            refreshed += "library:${id.storageId}:${profileIdFlow.value}"
            libraryFailure?.let { throw it }
        }
    }

    private var progressFailure: Exception? = null
    private var libraryFailure: Exception? = null

    /** The trackers in use (D21); null = reading them fails. */
    private var inUse: Set<TrackingProviderId>? = setOf(TrackingProviderId.MDBLIST)
    private var inUseCancelled = false
    private val inUseReads = mutableListOf<Int>()

    private fun TestScope.scheduler(
        providers: Set<TrackingProvider> = setOf(mdblist, simkl),
        simklConnected: Boolean = false
    ) = TrackingSyncScheduler(
        progressRefresh = TrackingProgressRefreshCoordinator(
            TrackingProgressProviderRegistry(
                setOf(progress(TrackingProviderId.MDBLIST, true), progress(TrackingProviderId.SIMKL, simklConnected))
            )
        ),
        libraryProviders = TrackingLibraryProviderRegistry(setOf(library(TrackingProviderId.MDBLIST), library(TrackingProviderId.SIMKL))),
        registry = TrackingProviderRegistry(providers),
        profileManager = mockk<ProfileManager> { every { storedActiveProfileId } returns profileIdFlow },
        inUse = { profileId ->
            inUseReads += profileId
            if (inUseCancelled) throw CancellationException("cancelled")
            inUse ?: error("settings unreadable")
        },
        scope = backgroundScope,
        nowMs = { now }
    )

    @Test
    fun `resume refreshes the connected trackers at most every five minutes`() = runTest {
        val scheduler = scheduler()
        scheduler.onAppForeground()
        testScheduler.runCurrent()
        assertEquals(listOf("progress:mdblist:1", "library:mdblist:1"), refreshed)

        now += TRACKING_AUTOMATIC_REFRESH_INTERVAL_MS - 1
        scheduler.onAppForeground()
        testScheduler.runCurrent()
        assertEquals(2, refreshed.size)

        now += 1
        scheduler.onAppForeground()
        testScheduler.runCurrent()
        assertEquals(4, refreshed.size)
    }

    @Test
    fun `a run that could not reach a tracker is tried again on the next resume, any other failure is not`() = runTest {
        val scheduler = scheduler()
        suspend fun runsOnResume(): Boolean {
            refreshed.clear()
            scheduler.onAppForeground()
            testScheduler.runCurrent()
            return refreshed.isNotEmpty()
        }
        progressFailure = IOException("no network yet")
        assertTrue(runsOnResume())
        progressFailure = null
        libraryFailure = IOException("still none")
        assertTrue(runsOnResume())
        libraryFailure = IllegalStateException("a bug, not the network")
        assertTrue(runsOnResume())
        libraryFailure = null
        assertFalse(runsOnResume())
    }

    @Test
    fun `a profile switch always refreshes, for the new profile`() = runTest {
        val scheduler = scheduler()
        scheduler.onAppForeground()
        testScheduler.runCurrent()
        profileIdFlow.value = 2
        testScheduler.runCurrent()
        assertEquals(listOf("progress:mdblist:1", "library:mdblist:1", "progress:mdblist:2", "library:mdblist:2"), refreshed)
        assertEquals(listOf(1, 2), inUseReads)
    }

    @Test
    fun `a forced switch run counts for its profile's throttle, and never for another profile's`() = runTest {
        val scheduler = scheduler()
        scheduler.onAppForeground()
        testScheduler.runCurrent()
        profileIdFlow.value = 2
        testScheduler.runCurrent()
        assertEquals(4, refreshed.size)
        now += 60_000
        scheduler.onAppForeground()
        testScheduler.runCurrent()
        assertEquals(4, refreshed.size)
        profileIdFlow.value = 1
        testScheduler.runCurrent()
        assertEquals(listOf("progress:mdblist:1", "library:mdblist:1"), refreshed.drop(4))
    }

    @Test
    fun `the stored profile loading is not a switch, and nothing runs for the default before it`() = runTest {
        profileIdFlow.value = null
        val scheduler = scheduler()
        testScheduler.runCurrent()
        scheduler.onAppForeground()
        testScheduler.runCurrent()
        assertEquals(emptyList<String>(), refreshed)
        profileIdFlow.value = 3
        testScheduler.runCurrent()
        assertEquals(listOf("progress:mdblist:3", "library:mdblist:3"), refreshed)
    }

    @Test
    fun `a connected tracker in neither source only sends its held marks and its library is not refreshed, D21`() = runTest {
        simkl.authenticated.value = true
        val scheduler = scheduler(simklConnected = true)
        scheduler.onAppForeground()
        testScheduler.runCurrent()
        assertEquals(listOf("progress:mdblist:1", "progress:simkl:1:held", "library:mdblist:1"), refreshed)
        assertEquals(listOf(1), inUseReads) // read for the run's own profile
    }

    @Test
    fun `a chosen source that is signed out is skipped, never synced`() = runTest {
        inUse = setOf(TrackingProviderId.MDBLIST, TrackingProviderId.SIMKL)
        val scheduler = scheduler()
        scheduler.onAppForeground()
        testScheduler.runCurrent()
        assertEquals(listOf("progress:mdblist:1", "library:mdblist:1"), refreshed)
    }

    @Test
    fun `nothing in use sends every connected tracker's held marks only`() = runTest {
        inUse = emptySet()
        val scheduler = scheduler()
        scheduler.onAppForeground()
        testScheduler.runCurrent()
        assertEquals(listOf("progress:mdblist:1:held"), refreshed)
    }

    @Test
    fun `unreadable source choices sync every connected tracker as before`() = runTest {
        inUse = null
        simkl.authenticated.value = true
        val scheduler = scheduler(simklConnected = true)
        scheduler.onAppForeground()
        testScheduler.runCurrent()
        assertEquals(listOf("progress:mdblist:1", "progress:simkl:1", "library:mdblist:1", "library:simkl:1"), refreshed)
    }

    @Test
    fun `a cancelled read of the trackers in use syncs nothing`() = runTest {
        inUseCancelled = true
        val scheduler = scheduler()
        scheduler.onAppForeground()
        testScheduler.runCurrent()
        assertEquals(emptyList<String>(), refreshed)
    }

    @Test
    fun `in use = the chosen sources, plus MDBList while its Watchlist row is on Home`() = runTest {
        var progress = TrackingSource.NUVIO
        var library = TrackingSource.NUVIO
        var watchlistOnHome = false
        val settings = mockk<ContinueWatchingSettingsDataStore> {
            coEvery { getProgressSource(7) } answers { progress }
            coEvery { getLibrarySource(7) } answers { library }
        }
        val homeRows = mockk<MdbListHomeRows> { coEvery { watchlistOnHome() } answers { watchlistOnHome } }
        suspend fun read() = trackersInUse(7, settings, homeRows)

        assertEquals(emptySet<TrackingProviderId>(), read())
        watchlistOnHome = true
        assertEquals(setOf(TrackingProviderId.MDBLIST), read())
        watchlistOnHome = false
        progress = TrackingSource.SIMKL
        library = TrackingSource.WETRAKR
        assertEquals(setOf(TrackingProviderId.SIMKL, TrackingProviderId.WETRAKR), read())
        progress = TrackingSource.MDBLIST
        library = TrackingSource.NUVIO
        assertEquals(setOf(TrackingProviderId.MDBLIST), read())
        progress = TrackingSource.NUVIO
        library = TrackingSource.MDBLIST
        assertEquals(setOf(TrackingProviderId.MDBLIST), read())
        coVerify(exactly = 3) { homeRows.watchlistOnHome() } // never asked while MDBList is a source
        progress = TrackingSource.SIMKL
        library = TrackingSource.NUVIO
        watchlistOnHome = true
        assertEquals(setOf(TrackingProviderId.SIMKL, TrackingProviderId.MDBLIST), read())
    }

    @Test
    fun `a build with no tracker does nothing`() = runTest {
        val scheduler = scheduler(providers = emptySet())
        scheduler.onAppForeground()
        profileIdFlow.value = 2
        testScheduler.runCurrent()
        assertEquals(emptyList<String>(), refreshed)
    }
}
