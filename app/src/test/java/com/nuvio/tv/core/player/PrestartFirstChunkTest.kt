package com.nuvio.tv.core.player

import com.nuvio.tv.domain.model.WatchProgress
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertSame
import org.junit.Test

/** Spec 204 L3-09: a start at position 0 over parallel connections asks for chunk 0 before the player is built. */
class PrestartFirstChunkTest {

    private val factory = mockk<PlayerMediaSourceFactory>(relaxed = true) {
        every { useParallelConnections } returns true
    }
    private val state = MutableStateFlow(PlayerUiState())
    private var resume: WatchProgress? = null
    private var streamUrl = FILM
    private val controller = mockk<PlayerRuntimeController>(relaxed = true) {
        every { _uiState } returns state
        every { mediaSourceFactory } returns factory
        every { usenetSessionUrl } returns ENGINE
        every { savedProgressDeferred } returns null
        every { pendingResumeProgress } answers { resume }
        every { currentStreamUrl } answers { streamUrl }
        every { currentFilename } returns "film.mkv"
        every { currentStreamResponseHeaders } returns mapOf("Content-Type" to "video/x-matroska")
        every { currentStreamMimeType } returns "video/x-matroska"
    }

    private fun verifyPrestarts(count: Int) =
        verify(exactly = count) { factory.prestartChunk0(any(), any(), any(), any(), any()) }

    @Test
    fun `position 0 of an ordinary link asks with the media source's own inputs`() = runTest {
        controller.prestartFirstChunk(FILM, mapOf("Referer" to "r"))
        verify(exactly = 1) {
            factory.prestartChunk0(
                url = FILM,
                headers = mapOf("Referer" to "r"),
                filename = "film.mkv",
                responseHeaders = mapOf("Content-Type" to "video/x-matroska"),
                mimeTypeOverride = "video/x-matroska"
            )
        }
    }

    @Test
    fun `a carried position or the Usenet engine asks for nothing`() = runTest {
        controller.prestartFirstChunk(ENGINE, emptyMap())
        state.value = PlayerUiState(pendingSeekPosition = 5_000L)
        controller.prestartFirstChunk(FILM, emptyMap())
        verifyPrestarts(0)
    }

    @Test
    fun `a resume found by the saved-progress read asks for nothing`() = runTest {
        every { controller.savedProgressDeferred } returns async {
            delay(500)
            resume = mockk(relaxed = true)
        }
        controller.prestartFirstChunk(FILM, emptyMap())
        verifyPrestarts(0)
    }

    @Test
    fun `a start superseded during the read leaves the new episode's pre-start alone`() = runTest {
        every { controller.savedProgressDeferred } returns async {
            delay(500)
            streamUrl = "http://cdn.example/next.mkv"
        }
        controller.prestartFirstChunk(FILM, emptyMap())
        verifyPrestarts(0)
    }

    @Test
    fun `a finished read clears only its own slot`() = runTest {
        val newer = CompletableDeferred<Unit>()
        var slot: Deferred<Unit>? = null
        slot = async {
            delay(500)
            slot = newer
        }
        every { controller.savedProgressDeferred } answers { slot }
        every { controller.savedProgressDeferred = any() } answers { slot = firstArg() }
        controller.awaitSavedProgressLoad()
        assertSame(newer, slot)
    }

    @Test
    fun `a single connection does not wait for the saved position`() = runTest {
        every { factory.useParallelConnections } returns false
        controller.prestartFirstChunk(FILM, emptyMap())
        verify(exactly = 0) { controller.savedProgressDeferred }
        verifyPrestarts(0)
    }

    private companion object {
        const val FILM = "http://cdn.example/film.mkv"
        const val ENGINE = "http://127.0.0.1/engine"
    }
}
