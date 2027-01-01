package com.nuvio.tv.livetv.data

import android.util.Log
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.decodeStringList
import com.nuvio.tv.data.local.encodeStringList
import com.nuvio.tv.data.local.localStoreJson
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** A channel the profile watched (Recents, Spec 34 L8-D2): its key and when it entered Recents. */
@Serializable
data class RecentChannel(val key: String, val atMs: Long)

/**
 * One profile's Live TV state (Spec 34 L8-D1): [favorites] in add order, or in the viewer's own order once
 * [favoritesOrdered] (Spec 225 D2; until then they are shown in number order), [recents] newest first
 * (its head is the last-watched channel, Q1), [lastFilter] the id of the filter last selected,
 * [lastView] the id of the view last picked (Spec 67 D7 Q1: List, Guide or Compact), [previewOnFocus]
 * whether a resting focus tunes the preview (Spec 111 D10; on unless turned off).
 */
data class LiveTvUserState(
    val favorites: List<String> = emptyList(),
    val favoritesOrdered: Boolean = false,
    val recents: List<RecentChannel> = emptyList(),
    val lastFilter: String? = null,
    val lastView: String? = null,
    val previewOnFocus: Boolean = true
) {
    val recentKeys: List<String> get() = recents.map { it.key }
}

/**
 * Favorites, Recents, the last filter, the last view and Preview on focus, per profile (Spec 34 L8-D1): a DataStore of its own
 * through [ProfileDataStoreFactory], so toggling a favorite never rewrites the channel cache
 * (D11) and profile deletion and sign-out sweep it with the other profile files. Bounded:
 * [MAX_FAVORITES] (a further one takes the last place) and [MAX_RECENTS]. Writes report failure (a full disk) instead
 * of throwing. Also each profile's Live TV switch (D17, L9): [enabledFor] / [setEnabled], written
 * only by the primary from Manage profiles (the store does not check who calls), and its programme
 * reminders ([remindersFor], Spec 225 D4).
 */
@Singleton
@OptIn(ExperimentalCoroutinesApi::class)
class LiveTvUserStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) {
    /** The active profile's state; follows a profile switch. An unreadable file reads as empty. */
    val state: Flow<LiveTvUserState> = profileManager.activeProfileId.flatMapLatest { profileId ->
        prefs(profileId).map(::decode)
    }

    /** Whether the active profile has Live TV (D17); follows a profile switch. */
    val activeEnabled: Flow<Boolean> = profileManager.activeProfileId.flatMapLatest(::enabledFor)

    /** Profile [profileId]'s Live TV switch (D17): on unless turned off; an unreadable file reads as on. */
    fun enabledFor(profileId: Int): Flow<Boolean> =
        prefs(profileId).map { it[ENABLED] ?: true }.distinctUntilChanged()

    /** Sets profile [profileId]'s Live TV switch; false when the file cannot be written. */
    suspend fun setEnabled(profileId: Int, enabled: Boolean): Boolean = write(profileId) { prefs ->
        prefs[ENABLED] = enabled
    }

    /**
     * Profile [profileId]'s reminders, started ones included until the next write; none while its Live TV is off or
     * the file cannot be read, so neither ever shows a card.
     */
    fun remindersFor(profileId: Int): Flow<List<LiveReminder>> = prefs(profileId).map { prefs ->
        // Read asMap: the reminder host runs app-wide, where a value of another type (a hand-edited backup) must not throw.
        if (prefs.asMap()[ENABLED].let { it == null || it == true }) prefs.reminders() else emptyList()
    }.distinctUntilChanged()

    /**
     * Sets [reminder] for profile [profileId], or removes the one at its channel and time; true only when it is set
     * and saved. The write drops reminders whose programme has started by [nowMs].
     */
    suspend fun toggleReminder(profileId: Int, reminder: LiveReminder, nowMs: Long): Boolean {
        val wanted = LiveReminders.addressFree(reminder)
        var set = false
        val saved = write(profileId) { prefs ->
            val updated = LiveReminders.toggled(prefs.reminders().filter { it.startMs > nowMs }, wanted)
            set = updated.any { it.id == wanted.id }
            prefs[REMINDERS] = LiveReminders.encode(updated)
        }
        return saved && set
    }

