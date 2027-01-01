package com.nuvio.tv.data.local

import android.util.Log
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.domain.contentfilter.ContentFilterSettings
import com.nuvio.tv.domain.contentfilter.HiddenTitle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** A profile's stored content filters, or [Unreadable] (the gates fail closed on it; the editor writes nothing). */
sealed interface ContentFilterRead {
    data class Stored(val settings: ContentFilterSettings) : ContentFilterRead
    data object Unreadable : ContentFilterRead
}

/**
 * Each profile's content filters (Spec 117 P1, D5: device-local, keyed by profile id, never in the
 * sync payload): its own file through [ProfileDataStoreFactory] (`profile_content_filters`, `_p<id>`
 * past profile 1), so profile deletion and sign-out sweep it with the other profile files. One key
 * holds the settings as JSON; only the profile editor writes it, besides the primary's preview pick
 * and the hidden titles (Spec 167 C), each its own read-modify-write.
 *
 * A file that cannot be read, or a value that does not decode, reads as [ContentFilterRead.Unreadable]
 * (after an IOException the flow emits that once and completes). No key reads as empty settings.
 * Known gap, as the rating cap: a corrupt file is handled by the factory's corruption handler, which
 * restores the `.bak` shadow copy or else resets to empty. Writes report failure instead of throwing.
 */
