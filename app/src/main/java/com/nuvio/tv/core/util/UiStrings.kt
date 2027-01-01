package com.nuvio.tv.core.util

import android.content.Context

/**
 * String lookup for text built outside composition (Spec 192 D8), so the copy is pinned by plain unit tests (the
 * app passes [contextUiStrings]; tests pass the double that reads the real `values/strings.xml`).
 */
interface UiStrings {
    fun get(id: Int, vararg args: Any): String

    /** The [count] form of the plurals resource [id], formatted with [args]. */
    fun plural(id: Int, count: Int, vararg args: Any): String
}

/**
 * The app's lookup over [context], which must carry the app language: an Activity's context (wrapped in
 * `MainActivity.attachBaseContext`) or one from `Context.withAppLocale()`, never the bare application context. No arguments = the raw string
 * ([Context.getString] with an empty vararg runs String.format and throws on a template such as "%1$s GB").
 */
fun contextUiStrings(context: Context) = object : UiStrings {
    override fun get(id: Int, vararg args: Any): String =
        if (args.isEmpty()) context.getString(id) else context.getString(id, *args)

    override fun plural(id: Int, count: Int, vararg args: Any): String =
        context.resources.getQuantityString(id, count, *args)
}
