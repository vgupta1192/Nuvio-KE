package com.nuvio.tv.domain.model

import java.util.Locale

/**
 * A profile's maximum age rating (Spec 64 D4): the US-board ladder, lowest first, so a cap
 * allows its own tier and every tier below it. [storageKey] is the persisted form; never
 * rename one (a renamed key reads back as junk, which fails closed to [ALL_AGES]).
 */
enum class ContentRatingCap(val storageKey: String, val ratings: Set<String>) {
    ALL_AGES("all_ages", setOf("TV-Y", "TV-G", "G")),
    OLDER_KIDS("older_kids", setOf("TV-Y7", "TV-Y7-FV", "PG", "TV-PG")),
    TEENS("teens", setOf("PG-13", "TV-14")),
    MATURE("mature", setOf("R", "TV-MA")),
    ADULTS_ONLY("adults_only", setOf("NC-17"));

    companion object {
        /** The cap a read failure or an unknown stored value fails closed to (Spec 64 D1). */
        val STRICTEST: ContentRatingCap = ALL_AGES

        /**
         * The tier of a US-board [rating] (trimmed, case-insensitive), or null when it is
         * unknown: absent, `NR`/unrated, or any non-US code (Spec 64 D1, D4; non-US boards are
         * read only through [effectiveTierOf], Spec 102).
         */
        fun tierOf(rating: String?): ContentRatingCap? {
            val code = usRatingCode(rating) ?: return null
            return entries.first { code in it.ratings }
        }

        /** [rating] as its US-board code (trimmed, uppercased), or null when [tierOf] would not know it. */
        fun usRatingCode(rating: String?): String? {
            val code = rating?.trim()?.uppercase(Locale.ROOT) ?: return null
            return code.takeIf { entries.any { tier -> code in tier.ratings } }
        }

        /**
         * The tier [isRatingAllowed] decides on (Spec 102 R1 as amended by Spec 167 A): the US [rating],
         * else a known US code inside [nonUsRatings], unless the non-US boards' median
         * ([NonUsRatingBoards.medianTierOf]) sits [BOARD_OVERRULE_GAP]+ tiers above it, which then wins;
         * with no known US code, [NonUsRatingBoards.tierOf] the boards; null when none places it.
         */
        fun effectiveTierOf(rating: String?, nonUsRatings: Map<String, String>): ContentRatingCap? {
            val us = usTierOf(rating, nonUsRatings) ?: return NonUsRatingBoards.tierOf(nonUsRatings)
            return boardsOverrule(us, nonUsRatings) ?: us
        }

        /**
         * The boards' median tier when it overrules the known US tier [us] (Spec 167 A), else null. The
         * median, not the strictest board, so one harsh board cannot raise a title.
         */
        fun boardsOverrule(us: ContentRatingCap, nonUsRatings: Map<String, String>): ContentRatingCap? {
            if (!canBeOverruled(us) || nonUsRatings.isEmpty()) return null
            val median = NonUsRatingBoards.medianTierOf(nonUsRatings) ?: return null
            return median.takeIf { it.ordinal - us.ordinal >= BOARD_OVERRULE_GAP }
        }

        /** Whether any boards' median could overrule [us] ([BOARD_OVERRULE_GAP] tiers above it fit on the ladder). */
        fun canBeOverruled(us: ContentRatingCap): Boolean = us.ordinal + BOARD_OVERRULE_GAP <= entries.last().ordinal

        /**
         * Spec 167 A (Arshad Q1, 2026-11-30: "2 or more levels"): how many tiers above the US tier the
         * boards' median must sit to overrule it. The
         * catalog disk cache stores maps already dropped against this gap (`readCertifications`): lowering
         * it, or changing [NonUsRatingBoards]' tables, needs a `CatalogRepositoryImpl` disk cache format bump.
         */
        private const val BOARD_OVERRULE_GAP = 2

        /** R1 alone: the US [rating], else a known US code inside [nonUsRatings]; null when neither is known. */
        fun usTierOf(rating: String?, nonUsRatings: Map<String, String>): ContentRatingCap? =
            tierOf(rating) ?: NonUsRatingBoards.usTierOf(nonUsRatings)

        /**
         * Spec 190 D3: the lowest tier an MDBList `age_rating` places a title at. MDBList's young ages are not trusted
         * (it put a mafia documentary at age 3), so an MDBList-placed title never reaches Older kids or Little kids, and
         * a lower cap never needs to ask MDBList.
         */
        val MDBLIST_AGE_FLOOR: ContentRatingCap = TEENS

        /**
         * Spec 190 D3: MDBList's integer [age] as a tier: 1-14 [MDBLIST_AGE_FLOOR], 15-17 [MATURE], 18+ [ADULTS_ONLY];
         * null (unknown, hidden under a limit) for an absent age or 0 and below, which may only mean "not set".
         */
        fun ofMdbListAge(age: Int?): ContentRatingCap? = when {
            age == null || age <= 0 -> null
            age <= 14 -> MDBLIST_AGE_FLOOR
            age <= 17 -> MATURE
            else -> ADULTS_ONLY
        }

        /** The cap stored as [key]; null for an absent or unknown key (the store decides what junk means). */
        fun fromStorageKey(key: String?): ContentRatingCap? = entries.firstOrNull { it.storageKey == key }
    }
}

/**
 * Whether a title rated [rating] may be shown under [cap]. No cap allows everything; under a
 * cap an unplaceable rating is hidden (fail closed, Spec 64 D1). [rating] must be a US-board value
 * (the addon's `app_extras.certification`): a bare code cannot say which board issued it, and
 * several non-US boards reuse US spellings ("PG", "G"). Non-US codes arrive only keyed by country
 * in [nonUsRatings] (`app_extras.certifications`), read when [rating] is unknown (Spec 102) or to
 * cross-check a known one (Spec 167 A, [ContentRatingCap.effectiveTierOf]). [mdbListTier]
 * ([ContentRatingCap.ofMdbListAge]) places a title only when those place nothing (Spec 190).
 */
fun isRatingAllowed(
    rating: String?,
    cap: ContentRatingCap?,
    nonUsRatings: Map<String, String> = emptyMap(),
    mdbListTier: ContentRatingCap? = null
): Boolean {
    if (cap == null) return true
    val tier = ContentRatingCap.effectiveTierOf(rating, nonUsRatings) ?: mdbListTier ?: return false
    return tier <= cap
}
