package com.nuvio.tv.ui.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Test

/** Content text lays out by its first strong character but stays aligned to the layout's side (Spec 192 D12). */
class ContentTextStyleTest {

    @Test
    fun directionIsContentAndStartStaysOnTheLayoutSide() {
        val rtl = contentTextStyle(TextStyle(), LayoutDirection.Rtl)
        assertEquals(TextDirection.Content, rtl.textDirection)
        assertEquals(TextAlign.Right, rtl.textAlign)
        assertEquals(TextAlign.Left, contentTextStyle(TextStyle(textAlign = TextAlign.Start), LayoutDirection.Ltr).textAlign)
    }

    @Test
    fun endFlipsWithTheLayoutAndCenterIsKept() {
        assertEquals(TextAlign.Left, contentTextStyle(TextStyle(textAlign = TextAlign.End), LayoutDirection.Rtl).textAlign)
        assertEquals(TextAlign.Right, contentTextStyle(TextStyle(textAlign = TextAlign.End), LayoutDirection.Ltr).textAlign)
        for (kept in listOf(TextAlign.Center, TextAlign.Left, TextAlign.Right, TextAlign.Justify)) {
            assertEquals(kept, contentTextStyle(TextStyle(textAlign = kept), LayoutDirection.Rtl).textAlign)
        }
    }
}
