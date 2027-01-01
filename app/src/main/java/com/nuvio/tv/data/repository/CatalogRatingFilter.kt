package com.nuvio.tv.data.repository

import android.util.Log
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.mdblist.MdbListAgeTier
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentRatingCap
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.NonUsRatingBoards
import com.nuvio.tv.domain.model.isRatingAllowed
import com.nuvio.tv.domain.repository.MetaRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Spec 64 K1b: drops the titles a capped profile may not see from an addon catalog row, on the
 * row's catalog rating (`app_extras.certification`, mapped by CatalogMapper) and its non-US
 * ratings (Spec 102 + 167 A, [isRatingAllowed]). Unknown ratings are hidden (D1). Only [CatalogRow.items] change: paging fields stay the addon's, so a filtered page
 * can be empty while the catalog goes on (CatalogRepositoryImpl handles that case).
 *
 * Search results get one rescue (K0: search series carry no catalog rating, and the addon's own
 * meta has one for about half of them): series without a US rating are looked up through
 * [MetaRepository.getMeta] on the row's addon, whose `ageRating` is the same addon field, before
 * the filter runs (Spec 102 R8): the meta's rating fills the row's, and both maps count together, so
 * the boards can still overrule a US code the meta brings (Spec 167 A); a lookup that does not complete leaves the title with no
 * non-US ratings, so the row's own never place it (hidden). At most [LOOKUP_CONCURRENCY] lookups wait at once across all rows, and one
 * row's batch stops at [LOOKUP_BUDGET_MS], time queued for a permit included; whatever is still
 * unresolved then is hidden. A lookup given up on may finish in MetaRepository's shared fetch
 * and land in its cache, so the next search gets it.
 *
 * Spec 190: under a cap at or above [ContentRatingCap.MDBLIST_AGE_FLOOR], a looked-up series that its meta still leaves
 * unplaceable asks [mdbListAgeTier] next, within the same budget but after its lookup permit is released; a lookup that did not complete never asks (the
 * meta may hold a US code MDBList would contradict). Every other title the row cannot place (all of a non-search row,
 * D5) takes only MDBList's cached answer, never waiting: a miss stays hidden and is fetched in the background for the
 * next load.
 */
@Singleton
class CatalogRatingFilter @Inject constructor(
    private val metaRepository: MetaRepository,
    private val mdbListAgeTier: MdbListAgeTier
) {
    private val lookupPermits = Semaphore(LOOKUP_CONCURRENCY)

    /** [row] as profile [cap] may see it; null [cap] returns [row] unchanged. */
    suspend fun filter(row: CatalogRow, cap: ContentRatingCap?, lookUpUnratedSeries: Boolean): CatalogRow {
        if (cap == null) return row
        // Keyed by id and type: a TMDB-only film and show can share an id.
        val mdbListTiers = ConcurrentHashMap<Pair<String, String>, ContentRatingCap>()
        val items = if (lookUpUnratedSeries) withLookedUpRatings(row, cap, mdbListTiers) else row.items
        if (cap >= ContentRatingCap.MDBLIST_AGE_FLOOR) {
            val unplaced = items.filter { item ->
                !(lookUpUnratedSeries && item.needsLookup()) &&
                    ContentRatingCap.effectiveTierOf(item.ageRating, item.nonUsRatings) == null
            }
            if (unplaced.isNotEmpty()) mdbListTiers += mdbListAgeTier.known(unplaced.map { it.key() })
        }
        return row.copy(items = items.filter { isRatingAllowed(it.ageRating, cap, it.nonUsRatings, mdbListTiers[it.key()]) })
    }

    /** R8's lookups; Spec 190's MDBList tiers land in [mdbListTiers] by (id, apiType). */
    private suspend fun withLookedUpRatings(
        row: CatalogRow,
        cap: ContentRatingCap,
        mdbListTiers: MutableMap<Pair<String, String>, ContentRatingCap>
    ): List<MetaPreview> {
        val noUsRating = row.items.filter { it.needsLookup() }
        if (noUsRating.isEmpty()) return row.items
        val found = ConcurrentHashMap<String, Meta>()
        withTimeoutOrNull(LOOKUP_BUDGET_MS) {
            coroutineScope {
                noUsRating.forEach { item ->
                    launch {
                        // MDBList is asked after the permit is released: its calls go one at a time app-wide, so
                        // waiting on it inside a permit would starve other rows' meta lookups.
                        val meta = lookupPermits.withPermit { lookUpMeta(row.addonBaseUrl, item) } ?: return@launch
                        found[item.id] = meta
                        val merged = item.withLookedUp(meta)
                        if (cap >= ContentRatingCap.MDBLIST_AGE_FLOOR &&
                            ContentRatingCap.effectiveTierOf(merged.ageRating, merged.nonUsRatings) == null
                        ) {
                            mdbListAgeTier.of(item.id, item.apiType)?.let { mdbListTiers[item.key()] = it }
                        }
                    }
                }
            }
        }
        if (found.size < noUsRating.size) {
            Log.d(TAG, "Search rating lookup catalogId=${row.catalogId}: ${found.size}/${noUsRating.size} resolved")
        }
        val lookedUpIds = noUsRating.mapTo(HashSet()) { it.id }
        return row.items.map { item ->
            if (item.id !in lookedUpIds) item
            else found[item.id]?.let { meta -> item.withLookedUp(meta) } ?: item.copy(nonUsRatings = emptyMap())
        }
    }

    private fun MetaPreview.key(): Pair<String, String> = id to apiType

    /** R8: a search series with no US code is looked up (its own boards count only after that). */
    private fun MetaPreview.needsLookup(): Boolean =
        type == ContentType.SERIES && ContentRatingCap.usTierOf(ageRating, nonUsRatings) == null

    /** R8: [meta]'s rating fills this row's (which has no US code); both maps count together (Spec 167 A). */
    private fun MetaPreview.withLookedUp(meta: Meta): MetaPreview = copy(
        ageRating = meta.ageRating ?: ageRating,
        nonUsRatings = NonUsRatingBoards.union(nonUsRatings, meta.nonUsRatings)
    )

    /** The addon meta; null on a miss or any failure (the title then gets no non-US ratings: hidden). */
    private suspend fun lookUpMeta(addonBaseUrl: String, item: MetaPreview): Meta? = try {
        val result = metaRepository.getMeta(addonBaseUrl, item.apiType, item.id)
            .first { it !is NetworkResult.Loading }
        (result as? NetworkResult.Success)?.data
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Search rating lookup failed: ${e::class.simpleName}")
        null
    }

    private companion object {
        const val TAG = "CatalogRatingFilter"
        const val LOOKUP_CONCURRENCY = 6
        const val LOOKUP_BUDGET_MS = 6_000L
    }
}
