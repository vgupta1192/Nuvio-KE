package com.nuvio.tv.core.server

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.nuvio.tv.data.local.MyPhotoGroup
import com.nuvio.tv.data.local.MyPhotoKind
import fi.iki.elonen.NanoHTTPD.Response.Status
import java.io.ByteArrayOutputStream
import java.util.Random
import kotlin.io.encoding.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 212 S5 (H2, H10): the phone page and the server for the poster maker's one shape, with the real image codec. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class PosterPhotoUploadTest {

    private val token = "0123456789abcdef0123456789abcdef"
    private val pending = mutableListOf<PendingPhoto>()

    private fun server(kind: MyPhotoKind) = PhotoUploadServer(
        token = token,
        kinds = setOf(kind),
        pageHtml = { page(setOf(kind)) },
        isGalleryFull = { false },
        codec = AndroidPhotoCodec,
        onPending = { _, photo -> pending += photo },
        hostname = null,
        port = 0
    )

    private fun page(kinds: Set<MyPhotoKind>) = PhotoUploadWebPage.html(RuntimeEnvironment.getApplication(), kinds)

    private fun post(server: PhotoUploadServer, kind: String, body: ByteArray): Status {
        val response = server.serve(FakeUploadSession("/u/$token/photo", kind = kind, body = body))
        return response.status as Status
    }

    private fun jpeg(width: Int, height: Int, format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG, colour: (Int) -> Int): ByteArray {
        val bitmap = Bitmap.createBitmap(IntArray(width * height, colour), width, height, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().also { bitmap.compress(format, 95, it) }.toByteArray()
    }

    /** What no JPEG makes small: every pixel black or white at random. */
    private fun noise(width: Int, height: Int): ByteArray {
        val random = Random(1)
        return jpeg(width, height) { if (random.nextBoolean()) -1 else 0xFF000000.toInt() }
    }

    private fun encoded(jpeg: ByteArray, quality: Int): ByteArray = ByteArrayOutputStream().also {
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size).compress(Bitmap.CompressFormat.JPEG, quality, it)
    }.toByteArray()

    @Test
    fun `even pure noise is taken, and kept within what the store keeps`() {
        for (kind in MyPhotoKind.of(MyPhotoGroup.Poster)) {
            pending.clear()
            val sent = noise(kind.width, kind.height)
            assertTrue("${sent.size}", sent.size > MyPhotoGroup.Poster.maxBytes)
            assertEquals("$kind", Status.OK, post(server(kind), kind.prefix, sent))
            val kept = pending.single()
            assertEquals(kind, kept.kind)
            assertTrue("${kept.jpeg.size}", kept.jpeg.size <= MyPhotoGroup.Poster.maxBytes)
            assertEquals(PhotoBounds("image/jpeg", kind.width, kind.height), AndroidPhotoCodec.bounds(kept.jpeg))
        }
    }

    @Test
    fun `an easy photo keeps the first quality, and nothing after its picture`() {
        val kind = MyPhotoKind.Poster
        val plain = jpeg(kind.width, kind.height) { if (it % 2 == 0) -0x1 else -0x10101 }
        val withTail = plain + "GPS 43.6 -79.4".toByteArray()
        assertEquals(Status.OK, post(server(kind), kind.prefix, withTail))
        val kept = pending.single().jpeg
        assertFalse(String(kept, Charsets.ISO_8859_1).contains("GPS"))
        assertArrayEquals(encoded(plain, 85), kept)
    }

    @Test
    fun `a session of one shape takes no other shape, size, type or kind`() {
        val kind = MyPhotoKind.Poster
        val server = server(kind)
        val white = { _: Int -> -1 }
        val refused = mapOf(
            "wide" to (kind.prefix to jpeg(1280, 720, colour = white)),
            "one off" to (kind.prefix to jpeg(800, 1199, colour = white)),
            "a PNG" to (kind.prefix to jpeg(800, 1200, Bitmap.CompressFormat.PNG, white)),
            "cut short" to (kind.prefix to jpeg(800, 1200, colour = white).copyOf(300)),
            "not a picture" to (kind.prefix to ByteArray(500) { it.toByte() }),
            "the other shape's kind" to ("landscape" to jpeg(1280, 720, colour = white)),
            "an avatar" to ("avatar" to jpeg(512, 512, colour = white)),
        )
        for ((case, sent) in refused) assertEquals(case, Status.BAD_REQUEST, post(server, sent.first, sent.second))
        assertTrue(pending.isEmpty())
        // None of them holds the one place.
        assertEquals(Status.OK, post(server, kind.prefix, jpeg(800, 1200, colour = white)))
    }

    @Test
    fun `the codec refuses pixels that are not the kind's, and keeps the profile editor's quality`() {
        assertNull(AndroidPhotoCodec.reencodeJpeg(jpeg(800, 1199) { -1 }, MyPhotoKind.Poster))
        for (kind in MyPhotoKind.of(MyPhotoGroup.Profile)) {
            val sent = jpeg(kind.width, kind.height) { (it % 251) * 0x010307 or 0xFF000000.toInt() }
            assertArrayEquals("$kind", encoded(sent, 90), AndroidPhotoCodec.reencodeJpeg(sent, kind))
        }
    }

    @Test
    fun `the page of one shape asks nothing, and has its own words`() {
        for (kind in MyPhotoKind.of(MyPhotoGroup.Poster)) {
            val html = page(setOf(kind))
            assertFalse(html.contains("""class="seg""""))
            assertTrue(html.contains("'${kind.prefix}': { w: ${kind.width}, h: ${kind.height}, round: false, crop: 'Crop your photo' }"))
            assertTrue(html.contains("let kind = '${kind.prefix}';"))
            for (words in listOf("Background photo", "Press OK on the TV to use it.", "Send another")) assertTrue(words, html.contains(words))
            for (words in listOf("My photos", "Crop your avatar", "Add another")) assertFalse(words, html.contains(words))
        }
    }

    @Test
    fun `both pages carry the app's icon beside its name, whole and inside the page`() {
        for (kinds in listOf(setOf(MyPhotoKind.Poster), MyPhotoKind.of(MyPhotoGroup.Profile))) {
            val html = page(kinds)
            val brand = checkNotNull(Regex("""<div class="brand"><img src="data:image/webp;base64,([^"]+)" alt=""><span data-t="app"></span></div>""").find(html))
            val picture = Base64.decode(brand.groupValues[1])
            val icon = BitmapFactory.decodeByteArray(picture, 0, picture.size)
            assertEquals(100 to 100, icon.width to icon.height)
            assertFalse(html.contains("src=\"http"))
        }
    }

    @Test
    fun `the profile editor's page is as it was`() {
        val html = page(MyPhotoKind.of(MyPhotoGroup.Profile))
        assertTrue(html.contains("""<div class="seg"><button type="button" class="sel" data-kind="avatar" data-t="avatar"></button><button type="button" data-kind="background" data-t="background"></button></div>"""))
        assertTrue(html.contains("'avatar': { w: 512, h: 512, round: true, crop: 'Crop your avatar' }"))
        assertTrue(html.contains("'background': { w: 1920, h: 1080, round: false, crop: 'Crop your background' }"))
        for (words in listOf("Add to My photos", "Press OK on the TV to add it to My photos.", "Add another", "My photos is full: remove one first")) {
            assertTrue(words, html.contains(words))
        }
        assertFalse(html.contains("landscape"))
    }
}
