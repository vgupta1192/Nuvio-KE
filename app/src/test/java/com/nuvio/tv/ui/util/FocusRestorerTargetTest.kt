package com.nuvio.tv.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.FocusRequester
import com.nuvio.tv.ui.runComposition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Spec 181 P101: a lazy list's focusRestorer target read in composition recomposed the list on
 * every scroll frame; [rememberFocusRestorerTarget] recomposes its caller only when the resolved
 * requester changes. `visible` stands in for `layoutInfo.visibleItemsInfo`.
 */
class FocusRestorerTargetTest {

    private val first = FocusRequester()
    private val other = FocusRequester()

    private class Probe {
        var compositions = 0
        var resolved: FocusRequester? = null
    }

    @Composable
    private fun DerivedReader(visible: State<List<Int>>, preferred: FocusRequester, probe: Probe) {
        probe.compositions++
        probe.resolved = rememberFocusRestorerTarget {
            if (0 in visible.value) preferred else FocusRequester.Default
        }
    }

    @Composable
    private fun DirectReader(visible: State<List<Int>>, probe: Probe) {
        probe.compositions++
        probe.resolved = if (0 in visible.value) first else FocusRequester.Default
    }

    @Test
    fun `scroll frames that keep the same target do not recompose the caller`() {
        val visible = mutableStateOf(listOf(0, 1, 2))
        val probe = Probe()
        runComposition({ DerivedReader(visible, first, probe) }) {
            settle()
            val base = probe.compositions
            assertSame(first, probe.resolved)

            visible.value = listOf(0, 1, 2, 3)
            settle()
            visible.value = listOf(0, 1, 3)
            settle()
            assertEquals(base, probe.compositions)

            visible.value = listOf(4, 5)
            settle()
            assertEquals(base + 1, probe.compositions)
            assertSame(FocusRequester.Default, probe.resolved)
        }
    }

    @Test
    fun `the old in-composition read recomposed on every scroll frame`() {
        val visible = mutableStateOf(listOf(0, 1, 2))
        val probe = Probe()
        runComposition({ DirectReader(visible, probe) }) {
            settle()
            val base = probe.compositions
            visible.value = listOf(0, 1, 2, 3)
            settle()
            visible.value = listOf(0, 1, 3)
            settle()
            assertEquals(base + 2, probe.compositions)
        }
    }

    @Test
    fun `a new captured value from the caller is used at once`() {
        val visible = mutableStateOf(listOf(0, 1))
        val preferred = mutableStateOf(first)
        val probe = Probe()
        runComposition({ DerivedReader(visible, preferred.value, probe) }) {
            preferred.value = other
            settle()
            assertSame(other, probe.resolved)
        }
    }
}
