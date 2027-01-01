package com.nuvio.tv.ui.artwork

import android.app.Application
import android.graphics.Color as AndroidColor
import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import coil3.SingletonImageLoader
import com.nuvio.tv.LocalContentFocusRequester
import com.nuvio.tv.core.artwork.ArtworkPickFailureMemory
import com.nuvio.tv.core.artwork.ArtworkPickFallbackInterceptor
import com.nuvio.tv.core.artwork.ArtworkPickIndex
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.calendar.CalendarAgenda
import com.nuvio.tv.core.calendar.CalendarAgendaDay
import com.nuvio.tv.core.calendar.CalendarAgendaEpisode
import com.nuvio.tv.core.calendar.CalendarEpisodeChip
import com.nuvio.tv.core.posters.RatingPosterState
import com.nuvio.tv.core.posters.RatingPosters
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadeArtwork
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PickedArtwork
import com.nuvio.tv.domain.artwork.PickedTitle
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterShade
import com.nuvio.tv.domain.artwork.PosterTitle
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.screens.calendar.CalendarScreen
import com.nuvio.tv.ui.screens.calendar.CalendarUiState
import com.nuvio.tv.ui.screens.calendar.CalendarViewModel
import com.nuvio.tv.ui.screens.detail.DetailCardItem
import com.nuvio.tv.ui.screens.detail.DetailCardRow
import com.nuvio.tv.ui.screens.home.HeroBackdropState
import com.nuvio.tv.ui.screens.home.HeroCarouselRow
import com.nuvio.tv.ui.screens.home.HomeScreenFocusState
import com.nuvio.tv.ui.screens.home.HomeUiState
import com.nuvio.tv.ui.screens.home.MarqueeHomeContent
import com.nuvio.tv.ui.screens.home.ModernHomePresentationState
import com.nuvio.tv.ui.screens.home.buildCarouselRowLookups
import com.nuvio.tv.ui.screens.home.buildCatalogItem
import com.nuvio.tv.ui.util.asStable
import io.mockk.every
import io.mockk.mockk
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
import java.time.LocalDate

