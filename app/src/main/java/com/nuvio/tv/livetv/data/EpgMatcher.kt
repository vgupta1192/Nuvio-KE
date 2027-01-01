package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.model.EpgOverride
import com.nuvio.tv.livetv.model.EpgRef
import com.nuvio.tv.livetv.parse.EpgSnapshot

/** One parsed EPG source: [country] is the file's country (epg.pw `epg_IN` -> `in`), null if unknown. */
data class EpgSource(val id: String, val country: String?, val snapshot: EpgSnapshot)

/**
 * The Spec 34 D9 match chain, per channel:
 * 1. a persisted user override wins outright;
 * 2. a provider id in a stream URL, or one learned from a resolved stream ([ChannelIdentity.providerIds]:
 *    Pluto TV, Plex, Samsung TV Plus) equals an XMLTV channel id (any country; i.mjh.nz's service guides
 *    key channels by that id, Spec 38 S1, Spec 55 S2; learned ids, Spec 176 G1);
 * 3. per tvg-id key, most specific first ([ChannelIdentity.tvgIdKeys]: stem + feed, then the
 *    plain id): the key equals a normalised XMLTV channel id, else its
 *    [ChannelIdentity.looseId] equals an XMLTV id's (epgshare01's `BBC.Two.HD.uk` /
 *    `CNN.HD.us2`, Spec 55 S3), each in any country (the loose id keeps the country tag), so
 *    `Dave.uk@Plus1` takes `Dave.+1.uk` before the plain `Dave.uk`;
 * 4. normalised channel name (title, then [Channel.altNames]) equals a normalised XMLTV
 *    display-name or id stem, accepted only when the channel's country equals the EPG source's
 *    country (without the gate NTV.bd got India's NTV and US Discovery got Indian schedules).
 * A "+1" channel (Spec 161 L3) also tries its main channel's keys, each after its own of that kind in every guide:
 * the tvg-id without the "+1" (`Dave+1.uk` -> `dave.uk`) after its tvg-id keys, the names without it after its names. Read
 * with [GuideShift.forGuide], a main-channel guide airs an hour later.
 * Steps 2-4 run twice: first accepting only XMLTV ids with programmes today or tomorrow ([EpgSnapshot.isLive]:
 * since Spec 67 G1c, so earlier today counts, Spec 92 W2's look-back hours do not; free-epg.de is half stale, so
 * its id hit must not shadow a live epg.pw name hit), then accepting any hit. Several XMLTV ids
 * can carry one name (free-epg.de lists a channel 3-5 times): within a pass the first in file
 * order wins.
 */
object EpgMatcher {

    fun match(
        channels: List<Channel>,
        sources: List<EpgSource>,
        overrides: Map<String, EpgOverride>
    ): Map<String, EpgRef> {
        val indexes = sources.map { Index(it) }
        val out = HashMap<String, EpgRef>()
        for (ch in channels) {
            val override = overrides[ch.key]
            val ref = if (override != null) {
                override.ref
            } else {
                // Keys once per channel, both passes (Spec 115 I5: recomputing them per pass was the
                // largest cold-open cost at 41k channels).
                val keys = Keys(ch, indexes)
                matchOne(keys, indexes, live = true) ?: matchOne(keys, indexes, live = false)
            }
            if (ref != null) out[ch.key] = ref
        }
        return out
    }

    /**
     * A channel's lookup keys in chain order: provider ids, then per tvg-id key its exact and loose
     * forms, then (only when its country has a guide of that country) its normalised names.
     */
    private class Keys(ch: Channel, indexes: List<Index>) {
        val providerIds = ChannelIdentity.providerIds(ch)
        val tvgIds: List<Pair<String, String?>> =
            (ChannelIdentity.tvgIdKeys(ch.tvgId) + listOfNotNull(ChannelIdentity.plusOneBaseTvgId(ch.tvgId)))
                .distinct()
                .map { it to ChannelIdentity.looseId(it) }
        val country = ChannelIdentity.normalizeCountry(ch.country)
        val names: List<String>

        /** A "+1" channel's names without the "+1" (Spec 161 L3), tried in every guide after [names]. */
        val baseNames: List<String>

        init {
            if (country == null || indexes.none { it.country == country }) {
                names = emptyList()
                baseNames = emptyList()
            } else {
                val own = listOf(ch.name) + ch.altNames
                names = own.map(ChannelIdentity::normalizeName).filter { it.isNotEmpty() }
                baseNames = own.mapNotNull(ChannelIdentity::withoutPlusOne).map(ChannelIdentity::normalizeName)
                    .filter { it.isNotEmpty() && it !in names }
                    .distinct()
            }
        }
    }

    private fun matchOne(keys: Keys, indexes: List<Index>, live: Boolean): EpgRef? {
        for (id in keys.providerIds) {
            for (ix in indexes) ix.pick(ix.byId[id], live)?.let { return EpgRef(ix.source.id, it) }
        }
        for ((key, loose) in keys.tvgIds) {
            for (ix in indexes) ix.pick(ix.byId[key], live)?.let { return EpgRef(ix.source.id, it) }
            if (loose == null) continue
            for (ix in indexes) ix.pick(ix.byLoose[loose], live)?.let { return EpgRef(ix.source.id, it) }
        }
        return matchNames(keys.names, keys.country, indexes, live) ?: matchNames(keys.baseNames, keys.country, indexes, live)
    }

    private fun matchNames(names: List<String>, country: String?, indexes: List<Index>, live: Boolean): EpgRef? {
        if (names.isEmpty()) return null
        for (ix in indexes) {
            if (ix.country != country) continue
            for (n in names) ix.pick(ix.byName[n], live)?.let { return EpgRef(ix.source.id, it) }
        }
        return null
    }

    private class Index(val source: EpgSource) {
        val country = ChannelIdentity.normalizeCountry(source.country)
        val byId = HashMap<String, MutableList<String>>()
        val byLoose = HashMap<String, MutableList<String>>()
        val byName = HashMap<String, MutableList<String>>()

        init {
            for (ch in source.snapshot.channels.values) {
                ChannelIdentity.normalizeTvgId(ch.id)?.let { byId.getOrPut(it) { ArrayList() } += ch.id }
                ChannelIdentity.looseId(ch.id)?.let { byLoose.getOrPut(it) { ArrayList() } += ch.id }
                // Guide ids double as names ("Star Jalsha HD.in"): the country suffix goes, once
                // (twice would also take `.TV` off `ABC.TV.au`).
                for (name in ch.displayNames + ch.id) {
                    val n = ChannelIdentity.normalizeName(ChannelIdentity.stripCountrySuffix(name))
                    if (n.isEmpty()) continue
                    val ids = byName.getOrPut(n) { ArrayList() }
                    if (ch.id !in ids) ids += ch.id
                }
            }
        }

        fun pick(ids: List<String>?, live: Boolean): String? = when {
            ids.isNullOrEmpty() -> null
            live -> ids.firstOrNull { source.snapshot.isLive(it) }
            else -> ids.first()
        }
    }
}
