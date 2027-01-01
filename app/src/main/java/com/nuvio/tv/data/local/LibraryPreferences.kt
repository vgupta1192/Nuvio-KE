package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.sync.library.LibrarySyncLocalStore
import com.nuvio.tv.domain.model.LibraryDeltaApplyResult
import com.nuvio.tv.domain.model.LibraryDeltaEvent
import com.nuvio.tv.domain.model.LibrarySnapshotApplyResult
import com.nuvio.tv.domain.model.LibrarySyncKey
import com.nuvio.tv.domain.model.LibrarySyncReducer
import com.nuvio.tv.domain.model.LibrarySyncState
import com.nuvio.tv.domain.model.SavedLibraryItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.serialization.KSerializer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryPreferences @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) : LibrarySyncLocalStore {
    private val libraryItemsKey = stringSetPreferencesKey("library_items")
    private val sortOptionKey = stringPreferencesKey("library_sort_option")
    private val lastSelectedTypeKey = stringPreferencesKey("library_last_selected_type")
    private val deltaCursorKey = longPreferencesKey("library_delta_cursor")
    private val deltaInitializedKey = booleanPreferencesKey("library_delta_initialized")
    private val pendingUpsertKeysKey = stringSetPreferencesKey("library_pending_upserts")
    private val pendingDeleteKeysKey = stringSetPreferencesKey("library_pending_deletes")
    private val mutationRevisionKey = longPreferencesKey("library_mutation_revision")

    private fun store(profileId: Int = profileManager.activeProfileId.value) =
        factory.get(profileId, FEATURE)

    val sortOption: Flow<String?> = profileManager.activeProfileId.flatMapLatest { profileId ->
        factory.get(profileId, FEATURE).data.map { preferences ->
            preferences[sortOptionKey]
        }
    }

    /** The three raw sets the visible items depend on (sanitize drops pending deletes). */
    private data class RawItemSets(val items: Set<String>?, val upserts: Set<String>?, val deletes: Set<String>?)

    private val decodeItems = LastDecoded<RawItemSets, List<SavedLibraryItem>> { raw ->
        LibrarySyncReducer.sanitize(
            LibrarySyncState(
                items = decodeSet(raw.items, SavedLibraryItem.serializer()),
                pendingUpsertKeys = decodeSet(raw.upserts, LibrarySyncKey.serializer()),
                pendingDeleteKeys = decodeSet(raw.deletes, LibrarySyncKey.serializer())
            )
        ).items
    }

    // Spec 180 S4: decoded off Main, only when one of the three sets changed (not on a sort or cursor
    // edit), and once per change for every collector (isInLibrary included).
    val libraryItems: Flow<List<SavedLibraryItem>> =
        profileManager.activeProfileId.flatMapLatest { profileId ->
            factory.get(profileId, FEATURE).data
                .map { RawItemSets(it[libraryItemsKey], it[pendingUpsertKeysKey], it[pendingDeleteKeysKey]) }
                .distinctUntilChanged()
                .map { decodeItems(it) }
        }.flowOn(Dispatchers.Default)

    suspend fun setSortOption(key: String) {
        store().edit { preferences ->
            preferences[sortOptionKey] = key
        }
    }

    val lastSelectedType: Flow<String?> = profileManager.activeProfileId.flatMapLatest { profileId ->
        factory.get(profileId, FEATURE).data.map { preferences ->
            preferences[lastSelectedTypeKey]
        }
    }

    suspend fun setLastSelectedType(key: String) {
        store().edit { preferences ->
            preferences[lastSelectedTypeKey] = key
        }
    }

    fun isInLibrary(itemId: String, itemType: String): Flow<Boolean> {
        return libraryItems.map { items ->
            items.any { item ->
                item.id == itemId && item.type.equals(itemType, ignoreCase = true)
            }
        }.distinctUntilChanged()
    }

    suspend fun containsItem(
        itemId: String,
        itemType: String,
        profileId: Int = profileManager.activeProfileId.value
    ): Boolean {
        return getSyncState(profileId).items.any { item ->
            item.id == itemId && item.type.equals(itemType, ignoreCase = true)
        }
    }

    suspend fun addItem(
        item: SavedLibraryItem,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        store(profileId).edit { preferences ->
            val updated = LibrarySyncReducer.upsertLocal(
                state = preferences.toLibrarySyncState(),
                item = item,
                nowEpochMs = System.currentTimeMillis()
            )
            preferences.writeLibrarySyncState(updated)
        }
    }

    suspend fun removeItem(
        itemId: String,
        itemType: String,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        store(profileId).edit { preferences ->
            val updated = LibrarySyncReducer.deleteLocal(
                state = preferences.toLibrarySyncState(),
                contentId = itemId,
                contentType = itemType
            )
            preferences.writeLibrarySyncState(updated)
        }
    }

    /**
     * Removes every item [select] picks from [profileId]'s library in one edit (each a pending delete for the Nuvio
     * sync, as [removeItem]). One edit, so a failure removes none (Library transfer Move, Spec 104 S4c).
     */
    suspend fun removeItemsWhere(profileId: Int, select: (SavedLibraryItem) -> Boolean) {
        store(profileId).edit { preferences ->
            val state = preferences.toLibrarySyncState()
            val picked = state.items.filter(select)
            if (picked.isEmpty()) return@edit
            val updated = picked.fold(state) { current, item ->
                LibrarySyncReducer.deleteLocal(state = current, contentId = item.id, contentType = item.type)
            }
            preferences.writeLibrarySyncState(updated)
        }
    }

    suspend fun getAllItems(
        profileId: Int = profileManager.activeProfileId.value
    ): List<SavedLibraryItem> {
        return getSyncState(profileId).items
    }

    /** A clear-logo found for the library item [id] of [type] (matched ignoring case). */
    data class LogoUpdate(val id: String, val type: String, val logo: String)

    /**
     * Sets every logo in [updates] in one edit (Spec 180 S5: one store rewrite per hydration pass, not
     * one per logo). Applied in order, so the result equals one edit per update.
     */
    suspend fun updateLogos(
        updates: List<LogoUpdate>,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        if (updates.isEmpty()) return
        store(profileId).edit { preferences ->
            val state = preferences.toLibrarySyncState()
            val updatedItems = updates.fold(state.items) { items, update ->
                items.map { item ->
                    if (item.id == update.id && item.type.equals(update.type, ignoreCase = true)) {
                        item.copy(logo = update.logo)
                    } else {
                        item
                    }
                }
            }
            preferences.writeLibrarySyncState(state.copy(items = updatedItems))
        }
    }

    override suspend fun getSyncState(profileId: Int): LibrarySyncState {
        return store(profileId).data.first().toLibrarySyncState()
    }

    override suspend fun applyRemoteSnapshot(
        profileId: Int,
        remoteItems: Collection<SavedLibraryItem>,
        cursorEventId: Long
    ): LibrarySnapshotApplyResult {
        lateinit var result: LibrarySnapshotApplyResult
        store(profileId).edit { preferences ->
            result = LibrarySyncReducer.applySnapshot(
                state = preferences.toLibrarySyncState(),
                remoteItems = remoteItems,
                cursorEventId = cursorEventId
            )
            preferences.writeLibrarySyncState(result.state)
        }
        return result
    }

    override suspend fun applyRemoteDelta(
        profileId: Int,
        events: Collection<LibraryDeltaEvent>
    ): LibraryDeltaApplyResult {
        lateinit var result: LibraryDeltaApplyResult
        store(profileId).edit { preferences ->
            result = LibrarySyncReducer.applyDelta(
                state = preferences.toLibrarySyncState(),
                events = events
            )
            preferences.writeLibrarySyncState(result.state)
        }
        return result
    }

    override suspend fun queueAllItemsForPush(profileId: Int): LibrarySyncState {
        lateinit var result: LibrarySyncState
        store(profileId).edit { preferences ->
            result = LibrarySyncReducer.queueAllItemsForPush(
                preferences.toLibrarySyncState()
            )
            preferences.writeLibrarySyncState(result)
        }
        return result
    }

    override suspend fun acknowledgePush(
        profileId: Int,
        expectedMutationRevision: Long
    ): Boolean {
        var acknowledged = false
        store(profileId).edit { preferences ->
            val updated = LibrarySyncReducer.acknowledgePush(
                state = preferences.toLibrarySyncState(),
                expectedMutationRevision = expectedMutationRevision
            )
            if (updated != null) {
                preferences.writeLibrarySyncState(updated)
                acknowledged = true
            }
        }
        return acknowledged
    }

    private fun Preferences.toLibrarySyncState(): LibrarySyncState {
        return LibrarySyncReducer.sanitize(
            LibrarySyncState(
                items = decodeSet(this[libraryItemsKey], SavedLibraryItem.serializer()),
                deltaCursorEventId = this[deltaCursorKey] ?: 0L,
                deltaInitialized = this[deltaInitializedKey] ?: false,
                pendingUpsertKeys = decodeSet(this[pendingUpsertKeysKey], LibrarySyncKey.serializer()),
                pendingDeleteKeys = decodeSet(this[pendingDeleteKeysKey], LibrarySyncKey.serializer()),
                mutationRevision = this[mutationRevisionKey] ?: 0L
            )
        )
    }

    private fun MutablePreferences.writeLibrarySyncState(state: LibrarySyncState) {
        val sanitized = LibrarySyncReducer.sanitize(state)
        this[libraryItemsKey] = encodeSet(sanitized.items, SavedLibraryItem.serializer())
        this[deltaCursorKey] = sanitized.deltaCursorEventId
        this[deltaInitializedKey] = sanitized.deltaInitialized
        this[pendingUpsertKeysKey] = encodeSet(sanitized.pendingUpsertKeys, LibrarySyncKey.serializer())
        this[pendingDeleteKeysKey] = encodeSet(sanitized.pendingDeleteKeys, LibrarySyncKey.serializer())
        this[mutationRevisionKey] = sanitized.mutationRevision
    }

    private fun <T> encodeSet(values: List<T>, serializer: KSerializer<T>): Set<String> =
        values.map { localStoreJson.encodeToString(serializer, it) }.toSet()

    private fun <T> decodeSet(raw: Set<String>?, serializer: KSerializer<T>): List<T> {
        return raw.orEmpty().mapNotNull { value ->
            runCatching { localStoreJson.decodeFromString(serializer, value) }.getOrNull()
        }
    }

    private companion object {
        const val FEATURE = "library_preferences"
    }
}
