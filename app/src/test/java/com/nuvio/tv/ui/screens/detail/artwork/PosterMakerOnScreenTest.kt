package com.nuvio.tv.ui.screens.detail.artwork

import android.app.Application
import android.graphics.Color as AndroidColor
import android.view.KeyEvent.KEYCODE_BACK
import android.view.KeyEvent.KEYCODE_DPAD_CENTER
import android.view.KeyEvent.KEYCODE_DPAD_DOWN
import android.view.KeyEvent.KEYCODE_DPAD_LEFT
import android.view.KeyEvent.KEYCODE_DPAD_RIGHT
import android.view.KeyEvent.KEYCODE_DPAD_UP
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import coil3.SingletonImageLoader
import com.nuvio.tv.core.artwork.address
import com.nuvio.tv.core.artwork.ArtworkAnswer
import com.nuvio.tv.core.artwork.ArtworkFilters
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
import com.nuvio.tv.domain.artwork.MadeArtwork
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PickedArtwork
import com.nuvio.tv.domain.artwork.PickedTitle
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterShade
import com.nuvio.tv.domain.artwork.PosterTitle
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.io.IOException

/** Spec 212 C15, C16: the poster maker and the way in and out of it, with real focus and keys. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class PosterMakerOnScreenTest {

    @get:Rule
    val screen = ScreenHarness()

    private val backdrops = (10..14).map { image("/backdroppicture$it.jpg", null) } + image("/wordedpicture.jpg", "en")
    private val posters = (10..40).map { image("/posterpicture$it.jpg", if (it % 2 == 0) "en" else null) }
    private val logos = listOf(image("/englishlogo.png", "en"), image("/germanlogo.png", "de"))
    private val everything =
        ArtworkAnswer(mapOf(ArtworkType.BACKDROP to backdrops, ArtworkType.POSTER to posters, ArtworkType.LOGO to logos))
    private val noAnswer = ArtworkAnswer(emptyMap(), ArtworkType.entries.toSet())
    private val sources = mockk<ArtworkSources>()
    private val tmdb = mockk<TmdbService>(relaxed = true)
    private val broken = mutableSetOf<String>()
    private var pageFocused = false
    /** The page behind offers the focus a control, or nothing. */
    private var pageTakesFocus = true

    /** The store: what was written, and whether the picks show it. */
    private var picks by mutableStateOf(ArtworkPicks(1, ArtworkPickState.NoPicks, allowed = true))
    private var written: ArtworkPicks? = null
    private var showsWrites = true
    private var answer = ArtworkSaveResult.SAVED
    private var gate: CompletableDeferred<Unit>? = null
    private var order = 10L
    private val savedKeys = mutableListOf<Set<String>>()

    private lateinit var viewModel: ArtworkPanelViewModel
    private lateinit var maker: PosterMakerViewModel

    private fun image(path: String, language: String?) = ArtworkImage(
        ArtworkPick.tmdb(path, language)!!, language?.let(ArtworkLanguage::Tagged) ?: ArtworkLanguage.NoText, 3840, 2160
    )

    @Before
    fun setUp() {
        SingletonImageLoader.setUnsafe(
            pictureLoader(
                InstrumentationRegistry.getInstrumentation().targetContext,
                sizeOf = { if ("logo" in it) 400 to 120 else if ("poster" in it) 600 to 900 else 1600 to 900 }
            ) { address ->
                if (broken.any { it in address }) throw IOException("gone")
                if ("logo" in address) AndroidColor.RED else AndroidColor.GREEN
            }
        )
        coEvery { sources.sourcesFor(any()) } returns ArtworkSourceList(listOf(ArtworkSource.TMDB, ArtworkSource.METAHUB), needsTmdbKey = false)
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } returns everything
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns ArtworkAnswer(emptyMap())
    }

    @After
    fun tearDown() = SingletonImageLoader.reset()

    private fun picksOf(pick: ArtworkPick? = null, made: MadePoster? = null, inUse: Boolean = true, keys: Set<String> = setOf("tt1"), type: ArtworkType = ArtworkType.POSTER) =
        picks.copy(
            state = if (pick == null && made == null) ArtworkPickState.NoPicks else ArtworkPickState.On(
                ArtworkPickIndex(
                    listOf(
                        PickedTitle(
                            keys,
                            if (pick == null) emptyMap() else mapOf(type to PickedArtwork(pick, 1)),
                            if (made == null) emptyMap() else mapOf(type to MadeArtwork(made, inUse, ++order))
                        )
                    )
                )
            )
        )

    private suspend fun write(next: (ArtworkPick?, MadeArtwork?) -> ArtworkPicks, type: ArtworkType): ArtworkSaveResult {
        gate?.await()
        if (answer == ArtworkSaveResult.SAVED) {
            written = next(picks.pickFor(setOf("tt1"), type), picks.madeToEdit(setOf("tt1"), type))
            if (showsWrites) picks = written!!
        }
        return answer
    }

    private fun open(type: ArtworkType = ArtworkType.POSTER, direction: LayoutDirection = LayoutDirection.Ltr) {
        val store = mockk<ArtworkPickStore> {
            coEvery { saveMade(any(), any(), any(), any()) } coAnswers {
                savedKeys += secondArg<Set<String>>()
                write({ pick, _ -> picksOf(pick, arg<MadePoster>(3), type = thirdArg()) }, thirdArg())
            }
            coEvery { deleteMade(any(), any(), any()) } coAnswers { write({ pick, _ -> picksOf(pick, type = thirdArg()) }, thirdArg()) }
            coEvery { useMade(any(), any(), any()) } coAnswers { write({ pick, made -> picksOf(pick, made!!.poster, type = thirdArg()) }, thirdArg()) }
            coEvery { set(any(), any(), any(), any()) } coAnswers {
                write({ _, made -> picksOf(arg<ArtworkPick?>(3), made?.poster, inUse = false, type = thirdArg()) }, thirdArg())
            }
        }
        val profiles = mockk<ProfileManager> {
            every { profiles } returns MutableStateFlow(emptyList())
            every { activeProfileId } returns MutableStateFlow(1)
        }
        viewModel = ArtworkPanelViewModel(sources, store, tmdb, profiles)
        maker = PosterMakerViewModel(sources, store, photoStore = mockk { every { posterPhotos } returns MutableStateFlow(emptyList()) }, photoUploadStarter = mockk(), profileManager = profiles)
        val content = artworkPanelContent(META, "movie", "tt1", META.background, "en", RatingPosterState.Off, 112.dp, 168.dp)
        screen.show {
            val state by viewModel.state.collectAsState()
            val preview by viewModel.preview.collectAsState()
            val page = remember { FocusRequester() }
            LaunchedEffect(Unit) { page.requestFocus() }
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.size(50.dp).focusRequester(page).focusProperties { canFocus = pageTakesFocus }.onFocusChanged { pageFocused = it.isFocused }.focusable())
                    state?.let { ArtworkScreens(viewModel, maker, it, preview, content, picks, META.background) { Color.White } }
                }
            }
        }
        viewModel.open(content.title, picks)
        viewModel.showType(type)
        screen.settle()
    }

    /** From the picker's opening tile: the filters, then the button at their end. */
    private fun openMaker() {
        screen.press(KEYCODE_DPAD_UP)
        screen.press(KEYCODE_DPAD_RIGHT, times = 3)
        screen.press(KEYCODE_DPAD_CENTER)
        assertNotNull(maker.state.value)
    }

    private val now get() = maker.state.value!!
    private val draft get() = now.draft!!
    private val focusedTile get() = viewModel.state.value!!.focused?.key
    private fun ok() = screen.press(KEYCODE_DPAD_CENTER)
    private fun down(times: Int = 1) = screen.press(KEYCODE_DPAD_DOWN, times)
    private fun up(times: Int = 1) = screen.press(KEYCODE_DPAD_UP, times)
    private fun backdrop(image: ArtworkImage) = image.posterImage(ArtworkType.BACKDROP)!!
    private fun recipe(image: PosterImage = backdrop(backdrops[1])) = openingPoster(ArtworkType.POSTER, image, PosterTitle.Text)

    @Test
    fun `it opens over the picker, and Back returns to the button`() {
        open()
        assertNotNull(screen.boundsOf("Make your own"))
        openMaker()
        assertNull(screen.boundsOf("Make your own"))
        assertNotNull(screen.boundsOf("Sintel"))
        assertEquals(backdrop(backdrops[0]), draft.image)
        // The poster and, beside it, the card, and nothing of either next to them.
        assertEquals(AndroidColor.GREEN, screen.pixel(196, 100))
        assertEquals(AndroidColor.GREEN, screen.pixel(428, 330))
        assertFalse(AndroidColor.GREEN == screen.pixel(360, 400))
        screen.press(KEYCODE_BACK)
        assertNull(maker.state.value)
        ok()
        assertNotNull(maker.state.value)
        assertFalse(pageFocused)
    }

    @Test
    fun `Backdrop and Logo have no maker, and nor has a tab before the picks are read`() {
        picks = picks.copy(state = ArtworkPickState.NotRead)
        open()
        assertNull(screen.boundsOf("Make your own"))
        picks = picks.copy(state = ArtworkPickState.NoPicks)
        screen.settle()
        assertNotNull(screen.boundsOf("Make your own"))
        viewModel.showType(ArtworkType.LOGO)
        screen.settle()
        assertNull(screen.boundsOf("Make your own"))
    }

    @Test
    fun `a page opens on what is in use, OK takes another, and the focus is back on its row`() {
        open()
        openMaker()
        ok()
        assertEquals(PosterMakerPage.IMAGE, now.page)
        assertNotNull(screen.boundsOf("5 images"))
        screen.press(KEYCODE_DPAD_RIGHT)
        assertEquals(backdrop(backdrops[1]), now.shown!!.image)
        assertEquals(backdrop(backdrops[0]), draft.image)
        screen.press(KEYCODE_BACK)
        assertEquals(backdrop(backdrops[0]), now.shown!!.image)
        ok()
        screen.press(KEYCODE_DPAD_RIGHT)
        ok()
        assertEquals(PosterMakerPage.LIST, now.page)
        assertEquals(backdrop(backdrops[1]), draft.image)
        // Image, Zoom, Move the image, Logo.
        down(3)
        ok()
        assertEquals(PosterMakerPage.LOGO, now.page)
        // The logo in use is on the second line; the first stays whole above it.
        assertEquals(187f, screen.boundsOf("Sintel")!!.top, 2f)
        up()
        screen.press(KEYCODE_DPAD_RIGHT)
        ok()
        assertEquals(PosterTitle.None, draft.title)
        // Without a title its rows are skipped: Down is Save.
        down()
        ok()
        assertEquals(PosterTitle.None, picks.madeFor(setOf("tt1"), ArtworkType.POSTER)?.poster?.title)
        assertNull(maker.state.value)
    }

    @Test
    fun `the tabs show posters and colours, and a colour has no zoom`() {
        open()
        openMaker()
        ok()
        up(2)
        screen.press(KEYCODE_DPAD_RIGHT)
        assertEquals(PosterImageTab.POSTERS, now.tab)
        assertNotNull(screen.boundsOf("15 images"))
        screen.press(KEYCODE_DPAD_RIGHT)
        assertEquals(PosterImageTab.COLOURS, now.tab)
        down()
        ok()
        assertTrue(draft.image is PosterImage.Colour)
        // Zoom and Move the image are skipped.
        down()
        ok()
        assertEquals(PosterMakerPage.LOGO, now.page)
    }

    @Test
    fun `a stepper at its limit hands the focus to its other button, held or pressed`() {
        open()
        openMaker()
        down()
        screen.hold(KEYCODE_DPAD_CENTER, repeats = 60)
        assertEquals(200, draft.zoom)
        ok()
        assertEquals(190, draft.zoom)
        repeat(9) { ok() }
        assertEquals(100, draft.zoom)
        // On + again.
        ok()
        assertEquals(110, draft.zoom)
        assertFalse(pageFocused)
    }

    @Test
    fun `the arrows move the title and the image, OK keeps, Back undoes, and OK does not start again`() {
        open()
        openMaker()
        val before = draft
        down(5)
        ok()
        assertEquals(PosterMakerPage.MOVING_TITLE, now.page)
        assertNotNull(screen.boundsOf("Moving the title"))
        up(5)
        screen.press(KEYCODE_BACK)
        assertEquals(before, draft)
        ok()
        up(5)
        ok()
        assertEquals(PosterMakerPage.LIST, now.page)
        assertEquals(before.titleY - 100, draft.titleY)
        assertEquals(before.titleX, draft.titleX)
        up(3)
        ok()
        assertEquals(PosterMakerPage.MOVING_IMAGE, now.page)
        // Nothing is hidden above or below.
        up()
        screen.press(KEYCODE_DPAD_RIGHT)
        assertTrue(draft.imageX < before.imageX)
        assertEquals(before.imageY, draft.imageY)
        ok()
        assertEquals(PosterMakerPage.LIST, now.page)
    }

    @Test
    fun `right to left the panel is mirrored and the arrows are not`() {
        open(direction = LayoutDirection.Rtl)
        maker.open(PosterMakerTarget(ArtworkType.POSTER, "Sintel", 1, viewModelRequest(), PagePictures(emptyMap(), emptyMap(), true), null, null))
        screen.settle()
        assertTrue(screen.boundsOf("Zoom")!!.left < 480)
        maker.showPage(PosterMakerPage.MOVING_TITLE)
        screen.settle()
        val before = draft
        screen.press(KEYCODE_DPAD_RIGHT)
        assertEquals(before.titleX + 20, draft.titleX)
    }

    private fun viewModelRequest() =
        artworkPanelContent(META, "movie", "tt1", META.background, "en", RatingPosterState.Off, 112.dp, 168.dp).title.request

    @Test
    fun `Back asks only after a change, and Keep editing returns to the row`() {
        open()
        openMaker()
        down()
        ok()
        screen.press(KEYCODE_BACK)
        assertEquals(PosterMakerQuestion.DISCARD, now.question)
        assertTrue(screen.shows("Your changes to this poster have not been saved."))
        ok()
        assertNull(now.question)
        ok()
        assertEquals(120, draft.zoom)
        screen.press(KEYCODE_BACK)
        screen.press(KEYCODE_DPAD_RIGHT)
        ok()
        assertNull(maker.state.value)
        assertNull(written)
        assertNotNull(screen.boundsOf("Make your own"))
    }

    @Test
    fun `Save waits for the picks, then the focus is on Yours and the panel says so`() {
        showsWrites = false
        open()
        openMaker()
        // Up from the first row is Save.
        up()
        ok()
        // Past the second the maker gives up waiting.
        assertNull(maker.state.value)
        assertEquals(ArtworkTile.AUTOMATIC, focusedTile)
        picks = written!!
        screen.settle()
        assertNotNull(screen.boundsOf("Yours"))
        showsWrites = true
        openMaker()
        assertNotNull(screen.boundsOf("Delete"))
        up()
        ok()
        assertNull(maker.state.value)
        assertEquals(ArtworkTile.YOURS, focusedTile)
        assertNotNull(screen.boundsOf("Edit yours"))
        assertTrue(screen.shows("Made by you"))
        assertEquals(ArtworkNotice.SAVED, viewModel.state.value!!.notice)
        assertFalse(pageFocused)
        // OK on it changes nothing; Automatic takes it out of use and keeps the tile.
        ok()
        screen.press(KEYCODE_DPAD_LEFT)
        ok()
        assertNull(picks.madeFor(setOf("tt1"), ArtworkType.POSTER))
        screen.press(KEYCODE_DPAD_RIGHT)
        assertNotNull(screen.boundsOf("OK saves"))
        ok()
        assertNotNull(picks.madeFor(setOf("tt1"), ArtworkType.POSTER))
    }

    @Test
    fun `a save that fails stays, with the focus on Save, and Back during a save waits for it`() {
        answer = ArtworkSaveResult.FAILED
        open()
        openMaker()
        up()
        ok()
        assertNotNull(screen.boundsOf("Could not save your poster. Try again."))
        answer = ArtworkSaveResult.SAVED
        gate = CompletableDeferred()
        ok()
        screen.press(KEYCODE_BACK)
        assertTrue(now.saving)
        assertNull(now.question)
        gate!!.complete(Unit)
        screen.settle()
        assertEquals(ArtworkTile.YOURS, focusedTile)
    }

    @Test
    fun `after Delete the focus is on the current tile, also far down, or on Automatic when a filter hides it`() {
        val far = posters.sortedBy { (it.language as? ArtworkLanguage.Tagged)?.code != "en" }[28]
        for (hidden in listOf(false, true)) {
            picks = picksOf()
            if (hidden) { viewModel.close(); screen.settle(); viewModel.open(ArtworkPanelTitle("movie", "tt1", "tt1", null, viewModelRequest()), picks); viewModel.showType(ArtworkType.POSTER) } else open()
            // Picked after opening, so it is not brought to the front.
            picks = picksOf(far.pick, recipe())
            screen.settle()
            if (hidden) viewModel.setFilters(ArtworkFilters(language = ArtworkLanguage.Tagged("en")))
            screen.settle()
            openMaker()
            up()
            screen.press(KEYCODE_DPAD_RIGHT)
            ok()
            assertTrue(screen.shows("This cannot be undone."))
            screen.press(KEYCODE_DPAD_RIGHT)
            ok()
            assertNull(maker.state.value)
            assertNull(picks.madeToEdit(setOf("tt1"), ArtworkType.POSTER))
            assertEquals(if (hidden) ArtworkTile.AUTOMATIC else far.pick.imageKey, focusedTile)
            assertNotNull(screen.boundsOf("Make your own"))
            assertFalse(pageFocused)
        }
    }

    @Test
    fun `Yours does not load - it is marked, Home shows the pick under it, and OK tries again`() {
        broken += "backdroppicture11"
        picks = picksOf(posters[1].pick, recipe())
        open()
        assertEquals(ArtworkTile.YOURS, focusedTile)
        assertNotNull(screen.boundsOf("OK tries again"))
        assertNull(screen.boundsOf("Your pick does not load. Showing Automatic."))
        broken.clear()
        ok()
        assertFalse(ArtworkTile.YOURS in viewModel.state.value!!.broken)
        assertNull(screen.boundsOf("OK tries again"))
        assertNotNull(screen.boundsOf("Poster saved for this profile"))
    }

    @Test
    fun `an image that is gone asks for another, and Save waits`() {
        broken += "backdroppicture11"
        picks = picksOf(made = recipe())
        open()
        openMaker()
        assertNotNull(screen.boundsOf("The image you used does not load."))
        assertNotNull(screen.boundsOf("Pick another"))
        assertNull(screen.boundsOf("On Home"))
        // Up from the first row stays.
        up()
        ok()
        assertEquals(PosterMakerPage.IMAGE, now.page)
        screen.press(KEYCODE_DPAD_LEFT)
        ok()
        assertNull(screen.boundsOf("The image you used does not load."))
        up()
        ok()
        assertEquals(ArtworkTile.YOURS, focusedTile)
    }

    @Test
    fun `without any answer there are colours and text, and Retry goes to the first image`() {
        coEvery { sources.ask(any(), any()) } returns noAnswer
        open()
        // Nothing to filter: the button stands alone, over the pictures and over Retry.
        assertNotNull(screen.boundsOf("Can't load images"))
        up()
        ok()
        assertNotNull(maker.state.value)
        screen.press(KEYCODE_BACK)
        ok()
        assertNotNull(maker.state.value)
        // It opened on the only image there is, the addon's poster.
        ok()
        assertEquals(PosterImageTab.POSTERS, now.tab)
        up(2)
        screen.press(KEYCODE_DPAD_LEFT)
        down()
        assertNotNull(screen.boundsOf("No source answered. Check the TV's connection, or use a colour."))
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } returns everything
        ok()
        assertEquals(backdrop(backdrops[0]), now.shown!!.image)
        // One source is still silent: Retry beside the filter.
        assertNotNull(screen.boundsOf("MetaHub did not answer."))
        up()
        screen.press(KEYCODE_DPAD_RIGHT)
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns ArtworkAnswer(emptyMap())
        ok()
        assertNull(screen.boundsOf("MetaHub did not answer."))
        ok()
        assertEquals(PosterMakerPage.LIST, now.page)
        assertFalse(pageFocused)
    }

    @Test
    fun `only images with text - they are one press away`() {
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } returns ArtworkAnswer(mapOf(ArtworkType.BACKDROP to backdrops.takeLast(1), ArtworkType.POSTER to posters))
        open()
        openMaker()
        ok()
        assertNotNull(screen.boundsOf("No images without text"))
        ok()
        assertNotNull(screen.boundsOf("1 image"))
        ok()
        assertEquals(PosterMakerPage.LIST, now.page)
        assertEquals(backdrop(backdrops.last()), draft.image)
        down(3)
        ok()
        assertNotNull(screen.boundsOf("No logos for this title"))
    }

    @Test
    fun `while TMDB is asked only Image and Logo are open, and the page goes to the first image by itself`() {
        val late = CompletableDeferred<ArtworkAnswer>()
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } coAnswers { late.await() }
        open()
        openMaker()
        assertNotNull(screen.boundsOf("Looking for images"))
        down()
        ok()
        assertEquals(PosterMakerPage.LOGO, now.page)
        screen.press(KEYCODE_BACK)
        up()
        ok()
        assertEquals(PosterMakerPage.IMAGE, now.page)
        late.complete(everything)
        screen.settle()
        assertNotNull(now.tried)
        ok()
        assertEquals(backdrop(backdrops[0]), draft.image)
    }

    @Test
    fun `without a picture the page waits for the last source, on a Retry too, and never loses the focus`() {
        val metaHub = ArtworkImage(ArtworkPick.metaHub("tt1234567")!!, ArtworkLanguage.Unknown)
        var late = CompletableDeferred<ArtworkAnswer>()
        coEvery { sources.sourcesFor(any()) } returns ArtworkSourceList(listOf(ArtworkSource.METAHUB), needsTmdbKey = true)
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } coAnswers { late.await() }
        open()
        openMaker()
        ok()
        maker.showTab(PosterImageTab.BACKDROPS)
        screen.settle()
        assertNull(screen.boundsOf("No other backdrops for this title"))
        late.complete(noAnswer)
        screen.settle()
        assertNotNull(screen.boundsOf("Can't load images"))
        late = CompletableDeferred()
        ok()
        assertNull(screen.boundsOf("No other backdrops for this title"))
        late.complete(ArtworkAnswer(mapOf(ArtworkType.BACKDROP to listOf(metaHub))))
        screen.settle()
        ok()
        assertEquals(backdrop(metaHub), draft.image)
        assertFalse(pageFocused)
    }

    @Test
    fun `Retry on the Logo page moves the focus to the first tile, from a grid that is open far down`() {
        val many = (10..40).map { image("/manylogo$it.png", if (it % 2 == 0) "en" else "de") }
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } returns ArtworkAnswer(mapOf(ArtworkType.BACKDROP to backdrops, ArtworkType.POSTER to posters, ArtworkType.LOGO to many))
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns noAnswer
        picks = picksOf(made = openingPoster(ArtworkType.POSTER, backdrop(backdrops[1]), PosterTitle.logo(many[28].pick)!!))
        open()
        openMaker()
        down(3)
        ok()
        // Past Plain text and No title, 14 lines down.
        assertNull(screen.boundsOf("Plain text"))
        up(9)
        screen.press(KEYCODE_DPAD_UP)
        screen.press(KEYCODE_DPAD_RIGHT)
        // The language changes under it: the grid opens on the logo in use again.
        maker.showLanguage(ArtworkType.LOGO, ArtworkLanguage.Tagged("en"))
        screen.settle()
        assertNull(screen.boundsOf("Plain text"))
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns ArtworkAnswer(emptyMap())
        ok()
        assertNull(screen.boundsOf("MetaHub did not answer."))
        ok()
        assertEquals(PosterMakerPage.LIST, now.page)
        assertEquals(PosterTitle.Text, draft.title)
    }

    @Test
    fun `a Retry that takes the listed logos away leaves the focus on Plain text`() {
        val metaHub = ArtworkImage(ArtworkPick.metaHub("tt1234567")!!, ArtworkLanguage.Unknown)
        val late = CompletableDeferred<ArtworkAnswer>()
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } returns noAnswer
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns
            ArtworkAnswer(mapOf(ArtworkType.BACKDROP to listOf(metaHub), ArtworkType.LOGO to listOf(metaHub)))
        open()
        maker.open(PosterMakerTarget(ArtworkType.POSTER, "Sintel", 1, viewModelRequest(), PagePictures(emptyMap(), emptyMap(), true), null, null))
        screen.settle()
        maker.showPage(PosterMakerPage.LOGO)
        screen.settle()
        // From MetaHub's logo, the one in use.
        assertEquals(PosterTitle.logo(metaHub.pick), draft.title)
        up(2)
        screen.press(KEYCODE_DPAD_RIGHT)
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } coAnswers { late.await() }
        ok()
        assertTrue(now.isWaiting)
        screen.press(KEYCODE_DPAD_RIGHT)
        ok()
        assertEquals(PosterTitle.None, now.chosenTitle)
        assertFalse(pageFocused)
    }

    @Test
    fun `after Delete the focus is on the current tile, on the first line too`() {
        open()
        picks = picksOf(posters[12].pick, recipe())
        screen.settle()
        openMaker()
        up()
        screen.press(KEYCODE_DPAD_RIGHT)
        ok()
        screen.press(KEYCODE_DPAD_RIGHT)
        ok()
        assertEquals(posters[12].pick.imageKey, focusedTile)
    }

    @Test
    fun `Retry with the image in use far down goes back to it`() {
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns noAnswer
        val clean = posters.filter { it.language == ArtworkLanguage.NoText }
        picks = picksOf(made = recipe(clean[13].posterImage(ArtworkType.POSTER)!!))
        open()
        openMaker()
        ok()
        assertEquals(PosterImageTab.POSTERS, now.tab)
        // Its line, four more and the filter.
        up(5)
        screen.press(KEYCODE_DPAD_RIGHT)
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns ArtworkAnswer(emptyMap())
        ok()
        assertNull(screen.boundsOf("MetaHub did not answer."))
        assertEquals(PosterPart.Image(clean[13].posterImage(ArtworkType.POSTER)!!), now.tried)
    }

    @Test
    fun `logos that come as the page opens do not leave the focus behind, with the one in use far down`() {
        val many = (10..40).map { image("/manylogo$it.png", "en") }
        val late = CompletableDeferred<ArtworkAnswer>()
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } coAnswers { late.await() }
        picks = picksOf(made = openingPoster(ArtworkType.POSTER, backdrop(backdrops[1]), PosterTitle.logo(many[28].pick)!!))
        open()
        openMaker()
        maker.showPage(PosterMakerPage.LOGO)
        screen.frames(1)
        late.complete(ArtworkAnswer(mapOf(ArtworkType.LOGO to many)))
        screen.settle()
        assertEquals(PosterPart.Title(PosterTitle.logo(many[28].pick)!!), now.tried)
    }

    @Test
    fun `a Delete that fails stays and says so, and one the picks show late leads to Automatic`() {
        picks = picksOf(made = recipe())
        answer = ArtworkSaveResult.FAILED
        open()
        openMaker()
        up()
        fun delete() {
            ok()
            assertTrue(screen.shows("This cannot be undone. Sintel's card goes back to Automatic."))
            screen.press(KEYCODE_DPAD_RIGHT)
            ok()
        }
        screen.press(KEYCODE_DPAD_RIGHT)
        delete()
        assertNotNull(screen.boundsOf("Could not delete it. Try again."))
        answer = ArtworkSaveResult.SAVED
        showsWrites = false
        delete()
        assertNull(maker.state.value)
        assertEquals(ArtworkTile.AUTOMATIC, focusedTile)
        picks = written!!
        screen.settle()
        assertNull(screen.boundsOf("Yours"))
        assertEquals(ArtworkTile.AUTOMATIC, focusedTile)
        assertFalse(pageFocused)
    }

    @Test
    fun `a full store answers on the button and does not open, and the line goes with the focus`() {
        picks = picks.copy(
            state = ArtworkPickState.On(
                ArtworkPickIndex(List(ArtworkPickStore.MAX_TITLES) { PickedTitle(setOf("tt9$it"), mapOf(ArtworkType.LOGO to PickedArtwork(logos[0].pick, 1))) })
            )
        )
        open()
        up()
        screen.press(KEYCODE_DPAD_RIGHT, times = 3)
        ok()
        assertNull(maker.state.value)
        assertNotNull(screen.boundsOf("500 titles already have a pick. Set one to Automatic first."))
        screen.press(KEYCODE_DPAD_LEFT)
        assertNull(screen.boundsOf("500 titles already have a pick. Set one to Automatic first."))
    }

    @Test
    fun `a poster found only at Save is asked about first`() {
        val number = CompletableDeferred<String?>()
        coEvery { tmdb.ensureTmdbId(any(), any()) } coAnswers { number.await() }
        picks = picksOf(made = recipe(), keys = setOf("movie:tmdb:5"))
        open()
        openMaker()
        number.complete("5")
        screen.settle()
        up()
        ok()
        assertEquals(PosterMakerQuestion.REPLACE, now.question)
        assertEquals(emptyList<Set<String>>(), savedKeys)
        screen.press(KEYCODE_DPAD_RIGHT)
        ok()
        assertEquals(listOf(setOf("tt1", "movie:tmdb:5")), savedKeys)
        assertEquals(ArtworkTile.YOURS, focusedTile)
    }

    @Test
    fun `a landscape image fits whole, and moves once it is zoomed`() {
        open(ArtworkType.LANDSCAPE)
        openMaker()
        assertNotNull(screen.boundsOf("MAKE A LANDSCAPE IMAGE"))
        down(2)
        ok()
        // Move the image is skipped at 100%.
        assertEquals(PosterMakerPage.LOGO, now.page)
        screen.press(KEYCODE_BACK)
        up()
        ok()
        down()
        ok()
        assertEquals(PosterMakerPage.MOVING_IMAGE, now.page)
        up()
        assertTrue(draft.imageY != 500)
    }

    /** As on the TV: when the focused control goes off, Compose finds nothing on the page behind and takes the first row (12/F62). */
    private fun openMakerOverAStillPage() {
        open()
        openMaker()
        pageTakesFocus = false
        assertEquals("Image", focusedRow)
    }

    @Test
    fun `after a move the focus is back on its row, with OK and with Back`() {
        openMakerOverAStillPage()
        for ((downs, row) in listOf(2 to "Move the image", 3 to "Move the title")) {
            down(downs)
            for (end in listOf(KEYCODE_DPAD_CENTER, KEYCODE_BACK)) {
                assertEquals(row, focusedRow)
                ok()
                assertTrue(now.isMoving)
                screen.press(KEYCODE_DPAD_RIGHT)
                screen.press(end)
                assertEquals(PosterMakerPage.LIST, now.page)
            }
            assertEquals(row, focusedRow)
        }
    }

    @Test
    fun `at both limits a held OK goes to the other button of the pair and presses nothing`() {
        openMakerOverAStillPage()
        for ((downs, row) in listOf(1 to "Zoom", 3 to "Size", 2 to "Darken behind it")) {
            down(downs)
            assertEquals("$row +", focusedRow)
            for (other in listOf("$row -", "$row +")) {
                // Held long past the limit.
                screen.hold(KEYCODE_DPAD_CENTER, repeats = 90)
                assertEquals(PosterMakerPage.LIST, now.page)
                assertEquals(other, focusedRow)
            }
        }
        assertEquals(listOf(100, 20, PosterShade.OFF), listOf(draft.zoom, draft.titleSize, draft.shade))
    }

    @Test
    fun `at both limits a pressed OK goes to the other button of the pair`() {
        openMakerOverAStillPage()
        down(6)
        // Medium, Strong.
        ok()
        assertEquals("Darken behind it -", focusedRow)
        // Medium, Light, Off.
        repeat(3) { ok() }
        assertEquals("Darken behind it +", focusedRow)
        assertEquals(PosterMakerPage.LIST, now.page)
        // Keep editing, too.
        screen.press(KEYCODE_BACK)
        ok()
        assertNull(now.question)
        assertEquals("Darken behind it +", focusedRow)
    }

    @Test
    fun `a button that goes off under the focus leaves it on Image, and another image does not bring it back there`() {
        openMakerOverAStillPage()
        // Up from the first row is Save.
        up()
        assertNotEquals("Image", focusedRow)
        maker.onPartLoaded(draft.image.address(ownPoster = null)!!, loaded = false)
        screen.settle()
        assertFalse(now.canSave)
        assertEquals("Image", focusedRow)
        ok()
        assertEquals(PosterMakerPage.IMAGE, now.page)
        screen.press(KEYCODE_DPAD_RIGHT)
        ok()
        assertEquals(PosterMakerPage.LIST, now.page)
        assertTrue(now.canSave)
        assertEquals("Image", focusedRow)
    }

    /** The maker's row that has the focus, with the button of the pair it is on. */
    private val focusedRow: String? get() {
        val at = screen.focusedBounds() ?: return null
        val row = ROWS.firstOrNull { label -> screen.boundsOf(label)?.let { it.left > 480 && it.center.y in at.top..at.bottom } == true }
        return if (at.width > 60) row else "$row ${if (at.right > 880) "+" else "-"}"
    }

    private companion object {
        val ROWS = listOf("Image", "Zoom", "Move the image", "Logo", "Size", "Move the title", "Darken behind it")
        val META = Meta(
            id = "tt1", type = ContentType.MOVIE, name = "Sintel", poster = "https://addon/poster.jpg", posterShape = PosterShape.POSTER,
            background = "https://addon/backdrop.jpg", logo = null, description = null, releaseInfo = null, imdbRating = null,
            genres = emptyList(), runtime = null, director = emptyList(), cast = emptyList(), videos = emptyList(),
            links = emptyList(), country = null, awards = null, language = null, sourceAddonName = "AIOMetadata"
        )
    }
}
