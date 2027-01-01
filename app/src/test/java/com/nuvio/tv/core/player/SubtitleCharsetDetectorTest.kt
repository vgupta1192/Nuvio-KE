package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.Normalizer

class SubtitleCharsetDetectorTest {

    private val hebrewText = """
        1
        00:00:02,027 --> 00:00:19,081
        <i>- :גאה להציג Extreme צוות -</i>

        2
        00:00:34,191 --> 00:00:40,192
        <i>תורגם וסונכרן משמיעה על-ידי
        iMri & thebarak</i>

        3
        00:00:40,193 --> 00:00:46,785
        <i>הגהה: אבי דניאלי
        GimLY סנכרון וליטוש על-ידי</i>

        46
        00:04:42,243 --> 00:04:45,387
        זוהן, החזרנו את
        !הפנטום. -לא
    """.trimIndent()

    @Test
    fun decodesHebrewWindows1255WithLanguageHint() {
        val win1255Charset = Charset.forName("windows-1255")
        val rawBytes = hebrewText.toByteArray(win1255Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "heb")
        assertTrue(decoded.contains("זוהן, החזרנו את"))
        assertTrue(decoded.contains("!הפנטום. -לא"))
        assertTrue(decoded.contains("Extreme צוות"))
    }

    @Test
    fun decodesHebrewWindows1255WithoutLanguageHintAutoDetection() {
        val win1255Charset = Charset.forName("windows-1255")
        val rawBytes = hebrewText.toByteArray(win1255Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = null)
        assertTrue("Expected decoded Hebrew text, but got: $decoded", decoded.contains("זוהן, החזרנו את"))
        assertTrue(decoded.contains("!הפנטום. -לא"))
    }

