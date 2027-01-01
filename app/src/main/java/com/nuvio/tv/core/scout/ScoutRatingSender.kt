package com.nuvio.tv.core.scout

import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingSource
import com.nuvio.tv.core.tracking.TrackingSourceController
import com.nuvio.tv.core.tracking.parseTrackingExternalIds
import com.nuvio.tv.data.simkl.SimklRatingChange
import com.nuvio.tv.data.simkl.SimklRatingOutcome
import com.nuvio.tv.data.simkl.SimklRatings
import com.nuvio.tv.data.wetrakr.WeTrakrRatingChange
import com.nuvio.tv.data.wetrakr.WeTrakrRatingOutcome
import com.nuvio.tv.data.wetrakr.WeTrakrRatings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** The 1-10 value a Rate choice sends to a tracker (Spec 139 D4): Nuvio Arc's 3 / 7 / 10 (ysosrs 5575b0be0, GPL-3.0). */
val ScoutRating.trackerValue: Int
    get() = when (this) {
        ScoutRating.NOT_FOR_ME -> 3
        ScoutRating.LIKE -> 7
        ScoutRating.LOVE -> 10
    }

/** What one Rate choice does on the tracker, before it is sent. */
sealed interface ScoutPushStep {
    /** Set the tracker's rating to [value] (1-10), or clear it (null). */
    data class Send(val value: Int?) : ScoutPushStep

    /** The tracker already holds what Rate wants (or nothing, for a clear). */
    data object Done : ScoutPushStep

    /** The tracker holds a rating the user gave there (D5): it stays. */
    data object Keep : ScoutPushStep
}

/**
 * Rate only ever replaces or removes a tracker rating Nuvio sent itself (D5, Arc's `planPush`): [wanted] is the value
 * Rate wants there now (null: cleared), [remote] what the tracker holds (WeTrakr's may carry a decimal, which Nuvio never
 * sends, so it is always the user's own: Spec 166 D12), [lastSent] what Nuvio last sent it for the title.
 */
fun scoutPushStep(wanted: Int?, remote: Double?, lastSent: Int?): ScoutPushStep {
    val nuvioOwns = remote != null && lastSent != null && remote == lastSent.toDouble()
    return when {
        remote == wanted?.toDouble() -> ScoutPushStep.Done
        wanted == null -> if (nuvioOwns) ScoutPushStep.Send(null) else ScoutPushStep.Keep
        remote == null || nuvioOwns -> ScoutPushStep.Send(wanted)
        else -> ScoutPushStep.Keep
    }
}

/**
 * The detail page's message after a Rate choice went to [tracker] (mockup R1-R4; Spec 166 D12 for WeTrakr); none when
 * nothing is said.
 */
sealed interface ScoutRateMessage {
    val tracker: TrackingProviderId

    data class Rated(val value: Int, override val tracker: TrackingProviderId) : ScoutRateMessage
    data class Kept(val value: Double, override val tracker: TrackingProviderId) : ScoutRateMessage
    data class Removed(override val tracker: TrackingProviderId) : ScoutRateMessage
    data class Failed(override val tracker: TrackingProviderId) : ScoutRateMessage
}

/** The tracker Rate sends to (Spec 166 D12): WeTrakr while it is the Continue Watching source, else Simkl as before. */
fun scoutRateTracker(progressSource: TrackingSource): TrackingProviderId =
    if (progressSource == TrackingSource.WETRAKR) TrackingProviderId.WETRAKR else TrackingProviderId.SIMKL

/**
 * Sends a saved detail rating to the Rate tracker ([scoutRateTracker]; Spec 139 C2, D4-D6, Spec 166 D12): only for a
 * title that tracker has seen the profile watch, never over a rating the user set there. What Nuvio sent per tracker
 * title is kept in the profile's `scout` store, so a later choice knows which value is its own. Sends run one at a time
 * in the order queued, in a scope that outlives the detail page (a choice made just before leaving still reaches the
 * tracker; its message is then not shown).
 */
