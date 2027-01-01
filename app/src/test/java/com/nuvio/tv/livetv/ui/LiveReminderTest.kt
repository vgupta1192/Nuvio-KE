package com.nuvio.tv.livetv.ui

import android.app.Application
import android.os.SystemClock
import android.view.KeyEvent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.livetv.data.ChannelRepository
import com.nuvio.tv.livetv.data.HiddenChannelStore
import com.nuvio.tv.livetv.data.LiveChannelChoice
import com.nuvio.tv.livetv.data.LiveReminder
import com.nuvio.tv.livetv.data.LiveReminderId
import com.nuvio.tv.livetv.data.LiveTvUserStore
import com.nuvio.tv.livetv.data.ProfileLiveChannelsStore
import com.nuvio.tv.livetv.parse.EpgProgramme
import com.nuvio.tv.livetv.player.LiveTuneState
import com.nuvio.tv.livetv.source.LiveSource
import com.nuvio.tv.livetv.source.SourceKind
import com.nuvio.tv.livetv.source.SourceStore
import com.nuvio.tv.navigateToTopBarRoute
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.navigation.Screen
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 225 D4 (stages D1-D3): setting a reminder in the guide and the day schedule, its card, and Watch. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class LiveReminderTest {

    @get:Rule
    val screen = ScreenHarness()

    @get:Rule
    val tmp = TemporaryFolder()

    private val io = Dispatchers.Unconfined
    private val files = mutableMapOf<Pair<Int, String>, TestPreferencesDataStore>()
    private val factory = mockk<ProfileDataStoreFactory>().also { f ->
        every { f.get(any(), any()) } answers { files.getOrPut(firstArg<Int>() to secondArg<String>()) { TestPreferencesDataStore() } }
    }
    private val profile = MutableStateFlow<Int?>(KID)
    private val userStore = LiveTvUserStore(factory, mockk<ProfileManager>().also { every { it.activeProfileId } returns MutableStateFlow(KID) })
    private val limits = ProfileLiveChannelsStore(factory)
    private val hidden by lazy { HiddenChannelStore(tmp.root, io) }
    private val link = LiveReminderLink()
    private var watched = 0

    /** The wall clock: runs with the harness's frames. */
    private val offset = 1_800_000_000_000L - SystemClock.uptimeMillis()
    private fun now() = offset + SystemClock.uptimeMillis()

    private fun reminder(key: String = "k1", title: String = "Story Time", inMs: Long = 5_000) =
        LiveReminder(key, "a", now() + inMs, now() + inMs + 1_800_000, title, "Toon Town", "6", setOf("kids"))

    private fun set(vararg reminders: LiveReminder) = runBlocking { reminders.forEach { assertTrue(userStore.toggleReminder(KID, it, now())) } }

    private fun showHost(source: Boolean = true) {
        val sources = SourceStore(tmp.root, io)
        if (source) runBlocking { sources.upsert(LiveSource("a", SourceKind.M3U, "Kids", "https://example.org/a.m3u", 0L)) }
        // As a new start would read them.
        val vm = LiveReminderViewModel(
            profile, userStore, limits, HiddenChannelStore(tmp.root, io), SourceStore(tmp.root, io),
            ChannelRepository(tmp.root, { 0L }, io), link, ::now
        )
        screen.show { LiveReminderHost(onWatch = { watched++ }, viewModel = vm) }
    }

    private fun seconds(count: Int) = screen.frames(count * 1_000 / 16 + 1)
    private fun cardShows(title: String = "Story Time") = screen.shows(title) && screen.shows("STARTING NOW")

    @Test
    fun `the card comes at the start, opens on Not now, and OK or Back closes it for good`() {
        set(reminder(), reminder(key = "k2", title = "Toon Hour", inMs = 40_000))
        showHost()
        assertFalse(cardShows())
        seconds(5)
        assertTrue(cardShows())
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertFalse(cardShows())
        seconds(20)
        assertFalse(cardShows())
        seconds(15)
        assertTrue(cardShows("Toon Hour"))
        screen.press(KeyEvent.KEYCODE_BACK)
        assertFalse(cardShows("Toon Hour"))
        assertEquals(0, watched)
        assertNull(link.asked.value)
    }

    @Test
    fun `Watch asks for the channel and goes to Live TV`() {
        set(reminder())
        showHost()
        seconds(5)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue(cardShows())
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertFalse(cardShows())
        assertEquals(1, watched)
        assertEquals(LiveReminderLink.Ask(KID, "k1"), link.asked.value)
    }

    @Test
    fun `the card closes after 15 seconds, and one starting at the same time follows it`() {
        set(reminder(), reminder(key = "k2", title = "Toon Hour"))
        showHost()
        fun framesUntil(done: () -> Boolean): Long {
            repeat(2_000) { if (!done()) screen.frames(1) }
            assertTrue(done())
            return now()
        }
        val shown = framesUntil { cardShows() }
        assertFalse(cardShows("Toon Hour"))
        val next = framesUntil { cardShows("Toon Hour") }
        assertFalse(cardShows())
        assertTrue("shown for ${next - shown} ms", next - shown in 14_900..15_200)
        screen.settle()
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER) // on Not now again
        assertFalse(cardShows("Toon Hour"))
        assertEquals(0, watched)
    }

    @Test
    fun `another profile taking over closes the card`() {
        set(reminder())
        showHost()
        seconds(5)
        assertTrue(cardShows())
        profile.value = 1
        seconds(1)
        assertFalse(cardShows())
    }

    @Test
    fun `back in the app within a minute of the start shows it, later does not`() {
        val late = reminder(inMs = 1_000)
        val recent = reminder(key = "k2", title = "Toon Hour", inMs = 10_000)
        set(late, recent)
        screen.show {}
        seconds(62)
        showHost()
        assertTrue(cardShows("Toon Hour"))
        screen.press(KeyEvent.KEYCODE_BACK)
        assertFalse(cardShows() || cardShows("Toon Hour"))
    }

    @Test
    fun `leaving during the first of two cards ends it, and a quick return shows the second`() {
        set(reminder(), reminder(key = "k2", title = "Toon Hour"))
        showHost()
        seconds(5)
        assertTrue(cardShows())
        profile.value = null // run()'s work is cancelled, as when the app stops
        seconds(1)
        assertFalse(cardShows() || cardShows("Toon Hour"))
        profile.value = KID
        seconds(1)
        assertTrue(cardShows("Toon Hour") && !cardShows())
    }

    private fun noCard(because: String) {
        showHost(source = because != "its source is gone")
        seconds(8)
        assertFalse(because, cardShows())
    }

    @Test
    fun `no card for a channel outside the limit of that moment`() {
        set(reminder())
        runBlocking { limits.write(KID, LiveChannelChoice(limited = true, categories = setOf("nature"))) }
        noCard("not allowed")
    }

    @Test
    fun `a limit that ticks its category or the channel lets it through`() {
        set(reminder(), reminder(key = "k2", title = "Toon Hour").copy(categories = emptySet()))
        runBlocking { limits.write(KID, LiveChannelChoice(limited = true, categories = setOf("kids"), channels = setOf("k2"))) }
        showHost()
        seconds(5)
        assertTrue(cardShows())
        screen.press(KeyEvent.KEYCODE_BACK)
        assertTrue(cardShows("Toon Hour"))
    }

    @Test
    fun `no card when the limit cannot be read`() {
        set(reminder())
        runBlocking { limits.write(KID, LiveChannelChoice(limited = true, categories = setOf("kids"))) }
        files.remove(KID to "profile_live_channels") // the marker in live_tv still says there is one
        noCard("limit unreadable")
    }

    @Test
    fun `no card with Live TV off for the profile`() {
        set(reminder())
        runBlocking { userStore.setEnabled(KID, false) }
        noCard("Live TV off")
    }

    @Test
    fun `no card for a hidden channel`() {
        set(reminder())
        runBlocking { hidden.setHidden("k1", true) }
        noCard("hidden")
    }

    @Test
    fun `no card when the hidden list cannot be read`() {
        set(reminder())
        File(tmp.root, "hidden.json").writeText("{")
        noCard("hidden list unreadable")
    }

    @Test
    fun `no card once its source is gone`() {
        set(reminder())
        noCard("its source is gone")
    }

    @Test
    fun `no card for the channel already playing`() {
        set(reminder())
        link.setPlaying(this, "k1")
        noCard("already playing")
    }

    // Live TV's side.

    private val fixture = lazy { LiveTvContentFixture(screen, tmp.root) }
    private val live by fixture

    @After
    fun clearPlayer() {
        if (fixture.isInitialized()) live.clear()
    }
    private val wall = System.currentTimeMillis()
    private val airing = EpgProgramme(wall - 600_000, wall + 1_200_000, "Morning Toons")
    private val later = EpgProgramme(wall + 1_200_000, wall + 3_000_000, "Story Time")
    private fun saved() = runBlocking { live.userStore.remindersFor(1).first() }.map { it.id }

    @Test
    fun `in the guide OK on a later programme sets a reminder and OK again removes it`() {
        live.open(count = 2, filter = LiveTvFilter.Favorites, view = LiveTvView.GUIDE, programmes = listOf(airing, later))
        assertTrue(screen.shows("Watch") && !screen.shows("Remind me"))
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue(screen.shows("Remind me") && !screen.shows("Watch"))
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(screen.shows("Remove reminder"))
        assertEquals(listOf(LiveReminderId("k1", later.startMs)), saved())
        assertTrue(live.toast.message, Regex("Reminder set for .+\\. It shows while Nuvio is open\\.").matches(live.toast.message))
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(screen.shows("Remind me"))
        assertTrue(saved().isEmpty())
        assertFalse(live.toast.onScreen)
    }

    @Test
    fun `in the day schedule OK on a later programme sets a reminder`() {
        live.open(count = 2, filter = LiveTvFilter.Favorites, programmes = listOf(airing, later))
        val player = live.player
        every { player.tune(any()) } answers { live.tune.value = LiveTuneState.Playing(firstArg()) }
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(LiveReminderId("k1", later.startMs)), saved())
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(saved().isEmpty())
    }

    @Test
    fun `Watch while Live TV shows opens the channel in full screen, over an open schedule`() {
        val player = live.player
        every { player.tune(any()) } answers { live.tune.value = LiveTuneState.Playing(firstArg()) }
        live.open(count = 2, filter = LiveTvFilter.Favorites, programmes = listOf(airing, later))
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        live.link.ask(LiveReminderLink.Ask(1, "k2"))
        screen.settle()
        assertEquals("k2", live.tune.value.channel?.key)
        assertTrue(screen.shows("HOLD OK") && !screen.shows("Favorites"))
        assertNull(live.link.asked.value)
    }

    // The way to Live TV.

    class Film : ViewModel() {
        var cleared = false
        override fun onCleared() {
            cleared = true
        }
    }

    private lateinit var nav: NavHostController
    private lateinit var film: Film

    private fun showApp() = screen.show {
        nav = rememberNavController()
        NavHost(nav, startDestination = Screen.Home.route) {
            listOf(Screen.Home.route, Screen.Library.route, Screen.LiveTv.route, Screen.LiveTvSources.route).forEach { composable(it) {} }
            composable(Screen.Player.route) { film = viewModel { Film() } }
        }
    }

    private fun routes() = nav.currentBackStack.value.mapNotNull { it.destination.route }

    @Test
    fun `Watch from a film ends the film, and Back from Live TV is Home`() {
        showApp()
        nav.navigate(Screen.Player.createRoute(streamUrl = "https://x.example/film", title = "Film"))
        screen.settle()
        assertFalse(film.cleared)
        openLiveTvForReminder(nav)
        screen.settle()
        assertTrue(film.cleared)
        assertEquals(listOf(Screen.Home.route, Screen.LiveTv.route), routes())
    }

    @Test
    fun `Watch from another tab keeps that tab, and lands on Live TV even where Sources was left open`() {
        showApp()
        nav.navigate(Screen.LiveTv.route)
        nav.navigate(Screen.LiveTvSources.createRoute(false, false))
        screen.settle()
        openLiveTvForReminder(nav) // from Sources itself
        assertEquals(listOf(Screen.Home.route, Screen.LiveTv.route), routes())
        nav.navigate(Screen.LiveTvSources.createRoute(false, false))
        navigateToTopBarRoute(nav, Screen.Library.route)
        screen.settle()
        openLiveTvForReminder(nav)
        screen.settle()
        assertEquals(listOf(Screen.Home.route, Screen.LiveTv.route), routes())
        openLiveTvForReminder(nav) // already there
        assertEquals(listOf(Screen.Home.route, Screen.LiveTv.route), routes())
    }

    private companion object {
        const val KID = 2
    }
}
