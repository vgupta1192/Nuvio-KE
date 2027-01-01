package com.nuvio.tv.data.mdblist

import android.util.Log
import com.nuvio.tv.domain.model.ContentRatingCap
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Spec 190: a title's MDBList `age_rating` as a rating-limit tier for the active profile ([ContentRatingCap.ofMdbListAge],
 * D3), the fallback for a title with no US and no usable non-US rating. Null is unknown, which a limit hides: the
 * profile has no MDBList key of its own (D4), MDBList has no age, the daily pause, a failure, an id MDBList cannot look
 * up, or (for [known]) no answer cached yet. Callers ask only under a cap at or above
 * [ContentRatingCap.MDBLIST_AGE_FLOOR] (below it no answer could let the title through).
 */
interface MdbListAgeTier {
    /** The cached answer, else one MDBList call (search and Detail wait for it, bounded by the caller). */
    suspend fun of(itemId: String, itemType: String): ContentRatingCap?

    /**
     * D5 (catalog rows never wait): the cached answers for a row's [titles] (id to type) only; an unknown one is absent.
     * A miss queues a background lookup whose answer lands in the cache, so the title's next load can place it. A
     * profile or key that changes meanwhile leaves them all unknown.
     */
    suspend fun known(titles: Collection<Pair<String, String>>): Map<Pair<String, String>, ContentRatingCap>
}

/**
 * [ratings]' ages for [activeProfileId]'s key. Background lookups (D5) run [WORKERS] at a time on [scope], at most
 * [QUEUE_CAPACITY] waiting and each title once while queued; a full queue drops the title until its next load. While
 * the day's allowance is paused the session refuses each one unsent. A lookup is made for the profile that queued it
 * (its own key, D4). [activeProfileId] null (unreadable) is unknown, never a lookup. [MdbListClient] sends one call at a time behind a
 * fair lock, so one worker keeps at most one background call ahead of a Detail or search wait.
 */
internal class MdbListAgeTiers(
    private val ratings: MdbListRatings,
    private val activeProfileId: suspend () -> Int?,
    scope: CoroutineScope
) : MdbListAgeTier {
    private data class Queued(val profileId: Int, val itemId: String, val itemType: String)

    private val queue = Channel<Queued>(QUEUE_CAPACITY)
    private val queued = ConcurrentHashMap.newKeySet<Queued>()

    init {
        repeat(WORKERS) {
            scope.launch {
                for (title in queue) {
                    try {
                        fetch(title.profileId, title.itemId, title.itemType)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Nothing cached, so the title's next load queues it again.
                    } finally {
                        queued.remove(title)
                    }
                }
            }
        }
    }

    override suspend fun of(itemId: String, itemType: String): ContentRatingCap? = try {
        activeProfileId()?.let { fetch(it, itemId, itemType) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "MDBList age unavailable: ${e::class.simpleName}")
        null
    }

    override suspend fun known(titles: Collection<Pair<String, String>>): Map<Pair<String, String>, ContentRatingCap> {
        val profileId: Int
        val ages: Map<Pair<String, String>, MdbListRatings.CachedAge>
        try {
            profileId = activeProfileId() ?: return emptyMap()
            ages = ratings.cachedAgeRatings(profileId, titles) ?: return emptyMap()
            // Read once per row, so checked again at the end: a switch meanwhile leaves every title unknown.
            if (activeProfileId() != profileId) return emptyMap()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // An unreadable store hides these titles, never the whole row.
            Log.w(TAG, "MDBList age cache unavailable: ${e::class.simpleName}")
            return emptyMap()
        }
        val tiers = HashMap<Pair<String, String>, ContentRatingCap>()
        ages.forEach { (title, cached) ->
            when (cached) {
                is MdbListRatings.CachedAge.Known -> ContentRatingCap.ofMdbListAge(cached.age)?.let { tiers[title] = it }
                MdbListRatings.CachedAge.Unavailable -> Unit
                MdbListRatings.CachedAge.Miss -> {
                    val lookup = Queued(profileId, title.first, title.second)
                    if (queued.add(lookup) && queue.trySend(lookup).isFailure) queued.remove(lookup)
                }
            }
        }
        return tiers
    }

    private suspend fun fetch(profileId: Int, itemId: String, itemType: String): ContentRatingCap? =
        ContentRatingCap.ofMdbListAge(ratings.ageRating(profileId, itemId, itemType))

    internal companion object {
        private const val TAG = "MdbListAgeTier"
        const val WORKERS = 1
        const val QUEUE_CAPACITY = 200
    }
}
