package com.nuvio.tv.ui.screens.detail.artwork

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.artwork.ArtworkAnswer
import com.nuvio.tv.core.artwork.ArtworkFilters
import com.nuvio.tv.core.artwork.ArtworkImage
import com.nuvio.tv.core.artwork.ArtworkOption
import com.nuvio.tv.core.artwork.ArtworkRequest
import com.nuvio.tv.core.artwork.ArtworkSources
import com.nuvio.tv.core.artwork.address
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ArtworkPickStore
import com.nuvio.tv.data.local.ArtworkSaveResult
import com.nuvio.tv.data.local.MyPhoto
import com.nuvio.tv.data.local.MyPhotoAddResult
import com.nuvio.tv.data.local.MyPhotoKind
import com.nuvio.tv.data.local.MyPhotosStore
import com.nuvio.tv.domain.artwork.ArtworkLanguage
import com.nuvio.tv.domain.artwork.ArtworkSource
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterTitle
import com.nuvio.tv.domain.artwork.photoIds
import com.nuvio.tv.ui.screens.profile.PhotoUploadController
import com.nuvio.tv.ui.screens.profile.PhotoUploadOpen
import com.nuvio.tv.ui.screens.profile.PhotoUploadStarter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.inject.Inject

/** What the maker is opened for: the [type] of card, the title [name], and its poster [saved] earlier, if there is one. */
internal class PosterMakerTarget(
    val type: ArtworkType,
    val name: String,
    val profileId: Int,
    val request: ArtworkRequest,
    val page: PagePictures,
    /** The addon's poster, whatever its host. */
    val ownPoster: String?,
    val saved: MadePoster?
)

internal enum class PosterMakerPage { LIST, IMAGE, LOGO, MOVING_IMAGE, MOVING_TITLE }

/** [type] null = the fixed colours, and the photos on this TV. */
internal enum class PosterImageTab(val type: ArtworkType?) {
    BACKDROPS(ArtworkType.BACKDROP), POSTERS(ArtworkType.POSTER), COLOURS(null), PHOTOS(null)
}

/** A part of the poster tried out or chosen on a page. */
internal sealed interface PosterPart {
    data class Image(val image: PosterImage) : PosterPart
    data class Title(val title: PosterTitle) : PosterPart
}

internal enum class PosterMakerNotice { SAVE_FAILED, FULL, DELETE_FAILED }

/** [REPLACE]: the title turns out to have a made poster this maker was not opened on. [REMOVE_PHOTO]: with [PosterMakerState.removal]. */
internal enum class PosterMakerQuestion { DISCARD, DELETE, REPLACE, REMOVE_PHOTO }

/** What the Photos tab says in place of its count. [CLOSED]: the code card's time was up. */
internal enum class PosterPhotoNotice { FULL, NO_NETWORK, NO_PORT, CLOSED, NOT_SAVED, NOT_REMOVED }

/** What removing [photo] takes away: the background of the poster being made, and of saved ones of the profiles named [users]. */
internal class PhotoRemoval(
    val photo: MyPhoto,
    val isInDraft: Boolean,
    val users: List<String>,
    /** Some profile's posters could not be read. */
    val isUnsure: Boolean
)

/** How the maker ended; the picker takes over from it. */
internal sealed interface PosterMakerEnd {
    data object Left : PosterMakerEnd
    data class Saved(val poster: MadePoster) : PosterMakerEnd
    data object Deleted : PosterMakerEnd
}

/** One kind of picture as its page lists it. [all] counts those of every language. */
internal class PosterPictures(
    val tiles: List<ArtworkImage>,
    val language: ArtworkLanguage?,
    val languages: List<ArtworkOption<ArtworkLanguage>>,
    val all: Int
)

