package com.nuvio.tv.ui.screens.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoadingPickTest {

    @Test
    fun `a title opened from outside shows no pick while the content filters may hide it`() {
        assertNull(loadingPick(handedOver = null, picked = "pick", mayHide = true))
        assertNull(loadingPick(handedOver = "", picked = "pick", mayHide = true))
        assertTrue("before the filters are read too", MetaDetailsUiState().filterMayHide)
    }

    @Test
    fun `over a card's backdrop, or with nothing filtered, the pick shows at once`() {
        assertEquals("pick", loadingPick(handedOver = "card", picked = "pick", mayHide = true))
        assertEquals("pick", loadingPick(handedOver = null, picked = "pick", mayHide = false))
        assertNull(loadingPick(handedOver = "card", picked = null, mayHide = false))
    }
}
