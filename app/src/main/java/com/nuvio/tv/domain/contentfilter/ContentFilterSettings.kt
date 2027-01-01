package com.nuvio.tv.domain.contentfilter

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One profile's content filters (Spec 117 P1, D4, D5): stored on this TV only, never synced.
 * [enabledPacks] holds the ids of the switched-on built-in packs and own packs; an id this build
 * does not know is ignored. [myWords] always apply while non-empty (they have no switch, M1 stage 2).
 * [previewProfileId] (Spec 122 D3) is read only from the primary profile's settings: the profile whose
 * filters the primary previews (null: off; may be the primary itself).
 * [hiddenTitles] (Spec 167 C, D9) always apply while non-empty; only a title's page adds one, and
 * only the store's own read-modify-writes change the list (the editor's Save keeps the stored one).
 */
@Serializable
data class ContentFilterSettings(
    @SerialName("enabledPacks") val enabledPacks: Set<String> = emptySet(),
    @SerialName("myWords") val myWords: List<String> = emptyList(),
    @SerialName("ownPacks") val ownPacks: List<OwnPack> = emptyList(),
    @SerialName("previewProfileId") val previewProfileId: Int? = null,
    @SerialName("hiddenTitles") val hiddenTitles: List<HiddenTitle> = emptyList()
) {
    /**
     * Whether a restore treats these as a limit set on the profile (Spec 220 D12): anything stored but the preview
     * choice, own packs that are switched off included (a restore could not bring them back).
     */
    val isLimit: Boolean get() = copy(previewProfileId = null) != ContentFilterSettings()

    /** Whether these hide anything now: narrower than [isLimit], which also counts what is stored but switched off. */
    val filtersAnything: Boolean
        get() = myWords.isNotEmpty() || hiddenTitles.any { it.keys.isNotEmpty() } || enabledPacks.any { id ->
            // Any other id is taken for a built-in pack's (their list is an asset, not known here).
            if (!id.startsWith(OwnPack.ID_PREFIX)) true
            else ownPacks.any { it.id == id && (it.words.isNotEmpty() || it.genreIds.isNotEmpty() || it.genreNames.isNotEmpty() || it.tags.isNotEmpty()) }
        }

    companion object {
        /** The pack id My words match under (what a hit reports). */
        const val MY_WORDS_ID = "my_words"

        /** The pack id hidden titles match under (Spec 167 C). */
        const val HIDDEN_TITLES_ID = "hidden_titles"
    }
}

/**
 * A title hidden from its page (Spec 167 C, D9): every id that page knew it by, as content filter
 * title keys (`tv:tt0121955`, `tv:tmdb:2190`; see `titleKeysOf` in TitleVerdict.kt), so a catalog row
 * carrying any one of them is hidden. [name] and [year] only label it in the editor.
 */
@Serializable
data class HiddenTitle(
    @SerialName("keys") val keys: List<String>,
    @SerialName("name") val name: String,
    @SerialName("year") val year: Int? = null
) {
    fun sharesKeyWith(other: Collection<String>): Boolean = keys.any { it in other }
}

/**
 * A pack the profile made (D4, M1 stage 4): whole words, genres, and TMDB keyword tags. Its [id]
 * starts with [ID_PREFIX], so it never collides with a built-in pack's id or [ContentFilterSettings.MY_WORDS_ID].
 */
@Serializable
data class OwnPack(
    @SerialName("id") val id: String,
    @SerialName("name") val name: String,
    @SerialName("words") val words: List<String> = emptyList(),
    @SerialName("genreIds") val genreIds: List<Int> = emptyList(),
    @SerialName("genreNames") val genreNames: List<String> = emptyList(),
    @SerialName("tags") val tags: List<OwnTag> = emptyList()
) {
    /** Whether [id] has the own-pack prefix; one without it is ignored everywhere (never named, never applied). */
    val hasOwnPackId: Boolean get() = id.startsWith(ID_PREFIX)

    fun toFilterPack(): FilterPack = FilterPack(
        id = id,
        words = words.filter { ContentFilter.tokenize(it).isNotEmpty() }.map { PackWord(it) },
        genreIds = genreIds.toSet(),
        genreNames = genreNames.toSet(),
        keywordIds = tags.mapTo(HashSet()) { it.id },
        keywordNamesById = tags.associate { it.id to it.name }
    )

    companion object {
        const val ID_PREFIX = "own:"
    }
}

/** A TMDB keyword picked from `search/keyword`: matched by [id], [name] shown on the pack's page. */
@Serializable
data class OwnTag(
    @SerialName("id") val id: Int,
    @SerialName("name") val name: String
)
