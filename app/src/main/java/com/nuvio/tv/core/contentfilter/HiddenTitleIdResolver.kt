package com.nuvio.tv.core.contentfilter

import android.util.Log
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.core.util.getOrNullUnlessCancelled
import com.nuvio.tv.data.local.ContentFilterRead
import com.nuvio.tv.data.local.ProfileContentFilterStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Spec 167 D16: completes hidden titles with their other id namespace. A hide stores the ids its page knows
 * (an IMDb id, or a `tmdb:` id); catalog rows keyed by the other one only match once that id is stored too,
 * and a profile with only hidden titles never learns the alias from tags. So after a hide ([complete]) and once
 * per app start and profile switch ([fillMissing]) this asks TMDB for the missing id, one call per title, and merges the answer
 * into every profile's entry for that title ([ProfileContentFilterStore.extendHiddenTitle]: a title unhidden
 * meanwhile stays shown). App-wide scope: leaving the title's page never cancels it.
 *
 * Bounded by design: no key = no call; a failed or empty answer is not retried until the next hide of that
 * title, profile switch or app start (no loop); at most [MAX_LOOKUPS] TMDB calls at once; one job per title.
 */
@Singleton
class HiddenTitleIdResolver(
    private val profileManager: ProfileManager,
    private val store: ProfileContentFilterStore,
    private val tmdbService: TmdbService,
    ioDispatcher: CoroutineDispatcher
) {
    @Inject
    constructor(profileManager: ProfileManager, store: ProfileContentFilterStore, tmdbService: TmdbService) :
        this(profileManager, store, tmdbService, Dispatchers.IO)

    // Background work must never crash the app: an unexpected failure only loses this completion.
    private val scope = CoroutineScope(
        SupervisorJob() + ioDispatcher +
            CoroutineExceptionHandler { _, e -> Log.w(TAG, "Hidden title not completed: ${e.javaClass.simpleName}") }
    )
    private val lookups = Semaphore(MAX_LOOKUPS)

    // Titles with a job running (by the key TMDB is asked about) -> asked again while it ran.
    private val active = HashMap<String, Boolean>()

    /** A hide of the title with [keys] was stored: asks TMDB for its missing id kind, if one is missing. */
    fun complete(keys: Collection<String>) {
        missingOf(keys)?.let(::start)
    }

    /**
     * App start (NuvioApplication.onCreate): every stored hidden title missing one id kind, on any profile, gets
     * one lookup; then again on each change of the active profile (D17: a TMDB blip at hide time is repaired when
     * a child picks their profile, not days later). Call once. Returns at once: every read and call runs on this
     * class's own IO scope after [FILL_DELAY_MS]. Passes run one after another, never overlapping.
     */
    fun fillMissing() {
        scope.launch {
            delay(FILL_DELAY_MS)
            fillOnceLogged()
            // The value current now was covered by the pass above; a switch while a pass runs waits for it.
            profileManager.storedActiveProfileId.filterNotNull().drop(1).collect { fillOnceLogged() }
        }
    }

    // One failed pass must not end the switch collector (later switches still fill).
    private suspend fun fillOnceLogged() {
        try {
            fillOnce()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Hidden title fill failed: ${e.javaClass.simpleName}")
        }
    }

    // Starts one lookup per stored title missing one id kind (a title already being looked up joins that job).
    private suspend fun fillOnce() {
        val asks = LinkedHashMap<String, Missing>()
        for (profile in profileManager.storedProfiles.filterNotNull().first()) {
            val read = unlessDeleted { store.settingsFor(profile.id).first() } as? ContentFilterRead.Stored ?: continue
            read.settings.hiddenTitles.forEach { title -> missingOf(title.keys)?.let { asks.putIfAbsent(it.key, it) } }
        }
        asks.values.forEach(::start)
    }

    private fun start(missing: Missing) {
        synchronized(active) {
            if (missing.key in active) {
                active[missing.key] = true
                return
            }
            active[missing.key] = false
        }
        scope.launch {
            var again = true
            try {
                val found = lookUpAsked(missing) ?: run {
                    again = false // released by lookUpAsked, in the same lock as its last check
                    return@launch
                }
                val keys = listOf(missing.key, found)
                // Asked again while merging: a hide stored meanwhile on a profile already passed gets it too.
                while (again) {
                    synchronized(active) { active[missing.key] = false }
                    profileManager.storedProfiles.filterNotNull().first()
                        .forEach { unlessDeleted { store.extendHiddenTitle(it.id, keys) } }
                    again = synchronized(active) {
                        (active[missing.key] == true).also { if (!it) active.remove(missing.key) }
                    }
                }
            } finally {
                // Released above on a normal end (a request after that starts a new job, never removed here).
                if (again) synchronized(active) { active.remove(missing.key) }
            }
        }
    }

    /**
     * [lookUp], once more after a miss when the title was asked about again meanwhile: that request's hide is
     * stored before it asks, so a success answers it, and a later call might succeed where this one failed
     * (one extra call per such request, so still bounded). Null: given up, the title's [active] entry released.
     */
    private suspend fun lookUpAsked(missing: Missing): String? {
        while (true) {
            lookups.withPermit { lookUp(missing) }?.let { return it }
            // Checked and released in one lock: a request after it starts a new job instead of being dropped.
            val askedAgain = synchronized(active) {
                (active[missing.key] == true).also { if (it) active[missing.key] = false else active.remove(missing.key) }
            }
            if (!askedAgain) return null
        }
    }

    // A profile whose store is being cleared (its deletion in progress) throws CancellationException: skip it
    // and go on with the others, unless this job itself was cancelled (as ActiveContentFilter.previewedRead).
    private suspend fun <T> unlessDeleted(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    }

    /** The other id's key, or null: no key, TMDB failed or knows none, or its answer is no valid id. */
    private suspend fun lookUp(missing: Missing): String? {
        if (runCatching { tmdbService.apiKey() }.getOrNullUnlessCancelled().isNullOrBlank()) return null
        val type = missing.kind.key
        return when (val target = missing.target) {
            is TmdbTarget.ByImdb -> runCatching { tmdbService.ensureTmdbId(target.imdbId, type) }
                .getOrNullUnlessCancelled()?.toIntOrNull()?.takeIf { it > 0 }
                ?.let { TitleRef.of(type, "tmdb:$it")?.cacheKey }
            is TmdbTarget.ById -> runCatching { tmdbService.tmdbToImdb(target.tmdbId, type) }
                .getOrNullUnlessCancelled()
                // The matcher's strict rule (`tt` + digits; D15): any other answer is no IMDb id.
                ?.let { TitleRef.of(type, it) }?.takeIf { it.target() is TmdbTarget.ByImdb }?.cacheKey
            TmdbTarget.Unresolvable -> null
        }
    }

    /** What a title stored as [key] lacks: its TMDB id ([target] an IMDb id) or its IMDb id ([target] a TMDB id). */
    private data class Missing(val key: String, val kind: TitleKind, val target: TmdbTarget)

    private companion object {
        const val TAG = "HiddenTitleIdResolver"
        const val MAX_LOOKUPS = 2

        // Off the cold-start path: Home's first loads go first.
        const val FILL_DELAY_MS = 10_000L

        /** Null when [keys] already hold both an IMDb and a TMDB id, or neither (an id TMDB can't look up). */
        fun missingOf(keys: Collection<String>): Missing? {
            val refs = keys.mapNotNull { key ->
                val kind = TitleKind.fromType(key.substringBefore(':')) ?: return@mapNotNull null
                TitleRef.of(kind.key, key.substringAfter(':'))?.takeIf { it.cacheKey == key }
            }
            val imdb = refs.firstOrNull { it.target() is TmdbTarget.ByImdb }
            val tmdb = refs.firstOrNull { it.target() is TmdbTarget.ById }
            if (imdb != null && tmdb != null) return null
            val known = imdb ?: tmdb ?: return null
            return Missing(known.cacheKey, known.kind, known.target())
        }
    }
}
