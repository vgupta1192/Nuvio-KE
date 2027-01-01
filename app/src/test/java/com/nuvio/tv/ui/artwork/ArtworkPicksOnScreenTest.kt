package com.nuvio.tv.ui.artwork

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import com.nuvio.tv.core.artwork.ArtworkPickFailureMemory
import com.nuvio.tv.core.artwork.ArtworkPickFallbackInterceptor
import com.nuvio.tv.core.artwork.ArtworkPickIndex
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.posters.RatingPosterState
import com.nuvio.tv.core.posters.RatingPosters
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.PickedArtwork
import com.nuvio.tv.domain.artwork.PickedTitle
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.marquee.MarqueeBackdropImage
import com.nuvio.tv.ui.components.trailerpreview.LocalTrailerPreview
import com.nuvio.tv.ui.components.trailerpreview.LocalTrailerPreviewEnabled
import com.nuvio.tv.ui.components.trailerpreview.TrailerPreviewHandle
import com.nuvio.tv.ui.components.trailerpreview.TrailerPreviewMachine
import com.nuvio.tv.ui.components.trailerpreview.TrailerPreviewOverlay
import com.nuvio.tv.ui.components.trailerpreview.TrailerPreviewSource
import com.nuvio.tv.ui.components.trailerpreview.TrailerPreviewStage
import com.nuvio.tv.ui.screens.home.MarqueeRowItem
import com.nuvio.tv.ui.screens.home.ModernCatalogCardMetrics
import com.nuvio.tv.ui.screens.home.buildCatalogItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Spec 211 P2, on screen and frame by frame: one profile's picked pictures are never drawn under another's id. Profile
 * 1's pick is red, the title's own picture blue; profile 2's picks are answered only when a test says so.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class ArtworkPicksOnScreenTest {

    @get:Rule
    val screen = ScreenHarness()

    private val answers = (1..3).associateWith { MutableSharedFlow<ArtworkPicks>(replay = 1) }
    private var stored by mutableStateOf<Int?>(1)
    private var picked by mutableStateOf<Int?>(null)
    private var mainUi by mutableStateOf(true)
    private val seen = mutableListOf<ArtworkPicks>()
    private var pickLoads = true

    @Before
    fun setUp() {
        RatingPosters.publish(RatingPosterState.Off)
        SingletonImageLoader.setUnsafe(
            pictureLoader(
                InstrumentationRegistry.getInstrumentation().targetContext,
                ArtworkPickFallbackInterceptor(ArtworkPickFailureMemory())
            ) { url -> if (url !in PICKED) OWN else if (pickLoads) PICK else throw java.io.IOException() }
        )
    }

    @After
    fun tearDown() {
        RatingPosters.publish(RatingPosterState.Loading)
        SingletonImageLoader.reset()
    }

    private fun answer(id: Int, state: ArtworkPickState) {
        answers.getValue(id).tryEmit(ArtworkPicks(id, state, allowed = true))
    }

    private fun picksOf(vararg types: ArtworkType) = ArtworkPickState.On(
        ArtworkPickIndex(listOf(PickedTitle(setOf(ID), types.associateWith { PickedArtwork(ArtworkPick.tmdb("/$FILE", "en")!!, 1) })))
    )

    private fun show(content: @Composable () -> Unit) = screen.show {
        if (mainUi) {
            ProvideArtworkPicks(stored, picked, { answers.getValue(it) }) {
                seen += LocalArtworkPicks.current
                content()
            }
        }
    }

    // --- The hand-down ---

    @Test
    fun `another id under open screens starts unread in its first frame, with the old picks in none`() {
        answer(1, picksOf(ArtworkType.POSTER))
        show {}
        assertTrue(seen.last().state is ArtworkPickState.On)
        seen.clear()
        stored = 2
        screen.settle()
        assertEquals(listOf(ArtworkPicks(2, ArtworkPickState.NotRead, allowed = false)), seen.distinct())
        answer(2, ArtworkPickState.NoPicks)
        screen.settle()
        assertEquals(ArtworkPicks(2, ArtworkPickState.NoPicks, allowed = true), seen.last())
    }

    @Test
    fun `the same id entered again shows its picks`() {
        answer(1, picksOf(ArtworkType.POSTER))
        show {}
        mainUi = false
        screen.settle()
        seen.clear()
        picked = 1
        mainUi = true
        screen.settle()
        assertTrue(seen.last().state is ArtworkPickState.On)
    }

    @Test
    fun `an opened id that is not the stored one shows nothing and may save nothing, until it is stored`() {
        (1..3).forEach { answer(it, picksOf(ArtworkType.POSTER)) }
        picked = 3
        show {}
        assertEquals(listOf(ArtworkPicks.NotRead), seen.distinct())
        assertNull(seen.last().profileId)
        assertFalse(seen.last().allowed)
        // Stored, and dropped again before a frame saw it.
        stored = 3
        stored = 1
        screen.settle()
        assertEquals(listOf(ArtworkPicks.NotRead), seen.distinct())
        stored = 3
        picked = null
        screen.settle()
        assertEquals(3, seen.last().profileId)
        stored = null
        screen.settle()
        assertEquals(ArtworkPicks.NotRead, seen.last())
    }

    @Test
    fun `a wait ends after half a second, and a late answer still wins`() {
        answer(1, ArtworkPickState.Waiting)
        stored = null
        show {}
        stored = 1
        screen.frames(10)
        assertEquals(ArtworkPickState.Waiting, seen.last().state)
        screen.frames(30)
        assertEquals(ArtworkPickState.NotRead, seen.last().state)
        answer(1, picksOf(ArtworkType.POSTER))
        screen.settle()
        assertTrue(seen.last().state is ArtworkPickState.On)
    }

    // --- The big background ---

    @Test
    fun `the fade never draws the old profile's backdrop`() {
        answer(1, picksOf(ArtworkType.BACKDROP))
        val art = BackdropArt("https://img/own.jpg", setOf(ID))
        show {
            val picks = LocalArtworkPicks.current
            MarqueeBackdropImage(art.url, Alignment.Center, Modifier.fillMaxSize(), pickedUrl = picks.pickedBackdrop(art))
        }
        assertEquals(PICK, screen.pixel(480, 270))
        stored = 2
        repeat(40) {
            screen.frames()
            assertEquals("frame $it", 0, android.graphics.Color.red(screen.pixel(480, 270)))
        }
        assertEquals(OWN, screen.pixel(480, 270))
        // Under one id a new pick still fades in.
        answer(2, picksOf(ArtworkType.BACKDROP))
        screen.settle()
        assertEquals(PICK, screen.pixel(480, 270))
    }

    @Test
    fun `a picked backdrop that does not load draws the original`() {
        pickLoads = false
        answer(1, picksOf(ArtworkType.BACKDROP))
        show { MarqueeBackdropImage("https://img/own.jpg", Alignment.Center, Modifier.fillMaxSize(), pickedUrl = PICKED.first()) }
        assertEquals(OWN, screen.pixel(480, 270))
    }

    // --- Cards ---

    private val item = buildCatalogItem(
        MetaPreview(
            id = ID, type = ContentType.MOVIE, name = TITLE, poster = "https://img/poster.jpg", posterShape = PosterShape.POSTER,
            background = "https://img/own.jpg", logo = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList()
        ),
        CatalogRow(
            addonId = "a", addonName = "A", addonBaseUrl = "https://a.example", catalogId = "top", catalogName = "Top",
            type = ContentType.MOVIE, items = emptyList()
        ),
        useLandscapePosters = false, occurrence = 0
    )

    @Composable
    private fun Card(landscape: Boolean, grid: Boolean) {
        val requester = remember { FocusRequester() }
        Box(Modifier.offset(300.dp, 150.dp)) {
            MarqueeRowItem(
                item = item, requester = requester, isTargetItem = true, blockFocus = false, landscapeRow = landscape,
                continueWatchingPoster = false, blurUnwatchedEpisodes = false, useEpisodeThumbnails = false,
                accent = { Color.Green }, isCatalogItemWatched = { false }, onFocused = {}, onSettled = {}, onClick = {}, onLongPress = {},
                cardSize = if (grid) ModernCatalogCardMetrics(120.dp, 180.dp) else null
            )
        }
    }

    @Test
    fun `a titled pick takes the card's own title away, one that does not load leaves it`() {
        answer(1, ArtworkPickState.NoPicks)
        show { Card(landscape = true, grid = false) }
        assertNotNull(screen.boundsOf(TITLE))
        answer(1, picksOf(ArtworkType.LANDSCAPE))
        screen.settle()
        assertNull(screen.boundsOf(TITLE))
        assertEquals(PICK, screen.pixel(414, 200))
    }

    @Test
    fun `a titled pick that does not load keeps the card's title over its own picture`() {
        pickLoads = false
        answer(1, picksOf(ArtworkType.LANDSCAPE))
        show { Card(landscape = true, grid = false) }
        assertNotNull(screen.boundsOf(TITLE))
        assertEquals(OWN, screen.pixel(414, 200))
    }

    // --- The trailer preview ---

    private val lookup = CompletableDeferred<Unit>()
    private lateinit var machine: TrailerPreviewMachine
    private lateinit var handle: TrailerPreviewHandle

    private fun showPreviewing(grid: Boolean, lookupWaits: Boolean = false) {
        if (!lookupWaits) lookup.complete(Unit)
        machine = TrailerPreviewMachine(
            CoroutineScope(Handler(Looper.getMainLooper()).asCoroutineDispatcher()), SystemClock::uptimeMillis, { DWELL_MS }
        ) {
            lookup.await()
            TrailerPreviewSource("https://v/spring", null)
        }
        show {
            val state = machine.state.collectAsState()
            val loadingKey = machine.loadingKey.collectAsState()
            handle = remember { TrailerPreviewHandle(machine, mutableStateOf(true), { "home" }, state, loadingKey) }
            CompositionLocalProvider(LocalTrailerPreview provides handle, LocalTrailerPreviewEnabled provides true) {
                Box(Modifier.fillMaxSize()) {
                    Card(landscape = false, grid = grid)
                    TrailerPreviewOverlay(handle, "home")
                }
            }
        }
    }

    private fun until(what: String, frames: Int = 600, done: () -> Boolean) {
        repeat(frames) {
            if (done()) return
            screen.frames()
        }
        throw AssertionError("never: $what")
    }

    private fun posterUrl() = (machine.state.value?.candidate?.poster as? ImageRequest)?.data

    /** From the first frame of profile 2 on: no red anywhere on the card, the old preview gone, a new one opening. */
    private fun changeProfileAndWatch(phase: String) {
        stored = 2
        repeat(60) {
            screen.frames()
            assertEquals("$phase, frame $it", 0, android.graphics.Color.red(screen.pixel(CARD_X, CARD_Y)))
            if (it == 0) assertNull("$phase: the overlay draws nothing of the old one", handle.morphProbe.value)
            if (it == 2) assertFalse("$phase: ended in the machine", machine.state.value?.candidate?.profileId == 1)
        }
        until("$phase: a new preview") { machine.state.value != null }
        assertEquals(2, machine.state.value?.candidate?.profileId)
        assertEquals("https://img/poster.jpg", posterUrl())
        until("$phase: past the wait") { machine.state.value?.paused == false }
        machine.onFirstFrame()
        screen.frames(3)
        assertEquals(TrailerPreviewStage.CARD, machine.state.value?.stage)
        assertEquals(0, android.graphics.Color.red(screen.pixel(CARD_X, CARD_Y)))
    }

    @Test
    fun `a profile change ends a preview that waits`() {
        answer(1, picksOf(ArtworkType.POSTER))
        showPreviewing(grid = true, lookupWaits = true)
        // ScreenHarness ran two seconds: past the settle, so in the lookup.
        assertNull(machine.state.value)
        assertEquals(PICK, screen.pixel(CARD_X, CARD_Y))
        lookup.complete(Unit)
        changeProfileAndWatch("lookup")
    }

    @Test
    fun `a profile change ends a preview still in its delay`() {
        stored = null
        answer(1, picksOf(ArtworkType.POSTER))
        showPreviewing(grid = true)
        stored = 1
        screen.frames(20)
        assertNull(machine.state.value)
        changeProfileAndWatch("delay")
    }

    @Test
    fun `a profile change ends a preview loading hidden`() {
        answer(1, picksOf(ArtworkType.POSTER))
        showPreviewing(grid = true)
        until("loading") { machine.state.value?.stage == TrailerPreviewStage.LOADING }
        assertEquals(PICKED.last(), posterUrl())
        changeProfileAndWatch("hidden loading")
    }

    @Test
    fun `a profile change mid-Morph draws the old poster in no frame`() {
        answer(1, picksOf(ArtworkType.POSTER))
        openCard()
        // The poster covers the video for the first half of the Morph.
        screen.frames(6)
        assertTrue(android.graphics.Color.red(screen.pixel(CARD_X, CARD_Y)) > 0)
        assertNotNull(handle.morphProbe.value)
        changeProfileAndWatch("mid-Morph")
    }

    @Test
    fun `a profile change ends an open panel`() {
        answer(1, picksOf(ArtworkType.POSTER))
        openCard()
        until("panel") { machine.state.value?.stage == TrailerPreviewStage.PANEL }
        changeProfileAndWatch("panel")
    }

    private fun openCard() {
        showPreviewing(grid = true)
        until("past the wait") { machine.state.value?.paused == false }
        machine.onFirstFrame()
        screen.frames()
        assertEquals(TrailerPreviewStage.CARD, machine.state.value?.stage)
    }

    @Test
    fun `a focused grid card without a pick previews after no id becomes an id`() = previewsAfterNoId(grid = true)

    @Test
    fun `a focused row card without a pick previews after no id becomes an id`() = previewsAfterNoId(grid = false)

    private fun previewsAfterNoId(grid: Boolean) {
        stored = null
        showPreviewing(grid)
        answer(1, ArtworkPickState.NoPicks)
        stored = 1
        until("past the wait") { machine.state.value?.let { it.candidate.profileId == 1 && !it.paused } == true }
        machine.onFirstFrame()
        screen.frames(3)
        assertEquals(TrailerPreviewStage.CARD, machine.state.value?.stage)
        assertNotNull(handle.morphProbe.value)
        assertEquals(item.metaPreview?.id, machine.state.value?.candidate?.itemId)
    }

    private companion object {
        const val ID = "tt1727587"
        const val TITLE = "Sintel"
        const val FILE = "pickpick.jpg"
        val PICKED = listOf("https://image.tmdb.org/t/p/w1280/$FILE", "https://image.tmdb.org/t/p/w500/$FILE")
        val PICK = Color.Red.toArgb()
        val OWN = Color.Blue.toArgb()
        const val DWELL_MS = 3_000L
        // Inside the 120x180 grid card at (300, 150).
        const val CARD_X = 360
        const val CARD_Y = 220
    }
}
