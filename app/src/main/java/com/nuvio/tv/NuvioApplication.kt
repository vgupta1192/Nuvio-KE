package com.nuvio.tv

import android.app.Application
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.imageLoader

import com.nuvio.tv.core.backup.RestoreApplier
import com.nuvio.tv.core.backup.RestoreNoticeToast
import com.nuvio.tv.core.diagnostics.LastExitReason
import com.nuvio.tv.core.report.CrashRecorder
import com.nuvio.tv.core.report.ReportStorage
import com.nuvio.tv.core.network.access.AccessHeaderStore
import com.nuvio.tv.core.network.dns.PrivateDnsSettings
import com.nuvio.tv.core.runtime.LegacyFeatureDataCleanup
import com.nuvio.tv.core.sync.StartupSyncService
import com.nuvio.tv.core.util.MemoryDiagnostics
import com.nuvio.tv.core.util.StartupLatencyTrace
import dagger.hilt.android.HiltAndroidApp
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class NuvioApplication : Application(), SingletonImageLoader.Factory {

    // Spec 97 A4/N4: first, so their construction (which makes them every client's access-header
    // and Private DNS source) comes before the injections below can start a request (Dagger
    // injects fields in order).
    @Inject lateinit var accessHeaderStore: AccessHeaderStore
    @Inject lateinit var privateDnsSettings: PrivateDnsSettings

    // No direct reads; injected so its init (auth-state collector driving the startup pull)
    // starts at process start rather than at first Activity injection.
    @Inject lateinit var startupSyncService: StartupSyncService
    // No direct reads left; injected so the store's init (per-profile settings migrations)
    // keeps starting at process start, as it did while the Gate 0 probe read it here.
    @Inject lateinit var playerSettingsDataStore: PlayerSettingsDataStore
    @Inject lateinit var legacyFeatureDataCleanup: LegacyFeatureDataCleanup
    @Inject lateinit var hiddenTitleIdResolver: com.nuvio.tv.core.contentfilter.HiddenTitleIdResolver
    @Inject lateinit var titleTagCache: com.nuvio.tv.core.contentfilter.TitleTagCache

    /**
     * The tuned singleton loader, built in ImageLoaderModule (W3.1) on the W2.1
     * @Image client. Returned from newImageLoader so AsyncImage's singleton path
     * and injection resolve the same instance; M2's playback diet trims through
     * this handle.
     */
    @Inject lateinit var appImageLoader: ImageLoader

    companion object {
        private const val CACHE_TAG = "NuvioCache"
        private const val IMAGE_CACHE_DIR = "image_cache"
        private const val HTTP_CACHE_VALIDATED_DIR = "http_cache_validated"

        /** Long enough that the walk cannot contend with cold start. */
        private const val CACHE_READOUT_DELAY_MS = 15_000L

        /** Keeps the legacy-data sweep (X15) off cold start and after the cache readout. */
        private const val LEGACY_CLEANUP_DELAY_MS = 20_000L
    }

    override fun onCreate() {
        // Spec 177 S1: the cold-start cost sits before the Activity exists (Spec 69's `activity_create`
        // cannot separate process start, Hilt's injection and this method). Three marks split it:
        // `app_create_start` = process start -> this line; `app_injected` = the three pre-Hilt calls
        // below plus `super.onCreate()`'s injection of every @Inject field above (the Supabase client's
        // build included); `app_create_done` = the rest of this method. Read them as `t` deltas: the
        // `step` of `app_injected` measures from whichever mark logged last, and the auth restore marks
        // concurrently on Dispatchers.IO.
        StartupLatencyTrace.mark("app_create_start")
        // Spec 116 D4: before super.onCreate() (Hilt injects there), so a crash during injection is kept.
        CrashRecorder.install(ReportStorage.dir(this))
        // Spec 101 R6: a staged restore lands as plain files here, before Hilt injects and any store opens.
        RestoreApplier.applyIfStaged(this)
        // Spec 149 L3: before any injected code can ask for a snapshot.
        MemoryDiagnostics.init(this)
        // Load locale synchronously, before Hilt injects: injected singletons resolve text through
        // appLanguageContext() (Spec 192 D10), and Activity.attachBaseContext reads it too.
        // SharedPreferences reads are fast (cached in memory after first access).
        LocaleCache.localeTag = LocaleCache.tvTag(this)
        super.onCreate()
        StartupLatencyTrace.mark("app_injected")
        // Spec 167 D16: returns at once; the fill runs on the resolver's own IO scope after its delay.
        hiddenTitleIdResolver.fillMissing()
        // Spec 168 H3: returns at once; the content-filter tag file loads on the cache's IO scope, so Home's
        // first draw finds the cached tags instead of holding every filtered title until a lookup starts.
        titleTagCache.preload()
        // Spec 97 A2/N4: warm reads take the first decrypt and the first setting read off the
        // request path.
        val store = accessHeaderStore
        val dnsSettings = privateDnsSettings
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { dnsSettings.providerBlocking() }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { store.snapshot() }
        // C-1: hydrate the AFR fps cache from disk (background load) so cold
        // rewatches take the preflight hit path (switch before prepare).
        com.nuvio.tv.core.player.AfrFpsCache.initFrameRateCachePersistence(this)
        // Spec 101 D47: the startup applier's result, as a toast in the app's language (after the tag above;
        // one file check when there is none).
        RestoreNoticeToast.showIfAny(this)

        // Build 1 instrument: the only way to answer whether OkHttp's 50 MB
        // addon cache (ADDON_HTTP_CACHE_DIR) holds anything, and the only way to see Coil's COMPUTED
        // disk cap (a percent-based cap is otherwise invisible). Deliberately
        // delayed and on IO: walking thousands of cache entries must not land
        // on the cold-start path this instrument exists to help optimise.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            delay(CACHE_READOUT_DELAY_MS)
            logCacheSizes()
        }

        // Spec 70 R1: log why the previous process ended (crash / ANR / foreground memory kill).
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            LastExitReason.logLastExit(this@NuvioApplication)
        }

        // X15: sweep leftovers of cut features (plugin runtime files, the stale pre-cut debrid keys
        // in debrid_settings; never Spec 163's built-in Usenet stores). Idempotent by existence, so
        // it simply runs every process start; logs one line.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            delay(LEGACY_CLEANUP_DELAY_MS)
            legacyFeatureDataCleanup.run()
        }
        StartupLatencyTrace.mark("app_create_done")
    }

    private fun dirBytes(name: String): Long {
        val d = java.io.File(cacheDir, name)
        if (!d.isDirectory) return -1L
        return try {
            d.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        } catch (_: Exception) {
            -2L
        }
    }

    private fun logCacheSizes() {
        try {
            val mib = 1024L * 1024L
            val am = getSystemService(android.app.ActivityManager::class.java)
            val loader = imageLoader
            val disk = loader.diskCache
            val mem = loader.memoryCache
            // Locals, not nested literals inside a string template: an escaped
            // quote inside a template is a syntax error, and hoisting removes
            // the whole class of hazard.
            val imageMiB = dirBytes(IMAGE_CACHE_DIR) / mib
            val httpMiB = dirBytes(com.nuvio.tv.core.di.ADDON_HTTP_CACHE_DIR) / mib
            val httpValidatedMiB = dirBytes(HTTP_CACHE_VALIDATED_DIR) / mib
            val diskSizeMiB = (disk?.size ?: -1L) / mib
            val diskMaxMiB = (disk?.maxSize ?: -1L) / mib
            val memSizeMiB = (mem?.size ?: -1L) / mib
            val memMaxMiB = (mem?.maxSize ?: -1L) / mib
            val freeMiB = cacheDir.usableSpace / mib
            android.util.Log.i(
                CACHE_TAG,
                "CACHE_SIZES image=${imageMiB}MiB http=${httpMiB}MiB " +
                    "httpValidated=${httpValidatedMiB}MiB " +
                    "coilDisk=${diskSizeMiB}MiB coilDiskMax=${diskMaxMiB}MiB " +
                    "coilMem=${memSizeMiB}MiB coilMemMax=${memMaxMiB}MiB " +
                    "lowRam=${am?.isLowRamDevice} memClass=${am?.memoryClass}MiB " +
                    "largeMemClass=${am?.largeMemoryClass}MiB freeMiB=$freeMiB"
            )
        } catch (e: Exception) {
            android.util.Log.w(CACHE_TAG, "CACHE_SIZES failed: ${e.message}")
        }
    }

    // Spec 149 L3: logs the level and a snapshot (tag NuvioMem); trims nothing.
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        MemoryDiagnostics.onTrim(level)
    }

    override fun newImageLoader(context: android.content.Context): ImageLoader {
        // Relocated to ImageLoaderModule (W3.1); same instance for the singleton path
        // and injection sites.
        return appImageLoader
    }
}
