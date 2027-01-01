package com.nuvio.tv.data.repository

import com.nuvio.tv.core.builtinsources.BuiltInSources
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.MemoryBudget
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.data.remote.dto.StreamDto
import com.nuvio.tv.data.remote.dto.StreamResponseDto
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonResource
import com.nuvio.tv.domain.repository.AddonRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import retrofit2.Response
import java.util.concurrent.atomic.AtomicInteger

/** Spec 149 L1: the addon stream fan-out is bounded, and a queued fetch's deadline starts at its slot. */
class StreamRepositoryConcurrencyTest {

    @Test
    fun `a fetch queued behind another gets its full deadline from when it starts`() = runTest {
        val slots = Semaphore(1)
        val startedAt = mutableListOf<Long>()
        val results = List(2) { i ->
            async {
                withFetchSlot(slots, timeoutMs = 25_000L, onStart = { startedAt += currentTime }) {
                    delay(20_000L)
                    "fetch-$i"
                }
            }
        }.awaitAll()

        // The second waited 20 s for the slot, then ran 20 s: 40 s from launch, yet inside its 25 s.
        assertEquals(listOf("fetch-0", "fetch-1"), results)
        assertEquals(listOf(0L, 20_000L), startedAt)
    }

    @Test
    fun `a fetch that overruns its own deadline still times out`() = runTest {
        try {
            withFetchSlot(Semaphore(1), timeoutMs = 25_000L, onStart = {}) { delay(30_000L) }
            fail("expected the 25 s deadline to fire")
        } catch (_: TimeoutCancellationException) {
            assertEquals(25_000L, currentTime)
        }
    }

    @Test
    fun `a fetch cancelled while queued never starts and frees nothing it did not take`() = runTest {
        val slots = Semaphore(1)
        var queuedStarted = false
        val holder = async { withFetchSlot(slots, 25_000L, onStart = {}) { delay(20_000L); "held" } }
        val queued = async { withFetchSlot(slots, 25_000L, onStart = { queuedStarted = true }) { "queued" } }
        delay(5_000L)
        queued.cancel()

        assertEquals("held", holder.await())
        assertTrue(queued.isCancelled)
        assertEquals(false, queuedStarted)
        assertEquals(1, slots.availablePermits)
    }

    @Test
    fun `no more addon fetches run at once than the tier allows, and every addon still answers`() = runBlocking {
        val limit = MemoryBudget.streamFetchConcurrency
        val addons = List(limit + 4) { i ->
            streamAddon(id = "addon-$i", name = "Addon $i", baseUrl = "https://a$i.example")
        }
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val api = mockk<AddonApi>()
        coEvery { api.getStreams(any(), any()) } coAnswers {
            val now = inFlight.incrementAndGet()
            maxInFlight.accumulateAndGet(now, ::maxOf)
            delay(400)
            inFlight.decrementAndGet()
            Response.success(StreamResponseDto(streams = listOf(StreamDto(name = "S", url = "https://s.example/v.mkv"))))
        }
        val repository = repository(api, addons)

        val final = withTimeout(10_000) {
            repository.getStreamsFromAllAddons(type = "movie", videoId = "tt1341338").toList()
        }.last()

        assertEquals(limit, maxInFlight.get())
        assertTrue(final is NetworkResult.Success)
        assertEquals(addons.size, (final as NetworkResult.Success).data.size)
    }

    private fun repository(api: AddonApi, addons: List<Addon>): StreamRepositoryImpl {
        val addonRepository = mockk<AddonRepository>()
        every { addonRepository.getInstalledAddons() } returns flowOf(addons)
        val profileManager = mockk<ProfileManager>(relaxed = true)
        every { profileManager.activeProfileId } returns MutableStateFlow(1)
        val builtInSources = mockk<BuiltInSources> { coEvery { usenetSearchSetup(any()) } returns null }
        return StreamRepositoryImpl(
            context = mockk(relaxed = true),
            api = api,
            addonRepository = addonRepository,
            profileManager = profileManager,
            healthStore = mockk(relaxed = true),
            builtInSources = builtInSources,
            usenetStreams = dagger.Lazy { error("Usenet is off") }
        )
    }

    private fun streamAddon(id: String, name: String, baseUrl: String): Addon = Addon(
        id = id,
        name = name,
        version = "1.0.0",
        description = null,
        logo = null,
        baseUrl = baseUrl,
        catalogs = emptyList(),
        types = emptyList(),
        resources = listOf(AddonResource(name = "stream", types = listOf("movie"), idPrefixes = listOf("tt")))
    )
}
