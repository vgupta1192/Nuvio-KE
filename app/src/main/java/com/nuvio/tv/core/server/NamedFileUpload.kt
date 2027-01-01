package com.nuvio.tv.core.server

import android.util.Log
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * One raw file POST with its name in `?name=` ([SubtitleFontServer], [SubtitleFileServer]), at most
 * [maxBytes] and one at a time. Answers in this order: busy (409), a name (400), Content-Length
 * (411 / 413), read, then what the caller does with the bytes. Every answer is `{"result": <word>}`.
 */
internal class NamedFileUpload(private val maxBytes: Int) {

    private val receiving = AtomicBoolean(false)

    fun receive(session: IHTTPSession, save: suspend (name: String, bytes: ByteArray) -> Response): Response {
        if (!receiving.compareAndSet(false, true)) return refuse(session, Response.Status.CONFLICT, BUSY)
        try {
            val name = session.parameters["name"]?.singleOrNull()
                ?.takeIf { it.isNotBlank() && it.length <= MAX_NAME_CHARS }
                ?: return refuse(session, Response.Status.BAD_REQUEST, BAD_REQUEST)
            val bytes = when (val body = session.readCappedBytes(maxBytes)) {
                is CappedBody.Bytes -> body.bytes
                CappedBody.NoLength -> return uploadAnswer(Response.Status.LENGTH_REQUIRED, BAD_REQUEST)
                CappedBody.TooLarge -> return uploadAnswer(Response.Status.PAYLOAD_TOO_LARGE, TOO_BIG)
                CappedBody.Short -> return uploadAnswer(Response.Status.BAD_REQUEST, BAD_REQUEST)
            }
            // NanoHTTPD runs each request on its own thread: the blocking bridge into the store.
            return runBlocking { save(name, bytes) }
        } catch (e: IOException) {
            Log.w(TAG, "Upload dropped: ${e.javaClass.simpleName}")
            return uploadAnswer(Response.Status.BAD_REQUEST, BAD_REQUEST)
        } catch (e: RuntimeException) {
            // The store failing unexpectedly (a SecurityException, say): the phone still gets an answer.
            Log.w(TAG, "Upload failed: ${e.javaClass.simpleName}")
            return uploadAnswer(Response.Status.INTERNAL_ERROR, FAILED)
        } finally {
            receiving.set(false)
        }
    }

    /** An answer before the body is read (404, 409, 400), after draining a body within the cap. */
    fun refuse(session: IHTTPSession, status: Response.IStatus, word: String): Response {
        session.drainDeclaredBody(maxBytes)
        return uploadAnswer(status, word)
    }

    companion object {
        private const val TAG = "NamedFileUpload"

        const val BUSY = "busy"
        const val TOO_BIG = "too_big"
        const val FAILED = "failed"
        const val EXPIRED = "expired"
        const val BAD_REQUEST = "bad_request"

        /** A phone file name is far shorter; the stores keep at most 120 UTF-8 bytes of it. */
        private const val MAX_NAME_CHARS = 1024
    }
}

/** `{"result": <word>}`; the page maps the word to its own text. */
internal fun uploadAnswer(status: Response.IStatus, word: String): Response =
    jsonResponse(status, buildJsonObject { put("result", word) }.toString())
