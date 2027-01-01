package com.nuvio.tv.core.builtinsources.usenet

import com.nuvio.tv.core.builtinsources.NewsServer
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import com.nuvio.tv.core.network.runClosingOnCancel
import kotlinx.coroutines.withTimeoutOrNull

/** A server test's outcome: a category only, since raw errors could echo the login. */
enum class ServerTestResult { SUCCESS, UNREACHABLE, TLS, AUTH, REFUSED, PRIVATE_NETWORK }

/**
 * Spec 163 U2 (NM `NntpProviderTester`): connects and signs in to a news server the way playback will, so U4 can check
 * a server before anything plays. The login only ever goes to the socket, never to a log or an exception.
 */
@Singleton
class NntpServerTester internal constructor(
    private val resolve: (String) -> Array<InetAddress>,
    private val newSocket: () -> Socket = ::Socket,
    private val secure: (Socket, String) -> Socket = ::tlsOver,
    private val budgetMs: Long = BUDGET_MS,
) {
    @Inject
    constructor() : this(InetAddress::getAllByName)

    /**
     * [allowPrivateNetwork]: dial LAN and loopback addresses too (the engine's same policy; U4 owns the switch). One
     * budget ([BUDGET_MS]) covers the dial, the TLS handshake and the sign-in: past it, or when the caller is cancelled,
     * the socket is closed, which ends any blocked read (a server dripping bytes can't hold the test).
     */
    suspend fun test(server: NewsServer, allowPrivateNetwork: Boolean): ServerTestResult {
        val current = OpenSocket()
        return withTimeoutOrNull(budgetMs) {
            runClosingOnCancel(current) { run(server, allowPrivateNetwork, current) }
        } ?: ServerTestResult.UNREACHABLE
    }

    private fun run(server: NewsServer, allowPrivateNetwork: Boolean, current: OpenSocket): ServerTestResult {
        val addresses = try {
            resolve(server.host.removeSurrounding("[", "]"))
        } catch (_: IOException) {
            return ServerTestResult.UNREACHABLE
        }
        // Mirror the engine's dial policy, or a test could pass where playback is refused.
        val usable = addresses.filter { allowed(it, allowPrivateNetwork) }
        if (usable.isEmpty()) return ServerTestResult.PRIVATE_NETWORK
        val socket = try {
            connect(usable, server.port, current)
        } catch (_: IOException) {
            null
        } ?: return ServerTestResult.UNREACHABLE
        return try {
            socket.soTimeout = TIMEOUT_MS
            NntpLines(if (server.tls) secure(socket, server.host) else socket).use { lines ->
                signIn(lines, server).also { runCatching { lines.command("QUIT") } }
            }
        } catch (_: SSLException) {
            ServerTestResult.TLS
        } catch (_: IOException) {
            ServerTestResult.UNREACHABLE
        }
    }

    /**
     * The socket being dialled or used, so a cancel or the budget can close it from outside. Closing is sticky (like
     * OkHttp's `Call.cancel`): a socket registered after it, during DNS or for the next address, is closed at once.
     */
    private class OpenSocket : Closeable {
        private var socket: Socket? = null
        private var closed = false

        @Synchronized
        fun register(next: Socket) {
            if (closed) {
                runCatching { next.close() }
                throw IOException("Test cancelled")
            }
            socket = next
        }

        @Synchronized
        override fun close() {
            closed = true
            runCatching { socket?.close() }
        }
    }

    /** Each address in turn within one 10 s budget, shared so a silent address leaves time for the next. */
    private fun connect(addresses: List<InetAddress>, port: Int, current: OpenSocket): Socket? {
        val deadline = System.nanoTime() + TIMEOUT_MS * 1_000_000L
        addresses.forEachIndexed { i, address ->
            val left = ((deadline - System.nanoTime()) / 1_000_000).toInt()
            if (left <= 0) return null
            val timeout = maxOf(left / (addresses.size - i), minOf(left, MIN_ATTEMPT_MS))
            val socket = newSocket()
            // Throws once the test is cancelled or out of budget: no further address is dialled.
            current.register(socket)
            try {
                socket.connect(InetSocketAddress(address, port), timeout)
                return socket
            } catch (_: IOException) {
                runCatching { socket.close() }
            }
        }
        return null
    }

    private fun signIn(lines: NntpLines, server: NewsServer): ServerTestResult {
        fun code() = lines.readLine()?.take(3)?.toIntOrNull() ?: throw IOException("Connection closed")
        // 400 and 502 greetings: service unavailable, often too many connections.
        if (code() !in 200..201) return ServerTestResult.REFUSED
        val username = server.username.orEmpty()
        val password = server.password.orEmpty()
        if (username.isEmpty() && password.isEmpty()) return ServerTestResult.SUCCESS
        // A line break in the login would end the command early and send another (NewsServer.validate refuses it too).
        if (LINE_BREAK.containsMatchIn(username + password)) return ServerTestResult.AUTH
        lines.command("AUTHINFO USER $username")
        var reply = code()
        if (reply == 381) {
            lines.command("AUTHINFO PASS $password")
            reply = code()
        }
        return when (reply) {
            281 -> ServerTestResult.SUCCESS
            // Some servers report too many connections (or a spent block) as 502.
            502 -> ServerTestResult.REFUSED
            else -> ServerTestResult.AUTH
        }
    }

    internal companion object {
        const val TIMEOUT_MS = 10_000
        /** The whole test: up to 10 s to dial, the rest for TLS and the sign-in. */
        const val BUDGET_MS = 20_000L
        const val MIN_ATTEMPT_MS = 2_000
        private val LINE_BREAK = Regex("[\\r\\n\\u0000]")

        /** The engine's dial policy: never wildcard, multicast or link-local; private ranges only when allowed. */
        fun allowed(address: InetAddress, allowPrivate: Boolean): Boolean {
            if (address.isAnyLocalAddress || address.isMulticastAddress || address.isLinkLocalAddress) return false
            val bytes = address.address
            val private = address.isLoopbackAddress || address.isSiteLocalAddress ||
                (bytes.size == 4 && bytes[0] == 100.toByte() && (bytes[1].toInt() and 0xC0) == 0x40) ||
                (bytes.size == 16 && (bytes[0].toInt() and 0xFE) == 0xFC)
            return allowPrivate || !private
        }

        /** TLS over [socket] with the hostname checked, as playback does. */
        fun tlsOver(socket: Socket, host: String): Socket {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(socket, host, socket.port, true) as SSLSocket
            ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            ssl.startHandshake()
            return ssl
        }
    }
}

/** Status lines over one NNTP connection: CRLF commands out, lines in; a line over 1 KiB is an IOException. */
private class NntpLines(private val socket: Socket) : Closeable {
    private val input = socket.getInputStream().buffered()
    private val output = socket.getOutputStream()

    fun command(line: String) {
        output.write("$line\r\n".toByteArray(Charsets.UTF_8))
        output.flush()
    }

    /** A line without its line break; null when the connection closed. */
    fun readLine(): String? {
        val line = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte < 0) return if (line.isEmpty()) null else line.toString()
            if (byte == '\n'.code) return line.toString().removeSuffix("\r")
            if (line.length >= MAX_LINE) throw IOException("Line too long")
            line.append(byte.toChar())
        }
    }

    override fun close() {
        runCatching { socket.close() }
    }

    private companion object {
        const val MAX_LINE = 1024
    }
}
