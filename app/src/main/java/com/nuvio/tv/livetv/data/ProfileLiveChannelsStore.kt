package com.nuvio.tv.livetv.data

import android.util.Log
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.localStoreJson
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a profile's Live TV is limited to (Spec 220 D10): while [limited], the channels of [categories]
 * (`LiveTvModel` tag keys, `other` = none) and the single [channels] (keys). Not [limited]: every channel; the
 * picks are kept. [limited] has no default, so a value without it does not decode. [names]: each single
 * channel's name when it was ticked, for the editor to show once no source lists it (D15).
 */
@Serializable
data class LiveChannelChoice(
    val limited: Boolean,
    val categories: Set<String> = emptySet(),
    val channels: Set<String> = emptySet(),
    val names: Map<String, String> = emptyMap()
)

/** A profile's stored channel limit. [Unreadable] allows no channel: a limit that cannot be read never opens up. */
sealed interface LiveChannelLimit {
    data class Stored(val choice: LiveChannelChoice) : LiveChannelLimit
    data object Unreadable : LiveChannelLimit

    val limited: Boolean get() = this !is Stored || choice.limited

    /**
     * The one rule: whether the channel [key] may be seen. [categories] = its category keys a category tick may go
     * by (`LiveTvModel.tickCategories`), null while they are not known: then only its own tick admits it.
     */
    fun allows(key: String, categories: Set<String>?): Boolean = when (this) {
        Unreadable -> false
        is Stored -> !choice.limited || key in choice.channels || categories?.any { it in choice.categories } == true
    }

    companion object {
        val None: LiveChannelLimit = Stored(LiveChannelChoice(limited = false))
    }
}

/**
 * Each profile's channel limit (Spec 220 D10: this TV only, never synced): its own file through
 * [ProfileDataStoreFactory], so profile deletion and sign-out sweep it, plus a second marker in the profile's
 * `live_tv` file that says a limit exists. The profile is limited when either says so: a lost or damaged choice
 * with the marker on (or unreadable) reads as [LiveChannelLimit.Unreadable], so losing one file never opens Live
 * TV up. The primary profile is never limited. Nothing is repaired on read. Writes report failure.
 */
@Singleton
class ProfileLiveChannelsStore @Inject constructor(
    private val factory: ProfileDataStoreFactory
) {
    /** Bumped by each successful [write]: a collector whose read had failed reads again, so a repaired limit shows. */
    private val writes = MutableStateFlow(0)

    /** Profile [profileId]'s limit. After an IOException a file reads as unreadable until the next [write] or collected again. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun limitFor(profileId: Int): Flow<LiveChannelLimit> {
        if (profileId == PRIMARY_PROFILE_ID) return flowOf(LiveChannelLimit.None)
        return writes.flatMapLatest { readLimit(profileId) }.distinctUntilChanged()
    }

    private fun readLimit(profileId: Int): Flow<LiveChannelLimit> {
        val choice = read(profileId, FEATURE, LiveChannelLimit.Unreadable, ::decode)
        // Read here, not through LiveTvUserStore, which reads a failure as empty: that would lift the limit.
        val marker = read(profileId, LiveTvUserStore.FEATURE, true, ::decodeMarker)
        return combine(choice, marker, ::resolve)
    }

    private fun <T> read(profileId: Int, feature: String, failed: T, decode: (Preferences) -> T): Flow<T> =
        factory.get(profileId, feature).data
            .map(decode)
            .catch { e -> if (e is IOException) emit(failed) else throw e }

    /**
     * Stores [choice] for profile [profileId]; false when it is too large or a file cannot be written. A limit
     * writes the marker first and lifting one writes it last, so a write cut between the two leaves the profile
     * limited. A name holding an address is left out: this file is in backups, sealed or not (D11).
     */
    suspend fun write(profileId: Int, choice: LiveChannelChoice): Boolean {
        val stored = choice.copy(names = choice.names.filter { (key, name) -> key in choice.channels && "://" !in name })
        val raw = localStoreJson.encodeToString(LiveChannelChoice.serializer(), stored)
        if (raw.length > MAX_STORED_CHARS) {
            Log.w(TAG, "Live TV channels not saved: ${raw.length} chars")
            return false
        }
        return try {
            if (choice.limited) writeMarker(profileId, true)
            factory.get(profileId, FEATURE).edit { it[CHOICE] = raw }
            if (!choice.limited) writeMarker(profileId, false)
            writes.update { it + 1 }
            true
        } catch (e: IOException) {
            Log.w(TAG, "Live TV channels not saved: ${e.javaClass.simpleName}")
            false
        }
    }

    private suspend fun writeMarker(profileId: Int, limited: Boolean) {
        factory.get(profileId, LiveTvUserStore.FEATURE).edit { it[MARKER] = limited }
    }

    companion object {
        private const val TAG = "ProfileLiveChannels"
        internal const val FEATURE = "profile_live_channels"
        private const val PRIMARY_PROFILE_ID = 1

        /** As the content filters' cap: a few thousand single channels; a larger stored value is damage. */
        internal const val MAX_STORED_CHARS = 256 * 1024

        private val CHOICE = stringPreferencesKey("choice")
        internal val MARKER = booleanPreferencesKey("live_channels_limited")

        /** Whether profile [profileId] is limited by its two files as a restore finds them; null = one that cannot be opened. */
        internal fun isLimited(profileId: Int, choice: Preferences?, marker: Preferences?): Boolean =
            profileId != PRIMARY_PROFILE_ID &&
                resolve(choice?.let(::decode) ?: LiveChannelLimit.Unreadable, marker?.let(::decodeMarker) ?: true).limited

        internal fun resolve(choice: LiveChannelLimit, marker: Boolean): LiveChannelLimit =
            if (marker && !choice.limited) LiveChannelLimit.Unreadable else choice

        // Both read asMap: a value of another type (a hand-edited backup) must not throw or read as missing.
        internal fun decodeMarker(prefs: Preferences): Boolean = when (prefs.asMap()[MARKER]) {
            null, false -> false
            else -> true
        }

        internal fun decode(prefs: Preferences): LiveChannelLimit {
            val stored = prefs.asMap()[CHOICE] ?: return LiveChannelLimit.None
            val raw = (stored as? String)?.takeIf { it.length <= MAX_STORED_CHARS } ?: return LiveChannelLimit.Unreadable
            return try {
                LiveChannelLimit.Stored(localStoreJson.decodeFromString(LiveChannelChoice.serializer(), raw))
            } catch (e: IllegalArgumentException) { // includes SerializationException (KT-JSON-04)
                Log.w(TAG, "Live TV channels unreadable: ${e.javaClass.simpleName}")
                LiveChannelLimit.Unreadable
            }
        }
    }
}
