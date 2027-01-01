package com.nuvio.tv.livetv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.Player
import com.nuvio.tv.LocalContentFocusRequester
import com.nuvio.tv.core.player.ScreensaverController
import com.nuvio.tv.core.player.SleepTimer
import com.nuvio.tv.core.player.SubtitleBox
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.livetv.data.ChannelRepository
import com.nuvio.tv.livetv.data.GuideRepository
import com.nuvio.tv.livetv.data.HiddenChannelStore
import com.nuvio.tv.livetv.data.LiveAspectStore
import com.nuvio.tv.livetv.data.LiveTvUserStore
import com.nuvio.tv.livetv.data.ProfileLiveChannelsStore
import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.model.LiveStream
import com.nuvio.tv.livetv.parse.EpgChannel
import com.nuvio.tv.livetv.parse.EpgProgramme
import com.nuvio.tv.livetv.parse.EpgSnapshot
import com.nuvio.tv.livetv.player.LivePlayer
import com.nuvio.tv.livetv.player.LiveTracks
import com.nuvio.tv.livetv.player.LiveTuneState
import com.nuvio.tv.livetv.player.StreamHealthStore
import com.nuvio.tv.livetv.source.IptvMetadataRepository
import com.nuvio.tv.livetv.source.LiveSource
import com.nuvio.tv.livetv.source.LiveSourceManager
import com.nuvio.tv.livetv.source.SourceFetcher
import com.nuvio.tv.livetv.source.SourceKind
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.marquee.LocalMarqueeToast
import com.nuvio.tv.ui.components.marquee.MarqueeToastState
import com.nuvio.tv.ui.theme.NuvioPrimitives
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import java.io.File
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import okhttp3.OkHttpClient

/** [LiveTvContent] on [screen] with a real [LiveTvViewModel] over stores in [root]; only the source manager and the player are fakes. */
internal class LiveTvContentFixture(private val screen: ScreenHarness, private val root: File) {

    private val io = Dispatchers.Unconfined
    private val prefs = TestPreferencesDataStore()
    val factory = mockk<ProfileDataStoreFactory>().also { every { it.get(any(), any()) } returns prefs }
    val profile = MutableStateFlow(1)
    private val profiles = mockk<ProfileManager>().also {
        every { it.activeProfileId } returns profile
        every { it.storedActiveProfileId } returns profile
    }
    val userStore = LiveTvUserStore(factory, profiles)
    val limits = ProfileLiveChannelsStore(factory)
    val hidden = HiddenChannelStore(root, io)
    val aspects = LiveAspectStore(root, io)

    /** What the player says: nothing tunes unless a test makes it. */
    val tune = MutableStateFlow<LiveTuneState>(LiveTuneState.Idle)
    val tracks = MutableStateFlow(LiveTracks.NONE)
    val subtitleStyle = MutableStateFlow(SubtitleStyleSettings())
    val subtitleBox = SubtitleBox()
    val picture = MutableStateFlow<Player?>(null)
    val player = mockk<LivePlayer>(relaxed = true).also {
        every { it.state } returns tune
        every { it.tracks } returns tracks
        every { it.player } returns picture
        every { it.subtitleStyle } returns subtitleStyle
        every { it.subtitleBox } returns subtitleBox
        every { it.stream } returns MutableStateFlow(null)
        every { it.rateFamily } returns MutableStateFlow(null)
        every { it.frameRateMatching } returns MutableStateFlow(false)
    }

    val link = LiveReminderLink()

    private val time = TestCoroutineScheduler()

    /** On its own clock, which only [advance] moves. */
    val sleepTimer = SleepTimer(CoroutineScope(StandardTestDispatcher(time))) { time.currentTime }

    lateinit var vm: LiveTvViewModel
        private set
    val toast = MarqueeToastState()

    private val owner = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }
    val lifecycle: LifecycleRegistry get() = owner.lifecycle

    /** Runs the sleep timer on by [by]; nothing else moves. */
    fun advance(by: Duration) {
        time.advanceTimeBy(by.toMillis())
        time.runCurrent()
    }

    fun name(n: Int) = "Toon $n"

    /** For `@After`: a mock keeps every call for the whole test run. */
    fun clear() {
        sleepTimer.turnOff()
        clearMocks(player)
    }

    /** Channels `Toon 1`..[count], all favorites, in [view] on [filter]; the first one's guide lists [programmes]. */
    fun open(count: Int, filter: LiveTvFilter, view: LiveTvView = LiveTvView.LIST, programmes: List<EpgProgramme> = emptyList()) {
        val playlist = LiveSource("a", SourceKind.M3U, "Kids", "https://example.org/a.m3u", 0L)
        val guide = LiveSource("g", SourceKind.XMLTV, "Kids guide", "https://example.org/g.xml", 0L)
        val guides = GuideRepository(root, io)
        val manager = mockk<LiveSourceManager>().also {
            every { it.sources } returns MutableStateFlow(if (programmes.isEmpty()) listOf(playlist) else listOf(playlist, guide))
            every { it.unloads } returns MutableStateFlow(0)
            coEvery { it.loadChannels() } just runs
            coEvery { it.loadGuides() } just runs
            coEvery { it.refreshStale(any()) } just runs
        }
        val channels = ChannelRepository(root, { 0L }, io)
        runBlocking {
            channels.replaceSource("a", (1..count).map {
                Channel(key = "k$it", sourceId = "a", name = name(it), tvgId = "Toon$it.us", streams = listOf(LiveStream("https://example.org/$it.m3u8")))
            })
            (1..count).forEach { userStore.toggleFavorite("k$it", null) }
            userStore.setLastFilter(filter.id)
            userStore.setLastView(view.id)
            if (programmes.isNotEmpty()) {
                val snapshot = EpgSnapshot(
                    channels = mapOf("Toon1.us" to EpgChannel("Toon1.us", listOf(name(1)), null)),
                    programmes = mapOf("Toon1.us" to programmes),
                    windowStartMs = programmes.first().startMs, windowEndMs = programmes.last().stopMs, complete = true
                )
                guides.put("g", snapshot)
            }
        }
        vm = LiveTvViewModel(
            manager, channels, guides,
            IptvMetadataRepository(root, SourceFetcher(OkHttpClient(), io), { 0L }, io, "http://127.0.0.1:1/"),
            hidden, StreamHealthStore(root, io, CoroutineScope(io)), userStore,
            ScreensaverController(mockk(relaxed = true)) { 0L }, player,
            profiles, limits, link, aspects, sleepTimer, Dispatchers.Main
        )
        lifecycle.currentState = Lifecycle.State.RESUMED
        screen.show {
            val ui by vm.uiState.collectAsState()
            CompositionLocalProvider(
                LocalContentFocusRequester provides remember { FocusRequester() },
                LocalLifecycleOwner provides owner,
                LocalMarqueeToast provides toast
            ) {
                // As on the screen: without a box round it every part would be stretched to the window.
                Box(Modifier.fillMaxSize().background(NuvioPrimitives.black)) {
                    if (!ui.loading) LiveTvContent(viewModel = vm, ui = ui, onOpenSources = {})
                }
            }
        }
    }
}
