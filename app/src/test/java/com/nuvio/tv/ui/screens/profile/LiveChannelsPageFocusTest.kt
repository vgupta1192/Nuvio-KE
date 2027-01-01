package com.nuvio.tv.ui.screens.profile

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.nuvio.tv.domain.contentfilter.ContentFilterSettings
import com.nuvio.tv.domain.contentfilter.FilterPack
import com.nuvio.tv.domain.model.UserProfile
import com.nuvio.tv.livetv.data.LiveChannelChoice
import com.nuvio.tv.livetv.data.LiveChannelLimit
import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.ui.LiveChannelCatalog
import com.nuvio.tv.livetv.ui.LiveTvModel
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.LocalLookLibrary
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 220 D4 stages A2 and A3: how the D-pad moves between the list and a category's channels, and what OK does. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class LiveChannelsPageFocusTest {

    @get:Rule
    val screen = ScreenHarness()

    private fun ch(name: String, group: String?) =
        Channel(key = "s#id:$name", sourceId = "s", name = name, groups = listOfNotNull(group), streams = emptyList())

    private fun catalogOf(channels: List<Channel>) =
        LiveChannelCatalog(LiveTvModel.lineup(channels, listOf("s"), null, emptySet()), metaLoaded = false)

    private val kidsAndToons = (1..4).map { ch("Kid $it", "Kids") } + (1..90).map { ch("Toon $it", "Animation") }
    private val full = catalogOf(kidsAndToons + ch("Odd", null))
    private var catalog by mutableStateOf(full)

    private var choice by mutableStateOf(LiveChannelChoice(limited = false))
    private lateinit var focus: FocusManager
    private lateinit var view: View
    private var closed = false

    private fun open(start: LiveChannelChoice, channels: LiveChannelCatalog = full) {
        choice = start
        catalog = channels
        show {
            LiveChannelsPage(
                crumbs = listOf("Profiles", "Zayn", "Live TV channels"), profileName = "Zayn", avatarColorHex = "#E8743B",
                avatarArt = null, catalog = catalog, choice = choice, unreadable = false,
                onEdit = { choice = it(choice) }, onDismiss = { closed = true }
            )
        }
    }

    private fun show(content: @Composable () -> Unit) = screen.show {
        focus = LocalFocusManager.current
        view = LocalView.current
        content()
    }

    private fun move(direction: FocusDirection, times: Int = 1) = repeat(times) {
        focus.moveFocus(direction)
        screen.settle()
    }

    private fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)

    private fun nodes(): List<SemanticsNode> =
        all((view as RootForTest).semanticsOwner.rootSemanticsNode)

    private fun focusedNode() = nodes().single { it.config.getOrNull(SemanticsProperties.Focused) == true }

    private fun texts(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    /** The focused row's name; a channel's row starts with its tile's initials ("TOO"). */
    private val focused: String get() = texts(focusedNode()).first { it != it.uppercase() }

    private fun shows(text: String) = nodes().any { text in texts(it) }

    private fun ok() {
        focusedNode().config[SemanticsActions.OnClick].action!!()
        screen.settle()
    }

    private fun back() {
        (view.context as ComponentActivity).onBackPressedDispatcher.onBackPressed()
        screen.settle()
    }

    /** Right enters the channels; Left and Back return to the category's row. */
    @Test
    fun `a category that is off gives up its channels one by one`() {
        open(LiveChannelChoice(limited = false))
        assertEquals("Only chosen channels", focused)
        assertTrue(shows("Off: Zayn sees every channel"))
        assertTrue(shows("95 channels · set on this TV only"))
        move(FocusDirection.Down)
        assertEquals("Single channels", focused)
        // Nothing ticked: nothing to enter.
        ok()
        move(FocusDirection.Right)
        assertEquals("Single channels", focused)

        move(FocusDirection.Down, 2)
        assertEquals("Animation", focused)
        move(FocusDirection.Right)
        assertEquals("Toon 1", focused)
        move(FocusDirection.Down)
        ok()
        assertEquals("Toon 2", focused)
        assertEquals(LiveChannelChoice(true, channels = setOf("s#id:Toon 2"), names = mapOf("s#id:Toon 2" to "Toon 2")), choice)
        assertTrue(shows("1 channel · set on this TV only"))
        move(FocusDirection.Right)
        assertEquals("Toon 2", focused)
        move(FocusDirection.Left)
        assertEquals("Animation", focused)
        move(FocusDirection.Right)
        back()
        assertEquals("Animation", focused)
        back()
        assertTrue(closed)
    }

    /** Right re-enters far down a long list, and a category that is on has nothing to enter. */
    @Test
    fun `a long list is re-entered where it was left, a category that is on is not entered`() {
        open(LiveChannelChoice(limited = true, categories = setOf("kids")))
        assertTrue(shows("On: Zayn sees the 4 chosen here"))
        move(FocusDirection.Down, 2)
        assertEquals("Kids", focused)
        assertTrue(shows("Zayn gets every channel in Kids, and any your sources add to it later."))
        move(FocusDirection.Right)
        assertEquals("Kids", focused)
        move(FocusDirection.Down)
        move(FocusDirection.Right)
        move(FocusDirection.Down, 40)
        assertEquals("Toon 41", focused)
        move(FocusDirection.Left)
        assertEquals("Animation", focused)
        move(FocusDirection.Right)
        assertEquals("Toon 41", focused)
        move(FocusDirection.Left)
        ok()
        assertEquals(setOf("kids", "animation"), choice.categories)
        assertEquals("Animation", focused)
    }

    /** An unticked single channel stays listed until its row is left; a gone one shows its saved name. */
    @Test
    fun `an unticked single channel stays listed until its row is left`() {
        open(
            LiveChannelChoice(
                true, channels = setOf("s#id:Odd", "s#id:gone"), names = mapOf("s#id:gone" to "Toon Town")
            )
        )
        move(FocusDirection.Down)
        assertTrue(shows("Odd, Toon Town"))
        ok()
        assertEquals("Odd", focused)
        move(FocusDirection.Down)
        assertEquals("Toon Town", focused)
        ok()
        assertEquals(setOf("s#id:Odd"), choice.channels)
        assertEquals("Toon Town", focused)
        // The last tick gone too: the row still leads back in to put it back.
        move(FocusDirection.Up)
        ok()
        assertTrue(choice.channels.isEmpty())
        move(FocusDirection.Left)
        assertEquals("Single channels", focused)
        move(FocusDirection.Right)
        assertEquals("Odd", focused)
        ok()
        assertEquals(setOf("s#id:Odd"), choice.channels)
        move(FocusDirection.Left)
        move(FocusDirection.Up)
        move(FocusDirection.Down)
        assertEquals("Single channels", focused)
        assertTrue(!shows("Toon Town"))
    }

    /** Down never leaves the list's last row for a channel beside it; what goes under focus hands it to its row, or to the first one. */
    @Test
    fun `the list keeps focus at its end and through a changing catalog`() {
        open(LiveChannelChoice(limited = true), catalogOf(kidsAndToons))
        move(FocusDirection.Down, 3)
        assertEquals("Animation", focused)
        move(FocusDirection.Down)
        assertEquals("Animation", focused)

        move(FocusDirection.Right)
        move(FocusDirection.Down, 2)
        assertEquals("Toon 3", focused)
        catalog = catalogOf(kidsAndToons.filter { it.name != "Toon 3" })
        screen.settle()
        assertEquals("Animation", focused)

        move(FocusDirection.Right)
        catalog = catalogOf((1..4).map { ch("Kid $it", "Kids") })
        screen.settle()
        assertEquals("Only chosen channels", focused)
    }

    /** iptv-org's data landing: many new categories above the row push it out of view; focus and Back still find it. */
    @Test
    fun `a row pushed out of view by new categories is still returned to`() {
        val late = (10..39).map { ch("Late $it", "Area $it") }
        fun landed(vararg other: String) = catalogOf(kidsAndToons + late + other.map { ch(it, null) })
        open(LiveChannelChoice(limited = true), catalogOf(kidsAndToons + listOf("Odd", "Plain", "Quiet").map { ch(it, null) }))
        move(FocusDirection.Down, 4)
        assertEquals("Other", focused)
        move(FocusDirection.Right)
        assertEquals("Odd", focused)
        catalog = landed("Plain", "Quiet")
        screen.settle()
        assertEquals("Other", focused)

        catalog = catalogOf(kidsAndToons + listOf("Plain", "Quiet").map { ch(it, null) })
        screen.settle()
        assertEquals("Other", focused)
        move(FocusDirection.Right)
        assertEquals("Plain", focused)
        catalog = landed("Plain", "Quiet")
        screen.settle()
        assertEquals("Plain", focused)
        back()
        assertEquals("Other", focused)
    }

    /** The first row is out of view when the category under focus goes, from its row and from its pane. */
    @Test
    fun `a category gone from a scrolled list gives focus to the first row`() {
        val long = kidsAndToons + (10..39).map { ch("Late $it", "Area $it") }
        for (inPane in listOf(false, true)) {
            if (inPane) {
                catalog = catalogOf(long)
                screen.settle()
            } else {
                open(LiveChannelChoice(limited = true), catalogOf(long))
            }
            move(FocusDirection.Down, 33)
            assertEquals("Area 39", focused)
            if (inPane) {
                move(FocusDirection.Right)
                assertEquals("Late 39", focused)
            }
            catalog = catalogOf(long.dropLast(1))
            screen.settle()
            assertEquals("Only chosen channels", focused)
        }
    }

    /** The editor's row: OK waits for the home's channels, leaving it meanwhile drops the request, Back returns to it. */
    @Test
    fun `the page opens over the editor once the channels are read`() {
        val library = LocalLookLibrary(emptyList())
        val draft = ProfileEditorDraft.edit(
            profile = UserProfile(id = 2, name = "Zayn", avatarColorHex = "#E8743B"), liveTvEnabled = true, ratingCap = null,
            look = null, sets = library.sets, contentFilters = ContentFilterSettings(), liveChannels = LiveChannelLimit.None
        )
        val channels = MutableStateFlow<LiveChannelCatalog?>(null)
        show {
            ProfileEditor(
                draft = draft, avatarCatalog = emptyList(), profileBackgroundCatalog = emptyList(), catalogImageUrl = { null },
                background = { _, _ -> }, liveTvEditable = true, ratingLimitAccess = RatingLimitAccess.EDIT, openProfiles = emptyList(),
                contentFilterAccess = ContentFilterAccess.EDIT, builtInPacks = listOf(FilterPack("anime")), tagSearch = null,
                liveChannelCatalog = channels, filterPreview = null, onDismiss = {}, onSubmit = {}, library = library,
                photoUserNames = { emptyList() }, onRemovePhoto = {}, onAddFromPhone = {}
            )
        }
        val row = "Live TV channels"
        focusOn(row)
        ok()
        assertEquals(row, focused)
        move(FocusDirection.Down)
        channels.value = full
        screen.settle()
        assertTrue(!shows("Only chosen channels"))

        channels.value = null
        focusOn(row)
        ok()
        channels.value = full
        screen.settle()
        assertEquals("Only chosen channels", focused)
        ok()
        assertTrue(draft.liveChannels.limited)
        back()
        assertEquals(row, focused)
        assertTrue(!shows("Only chosen channels"))
    }

    private fun focusOn(text: String) {
        nodes().single { text in texts(it) && SemanticsActions.RequestFocus in it.config }
            .config[SemanticsActions.RequestFocus].action!!()
        screen.settle()
        assertEquals(text, focused)
    }
}
