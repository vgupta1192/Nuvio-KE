package com.nuvio.tv.ui.screens.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController

/**
 * Whose screens the back stack holds (Spec 202 L9-01). Android keeps the saved stack until the main
 * UI asks for it, and after a kill that is after Who's watching: without an owner, the profile picked
 * there gets the screens of the one that was using the app, a Sources list its limit blocks included.
 *
 * Remember it with [Saver] above the picker, so it outlives the main UI: [epoch] only ever grows, and a
 * stack left behind under an old one is never restored, whoever is picked later.
 */
internal class ProfileScreensOwner(private var profileId: Int? = null, private var epoch: Int = 0) {

    /** [id]'s screens are about to show: the same epoch for the owner, a new one for anyone else. */
    fun enter(id: Int): Int {
        if (profileId != null && profileId != id) epoch++
        profileId = id
        return epoch
    }

    /** The open screens go on under [id]: unless it is the owner's, they are nobody's and are never restored. */
    fun continueAs(id: Int) {
        if (profileId != id) profileId = NOBODY
    }

    companion object {
        /** No profile has this id. Not null, which is "nobody entered yet" and keeps the epoch. */
        private const val NOBODY = 0

        val Saver: Saver<ProfileScreensOwner, Any> = listSaver(
            save = { listOf(it.profileId, it.epoch) },
            restore = { (profileId, epoch) -> ProfileScreensOwner(profileId, epoch ?: 0) }
        )
    }
}

/**
 * The main UI's controller: [profileId]'s own restored back stack, or a fresh one when another profile left it.
 * Decided once per entry (Who's watching removes the main UI, so each pick is one). An id that changes under
 * the open screens is a sign-out's wipe or a removed profile: swapping the controller there would drop the
 * screen in use and cancel its work, a server switch included, so the screens stay and only lose their owner.
 */
@Composable
internal fun rememberProfileNavController(owner: ProfileScreensOwner, profileId: Int): NavHostController {
    val epoch = remember(owner) { owner.enter(profileId) }
    SideEffect { owner.continueAs(profileId) }
    return key(epoch) { rememberNavController() }
}
