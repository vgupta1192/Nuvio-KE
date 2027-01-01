package com.nuvio.tv.domain.model

import androidx.compose.runtime.Immutable

/**
 * Continue-watching display model shared by the home screens, the CW row/grid
 * components, navigation and the recommendations manager.
 *
 * G6 layering fix (2026-08-31): moved from ui/screens/home/HomeUiState.kt so
 * that ui/components and core/recommendations stop importing ui.screens (the
 * screens layer sits above components; core sits above both).
 */
@Immutable
sealed class ContinueWatchingItem {
    /**
     * Spec 122 V3: while previewing a profile's content filters, the packs that would hide this title
     * (pack order); written only by Home's Continue Watching filter gate (Spec 117 P7).
     */
    abstract val filterHits: List<String>

    @Immutable
    data class InProgress(
        val progress: WatchProgress,
        val episodeDescription: String? = null,
        val episodeThumbnail: String? = null,
        val episodeImdbRating: Float? = null,
        val genres: List<String> = emptyList(),
        val releaseInfo: String? = null,
        val contentLanguage: String? = null,
        override val filterHits: List<String> = emptyList()
    ) : ContinueWatchingItem()

    @Immutable
    data class NextUp(val info: NextUpInfo, override val filterHits: List<String> = emptyList()) : ContinueWatchingItem()
}

@Immutable
data class NextUpInfo(
    val contentId: String,
    val contentType: String,
    val name: String,
    val poster: String?,
    val backdrop: String?,
    val logo: String?,
    val videoId: String,
    val season: Int,
    val episode: Int,
    val episodeTitle: String?,
    val episodeDescription: String? = null,
    val thumbnail: String?,
    val released: String? = null,
    val hasAired: Boolean = true,
    val airDateLabel: String? = null,
    val lastWatched: Long,
    val imdbRating: Float? = null,
    val genres: List<String> = emptyList(),
    val releaseInfo: String? = null,
    val sortTimestamp: Long,
    val releaseTimestamp: Long? = null,
    val isReleaseAlert: Boolean = false,
    val isNewSeasonRelease: Boolean = false,
    val isPremiere: Boolean = false,
    val seedSeason: Int? = null,
    val seedEpisode: Int? = null,
    val contentLanguage: String? = null
)

/**
 * Whether this Next Up entry carries a playable stream target (not an unaired premiere and has a
 * non-blank addon [NextUpInfo.videoId]). Shared by Watch Next publishing, CW prefetch, and card
 * click routing so unplayable entries never reach Stream or Android TV Watch Next.
 */
fun NextUpInfo.hasPlayableStreamTarget(): Boolean = !isPremiere && videoId.isNotBlank()
