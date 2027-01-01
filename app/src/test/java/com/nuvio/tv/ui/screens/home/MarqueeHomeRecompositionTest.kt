package com.nuvio.tv.ui.screens.home

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.nuvio.tv.ui.runComposition
import com.nuvio.tv.ui.util.asStable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spec 181 P102 (D2): per-press state (`focusedCatalogSelection`, `activeRowKey`, `activeItemIndex`,
 * `focusedItemByRow`, `trailerFocusKey`, `endedCollectionHeroVideoPlaybackKey`) is read only inside
 * effect-only children (`MarqueeHeroTrailerEffects`, `MarqueeActiveRowClampEffect`,
 * `MarqueeHeroSettleEffect`), `derivedStateOf` chains (`activeRowState` / `activeRowIndexState` /
 * `clampedActiveItemIndexState` / `activeItemKeyState` / `rememberHeroMediaPick`), and the
 * `Snapshot.withoutReadObservation` seed check, so a D-pad press or trailer state transition
 * recomposes neither the screen body nor, while nothing plays, the backdrop.
 *
 * Limitation (`isScrollInProgress`): [runComposition] composes with a no-op applier and no layout
 * pass, so `LazyListState.scroll` suspends indefinitely on `AwaitFirstLayoutModifier.waitForFirstLayout`
 * while `layoutInfoState` stays `EmptyLazyListMeasureResult`, and `isScrollInProgress` has no public
 * setter. Scroll-progress transitions therefore cannot be driven in this JVM harness.
 */
class MarqueeHomeRecompositionTest {

    private fun catalog(id: String) = FocusedCatalogSelection(
        focusKey = "row_$id",
        payload = ModernPayload.Catalog(
            focusKey = "row_$id",
            itemId = id,
            itemType = "movie",
            addonBaseUrl = "",
            trailerTitle = id,
            trailerReleaseInfo = null,
            trailerApiType = "movie"
        )
    )

    private fun folder(id: String, video: String?) = FocusedCatalogSelection(
        focusKey = "folder_$id",
        payload = ModernPayload.CollectionFolder(
            focusKey = "folder_$id",
            collectionId = "c",
            collectionTitle = "Collection",
            folderId = id,
            focusGlowEnabled = false,
            focusGifEnabled = false,
            focusGifUrl = null,
            heroBackdropUrl = null,
            heroVideoUrl = video,
            titleLogoUrl = null
        )
    )

    private fun carouselRow(key: String, globalRowIndex: Int, vararg itemKeys: String) = HeroCarouselRow(
        key = key,
        title = key,
        globalRowIndex = globalRowIndex,
        items = itemKeys.map(::carouselItem).asStable()
    )

    private fun carouselItem(id: String) = ModernCarouselItem(
        key = id,
        title = id,
        subtitle = null,
        imageUrl = null,
        heroPreview = HeroPreview(
            title = id,
            logo = null,
            description = null,
            episodeLabel = null,
            yearText = null,
            imdbText = null,
            genres = emptyList<String>().asStable(),
            poster = null,
            backdrop = null,
            imageUrl = null
        ),
        payload = catalog(id).payload
    )

    private class Counts {
        var screen = 0
        var backdrop = 0
        var activeRowIndex = -1
        var scrolling = false
        var settledItemKey: String? = null
        var media: HeroMediaPick? = null
    }

    private inner class Inputs(
        val focusState: HomeScreenFocusState = HomeScreenFocusState(
            hasSavedFocus = true,
            focusedItemKeyByRow = mapOf("r0" to "a", "r1" to "c")
        )
    ) {
        val rows = listOf(
            carouselRow("r0", 0, "a", "b"),
            carouselRow("r1", 1, "c", "d")
        ).asStable()
        val rowByKey = rows.associateBy { it.key }.asStable()
        val rowIndexByKey = rows.withIndex().associate { (index, row) -> row.key to index }.asStable()
        val focus = MarqueeBandFocus()
        val list = LazyListState()
        val focusedItemByRow = mutableStateMapOf<String, Int>()
        val settledRowKey = mutableStateOf<String?>(rows.list.firstOrNull()?.key)
        val settledItemKey = mutableStateOf<String?>(rows.list.firstOrNull()?.items?.list?.firstOrNull()?.key)
        val trailerFocusKey = mutableStateOf<String?>(null)
        val lastRequested = mutableStateOf<String?>(null)
        val ended = mutableStateOf<String?>(null)
        val urls = mutableStateOf(emptyMap<String, String>())
    }

