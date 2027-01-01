package com.nuvio.tv.core.builtinsources.usenet

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Spec 163 U1: the gated engine launcher; zero-resource gates Z1 and Z11 (unit). */
class UsenetEngineTest {

    private suspend fun assertRefused(reason: UsenetEngineException.Reason, block: suspend () -> Unit) {
        try {
            block()
            fail("expected $reason")
        } catch (e: UsenetEngineException) {
            assertEquals(reason, e.reason)
        }
    }

    private fun eventually(what: String, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000
        while (!check()) {
            if (System.currentTimeMillis() > deadline) fail(what)
            Thread.sleep(10)
        }
    }

    @Test
    fun `Z1 with Usenet off nothing is looked up, spawned or watched`() = runTest {
        val host = FakeEngineHost()
        val engine = testEngine(host) { false }

        assertRefused(UsenetEngineException.Reason.DISABLED) { engine.start(1) }

        assertEquals(0, host.binaryLookups)
        assertTrue(host.spawned.isEmpty())
        assertTrue(host.watchers.isEmpty())
        assertFalse(engine.isRunning())
    }

    @Test
    fun `the flag is read for the profile asked`() = runTest {
        val asked = mutableListOf<Int>()
        testEngine { asked += it; true }.start(3)
        assertEquals(listOf(3), asked)
    }

    @Test
    fun `a start sends the bootstrap on stdin and answers the ready port`() = runTest {
        val host = FakeEngineHost()
        val endpoint = testEngine(host).start(1)

        assertEquals(40123, endpoint.port)
        assertEquals("http://127.0.0.1:40123", endpoint.baseUrl)
        val process = host.spawned.single()
        assertTrue(process.bootstrap.endsWith("\n"))
        val boot = Json.parseToJsonElement(process.bootstrap).jsonObject
        assertEquals(setOf("token", "certificates", "memoryMiB", "nzbCacheDir"), boot.keys)
        assertEquals(endpoint.token, boot["token"]!!.jsonPrimitive.content)
        assertTrue(endpoint.token.matches(Regex("[0-9a-f]{64}")))
        assertEquals(1, boot["certificates"]!!.jsonArray.size)
        assertEquals(96, boot["memoryMiB"]!!.jsonPrimitive.int)
        assertTrue(endpoint.lowMemory)
        assertEquals("/data/cache/usenet-nzb", boot["nzbCacheDir"]!!.jsonPrimitive.content)
        assertFalse("stdin stays open", process.stdinClosed)
        assertFalse(endpoint.toString().contains(endpoint.token))
    }

    @Test
    fun `each start makes a new token`() = runTest {
        val engine = testEngine()
        val first = engine.start(1).token
        engine.stop()
        assertTrue(first != engine.start(1).token)
    }

    @Test
    fun `a live engine is reused and a dead one replaced`() = runTest {
        val host = FakeEngineHost()
        val engine = testEngine(host)

        val first = engine.start(1)
        assertEquals(first.token, engine.start(1).token)
        assertEquals(1, host.spawned.size)

        host.spawned.single().exitCode = 2
        assertFalse(engine.isRunning())
        engine.start(1)
        assertEquals(2, host.spawned.size)
        assertTrue(engine.isRunning())
    }

    @Test
    fun `no binary in this APK is MISSING and spawns nothing`() = runTest {
        val host = FakeEngineHost(binary = null)
        assertRefused(UsenetEngineException.Reason.MISSING) { testEngine(host).start(1) }
        assertTrue(host.spawned.isEmpty())
    }

    @Test
    fun `an engine that never answers is ended within the deadline`() = runTest {
        val host = FakeEngineHost { FakeEngineProcess(ready = null, ignoresStdinClose = true) }
        val engine = testEngine(host)
        val started = System.nanoTime()

        assertRefused(UsenetEngineException.Reason.START_FAILED) { engine.start(1) }

        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
        val process = host.spawned.single()
        assertTrue(process.stdinClosed)
        assertTrue("killed at once", process.destroyed)
        assertFalse(engine.isRunning())
    }

