package com.nuvio.tv.core.artwork

/**
 * "Change artwork" in a title's hold-OK menu asks its Details page to open with the artwork panel up (Spec 211 S5).
 * One-shot and for one title, set at the press and taken by the next Details page to open, as `HeroBackdropState`'s
 * hand-off; the route stays as it is.
 */
object ArtworkPanelRequest {
    @Volatile
    private var title: Pair<String, String>? = null

    /** [id] and [type] as the Details route gets them. */
    fun askFor(id: String, type: String) {
        title = id to type
    }

    /** Whether the page of this title opens with the panel; always clears, so no later page finds an old request. */
    fun consumeForTitle(id: String, type: String): Boolean {
        val asked = title
        title = null
        return asked == (id to type)
    }
}
