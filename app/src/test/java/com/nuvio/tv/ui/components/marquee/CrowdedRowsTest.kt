package com.nuvio.tv.ui.components.marquee

import android.app.Application
import android.os.Looper
import android.view.View.MeasureSpec
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import com.nuvio.tv.domain.model.AppFont
import com.nuvio.tv.ui.screens.settings.SettingsSegmentRow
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

/** Spec 205 D6 and D7: what gives way when a choices row or the top bar is too wide. 1 dp = 1 px here. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class CrowdedRowsTest {

    @Test
    fun `the bar keeps the word while it fits, then the icon, then closer tabs`() {
        assertEquals(TopBarFit(100, 25), topBarFit(width = 864, fixed = 564, updateFull = 100, updateCompact = 30, gaps = 8, gap = 25))
        assertEquals(TopBarFit(30, 25), topBarFit(width = 864, fixed = 565, updateFull = 100, updateCompact = 30, gaps = 8, gap = 25))
        assertEquals(TopBarFit(30, 13), topBarFit(width = 864, fixed = 730, updateFull = 100, updateCompact = 30, gaps = 8, gap = 25))
        assertEquals(TopBarFit(30, 0), topBarFit(width = 864, fixed = 900, updateFull = 100, updateCompact = 30, gaps = 8, gap = 25))
        // No update waiting: only the gap can give.
        assertEquals(TopBarFit(0, 20), topBarFit(width = 864, fixed = 704, updateFull = 0, updateCompact = 0, gaps = 8, gap = 25))
    }

    @Test
    fun `the laid-out bar never pushes the profile picture out`() {
        // Six tabs. Wide enough for the word, for the icon only, and for neither at the full gap.
        listOf(60, 75, 95).forEach { tab ->
            val at = mutableMapOf<String, Rect>()
            layOut {
                TopBarRow(
                    lead = { repeat(7) { Box(Modifier.track("lead$it", at).size(tab.dp, 20.dp)) } },
                    preview = {},
                    update = { UpdatePillContent("Обновление", Modifier.track("update", at)) },
                    end = {
                        Box(Modifier.track("clock", at).size(37.dp, 20.dp))
                        Box(Modifier.track("avatar", at).size(30.dp))
                    },
                    modifier = Modifier.width(864.dp).height(32.dp)
                )
            }
            assertEquals("tab $tab", Rect(834f, 1f, 864f, 31f), at.getValue("avatar"))
            assertEquals("tab $tab", 30f, at.getValue("update").height)
            val gap = at.getValue("lead1").left - at.getValue("lead0").right
            assertTrue("tab $tab", at.getValue("update").left - at.getValue("lead6").right >= 2 * gap)
            assertEquals("tab $tab", tab == 60, at.getValue("update").width > 30f)
            assertEquals("tab $tab", tab != 95, gap == 25f)
        }
    }

    @Test
    fun `a preview chip shortens after the word goes and before the tabs move, mirrored right to left`() {
        listOf(LayoutDirection.Ltr, LayoutDirection.Rtl).forEach { direction ->
            val at = mutableMapOf<String, Rect>()
            layOut {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    TopBarRow(
                        lead = { repeat(7) { Box(Modifier.track("lead$it", at).size(65.dp, 20.dp)) } },
                        preview = {
                            Text("Previewing Family's filters", maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.track("chip", at))
                        },
                        update = { UpdatePillContent("Update", Modifier.track("update", at)) },
                        end = { Box(Modifier.track("avatar", at).size(30.dp)) },
                        modifier = Modifier.width(864.dp).height(32.dp)
                    )
                }
            }
            val rtl = direction == LayoutDirection.Rtl
            // In reading order whichever way the bar runs.
            fun start(name: String) = at.getValue(name).let { if (rtl) 864f - it.right else it.left }
            fun end(name: String) = at.getValue(name).let { if (rtl) 864f - it.left else it.right }
            assertEquals("$direction", 0f, start("lead0"))
            assertEquals("$direction", 864f, end("avatar"))
            assertEquals("$direction", 30f, at.getValue("update").width)
            assertEquals("$direction", 25f, start("lead1") - end("lead0"))
            assertEquals("$direction the chip takes exactly what is left", 50f, start("chip") - end("lead6"))
            assertEquals("$direction", 14f, start("update") - end("chip"))
        }
    }

    @Test
    fun `a choices row wraps its text and keeps its choices whole and at the end`() {
        val at = mutableMapOf<String, Rect>()
        layOut {
            Box(Modifier.width(628.dp)) {
                MarqueeFormRow(label = "Допасування частоти кадрів", helper = "Перемикати частоту оновлення екрана", trailingFirst = true) {
                    Box(Modifier.track("choices", at).size(400.dp, 28.dp))
                }
            }
        }
        assertEquals(400f, at.getValue("choices").width)
        assertEquals("the row's 14 dp padding", 614f, at.getValue("choices").right)

        val wide = rowHeight("Frame rate matching", "Switch the display refresh rate to the video's, Live TV too", "Off", "On start", "On start + stop")
        assertEquals("English stays one line each", 48f, wide)
        // One line at the text's usual 380 dp, two beside these choices.
        val long = rowHeight(
            "Допасування частоти кадрів", "Перемикати частоту оновлення екрана на частоту відео",
            "Вимкнено", "Під час запуску", "Під час запуску й зупинки"
        )
        assertTrue("the text wrapped: $long", long > 48f)
    }

    private fun rowHeight(title: String, subtitle: String, vararg options: String): Float {
        val at = mutableMapOf<String, Rect>()
        layOut {
            Box(Modifier.width(628.dp)) {
                SettingsSegmentRow(
                    title = title, options = options.toList(), selectedIndex = 0, onSelect = {},
                    modifier = Modifier.track("row", at), subtitle = subtitle
                )
            }
        }
        return at.getValue("row").height
    }

    private fun Modifier.track(name: String, into: MutableMap<String, Rect>) = onGloballyPositioned { into[name] = it.boundsInRoot() }

    private fun layOut(content: @Composable () -> Unit) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        view.setContent {
            // The view forces its first child to its own size: the Box takes that, so [content] keeps the size it asks for.
            CompositionLocalProvider(LocalDensity provides Density(1f)) { NuvioTheme(appFont = AppFont.INTER) { Box { content() } } }
        }
        shadowOf(Looper.getMainLooper()).idle()
        view.measure(MeasureSpec.makeMeasureSpec(960, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(540, MeasureSpec.EXACTLY))
        view.layout(0, 0, 960, 540)
        shadowOf(Looper.getMainLooper()).idle()
    }
}
