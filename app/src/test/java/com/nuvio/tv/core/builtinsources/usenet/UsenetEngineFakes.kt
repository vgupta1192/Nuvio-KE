package com.nuvio.tv.core.builtinsources.usenet

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Dispatchers

/** Reads nothing until closed, then ends: an engine that never answers. */
private class SilentStream : InputStream() {
    private val closed = CountDownLatch(1)
    override fun read(): Int {
        closed.await()
        throw IOException("closed")
    }

    override fun close() = closed.countDown()
}

/**
 * A stand-in for the engine's process: takes the bootstrap on stdin, answers [ready] on stdout (null = never), exits
 * when stdin closes unless [ignoresStdinClose].
 */
internal class FakeEngineProcess(
    ready: String? = "{\"protocol\":1,\"port\":40123}\n",
    private val ignoresStdinClose: Boolean = false,
    stderr: String = "AUTHINFO PASS secret\n",
    /** False: stdin fills at a pipe buffer's size and the write blocks (holding the stream's monitor) until a kill. */
    private val readsStdin: Boolean = true,
) : Process() {
    @Volatile var exitCode: Int? = null
    @Volatile var stdinClosed = false
    @Volatile var destroyed = false
    private val killed = CountDownLatch(1)
    private val written = ByteArrayOutputStream()

    /** Like Android's ProcessPipeOutputStream: write and close share one monitor, so a close waits on a blocked write. */
    private val stdin = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) {
            for (i in off until off + len) {
                if (stdinClosed || destroyed) throw IOException("closed")
                if (!readsStdin && written.size() >= PIPE_BUFFER) {
                    killed.await()
                    throw IOException("broken pipe")
                }
                written.write(b[i].toInt())
            }
        }

        @Synchronized
        override fun close() {
            stdinClosed = true
            if (!ignoresStdinClose) exitCode = 0
        }
    }
    private val stdout: InputStream = ready?.let { ByteArrayInputStream(it.toByteArray()) } ?: SilentStream()
    val stderr = ByteArrayInputStream(stderr.toByteArray())

    val bootstrap: String get() = written.toString(Charsets.UTF_8.name())

    override fun getOutputStream(): OutputStream = stdin
    override fun getInputStream(): InputStream = stdout
    override fun getErrorStream(): InputStream = stderr
    override fun waitFor(): Int = exitCode ?: error("still running")
    override fun exitValue(): Int = exitCode ?: throw IllegalThreadStateException()
    override fun destroy() {
        destroyed = true
        exitCode = 137
        killed.countDown()
        stdout.close()
    }
}

/** Counts every spawn; the background watcher is kept so a test can fire it. */
internal class FakeEngineHost(
    var binary: File? = File("/data/app/lib/arm/libnuvio_usenet.so"),
    private val next: () -> FakeEngineProcess = { FakeEngineProcess() },
) : UsenetEngineHost {
    val spawned = mutableListOf<FakeEngineProcess>()
    val watchers = mutableListOf<(Boolean) -> Unit>()
    var binaryLookups = 0
    var lowMemory = true

    override fun binary(): File? = binary.also { binaryLookups++ }
    override fun spawn(binary: File): Process = next().also { spawned += it }
    var certificates = listOf("-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n")
    override fun caCertificates(): List<String> = certificates
    override fun lowMemory(): Boolean = lowMemory
    override fun nzbCacheDir(): File = File("/data/cache/usenet-nzb")
    override fun watchForeground(onChange: (foreground: Boolean) -> Unit) {
        watchers += onChange
    }
}

internal const val PIPE_BUFFER = 65_536

internal fun testEngine(host: FakeEngineHost = FakeEngineHost(), enabled: suspend (Int) -> Boolean = { true }) =
    UsenetEngine(enabled, host, Dispatchers.Unconfined, readyTimeoutMs = 500, exitGraceMs = 100)
