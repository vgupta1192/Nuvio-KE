package com.nuvio.tv.ui.util

import android.view.KeyEvent

/**
 * The D-pad key toward the layout's end side: Right, or Left in an RTL layout. Key handlers that move
 * toward something laid out at the end (a pane after the list, later time in a mirrored timeline) test
 * this instead of a physical key (Spec 192 D13).
 */
fun dpadEndKey(rtl: Boolean): Int = if (rtl) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT

/** The D-pad key toward the layout's start side: Left, or Right in an RTL layout. */
fun dpadStartKey(rtl: Boolean): Int = if (rtl) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
