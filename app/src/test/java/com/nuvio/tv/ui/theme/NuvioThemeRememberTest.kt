package com.nuvio.tv.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.tv.material3.ColorScheme
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Typography
import com.nuvio.tv.domain.model.AppFont
import com.nuvio.tv.domain.model.AppTheme
import com.nuvio.tv.ui.runComposition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spec 181 P111 (D2): [NuvioTheme] remembers `typography` (keyed on `appFont` and `nastaliq`), `textStyles`
 * (keyed on `typography`), `materialColorScheme` and `extendedColors` (both keyed on
 * `colorScheme`), so an unrelated re-run of `NuvioTheme` keeps the same instances and skips
 * readers of those locals, while `appFont`, `appTheme`, and `amoledMode` changes update the
 * dependent objects.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
class NuvioThemeRememberTest {

    private class ThemeSnapshot {
        var compositions = 0
        var colorScheme: NuvioColorScheme? = null
        var extendedColors: NuvioExtendedColors? = null
        var textStyles: NuvioTextStyleTokens? = null
        var typography: Typography? = null
        var materialColorScheme: ColorScheme? = null
        var materialSecondary: Color = Color.Unspecified
        var materialBackground: Color = Color.Unspecified
    }

    @Composable
    private fun ThemeReader(probe: ThemeSnapshot) {
        probe.compositions++
        probe.colorScheme = LocalNuvioColors.current
        probe.extendedColors = LocalNuvioExtendedColors.current
        probe.textStyles = LocalNuvioTextStyles.current
        probe.typography = MaterialTheme.typography
        val material = MaterialTheme.colorScheme
        probe.materialColorScheme = material
        probe.materialSecondary = material.secondary
        probe.materialBackground = material.background
    }

    @Composable
    private fun ThemeInspector(tick: State<Int>, probe: ThemeSnapshot) {
        tick.value
        probe.compositions++
        probe.colorScheme = LocalNuvioColors.current
        probe.extendedColors = LocalNuvioExtendedColors.current
        probe.textStyles = LocalNuvioTextStyles.current
        probe.typography = MaterialTheme.typography
        probe.materialColorScheme = MaterialTheme.colorScheme
    }

    /**
     * Non-composable factory so each call returns a fresh `ComposableLambda` instance with the
     * same group key. Passing a new `content` instance forces `NuvioTheme` itself to re-run
     * (via `changedInstance(content)`) without changing `uiScalePercent` — changing
     * `uiScalePercent` legitimately updates `LocalDensity`, which is a `staticCompositionLocalOf`
     * whose change sets `Composer.providersInvalid = true` and recomposes the entire subtree
     * regardless of whether a child reads `LocalDensity`.
     */
    private fun makeContent(
        onContentRun: () -> Unit,
        reader: ThemeSnapshot,
        inspectTick: State<Int>,
        inspector: ThemeSnapshot
    ): @Composable () -> Unit = {
        onContentRun()
        ThemeReader(reader)
        ThemeInspector(inspectTick, inspector)
    }

    @Composable
    private fun ThemeHost(
        appTheme: State<AppTheme>,
        appFont: State<AppFont>,
        amoledMode: State<Boolean>,
        amoledSurfacesMode: State<Boolean>,
        uiScalePercent: State<Int>,
        contentTick: State<Int>,
        inspectTick: State<Int>,
        onContentRun: () -> Unit,
        reader: ThemeSnapshot,
        inspector: ThemeSnapshot
    ) {
        CompositionLocalProvider(LocalDensity provides Density(1f)) {
            contentTick.value
            val content = makeContent(onContentRun, reader, inspectTick, inspector)
            NuvioTheme(
                appTheme = appTheme.value,
                appFont = appFont.value,
                amoledMode = amoledMode.value,
                amoledSurfacesMode = amoledSurfacesMode.value,
                uiScalePercent = uiScalePercent.value,
                content = content
            )
        }
    }

