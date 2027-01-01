package com.nuvio.tv.core.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A9 Y1-6: Kotlin's `by` delegation covers abstract members only, so both wrappers left
 * `DataSource.getResponseHeaders()` (a Java default answering an empty map) in place and every
 * caller below them saw no headers: Media3's progressive loads lost the extractor's
 * Content-Type hint and ICY metadata.
 */
@OptIn(UnstableApi::class)
class WrapperResponseHeadersTest {

    private val headers = mapOf("Content-Range" to listOf("bytes 0-99/5000"))

    private fun upstream(): DataSource = mockk(relaxed = true) {
        every { responseHeaders } returns headers
    }

    @Test
    fun `the logging wrapper passes response headers on`() {
        assertEquals(headers, LoggingDataSource(upstream(), "HTTP").responseHeaders)
    }

    @Test
    fun `the counting wrapper passes response headers on`() {
        assertEquals(headers, CountingDataSource(upstream()).responseHeaders)
    }
}
