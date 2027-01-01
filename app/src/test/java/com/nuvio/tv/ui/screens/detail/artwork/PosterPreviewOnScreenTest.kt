package com.nuvio.tv.ui.screens.detail.artwork

import android.app.Application
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import com.nuvio.tv.core.artwork.address
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterTitle
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.artwork.pictureLoader
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** Spec 212 C14: what the maker's poster draws while its parts come and go. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class PosterPreviewOnScreenTest {

    @get:Rule
    val screen = ScreenHarness()

    private val green = picture("/greenpicture.jpg")
    private val red = picture("/redredpicture.jpg")
    private val asked = mutableListOf<String>()
    private val loaded = mutableMapOf<String, Boolean>()
    private var gate = CompletableDeferred<Unit>()
    private var redLoads = true

    private var poster by mutableStateOf(openingPoster(ArtworkType.POSTER, green, PosterTitle.None))
    private var attempt by mutableIntStateOf(0)
    private var drawn: DrawnPoster? = null

    private fun picture(path: String) = PosterImage.picture(ArtworkPick.tmdb(path, null)!!, ArtworkType.BACKDROP)!!

    @Before
    fun setUp() {
        val waitForRed = Interceptor { chain ->
            if (chain.request.data == red.address(null)) gate.await()
            chain.proceed()
        }
        SingletonImageLoader.setUnsafe(
            pictureLoader(InstrumentationRegistry.getInstrumentation().targetContext, waitForRed) {
                asked += it
                when {
                    "greenpicture" in it -> Color.GREEN
                    redLoads -> Color.RED
                    else -> throw IOException("gone")
                }
            }
        )
    }

    @After
    fun tearDown() = SingletonImageLoader.reset()

    private fun show() = screen.show {
        drawn = rememberDrawnPoster(poster, "Sintel", null, isImageGone = false, 296.dp, 444.dp, attempt) { address, isLoaded -> loaded[address] = isLoaded }
        // The harness stretches what stands alone over the screen.
        Box(Modifier.fillMaxSize()) { drawn?.let { PosterCard(it, 296.dp, 444.dp) } }
    }

    private val middle get() = screen.pixel(148, 222)

    @Test
    fun `a step draws again without loading, and only over the card`() {
        show()
        assertEquals(Color.GREEN, middle)
        assertFalse(Color.GREEN == screen.pixel(300, 222))
        poster = poster.zoomed(5)
        screen.settle()
        assertEquals(150, drawn?.poster?.zoom)
        assertEquals(Color.GREEN, middle)
        assertFalse(Color.GREEN == screen.pixel(300, 222))
        assertEquals(1, asked.size)
    }

    @Test
    fun `the last whole poster stays while the next picture loads`() {
        poster = poster.zoomed(5)
        show()
        poster = poster.withImage(red)
        screen.settle()
        // Still the old picture with its own crop.
        assertEquals(green, drawn?.poster?.image)
        assertEquals(150, drawn?.poster?.zoom)
        assertEquals(Color.GREEN, middle)
        gate.complete(Unit)
        screen.settle()
        assertEquals(100, drawn?.poster?.zoom)
        assertEquals(Color.RED, middle)
    }

    @Test
    fun `a picture that does not load is shown as broken, and is asked for again on the next attempt`() {
        redLoads = false
        gate.complete(Unit)
        poster = poster.withImage(red)
        show()
        assertTrue(drawn!!.isImageBroken)
        assertNull(drawn!!.parts.image)
        assertEquals(false, loaded[red.address(null)])
        redLoads = true
        gate = CompletableDeferred()
        attempt++
        screen.settle()
        // Loading again, not broken: there is no whole poster to show yet.
        assertNull(drawn)
        gate.complete(Unit)
        screen.settle()
        assertEquals(true, loaded[red.address(null)])
        assertEquals(Color.RED, middle)
    }

    @Test
    fun `a broken picture is not what stays while the next one loads`() {
        show()
        poster = poster.withImage(picture("/brokenpicture.jpg"))
        redLoads = false
        screen.settle()
        assertTrue(drawn!!.isImageBroken)
        poster = poster.withImage(red)
        screen.settle()
        assertEquals(green, drawn?.poster?.image)
        assertEquals(Color.GREEN, middle)
    }

    @Test
    fun `a colour with the title as text needs no picture`() {
        poster = openingPoster(ArtworkType.POSTER, PosterImage.colour(5)!!, PosterTitle.Text)
        show()
        assertFalse(drawn!!.isImageBroken)
        assertTrue(drawn!!.parts.titleSize(poster, cardSize(296.dp, 444.dp))!!.width > 100f)
        assertEquals(emptyList<String>(), asked)
    }
}
