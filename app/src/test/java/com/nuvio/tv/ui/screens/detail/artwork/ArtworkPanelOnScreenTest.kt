package com.nuvio.tv.ui.screens.detail.artwork

import android.app.Application
import android.graphics.Color as AndroidColor
import android.view.KeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import coil3.SingletonImageLoader
import com.nuvio.tv.core.artwork.ArtworkAnswer
import com.nuvio.tv.core.artwork.ArtworkImage
import com.nuvio.tv.core.artwork.ArtworkPickIndex
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.artwork.ArtworkSourceList
import com.nuvio.tv.core.artwork.ArtworkSources
import com.nuvio.tv.core.posters.RatingPosterState
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.ArtworkPickStore
import com.nuvio.tv.data.local.ArtworkSaveResult
import com.nuvio.tv.domain.artwork.ArtworkLanguage
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSource
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.PickedArtwork
import com.nuvio.tv.domain.artwork.PickedTitle
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.artwork.pictureLoader
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 211 P7: the artwork panel with real focus and keys. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class ArtworkPanelOnScreenTest {

    @get:Rule
    val screen = ScreenHarness()

    private val images = (10..40).map {
        ArtworkImage(ArtworkPick.tmdb("/picture$it.jpg", null)!!, ArtworkLanguage.NoText, 3840, 2160, likes = 100.0 - it)
    }
    private val sources = mockk<ArtworkSources>()
    private val saved = mutableListOf<Pair<ArtworkType, ArtworkPick?>>()
    private var picks by mutableStateOf(ArtworkPicks(1, ArtworkPickState.NoPicks, allowed = true))
    private lateinit var viewModel: ArtworkPanelViewModel

    @Before
    fun setUp() {
        SingletonImageLoader.setUnsafe(
            pictureLoader(InstrumentationRegistry.getInstrumentation().targetContext) { AndroidColor.BLUE }
        )
        coEvery { sources.sourcesFor(any()) } returns ArtworkSourceList(listOf(ArtworkSource.TMDB, ArtworkSource.METAHUB), needsTmdbKey = false)
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } returns ArtworkAnswer(mapOf(ArtworkType.BACKDROP to images))
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns ArtworkAnswer(emptyMap())
    }

    @After
    fun tearDown() = SingletonImageLoader.reset()

    private fun pickOf(image: ArtworkImage) = picks.copy(
        state = ArtworkPickState.On(ArtworkPickIndex(listOf(PickedTitle(setOf("tt1"), mapOf(ArtworkType.BACKDROP to PickedArtwork(image.pick, 1))))))
    )

    private fun open() {
        val store = mockk<ArtworkPickStore> {
            coEvery { set(any(), any(), any(), any()) } answers {
                saved += thirdArg<ArtworkType>() to arg<ArtworkPick?>(3)
                images.find { it.pick == arg<ArtworkPick?>(3) }?.let { picks = pickOf(it) }
                ArtworkSaveResult.SAVED
            }
        }
        val profiles = mockk<ProfileManager> {
            every { profiles } returns MutableStateFlow(emptyList())
            every { activeProfileId } returns MutableStateFlow(1)
        }
        viewModel = ArtworkPanelViewModel(sources, store, mockk<TmdbService>(relaxed = true), profiles)
        val content = artworkPanelContent(META, "movie", "tt1", META.background, "en", RatingPosterState.Off, 112.dp, 168.dp)
        screen.show {
            val state by viewModel.state.collectAsState()
            val preview by viewModel.preview.collectAsState()
            val page = remember { FocusRequester() }
            LaunchedEffect(Unit) { page.requestFocus() }
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.size(50.dp).focusRequester(page).focusable())
                state?.let { ArtworkPanel(viewModel, it, preview, content, picks, null, "Kamal", { Color.White }, {}, viewModel::close) }
            }
        }
        viewModel.open(content.title, picks)
        screen.settle()
    }

    private val focusedPick get() = viewModel.state.value!!.focused?.image?.pick

    @Test
    fun `focus opens on Automatic, OK saves the next picture, and Back closes`() {
        open()
        assertEquals(ArtworkTile(ArtworkType.BACKDROP, null), viewModel.state.value!!.focused)
        assertNotNull(screen.boundsOf("Back closes"))
        assertNotNull(screen.boundsOf("31 images"))
        assertNotNull(screen.boundsOf("Automatic · AIOMetadata"))
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(images[0].pick, focusedPick)
        assertNotNull(screen.boundsOf("OK saves"))
        assertNotNull(screen.boundsOf("1 of 31"))
        assertEquals(images[0], viewModel.preview.value?.image)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(ArtworkType.BACKDROP to images[0].pick), saved)
        assertNotNull(screen.boundsOf("Backdrop saved for Kamal"))
        screen.press(KeyEvent.KEYCODE_BACK)
        assertNull(viewModel.state.value)
    }

    @Test
    fun `focus opens on the saved pick, which is second`() {
        picks = pickOf(images[20])
        open()
        assertEquals(images[20].pick, focusedPick)
        screen.press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(ArtworkTile(ArtworkType.BACKDROP, null), viewModel.state.value!!.focused)
        assertNotNull(screen.boundsOf("OK clears your pick"))
    }

    @Test
    fun `the line in focus comes up under the filters, and Up leads back through the filters to the open tab`() {
        open()
        val top = screen.boundsOf("Automatic · AIOMetadata")!!.top
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 3)
        assertEquals(images[14].pick, focusedPick)
        // Five to a line, Automatic among them. The three lines before it are gone from above the fourth.
        assertNull(screen.boundsOf("Automatic · AIOMetadata"))
        screen.press(KeyEvent.KEYCODE_DPAD_UP, times = 3)
        assertEquals(top, screen.boundsOf("Automatic · AIOMetadata")!!.top, 1f)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 4)
        screen.press(KeyEvent.KEYCODE_DPAD_UP)
        assertNull(viewModel.state.value!!.focused)
        assertNull(viewModel.preview.value)
        // Source, Language, Sort, then the tab that is open, not the one above the pill.
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 2)
        screen.press(KeyEvent.KEYCODE_DPAD_UP)
        assertEquals(ArtworkType.BACKDROP, viewModel.state.value!!.type)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(ArtworkType.POSTER, viewModel.state.value!!.type)
        assertNotNull(screen.boundsOf("On Home"))
        assertNotNull(screen.boundsOf("No other posters for this title"))
        assertNotNull(screen.boundsOf("Nothing more from TMDB and MetaHub."))
        // Nothing to filter here: only the maker's button is between the tabs and the pictures.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 2)
        assertEquals(ArtworkTile(ArtworkType.POSTER, null), viewModel.state.value!!.focused)
        // And the focus never leaves the panel.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_UP, times = 4)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(ArtworkType.LANDSCAPE, viewModel.state.value!!.type)
    }

    @Test
    fun `asking a source again from its row keeps the list open`() {
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns ArtworkAnswer(emptyMap(), ArtworkType.entries.toSet())
        open()
        assertNotNull(screen.boundsOf("MetaHub did not answer. Retry in Source."))
        screen.press(KeyEvent.KEYCODE_DPAD_UP)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        // The hint goes while a list is open.
        assertNull(screen.boundsOf("Back closes"))
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns ArtworkAnswer(emptyMap())
        // All sources, TMDB, MetaHub.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 2)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(setOf(ArtworkSource.METAHUB), viewModel.state.value!!.retried)
        assertNull(screen.boundsOf("Back closes"))
        // The focus stayed on a row: up to TMDB, whose choice closes the list.
        screen.press(KeyEvent.KEYCODE_DPAD_UP)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(ArtworkSource.TMDB, viewModel.state.value!!.shelf.filters.source)
        assertNotNull(screen.boundsOf("Back closes"))
    }

    @Test
    fun `with no answer at all Retry takes the focus and asks again`() {
        val none = ArtworkAnswer(emptyMap(), ArtworkType.entries.toSet())
        coEvery { sources.ask(any(), any()) } returns none
        open()
        assertNotNull(screen.boundsOf("Can't load images"))
        assertNull(viewModel.state.value!!.focused)
        // Up is the open tab, not the one above the button, and Down the way back.
        screen.press(KeyEvent.KEYCODE_DPAD_UP)
        assertEquals(ArtworkType.BACKDROP, viewModel.state.value!!.type)
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } returns ArtworkAnswer(mapOf(ArtworkType.BACKDROP to images))
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNotNull(screen.boundsOf("MetaHub did not answer. Retry in Source."))
        assertEquals(ArtworkTile(ArtworkType.BACKDROP, null), viewModel.state.value!!.focused)
    }

    @Test
    fun `the focus stays in the panel when the filters go under it`() {
        val late = CompletableDeferred<ArtworkAnswer>()
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } coAnswers { late.await() }
        open()
        screen.press(KeyEvent.KEYCODE_DPAD_UP)
        assertNull(viewModel.state.value!!.focused)
        late.complete(ArtworkAnswer(emptyMap()))
        screen.settle()
        assertNotNull(screen.boundsOf("No other backdrops for this title"))
        assertEquals(ArtworkTile(ArtworkType.BACKDROP, null), viewModel.state.value!!.focused)
    }

    private companion object {
        val META = Meta(
            id = "tt1", type = ContentType.MOVIE, name = "Sintel", poster = "https://addon/poster.jpg", posterShape = PosterShape.POSTER,
            background = "https://addon/backdrop.jpg", logo = null, description = null, releaseInfo = null, imdbRating = null,
            genres = emptyList(), runtime = null, director = emptyList(), cast = emptyList(), videos = emptyList(),
            links = emptyList(), country = null, awards = null, language = null, sourceAddonName = "AIOMetadata"
        )
    }
}
