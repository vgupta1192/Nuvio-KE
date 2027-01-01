package com.nuvio.tv.ui.screens.stream

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.DecodeCapability
import com.nuvio.tv.core.stream.StreamPrefetchCache
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.StreamRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Spec 204 L8-04: a prefixed title's sources are asked for before its meta arrives, and the meta's own still show. */
@OptIn(ExperimentalCoroutinesApi::class)
class StreamEmbeddedFallbackTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val metaArrives = CompletableDeferred<Unit>()
    private var searches = 0
    private val store = ViewModelStore()
    private lateinit var screenJob: Job

    @Before
    fun setUp() {
        StreamPrefetchCache.resetForTest()
        // Its first call in a process hops to Default, which runCurrent() does not wait for.
        runBlocking { DecodeCapability.softwareOnly() }
    }

    @After
    fun tearDown() {
        store.clear()
        // The badge pass hops to Default and comes back to Main, which must still be the test's.
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!screenJob.isCompleted) {
            check(System.nanoTime() < deadline) { "the screen's work did not end" }
            mainDispatcherRule.dispatcher.scheduler.runCurrent()
            Thread.sleep(2)
        }
        StreamPrefetchCache.resetForTest()
    }

    /** The screen for kitsu:1:4; the search answers [found], the meta's episode carries [embedded]. */
    private fun TestScope.open(
        found: NetworkResult<List<AddonStreams>>,
        embedded: List<Stream>,
        autoPlay: Boolean = false
    ): StreamScreenViewModel {
        val viewModel = testStreamScreenViewModel(
            streamRepository = mockk<StreamRepository>(relaxed = true) {
                every { getStreamsFromAllAddons(any(), any(), any(), any(), any()) } answers {
                    searches++
                    flowOf(NetworkResult.Loading, found)
                }
            },
            addons = listOf(mockk<Addon>(relaxed = true)),
            metaRepository = mockk<MetaRepository>(relaxed = true) {
                every { getMetaFromAllAddons(any(), any(), any()) } returns flow {
                    emit(NetworkResult.Loading)
                    metaArrives.await()
                    emit(NetworkResult.Success(mockk<Meta>(relaxed = true) {
                        every { videos } returns listOf(
                            Video(
                                id = "kitsu:1:4", title = "Four", released = null, thumbnail = null,
                                streams = embedded, season = 1, episode = 4, overview = null
                            )
                        )
                    }))
                }
            },
            videoId = "kitsu:1:4",
            contentId = "kitsu:1",
            autoPlay = autoPlay
        )
        store.put("stream", viewModel)
        screenJob = viewModel.viewModelScope.coroutineContext.job
        runCurrent()
        return viewModel
    }

    @Test
    fun `the search runs and shows its sources while the meta is still loading`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = open(NetworkResult.Success(listOf(AddonStreams("Addon", null, listOf(stream("Found"))))), emptyList())
        assertEquals(1, searches)
        assertEquals(listOf("Found"), viewModel.uiState.value.allStreams.map { it.name })
    }

    @Test
    fun `an empty search shows the meta's own streams instead of the error`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = open(NetworkResult.Error("nothing found"), listOf(stream("Inside")))
        assertNull(viewModel.uiState.value.error)
        metaArrives.complete(Unit)
        runCurrent()
        assertEquals(listOf("Inside"), viewModel.uiState.value.allStreams.map { it.name })
        assertNull(viewModel.uiState.value.error)
        assertTrue(!viewModel.uiState.value.isLoading)
    }

    @Test
    fun `an empty search and an empty meta show the search's error`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = open(NetworkResult.Error("nothing found"), emptyList())
        metaArrives.complete(Unit)
        runCurrent()
        assertEquals("nothing found", viewModel.uiState.value.error)
        assertTrue(!viewModel.uiState.value.isLoading)
    }

    @Test
    fun `auto-play takes the meta's own stream after an empty search and keeps it`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = open(NetworkResult.Error("nothing found"), listOf(stream("Inside")), autoPlay = true)
        assertTrue(viewModel.uiState.value.showDirectAutoPlayOverlay)
        metaArrives.complete(Unit)
        runCurrent()
        // Past the auto-play timeout too: neither later pass may drop the pick.
        advanceTimeBy(40_000)
        assertEquals("Inside", viewModel.uiState.value.autoPlayStream?.name)
        assertNull(viewModel.uiState.value.error)
    }

    private fun stream(name: String) = Stream(
        name = name, title = null, description = null, url = "http://cdn.example/$name.mkv", ytId = null,
        infoHash = null, fileIdx = null, externalUrl = null, behaviorHints = null, addonName = "Addon", addonLogo = null
    )
}