@Singleton
class ScoutRatingSender @Inject constructor(
    private val simkl: SimklRatings,
    private val wetrakr: WeTrakrRatings,
    private val sources: TrackingSourceController,
    private val repository: ScoutPicksRepository
) {
    // Not IO: the send starts on the caller's thread (UNDISPATCHED, to take its place in the queue), and a withContext
    // onto the scope's own dispatcher would not leave it; Default makes the withContext(IO) below a real hop off Main.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val order = Mutex()

    /** The tracker a choice made now goes to. */
    suspend fun tracker(): TrackingProviderId = scoutRateTracker(sources.effectiveProgressSource.first())

    /**
     * Queues the send of [rating] (null: cleared) for the title and returns its message to come. The send takes its
     * place in the queue before this returns, so choices sent in order reach the tracker in that order. Any failure of
     * the send is said as [ScoutRateMessage.Failed] for the tracker it went to, never thrown.
     */
    fun send(
        profileId: Int,
        contentId: String,
        imdbId: String?,
        tmdbId: Int?,
        tv: Boolean,
        rating: ScoutRating?
    ): Deferred<ScoutRateMessage?> = scope.async(start = CoroutineStart.UNDISPATCHED) {
        order.withLock {
            withContext(Dispatchers.IO) {
                val tracker = tracker()
                try {
                    val ids = scoutTrackerIds(contentId, imdbId, tmdbId)
                    val wanted = rating?.trackerValue
                    if (tracker == TrackingProviderId.WETRAKR) sendToWeTrakr(profileId, ids, !tv, wanted)
                    else sendToSimkl(profileId, ids, !tv, wanted)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    ScoutRateMessage.Failed(tracker)
                }
            }
        }
    }

    private suspend fun sendToSimkl(profileId: Int, ids: TrackingExternalIds, movie: Boolean, wanted: Int?): ScoutRateMessage? {
        var step: ScoutPushStep = ScoutPushStep.Done
        var lastSent: Int? = null
        val outcome = simkl.update(profileId, ids, movie) { simklId, before ->
            lastSent = repository.simklSent(profileId, simklId)
            step = scoutPushStep(wanted, before?.toDouble(), lastSent)
            (step as? ScoutPushStep.Send)?.let { send -> send.value?.let(SimklRatingChange::Set) ?: SimklRatingChange.Remove }
        }
        if (outcome !is SimklRatingOutcome.Done) {
            return if (outcome == SimklRatingOutcome.Failed) ScoutRateMessage.Failed(TrackingProviderId.SIMKL) else null
        }
        return said(TrackingProviderId.SIMKL, step, wanted, lastSent, outcome.before?.toDouble()) { value ->
            repository.setSimklSent(profileId, outcome.simklId, value)
        }
    }

    private suspend fun sendToWeTrakr(profileId: Int, ids: TrackingExternalIds, movie: Boolean, wanted: Int?): ScoutRateMessage? {
        var step: ScoutPushStep = ScoutPushStep.Done
        var lastSent: Int? = null
        val outcome = wetrakr.update(profileId, ids, movie) { wetrakrId, before ->
            lastSent = repository.weTrakrSent(profileId, wetrakrId)
            step = scoutPushStep(wanted, before, lastSent)
            (step as? ScoutPushStep.Send)?.let { send ->
                send.value?.let { WeTrakrRatingChange.Set(it.toDouble()) } ?: WeTrakrRatingChange.Remove
            }
        }
        if (outcome !is WeTrakrRatingOutcome.Done) {
            return if (outcome == WeTrakrRatingOutcome.Failed) ScoutRateMessage.Failed(TrackingProviderId.WETRAKR) else null
        }
        return said(TrackingProviderId.WETRAKR, step, wanted, lastSent, outcome.before) { value ->
            repository.setWeTrakrSent(profileId, outcome.wetrakrId, value)
        }
    }

    /** Records what Nuvio now owns on [tracker] ([remember]) after [step] went, and the message to show. */
    private suspend fun said(
        tracker: TrackingProviderId,
        step: ScoutPushStep,
        wanted: Int?,
        lastSent: Int?,
        before: Double?,
        remember: suspend (Int?) -> Unit
    ): ScoutRateMessage? = when (step) {
        is ScoutPushStep.Send -> {
            remember(step.value)
            step.value?.let { ScoutRateMessage.Rated(it, tracker) } ?: ScoutRateMessage.Removed(tracker)
        }
        // The user's own rating there: Nuvio no longer owns any value for it. Said only when a choice was kept out.
        ScoutPushStep.Keep -> {
            remember(null)
            before?.takeIf { wanted != null }?.let { ScoutRateMessage.Kept(it, tracker) }
        }
        // Nothing to send; a value Nuvio sent that the tracker no longer holds is no longer Nuvio's (a later rating the
        // user gives there with the same number must not read as Nuvio's own).
        ScoutPushStep.Done -> {
            if (lastSent != null && lastSent.toDouble() != before) remember(null)
            null
        }
    }
}

/** The ids a tracker can match the title by: its page id's, plus the meta's IMDb id and the resolved TMDB id. */
internal fun scoutTrackerIds(contentId: String, imdbId: String?, tmdbId: Int?): TrackingExternalIds =
    parseTrackingExternalIds(contentId).mergeMissing(
        TrackingExternalIds(imdb = imdbId?.takeIf { it.startsWith("tt") }, tmdb = tmdbId?.toLong())
    )
