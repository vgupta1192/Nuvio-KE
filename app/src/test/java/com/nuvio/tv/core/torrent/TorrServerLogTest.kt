package com.nuvio.tv.core.torrent

import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 202 L5-08: TorrServer's output reaches the device log without what names the content (F-9). */
class TorrServerLogTest {

    private val hash = "0123456789abcdef0123456789ABCDEF01234567"

    @Test
    fun `magnets and info hashes are hidden, the rest of the line stays`() {
        mapOf(
            "2026/12/21 10:00:00 add torrent magnet:?xt=urn:btih:$hash&tr=udp://t.example:80 ok" to
                "2026/12/21 10:00:00 add torrent <torrent> ok",
            "GET /stream?link=magnet%3A%3Fxt%3Durn%3Abtih%3A$hash&index=1&play" to "GET /stream?link=<torrent>",
            "Close torrent: $hash" to "Close torrent: <torrent>",
            "[$hash] dropped" to "[<torrent>] dropped",
            "Start http server at 127.0.0.1:8091" to "Start http server at 127.0.0.1:8091"
        ).forEach { (line, logged) -> assertEquals(logged, TorrServerBinary.withoutContentIds(line)) }
    }
}
