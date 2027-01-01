package com.nuvio.tv.core.recommendations

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.util.Log
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import com.nuvio.tv.MainActivity
import com.nuvio.tv.core.util.appLanguageContext
import com.nuvio.tv.core.util.appLocale
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.ui.util.localizeEpisodeTitle
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ProgramBuilder @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val rowMemory by lazy { WatchNextRowMemory(context.filesDir) }

    /**
     * [pickedArt] is the picture the viewer picked (Spec 224), else the title's own is shown. It is no part of [progress]:
     * that also makes the tap's link, whose addresses end up in saved progress.
     */
    fun buildWatchNextProgram(
        progress: WatchProgress,
        watchNextType: Int = TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE,
        pickedArt: String? = null
    ): WatchNextProgram {
        val isMovie = progress.contentType == "movie"
        val programType = if (isMovie) {
            TvContractCompat.WatchNextPrograms.TYPE_MOVIE
        } else {
            TvContractCompat.WatchNextPrograms.TYPE_TV_EPISODE
        }

        val builder = WatchNextProgram.Builder()
            .setType(programType)
            .setWatchNextType(watchNextType)
            .setTitle(progress.name)
            .setLastEngagementTimeUtcMillis(progress.lastWatched)
            .setInternalProviderId(watchNextId(progress.contentId, progress.season, progress.episode))
            // Spec 160: the rebuild compares this to skip rows whose content has not changed.
            .setInternalProviderFlag1(watchNextFingerprint(progress, watchNextType, pickedArt))
            .setIntentUri(buildPlayUri(progress))

        builder.setPosterArtAspectRatio(TvContractCompat.PreviewPrograms.ASPECT_RATIO_16_9)

        val horizontalArt = pickedArt ?: progress.backdrop ?: progress.poster
        horizontalArt?.let {
            val uriWithCacheBuster = Uri.parse(it).buildUpon()
                .appendQueryParameter("v", "horizontal_fix")
                .build()
            builder.setPosterArtUri(uriWithCacheBuster)
        }

        if (progress.duration > 0) {
            val positionMs = if (progress.position > 0) {
                progress.position.toInt()
            } else {
                (progress.progressPercent?.let { it / 100f * progress.duration }?.toLong() ?: 0L).toInt()
            }
            builder.setLastPlaybackPositionMillis(positionMs)
            builder.setDurationMillis(progress.duration.toInt())
        } else if (progress.progressPercent != null && progress.progressPercent > 0f) {
            val syntheticDuration = 100_000
            val syntheticPosition = (progress.progressPercent / 100f * syntheticDuration).toInt()
            builder.setDurationMillis(syntheticDuration)
            builder.setLastPlaybackPositionMillis(syntheticPosition)
        }

        if (!isMovie) {
            progress.season?.let { builder.setSeasonNumber(it) }
            progress.episode?.let { builder.setEpisodeNumber(it) }
            // Stored untitled episodes are English "Episode N" data; the launcher shows them in the app language
            // (Spec 192 D9). The fingerprint carries the language, so a switch rewrites the row.
            progress.episodeTitle?.let { builder.setEpisodeTitle(it.localizeEpisodeTitle(context.appLanguageContext())) }
        }

        return builder.build()
    }

    /**
     * Writes the row of [internalId]. One the user removed from the launcher stays hidden through an
     * update (`browsable` is read-only to apps); [restoreRemoved] replaces it, for a title played again.
     */
    fun upsertWatchNextProgram(program: WatchNextProgram, internalId: String, restoreRemoved: Boolean) {
        try {
            val existing = findWatchNextByInternalId(internalId)
            val existingUri = existing?.let { TvContractCompat.buildWatchNextProgramUri(it.id) }
            if (existingUri != null && (existing.browsable || !restoreRemoved)) {
                context.contentResolver.update(existingUri, program.toContentValues(), null, null)
            } else {
                // Not remembered until it is written: a row that fails here is not one the user removed.
                rowMemory.update { it - internalId }
                existingUri?.let { context.contentResolver.delete(it, null, null) }
                context.contentResolver.insert(
                    TvContractCompat.WatchNextPrograms.CONTENT_URI,
                    program.toContentValues()
                )?.let { rowMemory.inserted(internalId, ContentUris.parseId(it)) }
            }
        } catch (e: Exception) {
            Log.w(TvRecommendationManager.TAG, "upsertWatchNextProgram failed", e)
        }
    }

    /** Deletes every Watch Next row whose internal provider id satisfies [matches]. */
    fun removeWatchNextRows(matches: (String) -> Boolean) {
        rowMemory.update { it.filterNotTo(HashSet(), matches) }
        try {
            val cursor = context.contentResolver.query(
                TvContractCompat.WatchNextPrograms.CONTENT_URI,
                arrayOf(
                    TvContractCompat.WatchNextPrograms._ID,
                    TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID
                ),
                null, null, null
            )
            cursor?.use {
                while (it.moveToNext()) {
                    val idIdx = it.getColumnIndex(
                        TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID
                    )
                    if (idIdx >= 0) {
                        val providerId = it.getString(idIdx)
                        if (providerId != null && matches(providerId)) {
                            val pkIdx = it.getColumnIndex(TvContractCompat.WatchNextPrograms._ID)
                            if (pkIdx >= 0) {
                                val uri = TvContractCompat.buildWatchNextProgramUri(it.getLong(pkIdx))
                                context.contentResolver.delete(uri, null, null)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TvRecommendationManager.TAG, "removeWatchNextRows failed", e)
        }
    }

    /**
     * This app's Watch Next rows by internal provider id, with those the launcher deleted for the user as not
     * browsable. Null when the provider cannot be read, so a rebuild deletes nothing.
     */
    fun readWatchNextRows(): Map<String, WatchNextRowState>? {
        return try {
            val rows = HashMap<String, WatchNextRowState>()
            var highestRow = 0L
            val cursor = context.contentResolver.query(
                TvContractCompat.WatchNextPrograms.CONTENT_URI,
                arrayOf(
                    TvContractCompat.WatchNextPrograms._ID,
                    TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID,
                    TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_FLAG1,
                    TvContractCompat.WatchNextPrograms.COLUMN_BROWSABLE
                ),
                null, null, null
            ) ?: return null
            cursor.use {
                val rowIdx = it.getColumnIndex(TvContractCompat.WatchNextPrograms._ID)
                val idIdx = it.getColumnIndex(TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID)
                val flagIdx = it.getColumnIndex(TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_FLAG1)
                if (idIdx < 0) return null
                while (it.moveToNext()) {
                    val providerId = it.getString(idIdx) ?: continue
                    if (rowIdx >= 0) highestRow = maxOf(highestRow, it.getLong(rowIdx))
                    rows[providerId] = WatchNextRowState(
                        fingerprint = if (flagIdx >= 0 && !it.isNull(flagIdx)) it.getLong(flagIdx) else null,
                        browsable = it.isBrowsable()
                    )
                }
            }
            val removed = rowMemory.read() - rows.keys
            rowMemory.found(rows.keys, highestRow)
            rows + removed.associateWith { WatchNextRowState(fingerprint = null, browsable = false) }
        } catch (e: Exception) {
            Log.w(TvRecommendationManager.TAG, "readWatchNextRows failed", e)
            null
        }
    }

    private class FoundRow(val id: Long, val browsable: Boolean)

    private fun findWatchNextByInternalId(internalId: String): FoundRow? {
        return try {
            val cursor = context.contentResolver.query(
                TvContractCompat.WatchNextPrograms.CONTENT_URI,
                arrayOf(
                    TvContractCompat.WatchNextPrograms._ID,
                    TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID,
                    TvContractCompat.WatchNextPrograms.COLUMN_BROWSABLE
                ),
                null,
                null,
                null
            )
            var found: FoundRow? = null
            cursor?.use {
                while (it.moveToNext()) {
                    val providerIdIdx = it.getColumnIndex(
                        TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID
                    )
                    if (providerIdIdx >= 0) {
                        val currentProviderId = it.getString(providerIdIdx)
                        if (currentProviderId == internalId) {
                            val idIdx = it.getColumnIndex(TvContractCompat.WatchNextPrograms._ID)
                            if (idIdx >= 0) {
                                found = FoundRow(it.getLong(idIdx), it.isBrowsable())
                                break
                            }
                        }
                    }
                }
            }
            found
        } catch (e: Exception) {
            Log.w(TvRecommendationManager.TAG, "findWatchNextByInternalId failed", e)
            null
        }
    }

    /** False only for a row the user removed from the launcher. */
    private fun Cursor.isBrowsable(): Boolean {
        val index = getColumnIndex(TvContractCompat.WatchNextPrograms.COLUMN_BROWSABLE)
        return index < 0 || isNull(index) || getInt(index) != 0
    }

    private fun buildPlayUri(progress: WatchProgress): Uri =
        Uri.parse(
            Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra("contentId", progress.contentId)
                putExtra("contentType", progress.contentType)
                putExtra("videoId", progress.videoId)
                putExtra("name", progress.name)
                putExtra("poster", progress.poster)
                putExtra("backdrop", progress.backdrop)
                putExtra("logo", progress.logo)
                progress.season?.let { putExtra("season", it) }
                progress.episode?.let { putExtra("episode", it) }
                progress.episodeTitle?.let { putExtra("episodeTitle", it) }
                putExtra("launchMode", "stream")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }.toUri(Intent.URI_INTENT_SCHEME)
        )
}

/** Launcher row id: one row per episode (`wn_<id>_s<S>e<E>`), or `wn_<id>` for a movie. */
internal fun watchNextId(contentId: String, season: Int?, episode: Int?): String =
    if (season != null && episode != null) "wn_${contentId}_s${season}e$episode" else "wn_$contentId"

/**
 * What a Watch Next row shows, hashed: equal fingerprints mean the row needs no rewrite. Position
 * counts in 2 s buckets (floor; the per-play skip in [TvRecommendationManager] uses a 2 s distance).
 * `List.hashCode` is specified by the JDK, so the value is stable across process restarts. The app language is
 * part of it: an untitled episode's title is shown in that language.
 */
internal fun watchNextFingerprint(
    progress: WatchProgress,
    watchNextType: Int = TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE,
    pickedArt: String? = null
): Long = listOf(
    watchNextType,
    progress.name,
    progress.contentType,
    progress.videoId,
    progress.poster,
    progress.backdrop,
    progress.logo,
    progress.season,
    progress.episode,
    progress.episodeTitle,
    progress.duration,
    progress.position / 2_000L,
    progress.progressPercent,
    progress.lastWatched,
    appLocale().toLanguageTag(),
    pickedArt
).hashCode().toLong()

/**
 * One provider row as a rebuild sees it. [fingerprint] is null for a row written before
 * fingerprints; [browsable] false = the user removed it from the launcher row.
 */
data class WatchNextRowState(val fingerprint: Long?, val browsable: Boolean = true)

/**
 * Rows a removal must drop: with [season] and [episode], only that episode's row plus the
 * title's bare row (other episodes keep theirs); otherwise every row of [contentId].
 */
internal fun watchNextIdMatchesRemoval(
    providerId: String,
    contentId: String,
    season: Int?,
    episode: Int?
): Boolean =
    if (season != null && episode != null) {
        providerId == watchNextId(contentId, season, episode) ||
            providerId == watchNextId(contentId, null, null)
    } else {
        watchNextIdMatchesContentId(providerId, contentId)
    }

internal fun watchNextIdMatchesContentId(providerId: String?, contentId: String): Boolean {
    val baseId = "wn_$contentId"
    if (providerId == baseId) return true
    if (providerId?.startsWith("${baseId}_s") != true) return false

    val episodeSeparator = providerId.indexOf('e', startIndex = baseId.length + 2)
    return episodeSeparator > baseId.length + 2 &&
        episodeSeparator < providerId.lastIndex &&
        (baseId.length + 2 until episodeSeparator).all { providerId[it].isDigit() } &&
        (episodeSeparator + 1..providerId.lastIndex).all { providerId[it].isDigit() }
}
