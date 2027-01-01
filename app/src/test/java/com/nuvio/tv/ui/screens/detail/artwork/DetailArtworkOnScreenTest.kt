package com.nuvio.tv.ui.screens.detail.artwork

import android.app.Application
import android.graphics.Color as AndroidColor
import android.view.KeyEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
import coil3.SingletonImageLoader
import com.nuvio.tv.core.artwork.ArtworkAnswer
import com.nuvio.tv.core.artwork.ArtworkImage
import com.nuvio.tv.core.artwork.ArtworkPanelRequest
import com.nuvio.tv.core.artwork.ArtworkPickFailureMemory
import com.nuvio.tv.core.artwork.ArtworkPickFallbackInterceptor
import com.nuvio.tv.core.artwork.ArtworkPickIndex
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.artwork.ArtworkSourceList
import com.nuvio.tv.core.artwork.ArtworkSources
import com.nuvio.tv.core.artwork.artworkPickFailures
import com.nuvio.tv.core.posters.RatingPosterState
import com.nuvio.tv.core.posters.RatingPosters
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.ArtworkPickStore
import com.nuvio.tv.domain.artwork.ArtworkLanguage
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkSource
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.PickedArtwork
import com.nuvio.tv.domain.artwork.PickedTitle
import com.nuvio.tv.domain.artwork.address
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.artwork.LocalArtworkPicks
import com.nuvio.tv.ui.artwork.pictureLoader
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsController
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsState
import com.nuvio.tv.ui.screens.detail.DetailHideViewModel
import com.nuvio.tv.ui.screens.detail.MetaDetailsEvent
import com.nuvio.tv.ui.screens.detail.MetaDetailsScreen
import com.nuvio.tv.ui.screens.detail.MetaDetailsUiState
import com.nuvio.tv.ui.screens.detail.MetaDetailsViewModel
import com.nuvio.tv.ui.screens.detail.ScoutRateViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.IOException

