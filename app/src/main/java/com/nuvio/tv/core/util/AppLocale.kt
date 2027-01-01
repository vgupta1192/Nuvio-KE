package com.nuvio.tv.core.util

import android.content.Context
import android.content.res.Configuration
import android.text.TextUtils
import android.view.View
import com.nuvio.tv.LocaleCache
import java.util.Locale

/**
 * The app languages the picker offers, stored as this tag. `res/xml/locale_config.xml` (read by the
 * system on API 33+) lists the same set, with Indonesian as `id` where this keeps the legacy `in`
 * that saved choices already hold (AppLocaleListTest pins the parity and that every translated folder is offered).
 * A stored tag outside it (a profile's comes from sync or a backup) counts as none.
 * Spec 192 D1/D6: English + 45 languages; the picker sorts by native name, so order here does not matter.
 */
internal val APP_LOCALE_TAGS = listOf(
    "en", "ru", "ar", "bg", "bs", "da", "de", "el", "es", "es-419", "hu", "fr", "in", "it",
    "no", "pl", "pt-PT", "pt-BR", "tr", "uk", "cs", "sk", "sl", "sq", "sv", "ta", "ro", "ja",
    "nl", "vi", "hi", "lt", "he", "zh-CN", "zh-TW",
    "az", "bn", "fa", "kk", "ko", "ml", "ms", "sw", "th", "ur", "uz"
)

/**
 * This context re-localized to the language in use (LocaleCache: the entered profile's own, else this TV's App
 * language); unchanged when the system language is in use. The application context and a
 * service's context keep the system language (only MainActivity.attachBaseContext applies the choice), so text
 * resolved outside an Activity goes through this (Spec 192 D9).
 */
fun Context.withAppLocale(): Context {
    val tag = chosenLocaleTag() ?: return this
    val config = Configuration(resources.configuration)
    config.setLocale(Locale.forLanguageTag(tag))
    return createConfigurationContext(config)
}

/**
 * The application context in the app's chosen language, for text resolved outside an Activity (view models,
 * stores, repositories, servers: their injected context is the application one). One cached [withAppLocale]
 * context, rebuilt when the choice changes (Spec 192 D10). With no choice it is this context unchanged, which
 * follows system language changes.
 */
fun Context.appLanguageContext(): Context {
    val tag = chosenLocaleTag() ?: return this
    AppLanguageContext.entry?.takeIf { it.first == tag }?.let { return it.second }
    // Built from the tag read above, so the cache key and the context's language never disagree.
    val config = Configuration(applicationContext.resources.configuration)
    config.setLocale(Locale.forLanguageTag(tag))
    return applicationContext.createConfigurationContext(config).also { AppLanguageContext.entry = tag to it }
}

/** The language in use: the in-app choice, else the default (system) locale. */
fun appLocale(): Locale = chosenLocaleTag()?.let(Locale::forLanguageTag) ?: Locale.getDefault()

/** The in-app language tag, or null when the system language is in use. */
private fun chosenLocaleTag(): String? = LocaleCache.localeTag.takeIf { it.isNotEmpty() && it != LocaleCache.UNSET }

/**
 * [text] for a View that takes its paragraph direction from the first strong character (a toast): in an RTL app
 * language it starts with RLM, so a sentence opening with a Latin name or a number still reads right to left.
 * Compose text needs none: an unset direction follows the layout (Spec 192 D12).
 */
fun appDirectionParagraph(text: CharSequence): String =
    withParagraphDirection(text.toString(), rtl = appLocale().isRtl())

/** True for a language written right to left (ar, fa, he, ur...), as the platform lays it out. */
fun Locale.isRtl(): Boolean = TextUtils.getLayoutDirectionFromLocale(this) == View.LAYOUT_DIRECTION_RTL

internal fun withParagraphDirection(text: String, rtl: Boolean): String =
    if (rtl && !text.startsWith(RLM)) RLM + text else text

private const val RLM = "\u200F"

private object AppLanguageContext {
    @Volatile var entry: Pair<String, Context>? = null
}
