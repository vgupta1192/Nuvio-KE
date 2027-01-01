package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.core.builtinsources.BuiltInSources
import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.stream.StreamPrefetchCache
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.data.remote.dto.MetaResponseDto
import com.nuvio.tv.data.remote.dto.StreamDto
import com.nuvio.tv.data.remote.dto.StreamResponseDto
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonResource
import com.nuvio.tv.domain.repository.AddonRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Response
import java.util.concurrent.CopyOnWriteArrayList

/** Spec 219 S2: a source list is asked for again after an addon or profile change (L15-01) and on Refresh (L15-02). */
@OptIn(ExperimentalCoroutinesApi::class)
class StreamSourceFreshnessTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val profile = MutableStateFlow(1)
    private val addons = MutableStateFlow(listOf(addon("A")))
    private val cacheControls = CopyOnWriteArrayList<String?>()
    private val metaCacheControls = CopyOnWriteArrayList<String?>()

    /** Empty: the addon answers without rows, so its meta is asked for inline ones. */
    @Volatile
    private var streamRows = true

    private val repository = StreamRepositoryImpl(
        context = mockk<Context>(relaxed = true),
        api = mockk<AddonApi> {
            coEvery { getStreams(any(), any(), any(), any()) } answers {
                cacheControls += arg<String?>(3)
                val name = firstArg<String>().substringAfter("https://").substringBefore('.')
                val rows = listOf(StreamDto(name = name, url = "https://cdn.example/$name.mkv")).filter { streamRows }
                Response.success(StreamResponseDto(streams = rows))
            }
            coEvery { getMeta(any(), any(), any()) } answers {
                metaCacheControls += arg<String?>(2)
                Response.success(MetaResponseDto(meta = null))
            }
        },
        addonRepository = mockk<AddonRepository> { every { getInstalledAddons() } returns addons },
        profileManager = mockk<ProfileManager>(relaxed = true) { every { activeProfileId } returns profile },
        healthStore = mockk(relaxed = true),
        builtInSources = mockk<BuiltInSources> { coEvery { usenetSearchSetup(any()) } returns null },
        usenetStreams = { error("Usenet is off") }
    )

    @Before
    fun setUp() = StreamPrefetchCache.resetForTest()

    @After
    fun tearDown() = StreamPrefetchCache.resetForTest()

    @Test
    fun `an added addon is searched although the title was prefetched before it`() = runBlocking {
        prefetched()
        assertEquals(listOf("A"), opened())

        addons.value = listOf(addon("A"), addon("B"))
        awaitDropped()
        assertEquals(setOf("A", "B"), opened().toSet())
    }

    @Test
    fun `a profile switch drops the other profile's prefetched list`() = runBlocking {
        prefetched()
        profile.value = 2
        awaitDropped()
    }

    @Test
    fun `only a change a stream search would see counts`() = runTest {
        val installed = MutableStateFlow(emptyList<Addon>())
        // The keepRunning of each change.
        val changes = mutableListOf<Boolean>()
        backgroundScope.launch { onSourceConfigurationChange(profile, installed) { changes += it } }
        runCurrent()
        assertEquals("the list as it is now is no change", emptyList<Boolean>(), changes)
        installed.value = listOf(addon("A"))
        runCurrent()
        assertEquals("the cold-start load keeps the search waiting for it", listOf(true), changes)
        installed.value = listOf(
            addon("A"), addon("Off").copy(enabled = false), addon("Placeholder").copy(resources = emptyList())
        )
        runCurrent()
        assertEquals("neither is ever searched", listOf(true), changes)
        installed.value = listOf(addon("A"), addon("B"))
        runCurrent()
        assertEquals(listOf(true, false), changes)
        installed.value = emptyList()
        runCurrent()
        assertEquals("removing the last addon", listOf(true, false, false), changes)
        profile.value = 2
        runCurrent()
        assertEquals("a switch from a profile with none", listOf(true, false, false, false), changes)
    }

    @Test
    fun `a refresh drops the prefetched list, whoever asks for it`() = runBlocking {
        prefetched()
        search(forceRefresh = true)
        assertNull(kept())
    }

    @Test
    fun `a refresh asks past the HTTP cache, an ordinary search does not`() = runBlocking {
        search(forceRefresh = false)
        search(forceRefresh = true)
        assertEquals(listOf(null, AddonApi.ASK_ADDON), cacheControls.toList())
    }

    @Test
    fun `a refresh asks past the HTTP cache for an addon's inline streams too`() = runBlocking {
        streamRows = false
        addons.value = listOf(
            addon("A").let {
                it.copy(resources = it.resources + AddonResource(name = "meta", types = listOf("movie"), idPrefixes = listOf("tt")))
            }
        )
        search(forceRefresh = false)
        search(forceRefresh = true)
        assertEquals(listOf(null, AddonApi.ASK_ADDON), metaCacheControls.toList())
    }

    @Test
    fun `the refresh request reaches the addon inside the cached answer's max-age`() {
        val server = MockWebServer()
        repeat(2) {
            server.enqueue(
                MockResponse().setHeader("Content-Type", "application/json")
                    .setHeader("Cache-Control", "max-age=3600, public").setBody("""{"streams":[]}""")
            )
        }
        server.start()
        try {
            val api = NetworkModule.provideAddonApi(
                NetworkModule.provideRetrofit(
                    OkHttpClient.Builder().cache(Cache(tmp.newFolder(), 1024L * 1024)).build(),
                    NetworkModule.provideWireConverterFactory(NetworkModule.provideWireJson())
                )
            )
            val url = server.url("/stream/movie/tt1.json").toString()
            runBlocking {
                api.getStreams(url, null)
                api.getStreams(url, null)
                assertEquals("the second search is the cache's", 1, server.requestCount)
                api.getStreams(url, null, cacheControl = AddonApi.ASK_ADDON)
                assertEquals(2, server.requestCount)
            }
        } finally {
            server.shutdown()
        }
    }

    private suspend fun search(forceRefresh: Boolean) = withTimeout(WAIT_MS) {
        repository.getStreamsFromAllAddons("movie", "tt1", forceRefresh = forceRefresh).toList()
    }

    /** Prefetches the title and waits until its pool is kept. */
    private suspend fun prefetched() {
        StreamPrefetchCache.prefetch(
            repository, "movie", "tt1", null, null, source = "test",
            rank = { PREFETCH_WINNER }
        )
        withTimeout(WAIT_MS) { while (kept() == null) delay(5) }
        // The first search also starts the watch on its own coroutine: let it read the list as it is now.
        delay(300)
    }

    private suspend fun awaitDropped() = withTimeout(WAIT_MS) { while (kept() != null) delay(5) }

    private fun kept() = StreamPrefetchCache.selectionFor("movie", "tt1", null, null)

    /** The addon names the Stream screen's search ends with. */
    private suspend fun opened(): List<String> {
        val last = withTimeout(WAIT_MS) {
            StreamPrefetchCache.streamsFor(repository, "movie", "tt1", null, null).toList().last()
        }
        return (last as NetworkResult.Success).data.map { it.addonName }
    }

    private fun addon(name: String) = Addon(
        id = name, name = name, version = "1", description = null, logo = null, baseUrl = "https://$name.example",
        catalogs = emptyList(), types = emptyList(),
        resources = listOf(AddonResource(name = "stream", types = listOf("movie"), idPrefixes = listOf("tt")))
    )

    private companion object {
        const val WAIT_MS = 10_000L
        val PREFETCH_WINNER = mockk<com.nuvio.tv.core.player.PrefetchedSelection>()
    }
}
