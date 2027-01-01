package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 213: the stored name is what backup and account sync carry between TVs and versions. */
class PlayerSettingsSubtitleBoxCornersTest {
    private val key = stringPreferencesKey("subtitle_box_corners")

    @Test
    fun `a choice is stored by name and read back`() = runTest {
        val store = TestPreferencesDataStore()
        val settings = playerSettingsOver(store)
        settings.setSubtitleBoxCorners(SubtitleBoxCorners.SLIGHT)
        assertEquals("SLIGHT", store.value[key])
        assertEquals(SubtitleBoxCorners.SLIGHT, settings.playerSettings.first().subtitleStyle.boxCorners)
    }

    @Test
    fun `no key, as after an update, and a name from a newer version read as Sharp`() = runTest {
        listOf(preferencesOf(), preferencesOf(key to "SQUIRCLE")).forEach { stored ->
            val settings = playerSettingsOver(TestPreferencesDataStore(stored))
            assertEquals("$stored", SubtitleBoxCorners.SHARP, settings.playerSettings.first().subtitleStyle.boxCorners)
        }
    }
}
