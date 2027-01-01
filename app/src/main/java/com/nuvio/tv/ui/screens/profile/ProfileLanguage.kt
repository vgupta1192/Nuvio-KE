package com.nuvio.tv.ui.screens.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.nuvio.tv.LocaleCache

/**
 * Whether the activity draws in the language wanted here (Spec 222 X3-05): this TV's while Who's watching shows, else
 * the entered profile's own, or this TV's when it has none. When it does not, [redraw] runs once and the caller stays
 * blank until the new activity composes.
 *
 * Decided once per entry, like `rememberProfileNavController`: a tag that arrives by sync, or an active id that changes
 * under the open screens, waits for the next entry instead of redrawing the screen in use. [profileId] null = not
 * known yet. Tags are [LocaleCache.localeTag]'s, "" for the system's language.
 */
@Composable
internal fun languageSettled(
    whosWatching: Boolean,
    profileId: Int?,
    drawnTag: String,
    tvTag: () -> String,
    profileTag: suspend (Int) -> String?,
    redraw: suspend (profileId: Int?) -> Unit
): Boolean {
    var wanted by remember(whosWatching) { mutableStateOf(if (whosWatching) tvTag() else null) }
    LaunchedEffect(whosWatching, profileId) {
        if (wanted == null && profileId != null) wanted = profileTag(profileId) ?: tvTag()
    }
    LaunchedEffect(whosWatching, wanted) {
        val tag = wanted ?: return@LaunchedEffect
        LocaleCache.localeTag = tag
        if (tag != drawnTag) redraw(profileId.takeUnless { whosWatching })
    }
    return wanted == drawnTag
}

/**
 * The automatic start on the last profile, once per session: [onStart] when [due] and no profile was entered yet.
 * Saveable, since leaving a profile with its own language recreates the activity: Who's watching, asked for with
 * Switch profile, must not be answered by a second automatic start there.
 */
@Composable
internal fun StartOnLastProfile(due: Boolean, selected: Boolean, onStart: () -> Unit) {
    var entered by rememberSaveable { mutableStateOf(selected) }
    if (selected && !entered) SideEffect { entered = true }
    val latestOnStart by rememberUpdatedState(onStart)
    LaunchedEffect(due) {
        if (due && !entered) latestOnStart()
    }
}
