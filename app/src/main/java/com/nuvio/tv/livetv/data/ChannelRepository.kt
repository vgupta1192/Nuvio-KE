package com.nuvio.tv.livetv.data

import android.content.Context
import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.model.EpgOverride
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
internal data class ChannelCache(val version: Int = 1, val channels: List<Channel> = emptyList())

/**
 * The Live TV channel list (Spec 34 D6/D9/D11): every source's channels in one JSON file cache,
 * the user's EPG overrides in a separate small file (toggling user state never rewrites the
 * cache), and the provider ids learned from addon streams in a third (Spec 176 G1: one recorded in
 * the cache would rewrite it whole, Spec 115). Device-wide, not profile-scoped: sources are a
 * household list (O2 own addon URL list); per-person favorites and recents live in their own store (L8).
 *
 * Bound (data/local AGENTS.md): each source is capped by its parser (M3U 100k entries) and a
 * channel a source stops listing is kept, hidden as "Source lost", for [LOST_RETENTION_MS], then
 * pruned. All three files decode on [io], never on main. Held channels share equal values ([LiveCompact], Spec 143).
 *
 * Held publishing (Spec 115 D4): a background refresh saves with `publish = false` (on disk at
 * once, [channels] unchanged) and calls [publishLatest] when it ends, so a multi-source refresh
 * makes every screen re-derive once instead of once per source. Any other write publishes at once,
 * held results included.
 */
