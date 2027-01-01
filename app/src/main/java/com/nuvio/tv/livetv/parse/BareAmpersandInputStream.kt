package com.nuvio.tv.livetv.parse

import java.io.InputStream

/**
 * Writes `&amp;` for each `&` of an XML byte stream that starts no reference XML itself defines (the five named
 * ones, `&#n;`, `&#xn;`), so `<title>Tom & Jerry</title>`, `?a=1&b=2` or an undeclared `&nbsp;` reads as text
 * instead of ending the parse there (Spec 220 L13-05). CDATA, where `&` is already text, passes as it is.
 *
 * Done on the bytes rather than by the parser's relaxed mode: that also accepts mismatched tags, which can
 * swallow the rest of a file and still look complete, and it differs between Android's kxml and the tests'.
 * Works for any encoding that keeps ASCII; a UTF-16 file (told by its first two bytes) passes unchanged.
 */
internal class BareAmpersandInputStream(private val input: InputStream) : InputStream() {
    private val buf = ByteArray(BUFFER_BYTES)
    private var pos = 0
    private var end = 0
    private var eof = false

    /** A UTF-16 file: nothing is looked at. Decided on the first read, null until then. */
    private var raw: Boolean? = null

    /** Bytes of [ESCAPE_TAIL] still owed after a bare `&`. */
    private var owed = 0
    private var inCdata = false

    /** How much of [CDATA_OPEN] (outside) or [CDATA_CLOSE] (inside) the last bytes spell. */
    private var matched = 0
    private val one = ByteArray(1)

    override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val stop = off + len
        var out = off
        while (out < stop) {
            if (owed > 0) {
                b[out++] = ESCAPE_TAIL[ESCAPE_TAIL.size - owed--]
                continue
            }
            // Read more only with nothing to hand over: a failing read then loses no byte before it.
            val short = if (pos < end && buf[pos] == AMP && !inCdata && raw != true) end - pos < MAX_REFERENCE_BYTES else pos == end
            if (short && !eof) {
                if (out > off) break
                fill()
            }
            if (pos == end) break
            val utf16 = raw ?: startsAsUtf16().also { raw = it }
            val n = plainRun(minOf(end - pos, stop - out), utf16)
            if (n > 0) {
                buf.copyInto(b, out, pos, pos + n)
                pos += n
                out += n
                continue
            }
            val c = buf[pos]
            if (c == AMP && !inCdata && isBare()) owed = ESCAPE_TAIL.size
            track(c)
            pos++
            b[out++] = c
        }
        return if (out == off) -1 else out - off
    }

    override fun close() = input.close()

    /** Moves the unread bytes to the front and reads until a whole reference fits, or the input ends. */
    private fun fill() {
        buf.copyInto(buf, 0, pos, end)
        end -= pos
        pos = 0
        while (end < MAX_REFERENCE_BYTES) {
            val n = input.read(buf, end, buf.size - end)
            if (n < 0) {
                eof = true
                return
            }
            end += n
        }
    }

    /** A byte order mark, or a zero byte beside the first `<`. */
    private fun startsAsUtf16(): Boolean {
        if (end - pos < 2) return false
        val b0 = buf[pos].toInt() and 0xFF
        val b1 = buf[pos + 1].toInt() and 0xFF
        return b0 == 0 || b1 == 0 || (b0 == 0xFE && b1 == 0xFF) || (b0 == 0xFF && b1 == 0xFE)
    }

    /** How many of the next [room] bytes pass without a look: all of them in UTF-16, else those before a `&` or `<`. */
    private fun plainRun(room: Int, utf16: Boolean): Int {
        if (utf16) return room
        if (inCdata || matched > 0) return 0
        var n = 0
        while (n < room) {
            val c = buf[pos + n]
            if (c == AMP || c == LT) break
            n++
        }
        return n
    }

    /** Whether the `&` at [pos] starts no reference. In place: a guide can hold a reference per word. */
    private fun isBare(): Boolean {
        val limit = minOf(end, pos + MAX_REFERENCE_BYTES)
        var i = pos + 1
        if (i == limit || buf[i] != HASH) return NAMED.none { isAt(it, i, limit) }
        i++
        val hex = i < limit && buf[i] == HEX_MARK
        if (hex) i++
        val first = i
        while (i < limit && isDigit(buf[i], hex)) i++
        return i == first || i == limit || buf[i] != SEMICOLON
    }

    private fun isDigit(b: Byte, hex: Boolean): Boolean =
        when (b.toInt().toChar()) {
            in '0'..'9' -> true
            in 'a'..'f', in 'A'..'F' -> hex
            else -> false
        }

    private fun isAt(name: ByteArray, from: Int, limit: Int): Boolean {
        if (limit - from < name.size) return false
        for (k in name.indices) if (buf[from + k] != name[k]) return false
        return true
    }

    private fun track(c: Byte) {
        if (inCdata) {
            when {
                // "]]]>" closes too: a third bracket keeps the two before it.
                c == BRACKET -> matched = minOf(matched + 1, CDATA_CLOSE_BRACKETS)
                c == GT && matched == CDATA_CLOSE_BRACKETS -> {
                    inCdata = false
                    matched = 0
                }
                else -> matched = 0
            }
            return
        }
        matched = when (c) {
            CDATA_OPEN[matched] -> matched + 1
            LT -> 1
            else -> 0
        }
        if (matched == CDATA_OPEN.size) {
            inCdata = true
            matched = 0
        }
    }

    private companion object {
        const val BUFFER_BYTES = 16 * 1024
        const val CDATA_CLOSE_BRACKETS = 2

        /** Longest reference looked for, `&` and `;` included (`&#x10FFFF;` is 10); a longer one is text. */
        const val MAX_REFERENCE_BYTES = 12
        const val AMP = '&'.code.toByte()
        const val HASH = '#'.code.toByte()
        const val HEX_MARK = 'x'.code.toByte()
        const val SEMICOLON = ';'.code.toByte()
        const val LT = '<'.code.toByte()
        const val GT = '>'.code.toByte()
        const val BRACKET = ']'.code.toByte()
        val ESCAPE_TAIL = "amp;".toByteArray(Charsets.US_ASCII)
        val CDATA_OPEN = "<![CDATA[".toByteArray(Charsets.US_ASCII)
        val NAMED = listOf("amp;", "lt;", "gt;", "quot;", "apos;").map { it.toByteArray(Charsets.US_ASCII) }
    }
}
