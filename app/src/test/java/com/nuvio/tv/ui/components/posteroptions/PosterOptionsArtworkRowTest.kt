package com.nuvio.tv.ui.components.posteroptions

import android.app.Application
import android.view.KeyEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nuvio.tv.core.artwork.ArtworkPanelRequest
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.artwork.LocalArtworkPicks
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Spec 211 S5: "Change artwork", the hold-OK menu's last row, by its keys: what OK does on the last row reached. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class PosterOptionsArtworkRowTest {

    @get:Rule
    val screen = ScreenHarness()

    private val controller = mockk<PosterOptionsController>(relaxed = true)
    private val opened = mutableListOf<Triple<String, String, String>>()
    private var resolving by mutableStateOf(false)

    @Before
    fun setUp() {
        ArtworkPanelRequest.consumeForTitle("", "")
    }

    private fun okOnTheLastRow(allowed: Boolean = true, id: String = "tt1", type: String = "movie") {
        val target = MetaPreview(
            id = id, type = ContentType.fromString(type), rawType = type, name = "Sintel", poster = null, posterShape = PosterShape.POSTER,
            background = null, logo = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList()
        )
        screen.show {
            CompositionLocalProvider(LocalArtworkPicks provides ArtworkPicks(1, ArtworkPickState.NoPicks, allowed)) {
                PosterOptionsHost(
                    state = PosterOptionsState(target = target, originalItemId = id, addonBaseUrl = "https://a", isResolving = resolving),
                    controller = controller,
                    onNavigateToDetail = { itemId, itemType, base -> opened += Triple(itemId, itemType, base) }
                )
            }
        }
        // Go to details, library, watched, then the artwork row: more presses stay on the last one.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 6)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
    }

    @Test
    fun `it opens Details as Go to details does, asking for the panel`() {
        okOnTheLastRow()
        assertEquals(listOf(Triple("tt1", "movie", "https://a")), opened)
        verify { controller.dismiss() }
        assertTrue(ArtworkPanelRequest.consumeForTitle("tt1", "movie"))
    }

    @Test
    fun `it waits for the title's id`() {
        resolving = true
        okOnTheLastRow(id = "tmdb:5")
        assertTrue(opened.isEmpty())
        verify(exactly = 0) { controller.toggleMovieWatched() }
        assertFalse(ArtworkPanelRequest.consumeForTitle("tmdb:5", "movie"))
        // The row was there all along, with the focus: the same OK now works.
        resolving = false
        screen.settle()
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(Triple("tmdb:5", "movie", "https://a")), opened)
    }

    @Test
    fun `a profile with a limit has no such row`() {
        okOnTheLastRow(allowed = false)
        assertTrue(opened.isEmpty())
        verify { controller.toggleMovieWatched() }
    }

    @Test
    fun `a title that cannot have a pick has no such row`() {
        // A number with a type that is film or show alike.
        okOnTheLastRow(id = "tmdb:5", type = "anime")
        assertTrue(opened.isEmpty())
        verify { controller.toggleSeriesWatched() }
    }
}
