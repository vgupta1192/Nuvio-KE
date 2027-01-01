package com.nuvio.tv.core.recommendations

import android.util.Log
import com.nuvio.tv.core.backup.writeAtomically
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * The ids of the rows this app put in the launcher's row, kept across restarts (Spec 228 F46). Some launchers
 * (tvlauncher 7.8.9) delete a row the user removes instead of marking it not browsable, and send no notice: an id
 * kept here whose row is gone was removed by the user. So an id must leave before the app deletes its row.
 *
 * Of this TV's row, not of a profile: a removal holds for every profile until the title is played, as a not
 * browsable row does. Grows only by a removal in the launcher.
 *
 * Only the launcher's removal and a wipe of the TV provider's own data were found to delete rows. The provider never
 * uses a row number twice, so a new row whose number is not above the last one shows the wipe: all is forgotten.
 */
internal class WatchNextRowMemory(filesDir: File) {
    @Serializable
    private data class Rows(val ids: Set<String> = emptySet(), val lastRow: Long = 0L)

    private val file = File(filesDir, FILE_NAME)

    fun read(): Set<String> = synchronized(lock) { load().ids }

    fun update(change: (Set<String>) -> Set<String>) = save { it.copy(ids = change(it.ids)) }

    /** The provider holds the rows [ids], the highest of them its row number [highestRow]. */
    fun found(ids: Set<String>, highestRow: Long) = save {
        Rows(ids = it.ids + ids, lastRow = maxOf(it.lastRow, highestRow))
    }

    /** [id] was inserted as the provider's row number [row]. */
    fun inserted(id: String, row: Long) = save {
        Rows(ids = if (row > it.lastRow) it.ids + id else setOf(id), lastRow = row)
    }

    private fun save(change: (Rows) -> Rows) = synchronized(lock) {
        val old = load()
        val new = change(old)
        if (new == old) return@synchronized
        try {
            writeAtomically(file) { it.write(Json.encodeToString(new).toByteArray()) }
        } catch (e: Exception) {
            // Forgetting lets a removed row come back; an id left behind would hide a title the user wants.
            Log.w(TvRecommendationManager.TAG, "row memory not saved", e)
            file.delete()
        }
    }

    private fun load(): Rows = try {
        if (file.exists()) Json.decodeFromString(file.readText()) else Rows()
    } catch (e: Exception) {
        Log.w(TvRecommendationManager.TAG, "row memory unreadable", e)
        Rows()
    }

    companion object {
        const val FILE_NAME = "watch_next_rows.json"
        private val lock = Any()

        fun clear(filesDir: File) {
            synchronized(lock) { File(filesDir, FILE_NAME).delete() }
        }
    }
}