    @Test(timeout = 10_000) // the round-1 hang: close before kill blocks forever on the fake's monitor
    fun `an engine that stops reading its bootstrap is killed, and the lock is free again`() = runTest {
        val host = FakeEngineHost { FakeEngineProcess(ready = null, ignoresStdinClose = true, readsStdin = false) }
        host.certificates = List(400) { "-----BEGIN CERTIFICATE-----\n" + "A".repeat(1_000) + "\n-----END CERTIFICATE-----\n" }
        val engine = testEngine(host)

        assertRefused(UsenetEngineException.Reason.START_FAILED) { engine.start(1) }

        val process = host.spawned.single()
        assertTrue(process.destroyed)
        assertFalse(engine.isRunning())
        engine.stop() // returns: the failed start left nothing holding the lock
        host.binary = null
        assertRefused(UsenetEngineException.Reason.MISSING) { engine.start(1) }
    }

    @Test
    fun `concurrent starts spawn one engine`() = runBlocking {
        val host = FakeEngineHost()
        val engine = UsenetEngine({ true }, host, Dispatchers.IO, 2_000, 100)

        val ports = (1..8).map { async(Dispatchers.IO) { engine.start(1).token } }.awaitAll()

        assertEquals(1, host.spawned.size)
        assertEquals(1, ports.toSet().size)
    }

    @Test
    fun `the balanced budget outside the low-memory tier`() = runTest {
        val host = FakeEngineHost().apply { lowMemory = false }
        val endpoint = testEngine(host).start(1)
        assertEquals(144, Json.parseToJsonElement(host.spawned.single().bootstrap).jsonObject["memoryMiB"]!!.jsonPrimitive.int)
        assertFalse(endpoint.lowMemory)
    }

    @Test
    fun `an idle stop runs off the caller's thread and only if still idle`() = runTest {
        val host = FakeEngineHost()
        val engine = testEngine(host)
        engine.start(1)

        engine.stopWhenIdle { false }
        Thread.sleep(200)
        assertTrue("a session opened meanwhile keeps it", engine.isRunning())

        engine.stopWhenIdle { true }
        eventually("stopped when idle") { !engine.isRunning() }
        assertTrue(host.spawned.single().stdinClosed)
    }

    @Test
    fun `an idle stop queued behind a start sees that start's session`() = runTest {
        var idle = true
        var during: () -> Unit = {}
        lateinit var engine: UsenetEngine
        val host = FakeEngineHost { FakeEngineProcess().also { during() } }
        engine = testEngine(host)
        // The stop is queued while the start holds the lock; the session it opens is registered before the lock frees.
        during = { engine.stopWhenIdle { idle }; idle = false }
        engine.start(1)
        Thread.sleep(200)
        assertTrue(engine.isRunning())
    }

    @Test
    fun `a profile's switch-off stops only the engine it started last`() = runTest {
        val engine = testEngine()
        engine.start(1)
        engine.stop(ownerProfileId = 2)
        assertTrue(engine.isRunning())
        engine.start(2)
        engine.stop(ownerProfileId = 1)
        assertTrue("profile 2 started it last", engine.isRunning())
        engine.stop(ownerProfileId = 2)
        assertFalse(engine.isRunning())
    }

    @Test
    fun `back in the foreground before a queued background stop runs, the engine stays`() = runTest {
        var during: () -> Unit = {}
        val slow = FakeEngineHost { FakeEngineProcess().also { during() } }
        val engine = testEngine(slow)
        engine.start(1)
        slow.spawned.single().exitCode = 1
        // While the next start holds the lock: the app leaves (a stop is queued) and comes back.
        during = { slow.watchers.single()(false); slow.watchers.single()(true) }
        engine.start(1)
        Thread.sleep(200)
        assertTrue(engine.isRunning())
        assertEquals(2, slow.spawned.size)
    }

    @Test
    fun `leaving the app during a start refuses it and stops that engine`() = runTest {
        var during: () -> Unit = {}
        val host = FakeEngineHost { FakeEngineProcess().also { during() } }
        val engine = testEngine(host)
        engine.start(1)
        host.spawned.single().exitCode = 1
        during = { host.watchers.single()(false) }
        assertRefused(UsenetEngineException.Reason.BACKGROUND) { engine.start(1) }
        assertFalse(engine.isRunning())
    }

    @Test
    fun `out of the app no engine starts, back in one does`() = runTest {
        val host = FakeEngineHost()
        val engine = testEngine(host)
        engine.start(1)
        host.watchers.single()(false)
        eventually("stopped on background") { !engine.isRunning() }

        assertRefused(UsenetEngineException.Reason.BACKGROUND) { engine.start(1) }
        assertEquals(1, host.spawned.size)
        host.watchers.single()(true)
        engine.start(1)
        assertTrue(engine.isRunning())
    }

