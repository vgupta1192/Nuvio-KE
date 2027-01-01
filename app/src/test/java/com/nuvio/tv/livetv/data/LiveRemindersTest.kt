package com.nuvio.tv.livetv.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.livetv.parse.EpgProgramme
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId

/** Spec 225 D4, D9: a profile's reminder list, and how it follows the guide. */
class LiveRemindersTest {

    private val stores = mutableMapOf<Int, DataStore<Preferences>>()
    private val factory = mockk<ProfileDataStoreFactory>().also { f ->
        every { f.get(any(), "live_tv") } answers { stores.getOrPut(firstArg()) { TestPreferencesDataStore() } }
    }
    private val store = LiveTvUserStore(factory, mockk<ProfileManager>().also { every { it.activeProfileId } returns MutableStateFlow(1) })

    private fun reminder(key: String, startMs: Long, title: String = "Story Time") =
        LiveReminder(key, "s", startMs, startMs + 1_000, title, name = "Toon Town", number = "6", categories = setOf("kids"))

    private suspend fun stored(profileId: Int = 1) = store.remindersFor(profileId).first()

    @Test
    fun `OK sets a reminder, OK again removes it, and each profile has its own`() = runTest {
        val a = reminder("a", 100)
        assertTrue(store.toggleReminder(1, a, nowMs = 0))
        assertTrue(store.toggleReminder(1, reminder("a", 200), nowMs = 0))
        assertEquals(listOf(a, reminder("a", 200)), stored())
        assertTrue(stored(2).isEmpty())
        // The same channel and time under a title the guide reworded meanwhile is the same reminder.
        assertFalse(store.toggleReminder(1, a.copy(title = "Story Time Special"), nowMs = 0))
        assertEquals(listOf(reminder("a", 200)), stored())
    }

    @Test
    fun `a write drops the started ones, and a full list takes no more`() = runTest {
        repeat(LiveReminders.MAX) { assertTrue(store.toggleReminder(1, reminder("a", 100L + it), nowMs = 0)) }
        assertFalse(store.toggleReminder(1, reminder("b", 500), nowMs = 0))
        assertEquals(LiveReminders.MAX, stored().size)
        assertTrue(store.toggleReminder(1, reminder("b", 500), nowMs = 100)) // the first one has started
        assertEquals(listOf(101L, 500L), listOf(stored().first().startMs, stored().last().startMs))
    }

    @Test
    fun `no address is stored, in a key, a title, a name or a category`() = runTest {
        val url = "http://tv.example.net/live/user/pass/101.ts"
        val bad = LiveReminder("s#url:$url", "s", 100, 200, "Toon Hour $url", url, url, setOf("kids", url))
        assertTrue(store.toggleReminder(1, bad, nowMs = 0))
        assertEquals(LiveReminder(ChannelIdentity.m3uKey("s", null, url), "s", 100, 200, categories = setOf("kids")), stored().single())
        assertTrue(stores.getValue(1).data.first().asMap().values.none { "://" in it.toString() })
        assertFalse(store.toggleReminder(1, bad, nowMs = 0)) // found again under its stored key
        assertTrue(stored().isEmpty())
    }

    @Test
    fun `Live TV off, junk, a value of another type and an unreadable file read as no reminders`() = runTest {
        assertTrue(store.toggleReminder(1, reminder("a", 100), nowMs = 0))
        store.setEnabled(1, false)
        assertTrue(stored().isEmpty())
        store.setEnabled(1, true)
        assertEquals(1, stored().size)
        stores[2] = TestPreferencesDataStore(mutablePreferencesOf(stringPreferencesKey("reminders") to "{"))
        assertTrue(stored(2).isEmpty())
        stores[3] = TestPreferencesDataStore(mutablePreferencesOf(booleanPreferencesKey("reminders") to true, stringPreferencesKey("enabled") to "x"))
        assertTrue(stored(3).isEmpty())
        stores[4] = object : TestPreferencesDataStore() {
            override val data = flow<Preferences> { throw IOException("unreadable") }
        }
        assertTrue(stored(4).isEmpty())
    }

    private val zone = ZoneId.of("America/Toronto")
    private fun at(hour: Int, minute: Int = 0, day: Int = 8) =
        LocalDateTime.of(2026, 11, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun programme(startMs: Long, title: String, stopMs: Long = startMs + 1_000) = EpgProgramme(startMs, stopMs, title)

    private fun moved(reminders: List<LiveReminder>, vararg guide: EpgProgramme) =
        LiveReminders.moved(reminders, at(12), zone) { guide.toList() }

    @Test
    fun `a programme moved within its day takes its reminder along, to the nearest time still to come`() {
        val r = reminder("a", at(21))
        val guide = arrayOf(
            programme(at(11), "Story Time"), // past
            programme(at(18), "Story Time"),
            programme(at(20, 30), "Story Time"),
            programme(at(21), "Toon Hour"),
            programme(at(21, day = 9), "Story Time")
        )
        assertEquals(mapOf(r.id to r.copy(startMs = at(20, 30), stopMs = at(20, 30) + 1_000)), moved(listOf(r), *guide))
        // Never on top of another reminder.
        val other = reminder("a", at(20, 30))
        assertEquals(at(18), moved(listOf(r, other), *guide).getValue(r.id).startMs)
        assertEquals(1, moved(listOf(r, other), *guide).size)
    }

    @Test
    fun `a reminder stays when its programme does, and when the guide dropped it, renamed it or lost the channel`() {
        val r = reminder("a", at(21))
        assertTrue(moved(listOf(r), programme(at(20), "Story Time"), programme(at(21), "Story Time")).isEmpty())
        assertEquals(at(23), moved(listOf(r), programme(at(21), "Story Time", stopMs = at(23))).getValue(r.id).stopMs)
        assertTrue(moved(listOf(r), programme(at(21), "Story Time Special")).isEmpty())
        assertTrue(moved(listOf(r), programme(at(21, day = 9), "Story Time")).isEmpty())
        assertTrue(LiveReminders.moved(listOf(r), at(12), zone) { null }.isEmpty())
        // Moved to a time already past: a repeat late that night is not it.
        assertTrue(moved(listOf(reminder("a", at(12, 30))), programme(at(11, 45), "Story Time"), programme(at(23), "Story Time")).isEmpty())
        assertTrue(moved(listOf(reminder("a", at(11))), programme(at(20), "Story Time")).isEmpty()) // started
        assertTrue(moved(listOf(reminder("a", at(21), title = "")), programme(at(20), "")).isEmpty())
    }

    @Test
    fun `moving keeps the others, and one removed meanwhile stays removed`() = runTest {
        val a = reminder("a", 100)
        val b = reminder("b", 100)
        store.toggleReminder(1, a, nowMs = 0)
        store.moveReminders(1, mapOf(a.id to a.copy(startMs = 300, stopMs = 400), b.id to b.copy(startMs = 300, stopMs = 400)))
        assertEquals(listOf(a.copy(startMs = 300, stopMs = 400)), stored())
    }
}
