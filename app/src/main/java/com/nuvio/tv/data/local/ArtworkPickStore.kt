package com.nuvio.tv.data.local

import android.util.Log
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.di.JsonNestingDepthCounter
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MADE_POSTER_TYPES
import com.nuvio.tv.domain.artwork.MadeArtwork
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PickedArtwork
import com.nuvio.tv.domain.artwork.PickedTitle
import com.nuvio.tv.domain.artwork.isArtworkTitleKey
import com.nuvio.tv.domain.artwork.madeInUse
import com.nuvio.tv.domain.artwork.madeToKeep
import com.nuvio.tv.domain.artwork.metaHubKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

enum class ArtworkSaveResult {
    SAVED,

    /** [ArtworkPickStore.MAX_TITLES] titles have an entry already; nothing was dropped or saved (D18). */
    FULL,
    FAILED,
}

/**
 * Each profile's picked artwork (Spec 211 P1, P6) and made posters (Spec 212 T1): this TV only, never synced, in
 * backups. Its own file through [ProfileDataStoreFactory], so profile deletion and sign-out sweep it with the other profile files.
 *
 * Every read runs the checks of P5 again, since a restored backup is untrusted: a bad pick or poster is dropped alone, and a
 * value that cannot be read at all is no picks, which the next save replaces (nothing here protects anyone).
 */
