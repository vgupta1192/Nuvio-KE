package com.nuvio.tv.core.tmdb

import kotlinx.coroutines.withTimeoutOrNull

private const val LOOKUP_ID_TIMEOUT_MS = 5_000L

/**
 * The id a title's addon meta is asked for, and cached, under: the IMDb id of a `tmdb:` [itemId], else the
 * id as given (also when TMDB knows no IMDb id or does not answer in time, so a blocked TMDB does not stall
 * the caller). Details and every prefetch for it resolve through here, so they share one cached meta.
 */
suspend fun TmdbService.metaLookupId(itemId: String, itemType: String): String {
    val raw = itemId.trim()
    if (!raw.startsWith("tmdb:", ignoreCase = true)) return raw
    val tmdbId = raw.substringAfter(':').substringBefore(':').toIntOrNull() ?: return raw
    return withTimeoutOrNull(LOOKUP_ID_TIMEOUT_MS) { tmdbToImdb(tmdbId, itemType) }
        ?.takeIf { it.isNotBlank() }
        ?: raw
}
