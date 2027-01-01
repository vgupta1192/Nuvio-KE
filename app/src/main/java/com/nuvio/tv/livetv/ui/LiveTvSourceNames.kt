package com.nuvio.tv.livetv.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.nuvio.tv.R
import com.nuvio.tv.core.util.UiStrings
import com.nuvio.tv.core.util.contextUiStrings
import com.nuvio.tv.livetv.source.ChannelPack
import com.nuvio.tv.livetv.source.LiveSourceManager

/**
 * The name source [id] shows (Spec 192 T1c.3). A preset source still under the English name it was stored with
 * (Broadcasters, the channel pack, a country preset guide) is named in the app language; any other name, a renamed
 * preset included, is shown as stored (it is the household's or the source's own).
 */
internal fun shownSourceName(id: String, stored: String, s: UiStrings): String {
    if (id == LiveSourceManager.PRESET_ID && stored == LiveSourceManager.PRESET_NAME) {
        return s.get(R.string.live_tv_source_broadcasters)
    }
    if (id == ChannelPack.SOURCE_ID && stored == ChannelPack.NAME) return s.get(R.string.live_tv_source_channel_pack)
    val preset = LiveSourceManager.PRESET_COUNTRY_GUIDES[id]
    val country = preset?.country
    if (preset != null && country != null && preset.name == stored) {
        return s.get(R.string.live_tv_guide_preset_name, stored.substringBefore(' '), LiveTvModel.countryName(country))
    }
    return stored
}

/** [shownSourceName] in composition. */
@Composable
internal fun sourceNameText(id: String, stored: String): String {
    val context = LocalContext.current
    return remember(context, id, stored) { shownSourceName(id, stored, contextUiStrings(context)) }
}
