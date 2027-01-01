package com.nuvio.tv.core.logging

import com.nuvio.tv.core.auth.redactAuthCredentials
import java.net.UnknownHostException

// A4 B5-18 (ysosrs 8cc02f73e), without its link scrubber (no UrlRedaction in the fork; Spec 162 S7).
// supabase-kt 3.2.1 RestException messages carry "Headers: [Authorization=[Bearer ...], apikey=[...]]" on their own line.
private val HEADERS_LINE = Regex("""(?m)^[ \t]*Headers:.*$""")
private val BEARER = Regex("""(?i)\b(bearer[ \t]+)[^\s,\]"]+""")
// No word boundary: a JWT can follow a word character (token_eyJ..., %3DeyJ...).
private val JWT = Regex("""eyJ[\w-]+\.[\w-]+\.[\w-]*""")

/**
 * Supabase errors list the request headers (access token, apikey) in their message; those are dropped, with bearer
 * tokens, JWTs and credential-named JSON values (an opaque refresh token in a decoding error's JSON excerpt; the
 * key list lives in AuthLogRedaction).
 */
fun String.withoutRequestSecrets(): String = try {
    scrub()
} catch (e: StackOverflowError) {
    // Every logged auth/sync error runs through here: never throw from a catch block; withhold instead.
    "[message withheld: too deeply nested to clean]"
}

private fun String.scrub(): String {
    val noHeaders = HEADERS_LINE.replace(this, "Headers: REDACTED")
    val noBearer = BEARER.replace(noHeaders) { match -> match.groupValues[1] + "REDACTED" }
    val noJwt = JWT.replace(noBearer, "REDACTED")
    return redactAuthCredentials(noJwt) ?: noJwt
}

/** The error to hand to Log: same class name, stack, causes and suppressed errors, with each message cleaned. */
fun Throwable.forLog(): Throwable {
    val chain = generateSequence(this) { it.cause }.take(MAX_CAUSES).toList()
    // Log prints nothing for these; keeping the original keeps it that way.
    if (chain.any { it is UnknownHostException }) return this
    return chain.foldRight<Throwable, Throwable?>(null) { error, cause -> LoggedError(error, cause, withSuppressed = true) }
        ?: this
}

private const val MAX_CAUSES = 16

private class LoggedError(source: Throwable, cause: Throwable?, withSuppressed: Boolean) : Throwable(
    source.message?.withoutRequestSecrets(),
    cause
) {
    private val className = source.javaClass.name

    init {
        stackTrace = source.stackTrace
        // AuthManager attaches the original error as suppressed: kept, cleaned, one level (no chain, so no cycles).
        if (withSuppressed) source.suppressed.forEach { addSuppressed(LoggedError(it, null, withSuppressed = false)) }
    }

    override fun fillInStackTrace(): Throwable = this

    override fun toString(): String = message?.let { "$className: $it" } ?: className
}
