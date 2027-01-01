package com.nuvio.tv.ui.screens.detail

import com.nuvio.tv.core.profile.ActiveRatingLimit
import com.nuvio.tv.domain.model.ContentRatingCap
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.NonUsRatingBoards
import com.nuvio.tv.domain.model.isRatingAllowed

/**
 * Spec 64 D13: a title Detail does not open under [limit]. [rating] is the addon's US rating, or null
 * when it has none (absent, `NR`, or a TMDB fallback meta); a title blocked on its non-US ratings
 * alone also shows null, the unrated copy (Spec 102 D4). [abroadAge] is set when the other countries'
 * boards overrule [rating] (Spec 167 A, M1 stage a-block): the youngest age their tier covers, 10, 15 or 18.
 */
data class DetailRatingBlock(
    val title: String,
    val rating: String?,
    val limit: ActiveRatingLimit,
    val abroadAge: Int? = null
)

/**
 * The block for [meta] under [limit], or null when Detail may open it (always with no limit).
 * Decided on the addon's own ratings, [Meta.ageRating] and [Meta.nonUsRatings] before TMDB facts
 * are merged in (D13). A [fromTmdbFallback] meta's rating is TMDB's any-country pick, not a
 * US-board value, so it counts as unrated (fail closed, D1). [mdbListTier] places a title its own ratings
 * do not (Spec 190; asked only when [asksMdbListAge]); a title still blocked shows the unrated copy as before.
 */
internal fun detailRatingBlock(
    meta: Meta,
    limit: ActiveRatingLimit?,
    fromTmdbFallback: Boolean,
    mdbListTier: ContentRatingCap? = null
): DetailRatingBlock? {
    if (limit == null) return null
    val rating = meta.ageRating.takeUnless { fromTmdbFallback }
    val nonUsRatings = if (fromTmdbFallback) emptyMap() else meta.nonUsRatings
    if (isRatingAllowed(rating, limit.cap, nonUsRatings, mdbListTier.takeIf { asksMdbListAge(meta, limit, fromTmdbFallback) })) {
        return null
    }
    val usRating = ContentRatingCap.usRatingCode(rating) ?: NonUsRatingBoards.usCodeOf(nonUsRatings)
    val overruled = ContentRatingCap.tierOf(usRating)?.let { ContentRatingCap.boardsOverrule(it, nonUsRatings) }
    return DetailRatingBlock(title = meta.name, rating = usRating, limit = limit, abroadAge = overruled?.let(::minimumAge))
}

/**
 * Spec 190: whether [meta]'s MDBList age could open it under [limit]: its addon ratings place nothing and the cap is at
 * or above [ContentRatingCap.MDBLIST_AGE_FLOOR]. Never for a [fromTmdbFallback] meta: the addon's own ratings are not
 * known to be absent there, and a US code MDBList would contradict may exist (fail closed).
 */
internal fun asksMdbListAge(meta: Meta, limit: ActiveRatingLimit?, fromTmdbFallback: Boolean): Boolean =
    limit != null && !fromTmdbFallback && limit.cap >= ContentRatingCap.MDBLIST_AGE_FLOOR &&
        ContentRatingCap.effectiveTierOf(meta.ageRating, meta.nonUsRatings) == null

/**
 * The youngest age [tier] covers by Spec 102 R2's age rule (10-14 TEENS, 15-17 MATURE, 18+ ADULTS_ONLY);
 * null below TEENS, which an overrule (gap 2, never lowering) cannot reach.
 */
private fun minimumAge(tier: ContentRatingCap): Int? = when (tier) {
    ContentRatingCap.ADULTS_ONLY -> 18
    ContentRatingCap.MATURE -> 15
    ContentRatingCap.TEENS -> 10
    ContentRatingCap.OLDER_KIDS, ContentRatingCap.ALL_AGES -> null
}
