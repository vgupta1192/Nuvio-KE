package com.nuvio.tv

import java.util.Locale
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/**
 * Sets the JVM default locale for each test and restores it after. Display text formatted in the app language
 * (Locale.getDefault(), set by MainActivity) needs a fixed locale for its expected strings to hold on any JVM.
 */
class DefaultLocaleRule(private val locale: Locale = Locale.US) : TestWatcher() {
    private lateinit var saved: Locale

    override fun starting(description: Description) {
        saved = Locale.getDefault()
        Locale.setDefault(locale)
    }

    override fun finished(description: Description) {
        Locale.setDefault(saved)
    }
}
