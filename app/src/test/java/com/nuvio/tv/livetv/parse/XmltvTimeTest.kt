package com.nuvio.tv.livetv.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import kotlin.random.Random

/**
 * Spec 179 D2: pins every XMLTV time form [XmltvNowNextParser.parseXmltvTime] accepted before the P205 rewrite.
 * [legacy] is a frozen copy of that implementation (Regex + substrings + java.time); the fuzz cases compare the
 * live parser against it, so any drift in accepted forms, offsets, range checks or rejects fails here.
 */
class XmltvTimeTest {
    private fun parse(s: String?) = XmltvNowNextParser.parseXmltvTime(s)
    private fun utc(iso: String) = Instant.parse(iso).toEpochMilli()

    @Test
    fun `accepted forms`() {
        val noon = utc("2026-10-19T12:00:00Z")
        assertEquals(noon, parse("20261019120000 +0000"))
        assertEquals(noon, parse("20261019120000"))
        assertEquals(noon, parse("202610191200"))
        assertEquals(noon, parse("2026101912")) // ten digits: minute and second default to 0
        assertEquals(noon, parse("20261019120 +0000")) // eleven: the odd digit is ignored
        assertEquals(utc("2026-10-19T12:34:00Z"), parse("2026101912345")) // thirteen: second 0
        assertEquals(utc("2026-10-19T12:34:56Z"), parse("2026101912345678 +0000")) // extra digits ignored
        assertEquals(noon, parse("20261019070000 -0500"))
        assertEquals(noon, parse("20261019173000 +05:30"))
        assertEquals(noon, parse("20261019173000+0530")) // no space before the offset
        assertEquals(noon, parse("  20261019173000   +0530 trailing  ")) // trimmed; text after the offset ignored
        assertEquals(noon, parse("\t20261019120000\n"))
        assertEquals(utc("2026-10-19T10:21:00Z"), parse("20261019120000 +0099")) // minutes are not range-checked
        assertEquals(utc("2026-10-19T13:39:00Z"), parse("20261019120000 -0099"))
        assertEquals(utc("2026-10-19T00:00:00Z"), parse("20261019180000 +1800")) // the ±18 h limit
        assertEquals(utc("2026-10-20T06:00:00Z"), parse("20261019120000 -1800"))
        assertEquals(utc("2026-10-19T00:00:00Z"), parse("20261019180000 +1760")) // 1080 min, the limit
        assertNull(parse("20261019180000 +1761"))
        assertNull(parse("20261019180000 -1761"))
        assertEquals(utc("0000-02-29T00:00:00Z"), parse("00000229000000")) // year 0 is a leap year
        assertEquals(noon, parse("\u00A020261019173000\u00A0+05:30\u00A0")) // NBSP counts as whitespace
        assertEquals(noon, parse("20261019173000 +٠٥٣٠")) // Android's \d: any Unicode decimal digit
        assertEquals(utc("2024-02-29T00:00:00Z"), parse("20240229000000")) // leap day
        assertEquals(utc("2000-02-29T23:59:59Z"), parse("20000229235959"))
        assertEquals(Instant.parse("0000-01-01T00:00:00Z").toEpochMilli(), parse("00000101000000"))
        assertEquals(Instant.parse("1969-12-31T23:59:59Z").toEpochMilli(), parse("19691231235959")) // negative ms
        assertEquals(Instant.parse("9999-12-31T23:59:59Z").toEpochMilli(), parse("99991231235959"))
        // Unreadable offsets mean UTC (no offset, a word, one sign digit pair, `Z`).
        for (tail in listOf(" GMT", " Z", "Z", " +1", " +05:3", " + 0530", " 0530", " -", " +05::30", " +05:", " +053")) {
            assertEquals(tail, noon, parse("20261019120000$tail"))
        }
        // Non-ASCII digits (Character.isDigit) count as digits in the date part.
        assertEquals(noon, parse("٢٠٢٦١٠١٩١٢٠٠٠٠"))
    }

