package com.nuvio.tv.data.repository

import com.nuvio.tv.data.mdblist.MdbListAgeTier
import com.nuvio.tv.domain.model.ContentRatingCap

/** Spec 190: the MDBList age fallback with no MDBList answer (tests that do not exercise it). */
internal val NO_MDBLIST_AGE = FakeMdbListAgeTier()

/** Spec 190: MDBList tiers by id; [asked] records [of] calls (waits), [known] the cache-only reads (D5). */
internal class FakeMdbListAgeTier(
    val tiers: MutableMap<String, ContentRatingCap> = mutableMapOf(),
    private val wait: suspend () -> Unit = {}
) : MdbListAgeTier {
    val asked = mutableListOf<String>()
    val known = mutableListOf<String>()
    /** How many times [known] was asked: once per row, whatever its size (Spec 217 X1-05). */
    var knownCalls = 0
        private set
    /** Ids whose answer is cached; [known] answers only these (a miss is null, as before the background fill). */
    val cached = mutableSetOf<String>()

    override suspend fun of(itemId: String, itemType: String): ContentRatingCap? {
        asked += itemId
        wait()
        return tiers[itemId]
    }

    override suspend fun known(titles: Collection<Pair<String, String>>): Map<Pair<String, String>, ContentRatingCap> {
        knownCalls++
        known += titles.map { it.first }
        return titles.filter { it.first in cached && it.first in tiers }.associateWith { tiers.getValue(it.first) }
    }
}
