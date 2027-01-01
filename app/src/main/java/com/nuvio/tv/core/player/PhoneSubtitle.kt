package com.nuvio.tv.core.player

import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.flow.update

/** The video [com.nuvio.tv.data.local.PhoneSubtitleStore] files a sent subtitle under: what plays now. */
internal fun PlayerRuntimeController.phoneSubtitleVideoId(): String =
    currentVideoId?.takeIf { it.isNotBlank() } ?: contentId?.takeIf { it.isNotBlank() } ?: currentStreamUrl

/** A phone sent [subtitle] for [videoId]: picked at once while that still plays; else only stored, for its next start. */
internal fun PlayerRuntimeController.phoneSubtitleArrived(videoId: String, subtitle: Subtitle) {
    if (videoId != phoneSubtitleVideoId()) return
    // The file it replaces is gone.
    if (trackSelection.secondSubtitle?.phone == true) turnSecondSubtitleOff()
    trackSelection.phoneSubtitleHere = true
    _uiState.update { it.copy(phoneSubtitle = subtitle, phoneSubtitleArrivals = it.phoneSubtitleArrivals + 1) }
    pickAddonSubtitle(subtitle)
}
