package com.nuvio.tv.core.server

import fi.iki.elonen.NanoHTTPD
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The phone's news server form (Spec 163 U4, sandbox stages u5-phone and u11-phone). [ref] is blank for a new server, else
 * the saved server it edits ([UsenetSavedServer.ref]); an edit's blank password keeps the saved one. [toString] keeps the
 * login out.
 */
@Serializable
class UsenetServerForm(
    val host: String,
    val port: Int,
    val tls: Boolean = true,
    val connections: Int,
    val username: String = "",
    val password: String = "",
    /** Backup only (priority 2); else Main (priority 1). */
    val backup: Boolean = false,
    /** False = Test only; true = Send to TV (tested again, then saved). */
    val save: Boolean = false,
    val ref: String = "",
) {
    override fun toString(): String =
        "UsenetServerForm(port=$port, tls=$tls, connections=$connections, backup=$backup, save=$save, edit=${ref.isNotEmpty()})"
}

/**
 * The phone's indexer form. [ref] as [UsenetServerForm.ref]; an edit's blank API key, or blank address (one the list
 * withheld, [UsenetSavedIndexer.url]), keeps the saved one. [toString] keeps the URL and key out.
 */
@Serializable
class UsenetIndexerForm(
    val url: String,
    val apiPath: String = "/api",
    val apiKey: String,
    val save: Boolean = false,
    val ref: String = "",
) {
    override fun toString(): String = "UsenetIndexerForm(save=$save, edit=${ref.isNotEmpty()})"
}

/**
 * A saved news server as the phone's list and edit form show it (v6 u11): never its password. [ref] names it in an
 * edit. [toString] keeps the host and login out.
 */
@Serializable
class UsenetSavedServer(
    val ref: String,
    val name: String,
    val host: String,
    val port: Int,
    val tls: Boolean,
    val connections: Int,
    val username: String,
    val backup: Boolean,
) {
    override fun toString(): String = "UsenetSavedServer(port=$port, backup=$backup)"
}

/**
 * A saved indexer as the phone shows it: never its API key. [url] is blank when the saved address carries a query (it
 * may hold a key); the edit form then asks for it only if it changes. [toString] keeps the address out.
 */
@Serializable
class UsenetSavedIndexer(val ref: String, val name: String, val url: String, val apiPath: String) {
    override fun toString(): String = "UsenetSavedIndexer(name=$name)"
}

/** What the phone page opens on (v6 u11 "Saved list"): the profile's name and its saved servers and indexers. */
@Serializable
class UsenetSavedList(
    val profile: String,
    val servers: List<UsenetSavedServer>,
    val indexers: List<UsenetSavedIndexer>,
) {
    override fun toString(): String = "UsenetSavedList(servers=${servers.size}, indexers=${indexers.size})"
}

/** One request from the phone page. */
sealed interface UsenetSetupSend {
    data class Server(val form: UsenetServerForm) : UsenetSetupSend
    data class Indexer(val form: UsenetIndexerForm) : UsenetSetupSend

    /** The saved list (GET). */
    data object List : UsenetSetupSend
}

/**
 * Why a test failed: the page's line for it. Names are the wire values. [GONE]: the server or indexer an edit names was
 * removed on the TV meanwhile. [REENTER]: an edit changed the address (or dropped TLS) with the secret left blank, and a
 * saved secret never follows a new address.
 */
enum class UsenetSetupProblem { INVALID, UNREACHABLE, TLS, AUTH, REFUSED, PRIVATE_NETWORK, LIMIT, RESPONSE, GONE, REENTER }

/** How a send ended on the TV. */
sealed interface UsenetSetupAnswer {
    /** The test passed; [saved] when it was a Send. [searchesBy]: an indexer's id searches ("IMDb", "TVDB", "TMDB"). */
    data class Passed(val saved: Boolean, val searchesBy: List<String> = emptyList()) : UsenetSetupAnswer

    data class Failed(val problem: UsenetSetupProblem) : UsenetSetupAnswer

    /** The answer to [UsenetSetupSend.List]. */
    data class Listed(val list: UsenetSavedList) : UsenetSetupAnswer

    /** The TV can't read its saved set-up now, so it saved nothing (F6: never overwritten). */
    data object NotSaved : UsenetSetupAnswer

