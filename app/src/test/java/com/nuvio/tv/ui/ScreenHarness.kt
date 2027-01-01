package com.nuvio.tv.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.children
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.domain.model.AppFont
import com.nuvio.tv.ui.theme.NuvioTheme
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.launch
import org.junit.rules.ExternalResource
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

/**
 * A whole screen in a Robolectric activity, with real focus and D-pad keys (Spec 207). The test class runs with
 * [SCREEN_QUALIFIERS] (the app's 960x540 dp canvas, 1 dp = 1 px).
 *
 * It runs its own recomposer and frame clock: Compose's own dispatcher is one per process, and Robolectric's reset
 * between tests leaves it waiting for a frame that never comes, so every test after the first would stand still.
 */
class ScreenHarness : ExternalResource() {

    private val clock = BroadcastFrameClock()
    private val context = Handler(Looper.getMainLooper()).asCoroutineDispatcher() + clock
    private val recomposer = Recomposer(context)
    private lateinit var root: RootForTest
    /** The activity's window, then any dialog or popup over it: keys go to the last, and each needs its own layout. */
    private val windows get() = WindowInspector.getGlobalWindowViews()

    fun show(content: @Composable () -> Unit) {
        // Touch mode would leave the cards unfocusable.
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        CoroutineScope(context).launch { recomposer.runRecomposeAndApplyChanges() }
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = ComposeView(activity)
        view.setParentCompositionContext(recomposer)
        activity.setContentView(view)
        view.setContent { NuvioTheme(appFont = AppFont.INTER) { content() } }
        shadowOf(Looper.getMainLooper()).idle()
        root = view.getChildAt(0) as RootForTest
        settle()
    }

    /**
     * Lets go of the screen. Compose keeps every view that is not detached from its window, and a cancelled recomposer
     * that never got to end, for as long as the test JVM lives: the whole suite's screens, over its heap.
     */
    override fun after() {
        try {
            windows.forEach { (it as? ViewGroup)?.removeAllViews() }
        } finally {
            recomposer.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    fun press(keyCode: Int, times: Int = 1) = repeat(times) { pressWithinAFrame(keyCode) }

    /** All of [keyCodes] before the next frame, as keys that queued behind a slow one. */
    fun pressWithinAFrame(vararg keyCodes: Int) {
        val now = SystemClock.uptimeMillis()
        keyCodes.forEach {
            dispatch(KeyEvent(now, now, KeyEvent.ACTION_DOWN, it, 0))
            dispatch(KeyEvent(now, now, KeyEvent.ACTION_UP, it, 0))
        }
        settle()
    }

    /** [keyCode] held down for [repeats] key repeats about [everyMs] apart, then let go; returns how long it was held, in ms. */
    fun hold(keyCode: Int, repeats: Int = 20, everyMs: Long = 50): Long {
        val start = SystemClock.uptimeMillis()
        dispatch(KeyEvent(start, start, KeyEvent.ACTION_DOWN, keyCode, 0))
        for (repeat in 1..repeats) {
            frames(1)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(everyMs) - FRAME)
            dispatch(KeyEvent(start, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, keyCode, repeat))
        }
        val end = SystemClock.uptimeMillis()
        dispatch(KeyEvent(start, end, KeyEvent.ACTION_UP, keyCode, 0))
        settle()
        return end - start
    }

    private fun dispatch(event: KeyEvent) = windows.last().dispatchKeyEvent(event)

    /**
     * Runs two seconds of the main thread frame by frame: effects, focus moves, scrolls and transitions finish.
     * The order in a frame is the device's: recompose, lay out, then the effects the recomposition started. Compose
     * lays a changed screen out when it draws, which Robolectric does not, hence the explicit layout.
     */
    fun settle() = frames(SETTLE_FRAMES)

    /** [count] frames of 16 ms, for what must be true in a certain frame and not only once all is still. */
    fun frames(count: Int = 1) = repeat(count) {
        val looper = shadowOf(Looper.getMainLooper())
        Snapshot.sendApplyNotifications()
        looper.idle()
        clock.sendFrame(SystemClock.uptimeMillis() * 1_000_000)
        windows.forEach { it.composeRoot()?.measureAndLayoutForTest() }
        looper.idleFor(FRAME)
    }

    /** The colour drawn at ([x], [y]) now. */
    fun pixel(x: Int, y: Int): Int {
        val view = (root as View).rootView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        return bitmap.getPixel(x, y).also { bitmap.recycle() }
    }

    /** Where [text] shows on screen; null when it does not. */
    fun boundsOf(text: String): Rect? =
        root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
            .filter { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true }
            .map { it.boundsInRoot }
            .firstOrNull { it.width > 0f && it.height > 0f }

    /** Where the control with the focus is; null when none has it. */
    fun focusedBounds(): Rect? =
        root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
            .firstOrNull { it.config.getOrNull(SemanticsProperties.Focused) == true }?.boundsInRoot

    /** How far the first thing that scrolls up and down is scrolled, and how far it can be, in px. */
    fun scrolled(): Pair<Float, Float> =
        root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
            .firstNotNullOf { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) }
            .let { it.value() to it.maxValue() }

    /** Whether [text] is in any window, a dialog's included. */
    fun shows(text: String): Boolean = windows.mapNotNull { it.composeRoot() }.any { window ->
        window.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
            .any { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true }
    }
}

private fun View.composeRoot(): RootForTest? =
    this as? RootForTest ?: (this as? ViewGroup)?.children?.firstNotNullOfOrNull { it.composeRoot() }

const val SCREEN_QUALIFIERS = "w960dp-h540dp-mdpi"

private val FRAME: Duration = Duration.ofMillis(16)
private const val SETTLE_FRAMES = 125
