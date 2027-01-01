package com.nuvio.tv.core.util

import java.util.Collections

/**
 * Bounded, thread-safe LRU map (Spec 149 L2): an access-order LinkedHashMap that drops the
 * least-recently-used entry past [maxSize], wrapped in a synchronized map. Ported from
 * NuvioTV-Lite `core/util/LruCacheMap.kt` (hackerslash/NuvioTV-Lite 307606122, GPL-3.0);
 * modified: [maxSize] validated.
 *
 * For process-lifetime caches read and written by key. Iterating its views needs a
 * `synchronized(map)` block (Collections.synchronizedMap contract).
 */
fun <K, V> lruCacheMap(maxSize: Int): MutableMap<K, V> {
    require(maxSize > 0) { "maxSize must be positive: $maxSize" }
    return Collections.synchronizedMap(object : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maxSize
    })
}
