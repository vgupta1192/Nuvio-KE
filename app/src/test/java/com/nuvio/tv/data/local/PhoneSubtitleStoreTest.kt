package com.nuvio.tv.data.local

import android.app.Application
import com.nuvio.tv.domain.model.Subtitle
import java.io.File
import java.nio.charset.Charset
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Spec 222 X3-09: one sent file per title, checked and kept as UTF-8, the oldest dropped at the limits. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneSubtitleStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var nowMillis = 1_000L
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(nowMillis++)
    }

    private fun dir() = File(tmp.root, PhoneSubtitleStore.FOLDER)
    private fun store() = PhoneSubtitleStore(dir(), clock, Dispatchers.Unconfined)
    private fun stored() = dir().list().orEmpty().toList()

    private fun srt(line: String = "Hello there") = "1\r\n00:00:01,000 --> 00:00:04,000\r\n$line\r\n\r\n".toByteArray()

    private suspend fun PhoneSubtitleStore.addOk(
        videoId: String,
        name: String = "Film.srt",
        bytes: ByteArray = srt(),
        profileId: Int = 1
    ): Subtitle = (add(profileId, videoId, name, bytes) as PhoneSubtitleAddResult.Added).subtitle

    private fun Subtitle.text() = File(localFile!!).readText()

    @Test
    fun `a sent file is found for its title alone, after a restart too`() = runTest {
        assertNull(store().find("tt1:1:3"))
        val added = store().addOk("tt1:1:3", "Tears.of.Steel.ur.srt")
        assertEquals("Tears.of.Steel.ur.srt", added.releaseName)
        assertTrue(added.url, added.url.endsWith(".srt"))
        assertEquals("", added.lang)
        assertEquals("", added.addonName)
        assertEquals(added, store().find("tt1:1:3"))
        assertNull(store().find("tt1:1:4"))
        assertFalse("the title's id stays out of the name", stored().single().contains("tt1"))
    }

    @Test
    fun `a new file for a title replaces the old one, whoever sends it`() = runTest {
        val store = store()
        val first = store.addOk("tt1", "a.srt", srt("one"), profileId = 2)
        val other = store.addOk("tt2")
        val second = store.addOk("tt1", "b.vtt", "WEBVTT\n\n00:01.000 --> 00:02.000\ntwo\n".toByteArray(), profileId = 3)
        assertNotEquals(first.url, second.url)
        assertFalse(File(first.localFile!!).exists())
        assertEquals(second, store.find("tt1"))
        assertEquals(other, store.find("tt2"))
        assertEquals(2, stored().size)
    }

    @Test
    fun `the newest file wins with an older one left behind, and with the clock set back`() = runTest {
        val store = store()
        val first = store.addOk("tt1", bytes = srt("one"))
        val firstFile = File(first.localFile!!)
        nowMillis = 5
        val second = store.addOk("tt1", bytes = srt("two"))
        firstFile.writeBytes(srt("one")) // its delete had failed
        assertEquals(second, store().find("tt1"))
        assertTrue("two" in second.text())
    }

    @Test
    fun `only a subtitle the player can read is kept`() = runTest {
        val store = store()
        listOf("a.zip", "a.txt", "a", ".srt", "srt", "a.srt.exe").forEach {
            assertEquals(it, PhoneSubtitleAddResult.NotASubtitle, store.add(1, "tt1", it, srt()))
        }
        val blankLine = "1\n00:00:01,000 --> 00:00:04,000\n \n".toByteArray()
        listOf(ByteArray(0), "just text".toByteArray(), ByteArray(4_000) { (it * 31).toByte() }, blankLine).forEach {
            assertEquals(PhoneSubtitleAddResult.Unreadable, store.add(1, "tt1", "a.srt", it))
        }
        assertEquals(PhoneSubtitleAddResult.TooBig, store.add(1, "tt1", "a.srt", ByteArray(PhoneSubtitleStore.MAX_BYTES + 1)))
        assertEquals(emptyList<String>(), stored())
        assertNull(store.find("tt1"))
    }

    @Test
    fun `each type is read`() = runTest {
        val ass = """
            [Script Info]
            ScriptType: v4.00+

            [V4+ Styles]
            Format: Name, Fontname, Fontsize
            Style: Default,Arial,20

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,Hello
        """.trimIndent().toByteArray()
        val store = store()
        assertTrue(store.addOk("1", "a.ASS", ass).url.endsWith(".ass"))
        assertTrue(store.addOk("2", "a.ssa", ass).url.endsWith(".ssa"))
        assertTrue(store.addOk("3", "a.Vtt", "WEBVTT\n\n00:01.000 --> 00:02.000\nHi\n".toByteArray()).url.endsWith(".vtt"))
    }

    @Test
    fun `an old Arabic file is kept as UTF-8`() = runTest {
        val line = "\u0644\u0645 \u0623\u0639\u062F \u0623\u0639\u0631\u0641 \u0645\u0627\u0630\u0627 \u0623\u0641\u0639\u0644 \u0641\u064A \u0647\u0630\u0627 \u0627\u0644\u0645\u0643\u0627\u0646 \u0627\u0644\u0622\u0646"
        val bytes = (1..20).joinToString("") { "$it\r\n00:00:%02d,000 --> 00:00:%02d,900\r\n$line\r\n\r\n".format(it, it) }
            .toByteArray(Charset.forName("windows-1256"))
        assertTrue(line in store().addOk("tt1", bytes = bytes).text())
    }

    @Test
    fun `text garbled before it was sent is kept repaired`() = runTest {
        assertTrue(store().addOk("tt1", bytes = srt("It\u00E2\u20AC\u2122s here")).text().contains("s here"))
        assertFalse(store().find("tt1")!!.text().contains("\u00E2\u20AC"))
    }

    @Test
    fun `hostile names stay in the folder and never change what is read`() = runTest {
        val store = store()
        val names = listOf("../../../evil.srt", "..\\..\\evil.srt", "a\u0000/b\nc.srt", "What? #1.srt", "p9-x-1-.srt", "\uD83D\uDE00".repeat(200) + ".srt")
        names.forEachIndexed { i, name ->
            val added = store.addOk("v$i", name)
            assertEquals(dir().canonicalFile, File(added.localFile!!).canonicalFile.parentFile)
            assertTrue(File(added.localFile!!).name.toByteArray().size < 255)
            assertTrue(added.url.endsWith(".srt"))
            assertEquals(added, store.find("v$i"))
        }
        assertEquals(names.size, stored().size)
        assertEquals(1, tmp.root.list()!!.size)
    }

    @Test
    fun `the oldest files go over the count, never the new one`() = runTest {
        val store = store()
        repeat(PhoneSubtitleStore.MAX_FILES) { store.addOk("v$it") }
        assertEquals(PhoneSubtitleStore.MAX_FILES, stored().size)
        store.addOk("v0") // a replacement: nothing else goes, and v0 is now the newest
        assertEquals(PhoneSubtitleStore.MAX_FILES, stored().size)
        store.addOk("new")
        assertEquals(PhoneSubtitleStore.MAX_FILES, stored().size)
        assertNull(store.find("v1"))
        listOf("v0", "v2", "new").forEach { assertTrue(it, store.find(it) != null) }
    }

    @Test
    fun `the oldest files go over the total size`() = runTest {
        val store = store()
        store.addOk("old")
        // Written straight to the folder: stand-ins for files of the largest size.
        val big = (0 until 5).map { store.addOk("big$it") }
        big.forEach { java.io.RandomAccessFile(it.localFile!!, "rw").use { file -> file.setLength(10L * 1024 * 1024) } }
        store.addOk("new")
        assertNull(store.find("old"))
        assertNull(store.find("big0"))
        assertTrue(store.find("big1") != null)
        assertTrue(store.find("new") != null)
    }

    @Test
    fun `a leftover tmp is never found and goes with the next add`() = runTest {
        val store = store()
        val added = store.addOk("tt1")
        val leftover = File(added.localFile!!.replaceAfterLast('-', "x").removeSuffix("-x") + ".tmp").apply { writeText("half") }
        val stranger = File(dir(), "notes.srt").apply { writeText("x") }
        assertEquals(added, store.find("tt1"))
        store.addOk("tt2")
        assertFalse(leftover.exists())
        assertTrue(stranger.exists())
    }

    @Test
    fun `an unwritable folder answers failed`() = runTest {
        dir().writeText("a file where the folder should be")
        assertEquals(PhoneSubtitleAddResult.Failed, store().add(1, "tt1", "a.srt", srt()))
        assertNull(store().find("tt1"))
    }

    @Test
    fun `a removed profile takes only the files it sent`() = runTest {
        val store = store()
        store.addOk("a", profileId = 1)
        store.addOk("b", profileId = 2)
        store.addOk("c", profileId = 22)
        File(dir(), "p2-left.tmp").writeText("x")
        deletePhoneSubtitlesOf(tmp.root, 2)
        assertNull(store.find("b"))
        assertTrue(store.find("a") != null && store.find("c") != null)
        assertEquals(2, stored().size)
        deletePhoneSubtitlesOf(File(tmp.root, "missing"), 2)
    }
}
