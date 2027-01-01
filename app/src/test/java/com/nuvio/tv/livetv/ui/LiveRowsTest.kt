package com.nuvio.tv.livetv.ui

import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.model.EpgRef
import com.nuvio.tv.livetv.parse.EpgProgramme
import com.nuvio.tv.livetv.parse.EpgSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.random.Random

/** Spec 179 S2: rows and grid rows derived as read give what the eager forms gave (D1). */
class LiveRowsTest {
    private val zone = ZoneId.of("America/Edmonton")
    private val now = LocalDateTime.of(2026, 11, 8, 20, 14).atZone(zone).toInstant().toEpochMilli()
    private val bounds = LiveTvGuideGrid.bounds(now, zone)
    private val tomorrow = com.nuvio.tv.livetv.data.localDayStartMs(now, zone, 1)
    private val hour = 3_600_000L

    private fun ch(key: String, name: String = key, shift: Long = 0L) =
        Channel(key = key, sourceId = "a", name = name, streams = emptyList(), guideShiftMs = shift)

    @Test
    fun `key lookups match a scan, first position for a repeated key`() {
        val channels = listOf(ch("a"), ch("b"), ch("a"), ch("c"))
        val rows = LiveTvModel.rows(channels, emptyMap(), emptyMap(), emptyMap(), now)
        for (key in listOf("a", "b", "c", "zz", null)) {
            assertEquals(key.toString(), channels.indexOfFirst { it.key == key }, rows.indexOfKey(key))
            assertEquals(rows.firstOrNull { it.channel.key == key }, rows.rowOf(key))
        }
        val plain = rows.toList()
        assertEquals(0, plain.indexOfKey("a"))
        assertEquals(3, plain.indexOfKey("c"))
    }

    @Test
    fun `a row is derived when read, with its shown name`() {
        val reads = intArrayOf(0)
        val snapshot = EpgSnapshot(emptyMap(), mapOf("g1" to listOf(EpgProgramme(now - hour, now + hour, "On"))), 0L, Long.MAX_VALUE, true)
        val guides = object : AbstractMap<String, EpgSnapshot>() {
            override val entries = mapOf("g" to snapshot).entries
            override fun get(key: String): EpgSnapshot? = super.get(key).also { reads[0]++ }
        }
        val channels = (0 until 1000).map { ch("k$it", "News $it (720p) [Geo-blocked]") }
        val refs = channels.associate { it.key to EpgRef("g", "g1") }
        val rows = LiveTvModel.rows(channels, emptyMap(), refs, guides, now)
        assertEquals(0, reads[0])
        val row = rows[500]
        assertTrue("one row read ${reads[0]} guides", reads[0] in 1..2)
        assertEquals("On", row.now?.title)
        assertEquals("News 500", row.shownName)
        assertSame(row, rows[500])
    }

    @Test
    fun `a lazy list's keys come without deriving a row (Spec 220 L13-07)`() {
        val guides = object : AbstractMap<String, EpgSnapshot>() {
            override val entries = emptyMap<String, EpgSnapshot>().entries
            override fun get(key: String): EpgSnapshot? = error("a key derived its row")
        }
        val channels = (0 until 300).map { ch("k$it") }
        val rows: List<LiveRow> = LiveTvModel.rows(channels, emptyMap(), channels.associate { it.key to EpgRef("g", "g1") }, guides, now)
        assertEquals(channels.map { it.key }, rows.indices.map(rows::keyAt))

        val plain = LiveTvModel.rows(channels, emptyMap(), emptyMap(), emptyMap(), now).toList()
        assertEquals("k7", plain.keyAt(7))
    }

