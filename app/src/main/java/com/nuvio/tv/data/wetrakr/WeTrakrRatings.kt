package com.nuvio.tv.data.wetrakr

import android.util.Log
import com.nuvio.tv.core.tracking.TrackingAccountStore
import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingRefreshIntent
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

private const val TAG = "WeTrakrRatings"

/** What a rating write does to one WeTrakr title (W2d): set its 0-10 rating, or clear it. */
sealed interface WeTrakrRatingChange {
    data class Set(val value: Double) : WeTrakrRatingChange
    data object Remove : WeTrakrRatingChange
}

/** How a [WeTrakrRatings.update] ended (Simkl's `SimklRatingOutcome`, by WeTrakr id). */
sealed interface WeTrakrRatingOutcome {
    /** The profile is not signed in to WeTrakr: nothing asked. */
    data object NotConnected : WeTrakrRatingOutcome

    /** No single title WeTrakr has seen the profile watch is this one (Spec 139 D6, as Simkl). */
    data object NotWatched : WeTrakrRatingOutcome

    /** The title's WeTrakr id and the rating it held; [change] was sent, or null when the decision sent nothing. */
    data class Done(val wetrakrId: Long, val before: Double?, val change: WeTrakrRatingChange?) : WeTrakrRatingOutcome

    /** Sync or write failed (offline, WeTrakr down, an allowance spent or the key off, the title not matched). */
    data object Failed : WeTrakrRatingOutcome
}

/**
 * Detail Rate's WeTrakr ratings (Spec 166 W2d; Spec 139 C2 with WeTrakr in Simkl's place, mockup `spec-166-wetrakr`
 * Rate note). One update: a user-asked sync (one `last_activities` call when nothing moved), then the title as the synced
 * snapshot knows it, [decide] given its WeTrakr id and the user's current rating (0-10, one decimal: a 7.5 set on WeTrakr
 * is kept unless rated again here, which the caller decides), and `POST /sync/ratings` or `/sync/ratings/remove` by
 * that WeTrakr id. WeTrakr has no per-user write lock (Simkl's reason for its writer turn), so no writer lock here:
 * ratings never reorder against marks, and the caller sends one choice at a time.
 */
class WeTrakrRatings(
    private val accounts: TrackingAccountStore,
    private val sync: WeTrakrSync,
    private val store: WeTrakrSyncStore,
    private val session: WeTrakrSession
) {
    suspend fun update(
        profileId: Int,
        ids: TrackingExternalIds,
        movie: Boolean,
        decide: suspend (wetrakrId: Long, before: Double?) -> WeTrakrRatingChange?
    ): WeTrakrRatingOutcome {
        if (accounts.get(profileId, TrackingProviderId.WETRAKR)?.revoked != false) return WeTrakrRatingOutcome.NotConnected
        val target = ids.toWeTrakrIds() ?: return WeTrakrRatingOutcome.NotWatched
        return try {
            // Read before anything is sent: an account change from here on drops the local edit (remember).
            val generation = store.generation(profileId)
            if (!sync.refresh(profileId, TrackingRefreshIntent.USER_INITIATED)) return WeTrakrRatingOutcome.Failed
            val snapshot = store.get(profileId) ?: return WeTrakrRatingOutcome.Failed
            val type = if (movie) WeTrakrMediaType.MOVIE else WeTrakrMediaType.SHOW
            val wetrakrId = weTrakrWatchedTitleId(snapshot, target, type) ?: return WeTrakrRatingOutcome.NotWatched
            val before = snapshot.ratings.firstOrNull { it.type == type && it.ids.sameTitle(wetrakrId, target) }?.rating
            val change = decide(wetrakrId, before) ?: return WeTrakrRatingOutcome.Done(wetrakrId, before, null)
            val reply = session.call(profileId, weTrakrRatingRequest(wetrakrId, movie, change))
            if (weTrakrNotFoundCount(reply.body) > 0) return WeTrakrRatingOutcome.Failed
            remember(profileId, generation, type, target.copy(wetrakr = wetrakrId), change)
            WeTrakrRatingOutcome.Done(wetrakrId, before, change)
        } catch (error: CancellationException) {
            throw error
        } catch (_: WeTrakrSignedOutException) {
            WeTrakrRatingOutcome.NotConnected
        } catch (error: IOException) {
            Log.w(TAG, "WeTrakr rating not sent: ${error.javaClass.simpleName}")
            WeTrakrRatingOutcome.Failed
        }
    }

    /**
     * Puts what was just sent into the stored snapshot, so the next choice decides from it: a sync before WeTrakr's
     * ratings stamp moves would still read the old value. Dropped after an account change since [generation]; a failed
     * save is only logged.
     */
    private suspend fun remember(profileId: Int, generation: Long, type: WeTrakrMediaType, ids: WeTrakrIds, change: WeTrakrRatingChange) {
        try {
            sync.editSnapshot(profileId, generation) { snapshot ->
                val others = snapshot.ratings.filterNot { it.type == type && it.ids.sameTitle(checkNotNull(ids.wetrakr), ids) }
                val set = (change as? WeTrakrRatingChange.Set)?.let { listOf(WeTrakrRating(type, ids, it.value)) }.orEmpty()
                snapshot.copy(ratings = set + others)
            }
        } catch (error: IOException) {
            Log.w(TAG, "WeTrakr rating not kept locally: ${error.javaClass.simpleName}")
        }
    }
}

