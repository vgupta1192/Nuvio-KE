package com.nuvio.tv.core.artwork

import androidx.compose.runtime.Immutable
import com.nuvio.tv.core.posters.READ_RETRY_MS
import com.nuvio.tv.data.local.ArtworkPickStore
import com.nuvio.tv.data.local.MyPhotosStore
import com.nuvio.tv.data.local.ProfileRatingCapStore
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadeArtwork
import com.nuvio.tv.domain.artwork.PickedTitle
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.madeInUse
import com.nuvio.tv.domain.artwork.madeToKeep
import com.nuvio.tv.domain.artwork.photoIds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import javax.inject.Inject
import javax.inject.Singleton

sealed interface ArtworkPickState {
    /** The picks are not read, or cannot be. */
    data object NotRead : ArtworkPickState

    /** There are picks; whether this profile may see them, or whether a poster's photo is there, is not known yet. */
    data object Waiting : ArtworkPickState

    /** The profile has a rating limit, or one that cannot be read (D3). Content filters do not count: they hide titles, not pictures. */
    data object Off : ArtworkPickState
    data object NoPicks : ArtworkPickState
    data class On(val index: ArtworkPickIndex) : ArtworkPickState
}

/**
 * One profile's picks at one moment (Spec 211 P2). [profileId] null = no profile is certain, so nothing is shown or
 * saved. [allowed]: the rating limit is read and there is none, so the picker may be offered.
 */
@Immutable
data class ArtworkPicks(val profileId: Int?, val state: ArtworkPickState, val allowed: Boolean) {
    /** The pick to draw for the title known by [keys] (`artworkTitleKeys`); null = Automatic. */
    fun pickFor(keys: Set<String>, type: ArtworkType): ArtworkPick? = (state as? ArtworkPickState.On)?.index?.find(keys, type)

    /** The made poster to draw before [pickFor]'s (Spec 212 T2); null = the pick or Automatic. */
    fun madeFor(keys: Set<String>, type: ArtworkType): MadeArtwork? = (state as? ArtworkPickState.On)?.index?.made(keys, type)

    /** The made poster "Yours" stands for, drawn now or not; null = none was made. */
    fun madeToEdit(keys: Set<String>, type: ArtworkType): MadeArtwork? = (state as? ArtworkPickState.On)?.index?.madeToEdit(keys, type)

    /** Whether a save for the title known by [keys] would be refused: the store is full and has no entry for it (Spec 211 D18). */
    fun isFullFor(keys: Set<String>): Boolean = (state as? ArtworkPickState.On)?.index?.isFullFor(keys) == true

    /** Whether the picks are read, so that "no pick" and "no made poster" are certain. */
    val isRead: Boolean get() = state is ArtworkPickState.On || state == ArtworkPickState.NoPicks

    /** All that drawing depends on: a key that stays the same while only unread turns into none, or [allowed] changes. */
    val drawn: ArtworkPickState
        get() = if (state is ArtworkPickState.On || state == ArtworkPickState.Waiting) state else ArtworkPickState.NoPicks

    companion object {
        val NotRead = ArtworkPicks(profileId = null, state = ArtworkPickState.NotRead, allowed = false)
    }
}

/** [missingPhotos]: photos of made posters that are not on this TV (removed, or left out of a backup). */
class ArtworkPickIndex(private val titles: List<PickedTitle>, private val missingPhotos: Set<String> = emptySet()) {
    private val byKey: Map<String, List<PickedTitle>> =
        titles.flatMap { title -> title.keys.map { it to title } }.groupBy({ it.first }, { it.second })

    /** The newest [type] pick of the entries sharing a key: two can match before a save joins them. */
    fun find(keys: Set<String>, type: ArtworkType): ArtworkPick? =
        entries(keys).mapNotNull { it.picks[type] }.maxByOrNull { it.savedOrder }?.pick

    /** Null also when its photo is missing: the pick under it shows (Spec 212 T2). */
    fun made(keys: Set<String>, type: ArtworkType): MadeArtwork? =
        entries(keys).madeInUse(type)?.takeUnless { (it.poster.image as? PosterImage.Photo)?.id in missingPhotos }

    fun madeToEdit(keys: Set<String>, type: ArtworkType): MadeArtwork? = entries(keys).madeToKeep(type)

    fun isFullFor(keys: Set<String>): Boolean = titles.size >= ArtworkPickStore.MAX_TITLES && entries(keys).isEmpty()

    private fun entries(keys: Set<String>): List<PickedTitle> = keys.flatMap { byKey[it].orEmpty() }

    override fun equals(other: Any?): Boolean = other is ArtworkPickIndex && other.titles == titles && other.missingPhotos == missingPhotos
    override fun hashCode(): Int = titles.hashCode()
}

/** Who sees which picks (Spec 211 P2, D3, D16): one flow per profile and no app-wide current value. */
@Singleton
class ArtworkPickRepository internal constructor(
    private val picks: ArtworkPickStore,
    private val ratingCaps: ProfileRatingCapStore,
    /** The ids of the poster photos on this TV; null until they are read. */
    private val photoIds: Flow<Set<String>?>,
    private val dispatcher: CoroutineDispatcher,
    private val retryMs: Long
) {
    @Inject
    constructor(
        picks: ArtworkPickStore,
        ratingCaps: ProfileRatingCapStore,
        photos: MyPhotosStore
    ) : this(
        picks, ratingCaps,
        photos.posterPhotos.map { all -> all?.mapTo(HashSet()) { it.id } },
        Dispatchers.Default, READ_RETRY_MS
    )

    fun picksFor(profileId: Int): Flow<ArtworkPicks> {
        // Null = not read yet, or not readable now.
        val titles = lasting<List<PickedTitle>?>(failed = null) { picks.titlesFor(profileId) }
        val limited = lasting<Boolean?>(failed = true) { ratingCaps.capFor(profileId).map { it != null } }
        return combine(titles.onStart { emit(null) }, limited.onStart { emit(null) }, photoIds) { read, limit, photos ->
            val used = read.orEmpty().photoIds()
            val state = when {
                read == null -> ArtworkPickState.NotRead
                read.isEmpty() -> ArtworkPickState.NoPicks
                limit == null -> ArtworkPickState.Waiting
                limit -> ArtworkPickState.Off
                used.isNotEmpty() && photos == null -> ArtworkPickState.Waiting
                else -> ArtworkPickState.On(ArtworkPickIndex(read, missingPhotos = used - photos.orEmpty()))
            }
            ArtworkPicks(profileId, state, allowed = limit == false)
        }.distinctUntilChanged().flowOn(dispatcher)
    }

    /**
     * [source] for as long as it is collected. When it fails or ends (its store was closed by a profile deletion, which
     * reads as a cancellation), [failed] stands in and [source] is asked again after [retryMs]: the old flow stays on
     * the closed store. Our own cancellation passes through `catch`.
     */
    private fun <T> lasting(failed: T, source: () -> Flow<T>): Flow<T> = flow {
        while (true) {
            emitAll(flow { emitAll(source()) }.catch { if (it !is Exception) throw it })
            emit(failed)
            delay(retryMs)
        }
    }
}
