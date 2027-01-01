package com.nuvio.tv.data.remote.api

import com.nuvio.tv.core.di.UntrustedBodyCap
import com.nuvio.tv.data.remote.dto.AddonManifestDto
import com.nuvio.tv.data.remote.dto.CatalogResponseDto
import com.nuvio.tv.data.remote.dto.MetaResponseDto
import com.nuvio.tv.data.remote.dto.StreamResponseDto
import com.nuvio.tv.data.remote.dto.SubtitleResponseDto
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Tag
import retrofit2.http.Url

interface AddonApi {

    /** [cacheControl] as in [getStreams]. */
    @GET
    suspend fun getManifest(
        @Url manifestUrl: String,
        @Header("Cache-Control") cacheControl: String? = null
    ): Response<AddonManifestDto>

    @GET
    suspend fun getCatalog(@Url catalogUrl: String): Response<CatalogResponseDto>

    /**
     * [bodyCap] raises the untrusted-response guard's 2 MB cap for meta only (Spec 82).
     * [cacheControl] as in [getStreams].
     */
    @GET
    suspend fun getMeta(
        @Url metaUrl: String,
        @Tag bodyCap: UntrustedBodyCap = UntrustedBodyCap.META,
        @Header("Cache-Control") cacheControl: String? = null
    ): Response<MetaResponseDto>

    /**
     * [userAgent] null sends the app's own UA (Retrofit omits a null @Header). [bodyCap]
     * raises the 2 MB cap for stream lists (Spec 84 A5). [cacheControl] = [ASK_ADDON] on a refresh
     * asks the addon even while the HTTP disk cache holds an answer inside its max-age (Spec 219 L15-02).
     */
    @GET
    suspend fun getStreams(
        @Url streamUrl: String,
        @Header("User-Agent") userAgent: String?,
        @Tag bodyCap: UntrustedBodyCap = UntrustedBodyCap.STREAMS,
        @Header("Cache-Control") cacheControl: String? = null
    ): Response<StreamResponseDto>

    @GET
    suspend fun getSubtitles(@Url subtitleUrl: String): Response<SubtitleResponseDto>

    companion object {
        /** The `Cache-Control` request value that has the cache check with the addon before it answers. */
        const val ASK_ADDON = "no-cache"
    }
}
