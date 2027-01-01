package com.nuvio.tv.livetv.ui

import com.nuvio.tv.livetv.data.ChannelRepository
import com.nuvio.tv.livetv.data.HiddenChannelStore
import com.nuvio.tv.livetv.data.LiveChannelChoice
import com.nuvio.tv.livetv.data.LiveChannelLimit
import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.source.IptvMetadataRepository
import com.nuvio.tv.livetv.source.LiveSourceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * The home's channels as the profile editor offers them for a channel limit (Spec 220 D10): an unlimited
 * [lineup] by category. A channel whose categories a tick may not go by yet (`LiveTvModel.tickCategories` null:
 * iptv-org's data is not loaded) is listed under Other, where only its own tick admits it ([admits] says so).
 */
class LiveChannelCatalog(lineup: Lineup, metaLoaded: Boolean) {

    /** A channel with its [number] and the [categories] a tick may go by (null: only its own). */
    class Entry(val channel: Channel, val number: String, val categories: Set<String>?)

    // Lost channels included: Favorites and Recents still list them, so a tick on one is still a tick.
    private val byKey = LinkedHashMap<String, Entry>(lineup.withLost.size * 2).apply {
        for (ch in lineup.withLost) {
            val tags = lineup.tags[ch.key] ?: continue
            putIfAbsent(ch.key, Entry(ch, lineup.numbers[ch.key].orEmpty(), LiveTvModel.tickCategories(ch, tags, metaLoaded)))
        }
    }
    private val listed = byKey.values.filter { !it.channel.lost }
    private val byCategory: Map<String, List<Entry>> = LinkedHashMap<String, MutableList<Entry>>().apply {
        for (entry in listed) for (c in entry.categories ?: NO_CATEGORY) getOrPut(c) { ArrayList() } += entry
    }

    /** Category key -> label as first written ([Lineup.categoryLabels]). */
    val categoryLabels: Map<String, String> = lineup.categoryLabels

    val categories: Set<String> get() = byCategory.keys

    /** Category [key]'s listable channels, number order. */
    fun inCategory(key: String): List<Entry> = byCategory[key].orEmpty()

    fun entry(key: String): Entry? = byKey[key]

    /** How many channels a profile with [choice] sees. */
    fun count(choice: LiveChannelChoice): Int {
        val limit = LiveChannelLimit.Stored(choice)
        return if (!choice.limited) listed.size else listed.count { limit.allows(it.channel.key, it.categories) }
    }

    /** The single ticks of [choice]: those still listed in number order, then the channels that are gone, by name. */
    fun singles(choice: LiveChannelChoice): List<SingleChannel> {
        val present = byKey.values.filter { it.channel.key in choice.channels }
            .map { SingleChannel(it.channel.key, it.channel.shownName, it) }
        val gone = choice.channels.filter { it !in byKey }.map { key -> SingleChannel(key, choice.names[key] ?: keyLabel(key), null) }
        return present + gone.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    companion object {
        private val NO_CATEGORY = setOf(LiveTvFilter.OTHER)

        /** Whether [choice]'s picks admit [entry], also while the limit itself is switched off. */
        fun admits(choice: LiveChannelChoice, entry: Entry): Boolean =
            LiveChannelLimit.Stored(if (choice.limited) choice else choice.copy(limited = true)).allows(entry.channel.key, entry.categories)

        /** A gone channel saved without a name: what its key holds after the source and the kind (never an address, D11). */
        private fun keyLabel(key: String): String = key.substringAfter('#').substringAfter(':')
    }
}

/** A single tick as the editor lists it; [entry] null once no source lists the channel. */
class SingleChannel(val key: String, val name: String, val entry: LiveChannelCatalog.Entry?)

/** Reads the home's channel stores for the profile editor; nothing is loaded until [catalog] is collected. */
class LiveChannelCatalogSource @Inject constructor(
    private val sourceManager: LiveSourceManager,
    private val channelRepository: ChannelRepository,
    private val metadataRepository: IptvMetadataRepository,
    private val hiddenStore: HiddenChannelStore
) {
    val catalog: Flow<LiveChannelCatalog> = flow {
        hiddenStore.load()
        sourceManager.loadChannels()
        emitAll(
            combine(
                channelRepository.channels,
                sourceManager.sources.map { list -> list.map { it.id } }.distinctUntilChanged(),
                metadataRepository.metadata,
                hiddenStore.keys
            ) { channels, sourceIds, meta, hidden ->
                LiveChannelCatalog(LiveTvModel.lineup(channels, sourceIds, meta, hidden), metaLoaded = meta != null)
            }
        )
    }.flowOn(Dispatchers.Default)
}
