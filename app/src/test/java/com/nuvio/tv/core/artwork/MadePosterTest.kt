package com.nuvio.tv.core.artwork

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.test.platform.app.InstrumentationRegistry
import coil3.BitmapImage
import coil3.ImageLoader
import coil3.Uri
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.memory.MemoryCache
import coil3.network.HttpException
import coil3.network.NetworkResponse
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadeArtwork
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterShade
import com.nuvio.tv.domain.artwork.PosterTitle
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.IOException
import java.util.Collections

/** Spec 212 S2: a made poster's address, its geometry, and its pixels through Coil's own chain; only the network is made up. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class MadePosterTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun recipe(
        image: PosterImage = backdrop,
        title: PosterTitle = logo,
        zoom: Int = 100,
        x: Int = 500,
        y: Int = 500,
        size: Int = 50,
        titleX: Int = 500,
        titleY: Int = 850,
        shade: PosterShade = PosterShade.OFF
    ) = MadePoster.of(image, zoom, x, y, title, size, titleX, titleY, shade)!!

    private fun MadePoster.drawing(name: String? = "Sintel", own: String? = null, order: Long = 7) =
        MadePosterDrawing.of(MadeArtwork(this, inUse = true, savedOrder = order), name, own)

    // --- The address ---

    @Test
    fun `an address gives back all it was made from, and every save has its own`() {
        val own = "https://addon.example/p.jpg?key=SECRET"
        val drawings = listOf(
            recipe().drawing(),
            recipe(PosterImage.colour(3)!!, PosterTitle.None).drawing(name = null),
            recipe(PosterImage.ownPoster(own), PosterTitle.Text, shade = PosterShade.STRONG).drawing(name = "千と千尋の神隠し", own = "$own ")
        )
        for (drawing in drawings) assertEquals(drawing, MadePosterDrawing.parse(drawing!!.address()))
        assertEquals(listOf(BACKDROP, null, own), drawings.map { it!!.imageUrl })
        assertEquals(listOf(LOGO, null, null), drawings.map { it!!.logoUrl })
        assertNotEquals(recipe().drawing(order = 7)!!.address(), recipe().drawing(order = 8)!!.address())
        assertFalse("SECRET" in drawings.last().toString())
    }

    @Test
    fun `a damaged address, or one with a part missing or not of the web, is none`() {
        val address = recipe(title = PosterTitle.Text).drawing()!!.address()
        assertNull(MadePosterDrawing.parse(address.dropLast(3)))
        assertNull(MadePosterDrawing.parse("nuvio-made://%%%"))
        assertNull(MadePosterDrawing.parse("nuvio-made://"))
        assertNull(MadePosterDrawing.parse(BACKDROP))
        // The own poster the recipe was made for is another one here, or none, or no web address.
        val own = recipe(PosterImage.ownPoster("https://a.example/1.jpg"))
        assertNotNull(own.drawing(own = " https://a.example/1.jpg"))
        assertNull(own.drawing(own = "https://a.example/2.jpg"))
        assertNull(own.drawing(own = null))
        assertNull(recipe(PosterImage.ownPoster("file:///data/secret")).drawing(own = "file:///data/secret"))
        // Text with no name to write.
        assertNull(recipe(title = PosterTitle.Text).drawing(name = " \n"))
        assertNull(recipe(title = PosterTitle.Text).drawing(name = null))
        assertEquals("A B", recipe(title = PosterTitle.Text).drawing(name = " A \n B")!!.text)
    }

    @Test
    fun `a poster with a logo, text or an image marked with a title carries the title`() {
        assertTrue(recipe().drawing()!!.titled)
        assertTrue(recipe(title = PosterTitle.Text).drawing()!!.titled)
        assertFalse(recipe(title = PosterTitle.None).drawing()!!.titled)
        val marked = PosterImage.picture(ArtworkPick.tmdb("/englishposter.jpg", "en")!!, ArtworkType.POSTER)!!
        assertTrue(recipe(marked, PosterTitle.None).drawing()!!.titled)
        assertEquals("https://image.tmdb.org/t/p/w500/englishposter.jpg", recipe(marked).drawing()!!.imageUrl)
    }

    // --- The geometry ---

    @Test
    fun `the image covers the card at every zoom and corner`() {
        for (picture in listOf(Size(1600f, 900f), Size(500f, 750f), Size(10f, 10f), Size(3000f, 100f))) {
            for (card in listOf(POSTER_CARD, WIDE_CARD)) for (zoom in listOf(100, 137, 200)) for (x in listOf(0, 333, 1000)) for (y in listOf(0, 1000)) {
                val box = recipe(zoom = zoom, x = x, y = y).imageBox(card, picture)
                assertTrue("$box", box.left <= SLACK && box.top <= SLACK && box.right >= card.width - SLACK && box.bottom >= card.height - SLACK)
                assertEquals(picture.width / picture.height, box.width / box.height, 0.01f * picture.width / picture.height)
            }
        }
        // The mockup's first poster: 266.7% wide, 83.3% of the card hidden on each side.
        val centred = recipe().imageBox(POSTER_CARD, Size(1600f, 900f))
        assertEquals(-83.3f, centred.left / POSTER_CARD.width * 100, 0.1f)
        assertEquals(0f, recipe(x = 0).imageBox(POSTER_CARD, Size(1600f, 900f)).left, SLACK)
        assertEquals(POSTER_CARD.width, recipe(x = 1000).imageBox(POSTER_CARD, Size(1600f, 900f)).right, SLACK)
    }

    @Test
    fun `the title is whole on the card wherever it is put and whatever its shape`() {
        for (shape in listOf(Size(500f, 200f), Size(5000f, 10f), Size(10f, 5000f), Size(1f, 1f))) {
            for (card in listOf(POSTER_CARD, WIDE_CARD)) for (size in listOf(20, 92)) for (x in listOf(0, 500, 1000)) for (y in listOf(0, 500, 1000)) {
                val poster = recipe(size = size, titleX = x, titleY = y)
                val box = poster.titleBox(card, poster.logoSize(card, shape))
                assertTrue("$box", box.left >= 0 && box.top >= 0 && box.right <= card.width + SLACK && box.bottom <= card.height + SLACK)
            }
        }
        val poster = recipe(size = 50, titleX = 500, titleY = 850)
        assertEquals(Rect(56f, 263.2f, 168f, 308f), poster.titleBox(POSTER_CARD, poster.logoSize(POSTER_CARD, Size(500f, 200f))))
    }

    @Test
    fun `the darkening follows the title, to the edge nearer to it`() {
        fun ramp(middle: Float, shade: PosterShade) = shadeRamp(shade, middle)!!.let { r ->
            listOf(r.clear, r.half, r.dark, r.halfAlpha, r.darkAlpha).map { Math.round(it * 100) }
        }
        // The mockup's two.
        assertEquals(listOf(41, 75, 100, 51, 68), ramp(0.85f, PosterShade.MEDIUM))
        assertEquals(listOf(57, 23, 0, 67, 90), ramp(0.13f, PosterShade.STRONG))
        assertNull(shadeRamp(PosterShade.OFF, 0.85f))
    }

    @Test
    fun `lines are as even as the places to break allow`() {
        fun lines(text: String, count: Int): List<String>? {
            val breaks = listOf(0) + text.indices.filter { it > 0 && text[it - 1] == ' ' } + text.length
            return balancedLines(text, breaks, FloatArray(text.length) { 1f }, count)
        }
        val text = "20,000 Leagues Under the Sea"
        assertEquals(listOf(text), lines(text, 1))
        assertEquals(listOf("20,000 Leagues", "Under the Sea"), lines(text, 2))
        assertEquals(listOf("20,000", "Leagues", "Under", "the Sea"), lines(text, 4))
        assertNull(lines("Sintel", 2))
        assertNull(lines("A B C", 4))
    }

    @Test
    fun `text is as wide as asked, or stops at two fifths of the height on up to four lines`() {
        val face = PosterText.typeface(context)
        fun fitted(name: String, card: Size, percent: Int) = PosterText.of(name, face).fitted(card, percent).size
        val sintel = fitted("Sintel", POSTER_CARD, 86)
        assertEquals(0.86f * POSTER_CARD.width, sintel.width, 1f)
        val long = fitted("20,000 Leagues Under the Sea", POSTER_CARD, 84)
        assertTrue("$long", long.height > 0.3f * POSTER_CARD.height)
        for (name in listOf("Sintel", "Up", "20,000 Leagues Under the Sea", "千と千尋の神隠し", "ملك الخواتم", "x".repeat(200), "a b ".repeat(50).trim())) {
            for (card in listOf(POSTER_CARD, WIDE_CARD)) for (percent in listOf(20, 92)) {
                val size = fitted(name, card, percent)
                assertTrue("$name $size", size.width <= card.width * percent / 100f + 1 && size.height <= card.height * 0.4f + 1)
            }
        }
    }

    // --- Drawn, through the loader ---

    private val broken = mutableMapOf<String, Exception>()
    private val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val failures = ArtworkPickFailureMemory()

    private val photoDir = File(context.filesDir, "my_photos")

    /** The backdrop: 160 x 90, its left half red, its right half blue. The logo: 40 x 20, green. Anything else: yellow. */
    private val loader = ImageLoader.Builder(context)
        .components {
            add(ArtworkPickFallbackInterceptor(failures))
            add(MadePosterFetcher.Factory(), Uri::class)
            add(posterPhotoMapper(photoDir))
            add(
                Fetcher.Factory<Uri> { data, _, _ ->
                    // A file is read by Coil itself.
                    if (data.scheme == "file") null else Fetcher {
                        val url = data.toString()
                        asked += url
                        broken[url]?.let { throw it }
                        val bitmap = when (url) {
                            BACKDROP -> Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888).apply {
                                eraseColor(Color.BLUE)
                                Canvas(this).run { clipRect(0, 0, 80, 90); drawColor(Color.RED) }
                            }
                            LOGO -> Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
                            else -> Bitmap.createBitmap(10, 15, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.YELLOW) }
                        }
                        ImageFetchResult(bitmap.asImage(), isSampled = false, DataSource.NETWORK)
                    }
                },
                Uri::class
            )
        }
        .memoryCache { MemoryCache.Builder().maxSizeBytes(1L shl 22).build() }
        .build()

    private fun load(address: String, next: String? = null): ImageResult = runBlocking {
        loader.execute(
            ImageRequest.Builder(context).data(address).memoryCacheKey(address).size(200, 300).allowHardware(false)
                .apply { extras[ArtworkPickFallback.KEY] = ArtworkPickFallback(next?.let { ArtworkPickFallback.Next(it, it) }) }
                .build()
        )
    }

    private fun drawn(poster: MadePoster, name: String? = "Sintel"): Bitmap =
        (load(poster.drawing(name)!!.address()) as SuccessResult).image.toBitmap()

    @Test
    fun `a poster is drawn from its image and its logo at their places, and kept in memory`() {
        val poster = recipe()
        val bitmap = drawn(poster)
        assertEquals(200 to 300, bitmap.width to bitmap.height)
        // Red and blue meet in the middle; the logo is 100 x 50 around 100, 255.
        assertEquals(Color.RED, bitmap.getPixel(90, 100))
        assertEquals(Color.BLUE, bitmap.getPixel(110, 100))
        assertEquals(Color.GREEN, bitmap.getPixel(55, 235))
        assertEquals(Color.GREEN, bitmap.getPixel(145, 275))
        assertEquals(Color.RED, bitmap.getPixel(45, 255))
        assertEquals(Color.RED, bitmap.getPixel(90, 225))
        assertEquals(setOf(BACKDROP, LOGO), asked.toSet())
        drawn(poster)
        assertEquals("the second one comes from memory", 2, asked.size)
        // Only the finished poster is kept.
        assertEquals(1, loader.memoryCache!!.keys.size)
    }

    @Test
    fun `a photo is drawn from its file, and one that is gone shows the next picture`() {
        val id = "landscape-1763000000000-0123abcd-4567-89ab-cdef-0123456789ab"
        val drawing = recipe(PosterImage.photo(id)!!, title = PosterTitle.None).drawing()!!
        assertFalse(drawing.address().contains(photoDir.path))
        assertEquals(drawing.made, MadePosterDrawing.parse(drawing.address())!!.made)
        val next = load(drawing.address(), next = "https://a.example/next.jpg") as SuccessResult
        assertEquals("no file: the next one, yellow", Color.YELLOW, next.image.toBitmap().getPixel(5, 5))

        photoDir.mkdirs()
        val photo = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        File(photoDir, "$id.jpg").outputStream().use { photo.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        val again = recipe(PosterImage.photo(id)!!, title = PosterTitle.None).drawing(order = 8)!!
        val pixel = (load(again.address()) as SuccessResult).image.toBitmap().getPixel(100, 150)
        assertTrue("$pixel", Color.blue(pixel) > 240 && Color.red(pixel) < 15)
        assertEquals("never asked of the network", listOf("https://a.example/next.jpg"), asked.toList())
    }

    @Test
    fun `the image slides to its corners`() {
        assertEquals(Color.RED, drawn(recipe(x = 0)).getPixel(199, 0))
        assertEquals(Color.BLUE, drawn(recipe(x = 1000)).getPixel(0, 299))
    }

    @Test
    fun `text, darkening and a colour are drawn without asking for a picture`() {
        val bitmap = drawn(recipe(PosterImage.colour(7)!!, PosterTitle.Text, size = 80, titleY = 500))
        val white = (0 until 300).flatMap { y -> (0 until 200).filter { x -> bitmap.getPixel(x, y) == Color.WHITE }.map { it to y } }
        assertTrue(white.isNotEmpty())
        assertTrue(white.all { (x, y) -> x in 18..182 && y in 90..210 })
        assertEquals(0xFF0B0B0B.toInt(), bitmap.getPixel(0, 0))
        val shaded = drawn(recipe(PosterImage.colour(6)!!, PosterTitle.Text, shade = PosterShade.STRONG))
        assertEquals(0x14 * 0.1f, Color.red(shaded.getPixel(199, 299)).toFloat(), 2f)
        assertEquals(0x5A.toFloat(), Color.red(shaded.getPixel(0, 0)).toFloat(), 3f)
        assertTrue(asked.isEmpty())
    }

    /** The other half, a hardware bitmap for a card, needs a device: Robolectric's copy of one stays in software. */
    @Test
    fun `a request that reads the pixels gets a bitmap it can read`() {
        assertEquals(Bitmap.Config.ARGB_8888, ((load(recipe().drawing()!!.address()) as SuccessResult).image as BitmapImage).bitmap.config)
    }

    @Test
    fun `when a part does not load the next picture shows, and a new save asks again`() {
        for (parts in listOf(listOf(BACKDROP), listOf(LOGO), listOf(BACKDROP, LOGO))) {
            broken.clear()
            parts.forEach { broken[it] = IOException("offline") }
            val address = recipe().drawing(order = 10L + parts.size)!!.address()
            assertEquals(PICK, (load(address, next = PICK) as SuccessResult).request.data)
            assertTrue(address in failures)
            assertTrue(load(address) is ErrorResult)
            failures.forget(address)
        }
        broken.clear()
        broken[LOGO] = HttpException(NetworkResponse(code = 404))
        val gone = recipe().drawing(order = 20)!!.address()
        load(gone, next = PICK)
        broken.clear()
        asked.clear()
        // Remembered: neither part is asked for again.
        load(gone, next = PICK)
        assertEquals(emptyList<String>(), asked - PICK)
        val saved = recipe().drawing(order = 21)!!.address()
        assertEquals(saved, (load(saved, next = PICK) as SuccessResult).request.data)
    }

    @Test
    fun `an address that is not ours to draw is an error, never a crash`() {
        assertTrue(load("nuvio-made://AAAA") is ErrorResult)
        assertEquals(PICK, (load("nuvio-made://AAAA", next = PICK) as SuccessResult).request.data)
    }

    private companion object {
        const val SLACK = 0.01f
        const val BACKDROP = "https://image.tmdb.org/t/p/w1280/citycitycity.jpg"
        const val LOGO = "https://image.tmdb.org/t/p/w500/logologologo.png"
        const val PICK = "https://image.tmdb.org/t/p/w500/pickpickpick.jpg"
        val POSTER_CARD = Size(224f, 336f)
        val WIDE_CARD = Size(456f, 256f)
        val backdrop = PosterImage.picture(ArtworkPick.tmdb("/citycitycity.jpg", null)!!, ArtworkType.BACKDROP)!!
        val logo = PosterTitle.logo(ArtworkPick.tmdb("/logologologo.png", "en")!!)!!
    }
}
