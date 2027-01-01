package com.nuvio.tv.ui.screens.home

import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transform

/** Passes the first value on at once and debounces the later ones: a stored setting's first read is final. */
@OptIn(FlowPreview::class)
internal fun <T> Flow<T>.debounceAfterFirst(timeoutMs: Long): Flow<T> = flow {
    var first = true
    emitAll(
        debounce {
            if (first) {
                first = false
                0L
            } else {
                timeoutMs
            }
        }
    )
}

/**
 * Passes a value on at once, then holds later ones for [windowMs] of the value just handled and passes
 * on the newest. Unlike debounce, a steady stream never postpones the next value.
 */
internal fun <T> Flow<T>.coalesce(windowMs: (T) -> Long): Flow<T> = conflate().transform { value ->
    emit(value)
    delay(windowMs(value))
}
