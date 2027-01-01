package com.nuvio.tv.core.builtinsources.usenet

import android.util.Log
import com.nuvio.tv.core.builtinsources.NewznabIndexer
import com.nuvio.tv.data.local.localStoreJson
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

private const val TAG = "NewznabIndexerStates"

/** What is kept per indexer: its caps, until when it is paused and when a check last passed. No secret. */
@Serializable
internal data class NewznabIndexerState(
    val caps: NewznabCapabilities? = null,
    val capsFetchedAt: Long = 0,
    val blockedUntil: Long = 0,
    val touchedAt: Long = 0,
    /** When [NewznabClient.verify] last passed (U4's "checked N min ago"); 0 = never on this TV. */
    val checkedAt: Long = 0,
)

/**
 * Spec 163 U2 (NM `NewznabIndexerState.kt`): caps and limit pauses per indexer, kept across restarts so neither costs
 * API hits again. Keyed by SHA-256 of the endpoint and key, so no secret is stored and an edited indexer starts fresh.
 * One JSON file in the cache folder, read on first use and written on each change (temp file + rename); a file that
 * does not read starts empty. Nothing is created until an indexer is first asked (Usenet on, Z6).
 */
internal class NewznabIndexerStates(private val file: () -> File, private val now: () -> Long) {
    private var states: MutableMap<String, NewznabIndexerState>? = null

    @Synchronized
    fun get(key: String): NewznabIndexerState? = loaded()[key]

    @Synchronized
    fun update(key: String, change: (NewznabIndexerState) -> NewznabIndexerState) {
        val states = loaded()
        states[key] = change(states[key] ?: NewznabIndexerState()).copy(touchedAt = now())
        // Deleted or edited indexers stop being touched: forget them and bound the size.
        states.entries.removeAll { now() - it.value.touchedAt > RETENTION_MS }
        while (states.size > MAX_ENTRIES) states.remove(states.minBy { it.value.touchedAt }.key)
        save(states)
    }

    private fun loaded(): MutableMap<String, NewznabIndexerState> = states ?: run {
        val target = file()
        val read = try {
            if (target.isFile) localStoreJson.decodeFromString(serializer, target.readText()) else emptyMap()
        } catch (e: Exception) {
            Log.w(TAG, "State unreadable, starting empty (${e.javaClass.simpleName})")
            emptyMap()
        }
        read.toMutableMap().also { states = it }
    }

    /** Best effort: a state not saved only costs a caps request or a pause after the next start. */
    private fun save(states: Map<String, NewznabIndexerState>) {
        try {
            val target = file()
            target.parentFile?.mkdirs()
            val tmp = File(target.path + ".tmp")
            FileOutputStream(tmp).use { it.write(localStoreJson.encodeToString(serializer, states).toByteArray(Charsets.UTF_8)) }
            if (!tmp.renameTo(target)) tmp.delete()
        } catch (e: Exception) {
            Log.w(TAG, "State not saved (${e.javaClass.simpleName})")
        }
    }

    companion object {
        const val RETENTION_MS = 30L * 24 * 3600 * 1000
        const val MAX_ENTRIES = 100
        private val serializer = MapSerializer(String.serializer(), NewznabIndexerState.serializer())

        /** The state key: SHA-256 of the endpoint and the key. */
        fun keyOf(indexer: NewznabIndexer): String = MessageDigest.getInstance("SHA-256")
            .digest("${indexer.endpoint() ?: indexer.url}\n${indexer.apiKey}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
