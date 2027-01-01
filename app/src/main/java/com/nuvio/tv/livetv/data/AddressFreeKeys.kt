package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.model.Channel
import java.security.MessageDigest

/**
 * Short hashes of addresses: the first 16 hex digits of a text's SHA-256. One instance per batch, on one
 * thread: it reuses its digest, since one per item is the native churn [ChannelIdentity] avoids. The digest
 * is made on first use, so a batch without addresses makes none.
 */
internal class AddressHash {
    private var digest: MessageDigest? = null

    fun of(text: String): String {
        val sha = digest ?: MessageDigest.getInstance("SHA-256").also { digest = it }
        // digest() also resets the instance for the next text.
        val bytes = sha.digest(text.toByteArray(Charsets.UTF_8))
        val out = CharArray(HASH_BYTES * 2)
        for (i in 0..<HASH_BYTES) {
            val byte = bytes[i].toInt() and 0xff
            out[2 * i] = HEX[byte ushr 4]
            out[2 * i + 1] = HEX[byte and 0x0f]
        }
        return String(out)
    }

    private companion object {
        const val HASH_BYTES = 8
        const val HEX = "0123456789abcdef"
    }
}

/**
 * [key] without a stream address in it (Spec 220 D11: addresses carry logins, and channel keys reach backups).
 * A key whose part after the source's `#` is a playlist address (`url:`) or holds `://` becomes
 * `<source>#uh:<hash of that part>`; any other key is returned unchanged, a converted one included. Every key
 * maker ends in this, and every reader of keys saved by 1.4.0 or older calls it, so old and new keys meet.
 */
internal fun addressFreeKey(key: String, hash: AddressHash = AddressHash()): String {
    val part = key.indexOf('#') + 1
    if (part == 0) return key
    if (!key.startsWith("url:", part) && key.indexOf("://", part) < 0) return key
    return key.substring(0, part) + "uh:" + hash.of(key.substring(part))
}

/** [map] by [addressFreeKey]; an entry already under the new key wins over a converted one. */
internal fun <V> addressFreeKeys(map: Map<String, V>, hash: AddressHash = AddressHash()): Map<String, V> {
    val out = LinkedHashMap<String, V>()
    for ((key, value) in map) {
        val converted = addressFreeKey(key, hash)
        if (converted == key) out[key] = value else out.putIfAbsent(converted, value)
    }
    return out
}

/** [channels] by [addressFreeKey], the first of any repeated key kept; [channels] itself when no key changes. */
internal fun addressFreeChannels(channels: List<Channel>, hash: AddressHash = AddressHash()): List<Channel> {
    var changed = false
    val out = channels.map { channel ->
        val key = addressFreeKey(channel.key, hash)
        if (key == channel.key) {
            channel
        } else {
            changed = true
            channel.copy(key = key)
        }
    }
    return if (changed) out.distinctBy { it.key } else channels
}
