package com.nuvio.tv.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.withFrameNanos

/**
 * Requests focus on this [FocusRequester] after waiting `frames` composition
 * frames, retrying up to 4 times (one frame between attempts).
 *
 * The single home for the frame-anchored focus-restore idiom (G6, 2026-08-30):
 * use it instead of a hand-rolled `repeat(N) { withFrameNanos { } }` +
 * `requestFocus()`. The retry covers a target that composes a frame late.
 */
suspend fun FocusRequester.requestFocusAfterFrames(frames: Int = 2): Boolean {
    repeat(frames.coerceAtLeast(0)) {
        withFrameNanos { }
    }
    repeat(4) { attempt ->
        val requested = runCatching { requestFocus() }.getOrDefault(false)
        if (requested) return true
        if (attempt < 3) {
            withFrameNanos { }
        }
    }
    return false
}

/**
 * The `focusRestorer(fallback)` target of a lazy list, computed by [target] inside a
 * `derivedStateOf` (Spec 181 P101). [target] reads scroll state (`layoutInfo.visibleItemsInfo`,
 * the remembered row or item); read straight in composition, every scroll frame recomposed the
 * list. Here the caller recomposes only when the resolved requester changes, and the restorer
 * still gets the same requester it would have computed in composition (focusRestorer's
 * lambda overload runs its lambda at once in Compose UI 1.12.1, so it cannot defer the read).
 */
@Composable
fun rememberFocusRestorerTarget(target: () -> FocusRequester): FocusRequester {
    val latestTarget = rememberUpdatedState(target)
    return remember { derivedStateOf { latestTarget.value() } }.value
}
