package com.nuvio.tv.core.builtinsources.usenet

import com.nuvio.tv.core.builtinsources.NewsServer
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 163 U2: the news server test against a scripted local server. */
@OptIn(DelicateCoroutinesApi::class)
class NntpServerTesterTest {

    private val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val received: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val loopback = NntpServerTester(resolve = { arrayOf(InetAddress.getLoopbackAddress()) })

    /** Accepts one connection: sends [greeting], then answers each line by [reply] (null closes). */
    private fun serve(greeting: String, reply: (String) -> String?) {
        thread(isDaemon = true) {
            listener.accept().use { socket ->
                val input = socket.getInputStream().bufferedReader()
                val output = socket.getOutputStream()
                output.write("$greeting\r\n".toByteArray())
                while (true) {
                    val line = input.readLine() ?: break
                    received += line
                    val answer = reply(line) ?: break
                    output.write("$answer\r\n".toByteArray())
                }
            }
        }
    }

    private fun server(username: String? = "kamal.nntp", password: String? = "nn7pPass") =
        NewsServer("news.example.net", listener.localPort, tls = false, username = username, password = password)

    @After
    fun close() = listener.close()

    private val provider: (String) -> String? = { line ->
        when {
            line == "AUTHINFO USER kamal.nntp" -> "381 password required"
            line == "AUTHINFO PASS nn7pPass" -> "281 welcome"
            line.startsWith("AUTHINFO PASS") -> "481 rejected"
            line == "QUIT" -> "205 bye"
            else -> "500 what"
        }
    }

    @Test
    fun `a good login signs in and quits`() = runBlocking {
        serve("200 news ready", provider)
        assertEquals(ServerTestResult.SUCCESS, loopback.test(server(), allowPrivateNetwork = true))
        // QUIT is sent without waiting for its reply, so the server may not have read it yet.
        assertEquals(listOf("AUTHINFO USER kamal.nntp", "AUTHINFO PASS nn7pPass"), received.take(2))
    }

    @Test
    fun `a wrong password is AUTH, a busy greeting REFUSED, no login skips AUTHINFO`() = runBlocking {
        serve("200 ready", provider)
        assertEquals(ServerTestResult.AUTH, loopback.test(server(password = "wrong"), allowPrivateNetwork = true))
        serve("502 too many connections") { null }
        assertEquals(ServerTestResult.REFUSED, loopback.test(server(), allowPrivateNetwork = true))
        received.clear()
        serve("201 ready, no posting", provider)
        assertEquals(ServerTestResult.SUCCESS, loopback.test(server(null, null), allowPrivateNetwork = true))
        assertTrue(received.none { it.startsWith("AUTHINFO") })
    }

    @Test
    fun `a login holding a line break never reaches the server`() = runBlocking {
        serve("200 ready", provider)
        assertEquals(ServerTestResult.AUTH, loopback.test(server(username = "kamal\r\nQUIT"), allowPrivateNetwork = true))
        assertTrue(received.none { it.startsWith("AUTHINFO") })
    }

    @Test
    fun `a failed handshake is TLS, an endless line is UNREACHABLE`() = runBlocking {
        serve("200 ready", provider)
        val badTls = NntpServerTester(resolve = { arrayOf(InetAddress.getLoopbackAddress()) }, secure = { _, _ -> throw javax.net.ssl.SSLHandshakeException("bad cert") })
        assertEquals(ServerTestResult.TLS, badTls.test(server().copy(tls = true), allowPrivateNetwork = true))
        serve("200 " + "x".repeat(4_000)) { null }
        assertEquals(ServerTestResult.UNREACHABLE, loopback.test(server(), allowPrivateNetwork = true))
    }

    @Test
    fun `a server that drips bytes, or a cancelled test, ends at once by closing the socket`() = runBlocking {
        // A byte every 200 ms never trips a per-read timeout; only the whole-test budget ends it.
        thread(isDaemon = true) {
            listener.accept().use { socket ->
                val out = socket.getOutputStream()
                runCatching { while (true) { out.write('2'.code); out.flush(); Thread.sleep(200) } }
            }
        }
        val quick = NntpServerTester(resolve = { arrayOf(InetAddress.getLoopbackAddress()) }, budgetMs = 1_000)
        val started = System.nanoTime()
        assertEquals(ServerTestResult.UNREACHABLE, quick.test(server(), allowPrivateNetwork = true))
        assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)

        // A silent server: cancelling the caller closes the socket instead of waiting out the 10 s read timeout.
        thread(isDaemon = true) { listener.accept().use { Thread.sleep(30_000) } }
        val cancelled = System.nanoTime()
        val job = kotlinx.coroutines.GlobalScope.launch { loopback.test(server(), allowPrivateNetwork = true) }
        kotlinx.coroutines.delay(300)
        job.cancel()
        job.join()
        assertTrue((System.nanoTime() - cancelled) / 1_000_000 < 5_000)
    }

    @Test
    fun `a test cancelled during DNS never dials`() = runBlocking {
        val dialled = java.util.concurrent.atomic.AtomicInteger()
        val slowDns = NntpServerTester(
            resolve = { Thread.sleep(500); arrayOf(InetAddress.getLoopbackAddress()) },
            newSocket = {
                object : java.net.Socket() {
                    override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) {
                        dialled.incrementAndGet()
                        super.connect(endpoint, timeout)
                    }
                }
            },
        )
        val job = kotlinx.coroutines.GlobalScope.launch { slowDns.test(server(), allowPrivateNetwork = true) }
        kotlinx.coroutines.delay(100)
        job.cancel()
        job.join()
        Thread.sleep(700)
        assertEquals(0, dialled.get())
    }

    @Test
    fun `private addresses are refused unless allowed, a dead port is unreachable`() = runBlocking {
        assertEquals(ServerTestResult.PRIVATE_NETWORK, loopback.test(server(), allowPrivateNetwork = false))
        val dead = server().copy(port = ServerSocket(0).use { it.localPort })
        assertEquals(ServerTestResult.UNREACHABLE, loopback.test(dead, allowPrivateNetwork = true))
        val unresolved = NntpServerTester(resolve = { throw java.net.UnknownHostException("news.example.net") })
        assertEquals(ServerTestResult.UNREACHABLE, unresolved.test(server(), allowPrivateNetwork = true))
        assertFalse(NntpServerTester.allowed(InetAddress.getByName("192.0.2.1"), allowPrivate = false))
        assertFalse(NntpServerTester.allowed(InetAddress.getByName("100.64.0.1"), allowPrivate = false))
        assertFalse(NntpServerTester.allowed(InetAddress.getByName("169.254.1.1"), allowPrivate = true))
        assertTrue(NntpServerTester.allowed(InetAddress.getByName("203.0.113.7"), allowPrivate = false))
    }
}
