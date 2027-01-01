package com.nuvio.tv.domain.repository

import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.domain.model.Meta
import kotlinx.coroutines.flow.Flow

interface MetaRepository {
    fun getMeta(
        addonBaseUrl: String,
        type: String,
        id: String
    ): Flow<NetworkResult<Meta>>
    
    /**
     * The first installed addon's meta for the title, asked in order. [sourceAddonBaseUrl]: the addon the
     * caller's data came from; reaching it ends the lookup with [NetworkResult.SOURCE_SUFFICIENT_CODE],
     * or as a retryable failure when an addon ahead of it failed.
     * [alreadyAskedBaseUrl]: an addon whose [getMeta] for this title just failed; that answer is reused
     * instead of asking it again.
     */
    fun getMetaFromAllAddons(
        type: String,
        id: String,
        sourceAddonBaseUrl: String? = null,
        alreadyAskedBaseUrl: String? = null
    ): Flow<NetworkResult<Meta>>

    fun getMetaFromPrimaryAddon(
        type: String,
        id: String
    ): Flow<NetworkResult<Meta>>

    /**
     * Returns cached meta if available (no network call). Useful for
     * reading backdrop URLs synchronously before navigation.
     */
    fun getCachedMeta(type: String, id: String): Meta?
    
    fun clearCache()
}
