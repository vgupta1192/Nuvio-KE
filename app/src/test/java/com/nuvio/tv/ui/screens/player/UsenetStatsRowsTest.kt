package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.player.UsenetLiveStats
import com.nuvio.tv.core.player.UsenetServerStats
import com.nuvio.tv.core.player.usenetStreamFailureKind
import com.nuvio.tv.core.util.RealUiStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 163 U5: the stats panel's Usenet section as drawn in mockup v1 (D34). */
class UsenetStatsRowsTest {

    private fun server(
        host: String,
        backup: Boolean = false,
        articles: Long = 0,
        bytes: Long = 0,
        missing: Long = 0,
        errors: Long = 0,
        ttfbMs: Long? = null,
    ) = UsenetServerStats(host, backup, articles, bytes, missing, errors, ttfbMs)

    private fun rows(vararg servers: UsenetServerStats, failure: String? = null) =
        usenetStatsRows(UsenetLiveStats(servers.toList(), failure), RealUiStrings).associateBy { it.label }

    @Test
    fun `a healthy session shows servers, articles fetched and first byte, no errors`() {
        val rows = rows(server("news.eweka.nl", articles = 18_412, bytes = 1, ttfbMs = 84))
        assertEquals(listOf(StatsLabel.SERVERS, StatsLabel.ARTICLES, StatsLabel.FIRST_BYTE), rows.keys.toList())
        assertEquals("news.eweka.nl", rows.getValue(StatsLabel.SERVERS).value)
        assertEquals("100% · 18,412 fetched", rows.getValue(StatsLabel.ARTICLES).value)
        assertEquals(StatsDot.GOOD, rows.getValue(StatsLabel.ARTICLES).dot)
        assertEquals("84 ms", rows.getValue(StatsLabel.FIRST_BYTE).value)
        assertEquals(StatsDot.NONE, rows.getValue(StatsLabel.FIRST_BYTE).dot)
        assertTrue(buildStatsSections(rows.values.toList()).all { it.group == StatsGroup.USENET })
    }

    @Test
    fun `missing articles turn amber and errors name the failing server`() {
        val rows = rows(
            server("news.eweka.nl", articles = 15_000, bytes = 900, missing = 31, ttfbMs = 112),
            server("news.usenetexpress.com", backup = true, articles = 1, bytes = 10, errors = 4),
        )
        assertEquals("news.eweka.nl + 1 backup", rows.getValue(StatsLabel.SERVERS).value)
        assertEquals("99.7% · 31 missing", rows.getValue(StatsLabel.ARTICLES).value)
        assertEquals(StatsDot.WARN, rows.getValue(StatsLabel.ARTICLES).dot)
        assertEquals("4 · news.usenetexpress.com", rows.getValue(StatsLabel.ERRORS).value)
        assertEquals(StatsDot.WARN, rows.getValue(StatsLabel.ERRORS).dot)
    }

    @Test
    fun `completion is floored so one missing article never reads as 100 percent`() {
        assertEquals("99.9% · 1 missing", rows(server("a", articles = 100_000, missing = 1)).getValue(StatsLabel.ARTICLES).value)
    }

    @Test
    fun `a slow first byte turns amber at the threshold`() {
        assertEquals(StatsDot.NONE, rows(server("a", ttfbMs = 299)).getValue(StatsLabel.FIRST_BYTE).dot)
        assertEquals(StatsDot.WARN, rows(server("a", ttfbMs = 300)).getValue(StatsLabel.FIRST_BYTE).dot)
    }

    @Test
    fun `a stopped release turns red and says why`() {
        val rows = rows(server("news.eweka.nl", articles = 17_000, missing = 512, errors = 37, ttfbMs = 96), failure = "provider-quota")
        assertEquals(StatsDot.BAD, rows.getValue(StatsLabel.ARTICLES).dot)
        assertEquals("37 · quota reached", rows.getValue(StatsLabel.ERRORS).value)
        assertEquals(StatsDot.BAD, rows.getValue(StatsLabel.ERRORS).dot)
    }

    @Test
    fun `the busiest main server is named and other mains counted`() {
        val rows = rows(server("a", bytes = 5), server("b", bytes = 50), server("c", backup = true, bytes = 500))
        assertEquals("b + 1 + 1 backup", rows.getValue(StatsLabel.SERVERS).value)
    }

    @Test
    fun `nothing yet is no section and no row without data`() {
        assertTrue(usenetStatsRows(UsenetLiveStats(emptyList(), null), RealUiStrings).isEmpty())
        assertEquals(listOf(StatsLabel.SERVERS), rows(server("a")).keys.toList())
    }

    @Test
    fun `failure kinds read in short words and unknown ones as sent`() {
        assertEquals("articles missing", usenetFailureWords("missing-article", RealUiStrings))
        assertEquals("too many missing", usenetFailureWords("hole-limit", RealUiStrings))
        assertEquals("damaged articles", usenetFailureWords("invalid-article", RealUiStrings))
        assertEquals("sign-in refused", usenetFailureWords("provider-authentication", RealUiStrings))
        assertEquals("empty release", usenetFailureWords("blank-content", RealUiStrings))
        assertEquals("something-new", usenetFailureWords("something-new", RealUiStrings))
    }

    @Test
    fun `the engine failure header is read in any case`() {
        assertEquals("provider-quota", usenetStreamFailureKind(mapOf("x-usenet-failure" to listOf(" Provider-Quota "))))
        assertEquals("missing-article", usenetStreamFailureKind(mapOf("X-Usenet-Failure" to listOf("missing-article"))))
        assertNull(usenetStreamFailureKind(mapOf("x-usenet-failure" to listOf(""))))
        assertNull(usenetStreamFailureKind(mapOf("content-type" to listOf("text/plain"))))
        assertNull(usenetStreamFailureKind(null))
    }
}
