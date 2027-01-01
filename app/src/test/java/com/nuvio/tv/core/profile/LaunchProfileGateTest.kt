package com.nuvio.tv.core.profile

import com.nuvio.tv.core.contentfilter.ActiveContentFilter
import com.nuvio.tv.core.contentfilter.ActiveFilter
import com.nuvio.tv.data.local.ProfileDataStore
import com.nuvio.tv.domain.contentfilter.ContentFilter
import com.nuvio.tv.domain.model.ContentRatingCap
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchProfileGateTest {

    private val someFilter = ContentFilter(emptyList())

    private fun filterOf(active: ActiveFilter?): ActiveContentFilter =
        mockk { coEvery { current() } returns active }

    private val activeProfile2 = mockk<ProfileDataStore> { every { activeProfileId } returns flowOf(2) }

    private fun gateOf(cap: ContentRatingCap?, active: ActiveFilter?, store: ProfileDataStore = activeProfile2) =
        LaunchProfileGate(testRatingCap(cap), filterOf(active), store)

    private suspend fun gate(cap: ContentRatingCap?, active: ActiveFilter?): Boolean =
        gateOf(cap, active).mustOpenDetail()

    @Test
    fun `unlimited profile launches directly`() = runTest {
        assertFalse(gate(cap = null, active = null))
    }

    @Test
    fun `any rating cap goes through Detail`() = runTest {
        ContentRatingCap.entries.forEach { cap -> assertTrue(cap.name, gate(cap, active = null)) }
    }

    @Test
    fun `capped profile does not read the filter`() = runTest {
        val filter = filterOf(null)
        assertTrue(LaunchProfileGate(testRatingCap(ContentRatingCap.ALL_AGES), filter, activeProfile2).mustOpenDetail())
        coVerify(exactly = 0) { filter.current() }
    }

    @Test
    fun `own content filter goes through Detail`() = runTest {
        assertTrue(gate(cap = null, active = ActiveFilter(someFilter, preview = false)))
    }

    @Test
    fun `primary previewing another profile launches directly`() = runTest {
        assertFalse(gate(cap = null, active = ActiveFilter(someFilter, preview = true, previewProfileId = 2)))
        assertFalse(gate(cap = null, active = ActiveFilter(null, preview = true, previewProfileId = 2)))
    }

    @Test
    fun `preview still gates on the primary's own rating cap`() = runTest {
        assertTrue(gate(ContentRatingCap.TEENS, ActiveFilter(someFilter, preview = true, previewProfileId = 2)))
    }

    @Test
    fun `auto-next continues for the limited profile that started the episode`() = runTest {
        assertFalse(gateOf(ContentRatingCap.ALL_AGES, null).autoNextMustOpenDetail(startedProfileId = 2))
        assertFalse(gateOf(null, ActiveFilter(someFilter, preview = false)).autoNextMustOpenDetail(startedProfileId = 2))
    }

    @Test
    fun `auto-next opens Detail on a limited profile that did not start it`() = runTest {
        assertTrue(gateOf(ContentRatingCap.ALL_AGES, null).autoNextMustOpenDetail(startedProfileId = 1))
        assertTrue(gateOf(null, ActiveFilter(someFilter, preview = false)).autoNextMustOpenDetail(startedProfileId = 1))
    }

    @Test
    fun `auto-next with an unknown starter or unreadable active id fails closed`() = runTest {
        assertTrue(gateOf(ContentRatingCap.ALL_AGES, null).autoNextMustOpenDetail(startedProfileId = null))
        val unreadable = mockk<ProfileDataStore> { every { activeProfileId } returns flow { throw java.io.IOException("x") } }
        assertTrue(gateOf(ContentRatingCap.ALL_AGES, null, unreadable).autoNextMustOpenDetail(startedProfileId = 2))
        assertTrue(gateOf(ContentRatingCap.ALL_AGES, null, unreadable).autoNextMustOpenDetail(startedProfileId = null))
    }

    @Test
    fun `auto-next on an unlimited profile always continues`() = runTest {
        assertFalse(gateOf(null, null).autoNextMustOpenDetail(startedProfileId = null))
        assertFalse(gateOf(null, null).autoNextMustOpenDetail(startedProfileId = 1))
    }
}
