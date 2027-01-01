package com.nuvio.tv.ui.screens.settings.backup

import android.app.Application
import android.view.KeyEvent
import android.view.View
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.nuvio.tv.R
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.NuvioScrollDefaults
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Spec 220 D14 Q3: the Backup page's Safety copy note takes no focus, so it must come clear of the bottom fade when the
 * last row takes it, in the longest translations too.
 */
@OptIn(ExperimentalFoundationApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class BackupNoteScrollTest {

    @Test
    fun `the whole note is above the fade once the last row has focus`() {
        val bottoms = LinkedHashMap<String, Float>()
        val translated = File("src/main/res").list().orEmpty()
            .filter { it.startsWith("values-") && File("src/main/res/$it/strings.xml").exists() }
            .map { it.removePrefix("values-") }
        assertTrue("$translated", translated.size >= 45)
        for (locale in listOf("en") + translated.sorted()) {
            RuntimeEnvironment.setQualifiers("$locale-$SCREEN_QUALIFIERS")
            // A harness shows one screen, so each language gets its own.
            val screen = ScreenHarness()
            screen.apply(object : Statement() {
                override fun evaluate() {
                    bottoms[locale] = noteBottom(screen)
                }
            }, Description.EMPTY).evaluate()
        }
        assertTrue("the note ends at $bottoms", bottoms.values.all { it <= PANE_HEIGHT - FADE + 1 })
    }

    /** The note text's bottom, in px (1 dp = 1 px), with "Restore from your phone" focused. */
    private fun noteBottom(screen: ScreenHarness): Float {
        val viewModel = mockk<BackupViewModel>(relaxed = true) {
            every { pane } returns MutableStateFlow(BackupPaneState())
            every { panel } returns MutableStateFlow(BackupPanel.None)
            every { message } returns MutableStateFlow(null)
        }
        val first = FocusRequester()
        lateinit var view: View
        screen.show {
            view = LocalView.current
            CompositionLocalProvider(LocalBringIntoViewSpec provides NuvioScrollDefaults.smoothScrollSpec) {
                // The outer box takes the screen: a root's own width and height give way to the window's exact size.
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.width(628.dp).height(PANE_HEIGHT.dp)) { BackupSettingsContent(first, viewModel) }
                }
            }
        }
        first.requestFocus()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 3)
        val lastRow = view.context.getString(R.string.backup_restore_phone)
        val focused = all((view as RootForTest).semanticsOwner.rootSemanticsNode)
            .single { it.config.getOrNull(SemanticsProperties.Focused) == true }
        assertEquals(lastRow, focused.config[SemanticsProperties.Text].first().text)
        val title = view.context.getString(R.string.backup_safety_title)
        return all((view as RootForTest).semanticsOwner.unmergedRootSemanticsNode)
            .first { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.startsWith(title) } == true }
            .let { it.positionInRoot.y + it.size.height }
    }

    private fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)

    private companion object {
        /** Settings' pane on a 540 dp high screen, below the top bar (72 dp) and its inset (12 dp). */
        const val PANE_HEIGHT = 456
        const val FADE = 64
    }
}
