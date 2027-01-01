package com.nuvio.tv.core.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/**
 * Spec 204 L3-02: the single-connection path's reader of [PrefetchWindowStore], as ParallelRangeDataSource is the
 * parallel path's. An open-ended read of the prewarmed URL that starts at 0 or inside the stored tail (the MKV
 * Cues) is served from memory; [upstream] opens only when the reader goes past the window. Every other read, and
 * every URL with nothing stored, goes straight to [upstream]. The window's bytes are not reported to transfer
 * listeners: the prewarm already moved them.
 */
@UnstableApi
internal class PrewarmedWindowDataSource(private val upstream: DataSource) : DataSource {

    private var windowSpec: DataSpec? = null
    private var window: ParallelRangeDataSource.BootstrapCacheEntry? = null
    private var position = 0L
    private var upstreamOpen = false

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val stored = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            PrefetchWindowStore.consumeHead(dataSpec) ?: PrefetchWindowStore.peekTail(dataSpec.uri, dataSpec.position)
        } else {
            null
        }
        if (stored == null) return openUpstream(dataSpec)
        windowSpec = dataSpec
        window = stored
        position = dataSpec.position
        return stored.totalFileLength - position
    }

    private fun openUpstream(dataSpec: DataSpec): Long {
        // Before the call: a failed open is still closed, as the DataSource contract asks.
        upstreamOpen = true
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val stored = window ?: return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        val from = (position - stored.startPosition).toInt()
        val count = minOf(length, stored.bootstrapSize - from)
        if (count > 0) {
            stored.bootstrapData.copyInto(buffer, offset, from, from + count)
            position += count
            return count
        }
        if (position >= stored.totalFileLength) return C.RESULT_END_OF_INPUT
        val spec = checkNotNull(windowSpec)
        // The window is done only once the rest is open: after a failed one the loader closes and reopens here.
        openUpstream(spec.buildUpon().setPosition(position).build())
        window = null
        return upstream.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = if (upstreamOpen) upstream.uri else window?.resolvedUri ?: window?.requestUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (upstreamOpen) upstream.responseHeaders else emptyMap()

    override fun close() {
        window = null
        windowSpec = null
        if (upstreamOpen) {
            upstreamOpen = false
            upstream.close()
        }
    }

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = PrewarmedWindowDataSource(upstream.createDataSource())
    }
}
