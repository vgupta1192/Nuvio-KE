package com.nuvio.tv.livetv.parse

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.random.Random

class BareAmpersandInputStreamTest {

    /** Hands [bytes] over at most [chunk] at a time, then ends, or throws when [fail]. */
    private class Chunked(private val bytes: ByteArray, private val chunk: Int, private val fail: Boolean = false) : InputStream() {
        private var at = 0
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (at == bytes.size) if (fail) throw IOException("cut") else return -1
            val n = minOf(len, chunk, bytes.size - at)
            bytes.copyInto(b, off, at, at + n)
            at += n
            return n
        }
    }

    private fun repaired(text: String): String =
        BareAmpersandInputStream(ByteArrayInputStream(text.toByteArray())).readBytes().toString(Charsets.UTF_8)

    @Test
    fun `a bare ampersand is escaped, references and CDATA stay`() {
        assertEquals("Tom &amp; Jerry", repaired("Tom & Jerry"))
        assertEquals("?a=1&amp;b=2&amp;", repaired("?a=1&b=2&"))
        assertEquals("&amp;nbsp; &amp;; &amp;#; &amp;#x;", repaired("&nbsp; &; &#; &#x;"))
        for (kept in listOf("&amp;&lt;&gt;&quot;&apos;", "&#38;&#x1F600;&#xe9;", "<![CDATA[Tom & Jerry]]>", "<![CDATA[a]b]]]>")) {
            assertEquals(kept, repaired(kept))
        }
        assertEquals("<![CDATA[a & b]] > &]]>c &amp; d", repaired("<![CDATA[a & b]] > &]]>c & d"))
        assertEquals("<<![CDATA[&]]>&amp;", repaired("<<![CDATA[&]]>&"))
    }

    @Test
    fun `utf-16 passes unchanged`() {
        for (charset in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            // U+0926 holds the byte of `&` with no zero beside it.
            for (text in listOf("<tv>Tom & Jerry \u0926\u0947\u0936 \u2605</tv>", "\uFEFF<tv>\u0926\u0947 & co</tv>")) {
                val bytes = text.toByteArray(charset)
                assertArrayEquals(bytes, BareAmpersandInputStream(ByteArrayInputStream(bytes)).readBytes())
            }
        }
    }

    @Test
    fun `the result does not depend on how the bytes arrive or are asked for`() {
        val rnd = Random(220)
        val parts = listOf("&", "&amp;", "&#38;", "<![CDATA[", "]]>", "]", ";", "text ", "é", "&nbsp;", "<")
        repeat(300) {
            val text = List(rnd.nextInt(1, 40)) { parts[rnd.nextInt(parts.size)] }.joinToString("")
            val stream = BareAmpersandInputStream(Chunked(text.toByteArray(), rnd.nextInt(1, 9)))
            val out = java.io.ByteArrayOutputStream()
            val b = ByteArray(16)
            while (true) {
                val len = rnd.nextInt(1, 9)
                val n = stream.read(b, 3, len)
                if (n < 0) break
                out.write(b, 3, n)
            }
            assertEquals(text, repaired(text), out.toString("UTF-8"))
        }
    }

    @Test
    fun `a text longer than the buffer is repaired throughout`() {
        val rnd = Random(221)
        val parts = listOf("&", "&amp;", "&#38;", "&#xE9;", "&#x;", "&quot", "&lt;", ";", "plain text ", "<b>")
        val text = "<tv>" + List(20_000) { parts[rnd.nextInt(parts.size)] }.joinToString("")
        val bare = Regex("&(?!(?:amp|lt|gt|quot|apos|#[0-9]+|#x[0-9A-Fa-f]+);)")
        assertEquals(text.replace(bare, "&amp;"), repaired(text))
    }

    @Test
    fun `everything before a failing read is handed over first`() {
        val stream = BareAmpersandInputStream(Chunked("0123456789abcdef & g".toByteArray(), 100, fail = true))
        val b = ByteArray(64)
        val n = stream.read(b, 0, b.size)
        assertEquals("0123456789abcdef ", String(b, 0, n))
        assertThrows(IOException::class.java) { stream.read(b, 0, b.size) }
    }
}
