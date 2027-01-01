package com.nuvio.tv.core.di

import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.auth.installAuthRefreshRetryValidator
import com.nuvio.tv.core.network.BackendRateLimitCoordinator
import com.nuvio.tv.core.network.BackendRateLimitPlugin
import com.nuvio.tv.core.network.backendRetryDelayMillis
import com.nuvio.tv.core.network.isRetryableBackendResponse
import com.nuvio.tv.core.network.isSafeBackendRetryRequest
import com.nuvio.tv.core.network.access.AccessHeaderInterceptor
import com.nuvio.tv.core.network.dns.AppDns
import com.nuvio.tv.core.util.StartupLatencyTrace
import com.nuvio.tv.data.local.ServerConfigurationStore
import com.nuvio.tv.domain.model.ServerConfiguration
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.storage.Storage
import io.github.jan.supabase.storage.storage
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object SupabaseModule {

    @Provides
    @Singleton
    fun provideActiveServerConfiguration(
        configurationStore: ServerConfigurationStore
    ): ServerConfiguration = configurationStore.loadActive()

    @Provides
    @Singleton
    @OptIn(SupabaseInternal::class)
    fun provideSupabaseClient(
        serverConfiguration: ServerConfiguration
    ): SupabaseClient = runBlocking(Dispatchers.IO) {
        // Spec 177 S1: this provider blocks the calling thread (main, when AuthManager is built in
        // Application.onCreate) until the client is ready, so it is a candidate for the cold-start
        // cost between `app_create_start` and `app_injected`.
        StartupLatencyTrace.mark("supabase_client_start")
        val userAgent = "NuvioTV/${BuildConfig.VERSION_NAME.ifBlank { "dev" }}"
        val rateLimitCoordinator = BackendRateLimitCoordinator()
        val client = createSupabaseClient(
            supabaseUrl = serverConfiguration.backendUrl,
            supabaseKey = serverConfiguration.publishableKey
        ) {
            // Spec 97 A3/N3: the OkHttp engine the SDK would pick anyway (the only one on the classpath),
            // plus a saved site's secret headers per hop and the app resolver (Private DNS). Not
            // `preconfigured`: that would bring @BackendAuth's application interceptors.
            httpEngine = OkHttp.create {
                config { dns(AppDns) }
                addNetworkInterceptor(AccessHeaderInterceptor)
            }
            httpConfig {
                install(BackendRateLimitPlugin) {
                    coordinator = rateLimitCoordinator
                }
                install(HttpRequestRetry) {
                    retryIf(maxRetries = 1) { request, response ->
                        isSafeBackendRetryRequest(
                            method = request.method.value,
                            encodedPath = request.url.encodedPath
                        ) && isRetryableBackendResponse(response.status.value)
                    }
                    delayMillis(respectRetryAfterHeader = false) { retryCount ->
                        val retryResponse = response
                        if (retryResponse != null && isRetryableBackendResponse(retryResponse.status.value)) {
                            backendRetryDelayMillis(
                                retryCount = retryCount,
                                retryAfterHeader = retryResponse.headers[HttpHeaders.RetryAfter]
                            )
                        } else {
                            0L
                        }
                    }
                }
                defaultRequest {
                    headers.append(HttpHeaders.UserAgent, userAgent)
                }
                installAuthRefreshRetryValidator()
            }
            install(Auth) {
                alwaysAutoRefresh = true
                // AuthManager runs the restore in a job it can cancel at sign-out (Spec 162 S6 F3).
                autoLoadFromStorage = false
                autoSaveToStorage = true
                enableLifecycleCallbacks = false
            }
            install(Postgrest)
            install(Storage)
        }
        StartupLatencyTrace.mark("supabase_client_ready")
        client
    }


    @Provides
    @Singleton
    fun provideSupabaseAuth(client: SupabaseClient): Auth = client.auth

    @Provides
    @Singleton
    fun provideSupabasePostgrest(client: SupabaseClient): Postgrest = client.postgrest

    @Provides
    @Singleton
    fun provideSupabaseStorage(client: SupabaseClient): Storage = client.storage
}
