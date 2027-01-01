package com.nuvio.tv.ui.screens.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.nuvio.tv.R
import com.nuvio.tv.core.contentfilter.ActiveContentFilter
import com.nuvio.tv.core.contentfilter.HiddenTitleIdResolver
import com.nuvio.tv.core.contentfilter.TitleRef
import com.nuvio.tv.core.contentfilter.TitleTagLookup
import com.nuvio.tv.core.contentfilter.TmdbTarget
import com.nuvio.tv.core.contentfilter.titleKeysOf
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ContentFilterRead
import com.nuvio.tv.data.local.MyPhotosStore
import com.nuvio.tv.data.local.ProfileContentFilterStore
import com.nuvio.tv.data.local.ProfileLookStore
import com.nuvio.tv.data.local.ProfileRatingCapStore
import com.nuvio.tv.data.remote.supabase.AvatarRepository
import com.nuvio.tv.domain.contentfilter.ContentFilterSettings
import com.nuvio.tv.domain.contentfilter.HiddenTitle
import com.nuvio.tv.domain.model.ContentRatingCap
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.UserProfile
import com.nuvio.tv.domain.model.resolveLookAvatar
import com.nuvio.tv.ui.components.AvatarArt
import com.nuvio.tv.ui.components.LocalLookLibrary
import com.nuvio.tv.ui.components.PanelEyebrow
import com.nuvio.tv.ui.components.PlayerPanelRow
import com.nuvio.tv.ui.components.ProfileAvatarCircle
import com.nuvio.tv.ui.components.marquee.MarqueeGlassTextButton
import com.nuvio.tv.ui.components.marquee.MarqueeSidePanelDialog
import com.nuvio.tv.ui.components.toArt
import com.nuvio.tv.ui.screens.profile.ProfilePanelHead
import com.nuvio.tv.ui.screens.profile.labelRes
import com.nuvio.tv.ui.theme.NuvioTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import javax.inject.Inject

/** The title a Detail page offers to hide (Spec 167 C): its ids, and its name and year for the editor's list. */
data class HideTarget(val type: String, val id: String, val imdbId: String?, val name: String, val year: Int?)

/** One profile in the Hide panel (M1 stage c-picker). [hidden] null: its filters can't be read, so OK writes nothing. */
data class HideRow(
    val profile: UserProfile,
    val avatarArt: AvatarArt?,
    val cap: ContentRatingCap?,
    val packsOn: Int,
    val hidden: Boolean?
)

/**
 * Detail's Hide (Spec 167 C, D7, D9; M1 stages c-hide-btn, c-picker): shown only while the primary profile
 * is active ([visible]), it hides the page's title on any profile, written at once through
 * [ProfileContentFilterStore.hideTitle] / [ProfileContentFilterStore.unhideTitle]. Its own ViewModel, so
 * Detail's MetaDetailsViewModel stays untouched. The title's other id namespace is added after the hide by
 * the app-wide [HiddenTitleIdResolver] (D16), so leaving the page never loses it.
 */
