package com.nuvio.tv.ui.theme

import android.app.Application
import android.graphics.Bitmap
import com.nuvio.tv.ui.runComposition
import androidx.tv.material3.Typography
import androidx.tv.material3.MaterialTheme
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.AppFont
import java.nio.ByteBuffer
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 192 D14: Urdu draws in the bundled Noto Nastaliq Urdu behind the app font; Latin keeps the app font. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// A plain Application: the manifest's Hilt application is not needed to measure text.
@Config(sdk = [34], application = Application::class)
class NastaliqTypeTest {

    private val measurer = TextMeasurer(
        createFontFamilyResolver(RuntimeEnvironment.getApplication()), Density(2f), LayoutDirection.Ltr,
    )

    @Test
    fun `Urdu text draws in Nastaliq at the role's weight, clamped to the font's 400 to 700`() {
        AppFont.entries.forEach { appFont ->
            val family = getFontFamily(appFont, nastaliq = true)
            WEIGHTS.forEach { weight ->
                assertEquals("$appFont $weight", pixels(URDU, nastaliqAlone(minOf(weight, 700))), pixels(URDU, style(family, weight)))
            }
        }
        // The weight reaches the Nastaliq axis (else every weight above would draw the same).
        listOf(400 to 500, 500 to 600, 600 to 700).forEach { (a, b) ->
            assertNotEquals("$a $b", pixels(URDU, nastaliqAlone(a)), pixels(URDU, nastaliqAlone(b)))
        }
    }

    @Test
    fun `Latin draws pixel for pixel as the plain app font family at every weight`() {
        AppFont.entries.forEach { appFont ->
            WEIGHTS.forEach { weight ->
                assertEquals(
                    "$appFont $weight",
                    pixels(LATIN, style(getFontFamily(appFont), weight)),
                    pixels(LATIN, style(getFontFamily(appFont, nastaliq = true), weight)),
                )
            }
        }
    }

    /** Spec 205: the files are variable, so a weight without its `wght` axis would draw as Regular. */
    @Test
    fun `every weight the app fonts list draws differently from the next, in Urdu's Latin too`() {
        AppFont.entries.forEach { appFont ->
            listOf(false, true).forEach { nastaliq ->
                WEIGHTS.zipWithNext().forEach { (a, b) ->
                    val family = getFontFamily(appFont, nastaliq)
                    assertNotEquals("$appFont nastaliq=$nastaliq $a $b", pixels(LATIN, style(family, a)), pixels(LATIN, style(family, b)))
                }
            }
        }
    }

    @Test
    fun `NuvioTheme gives Urdu the chained family in every type role and text token`() {
        val nastaliq = mutableStateOf(false)
        var typography: Typography? = null
        var tokens: NuvioTextStyleTokens? = null
        runComposition({
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                NuvioTheme(appFont = AppFont.INTER, nastaliq = nastaliq.value) {
                    typography = MaterialTheme.typography
                    tokens = NuvioTheme.textStyles
                }
            }
        }) {
            settle()
            assertFamilies(InterFamily, typography!!, tokens!!)
            nastaliq.value = true
            settle()
            assertFamilies(getFontFamily(AppFont.INTER, nastaliq = true), typography!!, tokens!!)
        }
    }

    /** Every role and token is in [family], but the monospace fingerprint (a hex string). */
    private fun assertFamilies(family: FontFamily, typography: Typography, tokens: NuvioTextStyleTokens) {
        fun styles(owner: Any): Map<String, TextStyle> = owner.javaClass.declaredFields
            .filter { it.type == TextStyle::class.java }
            .associate { field -> field.name to field.apply { isAccessible = true }.get(owner) as TextStyle }
        val roles = styles(typography)
        val textTokens = styles(tokens)
        // Every field read: tv-material's 15 roles, and each token (a new token is counted here, and checked).
        assertEquals(15, roles.size)
        assertEquals(68, textTokens.size)
        val all = roles + textTokens.filterKeys { it != "certFingerprint" }
        all.forEach { (name, style) -> assertEquals(name, family, style.fontFamily) }
    }

    @Test
    fun `the bundled Nastaliq has 1450 units per em, so it draws at 69 percent`() {
        val font = RuntimeEnvironment.getApplication().resources.openRawResource(R.font.noto_nastaliq_urdu).use { it.readBytes() }
        val bytes = ByteBuffer.wrap(font)
        val head = (0 until bytes.getShort(4).toInt()).map { 12 + 16 * it }
            .single { String(font, it, 4, Charsets.US_ASCII) == "head" }
        assertEquals(1450, bytes.getShort(bytes.getInt(head + 8) + 18).toInt())
    }

    @Test
    fun `equal fonts are one typeface cache key, and other languages keep the plain family`() {
        assertEquals(getFontFamily(AppFont.INTER, nastaliq = true), getFontFamily(AppFont.INTER, nastaliq = true))
        assertEquals(getFontFamily(AppFont.INTER, nastaliq = true).hashCode(), getFontFamily(AppFont.INTER, nastaliq = true).hashCode())
        assertNotEquals(getFontFamily(AppFont.INTER, nastaliq = true), getFontFamily(AppFont.DM_SANS, nastaliq = true))
        assertSame(InterFamily, getFontFamily(AppFont.INTER))
        assertSame(OpenSansFamily, getFontFamily(AppFont.OPEN_SANS, nastaliq = false))

        listOf("ur", "ur-PK", "ur-IN").forEach { assertTrue(it, Locale.forLanguageTag(it).drawsNastaliq()) }
        listOf("ar", "fa", "en", "hi").forEach { assertFalse(it, Locale.forLanguageTag(it).drawsNastaliq()) }
    }

    private fun style(family: FontFamily, weight: Int) = TextStyle(fontFamily = family, fontWeight = FontWeight(weight), fontSize = 14.sp)

    /** [text] drawn black on white, as a hash of its pixels: equal widths can still differ in weight (a faked bold). */
    private fun pixels(text: String, style: TextStyle): Int {
        val layout = measurer.measure(text, style)
        val bitmap = Bitmap.createBitmap(layout.size.width, layout.size.height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.WHITE)
        layout.multiParagraph.paint(Canvas(bitmap.asImageBitmap()), color = Color.Black)
        return IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }.contentHashCode()
    }

    private fun nastaliqAlone(weight: Int): TextStyle = TextStyle(
        fontFamily = FontFamily(
            Font(R.font.noto_nastaliq_urdu, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight))),
        ),
        fontWeight = FontWeight(weight),
        fontSize = 14.sp,
    )

    private companion object {
        // One word: a space is the app font's in the chain, so a phrase would measure apart from Nastaliq alone.
        const val URDU = "ترتیبات"
        const val LATIN = "Nuvio Inter 123"
        val WEIGHTS = listOf(400, 500, 600, 700, 800)
    }
}