    /** Puts each reminder of [moved] (by its old id) where the guide has it now; one removed meanwhile stays removed. */
    suspend fun moveReminders(profileId: Int, moved: Map<LiveReminderId, LiveReminder>): Boolean = write(profileId) { prefs ->
        prefs[REMINDERS] = LiveReminders.encode(prefs.reminders().map { moved[it.id] ?: it }.distinctBy { it.id })
    }

    private fun Preferences.reminders(): List<LiveReminder> =
        (asMap()[REMINDERS] as? String)?.let(LiveReminders::decodeOrNull).orEmpty()

    private fun prefs(profileId: Int): Flow<Preferences> = factory.get(profileId, FEATURE).data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }

    /**
     * Adds channel [key] to Favorites, or removes it when it is one; false when the file cannot be
     * written. Decided inside the edit, so two quick toggles never both add. [shown] is the list as the viewer
     * sees it: the first added favorite keeps that order and goes last (Spec 225 D2). Null (not known): it is
     * added, and the list stays in number order.
     */
    suspend fun toggleFavorite(key: String, shown: List<String>?): Boolean = write { prefs ->
        val favorites = decodeFavorites(prefs[FAVORITES])
        if (key in favorites) {
            prefs[FAVORITES] = encodeStringList(favorites - key)
        } else {
            val ordered = if (shown == null) favorites else prefs.orderedFavorites(shown)
            prefs[FAVORITES] = encodeStringList(withFavorite(ordered, key))
        }
    }

    /**
     * Puts the favorites the viewer sees in the order [shown] (Spec 225 D2); those not in it (hidden, outside a
     * child's limit, source away) keep their places. False when the file cannot be written.
     */
    suspend fun setFavoritesOrder(shown: List<String>): Boolean = write { prefs ->
        prefs[FAVORITES] = encodeStringList(reordered(prefs.orderedFavorites(shown), shown))
    }

    /** The favorites in the viewer's own order, which starts (once, marked here) as the list [shown], the rest after it. */
    private fun MutablePreferences.orderedFavorites(shown: List<String>): List<String> {
        val favorites = decodeFavorites(this[FAVORITES])
        if (this[FAVORITES_ORDERED] == true) return favorites
        this[FAVORITES_ORDERED] = true
        val seen = shown.filter(favorites.toHashSet()::contains)
        return (seen + favorites).distinct()
    }

    /** Channel [key] played long enough to count as watched at [atMs] (L8-D2): Recents head. */
    suspend fun recordWatched(key: String, atMs: Long): Boolean = write { prefs ->
        val updated = withRecent(decodeRecents(prefs[RECENTS]), key, atMs)
        prefs[RECENTS] = localStoreJson.encodeToString(RECENTS_SERIALIZER, updated)
    }

    suspend fun setLastFilter(id: String): Boolean = write { prefs -> prefs[LAST_FILTER] = id }

    suspend fun setLastView(id: String): Boolean = write { prefs -> prefs[LAST_VIEW] = id }

    suspend fun setPreviewOnFocus(on: Boolean): Boolean = write { prefs -> prefs[PREVIEW_ON_FOCUS] = on }

    /** Flips Preview on focus (the View picker's row); decided inside the edit, so two quick OKs flip twice. */
    suspend fun togglePreviewOnFocus(): Boolean = write { prefs ->
        prefs[PREVIEW_ON_FOCUS] = !(prefs[PREVIEW_ON_FOCUS] ?: true)
    }

    private suspend fun write(
        profileId: Int = profileManager.activeProfileId.value,
        block: (MutablePreferences) -> Unit
    ): Boolean = try {
        factory.get(profileId, FEATURE).edit(block)
        true
    } catch (e: IOException) {
        Log.w(TAG, "Live TV user state not saved: ${e.javaClass.simpleName}")
        false
    }

    companion object {
        private const val TAG = "LiveTvUserStore"
        internal const val FEATURE = "live_tv"
        const val MAX_FAVORITES = 500
        const val MAX_RECENTS = 20

        private val FAVORITES = stringPreferencesKey("favorites")
        private val FAVORITES_ORDERED = booleanPreferencesKey("favorites_ordered")
        private val RECENTS = stringPreferencesKey("recents")
        private val LAST_FILTER = stringPreferencesKey("last_filter")
        private val LAST_VIEW = stringPreferencesKey("last_view")
        internal val ENABLED = booleanPreferencesKey("enabled")
        private val PREVIEW_ON_FOCUS = booleanPreferencesKey("preview_on_focus")
        private val REMINDERS = stringPreferencesKey("reminders")
        private val RECENTS_SERIALIZER = ListSerializer(RecentChannel.serializer())

        internal fun decode(prefs: Preferences): LiveTvUserState = LiveTvUserState(
            favorites = decodeFavorites(prefs[FAVORITES]),
            favoritesOrdered = prefs[FAVORITES_ORDERED] ?: false,
            recents = decodeRecents(prefs[RECENTS]),
            lastFilter = prefs[LAST_FILTER],
            lastView = prefs[LAST_VIEW],
            previewOnFocus = prefs[PREVIEW_ON_FOCUS] ?: true
        )

        /** Junk or a missing value reads as empty; repeats and blanks dropped, the cap held. */
        internal fun decodeFavorites(raw: String?): List<String> =
            raw?.let(::favoritesOrNull).orEmpty().filter { it.isNotBlank() }.distinct().take(MAX_FAVORITES)

        internal fun decodeRecents(raw: String?): List<RecentChannel> {
            if (raw.isNullOrBlank()) return emptyList()
            return recentsOrNull(raw).orEmpty().filter { it.key.isNotBlank() }.distinctBy { it.key }.take(MAX_RECENTS)
        }

        /** Keys saved by 1.4.0 or older could hold a stream address ([addressFreeKey]). Null when unreadable. */
        private fun favoritesOrNull(raw: String): List<String>? {
            val hash = AddressHash()
            return decodeStringList(raw)?.map { addressFreeKey(it, hash) }
        }

        /** As [favoritesOrNull]. */
        private fun recentsOrNull(raw: String): List<RecentChannel>? {
            val hash = AddressHash()
            return try {
                localStoreJson.decodeFromString(RECENTS_SERIALIZER, raw).map { it.copy(key = addressFreeKey(it.key, hash)) }
            } catch (_: IllegalArgumentException) {
                // SerializationException included (it extends IllegalArgumentException).
                null
            }
        }

        /**
         * What a backup holds of this store's [value] under [key] (Spec 220 D11): favorites, recents and reminders free of
         * addresses, or null (left out) when unreadable; any other value as it is.
         */
        internal fun backedUp(key: String, value: Any?): Any? = when (key) {
            FAVORITES.name -> (value as? String)?.let(::favoritesOrNull)?.let(::encodeStringList)
            RECENTS.name -> (value as? String)?.let(::recentsOrNull)
                ?.let { localStoreJson.encodeToString(RECENTS_SERIALIZER, it) }
            REMINDERS.name -> (value as? String)?.let(LiveReminders::decodeOrNull)?.let(LiveReminders::encode)
            else -> value
        }

        /** [favorites] with [key] added last; past the cap it takes the last one's place, never the top one's. */
        internal fun withFavorite(favorites: List<String>, key: String): List<String> =
            if (key in favorites) favorites else favorites.take(MAX_FAVORITES - 1) + key

        /** [keys] with those in [order] following its sequence, in the places they hold between them; the rest stay put. */
        internal fun reordered(keys: List<String>, order: List<String>): List<String> {
            val held = keys.toHashSet()
            val moved = order.filterTo(LinkedHashSet(), held::contains)
            val next = moved.iterator()
            return keys.map { if (it in moved) next.next() else it }
        }

        /** [recents] with [key] moved (or added) to the front at [atMs], at most [MAX_RECENTS]. */
        internal fun withRecent(recents: List<RecentChannel>, key: String, atMs: Long): List<RecentChannel> =
            (listOf(RecentChannel(key, atMs)) + recents.filter { it.key != key }).take(MAX_RECENTS)
    }
}
