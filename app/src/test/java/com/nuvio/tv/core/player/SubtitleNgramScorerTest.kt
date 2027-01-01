package com.nuvio.tv.core.player

import com.ibm.icu.text.CharsetDetector
import com.ibm.icu.text.CharsetMatch
import com.nuvio.tv.core.player.SubtitleNgramScorer.Model
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

/** Spec 136 R2: the port's tables and scoring against ICU4J 78.3 itself (test classpath only). */
class SubtitleNgramScorerTest {

    @Test
    fun tablesAreIcusVerbatim() {
        // model, ICU class holding its ngrams, ICU class holding its byteMap
        val sources = listOf(
            Triple(Model.WINDOWS_1251, "CharsetRecog_windows_1251", "CharsetRecog_windows_1251"),
            Triple(Model.KOI8_R, "CharsetRecog_KOI8_R", "CharsetRecog_KOI8_R"),
            Triple(Model.ISO_8859_7, "CharsetRecog_8859_7_el", "CharsetRecog_8859_7"),
            Triple(Model.WINDOWS_1255, "CharsetRecog_8859_8_I_he", "CharsetRecog_8859_8"),
            Triple(Model.WINDOWS_1256, "CharsetRecog_windows_1256", "CharsetRecog_windows_1256"),
        )
        for ((model, ngramClass, mapClass) in sources) {
            assertArrayEquals(model.name, staticField(icuClass(ngramClass), "ngrams") as IntArray, model.ngrams)
            assertArrayEquals(model.name, staticField(icuClass(mapClass), "byteMap") as ByteArray, model.byteMap)
        }
        assertArrayEquals(Model.ISO_8859_7.ngrams, Model.WINDOWS_1253.ngrams)
    }

    @Test
    fun windows1253MapDiffersFromIso88597OnlyWhereTheCharsetsDo() {
        val iso = Model.ISO_8859_7.byteMap
        val win = Model.WINDOWS_1253.byteMap
        val differing = (0 until 256).filter { iso[it] != win[it] }
        assertEquals(listOf(0xA1, 0xA2, 0xB6), differing)
        assertEquals(0xDC.toByte(), win[0xA2]) // cp1253 Ά folds to ά, as ISO-8859-7's 0xB6 does
        assertEquals(0x20.toByte(), win[0xB6]) // cp1253 ¶
        assertEquals(0x20.toByte(), win[0xA1]) // cp1253 ΅
    }

    @Test
    fun icuParityOnSamplesOfEachScript() {
        val samples = listOf(
            "windows-1251" to "Что ты здесь делаешь? Мы должны уйти прямо сейчас. Я не знаю, что делать.",
            "KOI8-R" to "Что ты здесь делаешь? Мы должны уйти прямо сейчас. Я не знаю, что делать.",
            "ISO-8859-7" to "Άκουσέ με, Ελένη. Δεν έχουμε πολύ χρόνο. Το πλοίο φεύγει στις έξι.",
            "windows-1255" to "מה אתה עושה כאן? אנחנו חייבים ללכת עכשיו, לפני שהם חוזרים.",
            "windows-1256" to "ماذا تفعل هنا؟ يجب أن نذهب الآن، قبل أن يعودوا.",
            "windows-1252" to "Plain English with one café in it, and 'quotes'.",
        )
        for ((charset, text) in samples) assertIcuParity(charset, text.toByteArray(Charset.forName(charset)))
        // Over ICU's 8000-byte window, and a sample of nothing but apostrophes (every byte mapped to 0).
        val long = "Что ты здесь делаешь? ".repeat(500).toByteArray(Charset.forName("windows-1251"))
        assertTrue(long.size > 8000)
        assertIcuParity("long", long)
        assertIcuParity("apostrophes", "''''".toByteArray())
    }

    @Test
    fun highByteScoreIgnoresAsciiAroundTheText() {
        val cp1251 = Charset.forName("windows-1251")
        val bare = "Что ты здесь делаешь? Мы должны уйти прямо сейчас.".toByteArray(cp1251)
        val wrapped = ("Dialogue: 0,0:00:05.10,0:00:07.20,Default,,0,0,0,,{\\i1}" +
            "Что ты здесь делаешь? Мы должны уйти прямо сейчас.{\\i0} and some English words here").toByteArray(cp1251)
        val model = Model.WINDOWS_1251
        // ASCII letters next to the Cyrillic add a few edge trigrams, so allow a small difference.
        val bareScore = SubtitleNgramScorer.highByteScore(model, bare, 0, bare.size)
        val wrappedScore = SubtitleNgramScorer.highByteScore(model, wrapped, 0, wrapped.size)
        assertTrue("bare=$bareScore wrapped=$wrappedScore", bareScore > 0 && wrappedScore * 10 >= bareScore * 9)
        assertTrue(SubtitleNgramScorer.icuConfidence(model, wrapped, 0, wrapped.size) < SubtitleNgramScorer.icuConfidence(model, bare, 0, bare.size))
        assertEquals(0, SubtitleNgramScorer.highByteScore(model, "only ascii".toByteArray(), 0, 10))
    }

    @Test
    fun highByteScoreCountsMappedHighByteTrigramsExactly() {
        // « » (0xAB, 0xBB) map to space in ICU's cp1251 map, so they count as space, not as high bytes. Hand count
        // (and an independent Python port): 21 trigrams of the mapped stream hold a byte >= 0x80, 2 are table hits.
        val bytes = "Он сказал: «Да, это он». The end.".toByteArray(Charset.forName("windows-1251"))
        assertEquals(2 * 1000 / 21, SubtitleNgramScorer.highByteScore(Model.WINDOWS_1251, bytes, 0, bytes.size))
    }
}

private fun icuClass(name: String): Class<*> = Class.forName("com.ibm.icu.text.CharsetRecog_sbcs\$$name")

private fun staticField(cls: Class<*>, field: String): Any =
    cls.getDeclaredField(field).apply { isAccessible = true }.get(null)

/** ICU's own confidence from one recognizer, after detectAll() prepared the detector's input. */
private fun icuConfidence(recognizer: String, bytes: ByteArray): Int {
    val detector = CharsetDetector().setText(bytes)
    detector.detectAll()
    val cls = icuClass(recognizer)
    val instance = cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    val match = cls.getDeclaredMethod("match", CharsetDetector::class.java)
        .apply { isAccessible = true }.invoke(instance, detector) as CharsetMatch?
    return match?.confidence ?: 0
}

/** The ICU recognizer each model ports; windows-1253 has none (its map is KE's). */
private val icuRecognizers = mapOf(
    Model.WINDOWS_1251 to "CharsetRecog_windows_1251",
    Model.KOI8_R to "CharsetRecog_KOI8_R",
    Model.ISO_8859_7 to "CharsetRecog_8859_7_el",
    Model.WINDOWS_1255 to "CharsetRecog_8859_8_I_he",
    Model.WINDOWS_1256 to "CharsetRecog_windows_1256",
)

/** Port and ICU agree on [bytes] for every model ICU has (ICU reads at most the first 8000 bytes). */
internal fun assertIcuParity(label: String, bytes: ByteArray) {
    for ((model, recognizer) in icuRecognizers) {
        assertEquals(
            "$label ${model.name}",
            icuConfidence(recognizer, bytes),
            SubtitleNgramScorer.icuConfidence(model, bytes, 0, minOf(bytes.size, 8000)),
        )
    }
}
