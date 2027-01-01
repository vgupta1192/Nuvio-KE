package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.data.simkl.FakeClock
import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 166 W1a / R3: the allowances as WeTrakr reports them, and the pauses until the daily reset. */
class WeTrakrQuotaTest {

    private val clock = FakeClock(utc(2026, 11, 30, 18))
    private val quota = WeTrakrQuota { clock.now }

    private fun utc(year: Int, month: Int, day: Int, hour: Int): Long = Calendar.getInstance(TimeZone.getTimeZone("UTC")).run {
        clear()
        set(year, month - 1, day, hour, 0, 0)
        timeInMillis
    }

    private fun refused(status: Int, error: String?, headers: Map<String, String> = emptyMap()) =
        WeTrakrApiException(status, error, headers)

    @Test
    fun `the reset is the next midnight UTC`() {
        assertEquals(utc(2026, 12, 1, 0), nextUtcMidnightEpochMs(utc(2026, 11, 30, 18)))
        assertEquals(utc(2026, 12, 1, 0), nextUtcMidnightEpochMs(utc(2026, 11, 30, 0)))
        assertEquals(utc(2027, 1, 1, 0), nextUtcMidnightEpochMs(utc(2026, 12, 31, 23)))
    }

    @Test
    fun `the headers set the app key's and the user's counts, a call without a token only the app key's`() {
        val headers = mapOf("x-quota-limit" to "1000", "x-quota-remaining" to "640", "x-app-quota-limit" to "2000", "x-app-quota-remaining" to "1500")
        quota.record(null, headers)
        assertEquals(WeTrakrQuotaState(limit = 2000, remaining = 1500), quota.app.value)
        assertEquals(WeTrakrQuotaState(), quota.user(1))

        quota.record(1, headers + ("x-quota-remaining" to "-12"))
        assertEquals(WeTrakrQuotaState(limit = 1000, remaining = 0), quota.user(1))
        quota.record(1, mapOf("x-quota-limit" to "0", "x-quota-remaining" to "5"))
        assertEquals(WeTrakrQuotaState(limit = 1000, remaining = 0), quota.user(1))
    }

    @Test
    fun `a user's daily refusal pauses that profile alone until the reset`() {
        quota.recordFailure(1, refused(429, "QUOTA_EXCEEDED", mapOf("x-quota-reset" to "21600")))
        val until = clock.now + 21_600_000L
        assertEquals(WeTrakrQuotaState(remaining = 0, pause = WeTrakrPause.USER_QUOTA, pausedUntilEpochMs = until), quota.user(1))
        assertTrue(quota.isPaused(1))
        assertFalse(quota.isPaused(2))
        val thrown = assertThrows(WeTrakrPausedException::class.java) { quota.checkAvailable(1) }
        assertEquals(WeTrakrPause.USER_QUOTA, thrown.reason)
        assertEquals(until, thrown.pausedUntilEpochMs)
        quota.checkAvailable(2)
        quota.checkAvailable(null)

        clock.now = until
        quota.checkAvailable(1)
        assertEquals(WeTrakrQuotaState(), quota.user(1))
    }

    @Test
    fun `the app key's daily refusal and a suspended key stop every profile`() {
        quota.recordFailure(1, refused(429, "APP_QUOTA_EXCEEDED"))
        assertEquals(WeTrakrPause.APP_QUOTA, assertThrows(WeTrakrPausedException::class.java) { quota.checkAvailable(2) }.reason)
        assertEquals(WeTrakrPause.APP_QUOTA, assertThrows(WeTrakrPausedException::class.java) { quota.checkAvailable(null) }.reason)
        assertEquals(utc(2026, 12, 1, 0), quota.app.value.pausedUntilEpochMs)
        assertEquals("an app pause is not the profile's", WeTrakrQuotaState(), quota.user(1))
        clock.now = utc(2026, 12, 1, 0)
        quota.checkAvailable(null)
        assertEquals(WeTrakrQuotaState(), quota.app.value)

        quota.clearApp()
        quota.recordFailure(null, refused(423, null))
        val suspended = assertThrows(WeTrakrPausedException::class.java) { quota.checkAvailable(1) }
        assertEquals(WeTrakrPause.KEY_SUSPENDED, suspended.reason)

        // D7: no reset lifts it; only a new key does.
        clock.now = utc(2027, 6, 1, 0)
        assertTrue(quota.isPaused(1))
        quota.clearApp()
        quota.checkAvailable(1)
        assertEquals(WeTrakrQuotaState(), quota.app.value)
    }

    @Test
    fun `plan limits, VIP-only and other refusals pause nothing, and a daily refusal without a profile pauses no profile`() {
        quota.recordFailure(1, refused(420, "PLAN_LIMIT_REACHED"))
        quota.recordFailure(1, refused(426, "VIP_REQUIRED"))
        quota.recordFailure(1, refused(429, "CONCURRENCY_LIMIT"))
        quota.recordFailure(1, refused(429, null))
        quota.recordFailure(null, refused(429, "QUOTA_EXCEEDED"))
        assertFalse(quota.isPaused(1))
        assertEquals(WeTrakrQuotaState(), quota.app.value)
    }

    @Test
    fun `an implausible reset header falls back to midnight UTC`() {
        quota.recordFailure(1, refused(429, "APP_USER_QUOTA_EXCEEDED", mapOf("x-quota-reset" to "999999")))
        assertEquals(utc(2026, 12, 1, 0), quota.user(1).pausedUntilEpochMs)
        quota.clear(1)
        assertFalse(quota.isPaused(1))
    }
}
