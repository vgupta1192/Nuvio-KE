package com.nuvio.tv.ui.screens.detail.artwork

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.artwork.ArtworkAnswer
import com.nuvio.tv.core.artwork.ArtworkFilters
import com.nuvio.tv.core.artwork.ArtworkImage
import com.nuvio.tv.core.artwork.ArtworkPickFailureMemory
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.artwork.ArtworkRequest
import com.nuvio.tv.core.artwork.ArtworkShelf
import com.nuvio.tv.core.artwork.ArtworkSources
import com.nuvio.tv.core.artwork.artworkPickFailures
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.ArtworkPickStore
import com.nuvio.tv.data.local.ArtworkSaveResult
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkSource
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadeArtwork
import com.nuvio.tv.domain.artwork.artworkTitleKeys
import com.nuvio.tv.domain.artwork.metaHubKind
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** The title a panel is opened for: its ids as the route and Details know them, and what the sources are asked. */
class ArtworkPanelTitle(
    val type: String,
    val ownId: String,
    val imdbId: String?,
    val tmdbId: Int?,
    val request: ArtworkRequest
) {
    val keys: Set<String> = artworkTitleKeys(type, ownId, imdbId, tmdbId)
}

/** What the last OK did, shown until the focus moves. */
enum class ArtworkNotice { SAVED, FULL, FAILED }

/** One tile of a tab: the poster the viewer made ([isYours], Spec 212), else [image], null = Automatic. */
@Immutable
data class ArtworkTile(val type: ArtworkType, val image: ArtworkImage?, val isYours: Boolean = false) {
    val address: String? get() = image?.address(type, ArtworkSize.PREVIEW)
    val key: String get() = if (isYours) YOURS else image?.pick?.imageKey ?: AUTOMATIC

    companion object {
        const val AUTOMATIC = "automatic"
        const val YOURS = "yours"
    }
}

/** The [ArtworkTile.key] of what the title's [type] cards draw now: the made poster, the pick, or Automatic; null = not read yet. */
internal fun ArtworkPicks.currentTileKey(keys: Set<String>, type: ArtworkType): String? = when {
    !isRead -> null
    madeFor(keys, type) != null -> ArtworkTile.YOURS
    else -> pickFor(keys, type)?.imageKey ?: ArtworkTile.AUTOMATIC
}

/** Where the focus goes when the poster maker closes (Spec 212 C16). */
enum class ArtworkReturn { YOURS, CURRENT, MAKER_BUTTON }

@Immutable
data class ArtworkPanelState(
    val shelves: Map<ArtworkType, ArtworkShelf>,
    val profileId: Int,
    /** The title's, its TMDB number among them once that is found. */
    val keys: Set<String>,
    val type: ArtworkType = ArtworkType.BACKDROP,
    /** Null until it is known which sources can answer for this title. */
    val sources: List<ArtworkSource>? = null,
    val needsTmdbKey: Boolean = false,
    /** Asked and not back yet. */
    val pending: Set<ArtworkSource> = emptySet(),
    /** By source, the kinds of picture it did not answer for. */
    val unanswered: Map<ArtworkSource, Set<ArtworkType>> = emptyMap(),
    /** Asked again from the Source list, where they keep their row even when they have nothing. */
    val retried: Set<ArtworkSource> = emptySet(),
    val notice: ArtworkNotice? = null,
    /** The tile in focus; null while the focus is on a tab or a filter. */
    val focused: ArtworkTile? = null,
    /**
     * The open tab's tiles whose picture does not load, by [ArtworkTile.key] (another tab can have the same key). The
     * made poster is in it by its address, which each save changes, so it is tried again then ([withMade]).
     */
    val broken: Set<String> = emptySet(),
    /** Grows with each second try of a picture, so its tile loads again. */
    val tries: Map<String, Int> = emptyMap(),
    /** The poster maker was open until now: where the focus goes, in place of where the panel opens on its own. */
    val returnTo: ArtworkReturn? = null
) {
    val shelf: ArtworkShelf get() = shelves.getValue(type)

    /** The sources that have pictures of this kind at all. */
    val asked: List<ArtworkSource> get() = sources.orEmpty().filter { it != ArtworkSource.METAHUB || metaHubKind(type) != null }
    val loading: Boolean get() = sources == null || asked.any { it in pending }

    /** The sources without an answer for the open tab, those being asked again left out. */
    val failed: List<ArtworkSource> get() = asked.filter { it !in pending && type in unanswered[it].orEmpty() }
    val hasImages: Boolean get() = shelf.sourceOptions.isNotEmpty()

    /** With [ArtworkTile.YOURS] broken too, when the [made] poster has no [address] here or did not load from it. */
    internal fun withMade(made: MadeArtwork?, address: String?): ArtworkPanelState =
        if (made != null && (address == null || address in broken)) copy(broken = broken + ArtworkTile.YOURS) else this

    /** With the pictures of the open tab whose large copy, the one the page draws, is known not to load (P4). */
    internal fun withFailedLargeOnes(failures: ArtworkPickFailureMemory): ArtworkPanelState {
        val failed = shelf.tiles.filter { image -> image.address(type, ArtworkSize.PREVIEW)?.let { it in failures } == true }
        return if (failed.isEmpty()) this else copy(broken = broken + failed.map { it.pick.imageKey })
    }
}

