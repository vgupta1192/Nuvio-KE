package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.SettingsUiStyle
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * T5 pin for the W2-F4 read path: the stored settings-ui style must actually
 * be read back (it was read then discarded, always rendering CLASSIC — the
 * second time this read path was wrong, hence the pin).
 */
class ThemeDataStoreTest {

    @Test
    fun `settings ui style falls back to classic unless a valid name is stored`() = runTest {
        assertEquals(SettingsUiStyle.CLASSIC, harness().settingsUiStyle.first())
        assertEquals(SettingsUiStyle.ZEN, harness("ZEN").settingsUiStyle.first())
        assertEquals(SettingsUiStyle.HORIZON, harness("HORIZON").settingsUiStyle.first())
        assertEquals(SettingsUiStyle.CLASSIC, harness("GARBAGE").settingsUiStyle.first())
    }

    /** Spec 222 X3-05: sync and backups are untrusted, so only a language the picker offers counts. */
    @Test
    fun `a profile's language is kept per profile, and one the picker does not offer reads as none`() = runTest {
        val stores = mapOf(1 to TestPreferencesDataStore(), 2 to TestPreferencesDataStore())
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } answers { stores.getValue(firstArg()) }
        val profileManager = mockk<ProfileManager>()
        every { profileManager.activeProfileId } returns MutableStateFlow(2)
        val store = ThemeDataStore(factory, profileManager)

        store.setProfileLanguageTag("ur")
        assertEquals("ur", store.profileLanguageTag.first())
        assertEquals(null, store.profileLanguageTagOf(1).first())

        store.setProfileLanguageTag(null)
        assertEquals(null, store.profileLanguageTag.first())
        listOf("xx", "", "EN", "en-Latn-US-x-evil").forEach { tag ->
            store.setProfileLanguageTag(tag, profileId = 1)
            assertEquals(tag, null, store.profileLanguageTagOf(1).first())
        }
    }

    private fun harness(storedStyle: String? = null): ThemeDataStore {
        val backing = TestPreferencesDataStore(
            storedStyle?.let { style ->
                emptyPreferences().toMutablePreferences().apply {
                    this[stringPreferencesKey("settings_ui_style")] = style
                }.toPreferences()
            } ?: emptyPreferences()
        )
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } returns backing
        val profileManager = mockk<ProfileManager>()
        every { profileManager.activeProfileId } returns MutableStateFlow(1)
        return ThemeDataStore(factory, profileManager)
    }
}