/** Spec 211 S4: the artwork button and what the page draws while the panel is open, read from its pixels. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class DetailArtworkOnScreenTest {

    @get:Rule
    val screen = ScreenHarness()

    private val image = ArtworkImage(ArtworkPick.tmdb("/greenpicture.jpg", null)!!, ArtworkLanguage.NoText, 3840, 2160)
    private val sources = mockk<ArtworkSources> {
        coEvery { sourcesFor(any()) } returns ArtworkSourceList(listOf(ArtworkSource.TMDB), needsTmdbKey = false)
        coEvery { ask(any(), any()) } returns ArtworkAnswer(mapOf(ArtworkType.BACKDROP to listOf(image)))
    }
    private val profiles = mockk<ProfileManager> {
        every { profiles } returns MutableStateFlow(emptyList())
        every { activeProfileId } returns MutableStateFlow(1)
    }
    private val panel by lazy {
        ArtworkPanelViewModel(sources, mockk<ArtworkPickStore>(), mockk<TmdbService>(relaxed = true), profiles)
    }
    private val maker by lazy { PosterMakerViewModel(sources, mockk(), photoStore = mockk { every { posterPhotos } returns MutableStateFlow(emptyList()) }, photoUploadStarter = mockk(), profileManager = profiles) }
    private val uiState = MutableStateFlow(MetaDetailsUiState(isLoading = false, meta = META))
    private val menu = MutableStateFlow(PosterOptionsState())
    private val menuCards = mutableListOf<String>()
    private val page = mockk<MetaDetailsViewModel>(relaxed = true) {
        every { uiState } returns this@DetailArtworkOnScreenTest.uiState
        every { heroSourceSignal } returns MutableStateFlow(null)
        every { effectiveAutoplayEnabled } returns flowOf(false)
        every { itemId } returns "tt1"
        every { itemType } returns "movie"
        every { lastFocusedEpisodeIdBySeason } returns mutableStateMapOf()
        every { posterOptions } returns mockk<PosterOptionsController>(relaxed = true) {
            every { state } returns menu
            every { show(any(), any()) } answers {
                menuCards += firstArg<MetaPreview>().id
                menu.value = PosterOptionsState(target = firstArg())
            }
            every { dismiss() } answers { menu.value = PosterOptionsState() }
        }
    }
    private var picks by mutableStateOf(ArtworkPicks(1, ArtworkPickState.NoPicks, allowed = true))

    @Before
    fun setUp() {
        RatingPosters.publish(RatingPosterState.Off)
        SingletonImageLoader.setUnsafe(
            pictureLoader(
                InstrumentationRegistry.getInstrumentation().targetContext,
                ArtworkPickFallbackInterceptor(ArtworkPickFailureMemory())
            ) { if ("greenpicture" in it) AndroidColor.GREEN else AndroidColor.BLUE }
        )
    }

    @After
    fun tearDown() {
        RatingPosters.publish(RatingPosterState.Loading)
        SingletonImageLoader.reset()
    }

    private fun show() = screen.show {
        CompositionLocalProvider(
            LocalViewModelStoreOwner provides remember { pageViewModels() },
            LocalArtworkPicks provides picks
        ) { MetaDetailsScreen(viewModel = page, onBackPress = {}) }
    }

    /** Library, Watched, then the artwork button: no trailer here. */
    private fun openPanel() {
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 3)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
    }

    private val backdrop get() = screen.pixel(900, 60)

    @Test
    fun `the page tries out the picture in focus, Back reverts it, and the button has the focus again`() {
        show()
        openPanel()
        assertNotNull(panel.state.value)
        verify { page.onEvent(MetaDetailsEvent.OnArtworkPanel(true)) }
        assertEquals(AndroidColor.BLUE, backdrop)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(AndroidColor.GREEN, backdrop)
        screen.press(KeyEvent.KEYCODE_BACK)
        assertNull(panel.state.value)
        verify { page.onEvent(MetaDetailsEvent.OnArtworkPanel(false)) }
        assertEquals(AndroidColor.BLUE, backdrop)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNotNull(panel.state.value)
    }

    @Test
    fun `a saved pick is the page's backdrop, and the Automatic tile shows the title's own again`() {
        picks = picks.copy(
            state = ArtworkPickState.On(ArtworkPickIndex(listOf(PickedTitle(setOf("tt1"), mapOf(ArtworkType.BACKDROP to PickedArtwork(image.pick, 1))))))
        )
        show()
        assertEquals(AndroidColor.GREEN, backdrop)
        openPanel()
        screen.press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(AndroidColor.BLUE, backdrop)
        screen.press(KeyEvent.KEYCODE_BACK)
        assertEquals(AndroidColor.GREEN, backdrop)
    }

    @Test
    fun `another profile or a limit closes the panel, and a profile that may not pick has no button`() {
        show()
        openPanel()
        picks = picks.copy(profileId = 2)
        screen.settle()
        assertNull(panel.state.value)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNotNull(panel.state.value)
        picks = picks.copy(allowed = false, state = ArtworkPickState.Off)
        screen.settle()
        assertNull(panel.state.value)
        assertNull(screen.boundsOf("Backdrop"))
    }

    @Test
    fun `the poster maker covers the page, and a limit closes it with the panel`() {
        show()
        openPanel()
        // The filters, the tabs, Poster, then the button after its filters.
        screen.press(KeyEvent.KEYCODE_DPAD_UP, times = 2)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNotNull(maker.state.value)
        assertEquals("Sintel", maker.state.value!!.target.name)
        // The page's own picture, dark behind it all.
        assertEquals(AndroidColor.blue(AndroidColor.BLUE) * 16 / 100f, AndroidColor.blue(screen.pixel(500, 20)).toFloat(), 3f)
        screen.press(KeyEvent.KEYCODE_BACK)
        assertNotNull(panel.state.value)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNotNull(maker.state.value)
        picks = picks.copy(allowed = false, state = ArtworkPickState.Off)
        screen.settle()
        assertNull(maker.state.value)
        assertNull(panel.state.value)
    }

    @Test
    fun `leaving the page closes the poster maker, and back on it the panel opens afresh`() {
        var away by mutableStateOf(false)
        screen.show {
            val backStack = rememberSaveableStateHolder()
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides remember { pageViewModels() },
                LocalArtworkPicks provides picks
            ) {
                if (!away) backStack.SaveableStateProvider("details") { MetaDetailsScreen(viewModel = page, onBackPress = {}) }
            }
        }
        openPanel()
        panel.showType(ArtworkType.POSTER)
        screen.settle()
        maker.open(
            PosterMakerTarget(ArtworkType.POSTER, "Sintel", 1, panelRequest(), PagePictures(emptyMap(), emptyMap(), true), null, null)
        )
        screen.settle()
        away = true
        screen.settle()
        assertNull(maker.state.value)
        assertNull(panel.state.value)
        away = false
        screen.settle()
        assertNull(maker.state.value)
        assertNull(panel.state.value)
    }

    private fun panelRequest() = artworkPanelContent(META, "movie", "tt1", null, "en", RatingPosterState.Off, 112.dp, 168.dp).title.request

    @Test
    fun `a pick whose large copy failed is shown as broken, and OK brings it back`() {
        val large = image.pick.address(ArtworkType.BACKDROP, ArtworkSize.PREVIEW)!!
        artworkPickFailures.record(large, IOException())
        try {
            picks = picks.copy(
                state = ArtworkPickState.On(ArtworkPickIndex(listOf(PickedTitle(setOf("tt1"), mapOf(ArtworkType.BACKDROP to PickedArtwork(image.pick, 1))))))
            )
            show()
            assertEquals(AndroidColor.BLUE, backdrop)
            openPanel()
            assertNotNull(screen.boundsOf("Your pick does not load. Showing Automatic."))
            screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertNull(screen.boundsOf("Your pick does not load. Showing Automatic."))
            assertEquals(AndroidColor.GREEN, backdrop)
        } finally {
            artworkPickFailures.forget(large)
        }
    }

    @Test
    fun `the loading picture and the logo are the picked ones`() {
        picks = picks.copy(
            state = ArtworkPickState.On(
                ArtworkPickIndex(listOf(PickedTitle(setOf("tt1"), listOf(ArtworkType.BACKDROP, ArtworkType.LOGO).associateWith { PickedArtwork(image.pick, 1) })))
            )
        )
        uiState.value = MetaDetailsUiState(isLoading = true)
        show()
        // Opened without a card's backdrop: not before the content filters are read (Spec 211 D3).
        assertNotEquals(AndroidColor.GREEN, backdrop)
        uiState.value = uiState.value.copy(filterMayHide = false)
        screen.settle()
        assertEquals(AndroidColor.GREEN, backdrop)
        uiState.value = MetaDetailsUiState(isLoading = false, meta = META)
        screen.settle()
        // Coil's fade starts at the picture's first draw, by the real clock; only reading a pixel draws here.
        screen.pixel(200, 140)
        Thread.sleep(300)
        screen.frames(2)
        // Full green is the logo: the backdrop is under its scrim there.
        assertEquals(AndroidColor.GREEN, screen.pixel(200, 140))
    }

    @Test
    fun `a page asked for from the hold-OK menu opens with the panel, and Back leaves the viewer on Details`() {
        ArtworkPanelRequest.askFor("tt1", "movie")
        uiState.value = MetaDetailsUiState(isLoading = true)
        show()
        assertNull(panel.state.value)
        uiState.value = MetaDetailsUiState(isLoading = false, meta = META)
        screen.settle()
        // The focus is in the panel, not on Play.
        assertNotNull(panel.state.value?.focused)
        verify(exactly = 0) { page.onEvent(MetaDetailsEvent.OnPlayButtonFocused) }
        screen.press(KeyEvent.KEYCODE_BACK)
        assertNull(panel.state.value)
        // Once: the page's next picture of itself does not bring it back, and the button has the focus.
        uiState.value = uiState.value.copy(meta = META.copy(releaseInfo = "2011"))
        screen.settle()
        assertNull(panel.state.value)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNotNull(panel.state.value)
    }

    @Test
    fun `asked for by a profile that may no longer pick, the page starts on Play as always`() {
        ArtworkPanelRequest.askFor("tt1", "movie")
        picks = picks.copy(allowed = false, state = ArtworkPickState.Off)
        show()
        verify { page.onEvent(MetaDetailsEvent.OnPlayButtonFocused) }
    }

    @Test
    fun `back from the page a related card's menu opened, the focus is on that card again`() {
        uiState.value = uiState.value.copy(moreLikeThis = listOf(related("tt2"), related("tt3")))
        val opened = mutableListOf<String>()
        var away by mutableStateOf(false)
        screen.show {
            val backStack = rememberSaveableStateHolder()
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides remember { pageViewModels() },
                LocalArtworkPicks provides picks
            ) {
                if (!away) {
                    backStack.SaveableStateProvider("details") {
                        MetaDetailsScreen(
                            viewModel = page,
                            onBackPress = {},
                            onNavigateToDetail = { id, _, _ ->
                                opened += id
                                away = true
                            }
                        )
                    }
                }
            }
        }
        // Play, the section tabs, then the row's second card.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 3)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        screen.press(KeyEvent.KEYCODE_MENU)
        assertEquals(listOf("tt3"), menuCards)
        // The menu's last row, Change artwork.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 6)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("tt3"), opened)
        assertEquals(true, ArtworkPanelRequest.consumeForTitle("tt3", "movie"))
        away = false
        screen.settle()
        screen.press(KeyEvent.KEYCODE_MENU)
        assertEquals(listOf("tt3", "tt3"), menuCards)
    }

    private fun related(id: String) = MetaPreview(
        id = id, type = ContentType.MOVIE, name = "Related $id", poster = null, posterShape = PosterShape.POSTER,
        background = "https://addon/$id.jpg", logo = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList()
    )

    /** The ViewModels the page asks Hilt for, already made, so hiltViewModel() finds them. */
    private fun pageViewModels(): ViewModelStoreOwner {
        val rate = mockk<ScoutRateViewModel>(relaxed = true) {
            every { message } returns MutableStateFlow(null)
            every { visible } returns MutableStateFlow(false)
            every { rating } returns MutableStateFlow(null)
        }
        val hide = mockk<DetailHideViewModel>(relaxed = true) {
            every { visible } returns MutableStateFlow(false)
            every { keys } returns MutableStateFlow(emptySet())
        }
        val store = ViewModelStore()
        val provider = ViewModelProvider(
            store,
            viewModelFactory {
                initializer { rate }
                initializer { hide }
                initializer { panel }
                initializer { maker }
            }
        )
        provider[ScoutRateViewModel::class.java]
        provider[DetailHideViewModel::class.java]
        provider[ArtworkPanelViewModel::class.java]
        provider[PosterMakerViewModel::class.java]
        return object : ViewModelStoreOwner {
            override val viewModelStore = store
        }
    }

    private companion object {
        val META = Meta(
            id = "tt1", type = ContentType.MOVIE, name = "Sintel", poster = "https://addon/poster.jpg", posterShape = PosterShape.POSTER,
            background = "https://addon/backdrop.jpg", logo = null, description = "DESCRIPTION", releaseInfo = "2010", imdbRating = null,
            genres = emptyList(), runtime = null, director = emptyList(), cast = emptyList(), videos = emptyList(),
            links = emptyList(), country = null, awards = null, language = null, sourceAddonName = "AIOMetadata"
        )
    }
}