    @Test
    fun `rejected forms`() {
        for (s in listOf(
            null, "", "   ", "garbage", "202610191", "2026-10-19 12:00", "x20261019120000",
            "20261319120000", "20261000120000", "20261032120000", "20260230120000", "20250229120000",
            "19000229120000", "20261019240000", "20261019126000", "20261019120060",
            "20261019120000 +1801", "20261019120000 -1900", "20261019120000 +9999"
        )) assertNull(s, parse(s))
    }

    @Test
    fun `matches the pre-rewrite parser on generated input`() {
        val rnd = Random(179)
        val offsets = listOf("", " +0000", "+0100", " -0530", " +05:30", " +1800", " -1801", " +0099", " GMT", " +1",
            "  -12:45 x", " +2400", " -0000", " +1760", " -1761", " +05::30", " +053", "\u00A0+0530", " +٠٥٣٠")
        repeat(200_000) {
            val len = rnd.nextInt(8, 17)
            val digits = buildString {
                append(rnd.nextInt(0, 10_000).toString().padStart(4, '0'))
                append(rnd.nextInt(0, 14).toString().padStart(2, '0'))
                append(rnd.nextInt(0, 33).toString().padStart(2, '0'))
                append(rnd.nextInt(0, 26).toString().padStart(2, '0'))
                append(rnd.nextInt(0, 62).toString().padStart(2, '0'))
                append(rnd.nextInt(0, 62).toString().padStart(2, '0'))
                append(rnd.nextInt(0, 100).toString().padStart(2, '0'))
            }.take(len)
            val s = (if (rnd.nextInt(10) == 0) " " else "") + digits + offsets[rnd.nextInt(offsets.size)]
            assertEquals(s, legacy(s), parse(s))
        }
    }

    @Test
    fun `matches the pre-rewrite parser on random characters`() {
        val rnd = Random(1790)
        val alphabet = "0123456789+-: Zx\t٣\u00A0"
        repeat(200_000) {
            // Half start on a plausible date, so the random tail reaches the offset and range checks.
            val head = if (rnd.nextBoolean()) "2026" + rnd.nextInt(0, 1_000_000).toString().padStart(6, '0') else ""
            val s = head + String(CharArray(rnd.nextInt(0, 24)) { alphabet[rnd.nextInt(alphabet.length)] })
            assertEquals(s, legacy(s), parse(s))
        }
    }

    private companion object {
        // `\p{Nd}`, not the source's `\d`: on the device (Android's ICU regex) `\d` is any Unicode decimal digit,
        // while the desktop JVM's is ASCII only; the device's behaviour is the one kept.
        val OFFSET = Regex("^([+-])(\\p{Nd}{2}):?(\\p{Nd}{2})")

        /** Frozen pre-Spec-179 `parseXmltvTime`, verbatim but for [OFFSET] (Android semantics). */
        fun legacy(raw: String?): Long? {
            val s = raw?.trim() ?: return null
            val digits = s.takeWhile { it.isDigit() }
            if (digits.length < 10) return null
            val year = digits.substring(0, 4).toInt()
            val month = digits.substring(4, 6).toInt()
            val day = digits.substring(6, 8).toInt()
            val hour = digits.substring(8, 10).toInt()
            val minute = if (digits.length >= 12) digits.substring(10, 12).toInt() else 0
            val second = if (digits.length >= 14) digits.substring(12, 14).toInt() else 0
            val rest = s.substring(digits.length).trim()
            val offsetMinutes = OFFSET.find(rest)?.let { m ->
                val sign = if (m.groupValues[1] == "-") -1 else 1
                sign * (m.groupValues[2].toInt() * 60 + m.groupValues[3].toInt())
            } ?: 0
            return runCatching {
                java.time.LocalDateTime.of(year, month, day, hour, minute, second)
                    .toEpochSecond(java.time.ZoneOffset.ofTotalSeconds(offsetMinutes * 60)) * 1000
            }.getOrNull()
        }
    }
}
