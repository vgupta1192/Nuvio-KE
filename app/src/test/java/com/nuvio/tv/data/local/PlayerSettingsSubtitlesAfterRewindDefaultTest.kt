package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 222 D6: subtitles after a rewind are on for a profile that never stored the key; a stored value wins. */
class PlayerSettingsSubtitlesAfterRewindDefaultTest {
    private val key = booleanPreferencesKey("subtitles_after_rewind")

    @Test
    fun `unset key reads as on`() = runTest {
        val settings = playerSettingsOver(TestPreferencesDataStore())

        assertEquals(true, settings.playerSettings.first().subtitlesAfterRewind)
        assertEquals(true, PlayerSettings().subtitlesAfterRewind)
    }

    @Test
    fun `stored off stays off`() = runTest {
        val settings = playerSettingsOver(TestPreferencesDataStore(preferencesOf(key to false)))

        assertEquals(false, settings.playerSettings.first().subtitlesAfterRewind)
    }

    @Test
    fun `writer stores the toggle`() = runTest {
        val store = TestPreferencesDataStore()
        val settings = playerSettingsOver(store)

        settings.setSubtitlesAfterRewind(false)
        assertEquals(false, store.value[key])
        assertEquals(false, settings.playerSettings.first().subtitlesAfterRewind)
    }
}