@Singleton
class ChannelRepository internal constructor(
    dir: File,
    private val nowMs: () -> Long,
    private val io: CoroutineDispatcher
) {
    @Inject
    constructor(@ApplicationContext context: Context) :
        this(File(context.filesDir, "livetv"), System::currentTimeMillis, Dispatchers.IO)

    private val cacheFile = JsonFile(File(dir, "channels.json"), ChannelCache.serializer())
    private val overridesFile = JsonFile(File(dir, "epg-overrides.json"), OVERRIDES)
    private val learnedFile = JsonFile(File(dir, "learned-provider-ids.json"), LEARNED)
    private val mutex = Mutex()
    private var loaded = false

    /**
     * The loaded cache file still holds keys from 1.4.0 or older ([addressFreeKey]): the next save writes it
     * even when nothing else changed. Never written by the load itself, where a full disk would fail every
     * open. Guarded by [mutex].
     */
    private var cacheKeysOld = false

    /** What the cache holds; [channels] trails it after an unpublished save. Guarded by [mutex]. */
    private var current: List<Channel> = emptyList()

    /** Provider-id tokens by channel key (Spec 176 G1), applied to [current]; guarded by [mutex]. */
    private var learned: Map<String, List<String>> = emptyMap()

    private val _channels = MutableStateFlow<List<Channel>>(emptyList())

    /** All cached channels, lost ones included (they carry [Channel.lostAtMs]); see [visible]. */
    val channels: StateFlow<List<Channel>> = _channels.asStateFlow()

    private val _overrides = MutableStateFlow<Map<String, EpgOverride>>(emptyMap())

    /** User EPG overrides by channel key; they win over every automatic match ([EpgMatcher]). */
    val overrides: StateFlow<Map<String, EpgOverride>> = _overrides.asStateFlow()

    /** Reads all three files once; later calls return at once. */
    suspend fun load() = withContext(io) { mutex.withLock { ensureLoaded() } }

    /** Every cached channel as the cache holds it, held refresh results included (loads first). */
    suspend fun latest(): List<Channel> = withContext(io) { mutex.withLock { ensureLoaded(); current } }

    /** Publishes what the cache holds (after unpublished [replaceSource] saves); a no-op when nothing is held. */
    suspend fun publishLatest() = withContext(io) { mutex.withLock { publish(current) } }

    /**
     * Publishes [list] and re-shares the instance [channels] holds: StateFlow ignores an equal value,
     * so an unchanged refresh would otherwise keep two equal lists alive (red team 2d1a1994).
     */
    private fun publish(list: List<Channel>) {
        _channels.value = list
        current = _channels.value
    }

    // Every mutation writes first and publishes after, so memory never runs ahead of disk; a
    // failed write (IOException, e.g. disk full) reaches the caller with both left as they were.

    /**
     * Replaces [sourceId]'s channels with a fresh listing and persists the cache; the learned provider
     * ids and overrides of channels pruned by this merge go too (bound on their files). [publish] false
     * keeps [channels] as it was until [publishLatest] or the next published write.
     */
    suspend fun replaceSource(sourceId: String, fresh: List<Channel>, publish: Boolean = true) = withContext(io) {
        mutex.withLock {
            ensureLoaded()
            val before = current
            // An unchanged listing keeps the list already held (no second copy while it is held).
            // Spec 143 P1: the fresh listing's repeated values shared before it is held.
            // A fresh listing carries no learned provider ids: [withLearned] restores them by key.
            val merged = withLearned(mergeSource(before, sourceId, LiveCompact.channels(fresh), nowMs()))
                .let { if (it == before) before else it }
            // Unchanged: the cache already holds it (every save writes before it publishes), old keys aside.
            if (merged !== before || cacheKeysOld) {
                cacheFile.write(ChannelCache(channels = merged))
                cacheKeysOld = false
            }
            current = merged
            if (publish) publish(merged)
            if (merged !== before && (learned.isNotEmpty() || _overrides.value.isNotEmpty())) {
                val mergedKeys = merged.mapTo(HashSet()) { it.key }
                // [mergeSource] prunes lost channels past retention from every source, not just [sourceId].
                dropChannelState(before.filter { it.key !in mergedKeys })
            }
        }
    }

    /**
     * Drops a removed source's channels and their state; other sources' stay.
     * Publishes at once (with any unpublished refresh results), so a removed source never lingers.
     */
    suspend fun removeSource(sourceId: String) = withContext(io) {
        mutex.withLock {
            ensureLoaded()
            val (gone, kept) = current.partition { it.sourceId == sourceId }
            cacheFile.write(ChannelCache(channels = kept))
            cacheKeysOld = false
            publish(kept)
            dropChannelState(gone)
        }
    }

    /**
     * Records the provider-id tokens a channel's resolved streams carry (Spec 176 G1): they go to their own
     * small file at once and onto the channel, so the next guide match and Sources' preset suggestions see
     * them. A channel the cache no longer holds, or one that knows every token already, writes nothing.
     */
    suspend fun learnProviderIds(key: String, tokens: List<String>) = withContext(io) {
        mutex.withLock {
            ensureLoaded()
            val index = current.indexOfFirst { it.key == key }
            if (index < 0) return@withLock
            val channel = current[index]
            val known = channel.learnedProviderIds.orEmpty()
            val fresh = tokens.distinct().filter { it !in known }
            if (fresh.isEmpty()) return@withLock
            val merged = known + fresh
            val updatedLearned = learned + (key to merged)
            learnedFile.write(updatedLearned)
            learned = updatedLearned
            val updated = current.toMutableList()
            updated[index] = channel.copy(learnedProviderIds = merged)
            // A held refresh's results are published by [publishLatest], never by this.
            val held = _channels.value !== current
            current = updated
            if (!held) publish(updated)
        }
    }

    /** Sets (or with null clears) the user's guide choice for channel [key]. */
    suspend fun setOverride(key: String, override: EpgOverride?) = withContext(io) {
        mutex.withLock {
            ensureLoaded()
            val updated = if (override == null) _overrides.value - key else _overrides.value + (key to override)
            overridesFile.write(updated)
            _overrides.value = updated
        }
    }

    /** Clears every override that picks a guide of the removed EPG source [epgSourceId]. */
    suspend fun clearOverridesTo(epgSourceId: String) = withContext(io) {
        mutex.withLock {
            ensureLoaded()
            val updated = _overrides.value.filterValues { it.ref?.epgSourceId != epgSourceId }
            if (updated.size == _overrides.value.size) return@withLock
            overridesFile.write(updated)
            _overrides.value = updated
        }
    }

    /**
     * Spec 146: lets the held channels, overrides and learned provider ids go (a movie start after Live TV
     * use); the next read loads them from disk again. Every write saves before it publishes, so nothing is
     * lost; held unpublished refresh results are the caller's to keep out ([LiveSourceManager.unload]).
     */
    internal suspend fun unload() = withContext(io) {
        mutex.withLock {
            loaded = false
            current = emptyList()
            _channels.value = emptyList()
            _overrides.value = emptyMap()
            learned = emptyMap()
        }
    }

    /**
     * Drops the state of channels that are gone (pruned, or their source removed): learned provider ids and
     * guide overrides, so neither file outgrows the cache it describes.
     */
    private fun dropChannelState(channels: List<Channel>) {
        if (channels.isEmpty()) return
        val keys = channels.mapTo(HashSet()) { it.key }
        val keptLearned = learned.filterKeys { it !in keys }
        if (keptLearned.size != learned.size) {
            learnedFile.write(keptLearned)
            learned = keptLearned
        }
        val updated = _overrides.value.filterKeys { it !in keys }
        if (updated.size == _overrides.value.size) return
        overridesFile.write(updated)
        _overrides.value = updated
    }

    /** [list] with each channel's learned provider ids (Spec 176 G1); [list] itself when there is nothing to add. */
    private fun withLearned(list: List<Channel>): List<Channel> {
        if (learned.isEmpty()) return list
        var changed = false
        val out = list.map { ch ->
            val ids = learned[ch.key]
            if (ids == null || ids == ch.learnedProviderIds) {
                ch
            } else {
                changed = true
                ch.copy(learnedProviderIds = ids)
            }
        }
        return if (changed) out else list
    }

    private fun ensureLoaded() {
        if (loaded) return
        val hash = AddressHash()
        learned = addressFreeKeys(learnedFile.read().orEmpty(), hash)
        val cached = cacheFile.read()?.channels.orEmpty()
        val converted = addressFreeChannels(cached, hash)
        cacheKeysOld = converted !== cached
        current = withLearned(LiveCompact.channels(converted))
        _channels.value = current
        _overrides.value = addressFreeKeys(overridesFile.read().orEmpty(), hash)
        loaded = true
    }

    companion object {
        const val LOST_RETENTION_MS = 30L * 24 * 60 * 60 * 1000

        /** The guide choices' file: channel key to override. */
        internal val OVERRIDES = MapSerializer(String.serializer(), EpgOverride.serializer())

        /** The learned provider ids' file: channel key to tokens. */
        internal val LEARNED = MapSerializer(String.serializer(), ListSerializer(String.serializer()))

        /** Channels a viewer can see: not lost. */
        fun visible(channels: List<Channel>): List<Channel> = channels.filter { it.lostAtMs == null }

        /**
         * [current] with [sourceId]'s block replaced by [fresh] (fresh order, first of any repeated
         * key, lost flags cleared),
         * followed by the source's channels [fresh] no longer lists, marked lost at [nowMs] (or
         * keeping their first lost time). The block stays where the source was; a new source goes
         * last. Lost channels past [LOST_RETENTION_MS] are pruned from every source.
         */
        internal fun mergeSource(
            current: List<Channel>,
            sourceId: String,
            fresh: List<Channel>,
            nowMs: Long
        ): List<Channel> {
            // Keys are unique: an untrusted listing that repeats one keeps its first entry.
            val unique = fresh.distinctBy { it.key }
            val freshKeys = unique.mapTo(HashSet()) { it.key }
            val block = unique.map { if (it.lostAtMs != null) it.copy(lostAtMs = null) else it } +
                current.filter { it.sourceId == sourceId && it.key !in freshKeys }
                    .map { if (it.lostAtMs == null) it.copy(lostAtMs = nowMs) else it }
            val out = ArrayList<Channel>(current.size + fresh.size)
            var placed = false
            for (ch in current) {
                if (ch.sourceId == sourceId) {
                    if (!placed) {
                        out += block
                        placed = true
                    }
                } else {
                    out += ch
                }
            }
            if (!placed) out += block
            return out.filter { it.lostAtMs == null || nowMs - it.lostAtMs < LOST_RETENTION_MS }
        }
    }
}
