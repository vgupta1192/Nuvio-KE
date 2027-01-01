package com.nuvio.tv.ui.screens.settings.trackers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.mdblist.MdbListHomeIndex
import com.nuvio.tv.data.mdblist.MdbListHomeList
import com.nuvio.tv.data.mdblist.MdbListHomeRows
import com.nuvio.tv.data.wetrakr.WeTrakrHomeList
import com.nuvio.tv.data.wetrakr.WeTrakrHomeRows
import com.nuvio.tv.ui.screens.addon.AddonManagementAccess
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** The Lists on Home row's "6 of 9 lists shown": every Home row of one tracker (MDBList's watchlist included, D33). */
data class ListsOnHomeUi(val shown: Int, val total: Int)

/** [index]'s rows (the watchlist, then every list) counted against the hidden [disabledKeys]. */
internal fun listsOnHomeUi(index: MdbListHomeIndex, disabledKeys: Collection<String>): ListsOnHomeUi =
    countShown(listOf(MdbListHomeList.WATCHLIST_KEY) + index.lists.map { it.key }, disabledKeys)

/** WeTrakr's rows (its lists; no watchlist row, Spec 166 W3e) counted against the hidden [disabledKeys]. */
internal fun weTrakrListsOnHomeUi(lists: List<WeTrakrHomeList>, disabledKeys: Collection<String>): ListsOnHomeUi =
    countShown(lists.map { it.key }, disabledKeys)

private fun countShown(keys: List<String>, disabledKeys: Collection<String>): ListsOnHomeUi {
    val hidden = disabledKeys.toSet()
    return ListsOnHomeUi(shown = keys.count { it !in hidden }, total = keys.size)
}

/** Each tracker's row: none on a [readOnly] profile, none for a tracker without Home rows (no index, or no WeTrakr list). */
internal fun listsOnHomeByTracker(
    mdbList: MdbListHomeIndex?,
    weTrakr: List<WeTrakrHomeList>?,
    disabledKeys: Collection<String>,
    readOnly: Boolean
): Map<TrackingProviderId, ListsOnHomeUi> = if (readOnly) {
    emptyMap()
} else {
    buildMap {
        mdbList?.let { put(TrackingProviderId.MDBLIST, listsOnHomeUi(it, disabledKeys)) }
        // No lists = no WeTrakr Home rows (MDBList's always has its watchlist).
        weTrakr?.takeIf { it.isNotEmpty() }?.let { put(TrackingProviderId.WETRAKR, weTrakrListsOnHomeUi(it, disabledKeys)) }
    }
}

/**
 * The "Lists on Home" row of MDBList's and WeTrakr's account panels (Spec 105 S5b2, A2/E3; Spec 166 A2), which opens
 * Home catalog order, by tracker: no entry (no row) while the profile has none of that tracker's Home rows (signed out,
 * rating-capped, index not read yet), and none at all while the profile edits the primary's Home order (read-only, as
 * Content's Home catalog order row). Reads the indexes the Home rows already hold: no request.
 */
@HiltViewModel
class ListsOnHomeViewModel @Inject constructor(
    mdbListRows: MdbListHomeRows,
    weTrakrRows: WeTrakrHomeRows,
    layout: LayoutPreferenceDataStore,
    profileManager: ProfileManager
) : ViewModel() {

    val uiState: StateFlow<Map<TrackingProviderId, ListsOnHomeUi>> = combine(
        mdbListRows.index(),
        weTrakrRows.index(),
        layout.disabledHomeCatalogKeys,
        profileManager.profiles,
        profileManager.activeProfileId
    ) { mdbList, weTrakr, disabled, profiles, activeId ->
        listsOnHomeByTracker(mdbList, weTrakr, disabled, AddonManagementAccess.isReadOnly(profiles.find { it.id == activeId }))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyMap())

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