    private val owner = object : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    @Composable
    private fun Screen(inputs: Inputs, counts: Counts) {
        CompositionLocalProvider(LocalLifecycleOwner provides owner) { ScreenBody(inputs, counts) }
    }

    @Composable
    private fun ScreenBody(inputs: Inputs, counts: Counts) {
        counts.screen++
        val isVerticalRowsScrollingState = remember(inputs.list) {
            derivedStateOf { inputs.list.isScrollInProgress }
        }
        // Mirrors MarqueeHomeContent's unobserved seed check (Spec 181 P102).
        if (inputs.focusState.hasSavedFocus && Snapshot.withoutReadObservation { inputs.focusedItemByRow.isEmpty() }) {
            inputs.focusedItemByRow.putAll(savedRowFocusIndices(inputs.rowByKey, inputs.focusState.focusedItemKeyByRow))
        }
        MarqueeHeroTrailerEffects(
            focusedCatalogSelection = inputs.focus.focusedCatalogSelection,
            verticalRowListState = inputs.list,
            autoplayEnabled = true,
            topBarFocused = false,
            trailerFocusKey = inputs.trailerFocusKey,
            lastRequestedTrailerFocusKey = inputs.lastRequested,
            onRequestTrailerPreview = { _, _, _, _ -> }
        )
        // Mirrors MarqueeHomeContent's derived active-row chain and clamp/settle effects.
        val activeRowState = remember(inputs.rows, inputs.rowByKey) {
            derivedStateOf { inputs.focus.activeRowKey.value?.let { inputs.rowByKey[it] } }
        }
        val activeRowIndexState = remember(inputs.rowIndexByKey) {
            derivedStateOf { inputs.focus.activeRowKey.value?.let { inputs.rowIndexByKey[it] } ?: 0 }
        }
        val clampedActiveItemIndexState = remember(activeRowState) {
            derivedStateOf {
                activeRowState.value?.let {
                    inputs.focus.activeItemIndex.intValue.coerceIn(0, (it.items.size - 1).coerceAtLeast(0))
                } ?: 0
            }
        }
        MarqueeActiveRowClampEffect(activeRowState, inputs.focus.activeItemIndex, inputs.focusedItemByRow)
        val activeItemKeyState = remember(activeRowState, clampedActiveItemIndexState) {
            derivedStateOf {
                val row = activeRowState.value ?: return@derivedStateOf null
                row.items.getOrNull(clampedActiveItemIndexState.value)?.key ?: row.items.firstOrNull()?.key
            }
        }
        MarqueeHeroSettleEffect(
            activeRowState = activeRowState,
            clampedActiveItemIndexState = clampedActiveItemIndexState,
            activeItemKeyState = activeItemKeyState,
            verticalRowListState = inputs.list,
            focus = inputs.focus,
            settledRowKey = inputs.settledRowKey,
            settledItemKey = inputs.settledItemKey,
            onItemFocus = {}
        )
        // Mirrors MarqueeHomeContent's settled-row read: activeRowState is only a fallback when settledRowKey is null.
        val settledRow = inputs.settledRowKey.value?.let { inputs.rowByKey[it] } ?: activeRowState.value
        val settledItem = remember(settledRow, inputs.settledItemKey.value) {
            settledRow?.items?.list?.firstOrNull { it.key == inputs.settledItemKey.value } ?: settledRow?.items?.firstOrNull()
        }
        counts.settledItemKey = settledItem?.key
        val pick = rememberHeroMediaPick(
            focus = inputs.focus,
            verticalRowListState = inputs.list,
            trailerFocusKey = inputs.trailerFocusKey,
            endedCollectionHeroVideoPlaybackKey = inputs.ended,
            autoplayEnabled = true,
            topBarFocused = false,
            trailerPreviewUrls = inputs.urls.value,
            trailerPreviewAudioUrls = emptyMap(),
            muted = false
        )
        Backdrop(pick, counts)
        RowsSink(activeRowIndexState, isVerticalRowsScrollingState, counts)
    }

