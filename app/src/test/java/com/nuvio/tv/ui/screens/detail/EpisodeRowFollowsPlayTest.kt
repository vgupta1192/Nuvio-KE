package com.nuvio.tv.ui.screens.detail

import android.app.Application
import android.view.KeyEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.NextToWatch
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsController
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Spec 207 S2 (F39): the episode row sits on the episode Play offers. Back from the player shows Details while the
 * last episode's progress is still landing, so Play's target can change after the row's first scroll.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class EpisodeRowFollowsPlayTest {

    @get:Rule
    val screen = ScreenHarness()

    private val episodes = season(1)
    private val lastFocusedEpisodes = mutableStateMapOf<Int, String>()
    private val uiState = MutableStateFlow(
        MetaDetailsUiState(isLoading = false, meta = meta(), seasons = listOf(1, 2), episodesForSeason = episodes)
    )

    @Test
    fun `the row follows Play's episode when it changes after the page opened`() {
        playOffers(17)
        openDetails()
        // The cards' "E17" chips: the first frame cuts the row above the titles.
        assertNotNull(screen.boundsOf("E17"))

        playOffers(5)
        screen.settle()

        assertNotNull(screen.boundsOf("E5"))
        assertNull(screen.boundsOf("E17"))
        // Play, the season chips, the episode cards.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 2)
        assertEquals("s1e5", lastFocusedEpisodes[1])
    }

    @Test
    fun `the row shows the next season's episode after a finale`() {
        playOffers(20)
        openDetails()
        assertNotNull(screen.boundsOf("E20"))

        // As MetaDetailsViewModel.updateNextToWatch: the season changes with the target. No video id: matched by number.
        uiState.update {
            it.copy(
                nextToWatch = nextToWatch(season = 2, episode = 12).copy(nextVideoId = null),
                selectedSeason = 2, episodesForSeason = season(2)
            )
        }
        screen.settle()

        assertNotNull(screen.boundsOf("E12"))
        assertNull(screen.boundsOf("E20"))
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 2)
        assertEquals("s2e12", lastFocusedEpisodes[2])
    }

    @Test
    fun `the row stays where the user left it once a card was focused`() {
        playOffers(17)
        openDetails()
        // Play, the season chips, the episode cards.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 2)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        screen.press(KeyEvent.KEYCODE_DPAD_UP, times = 2)
        assertEquals("s1e18", lastFocusedEpisodes[1])

        playOffers(5)
        screen.settle()

        assertNotNull(screen.boundsOf("E18"))
        assertNull(screen.boundsOf("E5"))
    }

    private fun playOffers(episode: Int) = uiState.update { it.copy(nextToWatch = nextToWatch(season = 1, episode)) }

    private fun nextToWatch(season: Int, episode: Int) = NextToWatch(
        watchProgress = null, isResume = false, nextVideoId = "s${season}e$episode", nextSeason = season,
        nextEpisode = episode, displayText = "Next S$season E$episode"
    )

    private fun season(season: Int) = (1..20).map { number ->
        Video(
            id = "s${season}e$number", title = "Title $number", released = null, thumbnail = null,
            season = season, episode = number, overview = null
        )
    }

    private fun openDetails() {
        val viewModel = mockk<MetaDetailsViewModel>(relaxed = true)
        every { viewModel.uiState } returns uiState
        every { viewModel.heroSourceSignal } returns MutableStateFlow(null)
        every { viewModel.effectiveAutoplayEnabled } returns flowOf(false)
        every { viewModel.lastFocusedEpisodeIdBySeason } returns lastFocusedEpisodes
        every { viewModel.posterOptions } returns mockk<PosterOptionsController>(relaxed = true) {
            every { state } returns MutableStateFlow(PosterOptionsState())
        }
        screen.show {
            CompositionLocalProvider(LocalViewModelStoreOwner provides remember { pageViewModels() }) {
                MetaDetailsScreen(viewModel = viewModel, onBackPress = {})
            }
        }
    }

    /** The ViewModels the page asks Hilt for (Rate, Hide), already made, so hiltViewModel() finds them. */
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
            }
        )
        provider[ScoutRateViewModel::class.java]
        provider[DetailHideViewModel::class.java]
        return object : ViewModelStoreOwner {
            override val viewModelStore = store
        }
    }

    private fun meta() = Meta(
        id = "tt1", type = ContentType.SERIES, name = "Show", poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null, imdbRating = null,
        genres = emptyList(), runtime = null, director = emptyList(), cast = emptyList(),
        videos = episodes + season(2), links = emptyList(), country = null, awards = null, language = null
    )
}
