package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 173 D5-D7: "Controls layout" and "Title on controls", per profile. */
class OsdControlsSettingsTest {

    @Test
    fun `defaults are Centred and Logo`() = runTest {
        val read = playerSettingsOver(TestPreferencesDataStore()).playerSettings.first()
        assertEquals(OsdControlsLayout.CENTRED, read.osdControlsLayout)
        assertTrue(read.osdTitleLogo)
    }

    @Test
    fun `both settings round-trip`() = runTest {
        val settings = playerSettingsOver(TestPreferencesDataStore())
        settings.setOsdControlsLayout(OsdControlsLayout.MINIMAL)
        settings.setOsdTitleLogo(false)
        val read = settings.playerSettings.first()
        assertEquals(OsdControlsLayout.MINIMAL, read.osdControlsLayout)
        assertFalse(read.osdTitleLogo)
    }

    @Test
    fun `an unknown stored layout reads as Centred`() = runTest {
        val profile = TestPreferencesDataStore(preferencesOf(stringPreferencesKey("osd_controls_layout") to "SIDEWAYS"))
        assertEquals(OsdControlsLayout.CENTRED, playerSettingsOver(profile).playerSettings.first().osdControlsLayout)
    }
}
