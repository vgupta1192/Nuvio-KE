package com.nuvio.tv.livetv.data

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HiddenChannelStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun store(dir: File = tmp.root) = HiddenChannelStore(dir, UnconfinedTestDispatcher())

    @Test
    fun `hide and unhide persist across instances`() = runTest {
        val first = store()
        assertTrue(first.setHidden("a", true))
        assertTrue(first.setHidden("b", true))
        assertTrue(first.setHidden("a", false))
        val second = store()
        second.load()
        assertEquals(setOf("b"), second.keys.value)
    }

    @Test
    fun `a file that cannot be read says so until it is written again`() = runTest {
        assertFalse(store().apply { load() }.unreadable) // none yet
        File(tmp.root, "hidden.json").writeText("{")
        val s = store().apply { load() }
        assertTrue(s.unreadable && s.keys.value.isEmpty())
        assertTrue(s.setHidden("a", true))
        assertFalse(s.unreadable)
    }

    @Test
    fun `an unwritable file changes nothing`() = runTest {
        val blocker = tmp.newFile("not-a-dir")
        val s = store(File(blocker, "livetv"))
        assertFalse(s.setHidden("a", true))
        assertEquals(emptySet<String>(), s.keys.value)
    }

    @Test
    fun `a file with addresses in its keys reads without them and is saved so at the next edit`() = runTest {
        val url = "http://tv.example.net/live/user/pass/101.ts"
        val file = File(tmp.root, "hidden.json").apply { writeText("""{"version":1,"keys":["s#url:$url","s#id:a"]}""") }
        val s = store()
        s.load()
        assertEquals(setOf(ChannelIdentity.m3uKey("s", null, url), "s#id:a"), s.keys.value)
        assertTrue(url in file.readText()) // a load never writes
        assertTrue(s.setHidden("s#id:b", true))
        assertFalse("://" in file.readText())
        assertEquals(s.keys.value, store().apply { load() }.keys.value) // a second read finds the same channels
        assertTrue(s.setHidden(ChannelIdentity.m3uKey("s", null, url), false))
        assertEquals(setOf("s#id:a", "s#id:b"), s.keys.value)
    }
}
