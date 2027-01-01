package com.nuvio.tv.core.builtinsources

import com.nuvio.tv.core.builtinsources.usenet.UsenetSessions
import com.nuvio.tv.core.profile.ProfileManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Spec 163 U3c, Z4: every player gets the binding; it builds the sessions only for an open. */
class UsenetPlaybackBindingTest {

    @Test
    fun `release and isLive build nothing before the first open`() {
        var built = 0
        val profileManager = mockk<ProfileManager> { every { activeProfileId } returns MutableStateFlow(1) }
        val binding = UsenetPlaybackBinding(
            sessions = dagger.Lazy<UsenetSessions> { built++; throw AssertionError("built") },
            profileManager = profileManager,
        )
        binding.release("http://127.0.0.1:1/stream/x/a.mkv")
        assertFalse(binding.isLive("http://127.0.0.1:1/stream/x/a.mkv"))
        assertEquals(0, built)
    }
}
