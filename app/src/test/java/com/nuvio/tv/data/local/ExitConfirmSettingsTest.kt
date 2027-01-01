package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 173 D18: "Confirm before leaving", per profile, default on. */
class ExitConfirmSettingsTest {

    @Test
    fun `default is on`() = runTest {
        val read = playerSettingsOver(TestPreferencesDataStore()).playerSettings.first()
        assertTrue(read.confirmExitPlayer)
    }

    @Test
    fun `setter round-trips through the profile store`() = runTest {
        val settings = playerSettingsOver(TestPreferencesDataStore())
        settings.setConfirmExitPlayer(false)
        assertFalse(settings.playerSettings.first().confirmExitPlayer)
        settings.setConfirmExitPlayer(true)
        assertTrue(settings.playerSettings.first().confirmExitPlayer)
    }

    @Test
    fun `stored false reads back false`() = runTest {
        val profile = TestPreferencesDataStore(
            preferencesOf(booleanPreferencesKey("confirm_exit_player") to false)
        )
        assertFalse(playerSettingsOver(profile).playerSettings.first().confirmExitPlayer)
    }
}