@Immutable
internal data class PosterMakerState(
    val target: PosterMakerTarget,
    val offers: PosterOffers,
    /** Null until it is known which sources can answer for this title. */
    val sources: List<ArtworkSource>? = null,
    val needsTmdbKey: Boolean = false,
    val pending: Set<ArtworkSource> = emptySet(),
    val unanswered: Map<ArtworkSource, Set<ArtworkType>> = emptyMap(),
    /** The poster as it is now; null until enough is known to open on one. */
    val draft: MadePoster? = target.saved,
    /** What Back compares [draft] with. */
    val opening: MadePoster? = draft,
    /** Chosen before there was a [draft]. */
    val chosenImage: PosterImage? = null,
    val chosenTitle: PosterTitle? = null,
    /** The tile in focus, once the focus has rested on it. */
    val tried: PosterPart? = null,
    val page: PosterMakerPage = PosterMakerPage.LIST,
    val tab: PosterImageTab = PosterImageTab.BACKDROPS,
    /** The viewer's own choices, null = all; the rest open as [pictures] says. */
    val languages: Map<ArtworkType, ArtworkLanguage?> = emptyMap(),
    /** Addresses that do not load. */
    val broken: Set<String> = emptySet(),
    /** Grows when a part that does not load is taken again, so it is asked for again. */
    val attempt: Int = 0,
    val notice: PosterMakerNotice? = null,
    val question: PosterMakerQuestion? = null,
    /** The poster photos on this TV, newest first; null until they are read. */
    val photos: List<MyPhoto>? = null,
    val photoNotice: PosterPhotoNotice? = null,
    val removal: PhotoRemoval? = null,
    val saving: Boolean = false,
    val end: PosterMakerEnd? = null,
    val beforeMove: MadePoster? = null
) {
    /** A write runs, or the maker is about to go: no key changes anything. */
    val isBusy: Boolean get() = saving || end != null

    val isChanged: Boolean get() = if (draft == null) chosenImage != null || chosenTitle != null else draft != opening

    /** What the poster shows; null = nothing yet. */
    val shown: MadePoster?
        get() {
            val image = (tried as? PosterPart.Image)?.image
            val title = (tried as? PosterPart.Title)?.title
            if (draft != null) return draft.let { if (image != null) it.withImage(image) else it }.let { if (title != null) it.withTitle(title) else it }
            return (image ?: chosenImage)?.let { openingPoster(target.type, it, title ?: chosenTitle ?: PosterTitle.None) }
        }

    val isImageBroken: Boolean get() = (draft?.image ?: chosenImage)?.let(::isBroken) == true
    val isTitleBroken: Boolean get() = (draft?.title ?: chosenTitle)?.let(::isBroken) == true
    val canSave: Boolean get() = draft != null && !isImageBroken && !isTitleBroken

    /** A photo that was removed, or that a backup had no room for. */
    fun isGone(image: PosterImage): Boolean = image is PosterImage.Photo && photos?.none { it.id == image.id } == true

    /** An address is missing when the addon's poster is another one now. */
    fun isBroken(image: PosterImage): Boolean =
        image !is PosterImage.Colour && (isGone(image) || image.address(target.ownPoster).let { it == null || it in broken })

    fun isBroken(title: PosterTitle): Boolean = title is PosterTitle.Logo && title.address().let { it == null || it in broken }

    /** TMDB brings nearly all pictures, and puts them in front of what is there: nothing is listed before it answered. */
    val isWaiting: Boolean get() = sources == null || ArtworkSource.TMDB in pending

    /** The sources without an answer for [type], those being asked again left out. */
    fun failed(type: ArtworkType): List<ArtworkSource> = sources.orEmpty().filter { it !in pending && type in unanswered[it].orEmpty() }

    /** Backdrops and posters open on those without text, as the title goes on top, unless no source says what has text. */
    fun pictures(type: ArtworkType): PosterPictures {
        val shelf = offers.shelf(type)
        val options = shelf.languageOptions
        val language = if (type in languages) languages[type] else
            ArtworkLanguage.NoText.takeIf { type != ArtworkType.LOGO && options.any { it.value != ArtworkLanguage.Unknown } }
        val fits = language == null || options.any { it.value == language }
        return PosterPictures(
            tiles = if (fits) shelf.withFilters(ArtworkFilters(language = language)).tiles else emptyList(),
            language = language,
            languages = options,
            all = shelf.count
        )
    }
}

/**
 * The poster maker (Spec 212 C13). [state] null = closed. The sources are asked anew, not taken from the picker: what
 * Automatic and the addon show is left out there, and offered here. Their answers live as long as this ViewModel.
 * Photos come from the phone through Spec 44's page ([uploads]) and stay on this TV ([MyPhotosStore], H1 to H6).
 */
