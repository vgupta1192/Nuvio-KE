package com.nuvio.tv.ui.screens.home

import android.os.SystemClock

/** Ids that count for [ttlMs] after they were added. Not thread-safe: Main only, like its callers' other maps. */
internal class ExpiringIds(private val ttlMs: Long, private val nowMs: () -> Long = SystemClock::elapsedRealtime) {
    private val addedAtMs = HashMap<String, Long>()

    fun add(id: String) {
        addedAtMs[id] = nowMs()
    }

    fun remove(id: String) {
        addedAtMs.remove(id)
    }

    fun clear() = addedAtMs.clear()

    operator fun contains(id: String): Boolean {
        val addedAt = addedAtMs[id] ?: return false
        if (nowMs() - addedAt < ttlMs) return true
        addedAtMs.remove(id)
        return false
    }
}