    @Test
    fun `a first start made out of the app is refused and stopped`() = runTest {
        val host = object : UsenetEngineHost by FakeEngineHost() {
            override fun watchForeground(onChange: (foreground: Boolean) -> Unit) = onChange(false)
        }
        val engine = UsenetEngine({ true }, host, Dispatchers.Unconfined, 500, 100)
        assertRefused(UsenetEngineException.Reason.BACKGROUND) { engine.start(1) }
        assertFalse(engine.isRunning())
    }

    @Test
    fun `an idle stop is no switch-off, a start right after it is accepted`() = runTest {
        val engine = testEngine()
        engine.start(1)
        engine.stopWhenIdle { true }
        engine.start(1)
    }

    @Test
    fun `an engine that exits before it is ready fails the start`() = runTest {
        val host = FakeEngineHost { FakeEngineProcess(ready = "") }
        assertRefused(UsenetEngineException.Reason.START_FAILED) { testEngine(host).start(1) }
    }

    @Test
    fun `a spawn that fails is START_FAILED`() = runTest {
        val host = object : UsenetEngineHost by FakeEngineHost() {
            override fun spawn(binary: File): Process = throw IOException("exec format error")
        }
        assertRefused(UsenetEngineException.Reason.START_FAILED) {
            UsenetEngine({ true }, host, Dispatchers.Unconfined, 500, 100).start(1)
        }
    }

    @Test
    fun `ready records other than protocol 1 and a port are refused`() {
        fun port(line: String) = UsenetEngine.readReadyPort(ByteArrayInputStream(line.toByteArray()))
        assertEquals(1, port("{\"protocol\":1,\"port\":1}\n"))
        assertEquals(65535, port("{\"port\":65535,\"protocol\":1}\nmore"))
        listOf(
            "{\"protocol\":2,\"port\":4000}\n",
            "{\"protocol\":1,\"port\":0}\n",
            "{\"protocol\":1,\"port\":65536}\n",
            "{\"protocol\":1}\n",
            "{\"protocol\":1,\"port\":4000}",
            "{\"protocol\":1,\"port\":4000,\"pad\":\"" + "x".repeat(300) + "\"}\n",
            "[1]\n",
            "not json\n",
        ).forEach { line ->
            try {
                port(line)
                fail(line)
            } catch (_: Exception) {
            }
        }
    }

    @Test
    fun `stderr is drained to its end`() = runTest {
        val host = FakeEngineHost()
        testEngine(host).start(1)
        val stderr = host.spawned.single().stderr
        eventually("stderr drained") { stderr.available() == 0 }
    }

    @Test
    fun `stop closes stdin and the engine exits`() = runTest {
        val host = FakeEngineHost()
        val engine = testEngine(host)
        engine.start(1)

        engine.stop()

        val process = host.spawned.single()
        assertTrue(process.stdinClosed)
        assertFalse(process.destroyed)
        assertFalse(engine.isRunning())
    }

    @Test
    fun `an engine that ignores stdin is killed after the grace`() = runTest {
        val host = FakeEngineHost { FakeEngineProcess(ignoresStdinClose = true) }
        val engine = testEngine(host)
        engine.start(1)

        engine.stop()

        assertTrue(host.spawned.single().destroyed)
        assertFalse(engine.isRunning())
    }

    @Test
    fun `a stop while the flag is read keeps that start from spawning`() = runTest {
        val host = FakeEngineHost()
        lateinit var engine: UsenetEngine
        engine = testEngine(host) { engine.stop(); true }

        assertRefused(UsenetEngineException.Reason.DISABLED) { engine.start(1) }
        assertTrue(host.spawned.isEmpty())
    }

    @Test
    fun `the background watcher is registered on the first start only and stops the engine`() = runTest {
        val host = FakeEngineHost()
        val engine = testEngine(host)
        engine.start(1)
        engine.stop()
        engine.start(1)
        assertEquals(1, host.watchers.size)

        host.watchers.single()(false)

        eventually("stopped on background") { !engine.isRunning() }
        assertTrue(host.spawned.last().stdinClosed)
        host.watchers.single()(true)
        engine.start(1)
        assertTrue(engine.isRunning())
    }
}
