package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.model.Channel

/**
 * Joins channels with iptv-org metadata by tvg-id, in memory (Spec 34 D3/D4, L5c): fills country
 * when the source gave none, adds the iptv-org name and `alt_names` for EPG name matching, and
 * sets categories, the feed's languages and the NSFW flag. A channel its source marks adult is
 * always NSFW; one without metadata also by the keyword guard on its name and groups (D4:
 * unmatched user entries). Source fields win; the cache never stores the result, so a metadata refresh needs no channel rewrite.
 */
object ChannelEnricher {

    fun enrich(channels: List<Channel>, meta: IptvMetadata?): List<Channel> = channels.map { enrich(it, meta) }

    fun enrich(ch: Channel, meta: IptvMetadata?): Channel {
        val m = ChannelIdentity.normalizeTvgId(ch.tvgId)?.let { meta?.channels?.get(it) }
            // Spec 143 P2: an unchanged channel keeps its instance (a copy per channel held a second list).
            ?: return (ch.adult == true || looksAdult(ch)).let { adult -> if (adult == ch.nsfw) ch else ch.copy(nsfw = adult) }
        val feed = ch.tvgId?.substringAfter('@', "")?.trim()?.lowercase()
        val altNames = (ch.altNames + m.name + m.altNames).filter { it != ch.name }.distinct()
        return ch.copy(
            country = ch.country ?: m.country,
            altNames = altNames,
            categories = m.categories,
            languages = feed?.let { m.feedLanguages[it] } ?: m.languages,
            nsfw = ch.adult == true || m.nsfw
        )
    }

    /** What a viewer may see: not lost, not NSFW. Input must be enriched ([enrich]). */
    fun listable(enriched: List<Channel>): List<Channel> = enriched.filter { it.lostAtMs == null && !it.nsfw }

    /** D4 keyword guard for channels iptv-org does not know. */
    fun looksAdult(ch: Channel): Boolean =
        ADULT.containsMatchIn(spaced(ch.name)) ||
            ch.groups.any { group -> spaced(group).let { ADULT.containsMatchIn(it) || ADULT_GROUP.containsMatchIn(it) } }

    // To a regex `_` is a letter: "XXX_TV" would hide its word from \b.
    private fun spaced(label: String): String = label.replace('_', ' ')

    // In a channel's name "adult" alone is not enough ("Adult Swim").
    private val ADULT = Regex(
        """(?i)\b(xxx|porn\w*|erot\w*|sex\w*|playboy|hustler|adults?\s+only|for\s+adults)\b|18\+|^\s*adults?\s*$"""
    )

    // A group is a provider's label, so the word anywhere counts ("US | ADULT", "Adult TV", "Adultos"),
    // as do "+18", "18 +" and "18-plus"; not "Adult Swim" or the music format "Adult Contemporary".
    private val ADULT_GROUP = Regex(
        """(?i)(?<!\p{L})adult(?:s|es?|i|os?|as?)?(?!\p{L})(?![\s-]*(?:swim|contemporary))""" +
            """|(?<![\p{L}\d])\+\s?18(?!\d)|(?<!\d)18[\s-]?plus(?![\p{L}\d])|(?<!\d)18\s\+(?!\s*[\p{L}\d])"""
    )
}
