package com.nuvio.tv.ui.components.marquee

import android.app.Application
import android.os.Looper
import android.view.View.MeasureSpec
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.nuvio.tv.domain.model.AppFont
import com.nuvio.tv.ui.theme.NuvioTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 220 L13-06: a picker composes only the options on screen, and still opens with focus on the selected one. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class PickerOptionListFocusTest {

    private val countries = (0 until 177).map { MarqueePickerOption("Country $it", "c$it", section = if (it < 3) "YOURS" else "ALL") }

    /** A TV: a clickable row refuses focus in touch mode, which is what the test's window starts in. */
    private val remote = object : InputModeManager {
        override val inputMode = InputMode.Keyboard
        override fun requestInputMode(inputMode: InputMode) = true
    }

    @Test
    fun `the selected option takes focus wherever it is in a long list`() {
        for (selected in listOf("c0", "c2", "c90", "c176", "gone", null)) {
            val requester = FocusRequester()
            assertEquals("a long list fills the panel ($selected)", 400, layOut(countries, selected, requester))
            assertTrue("$selected", requester.requestFocus())
        }
    }

    @Test
    fun `a short list is as tall as its rows, whichever is selected`() {
        val short = countries.take(4)
        val heights = short.map { layOut(short, it.value, FocusRequester()) }
        assertEquals("$heights", 1, heights.distinct().size)
        assertTrue("$heights", heights.first() in 1 until 400)
    }

    /** The list's height in a panel of at most 400 px (1 dp = 1 px). */
    private fun layOut(options: List<MarqueePickerOption>, selected: String?, requester: FocusRequester): Int {
        var height = 0
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        view.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalInputModeManager provides remote) {
                NuvioTheme(appFont = AppFont.INTER) {
                    Box {
                        Column(Modifier.width(320.dp).heightIn(max = 400.dp).onGloballyPositioned { height = it.size.height }) {
                            MarqueePickerOptionList("Country", options, selected, requester, onSelect = {})
                        }
                    }
                }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        view.measure(MeasureSpec.makeMeasureSpec(960, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(540, MeasureSpec.EXACTLY))
        view.layout(0, 0, 960, 540)
        shadowOf(Looper.getMainLooper()).idle()
        return height
    }
}
