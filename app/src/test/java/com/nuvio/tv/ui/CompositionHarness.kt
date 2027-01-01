package com.nuvio.tv.ui

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * Runs [content] in a real Compose runtime composition on the JVM (no UI layer, no Android),
 * so a test can count how often a composable body re-runs after a state change (Spec 181 D2:
 * recomposition claims are proved, not assumed). [block] changes snapshot state, then calls
 * [Scope.settle], which applies the change and drives frames until the recomposer is idle.
 */
fun runComposition(content: @Composable () -> Unit, block: suspend CompositionHarness.Scope.() -> Unit) =
    runBlocking {
        val clock = BroadcastFrameClock()
        withContext(clock) {
            val recomposer = Recomposer(coroutineContext)
            val runner = launch { recomposer.runRecomposeAndApplyChanges() }
            val composition = Composition(CompositionHarness.NoOpApplier(), recomposer)
            try {
                composition.setContent(content)
                CompositionHarness.Scope(recomposer, clock).block()
            } finally {
                composition.dispose()
                recomposer.cancel()
                runner.join()
            }
        }
    }

object CompositionHarness {
    class Scope internal constructor(
        private val recomposer: Recomposer,
        private val clock: BroadcastFrameClock
    ) {
        private var frameNanos = 0L

        /** Applies pending snapshot writes and runs frames until no recomposition is pending. */
        suspend fun settle() {
            Snapshot.sendApplyNotifications()
            repeat(MAX_FRAMES) {
                repeat(YIELDS) { yield() }
                if (!recomposer.hasPendingWork) return
                frameNanos += 16_000_000L
                clock.sendFrame(frameNanos)
            }
            error("still recomposing after $MAX_FRAMES frames (a recomposition loop)")
        }
    }

    internal class NoOpApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    private const val MAX_FRAMES = 20
    private const val YIELDS = 8
}
