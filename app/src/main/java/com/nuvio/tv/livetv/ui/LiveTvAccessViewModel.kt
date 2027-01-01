package com.nuvio.tv.livetv.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.livetv.data.ProfileLiveChannelsStore
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** Whose Live TV the routes show (Spec 220 D10): asked before the route's own ViewModel is made. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class LiveTvAccessViewModel @Inject constructor(
    profileManager: ProfileManager,
    channelsStore: ProfileLiveChannelsStore
) : ViewModel() {
    /** The active profile's stored id; null while it loads. */
    val profileId: StateFlow<Int?> = profileManager.storedActiveProfileId

    /** Its name, for the screen that says its channels are not chosen yet; empty while it loads. */
    val profileName: StateFlow<String> = combine(profileId, profileManager.profiles) { id, profiles ->
        profiles.firstOrNull { it.id == id }?.name.orEmpty()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** Whether that profile may open Sources: not one with a channel limit. Null while it or its limit loads. */
    val sourcesAllowed: StateFlow<Boolean?> = profileId
        .flatMapLatest { id -> if (id == null) flowOf(null) else channelsStore.limitFor(id).map { !it.limited } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
}
