package com.nuvio.tv.ui.util

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test

/** The end/start D-pad keys follow the layout: swapped in RTL (Spec 192 D13). */
class DpadDirectionTest {

    @Test
    fun ltrKeepsPhysicalKeys() {
        assertEquals(KeyEvent.KEYCODE_DPAD_RIGHT, dpadEndKey(rtl = false))
        assertEquals(KeyEvent.KEYCODE_DPAD_LEFT, dpadStartKey(rtl = false))
    }

    @Test
    fun rtlSwapsThem() {
        assertEquals(KeyEvent.KEYCODE_DPAD_LEFT, dpadEndKey(rtl = true))
        assertEquals(KeyEvent.KEYCODE_DPAD_RIGHT, dpadStartKey(rtl = true))
    }
}
