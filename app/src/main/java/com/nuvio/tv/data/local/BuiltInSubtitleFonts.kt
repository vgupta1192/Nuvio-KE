package com.nuvio.tv.data.local

import android.content.Context
import android.util.Log
import androidx.annotation.FontRes
import com.nuvio.tv.R
import com.nuvio.tv.core.player.writeIfChanged
import java.io.File

private const val TAG = "BuiltInSubtitleFonts"

/**
 * Spec 172 S1 (D1, sandbox spec-172-subtitle-style stage fonts): the app's own UI fonts offered as
 * subtitle fonts, beside the user's (Spec 132), adding no APK bytes. [id] is the stored font id;
 * [label] the name the rows show; [family] the font's name ID 1, the name libass selects it by
 * (checked against the files by BuiltInSubtitleFontsTest). Variable fonts: both engines draw the
 * default instance (wght 400), bold is synthetic as for a user font.
 */
enum class BuiltInSubtitleFont(val id: String, val label: String, val family: String, @param:FontRes val res: Int) {
    INTER("builtin-inter", "Inter", "Inter", R.font.inter_variable),
    DM_SANS("builtin-dm-sans", "DM Sans", "DM Sans 9pt", R.font.dm_sans_variable),
    OPEN_SANS("builtin-open-sans", "Open Sans", "Open Sans", R.font.opensans_variable);

    /**
     * The font as a file, for `Typeface.createFromFile` and mpv's `~~/fonts` copy (the Spec 132
     * path): written once from the resource ([writeIfChanged]) under `noBackupFilesDir`, named with
     * the store's `font-` prefix so mpv's copy cleanup covers it. Null on any failure (Default draws).
     */
    fun file(context: Context): File? {
        files[ordinal]?.takeIf { it.isFile }?.let { return it }
        return try {
            val bytes = context.resources.openRawResource(res).use { it.readBytes() }
            val file = File(File(context.noBackupFilesDir, DIR_NAME), "${UserSubtitleFontStore.PREFIX}-$id.ttf")
            writeIfChanged(file, bytes)
            file.also { files[ordinal] = it }
        } catch (e: Exception) {
            Log.w(TAG, "Built-in subtitle font $label unavailable; drawing Default", e)
            null
        }
    }

    companion object {
        private const val DIR_NAME = "builtin-subtitle-fonts"

        /** Written this process (main thread, like writeIfChanged's other caller). */
        private val files = arrayOfNulls<File>(entries.size)

        fun byId(id: String?): BuiltInSubtitleFont? = entries.firstOrNull { it.id == id }
    }
}

/** The file of stored font [id]: a built-in one, else the user's (Spec 132); null for none or gone. */
internal fun subtitleFontFile(context: Context, id: String?): File? {
    if (id == null) return null
    return BuiltInSubtitleFont.byId(id)?.file(context) ?: UserSubtitleFontStore.fileOf(context.filesDir, id)
}
