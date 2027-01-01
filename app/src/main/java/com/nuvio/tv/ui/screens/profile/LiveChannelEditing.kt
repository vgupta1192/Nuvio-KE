package com.nuvio.tv.ui.screens.profile

import com.nuvio.tv.livetv.data.LiveChannelChoice
import com.nuvio.tv.livetv.data.LiveChannelLimit
import com.nuvio.tv.livetv.ui.LiveTvFilter
import java.text.Collator
import java.util.Locale

// The editor's changes to a profile's Live TV channel limit (Spec 220 D4, D10, D15).

/** What the editor opens on: an unreadable limit as Only chosen channels on with nothing chosen, as Live TV treats it. */
internal fun LiveChannelLimit.openingChoice(): LiveChannelChoice = when (this) {
    is LiveChannelLimit.Stored -> choice
    LiveChannelLimit.Unreadable -> LiveChannelChoice(limited = true)
}

/** Only chosen channels on or off; the picks stay. */
internal fun LiveChannelChoice.toggleLimited(): LiveChannelChoice = copy(limited = !limited)

/** Category [key] on or off; on also turns the limit on, else the pick would do nothing and the child keep every channel. */
internal fun LiveChannelChoice.toggleCategory(key: String): LiveChannelChoice =
    if (key in categories) copy(categories = categories - key) else copy(limited = true, categories = categories + key)

/** Channel [key]'s single tick on (which turns the limit on, as [toggleCategory]) or off; on keeps its [name]. */
internal fun LiveChannelChoice.toggleChannel(key: String, name: String): LiveChannelChoice =
    if (key in channels) {
        copy(channels = channels - key, names = names - key)
    } else {
        copy(limited = true, channels = channels + key, names = names + (key to name))
    }

internal val LiveChannelChoice.nothingPicked: Boolean get() = categories.isEmpty() && channels.isEmpty()

/** The first categories of the list, for a child's profile (mockup A2). */
private val FIRST_CATEGORIES = listOf("kids", "education", "animation", "family")

/** [keys] in the page's order: [FIRST_CATEGORIES], then by [label] A to Z in [locale]'s order, Other last. */
internal fun categoryOrder(keys: Collection<String>, locale: Locale, label: (String) -> String): List<String> {
    val collator = Collator.getInstance(locale)
    val labels = keys.associateWith(label)
    return keys.sortedWith(
        compareBy<String> { key ->
            when (val first = FIRST_CATEGORIES.indexOf(key)) {
                -1 -> if (key == LiveTvFilter.OTHER) FIRST_CATEGORIES.size + 1 else FIRST_CATEGORIES.size
                else -> first
            }
        }.thenBy(collator) { labels.getValue(it) }
    )
}

/** The channel limit an editor save writes: with [RatingLimitAccess.EDIT] always the draft's (as [ratingCapEditFor]), else none. */
internal fun liveChannelEditFor(access: RatingLimitAccess, choice: LiveChannelChoice): LiveChannelChoice? =
    choice.takeIf { access == RatingLimitAccess.EDIT }