    /** Sealing or writing failed: nothing saved. */
    data object SaveFailed : UsenetSetupAnswer

    /** The panel closed (or Usenet went off) before the send was handled: nothing saved. */
    data object Closed : UsenetSetupAnswer
}

/**
 * The LAN page behind Settings > Usenet's servers-and-indexers panel QR (Spec 163 U4, sandbox
 * `spec-163-built-in-sources` stages u4-usenet, u5-phone and u11-phone). One instance is one panel session with its own
 * 128-bit [token] (every route lives under `/u/<token>/`). Routes: `GET /u/<t>/` the page ([pageHtml]); `GET
 * /u/<t>/list` the saved list ([UsenetSavedList]: hosts, usernames and roles, never a password or API key);
 * `POST /u/<t>/server` a [UsenetServerForm] and `POST /u/<t>/indexer` a [UsenetIndexerForm] as JSON, at most
 * [MAX_BODY_BYTES]. Each is handed to [handle] (the list; the test, and on a Send the save) on this handler thread.
 *
 * Answers (JSON): 200 the list, or `{"saved", "searchesBy"}`; 422 `{"problem"}`; 503 the saved set-up can't be read now
 * (nothing saved); 500 the save failed; 410 the panel closed; 404 another session's token; 400/411/413 a body that isn't
 * a form.
 *
 * [close] never cuts an answer (TmdbKeyServer's rule): POSTs from then on answer 410 at once, and a daemon thread stops
 * the server once the POSTs in flight have answered, plus [stopGraceMs], after [stopWaitMs] at most.
 */