/** The same title as WeTrakr id [wetrakrId] / external [ids] name it (WeTrakr's id first when the row has one). */
private fun WeTrakrIds.sameTitle(wetrakrId: Long, ids: WeTrakrIds): Boolean =
    if (wetrakr != null) wetrakr == wetrakrId else copy(wetrakr = null).matches(ids.copy(wetrakr = null))

/**
 * The WeTrakr id of the one title of [type] the profile has watched that [ids] name: a film with a play, a show with a
 * watched episode or on the watched list. Null when there is none, the snapshot does not carry its WeTrakr id, or two
 * WeTrakr titles match (which to rate is not knowable, as Simkl refuses).
 */
internal fun weTrakrWatchedTitleId(snapshot: WeTrakrSnapshot, ids: WeTrakrIds, type: WeTrakrMediaType): Long? {
    val external = ids.copy(wetrakr = null)
    // A compact watched row may carry only WeTrakr's id: the list and playing rows name it (as the projection does).
    val titles = WeTrakrTitleIndex(snapshot)
    val found = buildList {
        if (type == WeTrakrMediaType.MOVIE) {
            snapshot.watchedMovies.map { titles.resolve(type, it.ids) }.filter { it.matches(external) }.forEach { add(it.wetrakr) }
        } else {
            snapshot.watchedEpisodes.map { titles.resolve(type, it.showIds.merged(WeTrakrIds(wetrakr = it.showId))) }
                .filter { it.matches(external) }.forEach { add(it.wetrakr) }
        }
        snapshot.list(WeTrakrStatus.WATCHED).filter { it.type == type && it.ids.matches(external) }.forEach { add(it.ids.wetrakr) }
    }
    return found.filterNotNull().distinct().singleOrNull()
}

/** `{"movies"|"shows": [{"id": N, "rating": 7.0}]}` to `/sync/ratings`, or without the value to `/sync/ratings/remove`. */
internal fun weTrakrRatingRequest(wetrakrId: Long, movie: Boolean, change: WeTrakrRatingChange): WeTrakrRequest {
    val body = buildJsonObject {
        putJsonArray(if (movie) "movies" else "shows") {
            add(buildJsonObject {
                put("id", wetrakrId)
                if (change is WeTrakrRatingChange.Set) put("rating", change.value)
            })
        }
    }
    val path = if (change is WeTrakrRatingChange.Set) "/sync/ratings" else "/sync/ratings/remove"
    return WeTrakrRequest(WeTrakrHttpMethod.POST, path, jsonBody = body.toString())
}
