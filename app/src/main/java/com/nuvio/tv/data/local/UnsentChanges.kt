package com.nuvio.tv.data.local

/**
 * What the server has not got yet of one store's rows (Spec 201 D7, D8): the keys of the rows to upload, and the
 * pending deletes with the time of each removal. A key is on at most one of the two. The watch progress and the
 * watched items store each keep both lists beside their rows and change them in the same edit.
 *
 * A whole-title removal also leaves a title-wide entry: an episode another device played before the removal, which
 * this TV has not pulled yet, must not bring the title back. It is never sent; it only makes key deletes.
 */
internal class UnsentChanges(unsent: Set<String>, storedDeletes: Set<String>) {
    private val unsentKeys = unsent.toMutableSet()
    private val deletes = HashMap<String, Long>()

    val unsent: Set<String> get() = unsentKeys

    init {
        storedDeletes.forEach { entry ->
            // An entry that cannot be read is skipped.
            entry.substringBefore('|').toLongOrNull()?.let { deletes[entry.substringAfter('|')] = it }
        }
    }

    fun encodeDeletes(): Set<String> = deletes.mapTo(HashSet()) { (key, removedAt) -> "$removedAt|$key" }

    /** A play or mark made here: to be uploaded, and any removal queued before it is off. */
    fun saved(key: String) {
        unsentKeys += key
        deletes -= key
    }

    /** The row of [key] is not (or no longer) waiting for an upload. */
    fun uploaded(key: String) {
        unsentKeys -= key
    }

    fun retainUnsent(keep: (String) -> Boolean) {
        unsentKeys.retainAll(keep)
    }

    /** Queues the delete of [key], removed here at [removedAt]. */
    fun removed(key: String, removedAt: Long) {
        unsentKeys -= key
        queueDelete(key, removedAt)
    }

    /** All of [contentId] was removed here at [removedAt]: also covers its rows this TV does not know. */
    fun titleRemoved(contentId: String, removedAt: Long) {
        queueDelete(titleWideKey(contentId), removedAt)
    }

    /**
     * Settles the server's row [key], last changed at [remoteTime], against the removals made here. True: one covers it
     * and it must not come back (a title-wide one then queues this key's delete too). False: take it; if it changed
     * after its removal it was used elsewhere since, and its queued delete is dropped. The title-wide entry speaks only
     * for a row this TV does not know ([knownHere] false: no local row, not unsent).
     */
    fun settleRemote(key: String, contentId: String, remoteTime: Long, knownHere: Boolean): Boolean {
        val removedAt = deletes[key]
        if (removedAt != null) {
            if (remoteTime <= removedAt) return true
            // Not the last word: the whole title may have been removed later still.
            deletes -= key
        }
        val titleRemovedAt = deletes[titleWideKey(contentId)] ?: return false
        if (knownHere || key in unsentKeys || remoteTime > titleRemovedAt) return false
        queueDelete(key, titleRemovedAt)
        return true
    }

    fun removedAt(key: String): Long? = deletes[key]

    /** The queued deletes to send, with their removal times: of [keys], or all of them. */
    fun pendingDeletes(keys: Set<String>?): Map<String, Long> =
        deletes.filterKeys { !it.endsWith(TITLE_WIDE) && (keys == null || it in keys) }

    fun titleRemovals(): Map<String, Long> = deletes.filterKeys { it.endsWith(TITLE_WIDE) }

    /** Drops [done] ([pendingDeletes] or [titleRemovals]), except an entry removed again since it was read. */
    fun settled(done: Map<String, Long>) {
        done.forEach { (key, removedAt) -> if (deletes[key] == removedAt) deletes -= key }
    }

    private fun queueDelete(key: String, removedAt: Long) {
        deletes[key] = maxOf(removedAt, deletes[key] ?: removedAt)
    }

    private companion object {
        const val TITLE_WIDE = "|*"

        fun titleWideKey(contentId: String): String = contentId + TITLE_WIDE
    }
}
