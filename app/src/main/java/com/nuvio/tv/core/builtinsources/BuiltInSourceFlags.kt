package com.nuvio.tv.core.builtinsources

import android.util.Log
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

private const val TAG = "BuiltInSourceFlags"

/**
 * Spec 163 F4/F6: whether a profile has built-in Usenet on, nothing secret. The only built-in store a hot path reads
 * while Usenet is off (Z5); the account store opens only while it is on ([BuiltInSources]). Not in
 * `profileSettingsSyncedFeatures` (never pushed, no startup read); per profile, so it is wiped with the profile and
 * on sign-out. No `init`: constructing it opens nothing (Z4).
 */
@Singleton
class BuiltInSourceFlags @Inject constructor(
    private val factory: ProfileDataStoreFactory,
) {
    companion object {
        /** On-disk name: never rename (it would turn Usenet off). */
        const val FEATURE = "builtin_sources"
        private val USENET = booleanPreferencesKey("usenet")
        private val USENET_ASKED = booleanPreferencesKey("usenet_asked")
    }

    /** One store read. A read that fails reads as off (logged by class name), so a stream request never fails here. */
    suspend fun usenetEnabled(profileId: Int): Boolean = try {
        factory.get(profileId, FEATURE).data.first()[USENET] == true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Flags unreadable (${e.javaClass.simpleName}); Usenet off")
        false
    }

    /**
     * Off leaves no Usenet entry. The first turn-on also records that the profile was asked (U3's dialog asks once per
     * profile), which stays when Usenet goes off again: nothing secret.
     */
    suspend fun setUsenetEnabled(profileId: Int, enabled: Boolean) {
        factory.get(profileId, FEATURE).edit { prefs ->
            if (enabled) {
                prefs[USENET] = true
                prefs[USENET_ASKED] = true
            } else {
                prefs -= USENET
            }
        }
    }

    /** Whether this profile has turned Usenet on before (so the first-time dialog is skipped). Read failure = false. */
    suspend fun usenetAsked(profileId: Int): Boolean = try {
        factory.get(profileId, FEATURE).data.first()[USENET_ASKED] == true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Flags unreadable (${e.javaClass.simpleName})")
        false
    }
}
