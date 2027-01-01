package com.nuvio.tv.domain.repository

import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.domain.model.CatalogRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Semaphore

interface CatalogRepository {
    /**
     * One addon catalog page, filtered for the active profile's rating cap and, with [packGate], its
     * content filters (Spec 117 P5). Home passes `packGate = false`: it applies the packs when it
     * draws (P5b). With [networkLimit], each network call takes one of its permits; stored rows are
     * emitted without one.
     */
    fun getCatalog(
        addonBaseUrl: String,
        addonId: String,
        addonName: String,
        catalogId: String,
        catalogName: String,
        type: String,
        skip: Int = 0,
        skipStep: Int = 100,
        extraArgs: Map<String, String> = emptyMap(),
        supportsSkip: Boolean = false,
        packGate: Boolean = true,
        networkLimit: Semaphore? = null
    ): Flow<NetworkResult<CatalogRow>>

    /**
     * Drops every catalogue cache layer this repository owns: the in-memory
     * freshness LRU and the persistent first-paint disk cache (map plus
     * backing file). Used by the Settings clear-cache action; subsequent
     * catalogue reads go to the network.
     */
    suspend fun clearCaches()
}
