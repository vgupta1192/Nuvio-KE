package com.nuvio.tv.ui

import android.app.Application
import android.view.View
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What [ScreenHarness] leaves behind: nothing, or the suite's one JVM keeps every screen (Spec 212). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class ScreenHarnessTest {

    private val gone = mutableListOf<String>()
    private val views = mutableSetOf<View>()

    @Test
    fun `a screen with a dialog and a popup open is let go, and its recomposer ends`() {
        val before = Recomposer.runningRecomposers.value.size
        run { screen ->
            screen.show {
                Part("page")
                Dialog(onDismissRequest = {}) { Part("dialog") }
                Popup { Part("popup") }
            }
            assertEquals(before + 1, Recomposer.runningRecomposers.value.size)
            assertTrue(listOf("page", "dialog", "popup").all(screen::shows))
            assertEquals(listOf(true, true, true), views.map { it.isAttachedToWindow })
        }
        assertEquals(setOf("page", "dialog", "popup"), gone.toSet())
        assertEquals(listOf(false, false, false), views.map { it.isAttachedToWindow })
        assertEquals(before, Recomposer.runningRecomposers.value.size)
    }

    @Test
    fun `a test that fails before its screen shows reports only its own failure`() {
        val own = AssertionError("the test's own")
        assertSame(own, runCatching { run { throw own } }.exceptionOrNull())
    }

    @Test
    fun `an error while the screen is let go stands after the test's own failure, and the recomposer still ends`() {
        val before = Recomposer.runningRecomposers.value.size
        val own = AssertionError("the test's own")
        val both = runCatching {
            run { screen ->
                screen.show { DisposableEffect(Unit) { onDispose { error("while letting go") } } }
                throw own
            }
        }.exceptionOrNull() as MultipleFailureException
        assertSame(own, both.failures.first())
        assertEquals("while letting go", both.failures[1].message)
        assertEquals(before, Recomposer.runningRecomposers.value.size)
    }

    @Composable
    private fun Part(name: String) {
        BasicText(name)
        views += LocalView.current
        DisposableEffect(Unit) { onDispose { gone += name } }
    }

    private fun run(test: (ScreenHarness) -> Unit) {
        val screen = ScreenHarness()
        screen.apply(object : Statement() {
            override fun evaluate() = test(screen)
        }, Description.EMPTY).evaluate()
    }
}