@Singleton
class ArtworkPickStore @Inject constructor(
    private val factory: ProfileDataStoreFactory
) {
    /** The profile's titles with a pick or a made poster. An IOException passes through. */
    fun titlesFor(profileId: Int): Flow<List<PickedTitle>> =
        factory.get(profileId, FEATURE).data.map(::decode).distinctUntilChanged()

    /**
     * Sets the [type] pick of the title known by [keys] (`artworkTitleKeys`); null [pick] is Automatic. A pick joins
     * every entry sharing a key into one, keeping the newest pick of each other type. Automatic takes the type out of
     * all of them, and a title left with nothing goes. A made poster of the [type] is kept, no longer in use.
     */
    suspend fun set(profileId: Int, keys: Set<String>, type: ArtworkType, pick: ArtworkPick?): ArtworkSaveResult =
        change(profileId, keys, adds = pick != null) { same, next ->
            if (pick == null) {
                // The one that was drawn becomes the newest, so it is the one Yours brings back.
                val drawn = same.madeInUse(type)
                same.map { it.copy(picks = it.picks - type).withMadeOff(type, next.takeIf { _ -> it.made[type] == drawn }) }
            } else {
                val joined = join(keys, same)
                listOf(joined.copy(picks = joined.picks + (type to PickedArtwork(pick, next))).withMadeOff(type))
            }
        }

    /** Saves [poster] as the title's made [type] and draws it from now on (Spec 212 T1). Its pick stays underneath. */
    suspend fun saveMade(profileId: Int, keys: Set<String>, type: ArtworkType, poster: MadePoster): ArtworkSaveResult =
        change(profileId, keys, adds = true) { same, next -> listOf(join(keys, same).withMade(type, poster, next)) }

    /** Draws the title's made [type] again; FAILED when it has none. A new order, so a picture that failed is asked for again. */
    suspend fun useMade(profileId: Int, keys: Set<String>, type: ArtworkType): ArtworkSaveResult =
        change(profileId, keys, adds = false) { same, next ->
            same.madeToKeep(type)?.let { listOf(join(keys, same).withMade(type, it.poster, next)) }
        }

    suspend fun deleteMade(profileId: Int, keys: Set<String>, type: ArtworkType): ArtworkSaveResult =
        change(profileId, keys, adds = false) { same, _ -> same.map { it.copy(made = it.made - type) } }

    /**
     * Replaces the entries of the title known by [keys] with what [edit] makes of them and the next save's order; null =
     * nothing to change, FAILED. An edit that [adds] is refused for a new title in a full store.
     */
    private suspend fun change(
        profileId: Int,
        keys: Set<String>,
        adds: Boolean,
        edit: (same: List<PickedTitle>, next: Long) -> List<PickedTitle>?
    ): ArtworkSaveResult {
        if (keys.isEmpty()) return ArtworkSaveResult.FAILED
        var result = ArtworkSaveResult.SAVED
        return try {
            factory.get(profileId, FEATURE).edit { prefs ->
                val titles = decode(prefs)
                val (same, others) = titles.partition { title -> title.keys.any { it in keys } }
                if (adds && same.isEmpty() && titles.size >= MAX_TITLES) {
                    result = ArtworkSaveResult.FULL
                    return@edit
                }
                val changed = edit(same, (titles.maxOfOrNull(::newestOrder) ?: 0L) + 1)
                if (changed == null) {
                    result = ArtworkSaveResult.FAILED
                    return@edit
                }
                val all = others + changed.filterNot { it.isEmpty }
                val stored = localStoreJson.encodeToString(all.map(::toStored))
                when {
                    all.isEmpty() -> prefs.remove(TITLES)
                    // Read back, it would be no picks at all: the old list stays.
                    stored.length > MAX_STORED_CHARS -> result = ArtworkSaveResult.FAILED
                    else -> prefs[TITLES] = stored
                }
            }
            result
        } catch (e: IOException) {
            Log.w(TAG, "Artwork pick not saved: ${e.javaClass.simpleName}")
            ArtworkSaveResult.FAILED
        }
    }

    /** Empties a profile slot before a new profile takes it: a save that landed during the deletion stays behind. */
    suspend fun clear(profileId: Int) {
        try {
            factory.get(profileId, FEATURE).edit { it.clear() }
        } catch (e: IOException) {
            Log.w(TAG, "Artwork picks not cleared: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "ArtworkPickStore"
        const val FEATURE = "artwork_picks"

        const val MAX_TITLES = 500
        internal const val MAX_KEYS = 6

        /**
         * Above the largest value the caps allow: a title is at most about 1,700 chars (6 keys of 64, four picks of
         * about 130, two made posters of about 350), so 500 are 850,000. A larger stored value is damage.
         */
        internal const val MAX_STORED_CHARS = 1024 * 1024

        /** The list nests four deep: list, title, made poster, part. */
        private const val MAX_DEPTH = 8

        internal const val TITLES_KEY = "titles"
        private val TITLES = stringPreferencesKey(TITLES_KEY)

        internal fun decode(prefs: Preferences): List<PickedTitle> {
            // asMap: a value of another type (a hand-edited backup) must not throw.
            return decode(prefs.asMap()[TITLES] as? String ?: return emptyList())
        }

        /** [raw] is [TITLES_KEY]'s value. */
        internal fun decode(raw: String): List<PickedTitle> {
            if (raw.length > MAX_STORED_CHARS) return emptyList()
            // A JsonElement of deep brackets would overflow the stack, an Error nothing here catches.
            val depth = JsonNestingDepthCounter(MAX_DEPTH)
            if (!raw.encodeToByteArray().all(depth::accept)) return emptyList()
            return try {
                localStoreJson.decodeFromString<List<StoredTitle>>(raw).mapNotNull(::toPicked)
            } catch (e: IllegalArgumentException) { // includes SerializationException (KT-JSON-04)
                Log.w(TAG, "Artwork picks unreadable: ${e.javaClass.simpleName}")
                emptyList()
            }
        }
    }
}

@Serializable
private class StoredTitle(
    @SerialName("keys") val keys: List<String> = emptyList(),
    @SerialName("backdrop") val backdrop: StoredPick? = null,
    @SerialName("poster") val poster: StoredPick? = null,
    @SerialName("landscape") val landscape: StoredPick? = null,
    @SerialName("logo") val logo: StoredPick? = null,
    // Decoded alone, so a damaged one takes nothing else with it (Spec 212 T5).
    @SerialName("posterMade") val posterMade: JsonElement? = null,
    @SerialName("landscapeMade") val landscapeMade: JsonElement? = null
)

/**
 * [path] and [language] for `tmdb`, [id] for `metahub`; [order] is [PickedArtwork.savedOrder]. A missing [kind] reads as
 * an unknown one, so it drops this pick and not the whole list.
 */
@Serializable
private class StoredPick(
    @SerialName("kind") val kind: String = "",
    @SerialName("path") val path: String? = null,
    @SerialName("language") val language: String? = null,
    @SerialName("id") val id: String? = null,
    @SerialName("order") val order: Long = 0
)

private const val KIND_TMDB = "tmdb"
private const val KIND_METAHUB = "metahub"
private const val KIND_OWN = "own"

private fun toStored(title: PickedTitle): StoredTitle = StoredTitle(
    keys = title.keys.toList(),
    backdrop = title.picks[ArtworkType.BACKDROP]?.let(::toStored),
    poster = title.picks[ArtworkType.POSTER]?.let(::toStored),
    landscape = title.picks[ArtworkType.LANDSCAPE]?.let(::toStored),
    logo = title.picks[ArtworkType.LOGO]?.let(::toStored),
    posterMade = title.made[ArtworkType.POSTER]?.let(::toStoredMade),
    landscapeMade = title.made[ArtworkType.LANDSCAPE]?.let(::toStoredMade)
)

private fun toStored(picked: PickedArtwork): StoredPick = when (val pick = picked.pick) {
    is ArtworkPick.Tmdb -> StoredPick(KIND_TMDB, path = pick.path, language = pick.language, order = picked.savedOrder)
    is ArtworkPick.MetaHub -> StoredPick(KIND_METAHUB, id = pick.imdbId, order = picked.savedOrder)
    ArtworkPick.Own -> StoredPick(KIND_OWN, order = picked.savedOrder)
}

/** Null when no key, or neither a pick nor a made poster, passes the checks. */
private fun toPicked(stored: StoredTitle): PickedTitle? {
    val keys = stored.keys.filter(::isArtworkTitleKey).take(ArtworkPickStore.MAX_KEYS).toSet()
    val picks = buildMap {
        for ((type, pick) in listOf(
            ArtworkType.BACKDROP to stored.backdrop,
            ArtworkType.POSTER to stored.poster,
            ArtworkType.LANDSCAPE to stored.landscape,
            ArtworkType.LOGO to stored.logo
        )) {
            val checked = pick?.let { toPick(it, type) } ?: continue
            put(type, PickedArtwork(checked, checkedOrder(pick.order)))
        }
    }
    val made = buildMap {
        stored.posterMade?.let(::toMade)?.let { put(ArtworkType.POSTER, it) }
        stored.landscapeMade?.let(::toMade)?.let { put(ArtworkType.LANDSCAPE, it) }
    }
    return PickedTitle(keys, picks, made).takeUnless { keys.isEmpty() || it.isEmpty }
}

private fun toPick(stored: StoredPick, type: ArtworkType): ArtworkPick? = when (stored.kind) {
    KIND_TMDB -> stored.path?.let { ArtworkPick.tmdb(it, stored.language) }
    KIND_METAHUB -> stored.id?.takeIf { metaHubKind(type) != null }?.let(ArtworkPick::metaHub)
    KIND_OWN -> ArtworkPick.Own
    else -> null
}

/** Far past any real count of saves; an edited value beyond it reads as the oldest, so the next one cannot overflow. */
private const val MAX_ORDER = Long.MAX_VALUE / 2

internal fun checkedOrder(order: Long): Long = order.takeIf { it in 0..MAX_ORDER } ?: 0

private fun newestOrder(title: PickedTitle): Long =
    maxOf(title.picks.values.maxOfOrNull { it.savedOrder } ?: 0, title.made.values.maxOfOrNull { it.savedOrder } ?: 0)

/** [same] as one entry: the newest pick of each type, and of two made posters the one drawn, else the newest. */
private fun join(keys: Set<String>, same: List<PickedTitle>): PickedTitle = PickedTitle(
    // The title's own keys first, so the cap drops an older one.
    keys = (keys + same.flatMap { it.keys }).take(ArtworkPickStore.MAX_KEYS).toSet(),
    picks = ArtworkType.entries.mapNotNull { type ->
        same.mapNotNull { it.picks[type] }.maxByOrNull { it.savedOrder }?.let { type to it }
    }.toMap(),
    made = MADE_POSTER_TYPES.mapNotNull { type -> same.madeToKeep(type)?.let { type to it } }.toMap()
)

private fun PickedTitle.withMade(type: ArtworkType, poster: MadePoster, order: Long): PickedTitle =
    copy(made = made + (type to MadeArtwork(poster, inUse = true, savedOrder = order)))

private fun PickedTitle.withMadeOff(type: ArtworkType, order: Long? = null): PickedTitle =
    made[type]?.let { copy(made = made + (type to it.copy(inUse = false, savedOrder = order ?: it.savedOrder))) } ?: this
