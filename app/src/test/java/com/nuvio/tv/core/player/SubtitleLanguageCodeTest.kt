package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 216 L4-11, L5-10: the "la" in "castellano" is not Latin America. */
class SubtitleLanguageCodeTest {

    @Test
    fun `Castilian names are Spanish of Spain`() {
        for (name in listOf("Castellano", "Spanish (Castellano)", "Español (España)", "Spanish - Spain", "Castilian")) {
            assertEquals(name, "es", PlayerSubtitleUtils.normalizeLanguageCode(name))
            assertTrue(name, PlayerSubtitleUtils.matchesLanguageCode(name, "spa"))
            assertFalse(name, PlayerSubtitleUtils.matchesLanguageCode(name, "es-419"))
        }
        assertEquals("es", PlayerSubtitleUtils.normalizeLanguageCode("Spanish"))
    }

    @Test
    fun `Latin American names still are`() {
        for (name in listOf(
            "Spanish (LA)", "Spanish LAT", "spanish_la", "Español Latino", "Spanish (Latin America)",
            "Español (Latinoamérica)", "Spanish LatAm", "Spanish (419)", "Spanish (Venezuela)", "Spanish (Guatemala)"
        )) {
            assertEquals(name, "es-419", PlayerSubtitleUtils.normalizeLanguageCode(name))
        }
    }

    @Test
    fun `the other codes for Hebrew and Spanish resolve`() {
        assertEquals("he", PlayerSubtitleUtils.normalizeLanguageCode("iw"))
        for (code in listOf("sp", "spn")) assertEquals(code, "es", PlayerSubtitleUtils.normalizeLanguageCode(code))
    }

    @Test
    fun `a channel or country beside a language does not add a language`() {
        // Why the codes hbo (Biblical Hebrew) and esp are not in the map: a later three-letter word counts as a code.
        assertTrue(PlayerSubtitleUtils.matchesLanguageCode("English HBO", "en"))
        assertFalse(PlayerSubtitleUtils.matchesLanguageCode("English HBO", "he"))
        assertFalse(PlayerSubtitleUtils.matchesLanguageCode("cat-ESP", "es"))
    }

    @Test
    fun `Indonesian and Malay names resolve`() {
        for (name in listOf("Indonesia", "Bahasa Indonesia", "bahasa_indonesia forced")) {
            assertTrue(name, PlayerSubtitleUtils.matchesLanguageCode(name, "ind"))
        }
        for (name in listOf("Malaysian", "Bahasa Malaysia", "Bahasa Melayu")) {
            assertTrue(name, PlayerSubtitleUtils.matchesLanguageCode(name, "msa"))
        }
    }

    @Test
    fun `a named language wins over its country`() {
        assertEquals("zh", PlayerSubtitleUtils.normalizeLanguageCode("Chinese Malaysia"))
        assertEquals("en", PlayerSubtitleUtils.normalizeLanguageCode("English - Indonesia"))
        assertEquals("ms", PlayerSubtitleUtils.normalizeLanguageCode("Malay"))
        assertEquals("id", PlayerSubtitleUtils.normalizeLanguageCode("Indonesian"))
    }

    @Test
    fun `a language named in words matches its code`() {
        assertTrue(PlayerSubtitleUtils.matchesLanguageCode("English", "eng"))
    }
}
