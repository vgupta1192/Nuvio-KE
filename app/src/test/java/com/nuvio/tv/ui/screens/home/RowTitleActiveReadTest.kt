package com.nuvio.tv.ui.screens.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import com.nuvio.tv.ui.runComposition
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Spec 181 P105 check: MarqueeRowSection passes `active = { isActive }` where `isActive` is a local
 * delegated `derivedStateOf`. The lambda captures the delegate and reads it only when the title
 * calls it, so a row move recomposes the title, never the section (this test pins that shape).
 */
class RowTitleActiveReadTest {

    private class Counts {
        var section = 0
        var title = 0
    }

    @Composable
    private fun Section(rowIndex: Int, activeRowIndex: State<Int>, counts: Counts) {
        counts.section++
        val isActive by remember(rowIndex) { derivedStateOf { rowIndex == activeRowIndex.value } }
        Title(active = { isActive }, counts = counts)
    }

    @Composable
    private fun Title(active: () -> Boolean, counts: Counts) {
        counts.title++
        active()
    }

    @Test
    fun `a row move recomposes the title only`() {
        val activeRowIndex = mutableIntStateOf(0)
        val counts = Counts()
        runComposition({ Section(rowIndex = 1, activeRowIndex = activeRowIndex, counts = counts) }) {
            activeRowIndex.intValue = 1
            settle()
            activeRowIndex.intValue = 2
            settle()
            activeRowIndex.intValue = 3
            settle()
            assertEquals(1, counts.section)
            assertEquals(3, counts.title)
        }
    }
}
