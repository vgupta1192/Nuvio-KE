package com.nuvio.tv.core.server

import com.nuvio.tv.data.local.PhoneSubtitleAddResult
import com.nuvio.tv.data.local.PhoneSubtitleStore
import fi.iki.elonen.NanoHTTPD

/**
 * The LAN page behind the player's Subtitles › Send from your phone (Spec 222 X3-09, sandbox
 * spec-222-player-extras stages phone-*). One instance is one open panel of one film or episode: its
 * own 128-bit [token] (every route lives under `/s/<token>/`), one upload at a time.
 *
 * Routes: `GET /s/<t>/` the phone page ([pageHtml]); `POST /s/<t>/subtitle?name=<file name>` the raw
 * file, answered after the guard and the token as [NamedFileUpload] says, then by [addFile] (the
 * store reads the file before it is saved, so [SAVED] means it works).
 */
class SubtitleFileServer internal constructor(
    private val token: String,
    private val pageHtml: () -> String,
    private val addFile: suspend (fileName: String, bytes: ByteArray) -> PhoneSubtitleAddResult,
    hostname: String?,
    port: Int
) : NanoHTTPD(hostname, port) {

    private val upload = NamedFileUpload(PhoneSubtitleStore.MAX_BYTES)

    @Volatile
    private var expired = false

    /** The QR address on this device's [ip]. */
    fun url(ip: String): String = "http://$ip:$listeningPort$PATH_PREFIX$token/"

    /**
     * The panel closed: every request from now on reads as expired, a file still arriving too. The caller stops
     * the server a moment later, so the phone whose file closed the panel still gets its answer.
     */
    fun expire() {
        expired = true
    }

    override fun serve(session: IHTTPSession): Response =
        route(session).withTokenPathHeaders(session.method)

    private fun route(session: IHTTPSession): Response {
        session.rejectUntrustedRequest()?.let { return it }
        val path = pathAfterToken(session.uri, PATH_PREFIX, token).takeUnless { expired }
            // A POST from a page whose panel has closed or reopened: drained, so its browser reads "expired".
            ?: return if (session.method == Method.POST) {
                upload.refuse(session, Response.Status.NOT_FOUND, EXPIRED)
            } else {
                notFoundResponse()
            }
        return when {
            session.method == Method.GET && path.isEmpty() -> page()
            session.method == Method.POST && path == "subtitle" -> upload.receive(session, ::save)
            else -> notFoundResponse()
        }
    }

    private fun page(): Response =
        newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", pageHtml()).apply {
            addHeader("Content-Security-Policy", INLINE_PAGE_CSP)
        }

    private suspend fun save(name: String, bytes: ByteArray): Response {
        if (expired) return uploadAnswer(Response.Status.NOT_FOUND, EXPIRED)
        return when (addFile(name, bytes)) {
            is PhoneSubtitleAddResult.Added -> uploadAnswer(Response.Status.OK, SAVED)
            PhoneSubtitleAddResult.TooBig -> uploadAnswer(Response.Status.PAYLOAD_TOO_LARGE, TOO_BIG)
            PhoneSubtitleAddResult.NotASubtitle -> uploadAnswer(UnprocessableEntity, NOT_SUBTITLE)
            PhoneSubtitleAddResult.Unreadable -> uploadAnswer(UnprocessableEntity, UNREADABLE)
            PhoneSubtitleAddResult.Failed -> uploadAnswer(Response.Status.INTERNAL_ERROR, FAILED)
        }
    }

    companion object {
        /** First port tried: the other phone pages start below, up to Usenet's 8200-8209. */
        const val DEFAULT_PORT = 8220

        /** Result words, mapped to the page's own text. */
        const val SAVED = "saved"
        const val NOT_SUBTITLE = "not_subtitle"
        const val UNREADABLE = "unreadable"
        const val BUSY = NamedFileUpload.BUSY
        const val TOO_BIG = NamedFileUpload.TOO_BIG
        const val FAILED = NamedFileUpload.FAILED
        const val EXPIRED = NamedFileUpload.EXPIRED
        const val BAD_REQUEST = NamedFileUpload.BAD_REQUEST

        private const val PATH_PREFIX = "/s/"

        fun startOnAvailablePort(
            pageHtml: () -> String,
            addFile: suspend (fileName: String, bytes: ByteArray) -> PhoneSubtitleAddResult,
            startPort: Int = DEFAULT_PORT,
            maxAttempts: Int = 10
        ): SubtitleFileServer? = startOnFirstAvailablePort(startPort, maxAttempts) { port ->
            SubtitleFileServer(newSessionToken(), pageHtml, addFile, hostname = null, port = port)
        }
    }
}