class UsenetSetupServer internal constructor(
    private val token: String,
    private val pageHtml: () -> String,
    private val handle: (UsenetSetupServer, UsenetSetupSend) -> UsenetSetupAnswer,
    hostname: String?,
    port: Int,
    private val stopGraceMs: Long = STOP_GRACE_MS,
    private val stopWaitMs: Long = STOP_WAIT_MS,
) : NanoHTTPD(hostname, port) {

    private val closed = AtomicBoolean(false)
    private val inFlight = AtomicInteger()

    /** True once [close] ran. */
    val isClosed: Boolean get() = closed.get()

    /** The QR address on this device's [ip]. */
    fun url(ip: String): String = "http://$ip:$listeningPort$PATH_PREFIX$token/"

    /** Ends the session and stops the server once nothing is in flight; safe to call more than once. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        thread(isDaemon = true, name = "UsenetSetupServer-stop") {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(stopWaitMs)
            // A POST counted after this loop saw 0 reads closed and answers 410 at once: the grace covers it.
            while (inFlight.get() > 0 && System.nanoTime() < deadline) Thread.sleep(POLL_MS)
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            Thread.sleep(stopGraceMs.coerceAtMost(left).coerceAtLeast(0))
            stop()
        }
    }

    override fun serve(session: IHTTPSession): Response =
        route(session).withTokenPathHeaders(session.method)

    private fun route(session: IHTTPSession): Response {
        session.rejectUntrustedRequest()?.let { return it }
        val path = pathAfterToken(session.uri, PATH_PREFIX, token)
            // A send from a page whose panel has closed or reopened: drained, so its browser reads "expired".
            ?: return if (session.method == Method.POST) session.earlyAnswer(Response.Status.NOT_FOUND) else notFoundResponse()
        return when {
            session.method == Method.GET && path.isEmpty() -> page()
            session.method == Method.GET && path == "list" -> list()
            session.method == Method.POST && path == "server" -> receive(session) { UsenetSetupSend.Server(decode(UsenetServerForm.serializer(), it)) }
            session.method == Method.POST && path == "indexer" -> receive(session) { UsenetSetupSend.Indexer(decode(UsenetIndexerForm.serializer(), it)) }
            else -> notFoundResponse()
        }
    }

    private fun <T> decode(serializer: KSerializer<T>, body: String): T =
        configServerJson.decodeFromString(serializer, body)

    private fun page(): Response =
        newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", pageHtml()).apply {
            addHeader("Content-Security-Policy", INLINE_PAGE_CSP)
        }

    private fun list(): Response {
        inFlight.incrementAndGet()
        try {
            if (closed.get()) return answer(Response.Status.GONE)
            return when (val result = handle(this, UsenetSetupSend.List)) {
                is UsenetSetupAnswer.Listed ->
                    answer(Response.Status.OK, configServerJson.encodeToString(UsenetSavedList.serializer(), result.list))
                UsenetSetupAnswer.NotSaved -> answer(Response.Status.SERVICE_UNAVAILABLE)
                UsenetSetupAnswer.Closed -> answer(Response.Status.GONE)
                else -> answer(Response.Status.INTERNAL_ERROR)
            }
        } finally {
            inFlight.decrementAndGet()
        }
    }

    private fun receive(session: IHTTPSession, parse: (String) -> UsenetSetupSend): Response {
        // Counted before reading closed: close() either waits for this POST or this POST sees closed.
        inFlight.incrementAndGet()
        try {
            if (closed.get()) return session.earlyAnswer(Response.Status.GONE)
            val bytes = when (val body = session.readCappedBytes(MAX_BODY_BYTES)) {
                is CappedBody.Bytes -> body.bytes
                CappedBody.NoLength -> return answer(Response.Status.LENGTH_REQUIRED)
                CappedBody.TooLarge -> return answer(Response.Status.PAYLOAD_TOO_LARGE)
                CappedBody.Short -> return answer(Response.Status.BAD_REQUEST)
            }
            val send = try {
                parse(String(bytes, StandardCharsets.UTF_8))
            } catch (_: IllegalArgumentException) {
                // kotlinx's SerializationException (malformed JSON, a missing field, a wrong type) is one.
                return answer(Response.Status.BAD_REQUEST)
            }
            if (closed.get()) return answer(Response.Status.GONE)
            return when (val result = handle(this, send)) {
                is UsenetSetupAnswer.Passed -> answer(Response.Status.OK, buildJsonObject {
                    put("saved", result.saved)
                    putJsonArray("searchesBy") { result.searchesBy.forEach { add(it) } }
                }.toString())
                is UsenetSetupAnswer.Failed -> answer(UnprocessableEntity, buildJsonObject { put("problem", result.problem.name) }.toString())
                UsenetSetupAnswer.NotSaved -> answer(Response.Status.SERVICE_UNAVAILABLE)
                UsenetSetupAnswer.SaveFailed -> answer(Response.Status.INTERNAL_ERROR)
                UsenetSetupAnswer.Closed -> answer(Response.Status.GONE)
                // Only a List is answered with a list.
                is UsenetSetupAnswer.Listed -> answer(Response.Status.INTERNAL_ERROR)
            }
        } catch (_: IOException) {
            return answer(Response.Status.BAD_REQUEST)
        } finally {
            inFlight.decrementAndGet()
        }
    }

    private fun IHTTPSession.earlyAnswer(status: Response.IStatus): Response {
        drainDeclaredBody(MAX_BODY_BYTES)
        return answer(status)
    }

    private fun answer(status: Response.IStatus, body: String = "{}"): Response = jsonResponse(status, body)

    companion object {
        /** First port tried: after MDBList's paste page (8190-8199); BackupPhoneServer holds 8180-8189. */
        const val DEFAULT_PORT = 8200

        /** A form is a few short fields; room for a long API key and every character JSON-escaped. */
        const val MAX_BODY_BYTES = 16 * 1024

        /** After the last answer, for its bytes to leave before stop() closes the socket. */
        internal const val STOP_GRACE_MS = 1_000L

        /**
         * The longest a close waits for a send in flight: an indexer check (caps then one search, 25 s each) and the
         * save, with margin. A send that outlives it loses its answer, never its save.
         */
        internal const val STOP_WAIT_MS = 60_000L

        private const val POLL_MS = 50L
        private const val PATH_PREFIX = "/u/"

        fun startOnAvailablePort(
            pageHtml: () -> String,
            handle: (UsenetSetupServer, UsenetSetupSend) -> UsenetSetupAnswer,
            startPort: Int = DEFAULT_PORT,
            maxAttempts: Int = 10,
        ): UsenetSetupServer? = startOnFirstAvailablePort(startPort, maxAttempts) { port ->
            UsenetSetupServer(newSessionToken(), pageHtml, handle, hostname = null, port = port)
        }
    }
}
