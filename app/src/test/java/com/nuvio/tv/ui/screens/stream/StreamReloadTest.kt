package com.nuvio.tv.ui.screens.stream

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.DecodeCapability
import com.nuvio.tv.core.stream.StreamPrefetchCache
import com.nuvio.tv.core.torrent.TorrentSettings
import com.nuvio.tv.core.torrent.TorrentSettingsData
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonResource
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.SourceChipStatus
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.repository.StreamRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Spec 219 S4: the source list through the P2P consent dialog (L8-06, L8-07) and Back from a film (L8-08). */
@OptIn(ExperimentalCoroutinesApi::class)
class StreamReloadTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    /** One channel per search asked of the repository, oldest first: send a pool, close to end the search. */
    private val searches = mutableListOf<Channel<NetworkResult<List<AddonStreams>>>>()
    private val p2p = MutableStateFlow(TorrentSettingsData(p2pEnabled = false))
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

    @Test
    fun `Back from a film keeps the rows of addons that have not answered again`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = open()
        found(group("A", "a1"), group("B", "b1"))
        pick(viewModel, "b1")

        viewModel.onEvent(StreamScreenEvent.OnResume)
        runCurrent()
        found(group("B", "b2"))
        assertEquals("A has not answered again", listOf("a1", "b2"), viewModel.rows())
        found(group("B", "b2"), group("A", "a2"))
        assertEquals(listOf("a2", "b2"), viewModel.rows())
        endSearch()
        assertEquals(listOf("a2", "b2"), viewModel.rows())
    }

    @Test
    fun `an addon that never answers again leaves the list when the search ends`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = open()
        found(group("A", "a1"), group("B", "b1"))
        pick(viewModel, "b1")
        viewModel.onEvent(StreamScreenEvent.OnResume)
        runCurrent()
        found(group("B", "b2"))
        endSearch()
        assertEquals(listOf("b2"), viewModel.rows())
        assertEquals(
            mapOf("A" to SourceChipStatus.ERROR, "B" to SourceChipStatus.SUCCESS),
            viewModel.uiState.value.sourceChips.associate { it.name to it.status }
        )
        advanceTimeBy(2_000)
        assertEquals(listOf("B"), viewModel.uiState.value.sourceChips.map { it.name })
    }

    @Test
    fun `a reload that fails leaves no old rows behind its error`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = open()
        found(group("A", "a1"), group("B", "b1"))
        pick(viewModel, "b1")
        viewModel.onEvent(StreamScreenEvent.OnResume)
        runCurrent()
        searches.last().trySend(NetworkResult.Error("nothing found"))
        endSearch()
        assertEquals("nothing found", viewModel.uiState.value.error)
        assertEquals(emptyList<String>(), viewModel.rows())
        assertEquals(
            mapOf("A" to SourceChipStatus.ERROR, "B" to SourceChipStatus.ERROR),
            viewModel.uiState.value.sourceChips.associate { it.name to it.status }
        )
    }

    @Test
    fun `a refresh keeps no old rows`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = open()
        found(group("A", "a1"), group("B", "b1"))
        viewModel.onEvent(StreamScreenEvent.OnRefresh)
        runCurrent()
        found(group("B", "b2"))
        assertEquals(listOf("b2"), viewModel.rows())
    }

    @Test
    fun `auto-play picks from the new answers, not a kept row`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = open(autoPlay = true)
        found(group("A", "a1"))
        viewModel.onEvent(StreamScreenEvent.OnRetry)
        runCurrent()
        found(group("B", "b2"))
        assertEquals(listOf("a1", "b2"), viewModel.rows())
        endSearch()
        assertEquals("b2", viewModel.uiState.value.autoPlayStream?.name)
    }

    @Test
    fun `declining P2P goes on with the search the pick stopped`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = open()
        found(group("A", "a1"))
        pick(viewModel, "a1")
        viewModel.onEvent(StreamScreenEvent.OnP2pDeclined)
        runCurrent()
        assertEquals(2, searches.size)
        found(group("A", "a1"), group("B", "b1"))
        endSearch()
        assertEquals(listOf("a1", "b1"), viewModel.rows())
        assertNull(viewModel.uiState.value.autoPlayStream)
    }

    @Test
    fun `declining P2P after a finished search asks nothing again`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = open()
        found(group("A", "a1"))
        endSearch()
        // The load ends after the auto-play timeout it always waits out.
        advanceTimeBy(60_000)
        pick(viewModel, "a1")
        viewModel.onEvent(StreamScreenEvent.OnP2pDeclined)
        runCurrent()
        assertEquals(1, searches.size)
    }

    @Test
    fun `enabling P2P plays once the setting reads on, or after a short wait`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = open()
        var plays = 0
        viewModel.enableP2p { plays++ }
        runCurrent()
        assertEquals("the torrent start would still read off", 0, plays)
        p2p.value = TorrentSettingsData(p2pEnabled = true)
        runCurrent()
        assertEquals(1, plays)

        p2p.value = TorrentSettingsData(p2pEnabled = false)
        viewModel.enableP2p { plays++ }
        advanceTimeBy(5_000)
        assertEquals("a write that never lands does not swallow the press", 2, plays)
    }

    private fun TestScope.open(autoPlay: Boolean = false): StreamScreenViewModel {
        val viewModel = testStreamScreenViewModel(
            streamRepository = mockk<StreamRepository> {
                every { getStreamsFromAllAddons(any(), any(), any(), any(), any()) } answers {
                    Channel<NetworkResult<List<AddonStreams>>>(Channel.UNLIMITED).also { searches += it }.consumeAsFlow()
                }
            },
            addons = listOf(addon("A"), addon("B")),
            metaRepository = mockk(relaxed = true) {
                every { getMetaFromAllAddons(any(), any(), any()) } returns MutableStateFlow(NetworkResult.Error("no meta"))
            },
            videoId = "tt1:1:4",
            contentId = "tt1",
            autoPlay = autoPlay,
            torrentSettings = mockk<TorrentSettings>(relaxed = true) { every { settings } returns p2p }
        )
        store.put("stream", viewModel)
        screenJob = viewModel.viewModelScope.coroutineContext.job
        runCurrent()
        return viewModel
    }

    /** The running search's pool so far. */
    private fun TestScope.found(vararg groups: AddonStreams) {
        searches.last().trySend(NetworkResult.Success(groups.toList()))
        runCurrent()
    }

    private fun TestScope.endSearch() {
        searches.last().close()
        runCurrent()
    }

    /** A press on the row [name]: it stops the search, as the player (or the P2P dialog) opens. */
    private fun TestScope.pick(viewModel: StreamScreenViewModel, name: String) {
        viewModel.playbackInfoFor(viewModel.uiState.value.allStreams.first { it.name == name })
        viewModel.onEvent(StreamScreenEvent.OnAutoPlayConsumed)
        runCurrent()
    }

    private fun StreamScreenViewModel.rows() = uiState.value.filteredStreams.map { it.name }

    private fun group(addon: String, vararg names: String) =
        AddonStreams(addon, addonLogo = null, streams = names.map { stream(it, addon) })

    private fun stream(name: String, addon: String) = Stream(
        name = name, title = null, description = null, url = "http://cdn.example/$name.mkv", ytId = null,
        infoHash = null, fileIdx = null, externalUrl = null, behaviorHints = null, addonName = addon, addonLogo = null
    )

    private fun addon(name: String) = Addon(
        id = name, name = name, version = "1", description = null, logo = null, baseUrl = "https://$name.example",
        catalogs = emptyList(), types = emptyList(),
        resources = listOf(AddonResource(name = "stream", types = listOf("series"), idPrefixes = listOf("tt")))
    )
}