    @Test
    fun `rows over the same base update now and progress on the minute while sharing shown names`() {
        val minute = 60_000L
        val snapshot = EpgSnapshot(
            emptyMap(),
            mapOf(
                "g1" to listOf(
                    EpgProgramme(now - minute, now + minute, "First"),
                    EpgProgramme(now + minute, now + 3 * minute, "Second")
                ),
                "g2" to listOf(
                    EpgProgramme(now - minute, now + 3 * minute, "Long")
                )
            ),
            0L, Long.MAX_VALUE, true
        )
        val channels = listOf(ch("c1", "News (720p)"), ch("c2", "Sport [HD]"))
        val refs = mapOf("c1" to EpgRef("g", "g1"), "c2" to EpgRef("g", "g2"))
        val base = LiveRows.Base(ShownChannels(channels), emptyMap(), refs, mapOf("g" to snapshot), emptySet(), false)
        val atNow = LiveRows(base, now)
        val atNext = LiveRows(base, now + minute)

        assertEquals("First", atNow[0].now?.title)
        assertEquals(0.5f, atNow[0].progress!!, 1e-6f)
        assertEquals("Second", atNext[0].now?.title)
        assertEquals(0f, atNext[0].progress!!, 1e-6f)
        assertEquals("News", atNow[0].shownName)
        assertSame(atNow[0].shownName, atNext[0].shownName)

        assertEquals(0.25f, atNow[1].progress!!, 1e-6f)
        assertEquals(0.5f, atNext[1].progress!!, 1e-6f)
        assertSame(atNow[1].shownName, atNext[1].shownName)
    }

    @Test
    fun `rows equal by inputs and minute, and by elements against a plain list`() {
        val channels = listOf(ch("a"), ch("b"))
        val base = LiveRows.Base(ShownChannels(channels), emptyMap(), emptyMap(), emptyMap(), emptySet(), false)
        val otherBase = LiveRows.Base(ShownChannels(channels), emptyMap(), emptyMap(), emptyMap(), emptySet(), false)
        assertEquals(LiveRows(base, now), LiveRows(base, now))
        assertEquals(LiveRows(base, now).hashCode(), LiveRows(base, now).hashCode())
        assertNotEquals(LiveRows(base, now), LiveRows(base, now + 60_000))
        assertNotEquals(LiveRows(base, now), LiveRows(otherBase, now))
        val rows = LiveRows(base, now)
        assertEquals(rows.toList(), rows)
        assertEquals(rows, rows.toList())
    }

    @Test
    fun `GuideRows lays out lazily, caches NONE, evicts LRU past 256, and memoises dayData per boundary`() {
        val layoutCalls = HashMap<String, Int>()
        val dayCalls = ArrayList<Pair<Long, Long>>()
        val slot = GuideSlot(EpgProgramme(bounds.startMs, bounds.startMs + hour, "Show"), bounds.startMs, bounds.startMs + hour)
        val grid = GuideRows(
            bounds = bounds,
            layoutOf = { key ->
                layoutCalls[key] = (layoutCalls[key] ?: 0) + 1
                if (key == "none") null else GuideRow("g-$key", listOf(slot))
            },
            hasDataIn = { startMs, endMs ->
                dayCalls += startMs to endMs
                startMs == bounds.startMs
            }
        )

        // Constructing GuideRows does no layout or day-data work.
        assertTrue(layoutCalls.isEmpty())
        assertTrue(dayCalls.isEmpty())

        // row(k) then guideId(k) lays out once.
        assertEquals(listOf(slot), grid.row("k0"))
        assertEquals("g-k0", grid.guideId("k0"))
        assertEquals(1, layoutCalls["k0"])

        // A guide-less/unshown key is laid out once (NONE cached).
        assertTrue(grid.row("none").isEmpty())
        assertNull(grid.guideId("none"))
        assertTrue(grid.row("none").isEmpty())
        assertEquals(1, layoutCalls["none"])

        // Reading > 256 distinct keys evicts the least recently read while keeping recently read keys cached.
        // Cache already holds k0 and none (2 entries); fill to 256 with k1..k254.
        for (i in 1..254) assertEquals("g-k$i", grid.guideId("k$i"))
        // Touch k0 so none becomes the least recently read, then touch none so k1 becomes the least recently read.
        assertEquals(listOf(slot), grid.row("k0"))
        assertNull(grid.guideId("none"))
        assertEquals(1, layoutCalls["k0"])
        assertEquals(1, layoutCalls["none"])
        // Reading k255 pushes size past 256 and evicts k1 (LRU).
        assertEquals("g-k255", grid.guideId("k255"))
        // Recently read k0 stays cached; evicted k1 is laid out again.
        assertEquals(listOf(slot), grid.row("k0"))
        assertEquals(1, layoutCalls["k0"])
        assertEquals(listOf(slot), grid.row("k1"))
        assertEquals(2, layoutCalls["k1"])

        // dayData(t) calls hasDataIn once per distinct t (today + tomorrow) and again when t changes.
        assertEquals(true to false, grid.dayData(tomorrow))
        assertEquals(listOf(bounds.startMs to tomorrow, tomorrow to bounds.endMs), dayCalls)
        assertEquals(true to false, grid.dayData(tomorrow))
        assertEquals(2, dayCalls.size)

        val shifted = tomorrow + hour
        assertEquals(true to false, grid.dayData(shifted))
        assertEquals(
            listOf(bounds.startMs to tomorrow, tomorrow to bounds.endMs, bounds.startMs to shifted, shifted to bounds.endMs),
            dayCalls
        )
    }

