package com.nuvio.tv.data.local

/**
 * Spec 180 S4: remembers the last raw store value and what [decode] made of it, so every collector of
 * a cold store flow shares one decode per change instead of one each. A value equal to the last raw
 * one (a Set compares by reference first) returns the remembered result; anything else decodes. Two
 * threads racing a miss may both decode; each result is correct for its raw value.
 */
internal class LastDecoded<R, T>(private val decode: (R) -> T) {
    private class Entry<R, T>(val raw: R, val decoded: T)

    @Volatile private var last: Entry<R, T>? = null

    operator fun invoke(raw: R): T {
        last?.let { if (it.raw == raw) return it.decoded }
        return decode(raw).also { last = Entry(raw, it) }
    }
}
