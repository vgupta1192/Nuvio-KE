package com.nuvio.tv.ui.screens.settings

import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 157 D2: the Community link written out on two lines, broken before its last segment. */
class AboutCommunityTest {

    @Test
    fun `community link breaks before discussions`() {
        assertEquals(
            "github.com/Arshad-Kamal/Nuvio-KE\n/discussions",
            breakBeforeLastSegment(COMMUNITY_URL.removePrefix("https://"))
        )
    }

    @Test
    fun `text without an inner slash stays whole`() {
        assertEquals("example.com", breakBeforeLastSegment("example.com"))
        assertEquals("/discussions", breakBeforeLastSegment("/discussions"))
    }
}
