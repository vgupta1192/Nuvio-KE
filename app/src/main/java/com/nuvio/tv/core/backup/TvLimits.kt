package com.nuvio.tv.core.backup

import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.data.local.ContentFilterRead
import com.nuvio.tv.data.local.ProfileContentFilterStore
import com.nuvio.tv.data.local.ProfileRatingCapStore
import com.nuvio.tv.domain.model.ContentRatingCap
import com.nuvio.tv.livetv.data.LiveTvUserStore
import com.nuvio.tv.livetv.data.ProfileLiveChannelsStore
import java.io.File
import java.io.IOException

/**
 * The limits one of the TV's profiles has before a restore writes it (Spec 220 D10, D12, D14): a limit already on
 * this TV stays, whatever the backup says, a tighter limit included; a profile without one takes the backup's. The
 * parent changes or lifts it in the profile editor. Undoing a restore follows the same rule.
 *
 * Read once per profile, before its store loop: the Live TV channel limit lies in two stores. A run cut off and
 * repeated finds the backup's own limits already on the TV and keeps those, so it ends as a whole run would.
 */
internal class TvLimits private constructor(
    private val tvId: Int,
    private val ratingCap: Boolean,
    /** Null: the file cannot be opened, which the app reads as filtered. */
    private val filters: ContentFilterRead?,
    private val liveChannels: Boolean,
    /** Null: `live_tv` cannot be opened, so whether Live TV is off is not known. */
    private val liveTvOff: Boolean?,
) {
    /** What a restore writes to [storeId] when the backup holds [backup]; null leaves the TV's store as it is. */
    fun admit(storeId: String, backup: Preferences): Preferences? = when (storeId) {
        ProfileRatingCapStore.FEATURE -> when {
            // The primary has no cap in the editor: one kept or restored there could never be lifted.
            tvId == PRIMARY_PROFILE_ID -> backup.toMutablePreferences().apply { remove(RATING_CAP_KEY) }
            ratingCap -> null
            else -> readableCap(backup)
        }
        ProfileContentFilterStore.FEATURE -> backup.takeIf { admitsFilters(readFilters(it)) }
        ProfileLiveChannelsStore.FEATURE -> backup.takeUnless { liveChannels }
        LiveTvUserStore.FEATURE -> liveTvOff?.let { off ->
            backup.toMutablePreferences().apply {
                if (liveChannels) this[ProfileLiveChannelsStore.MARKER] = true
                if (off) this[LiveTvUserStore.ENABLED] = false
            }
        }
        else -> backup
    }

    /**
     * A cap that is not text (a hand-edited backup) would crash its reader, and leaving it out would leave the profile
     * open without a trace: it becomes the strictest cap, as the store reads any cap it does not know.
     */
    private fun readableCap(backup: Preferences): Preferences {
        if (backup.holdsTextOnly()) return backup
        Log.w(TAG, "rating cap in the backup unreadable: restored as the strictest")
        return preferencesOf(RATING_CAP_KEY to ContentRatingCap.STRICTEST.storageKey)
    }

    /** Filters the TV cannot decode lock their editor row, so a backup's that filter something repair them; nothing else does. */
    private fun admitsFilters(backup: ContentFilterRead): Boolean {
        val incoming = when (backup) {
            is ContentFilterRead.Stored -> backup.settings
            ContentFilterRead.Unreadable -> {
                Log.w(TAG, "content filters in the backup unreadable: left out")
                return false
            }
        }
        return when (filters) {
            null -> false
            is ContentFilterRead.Stored -> !filters.settings.isLimit
            ContentFilterRead.Unreadable -> incoming.filtersAnything
        }
    }

    companion object {
        private const val TAG = "TvLimits"

        /** `ProfileRatingCapStore`'s key. Looked up by name: any stored value is a cap, whatever it holds. */
        internal val RATING_CAP_KEY = stringPreferencesKey("cap")

        suspend fun read(filesDir: File, tvId: Int): TvLimits {
            suspend fun stored(feature: String) = readAsApp(File(filesDir, profileDataStorePath(feature, tvId)))
            val cap = stored(ProfileRatingCapStore.FEATURE)
            val liveTv = stored(LiveTvUserStore.FEATURE)
            return TvLimits(
                tvId = tvId,
                ratingCap = cap == null || RATING_CAP_KEY in cap,
                filters = stored(ProfileContentFilterStore.FEATURE)?.let(::readFilters),
                liveChannels = ProfileLiveChannelsStore.isLimited(tvId, stored(ProfileLiveChannelsStore.FEATURE), liveTv),
                liveTvOff = liveTv?.let { it.asMap()[LiveTvUserStore.ENABLED] == false },
            )
        }

        private const val PRIMARY_PROFILE_ID = 1

        /**
         * A profile store as the app would open it: a missing file is empty (its `.bak` is never looked at), a damaged
         * one is its `.bak`, or empty when that does not read either. Null when the file cannot be opened.
         */
        private suspend fun readAsApp(file: File): Preferences? = try {
            PrefsFiles.read(file) ?: emptyPreferences()
        } catch (_: CorruptionException) {
            try {
                PrefsFiles.read(File(file.path + ".bak"))
            } catch (_: IOException) {
                null
            } ?: emptyPreferences()
        } catch (_: IOException) {
            null
        }

        private fun readFilters(prefs: Preferences): ContentFilterRead =
            if (prefs.holdsTextOnly()) ProfileContentFilterStore.decode(prefs) else ContentFilterRead.Unreadable

        /** The rating cap and the filters are one text value each; a hand-edited backup may hold another type. */
        private fun Preferences.holdsTextOnly(): Boolean = asMap().values.all { it is String }
    }
}