@Singleton
class ProfileContentFilterStore @Inject constructor(
    private val factory: ProfileDataStoreFactory
) {
    fun settingsFor(profileId: Int): Flow<ContentFilterRead> =
        factory.get(profileId, FEATURE).data
            .map(::decode)
            .catch { e -> if (e is IOException) emit(ContentFilterRead.Unreadable) else throw e }
            .distinctUntilChanged()

    /** Stores [settings] for profile [profileId] (empty settings remove the key); false when the file cannot be written. */
    suspend fun write(profileId: Int, settings: ContentFilterSettings): Boolean = try {
        factory.get(profileId, FEATURE).edit { prefs -> put(prefs, settings) }
        true
    } catch (e: IOException) {
        Log.w(TAG, "Content filters not saved: ${e.javaClass.simpleName}")
        false
    }

    /**
     * The editor's save (117/S7a): stores [edited] for profile [profileId], keeping the stored
     * `previewProfileId` (Spec 122 T1b: the editor never saw a clear made since it opened) and the
     * stored hidden titles (Spec 167 C: a hide or unhide is written at once, outside the editor's Save),
     * in one read-modify-write. An unreadable stored value keeps none. False when the file cannot be written.
     */
    suspend fun writeEdited(profileId: Int, edited: ContentFilterSettings): Boolean = try {
        factory.get(profileId, FEATURE).edit { prefs ->
            val stored = (decode(prefs) as? ContentFilterRead.Stored)?.settings
            put(
                prefs,
                edited.copy(
                    previewProfileId = stored?.previewProfileId,
                    hiddenTitles = stored?.hiddenTitles.orEmpty()
                )
            )
        }
        true
    } catch (e: IOException) {
        Log.w(TAG, "Content filters not saved: ${e.javaClass.simpleName}")
        false
    }

    /**
     * Spec 122 D3, the picker: sets the primary's `previewProfileId` to [previewProfileId] (null = off),
     * keeping everything else stored, in one read-modify-write. An unreadable stored value is not
     * written over (false: the picker's write must not wipe the filters it could not read); false too
     * when the file cannot be written.
     */
    suspend fun setPreview(previewProfileId: Int?): Boolean = try {
        var readable = false
        factory.get(PRIMARY_PROFILE_ID, FEATURE).edit { prefs ->
            val read = decode(prefs)
            readable = read is ContentFilterRead.Stored
            if (read is ContentFilterRead.Stored) put(prefs, read.settings.copy(previewProfileId = previewProfileId))
        }
        readable
    } catch (e: IOException) {
        Log.w(TAG, "Content filter preview not saved: ${e.javaClass.simpleName}")
        false
    }

    /**
     * Spec 122 (R1): turns the primary's preview off when it names [profileId] (called before that profile
     * is deleted), in one read-modify-write. An unreadable value is left alone; false when the file
     * cannot be written (the deletion still goes ahead: the reader ignores an id no profile has).
     */
    suspend fun clearPreviewOf(profileId: Int): Boolean = try {
        factory.get(PRIMARY_PROFILE_ID, FEATURE).edit { prefs ->
            val read = decode(prefs)
            if (read is ContentFilterRead.Stored && read.settings.previewProfileId == profileId) {
                put(prefs, read.settings.copy(previewProfileId = null))
            }
        }
        true
    } catch (e: IOException) {
        Log.w(TAG, "Content filter preview not cleared: ${e.javaClass.simpleName}")
        false
    }

    /**
     * Spec 167 C, a title's page: hides [title] on profile [profileId], keeping everything else stored,
     * in one read-modify-write. Entries sharing a key with it are merged into it (the page may know
     * more ids now), so a title is listed once. The name and keys come from an addon: control
     * characters are dropped (a key holding one is refused), each is cut to [MAX_HIDDEN_FIELD_CHARS],
     * and past [MAX_HIDDEN_TITLES] nothing more is added (false), so the value stays far below
     * [MAX_STORED_CHARS]. An unreadable stored value is not written over (false,
     * as [setPreview]); false too when the file cannot be written.
     */
    suspend fun hideTitle(profileId: Int, title: HiddenTitle): Boolean {
        val keys = storableKeys(title.keys)
        if (keys.isEmpty()) return false
        val entry = title.copy(keys = keys, name = title.name.filterNot(Char::isISOControl).take(MAX_HIDDEN_FIELD_CHARS))
        var full = false
        val written = updateHidden(profileId) { hidden ->
            val (same, others) = hidden.partition { it.sharesKeyWith(keys) }
            full = same.isEmpty() && hidden.size >= MAX_HIDDEN_TITLES
            if (full) hidden
            else others + entry.copy(keys = (keys + same.flatMap { it.keys }).distinct().take(MAX_HIDDEN_KEYS))
        }
        return written && !full
    }

    /**
     * Spec 167 D15/D16: adds [keys] to the hidden title on profile [profileId] that shares one with them (an id
     * TMDB gave after the hide was stored; entries it joins become one), in one read-modify-write; a title not hidden there stays shown, so
     * an unhide made meanwhile is never undone. Stored keys come first, so the key cap drops a new one first. Same
     * results as [unhideTitle]; nothing listed is a success.
     */
    suspend fun extendHiddenTitle(profileId: Int, keys: Collection<String>): Boolean {
        val extra = storableKeys(keys)
        if (extra.isEmpty()) return true
        return updateHidden(profileId) { hidden ->
            val same = hidden.filter { it.sharesKeyWith(extra) }
            val first = same.firstOrNull() ?: return@updateHidden hidden
            val merged = first.copy(keys = (same.flatMap { it.keys } + extra).distinct().take(MAX_HIDDEN_KEYS))
            // An unchanged list is not written (updateHidden).
            hidden.mapNotNull { entry -> if (entry === first) merged else entry.takeUnless { it in same } }
        }
    }

    /**
     * Spec 167 C: shows again, on profile [profileId], every hidden title sharing a key with [keys]
     * (the title's page, or the editor's chip: written at once). Same read-modify-write and results as
     * [hideTitle]; nothing listed is a success.
     */
    suspend fun unhideTitle(profileId: Int, keys: Collection<String>): Boolean =
        updateHidden(profileId) { hidden -> hidden.filterNot { it.sharesKeyWith(keys) } }

    // Control characters encode as 6-char escapes, quotes and backslashes as 2, past the size budget: a key
    // holding any is refused (a name only loses its control characters: quotes in a name fit the budget).
    private fun storableKeys(keys: Collection<String>): List<String> = keys
        .filter { key ->
            key.isNotBlank() && key.length <= MAX_HIDDEN_FIELD_CHARS &&
                key.none { it.isISOControl() || it == '"' || it == '\\' }
        }
        .distinct()
        .take(MAX_HIDDEN_KEYS)

    private suspend fun updateHidden(profileId: Int, change: (List<HiddenTitle>) -> List<HiddenTitle>): Boolean = try {
        var readable = false
        factory.get(profileId, FEATURE).edit { prefs ->
            val read = decode(prefs)
            readable = read is ContentFilterRead.Stored
            if (read is ContentFilterRead.Stored) {
                val next = change(read.settings.hiddenTitles)
                if (next != read.settings.hiddenTitles) put(prefs, read.settings.copy(hiddenTitles = next))
            }
        }
        readable
    } catch (e: IOException) {
        Log.w(TAG, "Hidden titles not saved: ${e.javaClass.simpleName}")
        false
    }

    private fun put(prefs: MutablePreferences, settings: ContentFilterSettings) {
        if (settings == ContentFilterSettings()) {
            prefs.remove(SETTINGS)
        } else {
            prefs[SETTINGS] = localStoreJson.encodeToString(ContentFilterSettings.serializer(), settings)
        }
    }

    companion object {
        private const val TAG = "ProfileContentFilterStore"
        const val FEATURE = "profile_content_filters"
        const val PRIMARY_PROFILE_ID = 1

        /** Far above any editor-made value (built-in pack ids, word lists, a few own packs); larger is damage. */
        internal const val MAX_STORED_CHARS = 256 * 1024

        /**
         * Spec 167 C: hidden titles per profile, keys per title, and chars per key or name; at most about
         * 200 x (6 x 100 + a 100-char name of 2-char escapes + quoting) = ~180 K chars, under [MAX_STORED_CHARS].
         */
        internal const val MAX_HIDDEN_TITLES = 200
        internal const val MAX_HIDDEN_KEYS = 6
        internal const val MAX_HIDDEN_FIELD_CHARS = 100

        private val SETTINGS = stringPreferencesKey("settings")

        internal fun decode(prefs: Preferences): ContentFilterRead {
            val raw = prefs[SETTINGS] ?: return ContentFilterRead.Stored(ContentFilterSettings())
            if (raw.length > MAX_STORED_CHARS) {
                Log.w(TAG, "Content filters unreadable: ${raw.length} chars")
                return ContentFilterRead.Unreadable
            }
            return try {
                ContentFilterRead.Stored(localStoreJson.decodeFromString(ContentFilterSettings.serializer(), raw))
            } catch (e: IllegalArgumentException) { // includes SerializationException (KT-JSON-04)
                Log.w(TAG, "Content filters unreadable: ${e.javaClass.simpleName}")
                ContentFilterRead.Unreadable
            }
        }
    }
}
