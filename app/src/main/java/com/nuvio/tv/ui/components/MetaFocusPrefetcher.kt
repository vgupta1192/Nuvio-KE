package com.nuvio.tv.ui.components

import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.core.tmdb.metaLookupId
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.repository.MetaRepository
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch

/**
 * Warms the MetaRepository cache when a poster card gains focus, so the detail screen opens
 * instantly. Shared by the poster-grid ViewModels (Search/Discover, Library). Also reads a title's
 * backdrop from that cache, or fetches it (the Detail hand-off; the Library hero, Spec 170).
 *
 * Inject into a ViewModel via Hilt and call [bind] from the VM's init with `viewModelScope`
 * (same shape as PosterOptionsController); each injection is its own instance.
 */
class MetaFocusPrefetcher @Inject constructor(
    private val metaRepository: MetaRepository,
    private val tmdbService: TmdbService
) {
    /** "type|card id" to the id its meta was fetched under, where the two differ ([metaLookupId]). */
    private val lookupIds = ConcurrentHashMap<String, String>()
    private var scope: CoroutineScope? = null
    private var prefetchJob: Job? = null
    private var inFlightId: String? = null

    fun bind(scope: CoroutineScope) {
        if (this.scope != null) return
        this.scope = scope
    }

    /**
     * Debounced so rapid D-pad scrolling doesn't fetch every card it passes. Asks on each focus: the repository
     * answers a warm title from its cache, and only it knows when that cache was dropped.
     */
    fun prefetchOnFocus(id: String, type: String) {
        val launchScope = scope ?: return
        if (id.isBlank()) return
        // Refocusing the card whose fetch is already pending or running keeps that fetch.
        if (id == inFlightId && prefetchJob?.isActive == true) return
        prefetchJob?.cancel()
        inFlightId = id
        prefetchJob = launchScope.launch {
            delay(FOCUS_DEBOUNCE_MS)
            fetch(id, type)
        }
    }

    /** Backdrop URL of a previously fetched meta, or null. */
    fun cachedBackdrop(id: String, type: String): String? =
        cachedMeta(id, type)?.backdropUrl

    /**
     * Real landscape art of a previously fetched meta, or null (Spec 170: the Library hero). Unlike
     * [cachedBackdrop] it never falls back to the poster.
     */
    fun cachedLandscapeBackdrop(id: String, type: String): String? =
        cachedMeta(id, type)?.landscapeBackdropUrl

    /**
     * As [cachedLandscapeBackdrop], fetching the meta (cache first) with the prefetch's request shape, so
     * the repository joins a prefetch already in flight for the title.
     */
    suspend fun landscapeBackdrop(id: String, type: String): String? =
        (fetch(id, type) as? NetworkResult.Success)?.data?.landscapeBackdropUrl

    private fun cachedMeta(id: String, type: String): Meta? =
        metaRepository.getCachedMeta(type, lookupIds["$type|$id"] ?: id)

    private suspend fun fetch(id: String, type: String): NetworkResult<Meta>? {
        val lookupId = tmdbService.metaLookupId(id, type)
        if (lookupId != id) lookupIds["$type|$id"] = lookupId
        return metaRepository.getMetaFromAllAddons(type = type, id = lookupId).firstOrNull { it !is NetworkResult.Loading }
    }

    private companion object {
        const val FOCUS_DEBOUNCE_MS = 150L
    }
}