    @Test
    fun `grid rows laid out as read and the day chips match the eager layout`() {
        val rnd = Random(179)
        val titles = listOf("News", "Film", "No Data", " no data ", "Sport")
        repeat(300) {
            val epgIds = (0 until 8).map { "e$it" }
            val programmes = epgIds.associateWith {
                List(rnd.nextInt(0, 12)) {
                    val start = bounds.startMs - 6 * hour + rnd.nextLong(0, 60) * 30 * 60_000L
                    val mins = listOf(-30, 0, 15, 30, 60, 90, 240, 600)[rnd.nextInt(8)]
                    EpgProgramme(start, start + mins * 60_000L, titles[rnd.nextInt(titles.size)])
                }.let { list -> list + list.take(rnd.nextInt(0, 3)) }
            }
            val snapshot = EpgSnapshot(emptyMap(), programmes, bounds.startMs - 12 * hour, bounds.endMs, true)
            val shifts = listOf(0L, hour, -hour, 24 * hour)
            val channels = (0 until 10).map { ch("c$it", shift = shifts[rnd.nextInt(shifts.size)]) }
            val refs = channels.filter { rnd.nextInt(5) > 0 }.associate {
                it.key to EpgRef(if (rnd.nextInt(8) == 0) "missing" else "g", if (rnd.nextInt(8) == 0) "nope" else epgIds[rnd.nextInt(epgIds.size)])
            }
            val guides = mapOf("g" to snapshot)
            val lazy = LiveTvGuideGrid.rows(channels, refs, guides, bounds)

            // The eager layout this replaced (pre-Spec-179 LiveTvGuideGrid.rows and the view's day-chip check).
            val eager = HashMap<String, GuideRow>()
            for (c in channels) {
                val ref = refs[c.key] ?: continue
                val guide = guides[ref.epgSourceId] ?: continue
                val list = guide.programmesOf(ref.epgChannelId, c.guideShiftMs) ?: continue
                LiveTvGuideGrid.layout(list, bounds).takeIf { it.isNotEmpty() }?.let { eager[c.key] = GuideRow(ref.epgSourceId, it) }
            }
            for (c in channels + ch("unshown")) {
                assertEquals(eager[c.key]?.slots.orEmpty(), lazy.row(c.key))
                assertEquals(eager[c.key]?.guideId, lazy.guideId(c.key))
            }
            val slots = channels.map { eager[it.key]?.slots.orEmpty() }
            val expected = LiveTvGuideGrid.hasData(slots, bounds.startMs, tomorrow) to LiveTvGuideGrid.hasData(slots, tomorrow, bounds.endMs)
            assertEquals(expected, lazy.dayData(tomorrow))
            assertEquals(expected, GuideRows(bounds, eager).dayData(tomorrow))
        }
    }

    @Test
    fun `country names are memoised by code`() {
        val saved = java.util.Locale.getDefault()
        java.util.Locale.setDefault(java.util.Locale.ENGLISH)
        try {
            val india = LiveTvModel.countryName("in")
            assertEquals("India", india)
            assertSame(india, LiveTvModel.countryName("in"))

            val unknown = LiveTvModel.countryName("qq1")
            assertEquals("QQ1", unknown)
            assertSame(unknown, LiveTvModel.countryName("qq1"))
        } finally {
            java.util.Locale.setDefault(saved)
        }
    }
}
