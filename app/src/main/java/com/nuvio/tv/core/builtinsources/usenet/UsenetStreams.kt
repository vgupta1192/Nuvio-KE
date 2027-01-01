package com.nuvio.tv.core.builtinsources.usenet

import com.nuvio.tv.core.builtinsources.NewznabIndexer
import com.nuvio.tv.core.stream.ReleaseFactsParser
import com.nuvio.tv.domain.model.ReleaseResolution
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import com.nuvio.tv.domain.model.UsenetRow
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A listed release, as U3b's session open needs it. [nzbUrl] may carry the indexer's key: [toString] leaves it out, never
 * log it. [indexerKey] is [NewznabIndexerStates.keyOf] of the indexer that found it.
 */
class ListedRelease(val profileId: Int, val indexerKey: String, val nzbUrl: String, val title: String, val size: Long) {
    override fun toString(): String = "ListedRelease(profile=$profileId, title=$title, size=$size)"
}

/**
 * Spec 163 U3a: the listed releases by opaque handle, in memory only, so no stream model, player route or log holds a
 * download link (F8). One handle per profile and link, so a release found again (another search, the season search)
 * keeps its handle. Bounded ([MAX_ENTRIES], least recently used dropped first), sized above what the result caches can still
 * show (12 search sessions for 15 min, each one page per indexer and search); cleared when Usenet is turned off or its logins
 * are reset, which also moves [epoch] so cached rows holding the cleared handles are searched again. A process restart forgets every handle: a press after one finds nothing (U3b refuses it).
 */
@Singleton
class UsenetReleases @Inject constructor() {
    private val random = SecureRandom()
    private val byHandle = object : LinkedHashMap<String, ListedRelease>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ListedRelease>): Boolean {
            if (size <= MAX_ENTRIES) return false
            byLink.remove(linkKey(eldest.value.profileId, eldest.value.nzbUrl))
            return true
        }
    }
    private val byLink = HashMap<String, String>()

    /** Moved by every [clear]: part of the search session key (`UsenetSearchSetup.generation`). */
    @Volatile var epoch: Int = 0
        private set

    @Synchronized
    fun register(release: ListedRelease): String {
        val link = linkKey(release.profileId, release.nzbUrl)
        byLink[link]?.let { handle ->
            byHandle[handle] = release
            return handle
        }
        val handle = ByteArray(HANDLE_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        byLink[link] = handle
        byHandle[handle] = release
        return handle
    }

    @Synchronized
    fun get(handle: String): ListedRelease? = byHandle[handle]

    @Synchronized
    fun clear() {
        byHandle.clear()
        byLink.clear()
        epoch++
    }

    private fun linkKey(profileId: Int, nzbUrl: String) = "$profileId\n$nzbUrl"

    internal companion object {
        const val MAX_ENTRIES = 20_000
        const val HANDLE_BYTES = 16
    }
}

/**
 * Spec 163 U3a: one indexer's search as stream rows, for the stream fan-out (`StreamRepositoryImpl`, which runs the
 * searches side by side: no `launch` here, the Z4 guard). Rows form the "Usenet" group: KE's pipeline (limits, facets,
 * ranking, auto-play) applies to them as to any addon's rows (F7.1).
 */
@Singleton
class UsenetStreams @Inject constructor(
    private val client: NewznabClient,
    private val releases: UsenetReleases,
) {
    /**
     * [indexer]'s releases for [request] as rows; [wholeSeason] asks a series' season search (packs). Empty when the
     * indexer can't search this. Throws the client's typed errors (no URL, key or body in them).
     */
    suspend fun search(profileId: Int, indexer: NewznabIndexer, request: UsenetSearchRequest, wholeSeason: Boolean): List<Stream> {
        val caps = client.capabilities(indexer)
        // One page per search: a later page could only arrive after the caller's 25 s deadline had discarded the first, and
        // each page is an API hit against the indexer's daily quota (prefetches run this too).
        val page = caps.limit.coerceIn(1, NewznabProtocol.MAX_PAGE)
        val found = (
            if (wholeSeason) client.seasonPacks(indexer, request, caps, page) else client.search(indexer, request, caps, page)
            ) ?: return emptyList()
        val indexerKey = NewznabIndexerStates.keyOf(indexer)
        return found.map { release ->
            val handle = releases.register(ListedRelease(profileId, indexerKey, release.nzbUrl, release.title, release.size))
            rowOf(release, handle, request.series)
        }
    }

    companion object {
        /** The group's name, as the source chip and the side column show it (mockup v5 U6). Not `*_NAME`: the backup catalog guard reads those as store names. */
        const val GROUP = "Usenet"

        private val IMDB_ID = Regex("tt\\d+")
        private val DIGITS = Regex("\\d+")

        /**
         * The search for a stream request: IMDb (`tt…`) or TMDB (`tmdb:N`) ids only, as Stremio ids carry them; a series
         * needs its season and episode. Null = no Usenet search (no title search: the stream request names no title).
         */
        fun requestFor(type: String, videoId: String, season: Int?, episode: Int?): UsenetSearchRequest? {
            val series = when (type.lowercase()) {
                "movie" -> false
                "series" -> true
                else -> return null
            }
            if (series && (season == null || episode == null)) return null
            val parts = videoId.split(':')
            val imdb = parts[0].takeIf(IMDB_ID::matches)
            val tmdb = if (parts[0] == "tmdb") parts.getOrNull(1)?.takeIf(DIGITS::matches) else null
            if (imdb == null && tmdb == null) return null
            return UsenetSearchRequest(
                imdbId = imdb,
                tmdbId = tmdb,
                season = season.takeIf { series },
                episode = episode.takeIf { series },
                series = series,
            )
        }

        /**
         * A release as a row (mockup v5 U6): "Usenet 2160p · NZBGeek" over the release name, which the badges and the
         * detail line read; the release size, except for a season pack listed for an episode ([series]; either search can
         * return one): its whole size would count
         * as the episode's (limits, ranking), so it has none until the episode share is known (deferred: episode counts).
         * No URL: a press opens [UsenetRow.targetUrl].
         */
        internal fun rowOf(release: UsenetRelease, handle: String, series: Boolean = false): Stream {
            val row = Stream(
                name = null,
                title = release.title,
                description = null,
                url = null,
                ytId = null,
                infoHash = null,
                fileIdx = null,
                externalUrl = null,
                behaviorHints = StreamBehaviorHints(
                    notWebReady = null,
                    bingeGroup = null,
                    countryWhitelist = null,
                    proxyHeaders = null,
                    videoSize = release.size.takeIf { it > 0 && !(series && release.packSeasons.isNotEmpty()) },
                    filename = release.title,
                ),
                addonName = GROUP,
                addonLogo = null,
                usenet = UsenetRow(handle, release.publishedAt, release.indexerName),
            )
            val resolution = ReleaseFactsParser.resolutionOf(row).takeIf { it != ReleaseResolution.UNKNOWN }?.label
            val name = listOfNotNull(GROUP, resolution).joinToString(" ") +
                release.indexerName.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            return row.copy(name = name)
        }
    }
}
