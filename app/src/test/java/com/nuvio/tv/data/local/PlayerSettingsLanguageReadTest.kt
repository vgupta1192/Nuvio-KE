package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Spec 204 L14-05: reading the settings writes nothing; an old-form language still reads and edits right. */
class PlayerSettingsLanguageReadTest {

    private val preferredSubtitle = stringPreferencesKey("subtitle_preferred_language")
    private val secondarySubtitle = stringPreferencesKey("subtitle_secondary_language")
    private val preferredAudio = stringPreferencesKey("preferred_audio_language")

    private class CountingStore(initial: Preferences) : TestPreferencesDataStore(initial) {
        val edits = AtomicInteger()
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            super.updateData(transform).also { edits.incrementAndGet() }
    }

    /** The settings after the start-up migration finished, then [pulled] written as an account pull does. */
    private suspend fun afterPull(store: CountingStore, pulled: Preferences): PlayerSettingsDataStore {
        val settings = playerSettingsOver(store, activeProfileId = MutableStateFlow(1))
        // The start-up migration is the store's first edit.
        val deadline = System.nanoTime() + 10_000_000_000L
        while (store.edits.get() == 0) {
            check(System.nanoTime() < deadline) { "the start-up migration did not run" }
            Thread.sleep(5)
        }
        store.edit { prefs ->
            prefs.clear()
            prefs += pulled
        }
        store.edits.set(0)
        return settings
    }

    @Test
    fun `a read runs no edit and normalises an old-form language itself`() = runTest {
        val store = CountingStore(preferencesOf())
        val settings = afterPull(
            store,
            preferencesOf(preferredSubtitle to "forced", secondarySubtitle to "POB", preferredAudio to "por")
        )

        repeat(3) {
            val read = settings.playerSettings.first()
            assertEquals("pt-br", read.subtitleStyle.preferredLanguage)
            assertNull(read.subtitleStyle.secondaryPreferredLanguage)
            assertTrue(read.subtitleStyle.useForcedSubtitles)
            assertEquals("pt", read.preferredAudioLanguage)
        }
        assertEquals(0, store.edits.get())
    }

    @Test
    fun `forced subtitles can be turned off over a pulled old-form language`() = runTest {
        val store = CountingStore(preferencesOf())
        val settings = afterPull(store, preferencesOf(preferredSubtitle to "forced", secondarySubtitle to "fr"))

        settings.setUseForcedSubtitles(false)

        val style = settings.playerSettings.first().subtitleStyle
        assertFalse(style.useForcedSubtitles)
        assertEquals("fr", style.preferredLanguage)
    }

    @Test
    fun `picking a language keeps a pulled old-form forced choice`() = runTest {
        val store = CountingStore(preferencesOf())
        val settings = afterPull(store, preferencesOf(preferredSubtitle to "forced"))
        settings.setSubtitlePreferredLanguage("es")
        var style = settings.playerSettings.first().subtitleStyle
        assertEquals("es", style.preferredLanguage)
        assertTrue(style.useForcedSubtitles)

        val other = CountingStore(preferencesOf())
        val otherSettings = afterPull(other, preferencesOf(preferredSubtitle to "en", secondarySubtitle to "forced"))
        otherSettings.setSubtitleSecondaryLanguage(null)
        style = otherSettings.playerSettings.first().subtitleStyle
        assertNull(style.secondaryPreferredLanguage)
        assertTrue(style.useForcedSubtitles)
    }
}
