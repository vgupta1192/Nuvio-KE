package com.nuvio.tv.ui.screens.settings.trackers

import com.nuvio.tv.data.simkl.RelatedTitlesSource
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the Trackers pane says (Spec 218 L10-09, L10-11). */
class TrackersSettingsContentTest {

    @Test
    fun `the subtitle names every tracker`() {
        assertEquals(emptyList<String>(), trackerSubtitleNames(emptyList()))
        assertEquals(listOf("Simkl"), trackerSubtitleNames(listOf("Simkl")))
        assertEquals(listOf("Simkl", "MDBList"), trackerSubtitleNames(listOf("Simkl", "MDBList")))
        assertEquals(listOf("Simkl, MDBList", "WeTrakr"), trackerSubtitleNames(listOf("Simkl", "MDBList", "WeTrakr")))
    }

    @Test
    fun `More like this names TMDB while the chosen tracker is not connected`() {
        val chosen = TrackersUiState(
            relatedSource = RelatedTitlesSource.SIMKL,
            relatedChoices = listOf(RelatedTitlesSource.TMDB, RelatedTitlesSource.SIMKL)
        )
        assertEquals(RelatedTitlesSource.SIMKL, chosen.relatedSourceInUse())
        val signedOut = chosen.copy(relatedChoices = listOf(RelatedTitlesSource.TMDB, RelatedTitlesSource.WETRAKR))
        assertEquals(RelatedTitlesSource.TMDB, signedOut.relatedSourceInUse())
    }
}
