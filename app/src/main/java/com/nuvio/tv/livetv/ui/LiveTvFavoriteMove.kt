package com.nuvio.tv.livetv.ui

import android.os.SystemClock
import android.view.KeyEvent
import com.nuvio.tv.livetv.data.LiveTvUserStore
import com.nuvio.tv.ui.util.isSelectKey

/**
 * A favorite being carried to another place in the list (Spec 225 D2, stage B2): channel [key], with the
 * Favorites keys in the [order] shown meanwhile. The screen owns it, so a held key never waits for the rows to be
 * derived. [dropped]: OK put it down; the order still shows until the saved one reaches the rows.
 */
internal data class FavoriteMove(val key: String, val order: List<String>, val dropped: Boolean = false) {

    /** [rows] in this order; [rows] itself when it already has it. A row this move does not know stays in its place. */
    fun arrange(rows: List<LiveRow>): List<LiveRow> {
        val keys = rows.keys()
        val arranged = LiveTvUserStore.reordered(keys, order)
        return if (arranged == keys) rows else ArrangedRows(rows, arranged)
    }

    /** The carried row [by] places on in [shown], the rows as arranged now; null at the list's end. */
    fun step(shown: List<LiveRow>, by: Int): FavoriteMove? {
        val keys = shown.keys().toMutableList()
        val from = keys.indexOf(key)
        val to = from + by
        if (from < 0 || to !in keys.indices) return null
        keys.add(to, keys.removeAt(from))
        return copy(order = keys)
    }

    companion object {
        fun of(key: String, rows: List<LiveRow>) = FavoriteMove(key, rows.keys())
    }
}

internal fun List<LiveRow>.keys(): List<String> = List(size) { keyAt(it) }

/** [rows] in the order of [keys] (the same keys): a view, so carrying a row derives no other. */
private class ArrangedRows(private val rows: List<LiveRow>, private val keys: List<String>) :
    AbstractList<LiveRow>(), KeyedRows, RandomAccess {

    override val size: Int get() = keys.size

    override fun get(index: Int): LiveRow = rows[rows.indexOfKey(keys[index])]

    override fun keyAt(index: Int): String = keys[index]

    override fun indexOfKey(key: String?): Int = keys.indexOf(key)

    override fun equals(other: Any?): Boolean =
        when (other) {
            is ArrangedRows -> other.keys == keys && other.rows == rows
            is KeyedRows -> false
            else -> super.equals(other)
        }

    override fun hashCode(): Int = keys.hashCode()
}

/**
 * The remote while a favorite is carried: Up and Down step it (held: at the list's own repeat pace), OK's release
 * drops it, and the other keys that act on a row or leave the list do nothing. Back is the screen's.
 */
internal class FavoriteMoveKeys {
    // The press that chose Move in the panel may still end here: only a press begun while carrying drops.
    private var okPressed = false
    private var lastStepMs = 0L

    /** Whether [event] was taken. */
    fun handle(event: KeyEvent, onStep: (Int) -> Unit, onDrop: () -> Unit): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        when {
            event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN -> {
                val now = SystemClock.uptimeMillis()
                if (down && (event.repeatCount == 0 || now - lastStepMs >= REPEAT_GATE_MS)) {
                    lastStepMs = now
                    onStep(if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)
                }
            }
            isSelectKey(event.keyCode) -> when {
                down -> if (event.repeatCount == 0) okPressed = true
                okPressed -> {
                    okPressed = false
                    onDrop()
                }
            }
            event.keyCode !in INERT -> return false
        }
        return true
    }

    private companion object {
        /** `dpadRepeatThrottle`'s vertical gate. */
        const val REPEAT_GATE_MS = 112L
        val INERT = setOf(
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MENU
        )
    }
}