    @Composable
    private fun Backdrop(pick: State<HeroMediaPick>, counts: Counts) {
        counts.backdrop++
        counts.media = pick.value
    }

    @Composable
    private fun RowsSink(activeRowIndex: State<Int>, isScrolling: State<Boolean>, counts: Counts) {
        counts.activeRowIndex = activeRowIndex.value
        counts.scrolling = isScrolling.value
    }

    @Test
    fun `card presses recompose neither the screen nor an idle backdrop`() {
        val inputs = Inputs()
        val counts = Counts()
        runComposition({ Screen(inputs, counts) }) {
            settle()
            assertEquals(mapOf("r0" to 0, "r1" to 0), inputs.focusedItemByRow.toMap())
            val screenBase = counts.screen
            val backdropBase = counts.backdrop

            // Mirrors MarqueeHomeRowsList's per-press callbacks: recordItemFocus writes
            // activeRowKey, activeItemIndex and focusedItemByRow; focusedCatalogSelection follows.
            val presses = listOf(
                Triple("r0", 0, "a"),
                Triple("r0", 1, "b"),
                Triple("r1", 0, "c"),
                Triple("r1", 1, "d")
            )
            for ((rowKey, index, id) in presses) {
                inputs.focus.recordItemFocus(rowKey, index, inputs.focusedItemByRow)
                inputs.focus.focusedCatalogSelection.value = catalog(id)
                settle()
            }
            assertEquals(screenBase, counts.screen)
            assertEquals(backdropBase, counts.backdrop)
            assertEquals(1, counts.activeRowIndex)
            assertEquals("r1", inputs.focus.activeRowKey.value)
            assertEquals(1, inputs.focus.activeItemIndex.intValue)
            assertEquals(mapOf("r0" to 1, "r1" to 1), inputs.focusedItemByRow.toMap())
            assertFalse(counts.media!!.media.play)

            // Exercise MarqueeActiveRowClampEffect writing back a clamped index and map entry.
            inputs.focusedItemByRow["r0"] = 9
            inputs.focus.activeItemIndex.intValue = 0
            inputs.focus.activeRowKey.value = "r0"
            settle()
            assertEquals(screenBase, counts.screen)
            assertEquals(backdropBase, counts.backdrop)
            assertEquals(0, counts.activeRowIndex)
            assertEquals(1, inputs.focus.activeItemIndex.intValue)
            assertEquals(1, inputs.focusedItemByRow["r0"])
        }
    }

    @Test
    fun `an armed trailer with a url plays, and a folder video wins while its selection holds`() {
        val inputs = Inputs()
        val counts = Counts()
        runComposition({ Screen(inputs, counts) }) {
            inputs.urls.value = mapOf("b" to "https://example.org/b.mp4")
            inputs.focus.focusedCatalogSelection.value = catalog("b")
            settle()
            val screenBase = counts.screen
            // The arming effect clears the armed key on every selection change; arm it after.
            inputs.trailerFocusKey.value = "row_b"
            settle()
            assertEquals(screenBase, counts.screen)
            val trailer = counts.media!!
            assertTrue(trailer.media.play)
            assertEquals("https://example.org/b.mp4", trailer.media.url)
            assertEquals("https://example.org/b.mp4", trailer.media.playbackKey)
            assertFalse(trailer.playFolderVideo)

            inputs.focus.focusedCatalogSelection.value = folder("f", "https://example.org/f.mp4")
            settle()
            assertEquals(screenBase, counts.screen)
            val folderPick = counts.media!!
            assertTrue(folderPick.playFolderVideo)
            assertEquals("folder_f::0::https://example.org/f.mp4", folderPick.media.playbackKey)

            inputs.ended.value = folderPick.media.playbackKey
            settle()
            assertEquals(screenBase, counts.screen)
            assertFalse(counts.media!!.media.play)
        }
    }
}
