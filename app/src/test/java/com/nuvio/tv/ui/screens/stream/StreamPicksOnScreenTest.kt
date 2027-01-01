package com.nuvio.tv.ui.screens.stream

import android.app.Application
import android.graphics.Color
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.platform.app.InstrumentationRegistry
import coil3.SingletonImageLoader
import com.nuvio.tv.core.artwork.ArtworkPickFailureMemory
import com.nuvio.tv.core.artwork.ArtworkPickFallbackInterceptor
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.artwork.LocalArtworkPicks
import com.nuvio.tv.ui.artwork.picksOf
import com.nuvio.tv.ui.artwork.pictureLoader
import com.nuvio.tv.ui.artwork.tmdbPick
import io.mockk.mockk
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 224 S1: the Stream page draws the viewer's backdrop and logo; what it holds and hands on stays the title's own. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class StreamPicksOnScreenTest {

    @get:Rule
    val screen = ScreenHarness()

    private val asked = mutableListOf<String>()
    private var pickLoads = true
    private var picks by mutableStateOf(NONE)

    @Before
    fun setUp() = SingletonImageLoader.setUnsafe(
        pictureLoader(InstrumentationRegistry.getInstrumentation().targetContext, ArtworkPickFallbackInterceptor(ArtworkPickFailureMemory())) { url ->
            asked += url
            when {
                "image.tmdb.org" !in url -> Color.BLUE
                pickLoads -> Color.RED
                else -> throw IOException()
            }
        }
    )

    @After
    fun tearDown() = SingletonImageLoader.reset()

    private fun show(artwork: Map<String, String> = mapOf("backdrop" to BACKDROP, "logo" to LOGO)): StreamScreenViewModel {
        val page = testStreamScreenViewModel(
            streamRepository = mockk(relaxed = true), addons = emptyList(), metaRepository = mockk(relaxed = true),
            videoId = "tt1:1:2", contentId = "tt1", autoPlay = false, artwork = artwork
        )
        screen.show {
            CompositionLocalProvider(LocalArtworkPicks provides picks) {
                StreamScreen(viewModel = page, onBackPress = {}, onStreamSelected = {}, onAutoPlayResolved = {})
            }
        }
        return page
    }

    /** Where no scrim or text lies over the background much: its hue tells which picture it is. */
    private fun background() = screen.pixel(X, Y).let { if (Color.red(it) > Color.blue(it)) "pick" else "own" }

    @Test
    fun `the picked backdrop and logo are drawn, by the show's id`() {
        picks = picksOf("tt1", mapOf(ArtworkType.BACKDROP to tmdbPick("backdrop1"), ArtworkType.LOGO to tmdbPick("logopick1")))
        val page = show()
        assertEquals("pick", background())
        assertTrue("$asked", asked.any { "logopick1" in it })
        assertTrue("$asked", asked.none { it == LOGO || it == BACKDROP })
        // What the player, saved progress and a stored link are given.
        assertEquals(BACKDROP, page.uiState.value.backdrop)
        assertEquals(LOGO, page.uiState.value.logo)
    }

    @Test
    fun `without a pick the title's own are drawn, and one made later replaces them`() {
        show()
        assertEquals("own", background())
        assertTrue(LOGO in asked)
        picks = picksOf("tt1", mapOf(ArtworkType.BACKDROP to tmdbPick("backdrop1")))
        screen.settle()
        assertEquals("pick", background())
        picks = NONE
        screen.settle()
        assertEquals("own", background())
    }

    @Test
    fun `a pick that does not load gives way to the title's own`() {
        pickLoads = false
        picks = picksOf("tt1", mapOf(ArtworkType.BACKDROP to tmdbPick("backdrop1"), ArtworkType.LOGO to tmdbPick("logopick1")))
        show()
        assertEquals("own", background())
        assertTrue("$asked", asked.indexOfFirst { "logopick1" in it } in 0 until asked.indexOf(LOGO))
    }

    @Test
    fun `with no backdrop the poster fills the page as before, and only a picked backdrop replaces it`() {
        picks = picksOf("tt1", mapOf(ArtworkType.POSTER to tmdbPick("poster12")))
        show(mapOf("poster" to POSTER))
        assertEquals("own", background())
        picks = picksOf("tt1", mapOf(ArtworkType.BACKDROP to tmdbPick("backdrop1")))
        screen.settle()
        assertEquals("pick", background())
    }

    private companion object {
        val NONE = ArtworkPicks(1, ArtworkPickState.NoPicks, allowed = true)
        const val BACKDROP = "https://addon.example/b.jpg"
        const val POSTER = "https://addon.example/p.jpg"
        const val LOGO = "https://addon.example/l.png"
        const val X = 480
        const val Y = 120
    }
}
