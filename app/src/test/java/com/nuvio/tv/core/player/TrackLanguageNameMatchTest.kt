package com.nuvio.tv.core.player

import com.nuvio.tv.DefaultLocaleRule
import com.nuvio.tv.core.util.languageCodeToName
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** A track label names its language in English or in the app language; both match whatever the app language. */
class TrackLanguageNameMatchTest {

    // The rule restores the JVM default; each test sets the app language it needs.
    @get:Rule
    val locale = DefaultLocaleRule()

    private fun inLocale(locale: Locale, block: () -> Unit) {
        Locale.setDefault(locale)
        block()
    }

    private fun labelMatches(label: String, target: String) =
        trackMatchesLanguage(name = label, language = null, trackId = null, target = target)

    @Test
    fun anEnglishLabelMatchesUnderAGermanAppLanguage() = inLocale(Locale.GERMAN) {
        assertTrue(labelMatches("English", "en"))
        assertTrue(labelMatches("German Forced", "de"))
    }

    @Test
    fun anAppLanguageLabelStillMatches() = inLocale(Locale.GERMAN) {
        assertTrue(labelMatches("Englisch", "en"))
    }

    @Test
    fun underAnEnglishAppLanguageOnlyTheEnglishNameMatchesAsBefore() = inLocale(Locale.ENGLISH) {
        assertTrue(labelMatches("English", "en"))
        assertFalse(labelMatches("Englisch", "en"))
    }

    @Test
    fun anUntaggedAudioTrackLabelledInEnglishResolvesItsLanguageUnderAGermanAppLanguage() = inLocale(Locale.GERMAN) {
        val audio = TrackInfo(index = 0, name = "English (AC3 5.1)", language = null)
        assertEquals("en", selectedAudioLanguageTarget(audio))
    }

    @Test
    fun hearingImpairedIsNotHindi() = inLocale(Locale.ENGLISH) {
        assertFalse(trackMatchesLanguage("English (HI)", "eng", "2", "hi"))
        assertFalse(labelMatches("English (HI)", "hi"))
        assertTrue(labelMatches("Hindi", "hi"))
        assertTrue(trackMatchesLanguage("Dialogue", "hin", "3", "hi"))
    }

    @Test
    fun malayIsNotMalayalam() {
        for (app in listOf(Locale.ENGLISH, Locale.GERMAN, Locale.forLanguageTag("hi"))) inLocale(app) {
            assertFalse("$app", labelMatches("Malayalam", "ms"))
            assertTrue("$app", labelMatches("Malayalam", "ml"))
            assertTrue("$app", labelMatches("Malay (Forced)", "ms"))
            assertTrue("$app", labelMatches("Bahasa Malaysia", "ms"))
        }
        inLocale(Locale.forLanguageTag("hi")) {
            assertFalse(labelMatches(languageCodeToName("ml"), "ms"))
            assertTrue(labelMatches(languageCodeToName("ms"), "ms"))
        }
    }

    @Test
    fun malayalamAudioDoesNotResolveToMalay() = inLocale(Locale.ENGLISH) {
        assertEquals("ml", selectedAudioLanguageTarget(TrackInfo(index = 0, name = "Malayalam (AAC 2.0)", language = null)))
    }

    /** ExoPlayer's Matroska reader calls a track with no language "eng", so the label has to outrank that tag. */
    @Test
    fun aLabelledTrackTheFileGivesNoLanguageStillMatches() = inLocale(Locale.ENGLISH) {
        assertTrue(trackMatchesLanguage("French (Forced)", "eng", "2", "fr"))
        assertTrue(trackMatchesLanguage("Hindi", "eng", "2", "hi"))
    }

    @Test
    fun anInflectedNameStillMatches() {
        inLocale(Locale.GERMAN) { assertTrue(labelMatches("Englische Untertitel", "en")) }
        inLocale(Locale.ENGLISH) {
            assertTrue(labelMatches("Indonesian", "id"))
            assertTrue(labelMatches("Slovakian", "sk"))
        }
    }

    @Test
    fun languageCodeToNameNamesInTheGivenLocale() = inLocale(Locale.GERMAN) {
        assertEquals("Englisch", languageCodeToName("en"))
        assertEquals("English", languageCodeToName("en", displayLocale = Locale.ENGLISH))
    }
}