    @Test
    fun decodesUtf8WithBom() {
        val utf8Text = "שלום עולם! Hello world!"
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val rawBytes = bom + utf8Text.toByteArray(Charsets.UTF_8)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "heb")
        assertEquals(utf8Text, decoded)
    }

    @Test
    fun decodesUtf8WithoutBom() {
        val utf8Text = "1\n00:00:01,000 --> 00:00:04,000\nזוהן, החזרנו את הפנטום"
        val rawBytes = utf8Text.toByteArray(Charsets.UTF_8)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "heb")
        assertEquals(utf8Text, decoded)
    }

    private val arabicLine = "مرحبا كيف حالك اليوم\n"

    @Test
    fun aUtf8FileCutInsideACharacterStaysUtf8() {
        val whole = arabicLine.repeat(10).trimEnd()
        val cut = whole.toByteArray(Charsets.UTF_8).dropLast(1).toByteArray()

        for (hint in listOf("ara", null)) {
            assertEquals(whole.dropLast(1) + "\uFFFD", SubtitleCharsetDetector.decode(cut, languageHint = hint))
        }
    }

    @Test
    fun oneLatin1ByteDoesNotGarbleAUtf8File() {
        val lines = arabicLine.repeat(10)
        val bytes = "Traduit par Zo".toByteArray() + 0xEB.toByte() + "\n".toByteArray() + lines.toByteArray(Charsets.UTF_8)

        assertEquals("Traduit par Zo\uFFFD\n$lines", SubtitleCharsetDetector.decode(bytes, languageHint = "ara"))
    }

    @Test
    fun decodesArabicWindows1256WithLanguageHint() {
        val arabicText = "مرحبا بكم في نيو يورك"
        val win1256Charset = Charset.forName("windows-1256")
        val rawBytes = arabicText.toByteArray(win1256Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "ara")
        assertEquals(arabicText, decoded)
    }

    @Test
    fun decodesTurkishWindows1254WithLanguageHint() {
        val turkishText = "Merhaba dünya! Şöför ve ağaç."
        val win1254Charset = Charset.forName("windows-1254")
        val rawBytes = turkishText.toByteArray(win1254Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "tur")
        assertEquals(turkishText, decoded)
    }

    @Test
    fun decodesCyrillicWindows1251WithLanguageHint() {
        val russianText = "Привет мир! Это тестовые субтитры."
        val win1251Charset = Charset.forName("windows-1251")
        val rawBytes = russianText.toByteArray(win1251Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "rus")
        assertEquals(russianText, decoded)
    }

    @Test
    fun decodesGreekWindows1253WithLanguageHint() {
        val greekText = "Γεια σου κόσμε! Ελληνικοί υπότιτλοι."
        val win1253Charset = Charset.forName("windows-1253")
        val rawBytes = greekText.toByteArray(win1253Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "ell")
        assertEquals(greekText, decoded)
    }

    @Test
    fun decodesDoubleEncodedHebrewUtf8WithLanguageHint() {
        val gibberishLatin1Utf8Text = "46\n00:04:42,243 --> 00:04:45,387\næåäï, äçæøðå àú\n!äôðèåí. -ìà"
        val rawBytes = gibberishLatin1Utf8Text.toByteArray(Charsets.UTF_8)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "heb")
        assertTrue("Expected decoded Hebrew text, but got: $decoded", decoded.contains("זוהן, החזרנו את"))
        assertTrue(decoded.contains("!הפנטום. -לא"))
    }

    @Test
    fun decodesDoubleEncodedHebrewUtf8WithoutLanguageHint() {
        val gibberishLatin1Utf8Text = "46\n00:04:42,243 --> 00:04:45,387\næåäï, äçæøðå àú\n!äôðèåí. -ìà\n\n47\n00:04:46,652 --> 00:04:49,374\n,îä æàú àåîøú\n?äçæøðå àú äôðèåí"
        val rawBytes = gibberishLatin1Utf8Text.toByteArray(Charsets.UTF_8)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = null)
        assertTrue("Expected decoded Hebrew text, but got: $decoded", decoded.contains("זוהן, החזרנו את"))
    }

    // Double-encoding repair for the targets whose validity gates were dead until
    // 2026-08-27 (W3-C4): Turkish, Vietnamese and Central European. Fixtures are
    // built by reversing the pipeline: real text -> target-charset bytes -> read
    // back as windows-1252 (mojibake); the repair must undo exactly that.
    private fun doubleEncoded(text: String, realCharset: Charset): String =
        String(text.toByteArray(realCharset), Charset.forName("windows-1252"))

    private fun nfd(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD)

    private fun nfc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)

    @Test
    fun repairsDoubleEncodedTurkishUtf8WithLanguageHint() {
        val turkish = "Merhaba dünya! Müzik Şöför ve ağaç ışığı Göztepe"
        val mojibake = doubleEncoded(turkish, Charset.forName("windows-1254"))

        val repaired = SubtitleCharsetDetector.repairDoubleEncodedUtf8IfNeeded(mojibake, "tr")
        assertEquals(nfd(turkish), nfd(repaired))
    }

    @Test
    fun repairsDoubleEncodedVietnameseUtf8WithLanguageHint() {
        // The JVM's windows-1258 ENCODER '?'-substitutes Vietnamese that cp1258
        // only represents decomposed, so a String round-trip fixture is lossy.
        // Build the fixture from literal cp1258 bytes ("Đơn giàn ân êm ôm ù" —
        // every letter precomposed in cp1258); read back as windows-1252 = the
        // double-encoded mojibake a real file would carry.
        val cp1258Bytes = byteArrayOf(
            0xD0.toByte(), 0x6F, 0x6E, 0x20, 0x67, 0x69, 0xE0.toByte(), 0x6E, 0x20,
            0xE2.toByte(), 0x6E, 0x20, 0xEA.toByte(), 0x6D, 0x20, 0xF4.toByte(), 0x6D, 0x20, 0xF9.toByte()
        )
        val mojibake = String(cp1258Bytes, Charset.forName("windows-1252"))
        val expected = String(cp1258Bytes, Charset.forName("windows-1258"))

        val repaired = SubtitleCharsetDetector.repairDoubleEncodedUtf8IfNeeded(mojibake, "vie")
        assertEquals(nfd(expected), nfd(repaired))
        assertTrue(repaired != mojibake)
    }

    // W5-01 (Spec 87 T1): hint-less legacy CJK files over 4 KB. The detector samples a fixed
    // window that can end inside a double-byte character; that must not zero the CJK scores.
    // The window is anchored at the first non-ASCII byte, so spaces added after the first CJK
    // character slide the rest of the file past its end: one cue's worth of shifts puts the
    // end at every byte of a cue, mid-character included.
    private fun cjkSrt(line: String, shift: Int): String = buildString {
        var cue = 1
        while (length < 6000) {
            val text = if (cue == 1) line.take(1) + " ".repeat(shift) + line.drop(1) else line
            val second = (cue % 60).toString().padStart(2, '0')
            append(cue).append('\n')
            append("00:00:$second,000 --> 00:00:$second,500\n")
            append(text).append('\n').append(line).append('\n').append(line).append("\n\n")
            cue++
        }
    }

    private fun assertDecodesWithoutHintOver4Kb(charsetName: String, line: String) {
        val charset = Charset.forName(charsetName)
        val cueBytes = ("99\n00:00:39,000 --> 00:00:39,500\n" + "$line\n".repeat(3) + "\n").toByteArray(charset).size
        for (shift in 0 until cueBytes) {
            val srt = cjkSrt(line, shift)
            val bytes = srt.toByteArray(charset)
            assertTrue(bytes.size > 4096)
            assertEquals("$charsetName shift=$shift", srt, SubtitleCharsetDetector.decode(bytes))
        }
    }

    private val simplifiedLine = "我们今天晚上去看电影吧，你觉得怎么样？"
    private val traditionalLine = "我們今天晚上去看電影吧，你覺得怎麼樣"

    @Test
    fun decodesGbkOver4KbWithoutHint() = assertDecodesWithoutHintOver4Kb("GBK", simplifiedLine)

    @Test
    fun decodesBig5Over4KbWithoutHint() = assertDecodesWithoutHintOver4Kb("Big5", traditionalLine)

    @Test
    fun decodesShiftJisOver4KbWithoutHint() =
        assertDecodesWithoutHintOver4Kb("Shift_JIS", "今日はとても良い天気ですね。一緒に散歩しませんか？")

    @Test
    fun decodesEucKrOver4KbWithoutHint() =
        assertDecodesWithoutHintOver4Kb("EUC-KR", "오늘 밤에 영화 보러 갈래요? 정말 재미있을 거예요.")

    // The Chinese hint picks Big5 when the whole file decodes cleanly as Big5, else GB18030.
    @Test
    fun chineseHintDecodesGbkAsGb18030() {
        val srt = cjkSrt(simplifiedLine, 0)
        assertEquals(srt, SubtitleCharsetDetector.decode(srt.toByteArray(Charset.forName("GBK")), languageHint = "zh"))
    }

    @Test
    fun chineseHintDecodesBig5AsBig5() {
        val srt = cjkSrt(traditionalLine, 0)
        assertEquals(srt, SubtitleCharsetDetector.decode(srt.toByteArray(Charset.forName("Big5")), languageHint = "zh"))
    }

    @Test
    fun chineseHintKeepsBig5ForAFileCutMidCharacter() {
        val text = cjkSrt(traditionalLine, 0).trimEnd()
        val bytes = text.toByteArray(Charset.forName("Big5"))
        val decoded = SubtitleCharsetDetector.decode(bytes.copyOf(bytes.size - 1), languageHint = "zh")
        assertTrue("Expected Big5 text, got: ${decoded.takeLast(40)}", decoded.startsWith(text.dropLast(1)))
    }

    @Test
    fun repairsDoubleEncodedCentralEuropeanUtf8WithLanguageHint() {
        val polish = "Zażółć gęślą jaźń — Pchnąć w tę łódź jeża i ośm skrzyń"
        val mojibake = doubleEncoded(polish, Charset.forName("windows-1250"))

        val repaired = SubtitleCharsetDetector.repairDoubleEncodedUtf8IfNeeded(mojibake, "pol")
        assertEquals(nfd(polish), nfd(repaired))
    }

    // Spec 135 (issue #2): correct UTF-8 Vietnamese has letters windows-1252 cannot produce; the
    // double-encoding repair must leave it alone (it used to drop every such letter). The last line's
    // ì ò ã map to combining marks in windows-1258, which is what let the broken candidate win.
    private val vietnameseSrt = (1..20).joinToString("") {
        "$it\n00:00:0$it,000 --> 00:00:0$it,900\n" +
            "Nếu trong thời gian ngắn mà để chúng moi khoản bồi thường khổng lồ như vậy...\n" +
            "Cô đưa một chai nước cho con bé rồi.\n" +
            "Còn nhìn thấy đã có những gì?\n\n"
    }

    @Test
    fun correctVietnameseUtf8IsKeptForEveryHint() {
        for (hint in listOf("vie", "vi", "eng", null)) {
            val bytes = vietnameseSrt.toByteArray(Charsets.UTF_8)
            assertEquals("hint=$hint", vietnameseSrt, SubtitleCharsetDetector.decode(bytes, languageHint = hint))
            val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + bytes
            assertEquals("bom hint=$hint", vietnameseSrt, SubtitleCharsetDetector.decode(bom, languageHint = hint))
            assertEquals(
                "repair hint=$hint",
                vietnameseSrt,
                SubtitleCharsetDetector.repairDoubleEncodedUtf8IfNeeded(vietnameseSrt, hint)
            )
        }
    }

    // Upstream NuvioTV 2497f2b74 + 53ca8f503 regression suite (Spec 134), ported verbatim.
    @Test
    fun decodesPortugueseWindows1252WithLanguageHint() {
        val ptText = "Eles não têm medo de nada. Não vamos desistir, eles estão lá. Você não sabe o que eles têm."
        val win1252Charset = Charset.forName("windows-1252")
        val rawBytes = ptText.toByteArray(win1252Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "por")
        assertEquals(ptText, decoded)
    }

    @Test
    fun decodesPortugueseWindows1252WithoutLanguageHint() {
        val ptText = "Eles não têm medo de nada. Não vamos desistir, eles estão lá. Você não sabe o que eles têm."
        val win1252Charset = Charset.forName("windows-1252")
        val rawBytes = ptText.toByteArray(win1252Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = null)
        assertEquals(ptText, decoded)
    }

    @Test
    fun decodesPortugueseUtf8WithoutDistortion() {
        val ptText = "Eles não têm medo de nada. Não vamos desistir, eles estão lá. Você não sabe o que eles têm."
        val rawBytes = ptText.toByteArray(Charsets.UTF_8)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "por")
        assertEquals(ptText, decoded)
    }

    @Test
    fun preservesTranslatedRomanianUtf8SubtitlesWithRussianLanguageHint() {
        val roText = "Când ajunge la gară, își dă seama că a uitat pâinea și apa în mașină. În sfârșit, pleacă spre casă."
        val rawBytes = roText.toByteArray(Charsets.UTF_8)

        // Simulates issue #3315: Subtitle was translated from Russian to Romanian, but player track language metadata is still "rus"
        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "rus")
        assertEquals(roText, decoded)
    }

    @Test
    fun decodesSpanishWindows1252WithoutLanguageHint() {
        val esText = "¿Cómo estás? ¡Muy bien, señor! Canción y corazón."
        val win1252Charset = Charset.forName("windows-1252")
        val rawBytes = esText.toByteArray(win1252Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = null)
        assertEquals(esText, decoded)
    }

    @Test
    fun decodesFrenchWindows1252WithoutLanguageHint() {
        val frText = "Bonjour le monde! Ça va très bien, où sont les élèves? À bientôt!"
        val win1252Charset = Charset.forName("windows-1252")
        val rawBytes = frText.toByteArray(win1252Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = null)
        assertEquals(frText, decoded)
    }

    @Test
    fun decodesGermanWindows1252WithoutLanguageHint() {
        val deText = "Guten Tag! Über den Wolken müssen Äpfel und Öfen schön sein."
        val win1252Charset = Charset.forName("windows-1252")
        val rawBytes = deText.toByteArray(win1252Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = null)
        assertEquals(deText, decoded)
    }

    @Test
    fun decodesItalianWindows1252WithoutLanguageHint() {
        val itText = "Ciao a tutti! Perché così è la città e più avanti c'è un caffè."
        val win1252Charset = Charset.forName("windows-1252")
        val rawBytes = itText.toByteArray(win1252Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = null)
        assertEquals(itText, decoded)
    }

    @Test
    fun decodesPolishWindows1250WithLanguageHint() {
        val plText = "Cześć świecie! Zażółć gęślą jaźń. Dzień dobry!"
        val win1250Charset = Charset.forName("windows-1250")
        val rawBytes = plText.toByteArray(win1250Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "pol")
        assertEquals(plText, decoded)
    }

    @Test
    fun decodesCzechWindows1250WithLanguageHint() {
        val csText = "Příliš žluťoučký kůň úpěl ďábelské ódy. Dobrý den!"
        val win1250Charset = Charset.forName("windows-1250")
        val rawBytes = csText.toByteArray(win1250Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "ces")
        assertEquals(csText, decoded)
    }

    @Test
    fun decodesHungarianWindows1250WithLanguageHint() {
        val huText = "Jó napot kívánok! Árvíztűrő tükörfúrógép."
        val win1250Charset = Charset.forName("windows-1250")
        val rawBytes = huText.toByteArray(win1250Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "hun")
        assertEquals(huText, decoded)
    }

    @Test
    fun decodesRomanianWindows1250WithLanguageHint() {
        val roText = "Bună ziua! Vă mulţumesc frumos pentru ajutor."
        val win1250Charset = Charset.forName("windows-1250")
        val rawBytes = roText.toByteArray(win1250Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "ron")
        assertEquals(roText, decoded)
    }

    @Test
    fun decodesThaiWindows874WithLanguageHint() {
        val thText = "สวัสดีครับ ยินดีต้อนรับสู่ประเทศไทย"
        val win874Charset = Charset.forName("windows-874")
        val rawBytes = thText.toByteArray(win874Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "tha")
        assertEquals(thText, decoded)
    }

    @Test
    fun decodesThaiWindows874WithoutLanguageHintAutoDetection() {
        val thText = "สวัสดีครับ ยินดีต้อนรับสู่ประเทศไทย ทดสอบภาษาไทย"
        val win874Charset = Charset.forName("windows-874")
        val rawBytes = thText.toByteArray(win874Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = null)
        assertEquals(thText, decoded)
    }

    @Test
    fun decodesVietnameseWindows1258WithLanguageHint() {
        val viText = "Xin chào bạn! Tôi là người Việt Nam."
        val win1258Charset = Charset.forName("windows-1258")
        val rawBytes = byteArrayOf(
            0x58, 0x69, 0x6e, 0x20, 0x63, 0x68, 0xe0.toByte(), 0x6f, 0x21, 0x20,
            0x54, 0xf4.toByte(), 0x69, 0x20, 0x79, 0xea.toByte(), 0x75, 0x20,
            0x56, 0x69, 0xec.toByte(), 0x74, 0x20, 0x4e, 0x61, 0x6d, 0x2e
        )

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "vie")
        assertEquals("Xin chào! Tôi yêu Vít Nam.", decoded)
    }

    @Test
    fun decodesJapaneseShiftJisWithLanguageHint() {
        val jaText = "こんにちは、世界！日本語の字幕テストです。"
        val shiftJisCharset = Charset.forName("Shift_JIS")
        val rawBytes = jaText.toByteArray(shiftJisCharset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "jpn")
        assertEquals(jaText, decoded)
    }

    @Test
    fun decodesJapaneseShiftJisWithoutLanguageHintAutoDetection() {
        val jaText = "こんにちは、世界！日本語の字幕テストです。"
        val shiftJisCharset = Charset.forName("Shift_JIS")
        val rawBytes = jaText.toByteArray(shiftJisCharset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = null)
        assertEquals(jaText, decoded)
    }

    @Test
    fun decodesKoreanEucKrWithLanguageHint() {
        val koText = "안녕하세요 세상! 한국어 자막 테스트입니다."
        val eucKrCharset = Charset.forName("EUC-KR")
        val rawBytes = koText.toByteArray(eucKrCharset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "kor")
        assertEquals(koText, decoded)
    }

    @Test
    fun decodesKoreanEucKrWithoutLanguageHintAutoDetection() {
        val koText = "안녕하세요 세상! 한국어 자막 테스트입니다."
        val eucKrCharset = Charset.forName("EUC-KR")
        val rawBytes = koText.toByteArray(eucKrCharset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = null)
        assertEquals(koText, decoded)
    }

    @Test
    fun decodesChineseTraditionalBig5WithLanguageHint() {
        val zhText = "繁體中文測試字幕，你好世界！"
        val big5Charset = Charset.forName("Big5")
        val rawBytes = zhText.toByteArray(big5Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "zh-tw")
        assertEquals(zhText, decoded)
    }

    @Test
    fun decodesChineseSimplifiedGb18030WithLanguageHint() {
        val zhText = "简体中文测试字幕，你好世界！"
        val gb18030Charset = Charset.forName("GB18030")
        val rawBytes = zhText.toByteArray(gb18030Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = "zh-cn")
        assertEquals(zhText, decoded)
    }

    @Test
    fun decodesRussianWindows1251WithoutLanguageHintAutoDetection() {
        val ruText = "Привет мир! Это проверка автоматического определения кодировки."
        val win1251Charset = Charset.forName("windows-1251")
        val rawBytes = ruText.toByteArray(win1251Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = null)
        assertEquals(ruText, decoded)
    }

    @Test
    fun decodesGreekWindows1253WithoutLanguageHintAutoDetection() {
        val elText = "Γεια σας φίλοι μου! Αυτή είναι μια δοκιμή ελληνικών υποτίτλων."
        val win1253Charset = Charset.forName("windows-1253")
        val rawBytes = elText.toByteArray(win1253Charset)

        val decoded = SubtitleCharsetDetector.decode(rawBytes, languageHint = null)
        assertEquals(elText, decoded)
    }

    // Spec 134 (KE): gates added while reconciling upstream's Hebrew-only repair with KE's
    // per-charset repair (W3-C4). Long files: the old no-hint Hebrew fallback needed 15+ accents.
    private val longPortuguese = List(4) {
        "Eles não têm medo de nada. Não vamos desistir, eles estão lá. Você não sabe o que eles têm."
    }.joinToString("\n")

    @Test
    fun keepsLongPortugueseUtf8WithoutHint() {
        assertEquals(longPortuguese, SubtitleCharsetDetector.decode(longPortuguese.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun decodesLongPortugueseWindows1252WithoutHint() {
        val bytes = longPortuguese.toByteArray(Charset.forName("windows-1252"))
        assertEquals(longPortuguese, SubtitleCharsetDetector.decode(bytes))
    }

    @Test
    fun keepsRomanianWithOnlyWindows1252LettersUnderRussianHint() {
        // Every letter is windows-1252-encodable, so only the word-density gate stops a Cyrillic re-decode.
        val roText = "Când vine mâine în câmp, câinele râde în vânt la pâine. Îmi place în câmp."
        assertEquals(roText, SubtitleCharsetDetector.repairDoubleEncodedUtf8IfNeeded(roText, "rus"))
    }

    @Test
    fun decodesThaiDialogueWindows874WithoutHint() {
        // Spec 134: the early Thai check is gated so GBK/Big5 keep decoding (Spec 87 tests); real Thai still passes it.
        val thText = "1\n00:00:01,000 --> 00:00:03,000\nผมไม่รู้ว่าเขาจะมาหรือเปล่า แต่เราต้องรอที่นี่ก่อนนะครับ\n\n" +
            "2\n00:00:04,000 --> 00:00:06,000\nกรุณาอย่าทำแบบนั้นอีก ฉันขอร้องล่ะ แม่บอกให้กลับบ้านก่อนมืด\n"
        val rawBytes = thText.toByteArray(Charset.forName("windows-874"))
        assertEquals(thText, SubtitleCharsetDetector.decode(rawBytes))
    }

    @Test
    fun decodesRussianWindows1251MislabelledEnglish() {
        // Spec 134 D3: an "eng" tag does not force cp1252, so detection still finds Cyrillic.
        val ruText = "Привет мир! Это проверка автоматического определения кодировки."
        val rawBytes = ruText.toByteArray(Charset.forName("windows-1251"))
        assertEquals(ruText, SubtitleCharsetDetector.decode(rawBytes, languageHint = "eng"))
    }

    @Test
    fun repairsCzechMojibakeDespiteWindows1252UndefinedBytes() {
        // ť (cp1250 0x9D) is undefined in windows-1252 and reads back as U+FFFD; the rest still repairs.
        val czech = "Příliš žluťoučký kůň úpěl ďábelské ódy. Dobrý den, přátelé!"
        val mojibake = doubleEncoded(czech, Charset.forName("windows-1250"))
        assertTrue(mojibake.contains('\uFFFD'))

        val repaired = SubtitleCharsetDetector.repairDoubleEncodedUtf8IfNeeded(mojibake, "ces")
        assertTrue("got: $repaired", repaired.contains("Příliš") && repaired.contains("kůň úpěl ďábelské"))
    }

    // Spec 134 red-team round 1 (D5): hint-less paragraphs per language, with the letters that broke the
    // ported detector (Portuguese õ, Italian ò, French œ/ï, Hebrew … and RLM).
    private val paragraphs = listOf(
        "windows-1252" to "Eles não têm informações sobre as eleições. As soluções são difíceis, mas não impossíveis. Você põe a mão no coração e diz que as opções acabaram? Não, ainda há milhões de razões.",
        "windows-1252" to "Però non è così facile. Può darsi che lui sia già partito, ma io non lo so. Perché non me l'hai detto prima? Farò quello che posso, però tu devi aiutarmi.",
        "windows-1252" to "Mon cœur est brisé, ma sœur. Où étais-tu hier soir? Je t'ai cherchée partout, même à l'hôpital. C'est très naïf de croire qu'il reviendra.",
        "windows-1252" to "Über den Wolken muss die Freiheit wohl grenzenlos sein. Können Sie mir bitte helfen? Ich weiß nicht, was ich tun soll.",
        "windows-1250" to "Zażółć gęślą jaźń. Proszę, nie rób tego więcej. Dzień dobry, czy możesz mi pomóc? Wszystko będzie dobrze, obiecuję.",
        "windows-1250" to "Příliš žluťoučký kůň úpěl ďábelské ódy. Děkuji vám, že jste přišli. Nevím, co mám dělat, ale musíme jít.",
        "windows-1254" to "Ne yapıyorsun burada? Şimdi gitmemiz gerekiyor. Ağaçların altında oturup konuşalım. Işığı kapat lütfen.",
        "windows-1251" to "Что ты здесь делаешь? Мы должны уйти прямо сейчас. Я не знаю, что делать. Спасибо тебе за помощь, друг.",
        "windows-1253" to "Τι κάνεις εδώ; Πρέπει να φύγουμε αμέσως. Δεν ξέρω τι να κάνω. Ευχαριστώ για τη βοήθεια, φίλε μου.",
        "windows-1255" to "מה אתה עושה כאן? אנחנו חייבים ללכת עכשיו. אני לא יודע מה לעשות… תודה על העזרה, חבר.\u200F זה מאוד מסוכן – אבל אין לנו ברירה.",
        "windows-1256" to "ماذا تفعل هنا؟ يجب أن نذهب الآن. لا أعرف ماذا أفعل. شكرا لك على المساعدة يا صديقي.",
    )

    @Test
    fun decodesHintlessParagraphsInEachLegacyCharset() {
        for ((charsetName, text) in paragraphs) {
            val bytes = text.toByteArray(Charset.forName(charsetName))
            assertEquals(charsetName, text, SubtitleCharsetDetector.decode(bytes))
        }
    }

    @Test
    fun decodesHintlessVietnameseWindows1258() {
        // Literal cp1258 bytes for "Người Việt đi đâu? Tôi không biết.": cp1258 spells toned letters as
        // base + combining mark (CC grave, F2 dot below, EC acute), with ư FD, ơ F5, đ F0.
        val cp1258Bytes = byteArrayOf(
            0x4E, 0x67, 0xFD.toByte(), 0xF5.toByte(), 0xCC.toByte(), 0x69, 0x20, 0x56, 0x69, 0xEA.toByte(), 0xF2.toByte(), 0x74, 0x20,
            0xF0.toByte(), 0x69, 0x20, 0xF0.toByte(), 0xE2.toByte(), 0x75, 0x3F, 0x20, 0x54, 0xF4.toByte(), 0x69, 0x20, 0x6B, 0x68,
            0xF4.toByte(), 0x6E, 0x67, 0x20, 0x62, 0x69, 0xEA.toByte(), 0xEC.toByte(), 0x74, 0x2E
        )
        val expected = String(cp1258Bytes, Charset.forName("windows-1258"))
        assertEquals(nfd(expected), nfd(SubtitleCharsetDetector.decode(cp1258Bytes)))
    }

    @Test
    fun decodesHintlessLegacyAssDialogueLines() {
        // NuvioAssMatroskaExtractor decodes each event alone and without a hint; ASS field and tag letters
        // must not pull a non-Latin line into cp1252.
        val hebrew = "0,0,Default,,0,0,0,,{\\i1}מה קורה כאן?{\\i0}"
        val russian = "Dialogue: 0,0:00:05.10,0:00:07.20,Default,,0,0,0,,{\\i1}Что ты здесь делаешь?{\\i0}"
        assertEquals(hebrew, SubtitleCharsetDetector.decode(hebrew.toByteArray(Charset.forName("windows-1255"))))
        assertEquals(russian, SubtitleCharsetDetector.decode(russian.toByteArray(Charset.forName("windows-1251"))))
    }

    private val nameHeavySimplified = "嗯，琪琪，你看见婷婷和萱萱了吗？呃，昊天说鑫鑫在楼下等我们。喔，好吧，我们快走。"
    private val nameHeavyTraditional = "嗯，琪琪，你看見婷婷和萱萱了嗎？呃，昊天說鑫鑫在樓下等我們。喔，好吧，我們快走。"

    @Test
    fun decodesNameHeavyChineseWithoutHint() {
        val gbk = cjkSrt(nameHeavySimplified, 0)
        assertEquals(gbk, SubtitleCharsetDetector.decode(gbk.toByteArray(Charset.forName("GBK"))))
        val big5 = cjkSrt(nameHeavyTraditional, 0)
        assertEquals(big5, SubtitleCharsetDetector.decode(big5.toByteArray(Charset.forName("Big5"))))
    }

    @Test
    fun thaiGateAdmitsThaiAndRejectsChinese() {
        fun gate(bytes: ByteArray): Boolean {
            val nonAscii = bytes.count { it < 0 }
            return SubtitleCharsetDetector.isThaiNotChinese(bytes, 0, bytes.size, nonAscii)
        }
        val thai = "ผมไม่รู้ว่าเขาจะมาหรือเปล่า แต่เราต้องรอที่นี่ก่อนนะครับ กรุณาอย่าทำแบบนั้นอีก ฉันขอร้องล่ะ"
        assertTrue(gate(thai.toByteArray(Charset.forName("windows-874"))))
        assertTrue(!gate(nameHeavySimplified.toByteArray(Charset.forName("GBK"))))
        assertTrue(!gate(nameHeavyTraditional.toByteArray(Charset.forName("Big5"))))
        assertTrue(!gate(simplifiedLine.toByteArray(Charset.forName("GBK"))))
    }

    @Test
    fun traditionalHintFallsBackToGb18030ForGbkBytes() {
        val srt = cjkSrt(simplifiedLine, 0)
        assertEquals(srt, SubtitleCharsetDetector.decode(srt.toByteArray(Charset.forName("GBK")), languageHint = "zh-tw"))
    }

    @Test
    fun brazilianPortugueseHintDecodesWindows1252() {
        val bytes = paragraphs[0].second.toByteArray(Charset.forName("windows-1252"))
        assertEquals(paragraphs[0].second, SubtitleCharsetDetector.decode(bytes, languageHint = "pob"))
    }

    @Test
    fun persianAndUrduHintsUseWindows1256AndItsRepair() {
        // Spec 136 item 6: fas/per/fa/persian and urd/ur/urdu map to cp1256, also the double-encoding repair target.
        // The short line decodes wrong without a hint (fa-short), so only the mapping can get it right.
        val line = committedCases().single { it.id == "fa-short" }.text
        val cp1256 = Charset.forName("windows-1256")
        for (hint in listOf("fas", "per", "fa", "persian", "urd", "ur", "urdu")) {
            assertEquals(hint, line, SubtitleCharsetDetector.decode(line.toByteArray(cp1256), languageHint = hint))
            // Correct UTF-8 Persian is left alone (no letter of it comes out of a cp1252 read).
            assertEquals(hint, line, SubtitleCharsetDetector.decode(line.toByteArray(Charsets.UTF_8), languageHint = hint))
        }
        // Double-encoded: the cp1256 bytes were read as cp1252 and saved as UTF-8. cp1252 has no character at
        // 0x81 پ, 0x8D چ, 0x8F, 0x90 گ, 0x9D ZWNJ: the reader stored U+FFFD for them, and the repair re-encodes
        // through cp1252, so they cannot come back. The rest is restored; those letters become the encoder's
        // substitute ('?' on the JVM, 0x1A on Android, a box on screen). Known limit, Spec 136 R3.
        val persian = committedCases().single { it.id == "fa-para" }.text
        val bytes = persian.toByteArray(cp1256)
        val mojibake = String(bytes, Charset.forName("windows-1252"))
        val lost = setOf(0x81, 0x8D, 0x8F, 0x90, 0x9D)
        val expected = String(ByteArray(bytes.size) { i -> if ((bytes[i].toInt() and 0xFF) in lost) '?'.code.toByte() else bytes[i] }, cp1256)
        assertEquals(expected, SubtitleCharsetDetector.repairDoubleEncodedUtf8IfNeeded(mojibake, "fas"))
        assertEquals(mojibake, SubtitleCharsetDetector.repairDoubleEncodedUtf8IfNeeded(mojibake, "und"))
    }

    @Test
    fun keepsCorrectUtf8VietnameseUnderVietnameseHint() {
        // Spec 135 / GitHub #2: the W3-C4 repair re-encoded correct Vietnamese as cp1252 (losing ộ ơ đ ư) and
        // decoded it as cp1258; D2 guard (a) must leave it alone, NFC and NFD alike.
        val vi = "Xin chào, tôi là người Việt Nam. Anh có khỏe không? Chúng ta phải đi ngay bây giờ. Cảm ơn bạn rất nhiều."
        for (text in listOf(vi, nfd(vi))) {
            assertEquals(text, SubtitleCharsetDetector.repairDoubleEncodedUtf8IfNeeded(text, "vie"))
            assertEquals(text, SubtitleCharsetDetector.decode(text.toByteArray(Charsets.UTF_8), languageHint = "vie"))
        }
    }

    @Test
    fun noHintHebrewRepairNeedsABlankHint() {
        // D2 guard (c), as upstream: double-encoded Hebrew under an unmapped tag is left alone.
        val mojibake = doubleEncoded(paragraphs[9].second.replace("\u200F", ""), Charset.forName("windows-1255"))
        assertEquals(mojibake, SubtitleCharsetDetector.repairDoubleEncodedUtf8IfNeeded(mojibake, "und"))
        assertTrue(SubtitleCharsetDetector.repairDoubleEncodedUtf8IfNeeded(mojibake, null).contains("אנחנו חייבים"))
    }

    // Spec 136 R1: the charset corpus and its pass matrix. Committed rows live in
    // src/test/resources/subtitle-charset/cases.txt; OPUS OpenSubtitles excerpts stay local (gitignored opus/,
    // no open licence) and add rows only where present. Format and workflow: subtitle-charset/README.md.
    private data class CorpusCase(val id: String, val charset: String, val kind: String, val hint: String?, val text: String)

    private fun corpusResource(path: String): String? =
        javaClass.classLoader?.getResource("subtitle-charset/$path")?.readText()

    private fun committedCases(): List<CorpusCase> {
        val raw = corpusResource("cases.txt") ?: error("subtitle-charset/cases.txt missing")
        return raw.split(Regex("(?m)^(?=#case )")).filter { it.isNotBlank() }.map { block ->
            val header = block.substringBefore('\n')
            val meta = header.removePrefix("#case ").split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
            val text = block.substringAfter('\n').trimEnd('\n')
                .replace(Regex("\\\\u([0-9A-Fa-f]{4})")) { it.groupValues[1].toInt(16).toChar().toString() }
            CorpusCase(meta.getValue("id"), meta.getValue("charset"), meta.getValue("kind"), meta["hint"], text)
        }
    }

    private val opusCharsets = listOf(
        "ru" to "windows-1251", "uk" to "windows-1251", "bg" to "windows-1251", "sr" to "windows-1251",
        "mk" to "windows-1251", "el" to "windows-1253", "he" to "windows-1255", "ar" to "windows-1256",
        "fa" to "windows-1256",
    )

    /** Per language: one SRT of 80 two-line cues, then 20 chunks of 8 consecutive lines (real-chunk). */
    private fun opusCases(): List<CorpusCase> = opusCharsets.flatMap { (lang, charsetName) ->
        val raw = corpusResource("opus/$lang.txt") ?: return@flatMap emptyList()
        // Every charset a row of this language is encoded in (ru also feeds the KOI8-R SRT copy).
        val charsets = listOf(charsetName).plus(if (lang == "ru") listOf("KOI8-R") else emptyList()).map(Charset::forName)
        // Legacy Persian files spell ye as Arabic ي (cp1256 0xED); Persian ی (U+06CC) has no cp1256 byte.
        val lines = raw.lines().map { if (lang == "fa") it.replace('\u06CC', '\u064A') else it }
            .filter { line -> line.isNotBlank() && charsets.all { encodeStrictly(line, it) != null } }
        val srtLines = lines.take(160)
        val srt = srtLines.chunked(2).mapIndexed { i, cue ->
            val start = "00:%02d:%02d,000".format(i * 3 / 60, i * 3 % 60)
            val end = "00:%02d:%02d,500".format((i * 3 + 2) / 60, (i * 3 + 2) % 60)
            "${i + 1}\n$start --> $end\n${cue.joinToString("\n")}"
        }.joinToString("\n\n")
        val chunks = lines.drop(160).chunked(8).take(20).mapIndexed { i, chunk ->
            CorpusCase("opus-$lang-c%02d".format(i), charsetName, "real-chunk", null, chunk.joinToString("\n"))
        }
        val koi8 = if (lang == "ru") listOf(CorpusCase("opus-ru-koi8-srt", "KOI8-R", "real-srt", null, srt)) else emptyList()
        listOf(CorpusCase("opus-$lang-srt", charsetName, "real-srt", null, srt)) + koi8 + chunks
    }

    private fun encodeStrictly(text: String, charset: Charset): ByteArray? = try {
        val buffer = charset.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(text))
        ByteArray(buffer.remaining()).also { buffer.get(it) }
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }

    /**
     * Vietnamese as a legacy cp1258 file spells it: a letter cp1258 has precomposed stays precomposed
     * (â ê ô ă ơ ư, and toned á à é ...), any remaining tone mark follows as a combining byte (ộ = ô + 0xF2).
     * The JVM encoder alone turns ộ ở ... into '?'.
     */
    private fun encodeCp1258(text: String): ByteArray {
        val cp1258 = Charset.forName("windows-1258")
        val encoder = cp1258.newEncoder()
        val out = ByteArrayOutputStream()
        val decomposed = nfd(text)
        var i = 0
        while (i < decomposed.length) {
            var base = decomposed[i++].toString()
            val tones = StringBuilder()
            while (i < decomposed.length && Character.getType(decomposed[i]) == Character.NON_SPACING_MARK.toInt()) {
                val composed = nfc(base + decomposed[i])
                if (composed.length == 1 && encoder.canEncode(composed)) base = composed else tones.append(decomposed[i])
                i++
            }
            out.write(encodeStrictly(base + tones, cp1258) ?: error("not cp1258: ${base + tones}"))
        }
        return out.toByteArray()
    }

    private data class CorpusResult(val case: CorpusCase, val pass: Boolean, val detected: String, val scores: String)

    private fun evaluate(case: CorpusCase): CorpusResult {
        val (bytes, expected) = when (case.charset) {
            "UTF-8" -> case.text.toByteArray(Charsets.UTF_8) to case.text
            "UTF-8-NFD" -> nfd(case.text).toByteArray(Charsets.UTF_8) to nfd(case.text)
            "windows-1258" -> encodeCp1258(case.text) to case.text
            else -> (encodeStrictly(case.text, Charset.forName(case.charset))
                ?: error("${case.id}: text not encodable in ${case.charset}")) to case.text
        }
        if (case.kind == "paragraph") assertTrue("${case.id}: paragraph under 300 bytes", bytes.size >= 300)
        assertIcuParity(case.id, bytes)
        val decoded = SubtitleCharsetDetector.decode(bytes, languageHint = case.hint)
        val pass = if (case.charset == "windows-1258") nfc(decoded) == nfc(expected) else decoded == expected
        val detection = if (case.hint == null && !case.charset.startsWith("UTF-8")) {
            SubtitleCharsetDetector.detectHintless(bytes, 0, bytes.size)
        } else {
            null
        }
        val detected = detection?.let { "${it.charset.name()}/${it.stage}" } ?: "-"
        val scores = detection?.scores?.joinToString(" ") { (model, score) -> "${model.name}=$score" }?.ifEmpty { null } ?: "-"
        return CorpusResult(case, pass, detected, scores)
    }

    private fun matrixTsv(results: List<CorpusResult>): String = buildString {
        append("id\tkind\tcharset\thint\tpass\tdetected\tscores\n")
        for (r in results) {
            append("${r.case.id}\t${r.case.kind}\t${r.case.charset}\t${r.case.hint ?: "-"}\t${if (r.pass) "yes" else "no"}\t${r.detected}\t${r.scores}\n")
        }
    }

    /** Rows D5 got wrong that the n-gram scorer must get right (Spec 136 acceptance gate), beside every srt/ass/bilingual row. */
    private val gateFlips = setOf(
        "sr-para", "mk-para", "sr-srt", "el-8859-7-para", "opus-sr-srt", "opus-mk-srt", "ar-dialogue-chunk", "el-1253-pilcrow",
        "sr-dialogue-chunk", "el-8859-7-apostrophe", "el-1253-pilcrow-plain",
    )
    private val gateKinds = setOf("srt", "ass", "bilingual", "real-srt", "hinted")

    @Test
    fun dialogueChunksNeedTheUndefinedByteVeto() {
        // Spec 136 D9: on short dialogue ICU's Hebrew model outscores the right one (its 8859-8 map turns cp1256
        // letters 0xC1..0xD8 and cp1251 ђ љ њ ћ џ 0x80..0x9F into spaces). cp1255 leaves ع ف ق (0xD9..0xDF) and its
        // C1 gaps undefined, which rules it out; the Serbian chunk holds only gap bytes (Android decodes those).
        for ((id, model) in listOf(
            "ar-dialogue-chunk" to SubtitleNgramScorer.Model.WINDOWS_1256,
            "sr-dialogue-chunk" to SubtitleNgramScorer.Model.WINDOWS_1251,
        )) {
            val case = committedCases().single { it.id == id }
            val bytes = case.text.toByteArray(Charset.forName(model.charsetName))
            val hebrew = SubtitleNgramScorer.highByteScore(SubtitleNgramScorer.Model.WINDOWS_1255, bytes, 0, bytes.size)
            val right = SubtitleNgramScorer.highByteScore(model, bytes, 0, bytes.size)
            assertTrue("$id hebrew=$hebrew right=$right", hebrew > right)
            val detection = SubtitleCharsetDetector.detectHintless(bytes, 0, bytes.size)
            assertTrue(id, detection.scores.none { it.first == SubtitleNgramScorer.Model.WINDOWS_1255 })
            assertEquals(id, case.text, SubtitleCharsetDetector.decode(bytes))
        }
    }

    @Test
    fun vetoBytesAreExactlyTheJdkUndefinedBytes() {
        // The veto's explicit lists (unicode.org vendor tables) must equal what the JDK leaves undefined, so the
        // tests measure what the device does (Android's converters decode these gaps, Spec 136 D9).
        for (model in SubtitleNgramScorer.Model.entries) {
            val decoder = Charset.forName(model.charsetName).newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            for (b in 0x80..0xFF) {
                val jvmUndefined = try {
                    decoder.reset().decode(java.nio.ByteBuffer.wrap(byteArrayOf(b.toByte())))
                    false
                } catch (_: java.nio.charset.CharacterCodingException) {
                    true
                }
                assertEquals("${model.name} 0x%02X".format(b), jvmUndefined, SubtitleCharsetDetector.isUndefined(model, b))
            }
        }
    }

    /**
     * Writes each group's matrix to app/build/subtitle-charset/ and checks it against the baselines (Spec 136
     * acceptance gate): every non-short row D5 (baseline-d5.tsv) or the n-gram scorer at R2 (baseline-d7.tsv)
     * decoded right still does, the gate's flip rows and whole-file rows pass, every D5 row still exists, and the
     * rows (id, kind, charset, hint) match baseline-d7.tsv. Every row's bytes also score as ICU scores them
     * ([assertIcuParity]). Short lines are known limits: recorded, never asserted. A missing baseline fails the
     * test; review the written matrix before copying it in. D5's detector is gone, so a row added later has no
     * D5 entry; only baseline-d7.tsv gains it.
     */
    @Test
    fun charsetCorpusKeepsEveryD5Pass() {
        val outDir = File("build/subtitle-charset").apply { mkdirs() }
        val problems = mutableListOf<String>()
        for ((prefix, cases) in listOf("" to committedCases(), "opus/" to opusCases())) {
            if (cases.isEmpty()) continue
            val ids = cases.map { it.id }.toSet()
            gateFlips.filter { it.startsWith("opus-") == prefix.isNotEmpty() && it !in ids }
                .forEach { problems += "gate row $it does not exist" }
            assertEquals("duplicate ids in $prefix", cases.size, cases.map { it.id }.toSet().size)
            val results = cases.map(::evaluate)
            val label = prefix.ifEmpty { "committed/" }.trimEnd('/')
            File(outDir, "$label-matrix.tsv").writeText(matrixTsv(results))
            val d5 = corpusResource("${prefix}baseline-d5.tsv")
            val d7 = corpusResource("${prefix}baseline-d7.tsv")
            if (d5 == null || d7 == null) {
                problems += "$label: baseline-d5.tsv or baseline-d7.tsv missing (matrix in app/build/subtitle-charset/$label-matrix.tsv)"
                continue
            }
            // Columns: id, kind, charset, hint, pass, detected[, scores]. The first four identify a row.
            fun rowsOf(tsv: String) = tsv.lines().drop(1).filter { it.isNotBlank() }.map { it.split('\t') }
            val d5Rows = rowsOf(d5)
            val d7Rows = rowsOf(d7)
            val currentRows = results.map { listOf(it.case.id, it.case.kind, it.case.charset, it.case.hint ?: "-") }.toSet()
            if (d7Rows.map { it.take(4) }.toSet() != currentRows) problems += "$label: rows differ from baseline-d7.tsv"
            if (!currentRows.containsAll(d5Rows.map { it.take(4) })) problems += "$label: a baseline-d5.tsv row is gone or changed"
            val earlierPasses = (d5Rows + d7Rows).filter { it[1] != "short" && it[4] == "yes" }.map { it[0] }.toSet()
            results.filter { it.case.id in earlierPasses && !it.pass }
                .forEach { problems += "$label: ${it.case.id} regressed (now ${it.detected})" }
            results.filter { (it.case.id in gateFlips || it.case.kind in gateKinds) && !it.pass }
                .forEach { problems += "$label: ${it.case.id} must pass (gate; now ${it.detected})" }
        }
        if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
    }
}
