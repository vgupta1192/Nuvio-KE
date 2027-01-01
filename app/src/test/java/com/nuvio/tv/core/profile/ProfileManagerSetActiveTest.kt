package com.nuvio.tv.core.profile

import android.content.Context
import com.nuvio.tv.data.local.ProfileDataStore
import com.nuvio.tv.domain.model.UserProfile
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 220 D13: a profile no longer in the list is refused, and the caller is told so. */
class ProfileManagerSetActiveTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val primary = UserProfile(id = 1, name = "Arshad", avatarColorHex = "#1E88E5")
    private val kids = UserProfile(id = 3, name = "Kids", avatarColorHex = "#43A047")
    private val stored = MutableStateFlow(listOf(primary, kids))

    private val store = mockk<ProfileDataStore>(relaxed = true) {
        every { profilesList } returns stored
        every { activeProfileId } returns flowOf(1)
        every { hasEverSelectedProfile } returns flowOf(true)
        every { rememberLastProfileEnabled } returns flowOf(false)
    }
    private val context = mockk<Context> {
        every { filesDir } answers { tmpFolder.root }
        every { getString(any(), *anyVararg()) } returns "Profile 1"
    }

    @Test
    fun `a listed profile is set, a removed one is refused and nothing is written`() = runTest {
        val manager = ProfileManager(store, mockk(relaxed = true), context, mockk(relaxed = true))
        manager.profiles.first { kids in it }
        assertTrue(manager.setActiveProfile(3))

        stored.value = listOf(primary)
        manager.profiles.first { kids !in it }
        assertFalse(manager.setActiveProfile(3))

        coVerify(exactly = 1) { store.setActiveProfile(3) }
    }
}