@HiltViewModel
class PosterMakerViewModel @Inject constructor(
    private val sources: ArtworkSources,
    private val store: ArtworkPickStore,
    private val photoStore: MyPhotosStore,
    private val photoUploadStarter: PhotoUploadStarter,
    private val profileManager: ProfileManager
) : ViewModel() {

    private val _state = MutableStateFlow<PosterMakerState?>(null)
    internal val state: StateFlow<PosterMakerState?> = _state.asStateFlow()

    private var request: ArtworkRequest? = null
    private val answers = LinkedHashMap<ArtworkSource, ArtworkAnswer>()
    private val asking = HashMap<ArtworkSource, Job>()
    private var openJob: Job? = null
    private var tryJob: Job? = null
    /** Which opening this is: a write that ends later than its maker must not touch the next one. */
    private var session = 0
    private var askJob: Job? = null

    internal val uploads = PhotoUploadController(
        scope = viewModelScope,
        start = { isFull, onPending ->
            val kind = if (_state.value?.target?.type == ArtworkType.LANDSCAPE) MyPhotoKind.Landscape else MyPhotoKind.Poster
            photoUploadStarter.start(isFull, onPending, setOf(kind))
        },
        photos = photoStore.posterPhotos,
        addPhoto = ::keepPhoto,
        onExpired = { sayOfPhotos(PosterPhotoNotice.CLOSED) }
    )

    init {
        viewModelScope.launch { photoStore.posterPhotos.collect { all -> _state.update { it?.copy(photos = all) } } }
    }

    internal fun open(target: PosterMakerTarget) {
        session++
        val request = target.request.run { ArtworkRequest(kind, imdbId, tmdbId, automatic = emptyMap(), own = emptyMap(), appLanguage) }
        if (this.request?.sameAs(request) != true) forgetAnswers()
        this.request = request
        _state.value = PosterMakerState(
            target, offers(target), unanswered = answers.mapValues { it.value.unanswered }, photos = photoStore.posterPhotos.value
        )
        openJob?.cancel()
        openJob = viewModelScope.launch {
            val list = sources.sourcesFor(request)
            val open = list.sources.filter { answers[it]?.unanswered?.isEmpty() != true }
            // In one step: with the sources known and nothing pending, the poster would be decided on too early.
            _state.update { it?.copy(sources = list.sources, needsTmdbKey = list.needsTmdbKey, pending = open.toSet())?.withOpening() }
            open.forEach(::ask)
        }
    }

    fun close() {
        session++
        openJob?.cancel()
        tryJob?.cancel()
        askJob?.cancel()
        uploads.close()
        _state.value = null
    }

    /** One step on the poster, on the newest one: several keys can arrive within a frame. */
    internal fun change(step: (MadePoster) -> MadePoster) = act { it.copy(draft = it.draft?.let(step), notice = null) }

    internal fun showPage(page: PosterMakerPage) = act { now ->
        if (now.page != PosterMakerPage.LIST) return@act now
        val image = now.draft?.image ?: now.chosenImage
        now.copy(
            page = page,
            tab = when {
                page != PosterMakerPage.IMAGE -> now.tab
                image is PosterImage.Colour -> PosterImageTab.COLOURS
                image is PosterImage.Photo -> PosterImageTab.PHOTOS
                image is PosterImage.OwnPoster || (image as? PosterImage.Picture)?.from == ArtworkType.POSTER -> PosterImageTab.POSTERS
                else -> PosterImageTab.BACKDROPS
            },
            beforeMove = now.draft,
            photoNotice = null
        )
    }

    internal fun showTab(tab: PosterImageTab) = act { it.copy(tab = tab, photoNotice = null) }

    /** [language] null = all. */
    internal fun showLanguage(type: ArtworkType, language: ArtworkLanguage?) = act { it.copy(languages = it.languages + (type to language)) }

    /** The poster follows a tile once the focus has rested on it; null = the focus left the tiles. */
    internal fun tryOut(part: PosterPart?) {
        tryJob?.cancel()
        if (part == null) return act { it.copy(tried = null) }
        tryJob = viewModelScope.launch {
            delay(TRY_DELAY_MS)
            act { if (it.page == PosterMakerPage.IMAGE || it.page == PosterMakerPage.LOGO) it.copy(tried = part) else it }
        }
    }

    /** OK on a tile. */
    internal fun take(part: PosterPart) {
        tryJob?.cancel()
        act { now ->
            val again = when (part) {
                is PosterPart.Image -> part.image.address(now.target.ownPoster)
                is PosterPart.Title -> part.title.address()
            }?.takeIf { it in now.broken }
            val chosen = when (part) {
                is PosterPart.Image -> now.copy(draft = now.draft?.withImage(part.image), chosenImage = part.image)
                is PosterPart.Title -> now.copy(draft = now.draft?.withTitle(part.title), chosenTitle = part.title)
            }
            chosen.copy(
                page = PosterMakerPage.LIST,
                tried = null,
                notice = null,
                broken = if (again == null) now.broken else now.broken - again,
                attempt = if (again == null) now.attempt else now.attempt + 1
            )
        }
    }

    /** OK while moving. */
    internal fun endMove() = act { if (it.isMoving) it.copy(page = PosterMakerPage.LIST) else it }

    /** Back: undoes a move, leaves a page with what was there, else closes, asking first when something changed. */
    fun back() {
        tryJob?.cancel()
        act { now ->
            when {
                now.isMoving -> now.copy(page = PosterMakerPage.LIST, draft = now.beforeMove)
                now.page != PosterMakerPage.LIST -> now.copy(page = PosterMakerPage.LIST, tried = null)
                now.isChanged -> now.copy(question = PosterMakerQuestion.DISCARD)
                else -> now.copy(end = PosterMakerEnd.Left)
            }
        }
    }

    internal fun ask(question: PosterMakerQuestion) = act { it.copy(question = question) }

    /** Cancel or Back in a question. */
    fun dropQuestion() = act { it.copy(question = null, removal = null) }

    fun discard() = act { it.copy(question = null, end = PosterMakerEnd.Left) }

    /** OK on Add from phone: the code card opens, or the tab says why not. */
    internal fun addFromPhone() {
        if (_state.value?.isBusy != false) return
        sayOfPhotos(
            when (uploads.open()) {
                PhotoUploadOpen.Opened -> null
                PhotoUploadOpen.Full -> PosterPhotoNotice.FULL
                PhotoUploadOpen.NoNetwork -> PosterPhotoNotice.NO_NETWORK
                PhotoUploadOpen.NoPort -> PosterPhotoNotice.NO_PORT
            }
        )
    }

    internal fun sayOfPhotos(notice: PosterPhotoNotice?) = act { it.copy(photoNotice = notice) }

    /** Use photo: once stored it is the poster's image, and the code card closes with the page. A failure leaves the card open. */
    private suspend fun keepPhoto(kind: MyPhotoKind, jpeg: ByteArray): MyPhotoAddResult {
        val session = session
        val result = withContext(NonCancellable) { photoStore.add(kind, jpeg) }
        if (session != this.session) return result
        when (result) {
            is MyPhotoAddResult.Added -> {
                uploads.close()
                _state.update { it?.copy(photos = photoStore.posterPhotos.value) }
                PosterImage.photo(result.photo.id)?.let { take(PosterPart.Image(it)) }
            }
            MyPhotoAddResult.Full -> {
                uploads.close()
                sayOfPhotos(PosterPhotoNotice.FULL)
            }
            // The card says it, unless Back or its time closed it meanwhile.
            MyPhotoAddResult.Failed -> if (uploads.state.value.url == null) sayOfPhotos(PosterPhotoNotice.NOT_SAVED)
        }
        return result
    }

    /** OK held on [photo]: asks first, naming whose posters use it. The poster being made is that of the title known by [keys]. */
    internal fun askToRemove(photo: MyPhoto, keys: Set<String>) {
        askJob?.cancel()
        askJob = viewModelScope.launch {
            val now = _state.value ?: return@launch
            val isInDraft = ((now.draft?.image ?: now.chosenImage) as? PosterImage.Photo)?.id == photo.id
            val profiles = profileManager.storedProfiles.value
            var isUnsure = profiles == null
            val users = profiles.orEmpty().filter { profile ->
                val titles = try {
                    store.titlesFor(profile.id).first()
                } catch (e: IOException) {
                    isUnsure = true
                    return@filter false
                }
                // Its saved form is named as the poster being made, not once more as this profile's.
                val others = if (!isInDraft || profile.id != now.target.profileId) titles else titles.map { title ->
                    if (title.keys.any { it in keys }) title.copy(made = title.made - now.target.type) else title
                }
                photo.id in others.photoIds()
            }
            val removal = PhotoRemoval(photo, isInDraft, users.map { it.name }, isUnsure)
            act {
                if (it.page != PosterMakerPage.IMAGE || it.tab != PosterImageTab.PHOTOS) it
                else it.copy(question = PosterMakerQuestion.REMOVE_PHOTO, removal = removal)
            }
        }
    }

    /** The question stays up until the photo is gone, so no key falls between. */
    fun removePhoto() {
        val now = _state.value ?: return
        val photo = now.removal?.photo ?: return
        if (now.isBusy) return
        val session = session
        _state.update { it?.copy(saving = true) }
        viewModelScope.launch {
            withContext(NonCancellable) { photoStore.remove(photo.id) }
            if (session != this@PosterMakerViewModel.session) return@launch
            val left = photoStore.posterPhotos.value
            _state.update {
                it?.copy(
                    saving = false,
                    question = null,
                    removal = null,
                    tried = null,
                    photos = left,
                    photoNotice = if (left.orEmpty().any { each -> each.id == photo.id }) PosterPhotoNotice.NOT_REMOVED else null
                )
            }
        }
    }

    /** What came of loading a part's [address]. */
    fun onPartLoaded(address: String, loaded: Boolean) = _state.update { now ->
        if (now == null || loaded == (address !in now.broken)) now
        else now.copy(broken = if (loaded) now.broken - address else now.broken + address)
    }

    /** Asks every source without an answer for [type] again. */
    internal fun retry(type: ArtworkType) = _state.value?.failed(type).orEmpty().forEach(::ask)

    /**
     * Saves for the title known by [keys]. [replacesUnseen]: it has a made poster this maker was not opened on (the
     * title's TMDB number came late, Spec 211), so the viewer is asked first.
     */
    fun save(keys: Set<String>, replacesUnseen: Boolean) {
        val now = _state.value ?: return
        val poster = now.draft ?: return
        if (!now.canSave) return
        if (replacesUnseen) return ask(PosterMakerQuestion.REPLACE)
        write(PosterMakerEnd.Saved(poster), PosterMakerNotice.SAVE_FAILED) {
            store.saveMade(now.target.profileId, keys, now.target.type, poster)
        }
    }

    fun delete(keys: Set<String>) {
        val target = _state.value?.target ?: return
        write(PosterMakerEnd.Deleted, PosterMakerNotice.DELETE_FAILED) { store.deleteMade(target.profileId, keys, target.type) }
    }

    /** One at a time, and not cut short: the page can be left right after OK. Back waits for it. */
    private fun write(end: PosterMakerEnd, failed: PosterMakerNotice, save: suspend () -> ArtworkSaveResult) {
        if (_state.value?.isBusy != false) return
        val session = session
        _state.update { it?.copy(saving = true, question = null, notice = null) }
        viewModelScope.launch {
            val result = withContext(NonCancellable) { save() }
            if (session != this@PosterMakerViewModel.session) return@launch
            _state.update {
                when (result) {
                    ArtworkSaveResult.SAVED -> it?.copy(saving = false, end = end)
                    ArtworkSaveResult.FULL -> it?.copy(saving = false, notice = PosterMakerNotice.FULL)
                    ArtworkSaveResult.FAILED -> it?.copy(saving = false, notice = failed)
                }
            }
        }
    }

    private fun act(change: (PosterMakerState) -> PosterMakerState) = _state.update { if (it == null || it.isBusy) it else change(it) }

    private fun offers(target: PosterMakerTarget) = PosterOffers(target.page, answers.values, target.request.appLanguage)

    private fun forgetAnswers() {
        asking.values.forEach { it.cancel() }
        asking.clear()
        answers.clear()
    }

    private fun ask(source: ArtworkSource) {
        val request = request ?: return
        if (source in asking) return
        _state.update { it?.copy(pending = it.pending + source) }
        // Listed before it starts: an answer that needs no wait would else be back before its job is stored.
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val answer = sources.ask(source, request).keeping(answers[source])
            asking.remove(source)
            answers[source] = answer
            _state.update { now ->
                now?.copy(
                    offers = offers(now.target),
                    pending = now.pending - source,
                    unanswered = now.unanswered + (source to answer.unanswered)
                )?.withOpening()
            }
        }
        asking[source] = job
        job.start()
    }

    private companion object {
        const val TRY_DELAY_MS = 250L
    }
}

internal val PosterMakerState.isMoving: Boolean get() = page == PosterMakerPage.MOVING_IMAGE || page == PosterMakerPage.MOVING_TITLE

/**
 * Decides once what a new poster opens on (C11): with a backdrop without text there as soon as TMDB has answered, else when
 * every source has. What the viewer chose meanwhile stays, and no later answer changes it.
 */
private fun PosterMakerState.withOpening(): PosterMakerState {
    if (draft != null || isWaiting || (!offers.hasBackdropWithoutText && pending.isNotEmpty())) return this
    val opening = openingPoster(target.type, offers.openingImage(), offers.openingTitle())
    val image = chosenImage?.let(opening::withImage) ?: opening
    return copy(opening = opening, draft = chosenTitle?.let(image::withTitle) ?: image)
}
