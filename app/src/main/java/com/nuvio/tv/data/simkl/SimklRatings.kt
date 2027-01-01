package com.nuvio.tv.data.simkl

import android.util.Log
import com.nuvio.tv.core.tracking.TrackingAccountStore
import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingRefreshIntent
import com.nuvio.tv.core.tracking.sharesAnyId
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

private const val TAG = "SimklRatings"

/** What a rating write does to one Simkl entry (Spec 139 C2): set its 1-10 rating, or clear it. */
sealed interface SimklRatingChange {
    data class Set(val value: Int) : SimklRatingChange
    data object Remove : SimklRatingChange
}

/** How a [SimklRatings.update] ended. */
sealed interface SimklRatingOutcome {
    /** The profile is not signed in to Simkl: nothing asked. */
    data object NotConnected : SimklRatingOutcome

    /** No single watched Simkl entry is this title (D6: only titles Simkl has seen watched are rated). */
    data object NotWatched : SimklRatingOutcome

    /** The entry's Simkl id and the rating it held; [change] was sent, or null when the decision sent nothing. */
    data class Done(val simklId: Long, val before: Int?, val change: SimklRatingChange?) : SimklRatingOutcome

    /** Sync or write failed (offline, Simkl down, the day's requests spent, the title not matched). */
    data object Failed : SimklRatingOutcome
}

/**
 * Detail Rate's Simkl ratings (Spec 139 C2; mockup `spec-139-rate-to-simkl` R1-R4). One update: a user-asked sync (one
 * `/sync/activities` when nothing moved), then, under the writer's lock (Simkl's 20 s per-user write lock), the title's
 * watched entry in the synced snapshot, [decide] given its Simkl id and current rating, and `POST /sync/ratings` or
 * `/sync/ratings/remove` by the entry's own Simkl id. Films go under `movies`, everything else under `shows` (Simkl
 * folds anime into `shows` for ratings). Rating a watched film moves no list (live test, Spec 139 D7).
 */
@Singleton
class SimklRatings @Inject constructor(
    private val accounts: TrackingAccountStore,
    private val sync: SimklSync,
    private val store: SimklSyncStore,
    private val writer: SimklHistoryWriter
) {
    suspend fun update(
        profileId: Int,
        ids: TrackingExternalIds,
        movie: Boolean,
        decide: suspend (simklId: Long, before: Int?) -> SimklRatingChange?
    ): SimklRatingOutcome {
        if (accounts.get(profileId, TrackingProviderId.SIMKL)?.revoked != false) return SimklRatingOutcome.NotConnected
        if (!ids.hasAny) return SimklRatingOutcome.NotWatched
        return try {
            // Read before anything is sent: an account change from here on drops the local edit (remember).
            val generation = store.generation(profileId)
            val seen = writer.sendCount()
            if (!sync.refresh(profileId, TrackingRefreshIntent.USER_INITIATED)) return SimklRatingOutcome.Failed
            var outcome: SimklRatingOutcome = SimklRatingOutcome.NotWatched
            val reply = writer.listWrite(profileId, seen) { stale ->
                // Something was sent since the sync: read Simkl again, so a rating set elsewhere meanwhile is seen.
                if (stale && !sync.pullNow(profileId)) {
                    outcome = SimklRatingOutcome.Failed
                    return@listWrite null
                }
                val entry = simklRatingEntry(store.get(profileId), ids, movie) ?: return@listWrite null
                val simklId = entry.media?.simklId ?: return@listWrite null
                val before = entry.userRating?.roundToInt()
                val change = decide(simklId, before)
                outcome = SimklRatingOutcome.Done(simklId, before, change)
                change?.let { simklRatingRequest(simklId, movie, it) }
            }
            if (reply != null && simklNotFoundCount(reply.body) > 0) return SimklRatingOutcome.Failed
            (outcome as? SimklRatingOutcome.Done)?.takeIf { reply != null }?.let { done -> remember(profileId, generation, done) }
            outcome
        } catch (error: CancellationException) {
            throw error
        } catch (_: SimklSignedOutException) {
            SimklRatingOutcome.NotConnected
        } catch (error: IOException) {
            Log.w(TAG, "Simkl rating not sent: ${error.javaClass.simpleName}")
            SimklRatingOutcome.Failed
        }
    }

    /**
     * Puts what was just sent into the stored snapshot, so the next choice decides from it: Simkl's `rated_at` may take
     * a while to move, and a sync until then would still read the old rating. Done under the sync's lock
     * ([SimklSync.editSnapshot]), so a pull in flight cannot overwrite it; dropped after an account change since
     * [generation]. A failed write is only logged.
     */
    private suspend fun remember(profileId: Int, generation: Long, done: SimklRatingOutcome.Done) {
        val change = done.change ?: return
        val rating = (change as? SimklRatingChange.Set)?.value?.toDouble()
        try {
            sync.editSnapshot(profileId, generation) { snapshot ->
                snapshot.copy(entries = snapshot.entries.map { entry ->
                    if (entry.media?.simklId == done.simklId) entry.copy(userRating = rating) else entry
                })
            }
        } catch (error: IOException) {
            Log.w(TAG, "Simkl rating not kept locally: ${error.javaClass.simpleName}")
        }
    }
}

/**
 * The one synced entry of the title [ids] names that the profile has watched (a completed film; a show with a watched
 * episode or Completed), or null when there is none or more than one (two Simkl entries for one page: which to rate
 * is not knowable, as Library removals refuse).
 */
internal fun simklRatingEntry(snapshot: SimklSnapshot?, ids: TrackingExternalIds, movie: Boolean): SimklEntry? {
    val matches = snapshot?.entries.orEmpty().filter { entry ->
        entry.isMovie == movie && entry.media?.externalIds()?.sharesAnyId(ids) == true
    }
    return matches.singleOrNull()?.takeIf { it.watched() }
}

private fun SimklEntry.watched(): Boolean =
    status == SimklListStatus.COMPLETED ||
        (!isMovie && ((watchedEpisodesCount ?: 0) > 0 || seasons.any { it.episodes.isNotEmpty() }))

internal fun simklRatingRequest(simklId: Long, movie: Boolean, change: SimklRatingChange): SimklRequest {
    val body = buildJsonObject {
        putJsonArray(if (movie) "movies" else "shows") {
            add(buildJsonObject {
                putJsonObject("ids") { put("simkl", simklId) }
                if (change is SimklRatingChange.Set) put("rating", change.value)
            })
        }
    }
    val path = if (change is SimklRatingChange.Set) "/sync/ratings" else "/sync/ratings/remove"
    return SimklRequest(SimklHttpMethod.POST, path, jsonBody = body.toString())
}