/**
 * The artwork panel on Details (Spec 211 P7, P8). [state] null = closed. The sources' answers live as long as this
 * ViewModel, so opening again asks only those that did not answer. Which picture is picked is not held here: the
 * screen reads that from `LocalArtworkPicks`.
 */
@HiltViewModel
class ArtworkPanelViewModel @Inject constructor(
    private val sources: ArtworkSources,
    private val store: ArtworkPickStore,
    private val tmdbService: TmdbService,
    profileManager: ProfileManager
) : ViewModel() {

    /** Whose picks these are, for "saved for ...". */
    val profileName: StateFlow<String> = combine(profileManager.profiles, profileManager.activeProfileId) { profiles, id ->
        profiles.find { it.id == id }?.name.orEmpty()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), "")

    private val _state = MutableStateFlow<ArtworkPanelState?>(null)
    val state: StateFlow<ArtworkPanelState?> = _state.asStateFlow()

    /** What the page tries out; null = what is saved. */
    private val _preview = MutableStateFlow<ArtworkTile?>(null)
    val preview: StateFlow<ArtworkTile?> = _preview.asStateFlow()

    private var title: ArtworkPanelTitle? = null
    private val answers = LinkedHashMap<ArtworkSource, ArtworkAnswer>()
    private val asking = HashMap<ArtworkSource, Job>()
    private var openJob: Job? = null
    private var previewJob: Job? = null
    /** The picture asked for again: the page shows it once it loads. */
    private var retriedImage: String? = null
    /** The TMDB number looked up for a title known by its IMDb id only, so a pick is found from both. */
    private var foundTmdbId: Int? = null
    private fun ArtworkPanelTitle.allKeys() = keys + artworkTitleKeys(type, ownId, imdbId, tmdbId ?: foundTmdbId)

    fun open(title: ArtworkPanelTitle, picks: ArtworkPicks) {
        val profileId = picks.profileId ?: return
        if (!picks.allowed || title.keys.isEmpty()) return
        if (this.title?.request?.sameAs(title.request) != true) forgetAnswers()
        this.title = title
        val keys = title.allKeys()
        val shelves = ArtworkType.entries.associateWith { type ->
            answers.entries.fold(
                ArtworkShelf(type, title.request.appLanguage, picks.pickFor(keys, type), title.request.own[type])
            ) { shelf, (source, answer) -> shelf.withAnswer(source, answer) }
        }
        _state.value = ArtworkPanelState(shelves, profileId, keys, unanswered = answers.mapValues { it.value.unanswered })
        openJob?.cancel()
        openJob = viewModelScope.launch {
            val list = sources.sourcesFor(title.request)
            _state.update { it?.copy(sources = list.sources, needsTmdbKey = list.needsTmdbKey, pending = asking.keys.toSet()) }
            list.sources.filter { answers[it]?.unanswered?.isEmpty() != true }.forEach(::ask)
        }
        if (foundTmdbId == null && title.tmdbId == null) {
            viewModelScope.launch {
                val found = tmdbService.ensureTmdbId(title.imdbId ?: return@launch, title.type)?.toIntOrNull()
                if (this@ArtworkPanelViewModel.title !== title) return@launch
                foundTmdbId = found
                _state.update { it?.copy(keys = title.allKeys()) }
            }
        }
    }

    fun close() {
        openJob?.cancel()
        clearPreview()
        _state.value = null
    }

    fun showType(type: ArtworkType) {
        if (_state.value?.type == type) return
        onTilesLeft()
        _state.update { it?.copy(type = type, broken = emptySet()) }
    }

    fun setFilters(filters: ArtworkFilters) = _state.update { state ->
        state?.copy(shelves = state.shelves + (state.type to state.shelf.withFilters(filters)))
    }

    /** Asks every source without an answer for the open tab again; [source] only that one, from the Source list. */
    fun retry(source: ArtworkSource? = null) {
        val state = _state.value ?: return
        val again = state.failed.filter { source == null || it == source }
        if (source != null) _state.update { it?.copy(retried = it.retried + again) }
        again.forEach(::ask)
    }

    /** [image] null = the Automatic tile, or the viewer's own poster. The page follows once the focus has rested on it. */
    fun onTileFocused(image: ArtworkImage?, isYours: Boolean = false) {
        val state = _state.value ?: return
        val next = ArtworkTile(state.type, image, isYours)
        if (next == state.focused) return
        _state.update { it?.copy(focused = next, notice = null) }
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            delay(PREVIEW_DELAY_MS)
            _preview.value = next
        }
    }

    /** The focus left the pictures: the page shows what is saved. */
    fun onTilesLeft() {
        clearPreview()
        _state.update { it?.copy(notice = null) }
    }

    /** OK on a tile; [image] null = Automatic, which takes the pick away. */
    fun save(image: ArtworkImage?) = save(image, isYours = false) { profileId, keys, type ->
        store.set(profileId, keys, type, image?.pick)
    }

    /** OK on the tile Yours: its cards draw it again, and ask for it again if it did not load. */
    fun useMade() = save(image = null, isYours = true, store::useMade)

    private fun save(
        image: ArtworkImage?,
        isYours: Boolean,
        write: suspend (profileId: Int, keys: Set<String>, type: ArtworkType) -> ArtworkSaveResult
    ) {
        val state = _state.value ?: return
        val tile = ArtworkTile(state.type, image, isYours)
        previewJob?.cancel()
        _preview.value = tile
        // Starts at once and is not cut short: Back right after OK leaves the page.
        viewModelScope.launch {
            val result = withContext(NonCancellable) { write(state.profileId, state.keys, tile.type) }
            // Said only while that tile still has the focus.
            _state.update { now ->
                if (now == null || now.focused?.type != tile.type || now.focused.key != tile.key) now
                else now.copy(
                    notice = when (result) {
                        ArtworkSaveResult.SAVED -> if (tile.key == ArtworkTile.AUTOMATIC) null else ArtworkNotice.SAVED
                        ArtworkSaveResult.FULL -> ArtworkNotice.FULL
                        ArtworkSaveResult.FAILED -> ArtworkNotice.FAILED
                    }
                )
            }
        }
    }

    /** OK on "Make your own" with every place taken: the maker does not open, so no work is lost (Spec 211 D18). */
    fun sayFull() = _state.update { it?.copy(notice = ArtworkNotice.FULL) }

    fun returnFromMaker(to: ArtworkReturn) = _state.update { it?.copy(returnTo = to) }

    /** The focus is back; only now is the notice said, as every move of the focus takes it away. */
    fun onReturned() = _state.update {
        it?.copy(returnTo = null, notice = if (it.returnTo == ArtworkReturn.YOURS) ArtworkNotice.SAVED else it.notice)
    }

    /** The focus left the "Make your own" button. */
    fun dropFull() = _state.update { if (it?.notice == ArtworkNotice.FULL) it.copy(notice = null) else it }

    /** [key] is the picture's [ArtworkTile.key], or the made poster's address ([ArtworkPanelState.withMade]). */
    fun onTileBroken(key: String) = _state.update { it?.copy(broken = it.broken + key) }

    fun onTileLoaded(key: String) {
        _state.update { if (it != null && key in it.broken) it.copy(broken = it.broken - key) else it }
        if (retriedImage != key) return
        retriedImage = null
        // Only now is it worth asking for the large one.
        _state.value?.focused?.takeIf { it.image?.pick?.imageKey == key }?.let { _preview.value = it }
    }

    /** OK on a picture that does not load tries it again and saves nothing. */
    fun tryAgain(image: ArtworkImage) {
        val key = image.pick.imageKey
        val type = _state.value?.type ?: return
        retriedImage = key
        image.address(type, ArtworkSize.PREVIEW)?.let(artworkPickFailures::forget)
        previewJob?.cancel()
        _preview.value = ArtworkTile(type, null)
        _state.update { it?.copy(broken = it.broken - key, tries = it.tries + (key to (it.tries[key] ?: 0) + 1)) }
    }

    private fun clearPreview() {
        previewJob?.cancel()
        retriedImage = null
        _preview.value = null
        _state.update { it?.copy(focused = null) }
    }

    private fun forgetAnswers() {
        asking.values.forEach { it.cancel() }
        asking.clear()
        answers.clear()
        foundTmdbId = null
    }

    private fun ask(source: ArtworkSource) {
        val request = title?.request ?: return
        if (source in asking) return
        _state.update { it?.copy(pending = it.pending + source) }
        // Listed before it starts: an answer that needs no wait would else be back before its job is stored.
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val answer = sources.ask(source, request).keeping(answers[source])
            asking.remove(source)
            answers[source] = answer
            _state.update { state ->
                state?.copy(
                    shelves = state.shelves.mapValues { it.value.withAnswer(source, answer) },
                    pending = state.pending - source,
                    unanswered = state.unanswered + (source to answer.unanswered)
                )
            }
        }
        asking[source] = job
        job.start()
    }

    private companion object {
        const val PREVIEW_DELAY_MS = 250L
    }
}

/** This answer with [earlier]'s pictures for the kinds only that one answered. */
internal fun ArtworkAnswer.keeping(earlier: ArtworkAnswer?): ArtworkAnswer {
    if (earlier == null || unanswered.isEmpty()) return this
    val kept = unanswered - earlier.unanswered
    return ArtworkAnswer(images + earlier.images.filterKeys { it in kept }, unanswered - kept)
}

internal fun ArtworkRequest.sameAs(other: ArtworkRequest): Boolean =
    kind == other.kind && imdbId == other.imdbId && tmdbId == other.tmdbId && automatic == other.automatic &&
        own == other.own && appLanguage == other.appLanguage
