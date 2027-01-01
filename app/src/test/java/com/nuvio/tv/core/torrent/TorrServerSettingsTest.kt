package com.nuvio.tv.core.torrent

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 221 (D6): TorrServer starts with its two home-network features off, whatever its settings file holds. */
class TorrServerSettingsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val file get() = File(folder.root, "settings.json")
    private fun saved(): JSONObject = JSONObject(file.readText()).getJSONObject("BitTorr")

    private fun assertLanOff() {
        assertFalse(saved().getBoolean("EnableBonjour"))
        assertFalse(saved().getBoolean("EnableLPD"))
    }

    @Test
    fun `a first start gets both off and TorrServer's own non-zero defaults`() {
        TorrServerBinary.turnOffLanFeatures(folder.root)
        assertLanOff()
        assertEquals(67_108_864, saved().getInt("CacheSize"))
        assertEquals(95, saved().getInt("ReaderReadAHead"))
        assertEquals(1, saved().getInt("RetrackersMode"))
        assertTrue(saved().getBoolean("StoreSettingsInJson"))
    }

    @Test
    fun `a file from before the settings existed keeps its other values`() {
        file.writeText("""{"BitTorr":{"CacheSize":1234,"RetrackersMode":2},"Other":{"a":1}}""")
        TorrServerBinary.turnOffLanFeatures(folder.root)
        assertLanOff()
        assertEquals(1234, saved().getInt("CacheSize"))
        assertEquals(2, saved().getInt("RetrackersMode"))
        assertFalse(saved().has("PreloadCache"))
        assertEquals(1, JSONObject(file.readText()).getJSONObject("Other").getInt("a"))
    }

    @Test
    fun `features TorrServer turned on are turned off again`() {
        file.writeText("""{"BitTorr":{"EnableBonjour":true,"EnableLPD":false}}""")
        TorrServerBinary.turnOffLanFeatures(folder.root)
        assertLanOff()
    }

    @Test
    fun `a file with both off already is not rewritten`() {
        val text = """{ "BitTorr": {"EnableLPD": false,   "EnableBonjour": false} }"""
        assertEquals(text, TorrServerBinary.settingsWithLanOff(text))
    }

    @Test
    fun `a damaged file is replaced by a first start's`() {
        for (damaged in listOf("", "{\"BitTorr\":{\"CacheSi", "[]", "{\"BitTorr\":null}")) {
            file.writeText(damaged)
            TorrServerBinary.turnOffLanFeatures(folder.root)
            assertLanOff()
            assertEquals(damaged, 67_108_864, saved().getInt("CacheSize"))
        }
    }

    @Test
    fun `a failed write keeps the file and the next start tries again`() {
        val old = """{"BitTorr":{"CacheSize":1234}}"""
        file.writeText(old)
        File(folder.root, "settings.json.tmp").mkdir() // writing it fails
        TorrServerBinary.turnOffLanFeatures(folder.root)
        assertEquals(old, file.readText())

        TorrServerBinary.turnOffLanFeatures(folder.root)
        assertLanOff()
        assertEquals(1234, saved().getInt("CacheSize"))
    }
}
