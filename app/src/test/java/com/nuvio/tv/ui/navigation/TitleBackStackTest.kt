package com.nuvio.tv.ui.navigation

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.createGraph
import com.nuvio.tv.ui.runComposition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Spec 217 L12-01, L12-05: with two titles on the stack, each way back finds its own title. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TitleBackStackTest {

    private fun withStack(vararg routes: String, check: (NavHostController) -> Unit) {
        lateinit var nav: NavHostController
        runComposition({
            CompositionLocalProvider(LocalContext provides RuntimeEnvironment.getApplication()) {
                nav = rememberNavController()
            }
        }) {
            settle()
            nav.setViewModelStore(ViewModelStore()) // an entry's saved state needs one
            nav.graph = nav.createGraph(startDestination = Screen.Home.route) {
                composable(Screen.Home.route) {}
                composable(Screen.Detail.route) {}
                composable(Screen.Stream.route) {}
                composable(Screen.Player.route) {}
            }
            routes.forEach { nav.navigate(it) }
            check(nav)
        }
    }

    private fun detail(id: String, type: String = "series") = Screen.Detail.createRoute(itemId = id, itemType = type)
    private fun sources(id: String) =
        Screen.Stream.createRoute(videoId = "$id:1:1", contentType = "series", title = id, contentId = id)
    private fun player(id: String) =
        Screen.Player.createRoute(streamUrl = "https://x.example/$id", title = id, contentId = id, contentType = "series", videoId = "$id:1:1")

    private fun NavHostController.top() = checkNotNull(currentBackStackEntry)
    private fun NavHostController.titles() = currentBackStack.value.mapNotNull { it.arguments?.getString("itemId") }

    private fun NavHostController.returnFromPlayer(id: String) = returnToDetailFromPlayer(
        contentId = id, contentType = "series", focusSeason = 2, focusEpisode = 3, returnToHomeOnBack = true, heroBackdropUrl = null
    )

    @Test
    fun `another title's Details is not this title's`() = withStack(detail("X"), sources("Y")) { nav ->
        assertNull(nav.detailEntryOf("Y", "series"))
        assertNull(nav.detailEntryOf("X", "movie"))
        assertEquals("X", nav.detailEntryOf("X", "series")?.arguments?.getString("itemId"))
    }

    @Test
    fun `a Details opened under a tmdb id is found by the content it opened`() = withStack(detail("tmdb:1399", "tv")) { nav ->
        assertNull(nav.detailEntryOf("tt0944947", "series"))
        nav.top().markOpenedContent("series", "tt0944947")
        assertEquals("tmdb:1399", nav.detailEntryOf("tt0944947", "series")?.arguments?.getString("itemId"))
    }

    @Test
    fun `the way back pops past another title's Details`() = withStack(detail("Y"), detail("X"), player("Y")) { nav ->
        nav.returnFromPlayer("Y")
        assertEquals(listOf("Y"), nav.titles())
        assertEquals(3, nav.top().savedStateHandle.get<Int>(RETURN_FOCUS_EPISODE_KEY))
    }

    @Test
    fun `with no Details of its own a title gets a new one above the other's`() = withStack(detail("X"), player("Y")) { nav ->
        val other = nav.currentBackStack.value.first { it.arguments?.getString("itemId") == "X" }
        nav.returnFromPlayer("Y")
        assertEquals(listOf("X", "Y"), nav.titles())
        assertNotEquals(other.id, nav.top().id)
        assertNull(other.savedStateHandle.get<Int>(RETURN_FOCUS_EPISODE_KEY))
    }

    @Test
    fun `the player goes back to its own source list only`() =
        withStack(detail("X"), sources("X"), player("X"), player("Y")) { nav ->
            assertFalse(nav.popBackToSourcesOf(nav.top().arguments))
            assertEquals("Y", nav.top().arguments?.getString("contentId"))
            nav.popBackStack()
            assertTrue(nav.popBackToSourcesOf(nav.top().arguments))
            assertEquals(Screen.Stream.route, nav.top().destination.route)
        }

    @Test
    fun `a source list opened without a content id is found by its video id`() {
        val route = Screen.Stream.createRoute(videoId = "tt1:1:1", contentType = "series", title = "t")
        withStack(route, player("tt1")) { nav ->
            assertTrue(nav.popBackToSourcesOf(nav.top().arguments))
            assertEquals(Screen.Stream.route, nav.top().destination.route)
        }
    }

    @Test
    fun `a movie started from the launcher never leaves for another title`() {
        withStack(detail("X"), sources("Y")) { nav ->
            nav.leaveTitle("Y", "movie", returnToHomeOnBack = true)
            assertEquals(Screen.Home.route, nav.top().destination.route)
        }
        withStack(detail("Y", "movie"), detail("X"), player("Y")) { nav ->
            nav.leaveTitle("Y", "movie", returnToHomeOnBack = true)
            assertEquals(listOf("Y"), nav.titles())
        }
    }

    @Test
    fun `a movie opened from Details leaves for the screen below`() = withStack(detail("Y", "movie"), sources("Y")) { nav ->
        nav.leaveTitle("Y", "movie", returnToHomeOnBack = false)
        assertEquals(Screen.Detail.route, nav.top().destination.route)
    }

    @Test
    fun `another episode's source list is not the player's own`() = withStack(
        sources("Y"),
        Screen.Player.createRoute(streamUrl = "https://x.example/2", title = "Y", contentId = "Y", contentType = "series", videoId = "Y:1:2")
    ) { nav ->
        assertFalse(nav.popBackToSourcesOf(nav.top().arguments))
    }

    @Test
    fun `a second press on the screen already left opens nothing`() = withStack(detail("X")) { nav ->
        val from = nav.top()
        nav.navigateFrom(from, sources("X"))
        nav.navigateFrom(from, sources("X"))
        assertEquals(1, nav.currentBackStack.value.count { it.destination.route == Screen.Stream.route })
    }
}
