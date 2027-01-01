package com.nuvio.tv.ui.screens.profile

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import com.nuvio.tv.ui.runComposition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Spec 202 L9-01: the back stack Android saved belongs to the profile that left it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProfileScreensOwnerTest {

    /** One process as MainActivity composes it: the owner above Who's watching, the controller below. */
    private inner class Process(private val saved: Map<String, List<Any?>>?) {
        private var entered by mutableStateOf<Int?>(null)
        private var controller: NavHostController? = null

        /**
         * Picks each of [picks] in turn (Who's watching shows before each); [leave] runs on the last one's
         * screens, then the active id changes under them to each of [inPlace] (a sign-out, a removed profile).
         */
        fun run(
            vararg picks: Int,
            inPlace: List<Int> = emptyList(),
            leave: (NavHostController) -> Unit = {}
        ): Pair<List<String?>, Map<String, List<Any?>>> {
            val landed = mutableListOf<String?>()
            val registry = SaveableStateRegistry(saved) { true }
            var bundle = emptyMap<String, List<Any?>>()
            runComposition({
                CompositionLocalProvider(
                    LocalContext provides RuntimeEnvironment.getApplication(),
                    LocalSaveableStateRegistry provides registry
                ) {
                    val owner = rememberSaveable(saver = ProfileScreensOwner.Saver) { ProfileScreensOwner() }
                    entered?.let { controller = rememberProfileNavController(owner, it) }
                }
            }) {
                picks.forEach { id ->
                    entered = null
                    settle()
                    entered = id
                    settle()
                    val nav = checkNotNull(controller)
                    nav.graph = nav.createGraph(startDestination = HOME) {
                        composable(HOME) {}
                        composable(SOURCES) {}
                    }
                    landed += nav.currentDestination?.route
                }
                val open = checkNotNull(controller)
                leave(open)
                inPlace.forEach { id ->
                    entered = id
                    settle()
                    assertSame("the open screens keep their controller", open, controller)
                }
                bundle = registry.performSave()
            }
            return landed to bundle
        }
    }

    private fun killedOnSources(profileId: Int): Map<String, List<Any?>> =
        Process(saved = null).run(profileId) { it.navigate(SOURCES) }.second

    @Test
    fun `another profile picked after a kill starts on its own Home`() {
        assertEquals(listOf(HOME), Process(killedOnSources(PARENT)).run(KID).first)
    }

    @Test
    fun `the same profile picked after a kill gets its screens back`() {
        assertEquals(listOf(SOURCES), Process(killedOnSources(PARENT)).run(PARENT).first)
    }

    @Test
    fun `a stack left behind never comes back for a later pick, its own profile's included`() {
        assertEquals(listOf(HOME, HOME, HOME), Process(killedOnSources(PARENT)).run(KID, OTHER_KID, PARENT).first)
    }

    @Test
    fun `a stack left behind stays gone after a second kill`() {
        val (_, secondKill) = Process(killedOnSources(PARENT)).run(KID)
        assertEquals(listOf(HOME), Process(secondKill).run(OTHER_KID).first)
        assertEquals(listOf(HOME), Process(secondKill).run(PARENT).first)
    }

    @Test
    fun `an id that changes under the open screens keeps them, and no pick after a kill gets them back`() {
        listOf(listOf(PARENT), listOf(PARENT, KID)).forEach { inPlace ->
            val (_, killed) = Process(saved = null).run(KID, inPlace = inPlace) { it.navigate(SOURCES) }
            listOf(KID, PARENT, OTHER_KID).forEach { pick ->
                assertEquals("$inPlace, then $pick", listOf(HOME), Process(killed).run(pick).first)
            }
        }
    }

    private companion object {
        const val PARENT = 1
        const val KID = 2
        const val OTHER_KID = 3
        const val HOME = "home"
        const val SOURCES = "sources"
    }
}
