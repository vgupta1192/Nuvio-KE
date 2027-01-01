package com.nuvio.tv.livetv.data

import com.nuvio.tv.core.player.AspectMode
import java.io.File
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 225 D5: one picture shape per channel, for the whole TV. */
class LiveAspectStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val file get() = File(tmp.root, "aspect.json")

    private fun store(dir: File = tmp.root) = LiveAspectStore(dir, UnconfinedTestDispatcher())

    @Test
    fun `each channel keeps its own shape, and Fit is not stored`() = runTest {
        val first = store()
        assertTrue(first.set("a", AspectMode.FULL_SCREEN))
        assertTrue(first.set("b", AspectMode.STRETCH))
        assertTrue(first.set("b", AspectMode.CINEMA_ZOOM))
        assertTrue(first.set("c", AspectMode.ORIGINAL))
        assertEquals(mapOf("a" to AspectMode.FULL_SCREEN, "b" to AspectMode.CINEMA_ZOOM), store().apply { load() }.modes.value)
        assertTrue(first.set("a", AspectMode.ORIGINAL))
        assertFalse("\"a\"" in file.readText())
        assertEquals(mapOf("b" to AspectMode.CINEMA_ZOOM), store().apply { load() }.modes.value)
    }

    @Test
    fun `a name this build does not know reads as Fit, a damaged file as none`() = runTest {
        file.writeText("""{"version":1,"modes":{"a":"PANORAMA","b":"STRETCH"}}""")
        assertEquals(mapOf("b" to AspectMode.STRETCH), store().apply { load() }.modes.value)
        file.writeText("{")
        assertEquals(emptyMap<String, AspectMode>(), store().apply { load() }.modes.value)
    }

    @Test
    fun `an unwritable file changes nothing`() = runTest {
        val s = store(File(tmp.newFile("not-a-dir"), "livetv"))
        assertFalse(s.set("a", AspectMode.STRETCH))
        assertTrue(s.modes.value.isEmpty())
    }

    @Test
    fun `a channel known by its stream address is stored without it`() = runTest {
        val key = ChannelIdentity.m3uKey("s", null, "http://tv.example.net/live/user/pass/101.ts")
        assertTrue(store().set(key, AspectMode.STRETCH))
        assertFalse("://" in file.readText() || "tv.example.net" in file.readText())
        assertEquals(AspectMode.STRETCH, store().apply { load() }.modes.value[key])
    }
}