/**
 * Spec 211 S5, read from the pixels: the picks on Details' rows, the calendar and as Home's logo. The landscape pick is
 * red, the backdrop pick yellow, the logo pick green, the title's own pictures blue.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class ArtworkCardsOnScreenTest {

    @get:Rule
    val screen = ScreenHarness()

    private var picks by mutableStateOf(NoArtworkPicks)
    private var broken = emptySet<String>()

    @Before
    fun setUp() {
        RatingPosters.publish(RatingPosterState.Off)
        SingletonImageLoader.setUnsafe(
            pictureLoader(
                InstrumentationRegistry.getInstrumentation().targetContext,
                ArtworkPickFallbackInterceptor(ArtworkPickFailureMemory())
            ) { url ->
                val file = url.substringAfterLast('/')
                if (file in broken) throw java.io.IOException()
                when (file) {
                    WIDE -> AndroidColor.RED
                    PLAIN -> AndroidColor.YELLOW
                    LOGO -> AndroidColor.GREEN
                    else -> AndroidColor.BLUE
                }
            }
        )
    }

    @After
    fun tearDown() {
        RatingPosters.publish(RatingPosterState.Loading)
        SingletonImageLoader.reset()
        HeroBackdropState.lastDisplayed = null
    }

    private fun pick(vararg picked: Pair<ArtworkType, ArtworkPick>, profileId: Int = 1) {
        picks = ArtworkPicks(
            profileId,
            ArtworkPickState.On(ArtworkPickIndex(listOf(PickedTitle(setOf(ID), picked.associate { (type, pick) -> type to PickedArtwork(pick, 1) })))),
            allowed = true
        )
    }

    /** A landscape poster made of the yellow backdrop and [title], [titleX] across; the red pick lies under it. */
    private fun make(title: PosterTitle, titleX: Int = 1000) {
        val poster = MadePoster.of(PosterImage.picture(plain, ArtworkType.BACKDROP)!!, 100, 0, 0, title, 40, titleX, 300, PosterShade.OFF)!!
        val entry = PickedTitle(
            setOf(ID), mapOf(ArtworkType.LANDSCAPE to PickedArtwork(wide, 1)),
            mapOf(ArtworkType.LANDSCAPE to MadeArtwork(poster, inUse = true, savedOrder = 2))
        )
        picks = ArtworkPicks(1, ArtworkPickState.On(ArtworkPickIndex(listOf(entry))), allowed = true)
    }

    private fun show(content: @Composable () -> Unit) = screen.show {
        CompositionLocalProvider(LocalArtworkPicks provides picks) { content() }
    }

    /** Coil's fade starts at the picture's first draw, by the real clock; only reading a pixel draws here. */
    private fun faded(x: Int, y: Int): Int {
        screen.pixel(x, y)
        Thread.sleep(300)
        screen.frames(2)
        return screen.pixel(x, y)
    }

    // --- More like this ---

    private fun showRelated() = show {
        val up = remember { FocusRequester() }
        Box(Modifier.offset(0.dp, 200.dp)) {
            DetailCardRow(
                items = listOf(DetailCardItem(key = ID, title = TITLE, imageUrl = OWN_URL, isWatched = false, value = ID, titleKeys = setOf(ID))),
                accent = { Color.Transparent }, upFocusRequester = up, restoreKey = null, restoreFocusToken = 0,
                onRestoreFocusHandled = {}, onFocused = {}, onClick = {}
            )
        }
    }

    @Test
    fun `a related card draws the landscape pick without its title, then the backdrop pick with it`() {
        pick(ArtworkType.LANDSCAPE to wide, ArtworkType.BACKDROP to plain)
        showRelated()
        assertEquals(AndroidColor.RED, faded(150, 220))
        assertNull(screen.boundsOf(TITLE))
        pick(ArtworkType.BACKDROP to plain)
        screen.settle()
        assertEquals(AndroidColor.YELLOW, faded(150, 220))
        assertNotNull(screen.boundsOf(TITLE))
        picks = NoArtworkPicks
        screen.settle()
        assertEquals(AndroidColor.BLUE, faded(150, 220))
    }

    @Test
    fun `a related card holds no addon landscape image, so that pick leaves its picture and title`() {
        pick(ArtworkType.LANDSCAPE to ArtworkPick.Own)
        showRelated()
        assertEquals(AndroidColor.BLUE, faded(150, 220))
        assertNotNull(screen.boundsOf(TITLE))
    }

    @Test
    fun `a landscape pick that does not load gives way to the backdrop pick, and the title stays`() {
        broken = setOf(WIDE)
        pick(ArtworkType.LANDSCAPE to wide, ArtworkType.BACKDROP to plain)
        showRelated()
        assertEquals(AndroidColor.YELLOW, faded(150, 220))
        assertNotNull(screen.boundsOf(TITLE))
    }

    @Test
    fun `a related card draws the made poster and drops its title for the one on it, and shows the pick when a part fails`() {
        make(PosterTitle.logo(logo)!!)
        showRelated()
        assertEquals(AndroidColor.YELLOW, faded(150, 220))
        assertNull(screen.boundsOf(TITLE))
        make(PosterTitle.None)
        screen.settle()
        assertEquals(AndroidColor.YELLOW, faded(150, 220))
        assertNotNull(screen.boundsOf(TITLE))
        broken = setOf(LOGO)
        // Another place for the logo: a new address, not the one in memory.
        make(PosterTitle.logo(ArtworkPick.tmdb("/$LOGO", null)!!)!!)
        screen.settle()
        assertEquals(AndroidColor.RED, faded(150, 220))
        // The pick that came back has the title on it.
        assertNull(screen.boundsOf(TITLE))
        // And the one after it has not.
        broken = setOf(LOGO, WIDE)
        make(PosterTitle.logo(ArtworkPick.tmdb("/$LOGO", "de")!!)!!)
        SingletonImageLoader.get(InstrumentationRegistry.getInstrumentation().targetContext).memoryCache?.clear()
        screen.settle()
        assertEquals(AndroidColor.BLUE, faded(150, 220))
        assertNotNull(screen.boundsOf(TITLE))
    }

    // --- The calendar ---

    private val handedOver = mutableListOf<String?>()
    private val content = FocusRequester()

    private fun showCalendar(season: Int?) {
        val today = LocalDate.of(2026, 12, 24)
        val episode = CalendarAgendaEpisode(
            key = "k", contentId = ID, seriesName = TITLE, season = season, episode = 3, episodeTitle = EPISODE, backdropUrl = OWN_URL,
            posterUrl = null, airInstantEpochMs = null, airLocalTime = null, hasAirTime = false, isAired = false, isWatched = false,
            chip = CalendarEpisodeChip.NONE, titleKeys = setOf(ID)
        )
        val viewModel = mockk<CalendarViewModel>(relaxed = true) {
            every { uiState } returns MutableStateFlow(
                CalendarUiState.Content(CalendarAgenda(listOf(CalendarAgendaDay(today, true, listOf(episode), null)), 0, 0, 0, today))
            )
        }
        show {
            CompositionLocalProvider(LocalContentFocusRequester provides content) {
                CalendarScreen(onNavigateToDetail = { _, _, _, url -> handedOver += url }, onOpenLibrary = {}, viewModel = viewModel)
            }
        }
    }

    private fun calendarPicture(): Int {
        val line = screen.boundsOf(EPISODE)!!
        return screen.pixel(line.left.toInt() + 180, line.top.toInt() - 60)
    }

    @Test
    fun `a calendar card draws the pick, keeps the episode's line and hands Details the original`() {
        showCalendar(season = 2)
        assertEquals(AndroidColor.BLUE, calendarPicture())
        assertNotNull(screen.boundsOf(TITLE))
        pick(ArtworkType.LANDSCAPE to wide)
        screen.settle()
        assertEquals(AndroidColor.RED, calendarPicture())
        assertNull(screen.boundsOf(TITLE))
        // As the top bar's Down does.
        content.requestFocus()
        screen.settle()
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf<String?>(OWN_URL), handedOver)
    }

    @Test
    fun `a calendar card draws the made poster and writes no second title`() {
        make(PosterTitle.Text, titleX = 0)
        showCalendar(season = 2)
        assertEquals(AndroidColor.YELLOW, calendarPicture())
        assertNull(screen.boundsOf(TITLE))
    }

    @Test
    fun `an anime card keeps its name, which says the season`() {
        pick(ArtworkType.LANDSCAPE to wide)
        showCalendar(season = null)
        assertEquals(AndroidColor.RED, calendarPicture())
        assertNotNull(screen.boundsOf(TITLE))
    }

    // --- Home's hero ---

    private fun showHome(addonLogo: String?) {
        val catalog = CatalogRow(
            addonId = "a", addonName = "A", addonBaseUrl = "https://a.example", catalogId = "top", catalogName = "Top",
            type = ContentType.MOVIE, items = emptyList()
        )
        val item = buildCatalogItem(
            MetaPreview(
                id = ID, type = ContentType.MOVIE, name = TITLE, poster = OWN_URL, posterShape = PosterShape.POSTER, background = null,
                logo = addonLogo, description = null, releaseInfo = null, imdbRating = null, genres = emptyList()
            ),
            catalog, useLandscapePosters = false, occurrence = 0
        )
        val rows = listOf(HeroCarouselRow(key = "r", title = "Row", globalRowIndex = 0, items = listOf(item).asStable()))
        show {
            val content = remember { FocusRequester() }
            CompositionLocalProvider(LocalContentFocusRequester provides content) {
                MarqueeHomeContent(
                    uiState = HomeUiState(isLoading = false),
                    modernPresentation = ModernHomePresentationState(rows.asStable(), buildCarouselRowLookups(rows)),
                    focusState = HomeScreenFocusState(), onNavigateToDetail = { _, _, _ -> }, onContinueWatchingClick = {},
                    onRequestTrailerPreview = { _, _, _, _ -> }, onLoadMoreCatalog = { _, _, _ -> },
                    onRemoveContinueWatching = { _, _, _, _ -> }, onSaveFocusState = { _, _, _, _, _, _, _ -> }
                )
            }
        }
    }

    /** Whether [colour] is anywhere on the logo's column of the hero. */
    private fun heroHas(colour: Int): Boolean = (80..300 step 10).any { screen.pixel(120, it) == colour }

    @Test
    fun `Home's hero draws the picked logo, for a title without one too, and its own again when it does not load`() {
        pick(ArtworkType.LOGO to logo)
        showHome(addonLogo = null)
        faded(120, 200)
        assertEquals(true, heroHas(AndroidColor.GREEN))
        assertNull(screen.boundsOf(TITLE))
        picks = ArtworkPicks(1, ArtworkPickState.Off, allowed = false)
        screen.settle()
        assertEquals(false, heroHas(AndroidColor.GREEN))
        assertNotNull(screen.boundsOf(TITLE))
    }

    @Test
    fun `another profile's id takes the picked logo away in its first frame`() {
        pick(ArtworkType.LOGO to logo)
        showHome(addonLogo = OWN_URL)
        faded(120, 200)
        assertEquals(true, heroHas(AndroidColor.GREEN))
        picks = ArtworkPicks(2, ArtworkPickState.NotRead, allowed = false)
        repeat(20) {
            screen.frames()
            // Half faded still counts; the page's own greys have as much red.
            val leaked = (80..300 step 10).map { y -> screen.pixel(120, y) }.count { AndroidColor.green(it) - AndroidColor.red(it) > 16 }
            assertEquals("frame $it", 0, leaked)
        }
    }

    private companion object {
        const val ID = "tt1727587"
        const val TITLE = "Sintel"
        const val EPISODE = "The Dragon"
        const val OWN_URL = "https://img/own.jpg"
        const val WIDE = "englishwide.jpg"
        const val PLAIN = "plainplain.jpg"
        const val LOGO = "logologo.png"
        val wide = ArtworkPick.tmdb("/$WIDE", "en")!!
        val plain = ArtworkPick.tmdb("/$PLAIN", null)!!
        val logo = ArtworkPick.tmdb("/$LOGO", "en")!!
    }
}
