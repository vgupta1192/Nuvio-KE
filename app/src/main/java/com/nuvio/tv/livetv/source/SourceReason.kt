package com.nuvio.tv.livetv.source

import androidx.annotation.StringRes
import com.nuvio.tv.R
import com.nuvio.tv.core.util.UiStrings

/**
 * The fixed reasons a Live TV source check, add, refresh or tune fails with (Spec 192 T1c.2). [key] is the
 * English text carried by [SourceFetchException.message] and `Refused.reason`, and stored in
 * [LiveSource.lastError] (`sources.json`, backups): never change a key, or stored reasons stop matching. A key
 * with `%s` takes one argument ([key] with an argument). The screen shows [text] through [shownSourceReason]
 * (D8: resolved at the UI edge); its English equals the key.
 */
enum class SourceReason(val key: String, @param:StringRes val text: Int) {
    UNRECOGNISED("Not a playlist, guide or Stremio addon", R.string.live_tv_reason_unrecognised),
    ALREADY_ADDED("Already added", R.string.live_tv_reason_already_added),
    NOT_WEB_ADDRESS("Not a web address", R.string.live_tv_reason_not_web_address),
    SOURCE_GONE("Source removed", R.string.live_tv_reason_source_gone),
    GUIDE_INCOMPLETE("Guide file incomplete; kept what was read", R.string.live_tv_reason_guide_incomplete),
    EMPTY_ADDON("No channels in this addon", R.string.live_tv_reason_empty_addon),
    EMPTY_ACCOUNT("No live channels on this account", R.string.live_tv_reason_empty_account),
    EMPTY_PLAYLIST("No channels in this playlist", R.string.live_tv_reason_empty_playlist),
    EMPTY_GUIDE("No channels in this guide", R.string.live_tv_reason_empty_guide),
    EMPTY_PACK("No channels in the channel pack", R.string.live_tv_reason_empty_pack),
    NO_LONGER_M3U("No longer an M3U playlist", R.string.live_tv_reason_no_longer_m3u),
    NO_LONGER_XMLTV("No longer an XMLTV guide", R.string.live_tv_reason_no_longer_xmltv),
    NO_LONGER_STREMIO("No longer a Stremio addon", R.string.live_tv_reason_no_longer_stremio),
    ADDON_NO_ANSWER("Addon did not answer", R.string.live_tv_reason_addon_no_answer),
    LARGER_THAN_EXPECTED("Larger than expected", R.string.live_tv_reason_larger_than_expected),
    LARGER_THAN_MIB("Larger than %s MiB", R.string.live_tv_reason_larger_than_mib),
    SAVE_FAILED("Could not save (%s)", R.string.live_tv_reason_save_failed),
    NETWORK_ERROR("Network error (%s)", R.string.live_tv_reason_network_error),
    CERTIFICATE_REFUSED("Certificate not trusted", R.string.live_tv_reason_certificate_refused),
    NOT_ADDON_MANIFEST("Not a Stremio addon manifest", R.string.live_tv_reason_not_addon_manifest),
    ADDON_UNREADABLE("Unreadable addon response", R.string.live_tv_reason_addon_unreadable),
    NO_TV_CATALOG("This addon has no TV channel catalog", R.string.live_tv_reason_no_tv_catalog),
    PACK_FORMAT_CHANGED("Channel pack format changed", R.string.live_tv_reason_pack_format_changed),
    XTREAM_FILL_IN("Fill in server, username and password", R.string.live_tv_reason_xtream_fill_in),
    XTREAM_LOGIN_MISSING("Login not on this TV; use Edit login", R.string.live_tv_reason_xtream_login_missing),
    XTREAM_RETYPE_PASSWORD("Type the password again for the new server", R.string.live_tv_reason_xtream_retype_password),
    XTREAM_LOGIN_REFUSED("The server turned down this username and password", R.string.live_tv_reason_xtream_login_refused),
    XTREAM_EXPIRED("This account has expired", R.string.live_tv_reason_xtream_expired),
    XTREAM_DISABLED("This account is disabled", R.string.live_tv_reason_xtream_disabled),
    XTREAM_NOT_XTREAM("This server didn't answer as an Xtream server", R.string.live_tv_reason_xtream_not_xtream),
    XTREAM_NOT_A_SERVER("Not a server address", R.string.live_tv_reason_xtream_not_a_server),
    XTREAM_UNREADABLE("Unreadable Xtream response", R.string.live_tv_reason_xtream_unreadable);

    /** The stored key of a one-argument reason, [arg] in place of its `%s`. */
    fun key(arg: Any): String = key.replace(ARG, arg.toString())

    companion object {
        private const val ARG = "%s"

        /** The reason [stored] holds and its argument (null for a fixed one); null for any other text. */
        fun parse(stored: String): Pair<SourceReason, String?>? {
            entries.firstOrNull { it.key == stored }?.let { return it to null }
            for (reason in entries) {
                val at = reason.key.indexOf(ARG)
                if (at < 0) continue
                val prefix = reason.key.substring(0, at)
                val suffix = reason.key.substring(at + ARG.length)
                if (stored.length > prefix.length + suffix.length && stored.startsWith(prefix) && stored.endsWith(suffix)) {
                    return reason to stored.substring(prefix.length, stored.length - suffix.length)
                }
            }
            return null
        }
    }
}

/** [stored] (a [SourceReason] key) in the app language; any other text (an HTTP status, an older stored value) as is. */
fun shownSourceReason(stored: String, s: UiStrings): String {
    val (reason, arg) = SourceReason.parse(stored) ?: return stored
    return if (arg == null) s.get(reason.text) else s.get(reason.text, arg)
}
