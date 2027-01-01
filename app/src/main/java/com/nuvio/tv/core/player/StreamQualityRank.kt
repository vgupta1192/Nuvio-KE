package com.nuvio.tv.core.player

import com.nuvio.tv.core.stream.ReleaseFactsParser
import com.nuvio.tv.domain.model.Stream

/**
 * Deterministic quality ranking for auto-select (task 3.7; TRaSH-aligned
 * rebuild).
 *
 * Candidates are ranked with the shared release-fact extraction
 * (ReleaseFactsParser) against the shipped default ladders
 * (ReleaseRankPreferences.DEFAULT); there is no user-editable override.
 *
 * Order (Q18: resolution wins outright, no cross-tier trading), after one guard key: a suspect
 * stream (ReleaseFacts.suspect: fake quality or a size implausible for its resolution, Spec 65 P4;
 * with [rank]'s filmSizeFloors, also a size under the film floor) ranks below every other, then
 * resolution -> quality (REMUX > BluRay > WEB-DL > ...) -> preferred release
 * group ladder (TRaSH HQ tiers by default) -> visual tags -> audio tags
 * (TrueHD first by default) -> channels -> encode -> size (desc) -> container
 * (mkv over mp4/unknown). Ties keep incoming order (stable sort).
 *
 * Streams matching any EXCLUDED preference (release groups, encodes, visual
 * tags, qualities, ...) are dropped from the pool first. If that empties the
 * pool, ranking falls back to the unfiltered candidates so auto-select still
 * plays something rather than silently doing nothing. There are no
 * required/floor filters: resolution-rank ordering means low tiers only win
 * when nothing better exists.
 */
object StreamQualityRank {

    private val CONTAINER_MKV = Regex("\\.mkv\\b|\\bmkv\\b", RegexOption.IGNORE_CASE)

    /**
     * Stable, deterministic best-first ordering of the given streams. [filmSizeFloors]: the caller
     * knows the content is a film, so the higher film size floors apply (Spec 65 D4).
     */
    fun rank(streams: List<Stream>, filmSizeFloors: Boolean = false): List<Stream> {
        if (streams.size <= 1) return streams
        // Keyed by list index: a Stream-keyed map would deep-hash the whole Stream on every
        // comparator lookup (Spec 162 S12, A8 Y2-5).
        val facts = streams.map { ReleaseFactsParser.factsFor(it) }
        val suspect = BooleanArray(streams.size) { i ->
            facts[i].suspect || (filmSizeFloors && ReleaseFactsParser.belowFilmSizeFloor(facts[i]))
        }
        val pool = streams.indices.filter {
            ReleaseFactsParser.passesExclusionFilters(facts[it])
        }.ifEmpty { streams.indices.toList() }
        val containers = IntArray(streams.size)
        pool.forEach { containers[it] = containerScore(streams[it]) }
        return pool.sortedWith(
            compareBy<Int> { suspect[it] }
                .thenBy { facts[it].resolutionRank }
                .thenBy { facts[it].qualityRank }
                .thenBy { facts[it].groupRank }
                .thenBy { facts[it].visualRank }
                .thenBy { facts[it].audioRank }
                .thenBy { facts[it].channelRank }
                .thenBy { facts[it].encodeRank }
                .thenByDescending { facts[it].size ?: -1L }
                .thenByDescending { containers[it] }
        ).map(streams::get)
    }

    internal fun containerScore(stream: Stream): Int {
        val text = listOfNotNull(
            stream.behaviorHints?.filename,
            stream.getStreamUrl(),
            stream.name,
            stream.title,
            stream.description
        ).joinToString(" ")
        return if (CONTAINER_MKV.containsMatchIn(text)) 1 else 0
    }
}
