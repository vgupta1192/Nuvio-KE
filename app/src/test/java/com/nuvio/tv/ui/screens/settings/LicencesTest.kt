package com.nuvio.tv.ui.screens.settings

import com.nuvio.tv.MainDispatcherRule
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Spec 163 U1b: the licences list parsed from the shipped THIRD_PARTY_NOTICES.md, and the list/page view model. */
class LicencesTest {

    @get:Rule
    val main = MainDispatcherRule()

    private val dir = listOf(File("src/main/assets/$LICENCES_DIR"), File("app/src/main/assets/$LICENCES_DIR")).first { it.isDirectory }

    private val available: Set<String> = buildSet {
        dir.listFiles().orEmpty().forEach { file ->
            if (file.isDirectory) {
                add("${file.name}/")
                file.listFiles().orEmpty().forEach { add("${file.name}/${it.name}") }
            } else {
                add(file.name)
            }
        }
    }

    private val groups by lazy { parseNotices(File(dir, NOTICES_FILE).readText(), available) }
    private fun entry(name: String) = groups.flatMap { it.entries }.single { it.name == name }

    @Test
    fun `the groups and their order are the file's`() {
        assertEquals(
            listOf("Fonts", "Native libraries", "Source files", "Java libraries", "Images", "Data"),
            groups.map { it.title },
        )
        assertEquals(listOf("Inter", "Open Sans", "libass fallback fonts"), groups[0].entries.take(3).map { it.name })
    }

    @Test
    fun `each row reads version and licence as the mockup draws them`() {
        assertEquals("4.001 · SIL Open Font License 1.1", entry("Inter").line())
        assertEquals("4.004 · SIL Open Font License 1.1", entry("DM Sans").line())
        assertEquals("4.000, modified · SIL Open Font License 1.1", entry("Noto Nastaliq Urdu").line())
        assertEquals(listOf("OFL-1.1_NotoNastaliqUrdu.txt"), entry("Noto Nastaliq Urdu").files)
        assertEquals("7.0.2 · LGPL-2.1-or-later", entry("FFmpeg").line())
        assertEquals("MatriX.152 · GPL-3.0", entry("TorrServer").line())
        assertEquals("b102992 · GPL-3.0", entry("Nuvio Usenet engine").line())
        assertEquals("1.8.0, modified · Apache-2.0", entry("AndroidX Media3").line())
        assertEquals("0.1.12 · GPL-3.0", entry("mpv-android-lib").line())
        assertEquals("GPL-3.0-only", entry("ffmpeg-decoder-downmix").line())
        assertEquals("SIL Open Font License 1.1", entry("mpv subtitle fallback font").line())
        assertEquals("Mozilla Public License 2.0", entry("Mozilla CA certificate bundle").line())
        assertEquals("1.0.1 / 1.1.7 · Apache-2.0", entry("AndroidX Graphics Path and AndroidX DataStore").line())
        assertEquals("", entry("TMDB").line())
        assertEquals("SIL Open Font License 1.1", entry("libass fallback fonts").line())
        assertEquals(listOf("OFL-1.1_OpenSans.txt"), entry("libass fallback fonts").files)
        assertEquals("1.9.1-0.11.0 · GPL-3.0", entry("nextlib-mediainfo").line())
        assertEquals(listOf("CC-BY-3.0.txt"), entry("Tears of Steel").files)
        // The entries that name no licence file (recorded in Spec 163 U1b): any new miss fails here.
        assertEquals(
            setOf("TMDB"),
            groups.flatMap { it.entries }.filter { it.licence.isEmpty() }.map { it.name }.toSet(),
        )
    }

    @Test
    fun `an entry names its licence files once each, a named folder bringing all of its files`() {
        val engine = entry("Nuvio Usenet engine")
        assertEquals(listOf("usenet-engine/NOTICE.md", "GPL-3.0.txt"), engine.files.take(2))
        val folder = available.filter { it.startsWith("usenet-engine/") && !it.endsWith("/") }.toSet()
        assertTrue(engine.files.containsAll(folder))
        assertEquals(engine.files.size, engine.files.toSet().size)
        assertEquals(listOf("OFL-1.1_Inter.txt"), entry("Inter").files)
        assertTrue("every file exists", groups.flatMap { it.entries }.flatMap { it.files }.all { File(dir, it).isFile })
        assertTrue("no markdown marks", groups.flatMap { it.entries }.none { "**" in it.notice || "`" in it.notice })
    }

    @Test
    fun `the page shows the notice, the file list and each text, and skips a file it can't read`() {
        val inter = entry("Inter")
        val engine = entry("Nuvio Usenet engine")
        val vm = LicencesViewModel(
            readNotices = { groups },
            readFile = { if (it == "GPL-3.0.txt") throw IOException("gone") else "TEXT OF $it" },
        )
        vm.openList()
        main.dispatcher.scheduler.runCurrent()
        assertEquals(LicencesState.Loaded(groups), vm.list.value)
        vm.openPage(engine)
        assertNull(vm.page.value!!.texts)
        main.dispatcher.scheduler.runCurrent()
        val page = vm.page.value!!
        assertEquals(engine.files.size - 1, page.texts!!.size)
        val body = licenceBody(page, "Licence texts").text
        assertTrue(body.startsWith("Nuvio Usenet engine (commit b10299213fa8d9c04bd54c1c7db3250b98ea6d39"))
        assertTrue("TEXT OF usenet-engine/NOTICE.md" in body)
        assertTrue("TEXT OF GPL-3.0.txt" !in body)
        vm.closePage()
        assertNull(vm.page.value)
        assertEquals(engine, vm.lastOpened)
        vm.closeList()
        assertNull(vm.lastOpened)
        vm.openPage(inter)
        main.dispatcher.scheduler.runCurrent()
        assertEquals(listOf("OFL-1.1_Inter.txt" to "TEXT OF OFL-1.1_Inter.txt"), vm.page.value!!.texts)
    }

    @Test
    fun `a notices file that can't be read shows the failure, and Try again reads it again`() {
        var fail = true
        val vm = LicencesViewModel(readNotices = { if (fail) throw IOException("x") else groups }, readFile = { "" })
        vm.openList()
        main.dispatcher.scheduler.runCurrent()
        assertEquals(LicencesState.Failed, vm.list.value)
        fail = false
        vm.retry()
        main.dispatcher.scheduler.runCurrent()
        assertTrue(vm.list.value is LicencesState.Loaded)
    }
}
