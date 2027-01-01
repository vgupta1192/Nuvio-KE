package com.nuvio.tv.livetv.ui

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.player.ScreensaverController
import com.nuvio.tv.core.player.SleepTimer
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.domain.model.UserProfile
import com.nuvio.tv.livetv.data.ChannelRepository
import com.nuvio.tv.livetv.data.GuideRepository
import com.nuvio.tv.livetv.data.HiddenChannelStore
import com.nuvio.tv.livetv.data.LiveChannelChoice
import com.nuvio.tv.livetv.data.LiveReminder
import com.nuvio.tv.livetv.data.LiveReminderId
import com.nuvio.tv.livetv.data.LiveAspectStore
import com.nuvio.tv.livetv.data.LiveTvUserStore
import com.nuvio.tv.livetv.data.ProfileLiveChannelsStore
import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.model.EpgRef
import com.nuvio.tv.livetv.model.LiveStream
import com.nuvio.tv.livetv.parse.EpgChannel
import com.nuvio.tv.livetv.parse.EpgProgramme
import com.nuvio.tv.livetv.parse.EpgSnapshot
import com.nuvio.tv.livetv.player.LivePlayer
import com.nuvio.tv.livetv.player.LiveTuneState
import com.nuvio.tv.livetv.player.StreamHealthStore
import com.nuvio.tv.livetv.source.IptvMetadataRepository
import com.nuvio.tv.livetv.source.LiveSource
import com.nuvio.tv.livetv.source.LiveSourceManager
import com.nuvio.tv.livetv.source.PackSummary
import com.nuvio.tv.livetv.source.SourceFetcher
import com.nuvio.tv.livetv.source.SourceKind
import com.nuvio.tv.livetv.ui.search.LiveChannelSearch
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Spec 34 L8a: the opening filter and focus (Q1, L8-D3), the saved filter, Recents after 10 s of
 * play (L8-D2), lost channels never tuned (L8-D4). The minute ticker never idles: time moves by
 * [runCurrent] / [advanceTimeBy] only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveTvViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val io = UnconfinedTestDispatcher()

    // Completes `loadGuides` (Spec 115 I2); a test that holds the guide read swaps in an open one.
    private var guidesGate = CompletableDeferred(Unit)
    private val sources = MutableStateFlow(
        listOf(LiveSource("a", SourceKind.M3U, "My playlist", "https://example.org/a.m3u", 0L))
    )
    private val unloads = MutableStateFlow(0)
    private val manager = mockk<LiveSourceManager>().also {
        every { it.sources } returns sources
        every { it.unloads } returns unloads
        coEvery { it.loadChannels() } just runs
        coEvery { it.loadGuides() } coAnswers { guidesGate.await() }
        coEvery { it.refreshStale(any()) } just runs
        coEvery { it.packSummary() } returns null
    }
    private val prefs = TestPreferencesDataStore()
    private val factory = mockk<ProfileDataStoreFactory>().also {
        every { it.get(any(), any()) } returns prefs as DataStore<Preferences>
    }
    // Null = the stored id still loads. The primary (1) never has a channel limit.
    private val storedProfileId = MutableStateFlow<Int?>(1)
    private val profiles = mockk<ProfileManager>().also {
        every { it.activeProfileId } returns MutableStateFlow(1)
        every { it.storedActiveProfileId } returns storedProfileId
    }
    private val channelsStore = ProfileLiveChannelsStore(factory)
    private val userStore = LiveTvUserStore(factory, profiles)
    private val tuneState = MutableStateFlow<LiveTuneState>(LiveTuneState.Idle)
    private val player = mockk<LivePlayer>(relaxed = true).also { every { it.state } returns tuneState }
    private val link = LiveReminderLink()
    private val screensaver = ScreensaverController(mockk(relaxed = true)) { 0L }
    private val channels by lazy { ChannelRepository(tmp.root, { 0L }, io) }

    private fun ch(key: String, groups: List<String> = emptyList()) =
        Channel(key = key, sourceId = "a", name = key, groups = groups, streams = listOf(LiveStream("https://example.org/$key.m3u8")))

    private val a1 = ch("a1", listOf("Sports"))
    private val a2 = ch("a2")
    private val a3 = ch("a3")

    /** a1, a3 listed; a2 lost (the source's second refresh stopped listing it). */
    private suspend fun seedChannels() {
        channels.replaceSource("a", listOf(a1, a2, a3))
        channels.replaceSource("a", listOf(a1, a3))
    }

    private val guides by lazy { GuideRepository(tmp.root, io) }

    private fun TestScope.viewModel(subscribe: Boolean = true): LiveTvViewModel {
        val vm = LiveTvViewModel(
            manager,
            channels,
            guides,
            IptvMetadataRepository(tmp.root, SourceFetcher(OkHttpClient(), io), { 0L }, io, "http://127.0.0.1:1/"),
            HiddenChannelStore(tmp.root, io),
            StreamHealthStore(tmp.root, io, backgroundScope),
            userStore,
            screensaver,
            player,
            profiles,
            channelsStore,
            link,
            LiveAspectStore(tmp.root, io),
            SleepTimer(backgroundScope) { 0L },
            mainDispatcherRule.dispatcher
        )
        if (subscribe) {
            backgroundScope.launch { vm.uiState.collect {} }
            backgroundScope.launch { vm.info.collect {} }
        }
        runCurrent()
        return vm
    }

    @Test
    fun `the empty state's pack offer reads figures once, clears a stale failure and adds one at a time`() =
        runTest(mainDispatcherRule.dispatcher) {
            val pack = LiveSource("pack", SourceKind.PACK, "Channel pack", "https://example.org/", 0L)
            val gate = CompletableDeferred<LiveSourceManager.AddResult>()
            coEvery { manager.packSummary() } returns null andThen PackSummary(21037, 177, 1_600_000)
            var adds = 0
            coEvery { manager.addPack() } coAnswers {
                when (++adds) {
                    1 -> LiveSourceManager.AddResult.Refused("HTTP 404")
                    2 -> LiveSourceManager.AddResult.Added(pack)
                    else -> gate.await()
                }
            }
            val vm = viewModel()
            vm.loadPackSummary()
            runCurrent()
            assertEquals(PackOffer(), vm.packOffer.value) // offline: no figures
            vm.loadPackSummary() // shown again: a failed read is retried
            runCurrent()
            vm.loadPackSummary() // read: not again
            runCurrent()
            coVerify(exactly = 2) { manager.packSummary() }
            val figures = PackSummary(21037, 177, 1_600_000)
            assertEquals(PackOffer(figures), vm.packOffer.value)

            vm.addPack()
            runCurrent()
            assertEquals(PackOffer(figures, error = "HTTP 404"), vm.packOffer.value)
            vm.loadPackSummary() // coming back to the empty state drops the old failure
            assertEquals(PackOffer(figures), vm.packOffer.value)

            // An add that succeeds while no screen collects opens nothing later.
            vm.addPack()
            runCurrent()
            assertFalse(vm.packOffer.value.adding)
            val opened = mutableListOf<Unit>()
            backgroundScope.launch { vm.packAdded.collect { opened += it } }
            runCurrent()
            vm.addPack()
            runCurrent()
            assertTrue(vm.packOffer.value.adding)
            vm.addPack() // ignored while the first runs
            gate.complete(LiveSourceManager.AddResult.Added(pack))
            runCurrent()
            assertEquals(1, opened.size)
            assertFalse(vm.packOffer.value.adding)
            coVerify(exactly = 3) { manager.addPack() }
        }

    @Test
    fun `first open goes to Favorites when one is listed, focus on the last-watched channel`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            userStore.toggleFavorite("a2", null)
            userStore.recordWatched("a3", 1)
            val vm = viewModel()
            val ui = vm.uiState.value
            assertFalse(ui.loading)
            assertEquals(LiveTvFilter.Favorites, ui.filter)
            // The lost favorite is listed there, dimmed (L8-D4).
            assertEquals(listOf("a2"), ui.rows.map { it.channel.key })
            assertTrue(ui.rows.single().lost && ui.rows.single().favorite)
            assertEquals(1, ui.counts[LiveTvFilter.Recents])
            assertEquals("a3", vm.focusedKey.value)
        }

    @Test
    fun `back from removing the focused channel's source, the preview does not tune it`() =
        runTest(mainDispatcherRule.dispatcher) {
            // Spec 147 F27: the lineup's sharing stops while the screen is away, so it still holds the channel.
            seedChannels()
            val vm = viewModel(subscribe = false)
            vm.resumePreview()
            val screen = launch { vm.uiState.collect {} }
            runCurrent()
            vm.onRowFocused(a1)
            advanceTimeBy(700)
            verify(exactly = 1) { player.tune(match { it.key == "a1" }) }

            vm.stopPreview()
            screen.cancel()
            advanceTimeBy(6_000)
            runCurrent()
            channels.removeSource("a") // what LiveSourceManager.remove does, then the record goes
            sources.value = emptyList()
            assertNotNull(vm.channel("a1")) // the lineup is stale: what made the field bug possible
            vm.resumePreview()
            runCurrent()
            verify(exactly = 1) { player.tune(match { it.key == "a1" }) }
            // OK, a zap, Right on the stale row: refused, so nothing opens on an untuned channel.
            assertFalse(vm.tuneNow(a1))
            assertNull(vm.zap(1))
            assertNull(vm.openSchedule(a1))
            vm.onRowFocused(a1)
            advanceTimeBy(700)
            verify(exactly = 1) { player.tune(match { it.key == "a1" }) }
        }

    @Test
    fun `an unload while the screen is away drops the rows, and its return reads the stores again`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            coEvery { manager.loadChannels() } coAnswers { channels.load() }
            val vm = viewModel(subscribe = false)
            vm.resumePreview()
            var screen = launch { vm.uiState.collect {} }
            runCurrent()
            assertEquals(listOf("a1", "a3"), vm.uiState.value.rows.map { it.channel.key })
            vm.onRowFocused(a1)
            advanceTimeBy(700)
            verify(exactly = 1) { player.tune(match { it.key == "a1" }) }

            vm.stopPreview()
            screen.cancel()
            advanceTimeBy(6_000)
            runCurrent()
            assertFalse(vm.uiState.value.loading) // a plain return shows the rows at once (D5)

            channels.unload()
            unloads.value = 1
            runCurrent()
            assertTrue(vm.uiState.value.loading)
            assertTrue(vm.uiState.value.rows.isEmpty())
            assertNull(vm.channel("a1"))

            coVerify(exactly = 1) { manager.loadChannels() } // not read again while away
            vm.resumePreview()
            screen = launch { vm.uiState.collect {} }
            runCurrent()
            coVerify(exactly = 2) { manager.loadChannels() }
            coVerify(exactly = 2) { manager.refreshStale(any()) } // once per time the screen showed
            assertFalse(vm.uiState.value.loading)
            assertEquals(listOf("a1", "a3"), vm.uiState.value.rows.map { it.channel.key })
            // The preview comes back on the focused channel once the rows are read again.
            verify(exactly = 2) { player.tune(match { it.key == "a1" }) }
            screen.cancel()
        }

    @Test
    fun `an unload during the first read waits for the screen, then reads again and refreshes`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            guidesGate = CompletableDeferred()
            val vm = viewModel()
            coVerify(exactly = 1) { manager.loadChannels() }
            unloads.value = 1
            runCurrent()
            // The movie that unloaded is on screen: nothing is read until Live TV shows again.
            coVerify(exactly = 1) { manager.loadChannels() }
            coVerify(exactly = 0) { manager.refreshStale(any()) }
            guidesGate.complete(Unit)
            vm.resumePreview()
            runCurrent()
            coVerify(exactly = 2) { manager.loadChannels() }
            coVerify(exactly = 1) { manager.refreshStale(any()) }
            assertFalse(vm.uiState.value.loading)
        }

    @Test
    fun `each return to the screen refreshes what is stale, one pass at a time and never while away`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            var gate = CompletableDeferred(Unit)
            var goesOn: (() -> Boolean)? = null
            coEvery { manager.refreshStale(any()) } coAnswers {
                goesOn = firstArg()
                gate.await()
            }
            val vm = viewModel()
            vm.resumePreview()
            runCurrent()
            coVerify(exactly = 1) { manager.refreshStale(any()) }

            // Sources and back (Spec 220 L13-01).
            gate = CompletableDeferred()
            vm.stopPreview()
            vm.resumePreview()
            runCurrent()
            coVerify(exactly = 2) { manager.refreshStale(any()) }

            // A running pass stops before its next source once the screen leaves.
            assertTrue(goesOn!!())
            vm.stopPreview()
            assertFalse(goesOn!!())
            vm.resumePreview()

            // Twice more while that pass runs: one more pass after it, for what was added meanwhile.
            repeat(2) {
                vm.stopPreview()
                runCurrent()
                vm.resumePreview()
                runCurrent()
            }
            coVerify(exactly = 2) { manager.refreshStale(any()) }
            gate.complete(Unit)
            runCurrent()
            coVerify(exactly = 3) { manager.refreshStale(any()) }

            // Back and gone again during a pass: nothing starts once it ends.
            gate = CompletableDeferred()
            vm.stopPreview()
            vm.resumePreview()
            runCurrent()
            vm.stopPreview()
            vm.resumePreview()
            vm.stopPreview()
            gate.complete(Unit)
            runCurrent()
            coVerify(exactly = 4) { manager.refreshStale(any()) }
        }

    @Test
    fun `an unload while the screen shows reads the stores again at once`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            coEvery { manager.loadChannels() } coAnswers { channels.load() }
            val vm = viewModel()
            vm.resumePreview()
            runCurrent()
            channels.unload()
            unloads.value = 1
            runCurrent()
            coVerify(exactly = 2) { manager.loadChannels() }
            assertFalse(vm.uiState.value.loading)
            assertEquals(listOf("a1", "a3"), vm.uiState.value.rows.map { it.channel.key })
        }

    @Test
    fun `no favorite and nothing saved opens All`() = runTest(mainDispatcherRule.dispatcher) {
        seedChannels()
        assertEquals(LiveTvFilter.ALL, viewModel().uiState.value.filter)
    }

    @Test
    fun `a saved filter wins, and the pick focus settles on is saved after 500 ms`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            userStore.setLastFilter("sports")
            val vm = viewModel()
            assertEquals(LiveTvFilter.Browse(category = "sports"), vm.uiState.value.filter)
            vm.selectFilter(LiveTvFilter.Recents)
            runCurrent()
            advanceTimeBy(300)
            vm.selectFilter(LiveTvFilter.ALL)
            runCurrent()
            advanceTimeBy(499)
            runCurrent()
            assertEquals("sports", userStore.state.first().lastFilter) // Recents was passed, never saved
            advanceTimeBy(2)
            runCurrent()
            assertEquals("all", userStore.state.first().lastFilter)
        }

    @Test
    fun `Recents keeps its order while shown and takes the new order when selected again`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            userStore.recordWatched("a1", 1)
            userStore.recordWatched("a3", 2)
            val vm = viewModel()
            vm.selectFilter(LiveTvFilter.Recents)
            runCurrent()
            assertEquals(listOf("a3", "a1"), vm.uiState.value.rows.map { it.channel.key })
            userStore.recordWatched("a1", 3)
            runCurrent()
            assertEquals(listOf("a3", "a1"), vm.uiState.value.rows.map { it.channel.key })
            vm.selectFilter(LiveTvFilter.ALL)
            vm.selectFilter(LiveTvFilter.Recents)
            runCurrent()
            assertEquals(listOf("a1", "a3"), vm.uiState.value.rows.map { it.channel.key })
        }

    @Test
    fun `Favorites and Recents keep the picker values, a Browse replaces them`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            userStore.setLastFilter("sports")
            val vm = viewModel()
            val sports = LiveTvFilter.Browse(category = "sports")
            assertEquals(sports, vm.uiState.value.browse)
            assertEquals(listOf("a1"), vm.uiState.value.rows.map { it.channel.key })
            // Inside Sports: a1 only (no country), so All = 1 and No country = 1.
            assertEquals(
                listOf(PickerValue(null, 1), PickerValue(LiveTvFilter.NO_COUNTRY, 1)),
                vm.uiState.value.pickers!!.country.values
            )
            vm.selectFilter(LiveTvFilter.Favorites)
            runCurrent()
            assertEquals(LiveTvFilter.Favorites, vm.uiState.value.filter)
            assertEquals(sports, vm.uiState.value.browse)
            vm.selectFilter(LiveTvFilter.ALL)
            runCurrent()
            assertEquals(LiveTvFilter.ALL, vm.uiState.value.browse)
            assertEquals(listOf("a1", "a3"), vm.uiState.value.rows.map { it.channel.key })
        }

    @Test
    fun `toggling a favorite twice adds then removes it`() = runTest(mainDispatcherRule.dispatcher) {
        seedChannels()
        val vm = viewModel()
        vm.toggleFavorite("a1")
        runCurrent()
        assertEquals(1, vm.uiState.value.counts[LiveTvFilter.Favorites])
        vm.toggleFavorite("a1")
        runCurrent()
        assertEquals(0, vm.uiState.value.counts[LiveTvFilter.Favorites])
    }

    @Test
    fun `a channel enters Recents after 10 s of play`() = runTest(mainDispatcherRule.dispatcher) {
        seedChannels()
        viewModel()
        tuneState.value = LiveTuneState.Playing(a1)
        runCurrent()
        advanceTimeBy(9_999)
        runCurrent()
        assertTrue(userStore.state.first().recents.isEmpty())
        advanceTimeBy(2)
        runCurrent()
        assertEquals("a1", userStore.state.first().recents.single().key)
    }

    @Test
    fun `a play interrupted before 10 s starts the count again`() = runTest(mainDispatcherRule.dispatcher) {
        seedChannels()
        viewModel()
        tuneState.value = LiveTuneState.Playing(a1)
        runCurrent()
        advanceTimeBy(6_000)
        tuneState.value = LiveTuneState.Tuning(a1, 1, 1)
        runCurrent()
        tuneState.value = LiveTuneState.Playing(a1)
        runCurrent()
        advanceTimeBy(6_000)
        runCurrent()
        assertTrue(userStore.state.first().recents.isEmpty())
        advanceTimeBy(4_001)
        runCurrent()
        assertEquals("a1", userStore.state.first().recents.single().key)
    }

    @Test
    fun `a lost channel is never tuned by focus, OK or zapping`() = runTest(mainDispatcherRule.dispatcher) {
        seedChannels()
        listOf("a1", "a2", "a3").forEach { userStore.toggleFavorite(it, null) }
        val vm = viewModel()
        val lost = vm.uiState.value.rows.single { it.lost }.channel
        vm.onRowFocused(lost)
        advanceTimeBy(1_000)
        runCurrent()
        assertFalse(vm.tuneNow(lost))
        verify(exactly = 0) { player.tune(any()) }

        // Favorites in number order: a1, a3, then lost a2 (moved to its source's end). From a3 the zap wraps to a1.
        tuneState.value = LiveTuneState.Playing(a3)
        assertEquals("a1", vm.zap(+1))
        verify(exactly = 1) { player.tune(match { it.key == "a1" }) }
    }

    /** Four listed channels in All; the player's state follows each tune, as the real one's does. */
    private suspend fun zapLineup(): List<Channel> {
        val list = listOf(ch("z1"), ch("z2"), ch("z3"), ch("z4"))
        channels.replaceSource("a", list)
        every { player.tune(any()) } answers { tuneState.value = LiveTuneState.Tuning(firstArg(), 0, 0) }
        return list
    }

    @Test
    fun `a full-screen zap run tunes its first press at once and the channel it stops on after the rest`() =
        runTest(mainDispatcherRule.dispatcher) {
            val z1 = zapLineup().first()
            val vm = viewModel()
            tuneState.value = LiveTuneState.Playing(z1)

            assertEquals("z2", vm.zap(+1, atRest = true))
            verify(exactly = 1) { player.tune(match { it.key == "z2" }) }
            advanceTimeBy(300)
            // Within the rest: the banner moves on from z2, nothing tunes.
            assertEquals("z3", vm.zap(+1, atRest = true))
            assertEquals("z3", vm.focusedKey.value)
            advanceTimeBy(300)
            assertEquals("z4", vm.zap(+1, atRest = true))
            advanceTimeBy(599)
            runCurrent()
            verify(exactly = 0) { player.tune(match { it.key == "z3" || it.key == "z4" }) }
            advanceTimeBy(2)
            runCurrent()
            verify(exactly = 1) { player.tune(match { it.key == "z4" }) }
            verify(exactly = 0) { player.tune(match { it.key == "z3" }) }
            // Skipped channels never become the last channel.
            assertEquals("z2", vm.previousKey.value)

            // A press after the rest starts a new run: at once, from the tuned channel.
            advanceTimeBy(1_000)
            assertEquals("z1", vm.zap(+1, atRest = true))
            verify(exactly = 1) { player.tune(match { it.key == "z1" }) }
            advanceTimeBy(1_000)
            runCurrent()
            verify(exactly = 3) { player.tune(any()) }
            assertEquals("z1", (tuneState.value as LiveTuneState.Tuning).channel.key)
        }

    @Test
    fun `a zap run ends without its tune when another tune or the screen leaving takes over`() =
        runTest(mainDispatcherRule.dispatcher) {
            val (z1, _, z3) = zapLineup()
            val vm = viewModel()
            tuneState.value = LiveTuneState.Playing(z1)

            vm.zap(+1, atRest = true) // z2 at once
            vm.zap(+1, atRest = true) // banner z3
            assertTrue(vm.tuneNow(z1)) // OK on a row, Back's last channel...: the run's pending z3 is dropped
            advanceTimeBy(1_000)
            runCurrent()
            verify(exactly = 0) { player.tune(match { it.key == "z3" }) }

            vm.zap(+1, atRest = true) // z2 at once (from z1)
            vm.zap(+1, atRest = true) // banner z3
            vm.stopPreview()
            advanceTimeBy(1_000)
            runCurrent()
            verify(exactly = 0) { player.tune(match { it.key == z3.key }) }

            // Outside full screen (list CH ±, Next channel) every zap tunes at once.
            tuneState.value = LiveTuneState.Playing(z1)
            vm.zap(+1)
            vm.zap(+1)
            verify(exactly = 1) { player.tune(match { it.key == "z3" }) }
        }

    @Test
    fun `a focus preview is no zap run, a run back to its first channel retunes nothing, retry and settle end a run`() =
        runTest(mainDispatcherRule.dispatcher) {
            val (z1, _, z3) = zapLineup()
            val vm = viewModel()
            tuneState.value = LiveTuneState.Playing(z1)

            // A pending focus preview (list) is not a run: the press tunes at once, from the playing z1.
            vm.onRowFocused(z3)
            assertEquals("z2", vm.zap(+1, atRest = true))
            verify(exactly = 1) { player.tune(match { it.key == "z2" }) }

            // Down then Up within the rest: back on z2, already tuned, so the rest tunes nothing.
            vm.zap(+1, atRest = true)
            assertEquals("z2", vm.zap(-1, atRest = true))
            advanceTimeBy(1_000)
            runCurrent()
            verify(exactly = 1) { player.tune(any()) }

            // Retry mid-run: the banner goes back to the playing channel and the run's channel never tunes.
            vm.zap(+1, atRest = true) // z3 at once
            assertEquals("z4", vm.zap(+1, atRest = true))
            vm.retry()
            assertEquals("z3", vm.focusedKey.value)
            advanceTimeBy(1_000)
            runCurrent()
            verify(exactly = 0) { player.tune(match { it.key == "z4" }) }

            // OK or Back mid-run settles it: the banner's channel tunes at once; outside a run settling does nothing.
            vm.zap(+1, atRest = true) // z4 at once
            assertEquals("z1", vm.zap(+1, atRest = true))
            vm.settleZap()
            verify(exactly = 1) { player.tune(match { it.key == "z1" }) }
            vm.settleZap()
            advanceTimeBy(1_000)
            runCurrent()
            verify(exactly = 1) { player.tune(match { it.key == "z1" }) }
            verify(exactly = 4) { player.tune(any()) } // z2, z3, z4, z1
        }

    @Test
    fun `Back to a lost last channel and a return to a focused lost channel tune nothing`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            listOf("a1", "a2", "a3").forEach { userStore.toggleFavorite(it, null) }
            val vm = viewModel()
            val lost = vm.uiState.value.rows.single { it.lost }.channel
            // Tuned the lost channel's key before it went lost: now it is the last channel.
            tuneState.value = LiveTuneState.Playing(lost.copy(lostAtMs = null))
            vm.tuneNow(a1)
            tuneState.value = LiveTuneState.Playing(a1)
            assertFalse(vm.lastChannel())
            assertEquals("a1", vm.focusedKey.value)

            vm.onRowFocused(lost)
            tuneState.value = LiveTuneState.Idle
            vm.resumePreview()
            runCurrent()
            verify(exactly = 0) { player.tune(match { it.key == lost.key }) }
        }

    @Test
    fun `openSchedule tunes a guided channel and derives its schedule, closeSchedule stops it`() =
        runTest(mainDispatcherRule.dispatcher) {
            val guided = ch("a1").copy(tvgId = "One.us")
            channels.replaceSource("a", listOf(guided, a3))
            sources.value = sources.value + LiveSource("g", SourceKind.XMLTV, "Pluto TV", "https://example.org/g.xml", 0L)
            // Real wall clock: the view model's minute ticker reads it.
            val now = System.currentTimeMillis()
            val airing = EpgProgramme(now - 600_000, now + 1_200_000, "Airing")
            val next = EpgProgramme(now + 1_200_000, now + 3_000_000, "Next")
            guides.put(
                "g",
                EpgSnapshot(
                    channels = mapOf("One.us" to EpgChannel("One.us", listOf("One"), null)),
                    // Listed twice, as i.mjh.nz's Pluto guide does: shown once.
                    programmes = mapOf("One.us" to listOf(airing, airing, next)),
                    windowStartMs = now, windowEndMs = now + 6 * 3_600_000L, complete = true
                )
            )
            val vm = viewModel()
            backgroundScope.launch { vm.schedule.collect {} }
            runCurrent()
            vm.selectFilter(LiveTvFilter.ALL)
            runCurrent()
            val rows = vm.uiState.value.rows.associateBy { it.channel.key }
            assertTrue(rows.getValue(guided.key).hasSchedule)
            assertFalse(rows.getValue(a3.key).hasSchedule)

            val firstId = vm.openSchedule(rows.getValue(guided.key).channel)
            runCurrent()
            verify(exactly = 1) { player.tune(match { it.key == guided.key }) }
            val open = vm.schedule.value!!
            assertEquals("Pluto TV", open.guideName)
            val titles = (open.today.items + open.tomorrow.items).map { it.programme.title }
            assertEquals(listOf("Airing", "Next"), titles)
            assertEquals(ScheduleTime.NOW, (open.today.items + open.tomorrow.items).first().time)

            // A reopen of the same channel is a new open (the column refocuses), even with no null seen between.
            assertEquals(firstId, open.openId)
            vm.closeSchedule()
            val reopenId = vm.openSchedule(rows.getValue(guided.key).channel)
            runCurrent()
            assertTrue(reopenId!! > firstId!!)
            assertEquals(reopenId, vm.schedule.value!!.openId)

            vm.closeSchedule()
            runCurrent()
            assertEquals(null, vm.schedule.value)

            // Its guide removed while open: the derived schedule turns null; the screen, which owns
            // the open, sees its shown schedule go and closes the column (LiveTvScreen, D5).
            vm.openSchedule(rows.getValue(guided.key).channel)
            runCurrent()
            assertTrue(vm.schedule.value != null)
            guides.remove("g")
            runCurrent()
            assertEquals(null, vm.schedule.value)
        }

    /** [programmes] as the guide of [a1], in the same place as a refresh would leave them. */
    private suspend fun guideOfA1(vararg programmes: EpgProgramme) = guides.put(
        "g",
        EpgSnapshot(
            channels = mapOf("One.us" to EpgChannel("One.us", listOf("One"), null)),
            programmes = mapOf("One.us" to programmes.toList()),
            windowStartMs = programmes.first().startMs, windowEndMs = programmes.last().stopMs, complete = true
        )
    )

    @Test
    fun `OK on a later programme sets its reminder and removes it, and the reminder follows the guide while Live TV shows`() =
        runTest(mainDispatcherRule.dispatcher) {
            channels.replaceSource("a", listOf(a1.copy(tvgId = "One.us", channelNumber = "6"), a3))
            sources.value = sources.value + LiveSource("g", SourceKind.XMLTV, "Kids guide", "https://example.org/g.xml", 0L)
            val now = System.currentTimeMillis()
            val airing = EpgProgramme(now - 600_000, now + 600_000, "Morning Toons")
            val later = EpgProgramme(now + 600_000, now + 1_200_000, "Story Time")
            guideOfA1(airing, later)
            val vm = viewModel()
            vm.resumePreview()
            runCurrent()

            assertFalse(vm.toggleReminder("a1", airing)) // started
            assertFalse(vm.toggleReminder("gone", later))
            assertTrue(vm.toggleReminder("a1", later))
            runCurrent()
            assertEquals(setOf(LiveReminderId("a1", later.startMs)), vm.reminderIds.value)
            val set = userStore.remindersFor(1).first().single()
            // No iptv-org data here: a channel with a tvg-id has no category a limit may go by.
            assertEquals(LiveReminder("a1", "a", later.startMs, later.stopMs, "Story Time", "a1", "6"), set)

            val moved = later.copy(startMs = later.startMs + 1, stopMs = later.stopMs + 60_000)
            guideOfA1(airing, moved)
            runCurrent()
            assertEquals(listOf(set.copy(startMs = moved.startMs, stopMs = moved.stopMs)), userStore.remindersFor(1).first())
            // D9: a programme the guide drops keeps its reminder where it was.
            guideOfA1(airing, moved.copy(title = "Story Time Special"))
            runCurrent()
            assertEquals(setOf(LiveReminderId("a1", moved.startMs)), vm.reminderIds.value)

            assertFalse(vm.toggleReminder("a1", moved)) // removed
            runCurrent()
            assertTrue(vm.reminderIds.value.isEmpty())
        }

    @Test
    fun `a reminder's Watch opens its channel instead of the focused row, through the tune gate, and only for its profile`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            val vm = viewModel()
            vm.onRowFocused(a1)
            fun arrive(ask: LiveReminderLink.Ask): Boolean {
                link.ask(ask)
                vm.resumePreview()
                return vm.openAsked()
            }
            assertTrue(arrive(LiveReminderLink.Ask(1, "a3")))
            verify(exactly = 0) { player.tune(match { it.key == "a1" }) }
            verify(exactly = 1) { player.tune(match { it.key == "a3" }) }
            assertEquals("a3", vm.focusedKey.value)
            assertNull(link.asked.value)

            // Lost, unknown or another profile's: nothing opens, the focused row plays.
            assertFalse(arrive(LiveReminderLink.Ask(1, "a2")))
            assertFalse(arrive(LiveReminderLink.Ask(1, "gone")))
            assertFalse(arrive(LiveReminderLink.Ask(2, "a1")))
            verify(exactly = 0) { player.tune(match { it.key != "a3" }) }
            verify(exactly = 4) { player.tune(match { it.key == "a3" }) }

            // Left before it could open: the next visit does not open it.
            link.ask(LiveReminderLink.Ask(1, "a1"))
            vm.stopPreview()
            assertNull(link.asked.value)
        }

    @Test
    fun `a film closing after its channel started does not mark the channel as not playing`() = runTest(mainDispatcherRule.dispatcher) {
        viewModel()
        runCurrent()
        screensaver.setPlaybackActive(true) // the film
        runCurrent()
        tuneState.value = LiveTuneState.Tuning(a1, 1, 1)
        runCurrent()
        screensaver.setPlaybackActive(false) // PlayerViewModel.onCleared, once its screen has faded out
        runCurrent()
        assertTrue(screensaver.playbackActive.value)
        tuneState.value = LiveTuneState.Idle
        runCurrent()
        assertFalse(screensaver.playbackActive.value)
        screensaver.setPlaybackActive(true) // a film again: an idle Live TV leaves it alone
        runCurrent()
        assertTrue(screensaver.playbackActive.value)
    }

    @Test
    fun `the link names the channel tuning or playing, not one that gave up`() = runTest(mainDispatcherRule.dispatcher) {
        viewModel()
        tuneState.value = LiveTuneState.Tuning(a1, 1, 1)
        runCurrent()
        assertEquals("a1", link.playing)
        tuneState.value = LiveTuneState.Idle
        runCurrent()
        assertNull(link.playing)
    }

    @Test
    fun `a lost channel opens no schedule`() = runTest(mainDispatcherRule.dispatcher) {
        seedChannels()
        listOf("a1", "a2", "a3").forEach { userStore.toggleFavorite(it, null) }
        val vm = viewModel()
        backgroundScope.launch { vm.schedule.collect {} }
        val lost = vm.uiState.value.rows.single { it.lost }
        assertFalse(lost.hasSchedule)
        // The guard itself, whatever the row says: a lost channel gets no open id and no tune.
        assertEquals(null, vm.openSchedule(lost.channel))
        runCurrent()
        assertEquals(null, vm.schedule.value)
        verify(exactly = 0) { player.tune(any()) }
    }

    @Test
    fun `the saved view opens, a picked one is saved, and only a grid view lays out the shown rows`() =
        runTest(mainDispatcherRule.dispatcher) {
            val guided = ch("a1").copy(tvgId = "One.us")
            channels.replaceSource("a", listOf(guided, a3))
            sources.value = sources.value + LiveSource("g", SourceKind.XMLTV, "Pluto TV", "https://example.org/g.xml", 0L)
            val now = System.currentTimeMillis()
            fun snapshot(title: String) = EpgSnapshot(
                channels = mapOf("One.us" to EpgChannel("One.us", listOf("One"), null)),
                programmes = mapOf("One.us" to listOf(EpgProgramme(now - 600_000, now + 1_200_000, title))),
                windowStartMs = now, windowEndMs = now + 6 * 3_600_000L, complete = true
            )
            guides.put("g", snapshot("Airing"))
            userStore.setLastView("guide")
            val vm = viewModel()
            val opened = vm.uiState.value
            assertEquals(LiveTvView.GUIDE, opened.view)
            val grid = opened.guide!!
            assertEquals(listOf("Airing"), grid.row(guided.key).map { it.programme.title })
            assertTrue(grid.row(a3.key).isEmpty())

            // Switching between the two grid views keeps the same layout (Spec 179).
            vm.selectView(LiveTvView.COMPACT)
            runCurrent()
            assertEquals(LiveTvView.COMPACT, vm.uiState.value.view)
            assertSame(grid, vm.uiState.value.guide)
            vm.selectView(LiveTvView.GUIDE)
            runCurrent()
            assertSame(grid, vm.uiState.value.guide)

            // A new minute alone lays nothing out again (the ticker reads the real clock, so its value
            // may or may not differ; either way the layout is the same object).
            advanceTimeBy(61_000)
            runCurrent()
            assertSame(grid, vm.uiState.value.guide)
            // A guide change does.
            guides.put("g", snapshot("Changed"))
            runCurrent()
            assertEquals(listOf("Changed"), vm.uiState.value.guide!!.row(guided.key).map { it.programme.title })
            // Only the shown filter's rows are laid out.
            vm.selectFilter(LiveTvFilter.Browse(category = "nothing"))
            runCurrent()
            assertTrue(vm.uiState.value.guide!!.row(guided.key).isEmpty())
            vm.selectFilter(LiveTvFilter.ALL)
            runCurrent()
            // The refs alone changing (No guide chosen) lays out again.
            vm.chooseGuide(guided.key, null)
            runCurrent()
            assertTrue(vm.uiState.value.guide!!.row(guided.key).isEmpty())
            vm.chooseGuide(guided.key, EpgRef("g", "One.us"))
            runCurrent()
            val beforeList = vm.uiState.value.guide!!
            assertEquals(listOf("Changed"), beforeList.row(guided.key).map { it.programme.title })

            vm.selectView(LiveTvView.LIST)
            runCurrent()
            assertEquals(LiveTvView.LIST, vm.uiState.value.view)
            assertNull(vm.uiState.value.guide)
            assertEquals("list", userStore.state.first().lastView)
            vm.selectView(LiveTvView.COMPACT)
            runCurrent()
            assertEquals("compact", userStore.state.first().lastView)
            // List let the layout go: back in a grid it is made again.
            val again = vm.uiState.value.guide!!
            assertNotSame(beforeList, again)
            // GuideRows compare by identity (Spec 179 P217: laid out as read): the same layout, row by row.
            assertEquals(beforeList.bounds, again.bounds)
            assertEquals(beforeList.row(guided.key), again.row(guided.key))
            assertEquals(beforeList.guideId(guided.key), again.guideId(guided.key))
        }

    @Test
    fun `nothing saved opens List`() = runTest(mainDispatcherRule.dispatcher) {
        seedChannels()
        val ui = viewModel().uiState.value
        assertEquals(LiveTvView.LIST, ui.view)
        assertNull(ui.guide)
    }

    /** One guided channel (a1, tvg-id One.us) beside a3 (no guide), and the guide source "g" holding its programme. */
    private suspend fun seedGuided(): Channel {
        val guided = ch("a1").copy(tvgId = "One.us")
        channels.replaceSource("a", listOf(guided, a3))
        sources.value = sources.value + LiveSource("g", SourceKind.XMLTV, "Pluto TV", "https://example.org/g.xml", 0L)
        putGuide("Airing")
        return guided
    }

    /** Guide [id] (default "g") with [title] airing on One.us now. */
    private suspend fun putGuide(title: String, id: String = "g") {
        val now = System.currentTimeMillis()
        guides.put(
            id,
            EpgSnapshot(
                channels = mapOf("One.us" to EpgChannel("One.us", listOf("One"), null)),
                programmes = mapOf("One.us" to listOf(EpgProgramme(now - 600_000, now + 1_200_000, title))),
                windowStartMs = now, windowEndMs = now + 6 * 3_600_000L, complete = true
            )
        )
    }

    @Test
    fun `an Xtream login's own guide counts as a guide source - its rows wait for it, then show it`() =
        runTest(mainDispatcherRule.dispatcher) {
            // Spec 109 S2.2: the login is the only source; its xmltv.php guide is cached under its id.
            sources.value = listOf(LiveSource("a", SourceKind.XTREAM, "tv.example.net", "http://tv.example.net:8080", 0L))
            val guided = ch("a1").copy(tvgId = "One.us")
            channels.replaceSource("a", listOf(guided, a3))
            putGuide("Airing", id = "a")
            guidesGate = CompletableDeferred()
            val vm = viewModel()
            vm.selectFilter(LiveTvFilter.ALL)
            runCurrent()
            assertEquals(listOf(guided.key, a3.key), vm.uiState.value.rows.map { it.channel.key })
            assertTrue(vm.uiState.value.rows.all { it.guideLoading })
            guidesGate.complete(Unit)
            runCurrent()
            val rows = vm.uiState.value.rows.associateBy { it.channel.key }
            assertEquals("Airing", rows.getValue(guided.key).now?.title)
            assertFalse(rows.getValue(a3.key).guideLoading)
        }

    @Test
    fun `an Xtream login with no guide cached waits for the guide read, then says No guide`() =
        runTest(mainDispatcherRule.dispatcher) {
            sources.value = listOf(LiveSource("a", SourceKind.XTREAM, "tv.example.net", "http://tv.example.net:8080", 0L))
            val guided = ch("a1").copy(tvgId = "One.us")
            channels.replaceSource("a", listOf(guided, a3))
            guidesGate = CompletableDeferred()
            val vm = viewModel()
            vm.selectFilter(LiveTvFilter.ALL)
            runCurrent()
            assertEquals(listOf(guided.key, a3.key), vm.uiState.value.rows.map { it.channel.key })
            assertTrue(vm.uiState.value.rows.all { it.guideLoading })
            guidesGate.complete(Unit)
            runCurrent()
            assertTrue(vm.uiState.value.rows.all { !it.guideLoading && !it.hasGuide })
        }

    @Test
    fun `rows show before the guides are read, saying the guide is loading, and gain now and next once matched`() =
        runTest(mainDispatcherRule.dispatcher) {
            val guided = seedGuided()
            guidesGate = CompletableDeferred()
            val vm = viewModel()
            vm.selectFilter(LiveTvFilter.ALL)
            runCurrent()
            // Channels first (D5): no skeleton, every row guide-less and loading, Right inert.
            val waiting = vm.uiState.value
            assertFalse(waiting.loading)
            assertEquals(listOf(guided.key, a3.key), waiting.rows.map { it.channel.key })
            assertTrue(waiting.rows.all { it.guideLoading && !it.hasGuide && it.now == null && !it.hasSchedule })
            vm.onRowFocused(guided)
            runCurrent()
            assertTrue(vm.info.value!!.guideLoading)
            val panel = vm.guidePanel(guided.key)!!
            assertTrue(panel.loading)
            assertTrue(panel.candidates.isEmpty())
            // The side panel waits on this to read again.
            val matched = backgroundScope.launch { vm.awaitGuideMatch() }
            runCurrent()
            assertTrue(matched.isActive)
            vm.resumePreview()
            runCurrent()
            coVerify(exactly = 0) { manager.refreshStale(any()) }

            guidesGate.complete(Unit)
            runCurrent()
            val rows = vm.uiState.value.rows.associateBy { it.channel.key }
            assertEquals("Airing", rows.getValue(guided.key).now?.title)
            assertFalse(rows.getValue(guided.key).guideLoading)
            // Matched and guide-less: now it says No guide, not loading.
            assertFalse(rows.getValue(a3.key).hasGuide)
            assertFalse(rows.getValue(a3.key).guideLoading)
            assertFalse(vm.info.value!!.guideLoading)
            assertEquals("Airing", vm.info.value!!.now?.title)
            assertTrue(matched.isCompleted)
            assertFalse(vm.guidePanel(guided.key)!!.loading)
            // The refresh waits for the guide read (it decides staleness from what is read).
            coVerify(exactly = 1) { manager.refreshStale(any()) }
        }

    @Test
    fun `a guide refresh after the first match never shows the loading line`() = runTest(mainDispatcherRule.dispatcher) {
        val guided = seedGuided()
        val vm = viewModel()
        vm.selectFilter(LiveTvFilter.ALL)
        runCurrent()
        val seen = mutableListOf<LiveTvUiState>()
        backgroundScope.launch { vm.uiState.collect { seen += it } }
        runCurrent()
        putGuide("Refreshed")
        runCurrent()
        assertEquals("Refreshed", vm.uiState.value.rows.single { it.channel.key == guided.key }.now?.title)
        assertTrue(seen.isNotEmpty())
        assertTrue(seen.none { ui -> ui.loading || ui.rows.any { it.guideLoading } })
    }

    @Test
    fun `without a guide source the rows never say the guide is loading`() = runTest(mainDispatcherRule.dispatcher) {
        seedChannels()
        guidesGate = CompletableDeferred()
        val vm = viewModel()
        vm.selectFilter(LiveTvFilter.ALL)
        runCurrent()
        val ui = vm.uiState.value
        assertFalse(ui.loading)
        assertTrue(ui.rows.isNotEmpty())
        assertTrue(ui.rows.none { it.guideLoading })
        assertFalse(vm.guidePanel(a1.key)!!.loading)
    }

    @Test
    fun `the screen's return after the first match shows no loading line`() = runTest(mainDispatcherRule.dispatcher) {
        val guided = seedGuided()
        val vm = viewModel(subscribe = false)
        val shown = launch { vm.uiState.collect {} }
        vm.selectFilter(LiveTvFilter.ALL)
        runCurrent()
        assertEquals("Airing", vm.uiState.value.rows.single { it.channel.key == guided.key }.now?.title)
        // The screen leaves: uiState stops 5 s later, refs (its upstream) 5 s after that.
        shown.cancel()
        advanceTimeBy(11_000)
        runCurrent()
        // The matches are kept while away (a reset would bring the loading line back on return).
        assertFalse(vm.guidePanel(guided.key)!!.loading)
        val seen = mutableListOf<LiveTvUiState>()
        backgroundScope.launch { vm.uiState.collect { seen += it } }
        runCurrent()
        assertTrue(seen.isNotEmpty())
        assertTrue(seen.none { ui -> ui.loading || ui.rows.any { it.guideLoading } })
        assertEquals("Airing", seen.last().rows.single { it.channel.key == guided.key }.now?.title)
    }

    @Test
    fun `search lists every listable channel whatever the filter, and closing brings the filter's rows back`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            userStore.setLastFilter("sports")
            val vm = viewModel()
            assertEquals(listOf("a1"), vm.uiState.value.rows.map { it.channel.key })

            vm.setSearchQuery("a3") // closed: ignored
            runCurrent()
            assertNull(vm.uiState.value.search)

            vm.openSearch()
            runCurrent()
            assertEquals("", vm.uiState.value.search?.query)
            assertFalse(vm.uiState.value.search!!.pending)
            assertTrue(vm.uiState.value.rows.isEmpty()) // nothing typed yet
            assertEquals(2, vm.uiState.value.search!!.total) // "Searching all 2 channels": lost a2 is not listable

            vm.setSearchQuery("a3") // outside Sports
            runCurrent()
            assertEquals(listOf("a3"), vm.uiState.value.rows.map { it.channel.key })

            vm.setSearchQuery("A") // both listed channels; lost a2 is not searched
            runCurrent()
            assertEquals(listOf("a1", "a3"), vm.uiState.value.rows.map { it.channel.key })
            // Zapping moves within the results (D15), not the Sports filter (a1 alone).
            tuneState.value = LiveTuneState.Playing(a1)
            assertEquals("a3", vm.zap(+1))

            val a3Number = vm.number("a3")!!
            assertEquals("2", a3Number) // lost a2 moved to its source's end
            vm.setSearchQuery(a3Number)
            runCurrent()
            val search = vm.uiState.value.search!!
            assertEquals(LiveChannelSearch.Tier.NUMBER_EXACT, search.hit("a3")?.tier)
            assertEquals(listOf("a3"), vm.uiState.value.rows.map { it.channel.key })

            // Zapping stays within the results.
            tuneState.value = LiveTuneState.Playing(a3)
            assertNull(vm.zap(+1))

            vm.closeSearch()
            runCurrent()
            assertNull(vm.uiState.value.search)
            assertEquals(listOf("a1"), vm.uiState.value.rows.map { it.channel.key })
        }

    @Test
    fun `with Preview on focus off a resting focus tunes nothing, OK still does, and the choice is kept`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            val vm = viewModel()
            assertTrue(vm.previewOnFocus.value)
            vm.togglePreviewOnFocus() // -> false
            runCurrent()
            assertFalse(vm.previewOnFocus.value)
            assertFalse(userStore.state.first().previewOnFocus)
            settleOpen(vm)

            vm.onRowFocused(a3)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals("a3", vm.focusedKey.value) // the info block still follows focus
            verify(exactly = 0) { player.tune(match { it.key == "a3" }) }
            assertTrue(vm.tuneNow(a3))
            verify(exactly = 1) { player.tune(match { it.key == "a3" }) }
            tuneState.value = LiveTuneState.Playing(a3)

            vm.togglePreviewOnFocus() // -> true
            runCurrent()
            vm.onRowFocused(a1)
            advanceTimeBy(700)
            runCurrent()
            verify(exactly = 2) { player.tune(match { it.key == "a1" }) } // the open's, then this rest's
        }

    /** The open's first rest (on a1) tunes whatever the setting; later rests are the ones under test. */
    private fun TestScope.settleOpen(vm: LiveTvViewModel) {
        vm.onRowFocused(a1)
        advanceTimeBy(700)
        runCurrent()
        verify(exactly = 1) { player.tune(match { it.key == "a1" }) }
        tuneState.value = LiveTuneState.Playing(a1)
    }

    @Test
    fun `a focus that lands before the Off is stored still never tunes`() = runTest(mainDispatcherRule.dispatcher) {
        seedChannels()
        val vm = viewModel()
        settleOpen(vm)
        vm.togglePreviewOnFocus() // -> false, not yet written when focus lands: the rest re-checks
        vm.onRowFocused(a3)
        advanceTimeBy(1_000)
        runCurrent()
        verify(exactly = 0) { player.tune(match { it.key == "a3" }) }
    }

    @Test
    fun `search rows follow rank, not number order`() = runTest(mainDispatcherRule.dispatcher) {
        val zee = Channel(key = "b1", sourceId = "a", name = "Zee News", streams = listOf(LiveStream("https://example.org/b1.m3u8")))
        val news = Channel(key = "b2", sourceId = "a", name = "News 24", streams = listOf(LiveStream("https://example.org/b2.m3u8")))
        channels.replaceSource("a", listOf(zee, news))
        val vm = viewModel()
        vm.openSearch()
        vm.setSearchQuery("news")
        runCurrent()
        assertEquals(listOf("b2", "b1"), vm.uiState.value.rows.map { it.channel.key })
        assertFalse(vm.uiState.value.search!!.pending)
    }

    @Test
    fun `the guide grid lays out the search results`() = runTest(mainDispatcherRule.dispatcher) {
        val guided = seedGuided()
        val vm = viewModel()
        vm.selectView(LiveTvView.GUIDE)
        vm.openSearch()
        vm.setSearchQuery("a3")
        runCurrent()
        assertTrue(vm.uiState.value.guide!!.row(guided.key).isEmpty()) // the guided channel is not a result
        vm.setSearchQuery(guided.key)
        runCurrent()
        assertTrue(vm.uiState.value.guide!!.row(guided.key).isNotEmpty())
    }

    @Test
    fun `open search follows lineup changes, and a filter picked meanwhile shows on close`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            val vm = viewModel()
            vm.openSearch()
            vm.setSearchQuery("a")
            runCurrent()
            assertEquals(listOf("a1", "a3"), vm.uiState.value.rows.map { it.channel.key })

            val seen = mutableListOf<LiveTvUiState>()
            backgroundScope.launch { vm.uiState.collect { seen += it } }
            runCurrent()
            seen.clear()
            vm.hideChannel("a3") // the index is made again from the new lineup
            runCurrent()
            // No frame shows the hidden channel, and a1 stays listed throughout (pending or not).
            assertTrue(seen.any { it.search?.pending == true }) // the frame before the index is made again
            assertTrue(seen.filter { it.search?.pending == true }.all { it.search!!.total == 1 }) // pending frames count the new lineup
            assertTrue(seen.none { ui -> ui.rows.any { it.channel.key == "a3" } })
            assertTrue(seen.all { ui -> ui.rows.any { it.channel.key == "a1" } })
            assertFalse(vm.uiState.value.search!!.pending)
            assertEquals(listOf("a1"), vm.uiState.value.rows.map { it.channel.key })
            assertNull(vm.uiState.value.search?.hit("a3"))

            // A filter picked while search is open shows once search closes.
            vm.selectFilter(LiveTvFilter.Favorites)
            runCurrent()
            assertEquals(listOf("a1"), vm.uiState.value.rows.map { it.channel.key })
            vm.closeSearch()
            runCurrent()
            assertEquals(LiveTvFilter.Favorites, vm.uiState.value.filter)
            assertTrue(vm.uiState.value.rows.isEmpty())
        }

    @Test
    fun `with Preview on focus off the screen's return plays the focused row, as with it on`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            val vm = viewModel()
            vm.togglePreviewOnFocus() // -> false
            runCurrent()
            vm.resumePreview()
            assertTrue(vm.tuneNow(a1))
            tuneState.value = LiveTuneState.Playing(a1)
            vm.onRowFocused(a3)
            advanceTimeBy(1_000)
            runCurrent()
            verify(exactly = 0) { player.tune(match { it.key == "a3" }) }
            vm.stopPreview()
            tuneState.value = LiveTuneState.Idle
            vm.resumePreview() // D13: the focused row, not a remembered channel
            verify(exactly = 1) { player.tune(match { it.key == "a3" }) }
        }

    @Test
    fun `turning Preview on focus back on lets the next rest tune`() = runTest(mainDispatcherRule.dispatcher) {
        seedChannels()
        userStore.setPreviewOnFocus(false)
        val vm = viewModel()
        assertFalse(vm.previewOnFocus.value) // the stored Off is read
        settleOpen(vm)
        vm.togglePreviewOnFocus() // -> true, not yet stored when focus lands: the rest reads it at its end
        vm.onRowFocused(a3)
        advanceTimeBy(700)
        runCurrent()
        verify(exactly = 1) { player.tune(match { it.key == "a3" }) }
    }

    /**
     * A cold open (Spec 111 Q1, 2026-11-23): the screen resumes before the channels are read (LiveTvScreen's
     * start effect runs first), then rests on the row its initial focus picks (the seeded focus when the
     * rows list it, else the first row). Nothing tunes before that rest, which tunes [expected] once
     * whatever the setting; a later rest tunes only with Preview on focus on.
     */
    private fun TestScope.coldOpen(previewOn: Boolean, focused: String, expected: String) {
        val gate = CompletableDeferred<Unit>()
        coEvery { manager.loadChannels() } coAnswers { gate.await() }
        val vm = viewModel()
        vm.resumePreview()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(focused, vm.focusedKey.value) // the last-watched channel, seeded
        assertEquals(previewOn, vm.previewOnFocus.value)
        advanceTimeBy(1_000)
        runCurrent()
        verify(exactly = 0) { player.tune(any()) } // never the raw last-watched key

        val rows = vm.uiState.value.rows
        val first = rows.firstOrNull { it.channel.key == focused } ?: rows.first()
        assertEquals(expected, first.channel.key)
        vm.onRowFocused(first.channel)
        advanceTimeBy(700)
        runCurrent()
        verify(exactly = 1) { player.tune(any()) }
        verify(exactly = 1) { player.tune(match { it.key == expected }) }
        tuneState.value = LiveTuneState.Playing(first.channel)

        val next = if (expected == "a1") a3 else a1
        vm.onRowFocused(next)
        advanceTimeBy(1_000)
        runCurrent()
        verify(exactly = if (previewOn) 1 else 0) { player.tune(match { it.key == next.key }) }
    }

    @Test
    fun `with Preview on focus off a cold open plays the last-watched row once the screen rests on it`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            userStore.recordWatched("a3", 1)
            userStore.setPreviewOnFocus(false)
            coldOpen(previewOn = false, focused = "a3", expected = "a3")
        }

    @Test
    fun `with Preview on focus on a cold open leaves the first tune to the focused row's rest`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            userStore.recordWatched("a3", 1)
            coldOpen(previewOn = true, focused = "a3", expected = "a3")
        }

    @Test
    fun `with Preview on focus off a cold open on Favorites plays the first favorite, not the unlisted last-watched`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            userStore.toggleFavorite("a1", null)
            userStore.toggleFavorite("a3", null)
            userStore.recordWatched("a1", 1)
            userStore.toggleFavorite("a1", null) // a1 last watched, no longer a favorite: Favorites opens on a3
            userStore.setPreviewOnFocus(false)
            coldOpen(previewOn = false, focused = "a1", expected = "a3")
        }

    @Test
    fun `with Preview on focus off a cold open on a saved filter plays its first row, not the unlisted last-watched`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            userStore.setLastFilter("sports")
            userStore.recordWatched("a3", 1)
            userStore.setPreviewOnFocus(false)
            coldOpen(previewOn = false, focused = "a3", expected = "a1")
        }

    @Test
    fun `with Preview on focus off a cold open left while loading resumes no unlisted last-watched`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            userStore.setLastFilter("sports")
            userStore.recordWatched("a3", 1)
            userStore.setPreviewOnFocus(false)
            val gate = CompletableDeferred<Unit>()
            coEvery { manager.loadChannels() } coAnswers { gate.await() }
            val vm = viewModel()
            vm.resumePreview()
            vm.stopPreview() // left during the skeleton
            gate.complete(Unit)
            runCurrent()
            assertEquals("a3", vm.focusedKey.value)
            vm.resumePreview() // back: Sports does not list a3
            runCurrent()
            verify(exactly = 0) { player.tune(any()) }
            vm.onRowFocused(a1) // the screen's first focus
            advanceTimeBy(700)
            runCurrent()
            verify(exactly = 1) { player.tune(any()) }
            verify(exactly = 1) { player.tune(match { it.key == "a1" }) }
        }

    @Test
    fun `with Preview on focus off a first focus that cannot tune passes the open tune to the next rest, once`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            userStore.setPreviewOnFocus(false)
            val vm = viewModel()
            val lost = ch("a2").copy(lostAtMs = 1L)
            vm.onRowFocused(lost) // a lost first row never tunes
            advanceTimeBy(1_000)
            runCurrent()
            verify(exactly = 0) { player.tune(any()) }
            vm.onRowFocused(a3)
            advanceTimeBy(700)
            runCurrent()
            verify(exactly = 1) { player.tune(match { it.key == "a3" }) }
            tuneState.value = LiveTuneState.Playing(a3)
            vm.onRowFocused(a1)
            advanceTimeBy(1_000)
            runCurrent()
            verify(exactly = 0) { player.tune(match { it.key == "a1" }) }
        }

    @Test
    fun `with Preview on focus off a cold open with a lost last-watched plays the first row`() =
        runTest(mainDispatcherRule.dispatcher) {
            seedChannels()
            userStore.recordWatched("a2", 1) // a2 is lost: All does not list it
            userStore.setPreviewOnFocus(false)
            coldOpen(previewOn = false, focused = "a2", expected = "a1")
        }

    @Test
    fun `a pending number match re-ranks or drops out once its channel is renumbered`() =
        runTest(mainDispatcherRule.dispatcher) {
            fun numbered(chno: String) =
                Channel(key = "b1", sourceId = "a", name = "Alpha 5", channelNumber = chno, streams = listOf(LiveStream("https://example.org/b1.m3u8")))
            channels.replaceSource("a", listOf(numbered("5")))
            val vm = viewModel()
            vm.openSearch()
            vm.setSearchQuery("5")
            runCurrent()
            assertEquals(LiveChannelSearch.Tier.NUMBER_EXACT, vm.uiState.value.search?.hit("b1")?.tier)

            val seen = mutableListOf<LiveTvUiState>()
            backgroundScope.launch { vm.uiState.collect { seen += it } }
            runCurrent()
            seen.clear()
            channels.replaceSource("a", listOf(numbered("7")))
            runCurrent()
            assertTrue(seen.any { it.search?.pending == true })
            // Every frame after the renumber, pending ones included, has b1 by its name, never its old number.
            val tiers = seen.mapNotNull { it.search?.hit("b1")?.tier }
            assertTrue(tiers.isNotEmpty())
            assertTrue(tiers.all { it == LiveChannelSearch.Tier.WORD_START })

            seen.clear()
            vm.setSearchQuery("55") // matched nothing before: a renumber to 55 only shows once the index is made again
            runCurrent()
            channels.replaceSource("a", listOf(numbered("55")))
            runCurrent()
            val pending = seen.filter { it.search?.pending == true }
            assertTrue(pending.isNotEmpty())
            assertTrue(pending.all { it.search!!.hits.isEmpty() })
            assertEquals(LiveChannelSearch.Tier.NUMBER_EXACT, vm.uiState.value.search?.hit("b1")?.tier)
        }

    @Test
    fun `open search stays open and pending while an unload's reread waits`() = runTest(mainDispatcherRule.dispatcher) {
        seedChannels()
        val vm = viewModel() // the screen is not started: the reread waits for it
        vm.openSearch()
        vm.setSearchQuery("a")
        runCurrent()
        assertFalse(vm.uiState.value.search!!.pending)
        channels.unload()
        unloads.value = 1
        runCurrent()
        val ui = vm.uiState.value
        assertTrue(ui.loading)
        assertEquals("a", ui.search?.query)
        assertTrue(ui.search!!.pending)
        assertTrue(ui.search!!.hits.isEmpty())
        assertEquals(0, ui.search!!.total) // no count while the stores are read again
    }

    // Spec 220 D10: channels per child.

    private suspend fun limitTo(vararg keys: String) =
        channelsStore.write(2, LiveChannelChoice(limited = true, channels = keys.toSet()))

    private fun tuneFake() {
        every { player.tune(any()) } answers { tuneState.value = LiveTuneState.Playing(firstArg()) }
        every { player.stop() } answers { tuneState.value = LiveTuneState.Idle }
    }

    @Test
    fun `a limited profile lists, searches and tunes its channels only`() = runTest(mainDispatcherRule.dispatcher) {
        storedProfileId.value = 2
        seedChannels()
        limitTo("a1")
        userStore.toggleFavorite("a3", null)
        userStore.recordWatched("a3", 1)
        val vm = viewModel()
        vm.selectFilter(LiveTvFilter.ALL)
        runCurrent()
        val ui = vm.uiState.value
        assertTrue(ui.limited)
        assertEquals(listOf("a1"), ui.rows.map { it.channel.key })
        assertEquals(mapOf(LiveTvFilter.Favorites to 0, LiveTvFilter.Recents to 0), ui.counts)
        assertEquals("1", vm.number("a1"))
        assertNull(vm.channel("a3"))
        vm.openSearch()
        vm.setSearchQuery("a3")
        runCurrent()
        assertTrue(vm.uiState.value.search!!.hits.isEmpty())

        // A stale row (OK, Right, a rest) is refused; so is changing Live TV for the whole home.
        assertFalse(vm.tuneNow(a3))
        assertNull(vm.openSchedule(a3))
        vm.onRowFocused(a3)
        advanceTimeBy(700)
        verify(exactly = 0) { player.tune(any()) }
        assertTrue(vm.tuneNow(a1))
        verify(exactly = 1) { player.tune(match { it.key == "a1" }) }
        vm.hideChannel("a1")
        vm.chooseGuide("a1", null)
        vm.addPack()
        vm.addBroadcasters()
        runCurrent()
        assertNotNull(vm.channel("a1"))
        assertTrue(channels.overrides.value.isEmpty())
        coVerify(exactly = 0) { manager.addPack() }
        coVerify(exactly = 0) { manager.addBroadcasters() }
    }

    @Test
    fun `a limited profile with nothing to show says so, and one with a lost favorite keeps its list (stage A5)`() =
        runTest(mainDispatcherRule.dispatcher) {
            storedProfileId.value = 2
            seedChannels()
            limitTo()
            val vm = viewModel()
            runCurrent()
            assertTrue(vm.uiState.value.nothingAllowed)
            limitTo("a1")
            runCurrent()
            assertFalse(vm.uiState.value.nothingAllowed)
            channels.replaceSource("a", listOf(a3)) // a1 lost: listed in Favorites and Recents only
            runCurrent()
            assertTrue(vm.uiState.value.nothingAllowed)
            userStore.toggleFavorite("a1", null)
            runCurrent()
            assertFalse(vm.uiState.value.nothingAllowed)
        }

    @Test
    fun `nothing shows or tunes until the profile and its limit are read`() = runTest(mainDispatcherRule.dispatcher) {
        storedProfileId.value = null
        seedChannels()
        val vm = viewModel()
        assertTrue(vm.uiState.value.loading)
        assertFalse(vm.tuneNow(a1))
        vm.hideChannel("a1")
        storedProfileId.value = 1
        runCurrent()
        assertEquals(listOf("a1", "a3"), vm.uiState.value.rows.map { it.channel.key })
        assertFalse(vm.uiState.value.limited)
        assertTrue(vm.tuneNow(a1))
    }

    @Test
    fun `a playing channel that leaves the limited lineup stops and says so, a lost one plays on`() =
        runTest(mainDispatcherRule.dispatcher) {
            storedProfileId.value = 2
            seedChannels()
            limitTo("a1", "a3")
            tuneFake()
            val vm = viewModel()
            val taken = mutableListOf<String>()
            backgroundScope.launch { vm.channelTaken.collect { taken += it } }
            vm.resumePreview()
            assertTrue(vm.tuneNow(a1))
            runCurrent()
            channels.replaceSource("a", listOf(a3)) // a1 lost: still held
            runCurrent()
            assertEquals("a1", tuneState.value.channel?.key)
            assertTrue(taken.isEmpty())

            tuneState.value = LiveTuneState.Tuning(a1, 1, 2) // any state but idle
            limitTo("a3")
            runCurrent()
            assertEquals(LiveTuneState.Idle, tuneState.value)
            assertEquals(listOf("a1"), taken)
            // Retry and the next stream of a channel taken away are refused too.
            tuneState.value = LiveTuneState.Playing(a1)
            vm.retry()
            vm.nextStream()
            verify(exactly = 0) { player.retry() }
            verify(exactly = 0) { player.nextStream() }
        }

    @Test
    fun `a limit set while the screen is away refuses the lineup held from before`() = runTest(mainDispatcherRule.dispatcher) {
        storedProfileId.value = 2
        seedChannels()
        val vm = viewModel(subscribe = false)
        vm.resumePreview()
        val screen = launch { vm.uiState.collect {} }
        runCurrent()
        vm.stopPreview()
        screen.cancel()
        advanceTimeBy(6_000)
        limitTo("a3")
        runCurrent()
        assertFalse(vm.tuneNow(a1))
        assertNull(vm.channel("a1"))
        verify(exactly = 0) { player.tune(any()) }
    }

    @Test
    fun `another active profile stops the player and is never served`() = runTest(mainDispatcherRule.dispatcher) {
        seedChannels()
        tuneFake()
        val vm = viewModel()
        vm.resumePreview()
        assertTrue(vm.tuneNow(a1))
        runCurrent()
        storedProfileId.value = 2
        runCurrent()
        assertEquals(LiveTuneState.Idle, tuneState.value)
        assertTrue(vm.uiState.value.loading)
        assertFalse(vm.tuneNow(a1))
        vm.stopPreview()
        vm.resumePreview()
        assertEquals(LiveTuneState.Idle, tuneState.value)
        // Back under the profile it opened for, it serves again.
        storedProfileId.value = 1
        runCurrent()
        assertTrue(vm.tuneNow(a1))
    }

    @Test
    fun `the Sources route waits for the limit and refuses a limited profile`() = runTest(mainDispatcherRule.dispatcher) {
        storedProfileId.value = null
        limitTo("a1")
        every { profiles.profiles } returns MutableStateFlow(listOf(UserProfile(id = 2, name = "Zayn", avatarColorHex = "#E8743B")))
        val access = LiveTvAccessViewModel(profiles, channelsStore)
        runCurrent()
        assertNull(access.sourcesAllowed.value)
        storedProfileId.value = 2
        runCurrent()
        assertEquals(false, access.sourcesAllowed.value)
        assertEquals("Zayn", access.profileName.value)
        storedProfileId.value = 1
        runCurrent()
        assertEquals(true, access.sourcesAllowed.value)
    }
}
