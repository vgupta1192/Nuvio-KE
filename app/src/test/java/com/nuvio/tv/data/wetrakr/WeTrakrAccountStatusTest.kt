package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.R
import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 166 W3a (D6, mockup A2-A4): the account status box from WeTrakr's two allowances. */
class WeTrakrAccountStatusTest {

    private val now = Calendar.getInstance(TimeZone.getTimeZone("UTC")).run {
        clear()
        set(2026, 11, 3, 18, 0, 0)
        timeInMillis
    }
    private val midnight = nextUtcMidnightEpochMs(now)

    @Test
    fun `nothing to show before any counted reply`() {
        assertNull(weTrakrAccountStatus(WeTrakrQuotaState(), WeTrakrQuotaState(), now))
    }

    @Test
    fun `A2 the account's allowance first, the app key's second, both resetting at midnight UTC`() {
        val status = weTrakrAccountStatus(
            WeTrakrQuotaState(limit = 1000, remaining = 688),
            WeTrakrQuotaState(limit = 2000, remaining = 1412),
            now
        )!!
        assertEquals(1000, status.limit)
        assertEquals(688, status.remaining)
        assertEquals(midnight, status.resetsAtEpochMs)
        assertFalse(status.isPaused(now))
        assertFalse(status.keyOff)
        val second = status.second!!
        assertEquals(R.string.wetrakr_quota_app_key, second.label)
        assertEquals(R.string.wetrakr_quota_shared, second.sharedNote)
        assertEquals(2000, second.limit)
        assertEquals(1412, second.remaining)
        assertFalse(second.spent)
    }

    @Test
    fun `only the app key counted so far still shows the box`() {
        val status = weTrakrAccountStatus(WeTrakrQuotaState(), WeTrakrQuotaState(limit = 2000, remaining = 1999), now)!!
        assertNull(status.limit)
        assertEquals(1999, status.second!!.remaining)
    }

    @Test
    fun `A3 the app key's spent day pauses with the app key marked as the spent one`() {
        val status = weTrakrAccountStatus(
            WeTrakrQuotaState(limit = 1000, remaining = 412),
            WeTrakrQuotaState(limit = 2000, remaining = 0, pause = WeTrakrPause.APP_QUOTA, pausedUntilEpochMs = midnight),
            now
        )!!
        assertTrue(status.isPaused(now))
        assertEquals(midnight, status.resetsAtEpochMs)
        assertEquals(412, status.remaining)
        assertTrue(status.second!!.spent)
    }

    @Test
    fun `the account's spent day pauses with the account as the spent one`() {
        val until = now + 3_600_000L
        val status = weTrakrAccountStatus(
            WeTrakrQuotaState(limit = 1000, remaining = 0, pause = WeTrakrPause.USER_QUOTA, pausedUntilEpochMs = until),
            WeTrakrQuotaState(limit = 2000, remaining = 900),
            now
        )!!
        assertEquals(until, status.pausedUntilEpochMs)
        assertEquals(until, status.resetsAtEpochMs)
        assertFalse(status.second!!.spent)
    }

    @Test
    fun `an app key pause that has ended gives way to the account's live pause and its reset`() {
        val until = now + 3_600_000L
        val status = weTrakrAccountStatus(
            WeTrakrQuotaState(limit = 1000, remaining = 0, pause = WeTrakrPause.USER_QUOTA, pausedUntilEpochMs = until),
            WeTrakrQuotaState(limit = 2000, remaining = 0, pause = WeTrakrPause.APP_QUOTA, pausedUntilEpochMs = now - 1),
            now
        )!!
        assertTrue(status.isPaused(now))
        assertEquals(until, status.pausedUntilEpochMs)
        assertFalse(status.second!!.spent)
    }

    @Test
    fun `a pause that has ended leaves no pause and the next midnight as the reset`() {
        val status = weTrakrAccountStatus(
            WeTrakrQuotaState(limit = 1000, remaining = 0, pause = WeTrakrPause.USER_QUOTA, pausedUntilEpochMs = now - 1),
            WeTrakrQuotaState(limit = 2000, remaining = 5),
            now
        )!!
        assertFalse(status.isPaused(now))
        assertEquals(midnight, status.resetsAtEpochMs)
    }

    @Test
    fun `both allowances spent read 0 on both`() {
        val status = weTrakrAccountStatus(
            WeTrakrQuotaState(limit = 1000, remaining = 300, pause = WeTrakrPause.USER_QUOTA, pausedUntilEpochMs = midnight),
            WeTrakrQuotaState(limit = 2000, remaining = 0, pause = WeTrakrPause.APP_QUOTA, pausedUntilEpochMs = midnight),
            now
        )!!
        assertEquals(0, status.remaining)
        assertTrue(status.second!!.spent)
    }

    @Test
    fun `a turned-off key wins over the account's live pause`() {
        val status = weTrakrAccountStatus(
            WeTrakrQuotaState(limit = 1000, remaining = 0, pause = WeTrakrPause.USER_QUOTA, pausedUntilEpochMs = midnight),
            WeTrakrQuotaState(pause = WeTrakrPause.KEY_SUSPENDED, pausedUntilEpochMs = Long.MAX_VALUE),
            now
        )!!
        assertTrue(status.keyOff)
        assertNull(status.second)
    }

    @Test
    fun `A4 a turned-off key shows no counts, only that the key is off`() {
        val status = weTrakrAccountStatus(
            WeTrakrQuotaState(limit = 1000, remaining = 500),
            WeTrakrQuotaState(limit = 2000, remaining = 100, pause = WeTrakrPause.KEY_SUSPENDED, pausedUntilEpochMs = Long.MAX_VALUE),
            now
        )!!
        assertTrue(status.keyOff)
        assertNull(status.limit)
        assertNull(status.second)
        assertTrue(status.isPaused(now))
    }
}
