package com.nuvio.tv.ui.screens

import android.app.Application
import android.view.KeyEvent
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.nuvio.tv.R
import com.nuvio.tv.core.player.PlayerEvent
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.SubtitleBoxCorners
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.PanelActionRow
import com.nuvio.tv.ui.screens.player.SubtitleCornersRow
import com.nuvio.tv.ui.screens.settings.SettingsSwitchRow
import com.nuvio.tv.ui.screens.settings.SubtitleBoxCornersRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Spec 213: the corners row in Settings and in the player, live and dimmed, with D-pad keys. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class SubtitleCornersRowsTest {

    @get:Rule
    val screen = ScreenHarness()

    private val first = FocusRequester()
    private var settings by mutableStateOf(PlayerSettings())
    private var resetPresses = 0

    private fun style(background: Int = BLACK) = SubtitleStyleSettings(backgroundColor = background)

    private fun showSettingsRow(shown: PlayerSettings) {
        settings = shown
        screen.show {
            // The outer box takes the screen: a root's own width gives way to the window's.
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.width(628.dp)) {
                    SettingsSwitchRow("Above", checked = false, onCheckedChange = {}, modifier = Modifier.focusRequester(first))
                    SubtitleBoxCornersRow(settings) {
                        settings = settings.copy(subtitleStyle = settings.subtitleStyle.copy(boxCorners = it))
                    }
                }
            }
        }
        first.requestFocus()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
    }

    @Test
    fun `in Settings, Left and Right move between the three choices`() {
        showSettingsRow(PlayerSettings(subtitleStyle = style()))
        assertNotNull(screen.boundsOf("Rounds the box behind subtitles. Not with Libmpv, or on image (PGS) and ASS subtitles"))
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 3)
        assertEquals(SubtitleBoxCorners.ROUND, settings.subtitleStyle.boxCorners)
        screen.press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(SubtitleBoxCorners.SLIGHT, settings.subtitleStyle.boxCorners)
    }

    @Test
    fun `in Settings, a dimmed row says why and changes nothing`() {
        showSettingsRow(PlayerSettings(subtitleStyle = style(background = 0)))
        assertNotNull(screen.boundsOf("Needs a Background colour"))
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(SubtitleBoxCorners.SHARP, settings.subtitleStyle.boxCorners)
        settings = PlayerSettings(internalPlayerEngine = InternalPlayerEngine.MVP_PLAYER, subtitleStyle = style())
        screen.settle()
        assertNotNull(screen.boundsOf("Not with Libmpv: it can't round corners"))
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(SubtitleBoxCorners.SHARP, settings.subtitleStyle.boxCorners)
    }

    private fun showPlayerRow(
        background: Int = BLACK,
        styleEnabled: Boolean = true,
        ownSsa: Boolean = false,
        mpv: Boolean = false
    ): List<PlayerEvent> {
        val events = mutableListOf<PlayerEvent>()
        screen.show {
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.width(PANEL_WIDTH.dp)) {
                    PanelActionRow("Above", onClick = {}, modifier = Modifier.focusRequester(first))
                    SubtitleCornersRow(style(background), styleEnabled, isOwnSsaStyle = ownSsa, isUsingMpv = mpv, onEvent = { events += it })
                    PanelActionRow("Below", onClick = { resetPresses++ })
                }
            }
        }
        first.requestFocus()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        return events
    }

    @Test
    fun `in the player, OK picks a choice`() {
        val events = showPlayerRow()
        // Down lands on the chip nearest the panel's middle, Round.
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        screen.press(KeyEvent.KEYCODE_DPAD_LEFT)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(SubtitleBoxCorners.ROUND, SubtitleBoxCorners.SLIGHT).map(PlayerEvent::OnSetSubtitleBoxCorners), events)
        REASONS.forEach { assertNull(it, screen.boundsOf(it)) }
    }

    @Test
    fun `in the player, no background dims the row and focus passes it`() = assertPassedOver(REASONS[0]) { showPlayerRow(background = 0) }

    @Test
    fun `in the player, mpv dims the row and its reason comes first`() =
        assertPassedOver(REASONS[1]) { showPlayerRow(background = 0, mpv = true) }

    @Test
    fun `in the player, an ASS file's own style dims the row`() = assertPassedOver(REASONS[2]) { showPlayerRow(ownSsa = true) }

    @Test
    fun `in the player, an ASS file libass draws dims the row without a line`() =
        assertPassedOver(reason = null) { showPlayerRow(styleEnabled = false) }

    private fun assertPassedOver(reason: String?, show: () -> List<PlayerEvent>) {
        val events = show()
        assertEquals(listOfNotNull(reason), REASONS.filter { screen.boundsOf(it) != null })
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals("focus is on the row below", 1, resetPresses)
        assertEquals(emptyList<PlayerEvent>(), events)
    }

    /** The chips do not wrap or scroll: one that does not fit is cut. */
    @Test
    fun `in the player, the three choices fit the panel in every language`() {
        val translated = File("src/main/res").list().orEmpty()
            .filter { it.startsWith("values-") && File("src/main/res/$it/strings.xml").exists() }
            .map { it.removePrefix("values-") }
        assertTrue("$translated", translated.size >= 45)
        val cut = mutableListOf<String>()
        for (locale in listOf("en") + translated.sorted()) {
            RuntimeEnvironment.setQualifiers("$locale-$SCREEN_QUALIFIERS")
            // A harness shows one screen, so each language gets its own.
            val screen = ScreenHarness()
            screen.apply(object : Statement() {
                override fun evaluate() {
                    val (inPanel, withRoom) = chipWidths(screen)
                    if (inPanel != withRoom) cut += "$locale $inPanel, needs $withRoom"
                }
            }, Description.EMPTY).evaluate()
        }
        assertEquals(emptyList<String>(), cut)
    }

    /** The three labels' widths in a row as wide as the panel, then in one with room to spare. */
    private fun chipWidths(screen: ScreenHarness): Pair<List<Int>, List<Int>> {
        lateinit var view: View
        screen.show {
            view = LocalView.current
            Row(Modifier.fillMaxSize()) {
                listOf(PANEL_WIDTH, 600).forEach {
                    Column(Modifier.width(it.dp)) {
                        SubtitleCornersRow(style(), styleEnabled = true, isOwnSsaStyle = false, isUsingMpv = false, onEvent = {})
                    }
                }
            }
        }
        val nodes = (view as RootForTest).semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
        val widths = listOf(R.string.sub_corners_sharp, R.string.sub_corners_slight, R.string.sub_corners_round).map { id ->
            val label = view.context.getString(id)
            nodes.filter { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true }
                .sortedBy { it.positionInRoot.x }
                .map { it.size.width }
                .also { assertEquals(label, 2, it.size) }
        }
        val rows = widths.map { it[0] } to widths.map { it[1] }
        // Right to left, the panel's row is the one on the right.
        return if (view.layoutDirection == View.LAYOUT_DIRECTION_RTL) rows.second to rows.first else rows
    }

    private companion object {
        const val PANEL_WIDTH = 296
        const val BLACK = 0xBF000000.toInt()
        val REASONS = listOf("Needs a background colour.", "Libmpv can't round corners.", "No background box on ASS subtitles.")
    }
}
