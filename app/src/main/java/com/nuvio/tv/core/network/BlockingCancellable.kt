package com.nuvio.tv.core.network

import java.io.Closeable
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/**
 * Runs blocking socket work [block] on IO so that cancelling the caller (a scope cancel, `withTimeout`) closes
 * [resource]: a blocked socket connect, read or TLS handshake ignores thread interrupts, but closing the socket ends
 * it with an IOException. [resource] is also closed when [block] ends. The socket counterpart of [executeCancellable].
 */
internal suspend fun <T> runClosingOnCancel(resource: Closeable, block: () -> T): T = coroutineScope {
    val closer = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            runCatching { resource.close() }
        }
    }
    try {
        runInterruptible(Dispatchers.IO) { block() }
    } finally {
        closer.cancel()
    }
}
