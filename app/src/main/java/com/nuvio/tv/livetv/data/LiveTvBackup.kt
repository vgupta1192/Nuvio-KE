package com.nuvio.tv.livetv.data

import com.nuvio.tv.data.local.localStoreJson
import kotlinx.serialization.KSerializer

/**
 * What a backup holds of the Live TV files that carry channel keys (Spec 220 D11): the same values with every
 * key free of addresses ([addressFreeKey]); favorites and recents are [LiveTvUserStore.backedUp]'s. The stores convert when they read and save at their next edit, so a
 * file on disk can still be in the old form when a backup is made. `livetv/aspect.json` never was in it (Spec 225 D5).
 */
internal object LiveTvBackup {
    const val HIDDEN_FILE = "livetv/hidden.json"
    const val OVERRIDES_FILE = "livetv/epg-overrides.json"
    const val LEARNED_FILE = "livetv/learned-provider-ids.json"

    /**
     * The text to back up for the catalog file [store]: [text] itself for a file never in the old form, null
     * (leave the file out) when one that can be does not parse.
     */
    fun fileText(store: String, text: String): String? = when (store) {
        HIDDEN_FILE -> converted(text, HiddenFile.serializer()) { it.addressFree() }
        // A guide whose own channel id is an address is left out: the TV needs it raw to find the guide.
        OVERRIDES_FILE -> converted(text, ChannelRepository.OVERRIDES) { overrides ->
            addressFreeKeys(overrides).filterValues { it.ref?.epgChannelId?.contains("://") != true }
        }
        LEARNED_FILE -> converted(text, ChannelRepository.LEARNED) { addressFreeKeys(it) }
        else -> text
    }

    private fun <T> converted(text: String, serializer: KSerializer<T>, convert: (T) -> T): String? {
        val value = try {
            localStoreJson.decodeFromString(serializer, text)
        } catch (_: IllegalArgumentException) {
            // SerializationException included (it extends IllegalArgumentException).
            return null
        }
        return localStoreJson.encodeToString(serializer, convert(value))
    }
}
