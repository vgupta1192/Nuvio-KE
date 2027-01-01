package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.profile.testRatingCap
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.data.remote.dto.CatalogResponseDto
import com.nuvio.tv.data.remote.dto.MetaPreviewDto
import com.nuvio.tv.domain.model.CatalogRow
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Response

/** Wave C S4 C4-3: the memory and disk tiers of CatalogRepositoryImpl (class KDoc). */
class CatalogRepositoryCacheTiersTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val wireJson = NetworkModule.provideWireJson()

    private fun payload(vararg ids: String) =
        CatalogResponseDto(metas = ids.map { MetaPreviewDto(id = it, type = "movie", name = "Name $it") })

    private fun repository(api: AddonApi): CatalogRepositoryImpl {
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns tmp.root
        return CatalogRepositoryImpl(
            context = context,
            api = api,
            healthStore = mockk(relaxed = true),
            wireJson = wireJson,
            activeRatingCap = testRatingCap(),
            ratingFilter = CatalogRatingFilter(mockk(), NO_MDBLIST_AGE),
            contentFilter = noContentFilter()
        )
    }

    private suspend fun CatalogRepositoryImpl.rows(
        skip: Int = 0,
        extraArgs: Map<String, String> = emptyMap(),
        catalogId: String = "top",
        networkLimit: Semaphore? = null
    ) = catalog(skip, extraArgs, catalogId, networkLimit).toList().filterNot { it is NetworkResult.Loading }

    private fun CatalogRepositoryImpl.catalog(
        skip: Int = 0,
        extraArgs: Map<String, String> = emptyMap(),
        catalogId: String = "top",
        networkLimit: Semaphore? = null
    ) =
        getCatalog(
            addonBaseUrl = "https://addon.example",
            addonId = "addon",
            addonName = "Addon",
            catalogId = catalogId,
            catalogName = "Top",
            type = "movie",
            skip = skip,
            skipStep = 100,
            extraArgs = extraArgs,
            supportsSkip = true,
            networkLimit = networkLimit
        )

    private fun NetworkResult<CatalogRow>.ids() = (this as NetworkResult.Success).data.items.map { it.id }

    private val diskFile get() = File(tmp.root, "catalog_rows_v1.json")

    /** The disk write is fire-and-forget on the repository's IO scope. */
    private fun awaitDiskKeys(count: Int): Set<String> {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (diskFile.exists()) {
                val keys = JSONObject(diskFile.readText()).keys().asSequence().toSet()
                if (keys.size >= count) return keys
            }
            Thread.sleep(20)
        }
        error("disk cache not written")
    }

    /** First instance fetches page 1 so the disk tier holds it; a second instance starts with an empty memory tier. */
    private suspend fun seedDisk() {
        val seedApi = mockk<AddonApi>()
        coEvery { seedApi.getCatalog(any()) } returns Response.success(payload("tt1"))
        repository(seedApi).rows()
        awaitDiskKeys(1)
    }

    @Test
    fun `memory tier serves a repeat within the TTL without the network`() = runTest {
        val api = mockk<AddonApi>()
        coEvery { api.getCatalog(any()) } returns Response.success(payload("tt1"))
        val repository = repository(api)
        assertEquals(listOf("tt1"), repository.rows(skip = 10).single().ids())
        assertEquals(listOf("tt1"), repository.rows(skip = 10).single().ids())
        coVerify(exactly = 1) { api.getCatalog(any()) }
    }

    @Test
    fun `clearCaches forces the network again`() = runTest {
        val api = mockk<AddonApi>()
        coEvery { api.getCatalog(any()) } returns Response.success(payload("tt1"))
        val repository = repository(api)
        repository.rows(skip = 10)
        repository.clearCaches()
        repository.rows(skip = 10)
        coVerify(exactly = 2) { api.getCatalog(any()) }
    }

    @Test
    fun `clearCaches drops the disk tier too`() = runTest {
        seedDisk()
        val api = mockk<AddonApi>()
        coEvery { api.getCatalog(any()) } returns Response.success(payload("tt2"))
        val repository = repository(api)
        repository.clearCaches()
        val emitted = repository.rows()
        assertEquals(listOf(listOf("tt2")), emitted.map { it.ids() })
    }

    @Test
    fun `only the first page without extras is written to disk`() = runTest {
        val api = mockk<AddonApi>()
        coEvery { api.getCatalog(any()) } returns Response.success(payload("tt1"))
        val repository = repository(api)
        repository.rows(skip = 10)
        repository.rows(extraArgs = mapOf("genre" to "Drama"))
        repository.rows()
        assertEquals(setOf("https://addon.example/catalog/movie/top.json"), awaitDiskKeys(1))
    }

    @Test
    fun `disk hit serves the stored row, then the fresh one`() = runTest {
        seedDisk()
        val api = mockk<AddonApi>()
        coEvery { api.getCatalog(any()) } returns Response.success(payload("tt2"))
        val emitted = repository(api).rows()
        assertEquals(listOf(listOf("tt1"), listOf("tt2")), emitted.map { it.ids() })
    }

    @Test
    fun `disk hit with an identical fresh row emits once`() = runTest {
        seedDisk()
        val api = mockk<AddonApi>()
        coEvery { api.getCatalog(any()) } returns Response.success(payload("tt1"))
        val emitted = repository(api).rows()
        assertEquals(listOf(listOf("tt1")), emitted.map { it.ids() })
        coVerify(exactly = 1) { api.getCatalog(any()) }
    }

    @Test
    fun `disk hit keeps the stored row on a network error`() = runTest {
        seedDisk()
        val api = mockk<AddonApi>()
        coEvery { api.getCatalog(any()) } throws IOException("offline")
        val emitted = repository(api).rows()
        assertEquals(listOf(listOf("tt1")), emitted.map { it.ids() })
        assertTrue(emitted.none { it is NetworkResult.Error })
    }

    // Spec 217 L7-07: a stored row never waits for another row's network call.

    @Test
    fun `a disk row is emitted while every network permit is taken, the call waits for one`() = runTest {
        seedDisk()
        val api = mockk<AddonApi>()
        coEvery { api.getCatalog(any()) } returns Response.success(payload("tt2"))
        val limit = Semaphore(permits = 1, acquiredPermits = 1)
        val rows = Channel<List<String>>(Channel.UNLIMITED)
        val collection = launch {
            repository(api).catalog(networkLimit = limit).collect { if (it is NetworkResult.Success) rows.send(it.ids()) }
        }
        assertEquals(listOf("tt1"), rows.receive())
        // Real time: the repository runs on IO.
        assertNull(withContext(Dispatchers.Default) { withTimeoutOrNull(300) { rows.receive() } })
        assertTrue(collection.isActive)
        coVerify(exactly = 0) { api.getCatalog(any()) }
        limit.release()
        assertEquals(listOf("tt2"), rows.receive())
        collection.join()
        assertEquals(1, limit.availablePermits)
    }

    // Spec 180 S1: the disk write is coalesced into one delayed whole-file snapshot per burst.

    @Test
    fun `a revalidation burst lands in one delayed snapshot holding every row`() = runTest {
        val api = mockk<AddonApi>()
        coEvery { api.getCatalog(any()) } returns Response.success(payload("tt1"))
        val repository = repository(api)
        repeat(20) { repository.rows(catalogId = "c$it") }
        // The first write waits out the coalescing window (1 s) instead of rewriting per row.
        assertFalse(diskFile.exists())
        assertEquals(20, awaitDiskKeys(20).size)
        // A second instance (a cold start) reads every row of the burst back.
        val api2 = mockk<AddonApi>()
        coEvery { api2.getCatalog(any()) } throws IOException("offline")
        val second = repository(api2)
        repeat(20) { assertEquals(listOf(listOf("tt1")), second.rows(catalogId = "c$it").map { r -> r.ids() }) }
    }

    @Test
    fun `a row put after a snapshot landed is written by the next one`() = runTest {
        val api = mockk<AddonApi>()
        coEvery { api.getCatalog(any()) } returns Response.success(payload("tt1"))
        val repository = repository(api)
        repository.rows(catalogId = "first")
        awaitDiskKeys(1)
        repository.rows(catalogId = "second")
        assertEquals(
            setOf(
                "https://addon.example/catalog/movie/first.json",
                "https://addon.example/catalog/movie/second.json"
            ),
            awaitDiskKeys(2)
        )
    }
}
