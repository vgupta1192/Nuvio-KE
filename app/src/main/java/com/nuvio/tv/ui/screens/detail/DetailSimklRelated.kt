package com.nuvio.tv.ui.screens.detail

import com.nuvio.tv.core.tracking.TrackingProviderRegistry
import com.nuvio.tv.core.tracking.parseTrackingExternalIds
import com.nuvio.tv.data.local.ContinueWatchingSettingsDataStore
import com.nuvio.tv.data.simkl.RelatedTitlesSource
import com.nuvio.tv.data.simkl.SimklRelated
import com.nuvio.tv.data.simkl.simklRedirectQuery
import com.nuvio.tv.data.wetrakr.WeTrakrRelated
import com.nuvio.tv.data.wetrakr.weTrakrLookup
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaPreview
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** How long More like this waits for the tracker before falling back to TMDB's list (Spec 106 S4b, Spec 166 W3b). */
internal const val SIMKL_RELATED_TIMEOUT_MS = 10_000L

/** A tracker's More like this: its [items] and the label they carry ([source]). */
data class DetailTrackerRelated(val source: MoreLikeThisSource, val items: List<MetaPreview>)

/**
 * The detail page's More like this from the active profile's effective tracker source (chosen in Settings › Trackers,
 * Spec 106 E6 / Spec 166 A6, and that tracker connected): Simkl's (S4b, F4) or WeTrakr's (W3b, F7). Null = no tracker
 * is the source (the caller loads TMDB's list); empty items = the tracker had nothing, could not be reached in
 * [timeoutMs], or knows no id of the title (the caller falls back to TMDB's list). Anything else the tracker's side
 * throws (not an IOException) propagates, as the TMDB path's settings read does. The connection is read as it stands:
 * right after app start, before the account store has answered, it reads as signed out and TMDB's list shows
 * (reopening the title picks the tracker).
 */
class DetailSimklRelated internal constructor(
    private val settings: ContinueWatchingSettingsDataStore,
    private val registry: TrackingProviderRegistry,
    private val related: SimklRelated,
    private val weTrakr: WeTrakrRelated,
    private val timeoutMs: Long
) {
    @Inject
    constructor(
        settings: ContinueWatchingSettingsDataStore,
        registry: TrackingProviderRegistry,
        related: SimklRelated,
        weTrakr: WeTrakrRelated
    ) : this(settings, registry, related, weTrakr, SIMKL_RELATED_TIMEOUT_MS)

    suspend fun load(meta: Meta): DetailTrackerRelated? =
        when (settings.relatedTitlesSource.first().effective(registry.connectedProviderIds())) {
            RelatedTitlesSource.TMDB -> null
            RelatedTitlesSource.SIMKL -> DetailTrackerRelated(MoreLikeThisSource.SIMKL, fromSimkl(meta))
            RelatedTitlesSource.WETRAKR -> DetailTrackerRelated(MoreLikeThisSource.WETRAKR, fromWeTrakr(meta))
        }

    private suspend fun fromSimkl(meta: Meta): List<MetaPreview> {
        // An addon's own id (none Simkl can look up) falls back to the title's IMDb id.
        val itemId = meta.id.takeIf { simklRedirectQuery(parseTrackingExternalIds(it), isMovie = false) != null }
            ?: meta.imdbId ?: meta.id
        val anime = settings.activeSimklAnimeSeasons.first()
        return withTimeoutOrNull(timeoutMs) { related.related(itemId, meta.apiType, anime) }.orEmpty()
    }

    private suspend fun fromWeTrakr(meta: Meta): List<MetaPreview> {
        // An id WeTrakr cannot look up (an addon's own, kitsu:, mal:) falls back to the title's IMDb id.
        val itemId = meta.id.takeIf { weTrakrLookup(it) != null } ?: meta.imdbId ?: return emptyList()
        return withTimeoutOrNull(timeoutMs) { weTrakr.related(itemId, meta.apiType) }.orEmpty()
    }
}
