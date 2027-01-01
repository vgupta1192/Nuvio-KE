package com.nuvio.tv.ui.screens.home

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpiringIdsTest {
    @Test
    fun `an id counts until its time is up, and again once re-added`() {
        var now = 1_000L
        val ids = ExpiringIds(ttlMs = 100) { now }
        ids.add("a")
        now += 99
        assertTrue("a" in ids)
        now += 1
        assertFalse("a" in ids)
        ids.add("a")
        assertTrue("a" in ids)
        ids.remove("a")
        assertFalse("a" in ids)
    }
}
