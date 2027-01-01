package com.nuvio.tv.data.wetrakr

import android.util.Log
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * Watched marks and unmarks WeTrakr could not take while the profile or the app key was paused (Spec 166 W1e; parity
 * with Simkl's `SimklPendingMarks`, D1): kept per profile in `pending_<profileId>.json` under [directory] (the
 * `wetrakr_sync` folder, never backed up) and sent after the reset by [WeTrakrHistoryWriter.replayPending], in call
 * order.
 *
 * One mark per film or episode ([sameItem]: the same numbers and any shared IMDb, TMDB or TVDB id, so a mark made by one
 * id and an unmark by another still meet): a later mark or unmark replaces the earlier one, so only the user's last word
 * on it is sent. One exception: a mark by hand never replaces a kept real play (a finished scrobble, replayed as a
 * rewatch): the play already marks it and would otherwise be lost. At most [CAP] are kept; past that the oldest go (the count is logged). The marks
 * belong to the grant they were made under: the writer clears them on every grant change.
 */
class WeTrakrPendingMarks(
    private val directory: File,
    private val io: CoroutineDispatcher,
    private val logDropped: (Int) -> Unit = { Log.w(TAG, "Dropped $it pending WeTrakr marks over the cap") }
) {
    private val mutex = Mutex()

    // Read and written under [mutex]; a missing key means the file was not read yet.
    private val marks = mutableMapOf<Int, List<WeTrakrPendingMark>>()

    suspend fun add(profileId: Int, added: Collection<WeTrakrPendingMark>) {
        if (added.isEmpty()) return
        mutex.withLock {
            // The last word on each item wins, within the call too.
            var merged = loaded(profileId)
            for (mark in added) {
                if (!mark.allowRewatch && mark.op == WeTrakrPendingOp.ADD && merged.any { it.isRealPlayOf(mark) }) continue
                merged = merged.filterNot { it.sameItem(mark) } + mark
            }
            val over = merged.size - CAP
            if (over > 0) logDropped(over)
            save(profileId, if (over > 0) merged.drop(over) else merged)
        }
    }

    suspend fun get(profileId: Int): List<WeTrakrPendingMark> = mutex.withLock { loaded(profileId) }

    /** The oldest run of marks sent alike (one op, one rewatch rule: one write call); empty when nothing is pending. */
    suspend fun firstBatch(profileId: Int, max: Int): List<WeTrakrPendingMark> = mutex.withLock {
        val all = loaded(profileId)
        val first = all.firstOrNull() ?: return@withLock emptyList()
        all.takeWhile { it.op == first.op && it.allowRewatch == first.allowRewatch }.take(max)
    }

    /** Drops these marks (sent, or refused for good); marks replaced or added meanwhile stay. */
    suspend fun drop(profileId: Int, sent: Collection<WeTrakrPendingMark>) {
        if (sent.isEmpty()) return
        val gone = sent.toSet()
        mutex.withLock { save(profileId, loaded(profileId).filterNot { it in gone }) }
    }

    /**
     * Drops the kept marks of these items ([onlyOp]'s alone when given): a write sent now is the user's later word on
     * them. [keepRealPlays]: a mark by hand leaves a kept real play of the same item to be replayed.
     */
    internal suspend fun supersede(
        profileId: Int,
        targets: Collection<WeTrakrTarget>,
        onlyOp: WeTrakrPendingOp? = null,
        keepRealPlays: Boolean = false
    ) {
        if (targets.isEmpty()) return
        val gone: (WeTrakrPendingMark) -> Boolean = { mark ->
            (onlyOp == null || mark.op == onlyOp) && !(keepRealPlays && mark.allowRewatch) && targets.any { mark.sameItem(it) }
        }
        mutex.withLock {
            val current = loaded(profileId)
            if (current.any(gone)) save(profileId, current.filterNot(gone))
        }
    }

    suspend fun clear(profileId: Int) {
        mutex.withLock {
            marks[profileId] = emptyList()
            withContext(io + NonCancellable) {
                file(profileId).delete()
                tempFile(profileId).delete()
            }
        }
    }

    private suspend fun loaded(profileId: Int): List<WeTrakrPendingMark> =
        marks[profileId] ?: withContext(io) { read(profileId) }.also { marks[profileId] = it }

    /** Not cancellable: the file and the copy in memory always change together. */
    private suspend fun save(profileId: Int, next: List<WeTrakrPendingMark>) {
        withContext(io + NonCancellable) {
            if (next.isEmpty()) {
                file(profileId).delete()
            } else {
                write(profileId, weTrakrJson.encodeToString(ListSerializer(WeTrakrPendingMark.serializer()), next))
            }
            marks[profileId] = next
        }
    }

    /** An unreadable file holds nothing: marks are a best effort, the user can mark again. */
    private fun read(profileId: Int): List<WeTrakrPendingMark> {
        val file = file(profileId)
        if (!file.isFile) return emptyList()
        return try {
            weTrakrJson.decodeFromString(ListSerializer(WeTrakrPendingMark.serializer()), file.readText())
                .filter { it.target() != null }
        } catch (_: IOException) {
            emptyList()
        } catch (_: SerializationException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    /** Temp file then rename, so a kill mid-write leaves the previous list whole. */
    private fun write(profileId: Int, text: String) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create the WeTrakr sync folder")
        val temp = tempFile(profileId)
        temp.writeText(text)
        if (!temp.renameTo(file(profileId))) {
            temp.delete()
            throw IOException("Cannot replace the WeTrakr pending marks")
        }
    }

    private fun file(profileId: Int) = File(directory, "pending_$profileId.json")

    private fun tempFile(profileId: Int) = File(directory, "pending_$profileId.json.tmp")

    companion object {
        const val CAP = 500
        private const val TAG = "WeTrakrPending"
    }
}

@Serializable
enum class WeTrakrPendingOp {
    ADD,
    REMOVE;

    val opposite: WeTrakrPendingOp get() = if (this == ADD) REMOVE else ADD
}

/**
 * One stored mark: a [WeTrakrTarget] plus its op. [watchedAtEpochMs] is the time of the mark (sent as `tracked_at`, so a
 * replay logs the play when it happened); [allowRewatch] is true for a play the player finished (a real watch), false
 * for a mark made by hand.
 */
@Serializable
data class WeTrakrPendingMark(
    val op: WeTrakrPendingOp,
    val ids: WeTrakrIds,
    val title: String? = null,
    val year: Int? = null,
    val season: Int? = null,
    val number: Int? = null,
    val watchedAtEpochMs: Long? = null,
    val allowRewatch: Boolean = false
) {
    fun sameItem(other: WeTrakrPendingMark): Boolean = sameItem(other.ids, other.season, other.number)

    internal fun sameItem(target: WeTrakrTarget): Boolean = sameItem(target.ids, target.season, target.number)

    private fun sameItem(otherIds: WeTrakrIds, otherSeason: Int?, otherNumber: Int?): Boolean =
        season == otherSeason && number == otherNumber && ids.copy(wetrakr = null).matches(otherIds.copy(wetrakr = null))

    /** A kept real play of [hand]'s item. */
    fun isRealPlayOf(hand: WeTrakrPendingMark): Boolean = op == WeTrakrPendingOp.ADD && allowRewatch && sameItem(hand)

    /** Null for a stored mark that is no longer sendable (no external id, half an episode): it is dropped on read. */
    internal fun target(): WeTrakrTarget? {
        val sendable = ids.copy(wetrakr = null).takeUnless { it.isEmpty } ?: return null
        if ((season == null) != (number == null)) return null
        return WeTrakrTarget(sendable, title, year, season, number)
    }
}

internal fun WeTrakrTarget.toPendingMark(op: WeTrakrPendingOp, watchedAtEpochMs: Long?, allowRewatch: Boolean) = WeTrakrPendingMark(
    op = op,
    ids = ids,
    title = title,
    year = year,
    season = season,
    number = number,
    watchedAtEpochMs = watchedAtEpochMs.takeIf { op == WeTrakrPendingOp.ADD },
    allowRewatch = allowRewatch && op == WeTrakrPendingOp.ADD
)