    @Test
    fun `unrelated NuvioTheme re-run keeps remembered theme objects and does not recompose readers`() {
        val appTheme = mutableStateOf(AppTheme.WHITE)
        val appFont = mutableStateOf(AppFont.INTER)
        val amoledMode = mutableStateOf(false)
        val amoledSurfacesMode = mutableStateOf(false)
        val uiScalePercent = mutableIntStateOf(100)
        val contentTick = mutableIntStateOf(0)
        val inspectTick = mutableIntStateOf(0)
        var contentRuns = 0
        val reader = ThemeSnapshot()
        val inspector = ThemeSnapshot()

        runComposition({
            ThemeHost(
                appTheme = appTheme,
                appFont = appFont,
                amoledMode = amoledMode,
                amoledSurfacesMode = amoledSurfacesMode,
                uiScalePercent = uiScalePercent,
                contentTick = contentTick,
                inspectTick = inspectTick,
                onContentRun = { contentRuns++ },
                reader = reader,
                inspector = inspector
            )
        }) {
            settle()
            val contentRunsBase = contentRuns
            val readerBase = reader.compositions
            val inspectorBase = inspector.compositions
            val initialColorScheme = inspector.colorScheme
            val initialExtendedColors = inspector.extendedColors
            val initialTextStyles = inspector.textStyles
            val initialTypography = inspector.typography
            val initialMaterialColorScheme = inspector.materialColorScheme

            // Bumping contentTick forces ThemeHost to pass a fresh content lambda instance,
            // making NuvioTheme itself re-run while all theme keys and LocalDensity stay unchanged.
            contentTick.intValue++
            inspectTick.intValue++
            settle()

            assertTrue(contentRuns > contentRunsBase)
            assertTrue(inspector.compositions > inspectorBase)
            assertSame(initialColorScheme, inspector.colorScheme)
            assertSame(initialExtendedColors, inspector.extendedColors)
            assertSame(initialTextStyles, inspector.textStyles)
            assertSame(initialTypography, inspector.typography)
            assertSame(initialMaterialColorScheme, inspector.materialColorScheme)
            assertEquals(readerBase, reader.compositions)
        }
    }

    @Test
    fun `changing appFont, appTheme, and amoledMode updates dependent theme objects`() {
        val appTheme = mutableStateOf(AppTheme.WHITE)
        val appFont = mutableStateOf(AppFont.INTER)
        val amoledMode = mutableStateOf(false)
        // Enabled so flipping amoledMode also changes pureBlackSurfaces (BackgroundElevated /
        // BackgroundCard) and therefore produces a distinct NuvioExtendedColors value.
        val amoledSurfacesMode = mutableStateOf(true)
        val uiScalePercent = mutableIntStateOf(100)
        val contentTick = mutableIntStateOf(0)
        val inspectTick = mutableIntStateOf(0)
        val reader = ThemeSnapshot()
        val inspector = ThemeSnapshot()

        runComposition({
            ThemeHost(
                appTheme = appTheme,
                appFont = appFont,
                amoledMode = amoledMode,
                amoledSurfacesMode = amoledSurfacesMode,
                uiScalePercent = uiScalePercent,
                contentTick = contentTick,
                inspectTick = inspectTick,
                onContentRun = {},
                reader = reader,
                inspector = inspector
            )
        }) {
            settle()
            val base = reader.compositions
            val initialColorScheme = reader.colorScheme
            val initialExtendedColors = reader.extendedColors
            val initialTextStyles = reader.textStyles
            val initialTypography = reader.typography
            val initialMaterialColorScheme = reader.materialColorScheme

            // 1. appFont change -> typography and textStyles are rebuilt; color objects stay same.
            appFont.value = AppFont.DM_SANS
            settle()
            val afterFont = reader.compositions
            val fontTypography = reader.typography
            val fontTextStyles = reader.textStyles
            assertTrue(afterFont > base)
            assertNotSame(initialTypography, fontTypography)
            assertNotSame(initialTextStyles, fontTextStyles)
            assertSame(initialColorScheme, reader.colorScheme)
            assertSame(initialExtendedColors, reader.extendedColors)
            assertSame(initialMaterialColorScheme, reader.materialColorScheme)

            // 2. appTheme change -> colorScheme and extendedColors are rebuilt, and MaterialTheme's
            //    in-place ColorScheme updates its palette colors; typography/textStyles stay same.
            appTheme.value = AppTheme.OCEAN
            settle()
            val afterTheme = reader.compositions
            val themeColorScheme = reader.colorScheme
            val themeExtendedColors = reader.extendedColors
            assertTrue(afterTheme > afterFont)
            assertNotSame(initialColorScheme, themeColorScheme)
            assertNotSame(initialExtendedColors, themeExtendedColors)
            assertEquals(ThemeColors.Ocean.secondary, reader.materialSecondary)
            assertSame(fontTypography, reader.typography)
            assertSame(fontTextStyles, reader.textStyles)

            // 3. amoledMode change -> colorScheme and extendedColors are rebuilt, and
            //    MaterialTheme's background updates to pure black; typography/textStyles stay same.
            amoledMode.value = true
            settle()
            assertTrue(reader.compositions > afterTheme)
            assertNotSame(themeColorScheme, reader.colorScheme)
            assertNotSame(themeExtendedColors, reader.extendedColors)
            assertEquals(NuvioPrimitives.black, reader.materialBackground)
            assertEquals(NuvioPrimitives.black, reader.extendedColors?.backgroundCard)
            assertSame(fontTypography, reader.typography)
            assertSame(fontTextStyles, reader.textStyles)
        }
    }
}