@HiltViewModel
class DetailHideViewModel @Inject constructor(
    private val profileManager: ProfileManager,
    private val store: ProfileContentFilterStore,
    private val ratingCaps: ProfileRatingCapStore,
    private val looks: ProfileLookStore,
    myPhotos: MyPhotosStore,
    private val avatars: AvatarRepository,
    private val activeContentFilter: ActiveContentFilter,
    private val lookup: TitleTagLookup,
    private val idResolver: HiddenTitleIdResolver
) : ViewModel() {

    private val target = MutableStateFlow<HideTarget?>(null)

    // Built-in pack ids, for "N packs on" (an id this build doesn't know is not counted, as the gates ignore it).
    private val builtInIds = MutableStateFlow<Set<String>>(emptySet())

    // Profiles with a write in flight: a second OK waits for the first to land.
    private val pending = MutableStateFlow<Set<Int>>(emptySet())

    /** D7: Hide shows only on the primary profile, which may hide a title on any profile. */
    val visible: StateFlow<Boolean> = profileManager.activeProfileId
        .map { it == ProfileContentFilterStore.PRIMARY_PROFILE_ID }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val library: StateFlow<LocalLookLibrary> = myPhotos.photos
        .map { LocalLookLibrary(it.orEmpty()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, LocalLookLibrary(emptyList()))

    /** The title's keys as a hide stores them (empty: a type content filters can't key, so Hide is not offered). */
    val keys: StateFlow<Set<String>> = target
        .map { target -> target?.let(::keysOf).orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Every profile, in the profile list's order; read only while the panel shows. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val rows: StateFlow<List<HideRow>?> = profileManager.profiles
        .flatMapLatest { profiles ->
            if (profiles.isEmpty()) flowOf(emptyList()) else combine(profiles.map(::rowOf)) { it.toList() }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), null)

    init {
        viewModelScope.launch {
            builtInIds.value = try {
                activeContentFilter.builtInPacks().mapTo(HashSet()) { it.id }
            } catch (e: Exception) {
                // As the profile editor: the pack file is covered by PackFileTest; a failure only drops the count.
                if (e !is IOException && e !is IllegalArgumentException) throw e
                emptySet()
            }
        }
    }

    fun bind(meta: Meta) {
        target.value = HideTarget(meta.apiType, meta.id, meta.imdbId, meta.name, yearOf(meta.releaseInfo ?: meta.released))
    }

    /** The page's IMDb id by the matcher's rule (`tt` + digits; D15): an empty or junk addon value is none. */
    private fun imdbOf(target: HideTarget): String? =
        listOfNotNull(target.imdbId, target.id).firstNotNullOfOrNull { id ->
            (TitleRef.of(target.type, id)?.target() as? TmdbTarget.ByImdb)?.imdbId
        }

    // Worked out at each use: the tag cache may have learned the TMDB alias since.
    private fun keysOf(target: HideTarget): Set<String> =
        lookup.titleKeysOf(target.type, target.id, imdbOf(target))

    /**
     * OK on a profile's row: hides the title there at once by the ids the page knows, or shows it again when it
     * is hidden. After a hide the app-wide [HiddenTitleIdResolver] adds the title's other id namespace (D16).
     */
    fun toggle(row: HideRow) {
        val hidden = row.hidden ?: return
        val current = target.value ?: return
        val keys = keysOf(current)
        if (keys.isEmpty()) return
        val profileId = row.profile.id
        if (profileId in pending.value) return
        pending.update { it + profileId }
        viewModelScope.launch {
            try {
                // Not cut short by leaving the page: DataStore commits a write its caller abandoned, and the
                // hide it stored must still be handed to the resolver (red team r5).
                withContext(NonCancellable) {
                    if (hidden) {
                        store.unhideTitle(profileId, keys)
                    } else if (store.hideTitle(profileId, HiddenTitle(keys.toList(), current.name, current.year))) {
                        idResolver.complete(keys)
                    }
                }
            } finally {
                pending.update { it - profileId }
            }
        }
    }

    private fun rowOf(profile: UserProfile): Flow<HideRow> = combine(
        store.settingsFor(profile.id),
        ratingCaps.capFor(profile.id),
        looks.entryFor(profile.id),
        combine(library, keys, builtInIds) { library, keys, builtIns -> Triple(library, keys, builtIns) }
    ) { read, cap, look, (library, keys, builtIns) ->
        val settings = (read as? ContentFilterRead.Stored)?.settings
        HideRow(
            profile = profile,
            avatarArt = resolveLookAvatar(profile, look, library.sets, avatars::getAvatarImageUrl)?.toArt(library),
            cap = cap,
            packsOn = settings?.let { packsOn(it, builtIns) } ?: 0,
            hidden = settings?.hiddenTitles?.any { it.sharesKeyWith(keys) }
        )
    }

    private companion object {
        private val YEAR = Regex("""\b(1[89]\d\d|2\d\d\d)\b""")

        /** The first four-digit year in a release line ("2015", "1997–", "2005-03-14"); null without one. */
        fun yearOf(release: String?): Int? = release?.let { YEAR.find(it)?.value?.toIntOrNull() }

        fun packsOn(settings: ContentFilterSettings, builtIns: Set<String>): Int {
            val own = settings.ownPacks.filter { it.hasOwnPackId }.mapTo(HashSet()) { it.id }
            return settings.enabledPacks.count { it in builtIns || it in own }
        }
    }
}

/**
 * The Hide button (M1 stage c-hide-btn: a glass button with its word, last in the action row) and its panel.
 * Nothing while the active profile is not the primary, or the title has no key to hide it by.
 */
@Composable
internal fun DetailHideControl(meta: Meta, actionModifier: (Modifier) -> Modifier) {
    val viewModel: DetailHideViewModel = hiltViewModel()
    LaunchedEffect(meta.id, meta.apiType, meta.imdbId, meta.name) { viewModel.bind(meta) }
    val visible by viewModel.visible.collectAsState()
    val keys by viewModel.keys.collectAsState()
    var open by rememberSaveable { mutableStateOf(false) }
    if (!visible || keys.isEmpty()) return
    MarqueeGlassTextButton(
        label = stringResource(R.string.detail_hide),
        icon = Icons.Filled.Block,
        onClick = { open = true },
        modifier = actionModifier(Modifier)
    )
    if (open) {
        DetailHidePanel(meta = meta, viewModel = viewModel, onDismiss = { open = false })
    }
}

private val POSTER_WIDTH = 40.dp
private val POSTER_HEIGHT = 60.dp
private val POSTER_RADIUS = 6.dp
private val AVATAR_SIZE = 32.dp
private val NOTE_PADDING = 6.dp

/**
 * M1 stage c-picker: "Hide on a profile", the title with how many profiles hide it, then every profile with a
 * tick; OK ticks or unticks at once (no PIN: hiding only takes away). Back closes it, focus back on Hide.
 */
@Composable
private fun DetailHidePanel(meta: Meta, viewModel: DetailHideViewModel, onDismiss: () -> Unit) {
    val rows by viewModel.rows.collectAsState()
    val first = remember { FocusRequester() }
    val marquee = NuvioTheme.marquee
    val hiddenCount = rows.orEmpty().count { it.hidden == true }
    MarqueeSidePanelDialog(
        onDismissRequest = onDismiss,
        width = marquee.collections.sidePanelWidth,
        insetVertical = marquee.collections.sidePanelInset,
        // Null until the rows load: the window keeps focus until the first row exists.
        initialFocus = first.takeIf { !rows.isNullOrEmpty() }
    ) {
        PanelEyebrow(text = stringResource(R.string.detail_hide_panel_title))
        ProfilePanelHead(
            title = meta.name,
            subtitle = pluralStringResource(R.plurals.detail_hide_hidden_on, hiddenCount, hiddenCount),
            titleIsContent = true
        ) {
            AsyncImage(
                model = meta.poster,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(POSTER_WIDTH, POSTER_HEIGHT)
                    .clip(RoundedCornerShape(POSTER_RADIUS))
                    .background(Color.White.copy(alpha = 0.08f))
            )
        }
        Column(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            rows.orEmpty().forEachIndexed { index, row ->
                PlayerPanelRow(
                    title = row.profile.name,
                    subtitle = hideRowSubtitle(row),
                    selected = false,
                    enabled = row.hidden != null,
                    focusRequester = first.takeIf { index == 0 },
                    onClick = { viewModel.toggle(row) },
                    leading = {
                        ProfileAvatarCircle(
                            name = row.profile.name,
                            colorHex = row.profile.avatarColorHex,
                            size = AVATAR_SIZE,
                            art = row.avatarArt,
                            imageCrossfade = false
                        )
                    },
                    trailingIcon = if (row.hidden == true) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank
                )
            }
        }
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = stringResource(R.string.detail_hide_note),
            style = NuvioTheme.textStyles.caption,
            color = marquee.onImage3,
            modifier = Modifier.fillMaxWidth().padding(horizontal = NOTE_PADDING, vertical = NOTE_PADDING)
        )
    }
}

/** "You" for the primary; else its rating limit and packs on ("Rating limit Older kids · 4 packs on"), or "No limits". */
@Composable
private fun hideRowSubtitle(row: HideRow): String {
    if (row.profile.isPrimary) return stringResource(R.string.detail_hide_you)
    if (row.hidden == null) return stringResource(R.string.content_filters_preview_unreadable)
    val parts = listOfNotNull(
        row.cap?.let { stringResource(R.string.detail_hide_rating_limit, stringResource(it.labelRes())) },
        row.packsOn.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.detail_hide_packs_on, it, it) }
    )
    return if (parts.isEmpty()) stringResource(R.string.detail_hide_no_limits) else parts.joinToString(" · ")
}
