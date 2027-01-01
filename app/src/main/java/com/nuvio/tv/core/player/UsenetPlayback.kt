package com.nuvio.tv.core.player

import com.nuvio.tv.domain.model.UsenetRow
import java.io.IOException

/**
 * Spec 163 U3c: the player's one way into built-in Usenet, bound from `core/builtinsources` (Z10: no player file names
 * that package). A built-in Usenet row opens `usenet://<handle>` ([UsenetRow.targetUrl]); the player opens the release in
 * the engine for the active profile and plays the session's loopback URL. Leaving the app stops the engine (F5), so the
 * player opens the release again on return ([isLive]).
 */
interface UsenetPlayback {
    /** Opens [handle] (season and episode pick the file of a series release). Throws [UsenetSessionException]. */
    suspend fun open(handle: String, season: Int?, episode: Int?): UsenetSession

    /** The player that played [url] is done with it: ends that session only (an older player's URL ends nothing). */
    fun release(url: String)

    /** Whether the session behind [url] is the one open on a running engine (false once the engine stopped). */
    fun isLive(url: String): Boolean

    /**
     * Spec 163 U5: the engine's live counters for the session behind [url] (the stats panel, polled only while it shows);
     * null when it is not the live session or the engine did not answer in time. Never throws.
     */
    suspend fun liveStats(url: String): UsenetLiveStats?
}

/**
 * The engine's per-session counters (`GET /sessions/<id>/diagnostics`): one entry per news server the session uses, in
 * the open's order, and the permanent failure kind once the engine gave up on the release (`stream_failure.go`), else null.
 */
class UsenetLiveStats(val servers: List<UsenetServerStats>, val streamFailure: String?)

/**
 * One news server's counters in a session: [host] as the user saved it (shown on this TV only), [backup] for a server
 * used only when the main ones fail, [ttfbMs] null until it answered.
 */
class UsenetServerStats(
    val host: String,
    val backup: Boolean,
    val articles: Long,
    val bytes: Long,
    val missing: Long,
    val errors: Long,
    val ttfbMs: Long?,
)

/**
 * A release open in the engine. [url] is the player's loopback stream URL: a capability (whoever holds it reads the
 * stream while the session lives), so it is never logged or saved for reuse (Diagnostics' last playback keeps it, as
 * TorrServer's local URL; dead once the session ends); [toString] leaves it out. [filename] and [size] are the file the engine picked,
 * [subtitles] the release's own subtitle files beside it.
 */
class UsenetSession(
    val url: String,
    val filename: String,
    val size: Long,
    val subtitles: List<UsenetSubtitle> = emptyList(),
) {
    override fun toString(): String = "UsenetSession(size=$size, subtitles=${subtitles.size})"
}

/** A subtitle file in the release; [url] is a capability like [UsenetSession.url]. */
class UsenetSubtitle(val url: String, val filename: String, val lang: String) {
    override fun toString(): String = "UsenetSubtitle(lang=$lang)"
}

/** Why a release did not open: a category only (the player words it); no URL, host, key or engine text. */
class UsenetSessionException(val reason: Reason) : IOException("Usenet session: $reason") {
    enum class Reason {
        /** The release is gone (an app restart forgets handles), another profile's, or its indexer was removed. */
        NOT_FOUND,

        /** The profile's Usenet is off. */
        DISABLED,

        /** The logins can't be read now, or there is no news server. */
        SETUP,

        /** The dial policy refused an address: a LAN or loopback download link from a public indexer, or a news server
         *  that is (or can't be shown not to be) on this network beside a LAN indexer. */
        PRIVATE_NETWORK,

        /** This APK carries no engine. */
        ENGINE_MISSING,

        /** The engine did not start or answer, or answered something unexpected. */
        ENGINE_FAILED,

        /** A news server refused the sign-in, reported a quota or is misconfigured (`X-Usenet-Failure: provider`). */
        PROVIDER,

        /** The release can't play (422): articles missing, a password, no video, an archive the engine can't read. */
        UNPLAYABLE,

        /** The engine is still unwinding another open (409); trying again may work. */
        BUSY,

        /** The app is out of the foreground, where the engine does not run (F5); open again on return. */
        BACKGROUND,
    }
}

/** The handle of a `usenet://<handle>` target, or null for any other URL. */
internal fun usenetHandleOf(url: String?): String? {
    val prefix = UsenetRow.USENET_SCHEME + "://"
    if (url == null || !url.startsWith(prefix)) return null
    return url.substring(prefix.length).takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() } }
}
